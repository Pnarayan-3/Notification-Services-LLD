package com.notify.service;

import com.notify.dispatch.DeadLetterQueue;
import com.notify.dispatch.NotificationDispatcher;
import com.notify.dispatch.RetryPolicy;
import com.notify.dispatch.StatusListener;
import com.notify.dispatch.StatusTracker;
import com.notify.filter.FilterChain;
import com.notify.filter.FilterResult;
import com.notify.filter.NotificationFilter;
import com.notify.filter.PreferenceFilter;
import com.notify.filter.RateLimitFilter;
import com.notify.metrics.Metrics;
import com.notify.model.Channel;
import com.notify.model.Contact;
import com.notify.model.Notification;
import com.notify.model.NotificationRequest;
import com.notify.model.Status;
import com.notify.provider.ChannelProvider;
import com.notify.provider.ProviderRegistry;
import com.notify.ratelimit.RateLimiter;
import com.notify.repository.ContactRepository;
import com.notify.repository.InMemoryNotificationRepository;
import com.notify.repository.InMemoryPreferenceRepository;
import com.notify.repository.NotificationRepository;
import com.notify.repository.PreferenceRepository;
import com.notify.template.InMemoryTemplateRepository;
import com.notify.template.RenderedMessage;
import com.notify.template.Template;
import com.notify.template.TemplateEngine;
import com.notify.template.TemplateException;
import com.notify.template.TemplateRepository;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Public entry point. Validates, dedupes, filters, and hands work to the dispatcher. */
public final class NotificationService implements AutoCloseable {
    private final TemplateRepository templates;
    private final TemplateEngine engine = new TemplateEngine();
    private final NotificationRepository repository;
    private final ContactRepository contacts;   // null = recipient defaults to the user id
    private final FilterChain filters;
    private final NotificationDispatcher dispatcher;
    private final StatusTracker tracker;
    private final Metrics metrics;
    private final DeadLetterQueue dlq;

    private NotificationService(TemplateRepository templates, NotificationRepository repository,
                                ContactRepository contacts, FilterChain filters, NotificationDispatcher dispatcher,
                                StatusTracker tracker, Metrics metrics, DeadLetterQueue dlq) {
        this.templates = templates;
        this.repository = repository;
        this.contacts = contacts;
        this.filters = filters;
        this.dispatcher = dispatcher;
        this.tracker = tracker;
        this.metrics = metrics;
        this.dlq = dlq;
    }

    /** Returns one notification per requested channel (new, suppressed, deferred, or the existing duplicate). */
    public List<Notification> send(NotificationRequest req) {
        Template template = templates.find(req.templateId(), req.locale())
                .orElseThrow(() -> new TemplateException("Unknown template: " + req.templateId()));
        RenderedMessage message = engine.render(template, req.params());

        List<Notification> result = new ArrayList<>();
        for (Channel channel : req.channels()) {
            String key = req.eventId() + ":" + req.userId() + ":" + channel;
            String recipient = resolveRecipient(req.userId(), channel);
            Notification fresh = new Notification(key, req.userId(), recipient, channel, req.priority(),
                    message.subject(), message.body());

            Notification stored = repository.saveIfAbsent(fresh);
            if (stored != fresh) {
                metrics.inc("notifications.duplicate");
                result.add(stored);
                continue;
            }

            if (recipient == null) {
                fresh.setLastError("no " + channel + " address on file");
                tracker.move(fresh, Status.SUPPRESSED);
            } else {
                admit(fresh);
            }
            result.add(fresh);
        }
        return result;
    }

    /** Runs a PENDING notification through the filters and routes it: queue, defer, or suppress. */
    private void admit(Notification n) {
        FilterResult verdict = filters.run(n);
        if (verdict.allowed()) {
            tracker.move(n, Status.QUEUED);
            dispatcher.enqueue(n);
        } else if (verdict.isDeferred()) {
            n.setLastError(verdict.reason());
            n.setDeliverAfter(verdict.deferUntil());
            tracker.move(n, Status.DEFERRED);
            dispatcher.scheduleAt(n, verdict.deferUntil());
        } else {
            n.setLastError(verdict.reason());
            tracker.move(n, Status.SUPPRESSED);
        }
    }

    private String resolveRecipient(String userId, Channel channel) {
        if (contacts == null) return userId;
        return contacts.find(userId).map(c -> c.addressFor(channel)).orElse(null);
    }

