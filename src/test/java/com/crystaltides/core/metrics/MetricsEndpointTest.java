package com.crystaltides.core.metrics;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MetricsEndpointTest {

    private static final String TOKEN = "0123456789abcdef0123456789abcdef";

    private final HttpClient client = HttpClient.newHttpClient();
    private final AtomicReference<String> body = new AtomicReference<>("crystaltides_tps 20.0\n");
    private MetricsEndpoint endpoint;

    @AfterEach
    void tearDown() {
        if (endpoint != null) {
            endpoint.stop();
        }
    }

    private HttpResponse<String> send(String path, String method, String authorization) throws Exception {
        if (endpoint == null) {
            endpoint = new MetricsEndpoint(new InetSocketAddress("127.0.0.1", 0), TOKEN, body::get);
            endpoint.start();
        }
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + endpoint.port() + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    @DisplayName("Con el token correcto devuelve 200 y el formato de texto de Prometheus")
    void testServesMetricsWithValidToken() throws Exception {
        HttpResponse<String> response = send("/metrics", "GET", "Bearer " + TOKEN);

        assertEquals(200, response.statusCode());
        assertEquals("crystaltides_tps 20.0\n", response.body());
        assertEquals(PrometheusFormatter.CONTENT_TYPE, response.headers().firstValue("Content-Type").orElse(""));
    }

    @Test
    @DisplayName("Sin token o con uno incorrecto responde 401 sin cuerpo")
    void testRejectsMissingOrWrongToken() throws Exception {
        HttpResponse<String> missing = send("/metrics", "GET", null);
        assertEquals(401, missing.statusCode());
        assertEquals("Bearer", missing.headers().firstValue("WWW-Authenticate").orElse(""));
        assertTrue(missing.body().isEmpty());

        assertEquals(401, send("/metrics", "GET", "Bearer " + TOKEN + "x").statusCode());
        assertEquals(401, send("/metrics", "GET", TOKEN).statusCode(), "falta el esquema Bearer");
    }

    @Test
    @DisplayName("Solo sirve GET /metrics: otras rutas dan 404 y otros métodos 405")
    void testOnlyServesGetMetrics() throws Exception {
        assertEquals(404, send("/metricsx", "GET", "Bearer " + TOKEN).statusCode());
        assertEquals(405, send("/metrics", "POST", "Bearer " + TOKEN).statusCode());
    }

    @Test
    @DisplayName("Antes del primer snapshot responde 503")
    void testServiceUnavailableWithoutSnapshot() throws Exception {
        body.set(null);
        assertEquals(503, send("/metrics", "GET", "Bearer " + TOKEN).statusCode());
    }

    @Test
    @DisplayName("isAuthorized compara la cabecera completa")
    void testIsAuthorized() throws IOException {
        endpoint = new MetricsEndpoint(new InetSocketAddress("127.0.0.1", 0), TOKEN, body::get);

        assertTrue(endpoint.isAuthorized("Bearer " + TOKEN));
        assertFalse(endpoint.isAuthorized(null));
        assertFalse(endpoint.isAuthorized("bearer " + TOKEN));
        assertFalse(endpoint.isAuthorized(""));
    }
}
