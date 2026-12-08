package com.notify.dispatch;

import com.notify.metrics.Metrics;
import com.notify.model.Notification;
import com.notify.model.Status;
import com.notify.provider.ChannelProvider;
import com.notify.provider.ProviderException;
import com.notify.provider.ProviderRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Worker pool that drains a priority queue and sends via providers.
 *
 * Per attempt: try each provider for the channel in order (failover). If all fail and at least one
 * failure was retryable, schedule a retry with backoff. Otherwise (or when attempts run out) the
 * notification goes to the dead-letter queue.
 *
 * Deferred notifications (quiet hours) wait in the scheduler and join the queue when released.
 * Under sustained HIGH-priority load, LOW items can wait indefinitely; add aging if that matters.
 */
public final class NotificationDispatcher implements AutoCloseable {
    private final BlockingQueue<QueueItem> queue = new PriorityBlockingQueue<>();
    private final AtomicLong sequence = new AtomicLong();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger deferred = new AtomicInteger();
    private final ExecutorService workers;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "notify-scheduler");
        t.setDaemon(true);
        return t;
    });
    private final int workerCount;
    private final ProviderRegistry registry;
    private final RetryPolicy retryPolicy;
    private final DeadLetterQueue dlq;
    private final StatusTracker tracker;
    private final Metrics metrics;
    private final Clock clock;

    public NotificationDispatcher(int workerCount, ProviderRegistry registry, RetryPolicy retryPolicy,
                                  DeadLetterQueue dlq, StatusTracker tracker, Metrics metrics, Clock clock) {
        this.workerCount = workerCount;
        this.registry = registry;
        this.retryPolicy = retryPolicy;
        this.dlq = dlq;
        this.tracker = tracker;
        this.metrics = metrics;
        this.clock = clock;
        AtomicInteger n = new AtomicInteger();
        this.workers = Executors.newFixedThreadPool(workerCount, r -> {
            Thread t = new Thread(r, "notify-worker-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
    }

    public void start() {
        for (int i = 0; i < workerCount; i++) workers.submit(this::workLoop);
    }

    /** Adds a QUEUED notification to the work queue. */
    public void enqueue(Notification n) {
        inFlight.incrementAndGet();
        queue.add(new QueueItem(n, sequence.incrementAndGet()));
    }

    /** Holds a DEFERRED notification until {@code when}, then moves it to QUEUED and enqueues it. */
    public void scheduleAt(Notification n, Instant when) {
        deferred.incrementAndGet();
        long delayMs = Math.max(0, Duration.between(clock.instant(), when).toMillis());
        scheduler.schedule(() -> {
            try {
                n.setLastError(null);   // the deferral reason is not an error once the hold is over
                tracker.move(n, Status.QUEUED);
                enqueue(n);
            } finally {
                deferred.decrementAndGet();
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    public int deferredCount() { return deferred.get(); }

    /** Waits until nothing is queued, being sent, or waiting for a retry. Deferred items are not counted. */
    public boolean awaitIdle(Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (inFlight.get() > 0) {
            if (System.nanoTime() > deadline) return false;
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    private void workLoop() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                process(queue.take().notification());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                // Keep the worker alive no matter what.
                System.err.println("Worker error: " + t);
            }
        }
    }

    private void process(Notification n) {
        int attempt = n.incrementAttempts();
        boolean anyRetryable = false;
        String error = "no provider configured for " + n.channel();
        ChannelProvider winner = null;

        for (ChannelProvider p : registry.providersFor(n.channel())) {
            try {
                p.send(n);
                winner = p;
                break;
            } catch (ProviderException e) {
                anyRetryable |= e.isRetryable();
                error = p.name() + ": " + e.getMessage();
                metrics.inc("provider." + p.name() + ".failure");
            } catch (RuntimeException e) {
                anyRetryable = true;
                error = p.name() + ": unexpected " + e;
                metrics.inc("provider." + p.name() + ".failure");
            }
        }

        if (winner != null) {
            n.setProviderUsed(winner.name());
            metrics.inc("provider." + winner.name() + ".success");
            tracker.move(n, Status.SENT);
            inFlight.decrementAndGet();
            return;
        }

        n.setLastError(error);
        if (anyRetryable && retryPolicy.shouldRetry(attempt)) {
            tracker.move(n, Status.RETRYING);
            Duration delay = retryPolicy.delayFor(attempt);
            scheduler.schedule(() -> {
                tracker.move(n, Status.QUEUED);
                queue.add(new QueueItem(n, sequence.incrementAndGet()));
            }, delay.toMillis(), TimeUnit.MILLISECONDS);
        } else {
            tracker.move(n, Status.DEAD_LETTER);
            dlq.add(n);
            inFlight.decrementAndGet();
        }
    }

    @Override public void close() {
        awaitIdle(Duration.ofSeconds(10));
        workers.shutdownNow();
        scheduler.shutdownNow();
    }
}
