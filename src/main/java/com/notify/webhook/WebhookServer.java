package com.notify.webhook;

import com.notify.service.NotificationService;
import com.notify.service.ReceiptResult;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Receives provider delivery receipts over HTTP.
 *
 *   POST /webhooks/delivery      body (form-encoded): id=<notificationId>&status=delivered|bounced[&reason=...]
 *   header X-Webhook-Secret      required when a secret is configured
 *
 * 200 = applied or duplicate, 400 = malformed, 401 = bad secret, 404 = unknown id, 409 = invalid state.
 * Providers retry non-2xx responses, which is why duplicates return 200.
 */
public final class WebhookServer implements AutoCloseable {
    private final HttpServer server;
    private final NotificationService service;
    private final String secret;
    private final ExecutorService executor = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "notify-webhook");
        t.setDaemon(true);
        return t;
    });

    public WebhookServer(NotificationService service, int port, String secret) throws IOException {
        this.service = service;
        this.secret = secret;
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        this.server.setExecutor(executor);
        this.server.createContext("/webhooks/delivery", this::handle);
        this.server.start();
    }

    public int port() { return server.getAddress().getPort(); }

    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            if (!"POST".equals(ex.getRequestMethod())) { reply(ex, 405, "method not allowed"); return; }
            if (secret != null && !constantTimeEquals(secret, ex.getRequestHeaders().getFirst("X-Webhook-Secret"))) {
                reply(ex, 401, "unauthorized");
                return;
            }
            Map<String, String> form = parseForm(readBody(ex.getRequestBody()));
            String id = form.get("id");
            String status = form.get("status");
            if (id == null || status == null || !(status.equals("delivered") || status.equals("bounced"))) {
                reply(ex, 400, "need id and status=delivered|bounced");
                return;
            }
            ReceiptResult r = service.handleDeliveryReceipt(id, status.equals("delivered"), form.get("reason"));
            switch (r) {
                case UPDATED, ALREADY_APPLIED -> reply(ex, 200, r.name());
                case NOT_FOUND -> reply(ex, 404, r.name());
                case INVALID_STATE -> reply(ex, 409, r.name());
            }
        }
    }

    private static String readBody(InputStream in) throws IOException {
        return new String(in.readNBytes(64 * 1024), StandardCharsets.UTF_8);
    }

    private static Map<String, String> parseForm(String body) {
        Map<String, String> out = new HashMap<>();
        for (String pair : body.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            String k = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
            String v = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            out.put(k, v);
        }
        return out;
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static void reply(HttpExchange ex, int code, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(code, bytes.length);
        ex.getResponseBody().write(bytes);
    }

    @Override public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
