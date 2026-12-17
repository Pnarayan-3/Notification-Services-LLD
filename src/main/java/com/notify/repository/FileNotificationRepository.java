package com.notify.repository;

import com.notify.model.Channel;
import com.notify.model.Notification;
import com.notify.model.Priority;
import com.notify.model.Status;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Durable repository backed by an append-only journal (one full snapshot per line; the last line
 * for an id wins on replay). Reads are served from memory; every write is appended and fsynced.
 *
 * A crash can leave a torn final line; it is skipped on load. Snapshots are never rewritten in
 * place, so the file grows with every state change. A production version would compact it
 * periodically, or swap this class for a JDBC repository behind the same interface.
 */
public final class FileNotificationRepository implements NotificationRepository, AutoCloseable {
    private final Map<String, Notification> byKey = new ConcurrentHashMap<>();
    private final Map<String, Notification> byId = new ConcurrentHashMap<>();
    private final Object writeLock = new Object();
    private final FileOutputStream out;
    private final boolean fsync;

    public FileNotificationRepository(Path file) { this(file, true); }

    public FileNotificationRepository(Path file, boolean fsync) {
        this.fsync = fsync;
        try {
            if (Files.exists(file)) load(file);
            this.out = new FileOutputStream(file.toFile(), true);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void load(Path file) throws IOException {
        Map<String, Notification.Snapshot> latest = new HashMap<>();
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        for (String line : lines) {
            try {
                Notification.Snapshot s = decode(line);
                latest.put(s.id(), s);
            } catch (RuntimeException torn) {
                // Partial write from a crash: ignore this line.
            }
        }
        for (Notification.Snapshot s : latest.values()) {
            Notification n = Notification.restore(s);
            byId.put(n.id(), n);
            byKey.put(n.idempotencyKey(), n);
        }
    }

    @Override public Notification saveIfAbsent(Notification n) {
        Notification existing = byKey.putIfAbsent(n.idempotencyKey(), n);
        if (existing != null) return existing;
        byId.put(n.id(), n);
        append(n);
        return n;
    }

    @Override public void update(Notification n) { append(n); }

    private void append(Notification n) {
        byte[] bytes = (encode(n.snapshot()) + "\n").getBytes(StandardCharsets.UTF_8);
        synchronized (writeLock) {
            try {
                out.write(bytes);
                if (fsync) out.getFD().sync();
            } catch (IOException e) {
                throw new UncheckedIOException("Journal write failed", e);
            }
        }
    }

    @Override public Optional<Notification> findById(String id) { return Optional.ofNullable(byId.get(id)); }

    @Override public Collection<Notification> findByStatus(Status status) {
        return byId.values().stream().filter(n -> n.status() == status).toList();
    }

    @Override public Collection<Notification> findAll() { return byId.values(); }

    @Override public void close() {
        synchronized (writeLock) {
            try { out.close(); } catch (IOException e) { throw new UncheckedIOException(e); }
        }
    }

    // ---- line format: 14 tab-separated fields, each "-" (null) or "+" followed by an escaped value ----

    private static String encode(Notification.Snapshot s) {
        String[] f = {
            s.id(), s.idempotencyKey(), s.userId(), s.recipient(), s.channel().name(), s.priority().name(),
            s.subject(), s.body(), s.createdAt().toString(), s.status().name(), Integer.toString(s.attempts()),
            s.lastError(), s.providerUsed(), s.deliverAfter() == null ? null : s.deliverAfter().toString()
        };
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < f.length; i++) {
            if (i > 0) sb.append('\t');
            sb.append(f[i] == null ? "-" : "+" + escape(f[i]));
        }
        return sb.toString();
    }

    private static Notification.Snapshot decode(String line) {
        String[] f = line.split("\t", -1);
        if (f.length != 14) throw new IllegalArgumentException("bad field count");
        String[] v = new String[14];
        for (int i = 0; i < 14; i++) {
            if (f[i].equals("-")) v[i] = null;
            else if (f[i].startsWith("+")) v[i] = unescape(f[i].substring(1));
            else throw new IllegalArgumentException("bad field");
        }
        return new Notification.Snapshot(v[0], v[1], v[2], v[3], Channel.valueOf(v[4]), Priority.valueOf(v[5]),
                v[6], v[7], Instant.parse(v[8]), Status.valueOf(v[9]), Integer.parseInt(v[10]),
                v[11], v[12], v[13] == null ? null : Instant.parse(v[13]));
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r");
    }

    private static String unescape(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\') { sb.append(c); continue; }
            if (++i >= s.length()) throw new IllegalArgumentException("dangling escape");
            switch (s.charAt(i)) {
                case '\\' -> sb.append('\\');
                case 't' -> sb.append('\t');
                case 'n' -> sb.append('\n');
                case 'r' -> sb.append('\r');
                default -> throw new IllegalArgumentException("bad escape");
            }
        }
        return sb.toString();
    }
}