    /**
     * Re-activates work left over from a previous run (called automatically at startup).
     * Delivery is at-least-once: a message that was handed to a provider just before a crash,
     * but not yet recorded as SENT, will be sent again. Providers that support idempotency keys
     * should be given the notification id.
     */
    private int recover() {
        int count = 0;
        for (Notification n : new ArrayList<>(repository.findAll())) {
            switch (n.status()) {
                case PENDING -> { admit(n); count++; }
                case QUEUED -> { dispatcher.enqueue(n); count++; }
                case RETRYING -> { tracker.move(n, Status.QUEUED); dispatcher.enqueue(n); count++; }
                case DEFERRED -> { dispatcher.scheduleAt(n, n.deliverAfter()); count++; }
                default -> { }
            }
        }
        for (int i = 0; i < count; i++) metrics.inc("notifications.recovered");
        return count;
    }

    /** Applies a provider delivery receipt (from a webhook). Idempotent and safe against duplicates. */
    public ReceiptResult handleDeliveryReceipt(String notificationId, boolean delivered, String reason) {
        Optional<Notification> found = repository.findById(notificationId);
        if (found.isEmpty()) return ReceiptResult.NOT_FOUND;
        Notification n = found.get();
        Status target = delivered ? Status.DELIVERED : Status.BOUNCED;
        Status current = n.status();
        if (current == target) return ReceiptResult.ALREADY_APPLIED;
        if (!current.canMoveTo(target)) return ReceiptResult.INVALID_STATE;
        if (!delivered && reason != null) n.setLastError(reason);
        try {
            tracker.move(n, target);
        } catch (IllegalStateException lostRace) {
            return n.status() == target ? ReceiptResult.ALREADY_APPLIED : ReceiptResult.INVALID_STATE;
        }
        return ReceiptResult.UPDATED;
    }

    public void addListener(StatusListener listener) { tracker.addListener(listener); }
    public boolean awaitIdle(Duration timeout) { return dispatcher.awaitIdle(timeout); }
    public Metrics metrics() { return metrics; }
    public DeadLetterQueue deadLetters() { return dlq; }
    public NotificationRepository repository() { return repository; }
    public int deferredCount() { return dispatcher.deferredCount(); }

    @Override public void close() { dispatcher.close(); }

    public static Builder builder() { return new Builder(); }

    public static final class Builder {
        private TemplateRepository templates = new InMemoryTemplateRepository();
        private NotificationRepository repository = new InMemoryNotificationRepository();
        private PreferenceRepository preferences = new InMemoryPreferenceRepository();
        private ContactRepository contacts;
        private final ProviderRegistry providers = new ProviderRegistry();
        private RateLimiter rateLimiter;
        private RetryPolicy retryPolicy = RetryPolicy.defaults();
        private int workers = 4;
        private Clock clock = Clock.systemDefaultZone();

        public Builder templates(TemplateRepository t) { this.templates = t; return this; }
        public Builder repository(NotificationRepository r) { this.repository = r; return this; }
        public Builder preferences(PreferenceRepository p) { this.preferences = p; return this; }
        public Builder contacts(ContactRepository c) { this.contacts = c; return this; }
        public Builder provider(ChannelProvider p) { providers.register(p); return this; }
        public Builder rateLimiter(RateLimiter r) { this.rateLimiter = r; return this; }
        public Builder retryPolicy(RetryPolicy r) { this.retryPolicy = r; return this; }
        public Builder workers(int n) { this.workers = n; return this; }
        public Builder clock(Clock c) { this.clock = c; return this; }

        /** Builds the service, starts workers, and recovers any unfinished work found in the repository. */
        public NotificationService build() {
            Metrics metrics = new Metrics();
            StatusTracker tracker = new StatusTracker(metrics, repository);
            DeadLetterQueue dlq = new DeadLetterQueue();

            List<NotificationFilter> chain = new ArrayList<>();
            chain.add(new PreferenceFilter(preferences, clock));
            if (rateLimiter != null) chain.add(new RateLimitFilter(rateLimiter));

            NotificationDispatcher dispatcher =
                    new NotificationDispatcher(workers, providers, retryPolicy, dlq, tracker, metrics, clock);
            dispatcher.start();
            NotificationService svc = new NotificationService(templates, repository, contacts,
                    new FilterChain(chain), dispatcher, tracker, metrics, dlq);
            svc.recover();
            return svc;
        }
    }
}
