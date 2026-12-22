package com.notify;

import com.notify.dispatch.RetryPolicy;
import com.notify.model.Channel;
import com.notify.model.Contact;
import com.notify.model.Notification;
import com.notify.model.NotificationRequest;
import com.notify.model.Priority;
import com.notify.model.Status;
import com.notify.model.UserPreferences;
import com.notify.provider.InMemoryProvider;
import com.notify.ratelimit.TokenBucketRateLimiter;
import com.notify.repository.FileNotificationRepository;
import com.notify.repository.InMemoryContactRepository;
import com.notify.repository.InMemoryPreferenceRepository;
import com.notify.service.NotificationService;
import com.notify.service.ReceiptResult;
import com.notify.template.InMemoryTemplateRepository;
import com.notify.template.Template;
import com.notify.template.TemplateEngine;
import com.notify.template.TemplateException;
import com.notify.webhook.WebhookServer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Dependency-free test runner (works offline). Easy to port to JUnit later. */
public final class NotificationServiceTest {
    private static int passed, failed;

    interface TestBody { void run() throws Exception; }

    static void test(String name, TestBody body) {
        try {
            body.run();
            passed++;
            System.out.println("PASS  " + name);
        } catch (Throwable t) {
            failed++;
            System.out.println("FAIL  " + name + " -> " + t);
        }
    }

    static void check(boolean cond, String msg) { if (!cond) throw new AssertionError(msg); }
    static void eq(Object expected, Object actual) {
        if (!java.util.Objects.equals(expected, actual))
            throw new AssertionError("expected <" + expected + "> but was <" + actual + ">");
    }

