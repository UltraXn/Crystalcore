package com.crystaltides.core.metrics;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/**
 * Serves {@code GET /metrics} behind a bearer token. The body supplier returns null until the
 * first snapshot exists, which is answered with 503.
 */
public final class MetricsEndpoint {

    private static final String PATH = "/metrics";

    private final HttpServer server;
    private final ExecutorService executor;
    private final byte[] expectedAuthorization;
    private final Supplier<String> body;

    public MetricsEndpoint(InetSocketAddress address, String token, Supplier<String> body) throws IOException {
        this.expectedAuthorization = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
        this.body = body;
        this.server = HttpServer.create(address, 0);
        this.executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "CrystalCore-Metrics");
            thread.setDaemon(true);
            return thread;
        });
        server.setExecutor(executor);
        server.createContext(PATH, this::handle);
    }

    public void start() {
        server.start();
    }

    public void stop() {
        server.stop(0);
        executor.shutdownNow();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    boolean isAuthorized(String authorizationHeader) {
        return authorizationHeader != null
                && MessageDigest.isEqual(authorizationHeader.getBytes(StandardCharsets.UTF_8), expectedAuthorization);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            int status = statusFor(exchange);
            if (status != 200) {
                if (status == 401) {
                    exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
                }
                exchange.sendResponseHeaders(status, -1);
                return;
            }
            String text = body.get();
            if (text == null) {
                exchange.sendResponseHeaders(503, -1);
                return;
            }
            byte[] payload = text.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", PrometheusFormatter.CONTENT_TYPE);
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream response = exchange.getResponseBody()) {
                response.write(payload);
            }
        } finally {
            exchange.close();
        }
    }

    private int statusFor(HttpExchange exchange) {
        if (!PATH.equals(exchange.getRequestURI().getPath())) {
            return 404;
        }
        if (!"GET".equals(exchange.getRequestMethod())) {
            return 405;
        }
        return isAuthorized(exchange.getRequestHeaders().getFirst("Authorization")) ? 200 : 401;
    }
}
