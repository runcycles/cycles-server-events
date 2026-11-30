package io.runcycles.events.transport.webhook;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.sun.net.httpserver.HttpServer;
import io.runcycles.events.model.Delivery;
import io.runcycles.events.model.Event;
import io.runcycles.events.model.EventCategory;
import io.runcycles.events.model.Subscription;
import io.runcycles.events.model.WebhookStatus;
import io.runcycles.events.transport.TransportResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class WebhookTransportTest {

    private static final List<java.net.InetAddress> LOOPBACK = List.of(java.net.InetAddress.getLoopbackAddress());
    private HttpServer server;
    private int port;
    private WebhookTransport transport;
    private ObjectMapper objectMapper;
    private PayloadSigner payloadSigner;
    private TraceContext traceContext;

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();
        objectMapper.registerModule(new JavaTimeModule());
        objectMapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        payloadSigner = new PayloadSigner();
        traceContext = new TraceContext();

        server = HttpServer.create(new InetSocketAddress(0), 0);
        port = server.getAddress().getPort();
        server.start();

        transport = new WebhookTransport(objectMapper, payloadSigner, traceContext, 5, 2, null);
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    private Event testEvent() {
        return Event.builder()
                .eventId("evt-1")
                .eventType("tenant.created")
                .category("tenant")
                .timestamp(Instant.parse("2026-01-01T00:00:00Z"))
                .tenantId("t-1")
                .source("admin")
                .build();
    }

    private Subscription testSubscription(String path) {
        return Subscription.builder()
                .subscriptionId("sub-1")
                .tenantId("t-1")
                .url("http://localhost:" + port + path)
                .status(WebhookStatus.ACTIVE)
                .eventTypes(List.of("tenant.created"))
                .build();
    }

    @Test
    void type_returnsWebhook() {
        assertThat(transport.type()).isEqualTo("webhook");
    }

    @Test
    void deliver_success_200() {
        server.createContext("/ok", exchange -> {
            exchange.sendResponseHeaders(200, 2);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write("OK".getBytes());
            }
        });

        TransportResult result = transport.deliver(testEvent(), testSubscription("/ok"), null, null, LOOPBACK);

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getStatusCode()).isEqualTo(200);
        assertThat(result.getLatencyMs()).isGreaterThanOrEqualTo(0);
        assertThat(result.getErrorMessage()).isNull();
    }

    @Test
    void deliver_success_201() {
        server.createContext("/created", exchange -> {
            exchange.sendResponseHeaders(201, -1);
            exchange.close();
        });

        TransportResult result = transport.deliver(testEvent(), testSubscription("/created"), null, null, LOOPBACK);

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getStatusCode()).isEqualTo(201);
    }

    @Test
    void deliver_failure_400() {
        server.createContext("/bad", exchange -> {
            exchange.sendResponseHeaders(400, -1);
            exchange.close();
        });

        TransportResult result = transport.deliver(testEvent(), testSubscription("/bad"), null, null, LOOPBACK);

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getStatusCode()).isEqualTo(400);
        assertThat(result.getErrorMessage()).isEqualTo("HTTP 400");
    }

    @Test
    void deliver_failure_500() {
        server.createContext("/error", exchange -> {
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });

        TransportResult result = transport.deliver(testEvent(), testSubscription("/error"), null, null, LOOPBACK);

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getStatusCode()).isEqualTo(500);
    }

    @Test
    void deliver_redirectIsOutsideSuccessRange() {
        server.createContext("/redirect", exchange -> {
            exchange.sendResponseHeaders(300, -1);
            exchange.close();
        });

        TransportResult result = transport.deliver(testEvent(), testSubscription("/redirect"), null, null, LOOPBACK);

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getStatusCode()).isEqualTo(300);
    }

    @Test
    void deliver_withSigningSecret_validSignature() {
        String secret = "test-secret";
        AtomicReference<String> capturedSignature = new AtomicReference<>();
        AtomicReference<String> capturedBody = new AtomicReference<>();

        server.createContext("/signed", exchange -> {
            capturedSignature.set(exchange.getRequestHeaders().getFirst("X-Cycles-Signature"));
            byte[] body = exchange.getRequestBody().readAllBytes();
            capturedBody.set(new String(body, StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(200, 2);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write("OK".getBytes());
            }
        });

        TransportResult result = transport.deliver(testEvent(), testSubscription("/signed"), secret, null, LOOPBACK);

        assertThat(result.isSuccess()).isTrue();
        assertThat(capturedSignature.get()).isNotNull();
        // Verify the signature matches what PayloadSigner would produce
        String expectedSig = payloadSigner.sign(capturedBody.get(), secret);
        assertThat(capturedSignature.get()).isEqualTo(expectedSig);
    }

    @Test
    void deliver_withoutSigningSecret_noSignatureHeader() {
        AtomicReference<String> capturedSignature = new AtomicReference<>("NOT_SET");

        server.createContext("/unsigned", exchange -> {
            capturedSignature.set(exchange.getRequestHeaders().getFirst("X-Cycles-Signature"));
            exchange.sendResponseHeaders(200, 2);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write("OK".getBytes());
            }
        });

        transport.deliver(testEvent(), testSubscription("/unsigned"), null, null, LOOPBACK);

        assertThat(capturedSignature.get()).isNull();
    }

    @Test
    void deliver_withBlankSigningSecret_noSignatureHeader() {
        AtomicReference<String> capturedSignature = new AtomicReference<>("NOT_SET");

        server.createContext("/blank", exchange -> {
            capturedSignature.set(exchange.getRequestHeaders().getFirst("X-Cycles-Signature"));
            exchange.sendResponseHeaders(200, 2);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write("OK".getBytes());
            }
        });

        transport.deliver(testEvent(), testSubscription("/blank"), "   ", null, LOOPBACK);

        assertThat(capturedSignature.get()).isNull();
    }

    @Test
    void deliver_setsStandardHeaders() {
        ConcurrentHashMap<String, String> capturedHeaders = new ConcurrentHashMap<>();

        server.createContext("/headers", exchange -> {
            capturedHeaders.put("Content-Type", exchange.getRequestHeaders().getFirst("Content-Type"));
            capturedHeaders.put("User-Agent", exchange.getRequestHeaders().getFirst("User-Agent"));
            capturedHeaders.put("X-Cycles-Event-Id", exchange.getRequestHeaders().getFirst("X-Cycles-Event-Id"));
            capturedHeaders.put("X-Cycles-Event-Type", exchange.getRequestHeaders().getFirst("X-Cycles-Event-Type"));
            exchange.sendResponseHeaders(200, 2);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write("OK".getBytes());
            }
        });

        transport.deliver(testEvent(), testSubscription("/headers"), null, null, LOOPBACK);

        assertThat(capturedHeaders.get("Content-Type")).isEqualTo("application/json");
        assertThat(capturedHeaders.get("User-Agent")).startsWith("cycles-server-events/");
        assertThat(capturedHeaders.get("X-Cycles-Event-Id")).isEqualTo("evt-1");
        assertThat(capturedHeaders.get("X-Cycles-Event-Type")).isEqualTo("tenant.created");
    }

    @Test
    void deliver_withCustomHeaders() {
        AtomicReference<String> capturedCustom = new AtomicReference<>();

        server.createContext("/custom", exchange -> {
            capturedCustom.set(exchange.getRequestHeaders().getFirst("X-Custom-Header"));
            exchange.sendResponseHeaders(200, 2);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write("OK".getBytes());
            }
        });

        Subscription sub = testSubscription("/custom");
        sub.setHeaders(Map.of("X-Custom-Header", "custom-value"));

        transport.deliver(testEvent(), sub, null, null, LOOPBACK);

        assertThat(capturedCustom.get()).isEqualTo("custom-value");
    }

    @Test
    void deliver_customHeadersCannotDuplicateReservedHeaders() {
        AtomicReference<List<String>> capturedContentType = new AtomicReference<>();
        AtomicReference<List<String>> capturedSignature = new AtomicReference<>();
        AtomicReference<String> capturedCustom = new AtomicReference<>();

        server.createContext("/reserved", exchange -> {
            capturedContentType.set(exchange.getRequestHeaders().get("Content-Type"));
            capturedSignature.set(exchange.getRequestHeaders().get("X-Cycles-Signature"));
            capturedCustom.set(exchange.getRequestHeaders().getFirst("X-Custom-Header"));
            exchange.sendResponseHeaders(200, 2);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write("OK".getBytes());
            }
        });

        Subscription sub = testSubscription("/reserved");
        sub.setHeaders(Map.of(
                "content-type", "text/plain",
                "X-Cycles-Signature", "sha256=attacker",
                "X-Custom-Header", "custom-value"));

        transport.deliver(testEvent(), sub, "real-secret", null, LOOPBACK);

        assertThat(capturedContentType.get()).containsExactly("application/json");
        assertThat(capturedSignature.get()).hasSize(1);
        assertThat(capturedSignature.get().getFirst()).isNotEqualTo("sha256=attacker");
        assertThat(capturedCustom.get()).isEqualTo("custom-value");
    }

    @Test
    @org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
    void invalidCustomHeaderKeepsItsValueOutOfDiagnostics(org.springframework.boot.test.system.CapturedOutput output) {
        Subscription sub = testSubscription("/headers");
        sub.setHeaders(Map.of("Authorization", "private-value\n"));
        TransportResult result = transport.deliver(testEvent(), sub, null, null, LOOPBACK);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.wasDispatched()).isFalse();
        assertThat(result.getErrorMessage()).isEqualTo("Invalid custom webhook header: Authorization");
        assertThat(output.getAll()).contains("Invalid custom webhook header: Authorization")
                .doesNotContain("private-value");
    }

    @Test
    void missingResponseHeadersTimeOut() {
        var release = new CountDownLatch(1);
        server.createContext("/no-headers", exchange -> {
            try (exchange) {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        var shortDeadline = new WebhookTransport(objectMapper, payloadSigner, traceContext, 1, 1, null);
        try {
            var result = shortDeadline.deliver(testEvent(), testSubscription("/no-headers"), null, null, LOOPBACK);
            assertThat(result.getStatusCode()).isZero();
            assertThat(result.getErrorMessage()).isEqualTo("Webhook response timed out");
            assertThat(result.wasDispatched()).isTrue();
        } finally {
            release.countDown();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {200, 503})
    void finalStatusIsAvailableWhileResponseBodyIsStalled(int status) throws Exception {
        var releaseBody = new CountDownLatch(1);
        var headersSent = new CountDownLatch(1);
        server.createContext("/slow-body", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(status, 2);
                headersSent.countDown();
                releaseBody.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        var shortDeadline = new WebhookTransport(objectMapper, payloadSigner, traceContext, 1, 1, null);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var result = executor.submit(() -> shortDeadline.deliver(
                    testEvent(), testSubscription("/slow-body"), null, null, LOOPBACK));
            try {
                assertThat(headersSent.await(3, TimeUnit.SECONDS)).isTrue();
                var delivery = result.get(3, TimeUnit.SECONDS);
                assertThat(delivery.getStatusCode()).isEqualTo(status);
                assertThat(delivery.isSuccess()).isEqualTo(status == 200);
            } finally {
                releaseBody.countDown();
            }
        }
    }

    @Test
    void connectsToApprovedAddressWhileKeepingTheSubscriptionHost() {
        var seenHost = new AtomicReference<String>();
        server.createContext("/pinned", exchange -> {
            seenHost.set(exchange.getRequestHeaders().getFirst("Host"));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        var sub = testSubscription("/pinned");
        sub.setUrl("http://approved.invalid:" + port + "/pinned");
        var result = transport.deliver(testEvent(), sub, null, null, LOOPBACK);
        assertThat(result.getStatusCode()).isEqualTo(204);
        assertThat(seenHost.get()).isEqualTo("approved.invalid:" + port);
        assertThat(transport.deliver(testEvent(), sub, null, null, List.of()).wasDispatched()).isFalse();
    }

    @Test
    void numericOriginsMustMatchAnApprovedAddress() throws Exception {
        var sub = testSubscription("/literal");
        var different = List.of(java.net.InetAddress.getByName("192.0.2.7"));
        for (String literal : List.of("127.0.0.1", "[::1]")) {
            sub.setUrl("http://" + literal + ":" + port + "/literal");
            var result = transport.deliver(testEvent(), sub, null, null, different);
            assertThat(result.getErrorMessage()).contains("approved destination");
            assertThat(result.wasDispatched()).isFalse();
        }
        server.createContext("/literal", exchange -> {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        sub.setUrl("http://127.0.0.1:" + port + "/literal");
        assertThat(transport.deliver(testEvent(), sub, null, null, LOOPBACK).isSuccess()).isTrue();
    }

    @Test
    void twoPostsForTheSameDeliveryUseThePersistedTraceAndFreshSpans() {
        var traces = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var parents = new java.util.concurrent.CopyOnWriteArrayList<String>();
        server.createContext("/retry", exchange -> {
            traces.add(exchange.getRequestHeaders().getFirst("X-Cycles-Trace-Id"));
            parents.add(exchange.getRequestHeaders().getFirst("traceparent"));
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        var delivery = Delivery.builder().traceId("a".repeat(32)).build();
        for (int attempt = 0; attempt < 2; attempt++) {
            assertThat(transport.deliver(testEvent(), testSubscription("/retry"), "test", delivery, LOOPBACK)
                    .getStatusCode()).isEqualTo(503);
        }
        assertThat(traces).containsExactly(delivery.getTraceId(), delivery.getTraceId());
        assertThat(parents).doesNotHaveDuplicates();
    }

    @Test
    void deliver_connectionRefused() {
        Subscription sub = Subscription.builder()
                .subscriptionId("sub-1")
                .url("http://localhost:1") // port 1 — connection refused
                .status(WebhookStatus.ACTIVE)
                .build();

        TransportResult result = transport.deliver(testEvent(), sub, null, null, LOOPBACK);

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getStatusCode()).isEqualTo(0);
        assertThat(result.wasDispatched()).isFalse();
        // Error message may be null or contain connection error details depending on JDK
        assertThat(result.getLatencyMs()).isGreaterThanOrEqualTo(0);
    }

    @Test
    void deliver_nullHeaders_noException() {
        server.createContext("/null-headers", exchange -> {
            exchange.sendResponseHeaders(200, 2);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write("OK".getBytes());
            }
        });

        Subscription sub = testSubscription("/null-headers");
        sub.setHeaders(null);

        TransportResult result = transport.deliver(testEvent(), sub, null, null, LOOPBACK);

        assertThat(result.isSuccess()).isTrue();
    }

    @Test
    void deliver_withTraceId_propagatesHeader() {
        ConcurrentHashMap<String, String> captured = new ConcurrentHashMap<>();

        server.createContext("/trace", exchange -> {
            captured.put("X-Cycles-Trace-Id", exchange.getRequestHeaders().getFirst("X-Cycles-Trace-Id"));
            captured.put("traceparent", exchange.getRequestHeaders().getFirst("traceparent"));
            exchange.sendResponseHeaders(200, 2);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write("OK".getBytes());
            }
        });

        Event e = testEvent();
        e.setTraceId("0123456789abcdef0123456789abcdef");

        transport.deliver(e, testSubscription("/trace"), null, null, LOOPBACK);

        assertThat(captured.get("X-Cycles-Trace-Id")).isEqualTo("0123456789abcdef0123456789abcdef");
        assertThat(captured.get("traceparent"))
                .matches("^00-0123456789abcdef0123456789abcdef-[0-9a-f]{16}-01$");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"00000000000000000000000000000000", "invalid"})
    void deliver_withUnusableTraceId_mintsMatchingHeadersAndBody(String sourceId) {
        ConcurrentHashMap<String, String> captured = new ConcurrentHashMap<>();

        server.createContext("/mint", exchange -> {
            captured.put("body", new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            captured.put("signature", exchange.getRequestHeaders().getFirst("X-Cycles-Signature"));
            captured.put("X-Cycles-Trace-Id", exchange.getRequestHeaders().getFirst("X-Cycles-Trace-Id"));
            captured.put("traceparent", exchange.getRequestHeaders().getFirst("traceparent"));
            exchange.sendResponseHeaders(200, 2);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write("OK".getBytes());
            }
        });

        Event event = testEvent().withTraceId(sourceId);
        var delivery = Delivery.builder().traceparentInboundValid(true).traceFlags("00").build();
        assertThat(transport.deliver(event, testSubscription("/mint"), "test-secret", delivery, LOOPBACK).isSuccess()).isTrue();
        assertThat(event.getTraceId()).isEqualTo(sourceId);

        assertThat(captured.get("X-Cycles-Trace-Id")).matches("^[0-9a-f]{32}$");
        assertThat(captured.get("traceparent")).matches("^00-[0-9a-f]{32}-[0-9a-f]{16}-01$");
        // And the trace-id inside the traceparent matches the header
        String hdr = captured.get("X-Cycles-Trace-Id");
        assertThat(hdr).isNotEqualTo("00000000000000000000000000000000");
        assertThat(captured.get("body")).contains("\"trace_id\":\"" + hdr + "\"");
        assertThat(captured.get("signature")).isEqualTo(payloadSigner.sign(captured.get("body"), "test-secret"));
        assertThat(captured.get("traceparent")).startsWith("00-" + hdr + "-");
    }

    @Test
    void deliver_withRequestId_propagatesHeader() {
        AtomicReference<String> captured = new AtomicReference<>("NOT_SET");

        server.createContext("/req", exchange -> {
            captured.set(exchange.getRequestHeaders().getFirst("X-Request-Id"));
            exchange.sendResponseHeaders(200, 2);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write("OK".getBytes());
            }
        });

        Event e = testEvent();
        e.setRequestId("req-abc-123");

        transport.deliver(e, testSubscription("/req"), null, null, LOOPBACK);

        assertThat(captured.get()).isEqualTo("req-abc-123");
    }

    @Test
    void deliver_withoutRequestId_noHeader() {
        AtomicReference<String> captured = new AtomicReference<>("NOT_SET");

        server.createContext("/no-req", exchange -> {
            captured.set(exchange.getRequestHeaders().getFirst("X-Request-Id"));
            exchange.sendResponseHeaders(200, 2);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write("OK".getBytes());
            }
        });

        transport.deliver(testEvent(), testSubscription("/no-req"), null, null, LOOPBACK);

        assertThat(captured.get()).isNull();
    }

    @Test
    void deliver_blankRequestId_noHeader() {
        AtomicReference<String> captured = new AtomicReference<>("NOT_SET");
        server.createContext("/blank-req", exchange -> {
            captured.set(exchange.getRequestHeaders().getFirst("X-Request-Id"));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        Event event = testEvent();
        event.setRequestId(" ");

        transport.deliver(event, testSubscription("/blank-req"), null, null, LOOPBACK);

        assertThat(captured.get()).isNull();
    }

    @Test
    void deliverNullInputsReturnsFailureWithNullSafeDiagnostics() {
        TransportResult result = transport.deliver(null, null, null, null, LOOPBACK);

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getStatusCode()).isZero();
    }

    @Test
    void interruptedDeliveryRestoresInterruptFlag() {
        Thread.currentThread().interrupt();
        try {
            TransportResult result = transport.deliver(
                    testEvent(), testSubscription("/interrupted"), null, Delivery.builder().build(), LOOPBACK);

            assertThat(result.isSuccess()).isFalse();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void deliver_withDeliveryTraceFlags_honorsInboundSampling() {
        // Spec v0.1.25.28: when the originating HTTP request presented a
        // valid traceparent, the dispatcher MUST preserve its trace-flags
        // byte on the outbound traceparent instead of defaulting to 01.
        AtomicReference<String> captured = new AtomicReference<>();

        server.createContext("/flags-honor", exchange -> {
            captured.set(exchange.getRequestHeaders().getFirst("traceparent"));
            exchange.sendResponseHeaders(200, 2);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write("OK".getBytes());
            }
        });

        Event e = testEvent();
        e.setTraceId("0123456789abcdef0123456789abcdef");
        Delivery delivery = Delivery.builder()
                .traceparentInboundValid(Boolean.TRUE)
                .traceFlags("00") // upstream explicitly chose sampled=0
                .build();

        transport.deliver(e, testSubscription("/flags-honor"), null, delivery, LOOPBACK);

        assertThat(captured.get())
                .matches("^00-0123456789abcdef0123456789abcdef-[0-9a-f]{16}-00$");
    }

    @Test
    void deliver_withInboundInvalid_defaultsTo01() {
        // traceparent_inbound_valid=false → trace_flags must be ignored;
        // the dispatcher defaults to 01.
        AtomicReference<String> captured = new AtomicReference<>();

        server.createContext("/flags-default", exchange -> {
            captured.set(exchange.getRequestHeaders().getFirst("traceparent"));
            exchange.sendResponseHeaders(200, 2);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write("OK".getBytes());
            }
        });

        Event e = testEvent();
        e.setTraceId("0123456789abcdef0123456789abcdef");
        Delivery delivery = Delivery.builder()
                .traceparentInboundValid(Boolean.FALSE)
                .traceFlags("00") // MUST be ignored because inbound was invalid
                .build();

        transport.deliver(e, testSubscription("/flags-default"), null, delivery, LOOPBACK);

        assertThat(captured.get()).endsWith("-01");
    }

    @Test
    void deliver_nullDelivery_defaultsTo01() {
        // Ad-hoc delivery paths (e.g., webhook test POST) may pass null.
        AtomicReference<String> captured = new AtomicReference<>();

        server.createContext("/null-delivery", exchange -> {
            captured.set(exchange.getRequestHeaders().getFirst("traceparent"));
            exchange.sendResponseHeaders(200, 2);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write("OK".getBytes());
            }
        });

        transport.deliver(testEvent(), testSubscription("/null-delivery"), null, null, LOOPBACK);

        assertThat(captured.get()).endsWith("-01");
    }
}
