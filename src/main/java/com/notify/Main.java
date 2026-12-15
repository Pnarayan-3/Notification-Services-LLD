package com.notify;

import com.notify.dispatch.RetryPolicy;
import com.notify.model.Channel;
import com.notify.model.Contact;
import com.notify.model.Notification;
import com.notify.model.NotificationRequest;
import com.notify.model.Priority;
import com.notify.model.UserPreferences;
import com.notify.provider.InMemoryProvider;
import com.notify.ratelimit.TokenBucketRateLimiter;
import com.notify.repository.FileNotificationRepository;
import com.notify.repository.InMemoryContactRepository;
import com.notify.repository.InMemoryPreferenceRepository;
import com.notify.service.NotificationService;
import com.notify.template.InMemoryTemplateRepository;
import com.notify.template.Template;
import com.notify.webhook.WebhookServer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.Set;

/** Runnable demo that exercises every feature of Phase 1 and Phase 2. */
public final class Main {
    public static void main(String[] args) throws Exception {
        Clock clock = Clock.systemDefaultZone();
        Path journal = Files.createTempFile("notify-demo", ".journal");

        InMemoryTemplateRepository templates = new InMemoryTemplateRepository();
        templates.save(new Template("welcome", "en", "Welcome, {{name}}!", "Hi {{name}}, thanks for joining {{app}}."));
        templates.save(new Template("welcome", "hi", "स्वागत है, {{name}}!", "नमस्ते {{name}}, {{app}} से जुड़ने के लिए धन्यवाद।"));
        templates.save(new Template("otp", "en", "Your code", "Your verification code is {{code}}."));

        InMemoryContactRepository contacts = new InMemoryContactRepository();
        contacts.save(new Contact("alice", "alice@example.com", "+91-90000-00001", "fcm-token-alice"));
        contacts.save(new Contact("bob", "bob@example.com", "+91-90000-00002", null));
        contacts.save(new Contact("carol", "carol@example.com", null, null));
        contacts.save(new Contact("dave", "dave@example.com", null, null));
        contacts.save(new Contact("eve", "eve@example.com", null, null));

        InMemoryPreferenceRepository prefs = new InMemoryPreferenceRepository();
        prefs.save(new UserPreferences("bob", Set.of(Channel.SMS), null, null, ZoneId.systemDefault()));
        LocalTime now = LocalTime.now();
        // carol is in quiet hours for the next ~2 seconds
        prefs.save(new UserPreferences("carol", Set.of(), now.minusHours(1), now.plusSeconds(2), ZoneId.systemDefault()));

        // EMAIL: primary is down -> failover. SMS: flaky -> retries. PUSH: permanent failure -> dead letter.
        InMemoryProvider primaryEmail = new InMemoryProvider(Channel.EMAIL, "sendgrid-sim", true).alwaysFail(true);
        InMemoryProvider backupEmail = new InMemoryProvider(Channel.EMAIL, "ses-sim", true);
        InMemoryProvider sms = new InMemoryProvider(Channel.SMS, "twilio-sim", true).failNext(2, true);
        InMemoryProvider push = new InMemoryProvider(Channel.PUSH, "fcm-sim", true).alwaysFail(false);

        Notification aliceEmail;
        try (FileNotificationRepository repo = new FileNotificationRepository(journal);
             NotificationService service = NotificationService.builder()
                     .templates(templates).preferences(prefs).contacts(contacts).repository(repo)
                     .provider(primaryEmail).provider(backupEmail).provider(sms).provider(push)
                     .rateLimiter(new TokenBucketRateLimiter(3, 0.1, clock))
                     .retryPolicy(new RetryPolicy(4, Duration.ofMillis(200), 2.0, Duration.ofSeconds(2), 0.1))
                     .workers(4).clock(clock).build();
             WebhookServer webhook = new WebhookServer(service, 0, "demo-secret")) {

            service.addListener((n, from, to) ->
                    System.out.printf("  %-6s %-5s %-10s -> %s%n", n.userId(), n.channel(), from, to));
            Map<String, String> params = Map.of("name", "Asha", "app", "NotifyHub");

            System.out.println("1) alice: all channels (failover, retry, dead-letter, recipient lookup)");
            aliceEmail = service.send(NotificationRequest.of("evt-1", "alice", "welcome", params,
                    Channel.EMAIL, Channel.SMS, Channel.PUSH)).stream()
                    .filter(n -> n.channel() == Channel.EMAIL).findFirst().orElseThrow();

            System.out.println("2) bob opted out of SMS; carol is in quiet hours (deferred, not dropped)");
            service.send(NotificationRequest.of("evt-2", "bob", "welcome", params, Channel.EMAIL, Channel.SMS));
            service.send(NotificationRequest.of("evt-3", "carol", "welcome", params, Channel.EMAIL));

            System.out.println("3) HIGH priority OTP to carol bypasses quiet hours");
            service.send(NotificationRequest.of("otp-1", "carol", "otp", Map.of("code", "482913"), Channel.EMAIL)
                    .withPriority(Priority.HIGH));

            System.out.println("4) duplicate event for alice (idempotency)");
            service.send(NotificationRequest.of("evt-1", "alice", "welcome", params, Channel.EMAIL));

            System.out.println("5) no contact on file for 'zed'");
            service.send(NotificationRequest.of("evt-4", "zed", "welcome", params, Channel.EMAIL));

            System.out.println("6) rate limit: 4 more emails to dave (burst capacity is 3)");
            for (int i = 0; i < 4; i++) {
                service.send(NotificationRequest.of("burst-" + i, "dave", "welcome", params, Channel.EMAIL));
            }

            System.out.println("7) Hindi locale");
            service.send(new NotificationRequest("evt-hi", "eve", "welcome", params, Set.of(Channel.EMAIL), "hi"));

            service.awaitIdle(Duration.ofSeconds(10));
            System.out.println("   (waiting for carol's quiet hours to end...)");
            Thread.sleep(2500);
            service.awaitIdle(Duration.ofSeconds(10));

            System.out.println("8) provider delivery receipt via the HTTP webhook");
            HttpResponse<String> resp = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + webhook.port() + "/webhooks/delivery"))
                            .header("X-Webhook-Secret", "demo-secret")
                            .POST(HttpRequest.BodyPublishers.ofString("id=" + aliceEmail.id() + "&status=delivered"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            System.out.println("   POST /webhooks/delivery -> " + resp.statusCode() + " " + resp.body());

            System.out.println("\nFinal state:");
            for (Notification n : service.repository().findAll()) System.out.println("  " + n);
            System.out.println("\nDead letters: " + service.deadLetters().size());
            System.out.println("Metrics: " + service.metrics().snapshot());
        }

        System.out.println("\n--- Restart: reopen the same journal (" + Files.readAllLines(journal).size() + " journal lines) ---");
        InMemoryProvider freshEmail = new InMemoryProvider(Channel.EMAIL, "ses-sim", true);
        try (FileNotificationRepository repo = new FileNotificationRepository(journal);
             NotificationService service = NotificationService.builder()
                     .templates(templates).preferences(prefs).contacts(contacts).repository(repo)
                     .provider(freshEmail).build()) {
            System.out.println("Loaded " + repo.findAll().size() + " notifications; recovered (unfinished): "
                    + service.metrics().get("notifications.recovered"));
            System.out.println("Resubmitting evt-1 for alice after restart...");
            Notification dup = service.send(NotificationRequest.of("evt-1", "alice", "welcome",
                    Map.of("name", "Asha", "app", "NotifyHub"), Channel.EMAIL)).get(0);
            service.awaitIdle(Duration.ofSeconds(2));
            System.out.println("  -> same notification returned: " + (dup.id().equals(aliceEmail.id()))
                    + ", status " + dup.status() + ", emails re-sent: " + freshEmail.sent().size());
        }
        Files.deleteIfExists(journal);
    }
}
