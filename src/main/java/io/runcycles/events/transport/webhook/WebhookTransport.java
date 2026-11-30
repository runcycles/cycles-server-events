package io.runcycles.events.transport.webhook;

import static io.runcycles.events.logging.LogSanitizer.safe;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.runcycles.events.model.Delivery;
import io.runcycles.events.model.Event;
import io.runcycles.events.model.Subscription;
import io.runcycles.events.transport.Transport;
import io.runcycles.events.transport.TransportResult;
import okhttp3.Dns;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okio.BufferedSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.info.BuildProperties;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public class WebhookTransport implements Transport {

    private static final Logger LOG = LoggerFactory.getLogger(WebhookTransport.class);
    private static final Set<String> RESERVED_HEADERS = Set.of(
            "content-type",
            "user-agent",
            "x-cycles-event-id",
            "x-cycles-event-type",
            "x-cycles-trace-id",
            "x-cycles-signature",
            "x-request-id",
            "traceparent", "host", "content-length", "transfer-encoding", "connection", "expect", "upgrade", "proxy-authorization");

    private final ObjectMapper objectMapper;
    private final PayloadSigner payloadSigner;
    private final TraceContext traceContext;
    private final OkHttpClient httpClient;
    private final String userAgent;


    public WebhookTransport(ObjectMapper objectMapper, PayloadSigner payloadSigner,
                            TraceContext traceContext,
                            @Value("${dispatch.http.timeout-seconds:30}") int timeoutSeconds,
                            @Value("${dispatch.http.connect-timeout-seconds:5}") int connectTimeoutSeconds,
                            @Autowired(required = false) BuildProperties buildProperties) {
        this.objectMapper = objectMapper;
        this.payloadSigner = payloadSigner;
        this.traceContext = traceContext;
        this.httpClient = new OkHttpClient.Builder()
                .protocols(List.of(Protocol.HTTP_1_1))
                .proxy(Proxy.NO_PROXY)
                .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                .connectTimeout(connectTimeoutSeconds, TimeUnit.SECONDS)
                .callTimeout(timeoutSeconds, TimeUnit.SECONDS)
                .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
                .writeTimeout(timeoutSeconds, TimeUnit.SECONDS)
                .build();
        String version = buildProperties != null ? buildProperties.getVersion() : "dev";
        this.userAgent = "cycles-server-events/" + version;
    }

    @Override
    public String type() {
        return "webhook";
    }

    @Override
    public TransportResult deliver(Event event, Subscription subscription, String signingSecret, Delivery delivery,
                                   List<InetAddress> approvedAddresses) {
        var bodyStarted = new AtomicBoolean();
        long start = System.currentTimeMillis();
        URI targetUri = null;
        String traceId = null;
        try {
            traceId = delivery != null && TraceContext.isValidTraceId(delivery.getTraceId())
                    ? delivery.getTraceId() : traceContext.resolveOrMintTraceId(event);
            String payload = objectMapper.writeValueAsString(event.withTraceId(traceId));
            targetUri = URI.create(subscription.getUrl());
            // Preserve inbound sampling decision when the originating HTTP
            // request carried a valid traceparent; otherwise the spec
            // requires defaulting to "01" (sampled). See cycles-protocol-v0
            // §CORRELATION AND TRACING, cycles-governance-admin v0.1.25.28.
            String traceFlags = (delivery != null
                    && traceId.equals(event.getTraceId())
                    && Boolean.TRUE.equals(delivery.getTraceparentInboundValid()))
                    ? delivery.getTraceFlags() : null;
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            RequestBody body = new RequestBody() {
                public MediaType contentType() { return MediaType.get("application/json"); }
                public long contentLength() { return bytes.length; }
                public boolean isOneShot() { return true; }
                public void writeTo(BufferedSink sink) throws IOException {
                    bodyStarted.set(true);
                    sink.write(bytes);
                }
            };
            Request.Builder reqBuilder = new Request.Builder()
                    .url(subscription.getUrl())
                    .header("Content-Type", "application/json")
                    .header("User-Agent", userAgent)
                    .header("X-Cycles-Event-Id", event.getEventId())
                    .header("X-Cycles-Event-Type", event.getEventType())
                    .header("X-Cycles-Trace-Id", traceId)
                    .header("traceparent", traceContext.buildTraceparent(traceId, traceFlags))
                    .post(body);

            if (event.getRequestId() != null && !event.getRequestId().isBlank()) {
                reqBuilder.header("X-Request-Id", event.getRequestId());
            }
            if (signingSecret != null && !signingSecret.isBlank()) {
                reqBuilder.header("X-Cycles-Signature", payloadSigner.sign(payload, signingSecret));
            }
            if (subscription.getHeaders() != null) {
                addCustomHeaders(reqBuilder, subscription.getHeaders(), subscription);
            }

            // A request-specific resolver also isolates connection-pool eligibility. Use the
            // checked addresses for TCP and keep the original origin for SNI, TLS and Host.
            var addresses = List.copyOf(approvedAddresses);
            if (addresses.isEmpty()) throw new UnknownHostException("No approved webhook address");
            var request = reqBuilder.build();
            String host = request.url().host();
            // IP-literal origins skip the DNS callback in OkHttp.
            if ((host.indexOf(':') >= 0 || host.matches("[0-9.]+")) && !addresses.contains(InetAddress.getByName(host))) {
                throw new IllegalArgumentException("Webhook origin differs from the approved destination");
            }
            var pinned = httpClient.newBuilder().dns(new ApprovedDns(host, addresses)).build();
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Webhook delivery interrupted");
            int status;
            try (var response = pinned.newCall(request).execute()) {
                status = response.code();
            }
            int elapsed = (int) (System.currentTimeMillis() - start);
            boolean success = status >= 200 && status < 300;
            return TransportResult.builder()
                    .success(success)
                    .statusCode(status)
                    .requestBodyStarted(bodyStarted.get())
                    .latencyMs(elapsed)
                    .errorMessage(success ? null : "HTTP " + status)
                    .build();
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            String error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            if (e instanceof java.io.InterruptedIOException && Thread.currentThread().isInterrupted()) {
                error = "Webhook delivery interrupted";
            }
            int elapsed = (int) (System.currentTimeMillis() - start);
            LOG.warn("Webhook delivery transport failed: delivery_id={} event_id={} event_type={} subscription_id={} tenant_id={} target_host={} latency_ms={} trace_id={} exception_class={} error={}",
                    safe(delivery != null ? delivery.getDeliveryId() : null),
                    safe(event != null ? event.getEventId() : null),
                    safe(event != null ? event.getEventType() : null),
                    safe(subscription != null ? subscription.getSubscriptionId() : null),
                    safe(subscription != null ? subscription.getTenantId() : null),
                    safe(targetUri != null ? targetUri.getHost() : null),
                    elapsed,
                    safe(traceId),
                    e.getClass().getName(),
                    safe(error));
            return TransportResult.builder()
                    .success(false)
                    .statusCode(0)
                    .requestBodyStarted(bodyStarted.get())
                    .latencyMs(elapsed)
                    .errorMessage(error)
                    .build();
        }
    }

    // Value equality allows connection reuse only for the same host and approved address set.
    private record ApprovedDns(String host, List<InetAddress> addresses) implements Dns {
        @Override
        public List<InetAddress> lookup(String name) throws UnknownHostException {
            if (!host.equalsIgnoreCase(name)) throw new UnknownHostException("Unexpected webhook hostname");
            return addresses;
        }
    }

    private void addCustomHeaders(Request.Builder reqBuilder, Map<String, String> headers, Subscription subscription) {
        headers.forEach((name, value) -> {
            if (isReservedHeader(name)) {
                LOG.warn("Webhook custom header ignored because it is reserved: subscription_id={} tenant_id={} header_name={}",
                        safe(subscription.getSubscriptionId()),
                        safe(subscription.getTenantId()),
                        safe(name));
                return;
            }
            try {
                reqBuilder.header(name, value);
            } catch (IllegalArgumentException | NullPointerException invalidHeader) {
                // A header-validation exception can contain the credential itself.
                throw new IllegalArgumentException("Invalid custom webhook header: " + safe(name));
            }
        });
    }

    private static boolean isReservedHeader(String name) {
        return name != null && RESERVED_HEADERS.contains(name.toLowerCase(Locale.ROOT));
    }
}