    static final class MutableClock extends Clock {
        private volatile Instant now;
        MutableClock(Instant start) { this.now = start; }
        void advance(Duration d) { now = now.plus(d); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    static final RetryPolicy FAST = new RetryPolicy(3, Duration.ofMillis(10), 2.0, Duration.ofMillis(50), 0.0);
    static final Map<String, String> P = Map.of("name", "Asha", "app", "Hub");

    static InMemoryTemplateRepository templates() {
        InMemoryTemplateRepository t = new InMemoryTemplateRepository();
        t.save(new Template("welcome", "en", "Hi {{name}}", "Welcome to {{app}}"));
        return t;
    }

    static NotificationService.Builder base() {
        return NotificationService.builder().templates(templates()).retryPolicy(FAST).workers(4);
    }

    static NotificationRequest req(String event, String user, Channel... ch) {
        return NotificationRequest.of(event, user, "welcome", P, ch);
    }

    public static void main(String[] args) {
        test("template renders variables", () -> {
            var out = new TemplateEngine().render(new Template("t", "en", "Hi {{ name }}", "{{app}}!"), P);
            eq("Hi Asha", out.subject());
            eq("Hub!", out.body());
        });

        test("template fails on missing variable", () -> {
            try {
                new TemplateEngine().render(new Template("t", "en", "{{nope}}", "x"), P);
                check(false, "expected TemplateException");
            } catch (TemplateException expected) { }
        });

        test("token bucket: burst, refill, cap", () -> {
            MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
            TokenBucketRateLimiter rl = new TokenBucketRateLimiter(2, 1.0, clock);
            check(rl.tryAcquire("k"), "1st");
            check(rl.tryAcquire("k"), "2nd");
            check(!rl.tryAcquire("k"), "3rd should be limited");
            clock.advance(Duration.ofSeconds(1));
            check(rl.tryAcquire("k"), "refilled one token");
            check(!rl.tryAcquire("k"), "only one token refilled");
            clock.advance(Duration.ofSeconds(100));
            check(rl.tryAcquire("k") && rl.tryAcquire("k") && !rl.tryAcquire("k"), "capped at capacity");
            check(rl.tryAcquire("other"), "keys are independent");
        });

        test("state machine rejects illegal transitions", () -> {
            Notification n = new Notification("k", "u", Channel.EMAIL, "s", "b");
            try {
                n.transitionTo(Status.SENT);
                check(false, "PENDING -> SENT must be illegal");
            } catch (IllegalStateException expected) { }
        });

        test("delivers on happy path", () -> {
            InMemoryProvider email = new InMemoryProvider(Channel.EMAIL, "e1");
            try (var svc = base().provider(email).build()) {
                svc.send(req("e1", "alice", Channel.EMAIL));
                check(svc.awaitIdle(Duration.ofSeconds(5)), "idle");
                eq(1, email.sent().size());
                eq(Status.SENT, email.sent().get(0).status());
                eq("Welcome to Hub", email.sent().get(0).body());
            }
        });

        test("idempotency: repeated event sends once", () -> {
            InMemoryProvider email = new InMemoryProvider(Channel.EMAIL, "e1");
            try (var svc = base().provider(email).build()) {
                svc.send(req("same", "alice", Channel.EMAIL));
                svc.send(req("same", "alice", Channel.EMAIL));
                svc.awaitIdle(Duration.ofSeconds(5));
                eq(1, email.sent().size());
                eq(1L, svc.metrics().get("notifications.duplicate"));
            }
        });

        test("idempotency holds under concurrent submits", () -> {
            InMemoryProvider email = new InMemoryProvider(Channel.EMAIL, "e1");
            try (var svc = base().provider(email).build()) {
                int threads = 50;
                ExecutorService pool = Executors.newFixedThreadPool(threads);
                CountDownLatch go = new CountDownLatch(1);
                for (int i = 0; i < threads; i++) {
                    pool.submit(() -> {
                        try { go.await(); } catch (InterruptedException e) { return; }
                        svc.send(req("race", "alice", Channel.EMAIL));
                    });
                }
                go.countDown();
                pool.shutdown();
                pool.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS);
                svc.awaitIdle(Duration.ofSeconds(5));
                eq(1, email.sent().size());
                eq(49L, svc.metrics().get("notifications.duplicate"));
            }
        });

        test("retries transient failures then succeeds", () -> {
            InMemoryProvider sms = new InMemoryProvider(Channel.SMS, "s1").failNext(2, true);
            try (var svc = base().provider(sms).build()) {
                List<Notification> out = svc.send(req("e", "alice", Channel.SMS));
                svc.awaitIdle(Duration.ofSeconds(5));
                eq(Status.SENT, out.get(0).status());
                eq(3, out.get(0).attempts());
            }
        });

        test("fails over to backup provider within one attempt", () -> {
            InMemoryProvider primary = new InMemoryProvider(Channel.EMAIL, "primary").alwaysFail(true);
            InMemoryProvider backup = new InMemoryProvider(Channel.EMAIL, "backup");
            try (var svc = base().provider(primary).provider(backup).build()) {
                List<Notification> out = svc.send(req("e", "alice", Channel.EMAIL));
                svc.awaitIdle(Duration.ofSeconds(5));
                eq(Status.SENT, out.get(0).status());
                eq("backup", out.get(0).providerUsed());
                eq(1, out.get(0).attempts());
            }
        });

        test("dead-letters after max attempts", () -> {
            InMemoryProvider sms = new InMemoryProvider(Channel.SMS, "s1").alwaysFail(true);
            try (var svc = base().provider(sms).build()) {
                List<Notification> out = svc.send(req("e", "alice", Channel.SMS));
                svc.awaitIdle(Duration.ofSeconds(5));
                eq(Status.DEAD_LETTER, out.get(0).status());
                eq(3, out.get(0).attempts());
                eq(1, svc.deadLetters().size());
            }
        });

        test("permanent failure is not retried", () -> {
            InMemoryProvider push = new InMemoryProvider(Channel.PUSH, "p1").alwaysFail(false);
            try (var svc = base().provider(push).build()) {
                List<Notification> out = svc.send(req("e", "alice", Channel.PUSH));
                svc.awaitIdle(Duration.ofSeconds(5));
                eq(Status.DEAD_LETTER, out.get(0).status());
                eq(1, out.get(0).attempts());
            }
        });

        test("opt-out suppresses and never calls provider", () -> {
            InMemoryPreferenceRepository prefs = new InMemoryPreferenceRepository();
            prefs.save(new UserPreferences("bob", Set.of(Channel.SMS), null, null, ZoneOffset.UTC));
            InMemoryProvider sms = new InMemoryProvider(Channel.SMS, "s1");
            try (var svc = base().preferences(prefs).provider(sms).build()) {
                List<Notification> out = svc.send(req("e", "bob", Channel.SMS));
                svc.awaitIdle(Duration.ofSeconds(5));
                eq(Status.SUPPRESSED, out.get(0).status());
                eq(0, sms.sent().size());
            }
        });

        test("quiet hours defer until the window ends (window wraps midnight)", () -> {
            InMemoryPreferenceRepository prefs = new InMemoryPreferenceRepository();
            UserPreferences carol = new UserPreferences("carol", Set.of(), LocalTime.of(22, 0), LocalTime.of(7, 0), ZoneOffset.UTC);
            prefs.save(carol);
            check(carol.quietHoursEnd(Instant.parse("2026-11-26T23:00:00Z")).equals(Instant.parse("2026-11-27T07:00:00Z")), "evening -> next morning");
            check(carol.quietHoursEnd(Instant.parse("2026-11-27T03:00:00Z")).equals(Instant.parse("2026-11-27T07:00:00Z")), "early morning -> same morning");
            check(carol.quietHoursEnd(Instant.parse("2026-11-27T12:00:00Z")) == null, "noon is outside the window");

            MutableClock clock = new MutableClock(Instant.parse("2026-11-26T23:00:00Z"));
            InMemoryProvider email = new InMemoryProvider(Channel.EMAIL, "e1");
            try (var svc = base().preferences(prefs).clock(clock).provider(email).build()) {
                Notification night = svc.send(req("night", "carol", Channel.EMAIL)).get(0);
                eq(Status.DEFERRED, night.status());
                eq(Instant.parse("2026-11-27T07:00:00Z"), night.deliverAfter());
                eq(1, svc.deferredCount());
                clock.advance(Duration.ofHours(13)); // 12:00 UTC, outside quiet hours
                svc.send(req("noon", "carol", Channel.EMAIL));
                svc.awaitIdle(Duration.ofSeconds(5));
                eq(1, email.sent().size());   // only the noon message; the night one is still held
            }
        });

        test("deferred message is released and sent when the window ends", () -> {
            InMemoryPreferenceRepository prefs = new InMemoryPreferenceRepository();
            LocalTime now = LocalTime.now();
            prefs.save(new UserPreferences("carol", Set.of(), now.minusHours(1), now.plusNanos(400_000_000L), ZoneId.systemDefault()));
            InMemoryProvider email = new InMemoryProvider(Channel.EMAIL, "e1");
            try (var svc = base().preferences(prefs).provider(email).build()) {
                Notification n = svc.send(req("later", "carol", Channel.EMAIL)).get(0);
                eq(Status.DEFERRED, n.status());
                eq(0, email.sent().size());
                long deadline = System.currentTimeMillis() + 5000;
                while (n.status() != Status.SENT && System.currentTimeMillis() < deadline) Thread.sleep(20);
                eq(Status.SENT, n.status());
                eq(0, svc.deferredCount());
            }
        });

        test("HIGH priority bypasses quiet hours but not opt-out", () -> {
            InMemoryPreferenceRepository prefs = new InMemoryPreferenceRepository();
            prefs.save(new UserPreferences("carol", Set.of(Channel.SMS), LocalTime.of(0, 0), LocalTime.of(23, 59), ZoneOffset.UTC));
            MutableClock clock = new MutableClock(Instant.parse("2026-11-26T12:00:00Z"));
            InMemoryProvider email = new InMemoryProvider(Channel.EMAIL, "e1");
            InMemoryProvider sms = new InMemoryProvider(Channel.SMS, "s1");
            try (var svc = base().preferences(prefs).clock(clock).provider(email).provider(sms).build()) {
                eq(Status.DEFERRED, svc.send(req("a", "carol", Channel.EMAIL)).get(0).status());
                svc.send(req("otp", "carol", Channel.EMAIL).withPriority(Priority.HIGH));
                eq(Status.SUPPRESSED, svc.send(req("otp2", "carol", Channel.SMS).withPriority(Priority.HIGH)).get(0).status());
                svc.awaitIdle(Duration.ofSeconds(5));
                eq(1, email.sent().size());
                eq(0, sms.sent().size());
            }
        });

        test("rate limit suppresses over-limit sends", () -> {
            MutableClock clock = new MutableClock(Instant.parse("2026-11-26T12:00:00Z"));
            InMemoryProvider email = new InMemoryProvider(Channel.EMAIL, "e1");
            try (var svc = base().clock(clock).provider(email)
                    .rateLimiter(new TokenBucketRateLimiter(2, 0.0, clock)).build()) {
                int suppressed = 0;
                for (int i = 0; i < 3; i++) {
                    if (svc.send(req("r" + i, "dave", Channel.EMAIL)).get(0).status() == Status.SUPPRESSED) suppressed++;
                }
                svc.awaitIdle(Duration.ofSeconds(5));
                eq(1, suppressed);
                eq(2, email.sent().size());
            }
        });

        test("high-volume: 1000 notifications all delivered once", () -> {
            InMemoryProvider email = new InMemoryProvider(Channel.EMAIL, "e1");
            try (var svc = base().provider(email).workers(8).build()) {
                for (int i = 0; i < 1000; i++) svc.send(req("bulk-" + i, "user" + i, Channel.EMAIL));
                check(svc.awaitIdle(Duration.ofSeconds(10)), "drained");
                eq(1000, email.sent().size());
            }
        });

        // ---------------- Phase 2: recipient directory ----------------
        test("contact directory resolves recipient per channel; missing address is suppressed", () -> {
            InMemoryContactRepository contacts = new InMemoryContactRepository();
            contacts.save(new Contact("alice", "alice@example.com", null, null));
            InMemoryProvider email = new InMemoryProvider(Channel.EMAIL, "e1");
            InMemoryProvider sms = new InMemoryProvider(Channel.SMS, "s1");
            try (var svc = base().contacts(contacts).provider(email).provider(sms).build()) {
                List<Notification> out = svc.send(req("e", "alice", Channel.EMAIL, Channel.SMS));
                svc.awaitIdle(Duration.ofSeconds(5));
                eq(1, email.sent().size());
                eq("alice@example.com", email.sent().get(0).recipient());
                Notification smsN = out.stream().filter(n -> n.channel() == Channel.SMS).findFirst().orElseThrow();
                eq(Status.SUPPRESSED, smsN.status());
                eq("no SMS address on file", smsN.lastError());
                eq(Status.SUPPRESSED, svc.send(req("e2", "ghost", Channel.EMAIL)).get(0).status());
            }
        });

        // ---------------- Phase 2: priority queue ----------------
        test("priority: HIGH jumps the queue, FIFO within a priority", () -> {
            CountDownLatch gate = new CountDownLatch(1);
            InMemoryProvider email = new InMemoryProvider(Channel.EMAIL, "e1").gatedBy(gate);
            try (var svc = base().workers(1).provider(email).build()) {
                svc.send(req("first", "u-first", Channel.EMAIL));
                long deadline = System.currentTimeMillis() + 3000;
                while (email.entered() < 1 && System.currentTimeMillis() < deadline) Thread.sleep(5);
                check(email.entered() == 1, "worker should be blocked inside the provider");
                svc.send(req("l1", "u-low1", Channel.EMAIL).withPriority(Priority.LOW));
                svc.send(req("l2", "u-low2", Channel.EMAIL).withPriority(Priority.LOW));
                svc.send(req("n1", "u-norm", Channel.EMAIL));
                svc.send(req("h1", "u-high", Channel.EMAIL).withPriority(Priority.HIGH));
                gate.countDown();
                check(svc.awaitIdle(Duration.ofSeconds(5)), "drained");
                eq(List.of("u-first", "u-high", "u-norm", "u-low1", "u-low2"),
                        email.sent().stream().map(Notification::userId).toList());
            }
        });

        // ---------------- Phase 2: delivery receipts ----------------
        test("delivery receipts: DELIVERED, BOUNCED, duplicates, bad states", () -> {
            InMemoryProvider email = new InMemoryProvider(Channel.EMAIL, "e1");
            InMemoryProvider sms = new InMemoryProvider(Channel.SMS, "s1").alwaysFail(false);
            try (var svc = base().provider(email).provider(sms).build()) {
                Notification ok = svc.send(req("a", "u1", Channel.EMAIL)).get(0);
                Notification bad = svc.send(req("b", "u2", Channel.EMAIL)).get(0);
                Notification failed = svc.send(req("c", "u3", Channel.SMS)).get(0);
                svc.awaitIdle(Duration.ofSeconds(5));

                eq(ReceiptResult.UPDATED, svc.handleDeliveryReceipt(ok.id(), true, null));
                eq(Status.DELIVERED, ok.status());
                eq(ReceiptResult.ALREADY_APPLIED, svc.handleDeliveryReceipt(ok.id(), true, null));
                eq(ReceiptResult.INVALID_STATE, svc.handleDeliveryReceipt(ok.id(), false, "late bounce"));

                eq(ReceiptResult.UPDATED, svc.handleDeliveryReceipt(bad.id(), false, "mailbox full"));
                eq(Status.BOUNCED, bad.status());
                eq("mailbox full", bad.lastError());

                eq(ReceiptResult.INVALID_STATE, svc.handleDeliveryReceipt(failed.id(), true, null)); // dead-lettered, never sent
                eq(ReceiptResult.NOT_FOUND, svc.handleDeliveryReceipt("nope", true, null));
            }
        });

        test("webhook server over real HTTP: auth, validation, updates", () -> {
            InMemoryProvider email = new InMemoryProvider(Channel.EMAIL, "e1");
            try (var svc = base().provider(email).build();
                 var hook = new WebhookServer(svc, 0, "s3cret")) {
                Notification n = svc.send(req("a", "u1", Channel.EMAIL)).get(0);
                svc.awaitIdle(Duration.ofSeconds(5));
                HttpClient http = HttpClient.newHttpClient();
                String url = "http://127.0.0.1:" + hook.port() + "/webhooks/delivery";
                java.util.function.BiFunction<String, String, Integer> post = (secret, body) -> {
                    try {
                        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                                .POST(HttpRequest.BodyPublishers.ofString(body));
                        if (secret != null) b.header("X-Webhook-Secret", secret);
                        return http.send(b.build(), HttpResponse.BodyHandlers.ofString()).statusCode();
                    } catch (Exception e) { throw new RuntimeException(e); }
                };
                eq(401, post.apply(null, "id=" + n.id() + "&status=delivered"));
                eq(401, post.apply("wrong", "id=" + n.id() + "&status=delivered"));
                eq(Status.SENT, n.status());
                eq(400, post.apply("s3cret", "id=" + n.id() + "&status=maybe"));
                eq(404, post.apply("s3cret", "id=missing&status=delivered"));
                eq(200, post.apply("s3cret", "id=" + n.id() + "&status=delivered"));
                eq(Status.DELIVERED, n.status());
                eq(200, post.apply("s3cret", "id=" + n.id() + "&status=delivered")); // duplicate is still 200
                eq(409, post.apply("s3cret", "id=" + n.id() + "&status=bounced&reason=x"));
            }
        });

        // ---------------- Phase 2: durability ----------------
        test("journal round-trip: state, special characters, and dedupe survive a restart", () -> {
            Path journal = Files.createTempFile("notify", ".journal");
            String nasty = "tab\there\nnewline\\backslash \u0939\u093f\u0928\u094d\u0926\u0940";
            InMemoryTemplateRepository t = new InMemoryTemplateRepository();
            t.save(new Template("w", "en", "S {{x}}", "B {{x}}"));
            String id;
            try (var repo = new FileNotificationRepository(journal, false);
                 var svc = NotificationService.builder().templates(t).retryPolicy(FAST).repository(repo)
                         .provider(new InMemoryProvider(Channel.EMAIL, "e1")).build()) {
                Notification n = svc.send(NotificationRequest.of("evt", "alice", "w", Map.of("x", nasty), Channel.EMAIL)).get(0);
                svc.awaitIdle(Duration.ofSeconds(5));
                eq(Status.SENT, n.status());
                id = n.id();
            }
            InMemoryProvider after = new InMemoryProvider(Channel.EMAIL, "e1");
            try (var repo = new FileNotificationRepository(journal, false);
                 var svc = NotificationService.builder().templates(t).retryPolicy(FAST).repository(repo).provider(after).build()) {
                Notification loaded = repo.findById(id).orElseThrow();
                eq(Status.SENT, loaded.status());
                eq("B " + nasty, loaded.body());
                eq("e1", loaded.providerUsed());
                // same event again after restart: still a duplicate, nothing re-sent
                Notification dup = svc.send(NotificationRequest.of("evt", "alice", "w", Map.of("x", nasty), Channel.EMAIL)).get(0);
                eq(id, dup.id());
                svc.awaitIdle(Duration.ofSeconds(5));
                eq(0, after.sent().size());
                eq(0L, svc.metrics().get("notifications.recovered"));
            }
            Files.deleteIfExists(journal);
        });

        test("crash recovery: QUEUED, RETRYING, DEFERRED and PENDING work resumes after restart", () -> {
            Path journal = Files.createTempFile("notify", ".journal");
            try (var repo = new FileNotificationRepository(journal, false)) {
                // Journal exactly as a crashed process would have left it.
                Notification queued = new Notification("k1", "u-queued", Channel.EMAIL, "s", "b");
                repo.saveIfAbsent(queued);
                queued.transitionTo(Status.QUEUED); repo.update(queued);

                Notification retrying = new Notification("k2", "u-retrying", Channel.EMAIL, "s", "b");
                repo.saveIfAbsent(retrying);
                retrying.transitionTo(Status.QUEUED); retrying.incrementAttempts();
                retrying.transitionTo(Status.RETRYING); repo.update(retrying);

                Notification deferred = new Notification("k3", "u-deferred", Channel.EMAIL, "s", "b");
                repo.saveIfAbsent(deferred);
                deferred.setDeliverAfter(Instant.now().plusMillis(300));
                deferred.transitionTo(Status.DEFERRED); repo.update(deferred);

                repo.saveIfAbsent(new Notification("k4", "u-pending", Channel.EMAIL, "s", "b")); // crashed before filtering

                Notification done = new Notification("k5", "u-done", Channel.EMAIL, "s", "b");
                repo.saveIfAbsent(done);
                done.transitionTo(Status.QUEUED); done.transitionTo(Status.SENT); repo.update(done);
            }
            // simulate a torn final write
            Files.writeString(journal, "+partial-line-with-no-newline", StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);

            InMemoryProvider email = new InMemoryProvider(Channel.EMAIL, "e1");
            try (var repo = new FileNotificationRepository(journal, false);
                 var svc = NotificationService.builder().retryPolicy(FAST).repository(repo).provider(email).build()) {
                eq(4L, svc.metrics().get("notifications.recovered"));
                long deadline = System.currentTimeMillis() + 5000;
                while (email.sent().size() < 4 && System.currentTimeMillis() < deadline) Thread.sleep(20);
                eq(Set.of("u-queued", "u-retrying", "u-deferred", "u-pending"),
                        email.sent().stream().map(Notification::userId).collect(java.util.stream.Collectors.toSet()));
                check(!email.sent().stream().anyMatch(n -> n.userId().equals("u-done")), "finished work is not re-sent");
            }
            Files.deleteIfExists(journal);
        });

        System.out.printf("%n%d passed, %d failed%n", passed, failed);
        System.exit(failed == 0 ? 0 : 1);
    }
}
