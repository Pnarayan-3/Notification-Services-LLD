package com.notify.provider;

import com.notify.model.Channel;
import com.notify.model.Notification;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/** Fake vendor for demos and tests: records what it "sent", can be told to fail, and can be gated. */
public final class InMemoryProvider implements ChannelProvider {
    private final Channel channel;
    private final String name;
    private final boolean verbose;
    private final List<Notification> sent = new CopyOnWriteArrayList<>();
    private final AtomicInteger failuresRemaining = new AtomicInteger();
    private final AtomicInteger entered = new AtomicInteger();
    private volatile boolean failuresRetryable = true;
    private volatile CountDownLatch gate;

    public InMemoryProvider(Channel channel, String name, boolean verbose) {
        this.channel = channel;
        this.name = name;
        this.verbose = verbose;
    }
    
    public InMemoryProvider(Channel channel, String name) { this(channel, name, false); }

    public InMemoryProvider failNext(int times, boolean retryable) {
        failuresRetryable = retryable;
        failuresRemaining.set(times);
        return this;
    }

    public InMemoryProvider alwaysFail(boolean retryable) { return failNext(Integer.MAX_VALUE, retryable); }

    /** Makes every send block until the latch opens (lets tests control worker timing). */
    public InMemoryProvider gatedBy(CountDownLatch latch) { this.gate = latch; return this; }

    /** How many sends have started (including ones blocked at the gate). */
    public int entered() { return entered.get(); }

    public List<Notification> sent() { return sent; }

    @Override public Channel channel() { return channel; }
    @Override public String name() { return name; }

    @Override public void send(Notification n) throws ProviderException {
        entered.incrementAndGet();
        CountDownLatch g = gate;
        if (g != null) {
            try {
                g.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ProviderException(name + " interrupted", true);
            }
        }
        if (failuresRemaining.getAndUpdate(v -> v > 0 ? v - 1 : 0) > 0) {
            throw new ProviderException(name + " simulated failure", failuresRetryable);
        }
        sent.add(n);
        if (verbose) {
            System.out.printf("    [%s] -> %s | %s | %s%n", name, n.recipient(), n.subject(), n.body());
        }
    }
}
