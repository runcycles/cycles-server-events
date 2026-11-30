package io.runcycles.events;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.MeterRegistry;
import io.runcycles.events.metrics.CyclesMetrics;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Full pipeline integration test: Redis → DispatchLoop → DeliveryHandler → WebhookTransport → HTTP.
 *
 * Uses Testcontainers for Redis and an embedded HTTP server as webhook receiver.
 * Simulates what admin/runtime servers do (write to Redis), then verifies the
 * events service picks up deliveries and delivers them with correct HMAC signatures.
 *
 * Requires Docker. Excluded from unit tests by naming convention (*IntegrationTest).
 * Run with: mvn test -Dtest="WebhookDeliveryIntegrationTest"
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class WebhookDeliveryIntegrationTest {

    @Container
    static GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse(
            "redis:7-alpine@sha256:6ab0b6e7381779332f97b8ca76193e45b0756f38d4c0dcda72dbb3c32061ab99"))
            .withExposedPorts(6379);

    static HttpServer webhookServer;
    static int webhookPort;
    static final java.util.concurrent.ExecutorService receiverThreads =
            java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
    static final CountDownLatch slowEntered = new CountDownLatch(1);
    static final CountDownLatch releaseSlow = new CountDownLatch(1);
    static final CopyOnWriteArrayList<Map<String, String>> receivedWebhooks = new CopyOnWriteArrayList<>();
    static CountDownLatch deliveryLatch;

    static final String SIGNING_SECRET = "integration-test-secret";
    static final String SUBSCRIPTION_ID = "whsub_inttest001";
    static final String TENANT_ID = "test-tenant";

    @Autowired
    private JedisPool jedisPool;

    @Autowired
    private io.runcycles.events.config.CryptoService crypto;

    @Autowired
    private MeterRegistry meterRegistry;

    private static final ObjectMapper objectMapper = new ObjectMapper() {{
        registerModule(new JavaTimeModule());
        disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }};

    @DynamicPropertySource
    static void configureRedis(DynamicPropertyRegistry registry) {
        registry.add("redis.host", redis::getHost);
        registry.add("redis.port", () -> redis.getMappedPort(6379));
        registry.add("redis.password", () -> "");
        registry.add("webhook.secret.encryption-key", () -> Base64.getEncoder().encodeToString(new byte[32]));
        registry.add("webhook.secret.allow-plaintext", () -> "true");
        registry.add("webhook.url-guard.allow-private-networks", () -> "true");
        registry.add("dispatch.pending.timeout-seconds", () -> "1");
        registry.add("dispatch.retry.poll-interval-ms", () -> "1000");
        registry.add("dispatch.max-delivery-age-ms", () -> "86400000");
        registry.add("events.retention.event-ttl-days", () -> "1");
        registry.add("events.retention.delivery-ttl-days", () -> "1");
        registry.add("events.retention.cleanup-interval-ms", () -> "3600000");
    }

    @BeforeAll
    static void startWebhookReceiver() throws Exception {
        webhookServer = HttpServer.create(new InetSocketAddress(0), 0);
        webhookPort = webhookServer.getAddress().getPort();
        webhookServer.setExecutor(receiverThreads);
        webhookServer.createContext("/webhook", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            Map<String, String> captured = new HashMap<>();
            captured.put("body", new String(body, StandardCharsets.UTF_8));
            captured.put("signature", exchange.getRequestHeaders().getFirst("X-Cycles-Signature"));
            captured.put("event_id", exchange.getRequestHeaders().getFirst("X-Cycles-Event-Id"));
            captured.put("event_type", exchange.getRequestHeaders().getFirst("X-Cycles-Event-Type"));
            captured.put("content_type", exchange.getRequestHeaders().getFirst("Content-Type"));
            captured.put("authorization", exchange.getRequestHeaders().getFirst("Authorization"));
            captured.put("user_agent", exchange.getRequestHeaders().getFirst("User-Agent"));
            captured.put("trace_id", exchange.getRequestHeaders().getFirst("X-Cycles-Trace-Id"));
            captured.put("traceparent", exchange.getRequestHeaders().getFirst("traceparent"));
            captured.put("request_id", exchange.getRequestHeaders().getFirst("X-Request-Id"));
            receivedWebhooks.add(captured);
            if (exchange.getRequestURI().getPath().equals("/webhook/hold")) {
                slowEntered.countDown();
                try {
                    if (!releaseSlow.await(15, TimeUnit.SECONDS)) throw new java.io.IOException("hold timed out");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new java.io.IOException(interrupted);
                }
            }
            if (exchange.getRequestURI().getPath().equals("/webhook/drop-reply")) {
                exchange.close();
                return;
            }

            exchange.sendResponseHeaders(200, 2);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write("OK".getBytes());
            }
            if (deliveryLatch != null) deliveryLatch.countDown();
        });
        webhookServer.start();
    }

    @AfterAll
    static void stopWebhookReceiver() {
        if (webhookServer != null) webhookServer.stop(0);
        receiverThreads.close();
    }

    @BeforeEach
    void resetState() {
        receivedWebhooks.clear();
        // The delivery-time SSRF guard enforces the admin webhook-security
        // config; the receiver here is http://localhost, which the restrictive
        // defaults (HTTPS required, loopback blocked) would reject. Seed the
        // same permissive config the nightly workflow sets via
        // PUT /v1/admin/config/webhook-security before its e2e run.
        try (Jedis jedis = jedisPool.getResource()) {
            jedis.set("config:webhook-security",
                    "{\"allow_http\":true,\"blocked_cidr_ranges\":[]}");
        }
    }

    @Test
    @Order(1)
    @DisplayName("Full pipeline: event → delivery → webhook with HMAC signature")
    void fullPipeline_eventDeliveredWithHmacSignature() throws Exception {
        deliveryLatch = new CountDownLatch(1);

        try (Jedis jedis = jedisPool.getResource()) {
            // 1. Write subscription (simulates admin server)
            Map<String, Object> subscription = Map.ofEntries(
                    Map.entry("subscription_id", SUBSCRIPTION_ID),
                    Map.entry("last_success_at", "invalid legacy timestamp"),
                    Map.entry("encrypted_headers", crypto.encrypt(objectMapper.writeValueAsString(
                            Map.of("Authorization", "Bearer integration-test")))),
                    Map.entry("tenant_id", TENANT_ID),
                    Map.entry("url", "http://localhost:" + webhookPort + "/webhook"),
                    Map.entry("event_types", List.of("tenant.created")),
                    Map.entry("status", "ACTIVE"),
                    Map.entry("disable_after_failures", 10),
                    Map.entry("consecutive_failures", 0),
                    Map.entry("retry_policy", Map.of(
                            "max_retries", 3, "initial_delay_ms", 1000,
                            "backoff_multiplier", 2.0, "max_delay_ms", 10000
                    ))
            );
            jedis.set("webhook:" + SUBSCRIPTION_ID, objectMapper.writeValueAsString(subscription));
            jedis.sadd("webhooks:" + TENANT_ID, SUBSCRIPTION_ID);
            jedis.set("webhook:secret:" + SUBSCRIPTION_ID, SIGNING_SECRET);

            // 2. Write event
            String eventId = "evt_inttest_" + UUID.randomUUID().toString().substring(0, 8);
            Map<String, Object> event = Map.of(
                    "event_id", eventId, "event_type", "tenant.created",
                    "category", "tenant", "timestamp", Instant.now().toString(),
                    "tenant_id", TENANT_ID, "source", "integration-test",
                    "data", Map.of("tenant_id", TENANT_ID, "new_status", "ACTIVE"));
            jedis.set("event:" + eventId, objectMapper.writeValueAsString(event));

            // 3. Write PENDING delivery + LPUSH
            String deliveryId = "del_inttest_" + UUID.randomUUID().toString().substring(0, 8);
            Map<String, Object> delivery = Map.of(
                    "delivery_id", deliveryId, "subscription_id", SUBSCRIPTION_ID,
                    "event_id", eventId, "event_type", "tenant.created",
                    "status", "PENDING", "attempted_at", Instant.now().toString(),
                    "attempts", 0);
            jedis.set("delivery:" + deliveryId, objectMapper.writeValueAsString(delivery));
            jedis.lpush("dispatch:pending", deliveryId);

            // 4. Wait for delivery
            boolean delivered = deliveryLatch.await(15, TimeUnit.SECONDS);
            assertThat(delivered).as("Webhook should be delivered within 15s").isTrue();

            // 5. Verify webhook received with correct headers
            assertThat(receivedWebhooks).hasSize(1);
            Map<String, String> webhook = receivedWebhooks.get(0);
            assertThat(webhook.get("authorization")).isEqualTo("Bearer integration-test");
            assertThat(webhook.get("event_id")).isEqualTo(eventId);
            assertThat(webhook.get("event_type")).isEqualTo("tenant.created");
            assertThat(webhook.get("content_type")).isEqualTo("application/json");
            assertThat(webhook.get("user_agent")).startsWith("cycles-server-events/");

            // Spec v0.1.25.27 — correlation/tracing headers always present on delivery.
            assertThat(webhook.get("trace_id")).matches("^[0-9a-f]{32}$");
            assertThat(webhook.get("traceparent"))
                    .matches("^00-[0-9a-f]{32}-[0-9a-f]{16}-01$");

            // 6. Verify HMAC signature
            String signature = webhook.get("signature");
            assertThat(signature).startsWith("sha256=");
            String expectedSig = computeHmac(webhook.get("body"), SIGNING_SECRET);
            assertThat(signature).isEqualTo(expectedSig);

            // 7. Verify body contains event data
            assertThat(webhook.get("body")).contains(eventId).contains("tenant.created").contains(TENANT_ID);

            // 8. Verify delivery updated to SUCCESS in Redis (poll — handler writes after HTTP response)
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(jedis.get("delivery:" + deliveryId))
                            .contains("\"status\":\"SUCCESS\""));
            assertThat(Instant.parse(objectMapper.readTree(jedis.get("webhook:" + SUBSCRIPTION_ID))
                    .get("last_success_at").textValue())).isAfter(Instant.EPOCH);
            String deliveryJson = jedis.get("delivery:" + deliveryId);
            assertThat(deliveryJson).contains("\"status\":\"SUCCESS\"");
            assertThat(deliveryJson).contains("\"response_status\":200");
        }
    }

    @Test
    @Order(2)
    @DisplayName("Stale delivery is auto-failed, not delivered")
    void staleDelivery_autoFailed() throws Exception {
        try (Jedis jedis = jedisPool.getResource()) {
            String eventId = "evt_stale_" + UUID.randomUUID().toString().substring(0, 8);
            jedis.set("event:" + eventId, objectMapper.writeValueAsString(Map.of(
                    "event_id", eventId, "event_type", "tenant.created",
                    "category", "tenant", "timestamp", Instant.now().toString(),
                    "tenant_id", TENANT_ID, "source", "test")));

            String deliveryId = "del_stale_" + UUID.randomUUID().toString().substring(0, 8);
            jedis.set("delivery:" + deliveryId, objectMapper.writeValueAsString(Map.of(
                    "delivery_id", deliveryId, "subscription_id", SUBSCRIPTION_ID,
                    "event_id", eventId, "event_type", "tenant.created",
                    "status", "PENDING",
                    "attempted_at", Instant.now().minusMillis(86400001).toString(),
                    "attempts", 0)));
            jedis.lpush("dispatch:pending", deliveryId);

            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(jedis.get("delivery:" + deliveryId))
                            .contains("\"status\":\"FAILED\""));

            assertThat(receivedWebhooks).as("Stale delivery should NOT be delivered").isEmpty();

            String deliveryJson = jedis.get("delivery:" + deliveryId);
            assertThat(deliveryJson).contains("\"status\":\"FAILED\"");
            assertThat(deliveryJson).contains("expired");
        }
    }

    @Test
    @Order(3)
    @DisplayName("Delivery without signing secret is retained and fails closed before HTTP")
    void missingSigningSecret_defersOnlyItsTenantAndPreservesFirstSendOrder() throws Exception {
        try (Jedis jedis = jedisPool.getResource()) {
            String first = enqueueTenantDelivery(jedis, TENANT_ID, false);
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(jedis.zscore("dispatch:retry", first)).isNotNull());
            assertThat(jedis.get("delivery:" + first)).contains("\"attempts\":0");

            var missingSecret = meterRegistry.find(CyclesMetrics.DELIVERY_FAILED)
                    .tags("event_type", "tenant.created", "reason", "missing_signing_secret").counter();
            assertThat(missingSecret).isNotNull();
            assertThat(missingSecret.count()).isGreaterThan(0.0);

            String second = enqueueTenantDelivery(jedis, TENANT_ID, true);
            String other = enqueueTenantDelivery(jedis, "independent-tenant", true);
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(jedis.get("delivery:" + other)).contains("\"status\":\"SUCCESS\""));
            assertThat(receivedWebhooks).extracting(request -> request.get("event_id"))
                    .containsExactly("evt_" + other);
            assertThat(jedis.get("delivery:" + second)).contains("\"attempts\":0");

            jedis.set("webhook:secret:sub_" + first, SIGNING_SECRET);
            // Advance only A's deadline. A's durable completion must wake B.
            jedis.zadd("dispatch:retry", System.currentTimeMillis(), first);
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(jedis.get("delivery:" + second)).contains("\"status\":\"SUCCESS\""));
            assertThat(receivedWebhooks).extracting(request -> request.get("event_id"))
                    .containsExactly("evt_" + other, "evt_" + first, "evt_" + second);
            assertThat(receivedWebhooks).allSatisfy(request ->
                    assertThat(request.get("signature")).startsWith("sha256="));
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(jedis.llen("dispatch:ordering:tenant:" + TENANT_ID)).isZero());
        }
    }

    @Test
    @Order(6)
    void corruptDeliveryAndEventAreQuarantinedBeforeHealthyWork() throws Exception {
        try (Jedis jedis = jedisPool.getResource()) {
            String badEvent = storeTenantDelivery(jedis, TENANT_ID, true);
            String good = storeTenantDelivery(jedis, TENANT_ID, true);
            jedis.lpush("delivery:list-delivery", "retained value");
            jedis.set("delivery:null-delivery", "null");
            jedis.set("event:evt_" + badEvent, "{bad");
            jedis.lpush("dispatch:pending", "list-delivery", "null-delivery", badEvent, good);
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(jedis.get("delivery:" + good)).contains("\"status\":\"SUCCESS\""));
            assertThat(receivedWebhooks).extracting(request -> request.get("event_id")).containsExactly("evt_" + good);
            var eventWrapper = objectMapper.readTree(jedis.lindex("dispatch:failed", 0));
            assertThat(eventWrapper.path("delivery_id").asText()).isEqualTo(badEvent);
            assertThat(eventWrapper.path("event_id").asText()).isEqualTo("evt_" + badEvent);
            assertThat(eventWrapper.path("reason").asText()).isEqualTo("corrupt_event");
            assertThat(jedis.get("event:evt_" + badEvent)).isEqualTo("{bad");
            var deliveryWrapper = objectMapper.readTree(jedis.lindex("dispatch:failed", 1));
            assertThat(deliveryWrapper.path("reason").asText()).isEqualTo("corrupt_record");
            assertThat(deliveryWrapper.path("payload").asText()).isEqualTo("null");
            var wrongTypeWrapper = objectMapper.readTree(jedis.lindex("dispatch:failed", 2));
            assertThat(wrongTypeWrapper.path("delivery_id").asText()).isEqualTo("list-delivery");
            assertThat(jedis.lindex("delivery:list-delivery", 0)).isEqualTo("retained value");
        }
    }

    @Test
    @Order(7)
    void dueRetrySendsWhileANewerFirstDispatchWaitsForItsSecret() throws Exception {
        try (Jedis jedis = jedisPool.getResource()) {
            // Restore a delivery that already received 503 before its next attempt comes due.
            String retry = storeTenantDelivery(jedis, TENANT_ID, true);
            String key = "delivery:" + retry;
            var row = (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.readTree(jedis.get(key));
            row.put("status", "RETRYING").put("attempts", 1).put("response_status", 503);
            jedis.set(key, row.toString());

            String head = enqueueTenantDelivery(jedis, TENANT_ID, false);
            String follower = enqueueTenantDelivery(jedis, TENANT_ID, true);
            String fifo = "dispatch:ordering:tenant:" + TENANT_ID;
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(jedis.lrange(fifo, 0, -1)).containsExactly(head, follower));

            String[] drainKeys = {"dispatch:pending", "dispatch:processing", "dispatch:retry",
                    "dispatch:recovery:staged", "dispatch:ordering:members", "dispatch:send:members"};
            assertThat(jedis.exists(drainKeys)).isPositive();
            jedis.zadd("dispatch:retry", System.currentTimeMillis(), retry);
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(jedis.get(key)).contains("\"status\":\"SUCCESS\""));
            assertThat(jedis.lrange(fifo, 0, -1)).containsExactly(head, follower);
            assertThat(receivedWebhooks).extracting(request -> request.get("event_id"))
                    .containsExactly("evt_" + retry);

            jedis.set("webhook:secret:sub_" + head, SIGNING_SECRET);
            jedis.zadd("dispatch:retry", System.currentTimeMillis(), head);
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(jedis.exists(drainKeys)).isZero());
            assertThat(receivedWebhooks).extracting(request -> request.get("event_id"))
                    .containsExactly("evt_" + retry, "evt_" + head, "evt_" + follower);
        }
    }

    @Test
    @Order(8)
    void lostReplyAfterReceiverReadsPostReleasesTenantDuringBackoff() throws Exception {
        try (Jedis jedis = jedisPool.getResource()) {
            String first = storeTenantDelivery(jedis, TENANT_ID, true);
            String second = storeTenantDelivery(jedis, TENANT_ID, true);
            String subKey = "webhook:sub_" + first;
            var sub = (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.readTree(jedis.get(subKey));
            sub.put("url", sub.get("url").asText() + "/drop-reply");
            sub.putObject("retry_policy").put("initial_delay_ms", 60_000).put("max_delay_ms", 60_000);
            jedis.set(subKey, sub.toString());
            jedis.lpush("dispatch:pending", first, second);

            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(jedis.get("delivery:" + second)).contains("\"status\":\"SUCCESS\""));
            assertThat(receivedWebhooks).extracting(request -> request.get("event_id"))
                    .containsExactly("evt_" + first, "evt_" + second);
            var failed = objectMapper.readTree(jedis.get("delivery:" + first));
            assertThat(failed.get("status").asText()).isEqualTo("RETRYING");
            assertThat(failed.hasNonNull("response_status")).isFalse();
            assertThat(jedis.zscore("dispatch:retry", first)).isGreaterThan(System.currentTimeMillis());
            assertThat(jedis.hexists("dispatch:ordering:members", first)).isFalse();
        }
    }

    @Test
    @Order(9)
    void malformedFollowersAndInvalidIdsLeaveHealthyDeliveriesRunnable() throws Exception {
        try (Jedis jedis = jedisPool.getResource()) {
            String head = enqueueTenantDelivery(jedis, "schema-test", false);
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(jedis.zscore("dispatch:retry", head)).isNotNull());
            String trailing = storeTenantDelivery(jedis, "schema-test", true);
            String missingTime = storeTenantDelivery(jedis, "schema-test", false);
            String healthy = storeTenantDelivery(jedis, "another-tenant", true);
            String row = jedis.get("delivery:" + trailing);
            jedis.set("delivery:" + trailing, row + " {}");
            var legacy = (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.readTree(jedis.get("delivery:" + missingTime));
            legacy.remove("attempted_at");
            jedis.set("delivery:" + missingTime, legacy.toString());
            jedis.lpush("dispatch:pending", trailing, missingTime, "", healthy);
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(jedis.get("delivery:" + healthy)).contains("\"status\":\"SUCCESS\""));
            assertThat(jedis.lrange("dispatch:ordering:tenant:schema-test", 0, -1)).containsExactly(head);
            assertThat(jedis.lindex("dispatch:failed", 2)).contains(trailing, "corrupt_record");
            assertThat(jedis.lindex("dispatch:failed", 1)).contains(missingTime, "corrupt_record");
            assertThat(jedis.lindex("dispatch:failed", 0)).contains("invalid_delivery_id");
            assertThat(meterRegistry.get(CyclesMetrics.DELIVERY_DEAD_LETTERED)
                    .tag("reason", "invalid_delivery_id").counter().count()).isEqualTo(1);
        }
    }

    @Test
    @Order(10)
    void healthyTenantFinishesWhileAnotherTenantWaitsForResponseHeaders() throws Exception {
        try (Jedis jedis = jedisPool.getResource()) {
            String first = storeTenantDelivery(jedis, "slow-tenant", true);
            String sameTenant = storeTenantDelivery(jedis, "slow-tenant", true);
            String healthy = storeTenantDelivery(jedis, "healthy-tenant", true);
            String subKey = "webhook:sub_" + first;
            var sub = (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.readTree(jedis.get(subKey));
            sub.put("url", sub.get("url").asText() + "/hold");
            jedis.set(subKey, sub.toString());
            jedis.lpush("dispatch:pending", first, sameTenant, healthy);
            try {
                assertThat(slowEntered.await(5, TimeUnit.SECONDS)).isTrue();
                org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
                        .untilAsserted(() -> assertThat(jedis.get("delivery:" + healthy)).contains("\"status\":\"SUCCESS\""));
                assertThat(receivedWebhooks).extracting(request -> request.get("event_id"))
                        .containsExactlyInAnyOrder("evt_" + first, "evt_" + healthy);
            } finally {
                releaseSlow.countDown();
            }
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(jedis.get("delivery:" + sameTenant)).contains("\"status\":\"SUCCESS\""));
        }
    }

    @Test
    @Order(11)
    void replayToSystemSubscriptionReachesHttpReceiverInChronologicalOrder() throws Exception {
        String sub = "system-replay";
        try (Jedis jedis = jedisPool.getResource()) {
            jedis.set("webhook:" + sub, objectMapper.writeValueAsString(Map.of(
                    "subscription_id", sub, "tenant_id", "__system__", "status", "ACTIVE",
                    "url", "http://localhost:" + webhookPort + "/webhook", "event_types", List.of("tenant.created"))));
            var ids = new java.util.ArrayList<String>();
            for (String tenant : List.of("replay-A", "replay-A", "replay-B", "replay-A", "replay-C")) {
                String id = storeTenantDelivery(jedis, tenant, false);
                var delivery = (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.readTree(jedis.get("delivery:" + id));
                jedis.set("delivery:" + id, delivery.put("subscription_id", sub).toString());
                ids.add(id);
            }
            jedis.lpush("dispatch:pending", ids.toArray(String[]::new));
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() -> {
                assertThat(jedis.zscore("dispatch:retry", ids.getFirst())).isNotNull();
                assertThat(jedis.lrange("dispatch:send:order:subscription:" + sub, 0, -1)).containsExactlyElementsOf(ids);
            });
            jedis.set("webhook:secret:" + sub, SIGNING_SECRET);
            jedis.zadd("dispatch:retry", System.currentTimeMillis(), ids.getFirst());
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() -> {
                assertThat(receivedWebhooks).extracting(request -> request.get("event_id"))
                        .containsExactlyElementsOf(ids.stream().map(id -> "evt_" + id).toList());
                assertThat(jedis.exists("dispatch:send:order:subscription:" + sub)).isFalse();
            });
        }
    }

    private String enqueueTenantDelivery(Jedis jedis, String tenant, boolean secretAvailable) throws Exception {
        String delivery = storeTenantDelivery(jedis, tenant, secretAvailable);
        jedis.lpush("dispatch:pending", delivery);
        return delivery;
    }

    private String storeTenantDelivery(Jedis jedis, String tenant, boolean secretAvailable) throws Exception {
        String delivery = "del_" + UUID.randomUUID();
        String subscription = "sub_" + delivery;
        String event = "evt_" + delivery;
        jedis.set("webhook:" + subscription, objectMapper.writeValueAsString(Map.of(
                "subscription_id", subscription, "tenant_id", tenant, "status", "ACTIVE",
                "event_types", List.of("tenant.created"), "url", "http://localhost:" + webhookPort + "/webhook")));
        if (secretAvailable) jedis.set("webhook:secret:" + subscription, SIGNING_SECRET);
        String now = Instant.now().toString();
        jedis.set("event:" + event, objectMapper.writeValueAsString(Map.of(
                "event_id", event, "event_type", "tenant.created", "category", "tenant",
                "timestamp", now, "tenant_id", tenant, "source", "test")));
        jedis.set("delivery:" + delivery, objectMapper.writeValueAsString(Map.of(
                "delivery_id", delivery, "event_id", event, "subscription_id", subscription,
                "event_type", "tenant.created", "attempted_at", now, "attempts", 0, "status", "PENDING")));
        return delivery;
    }

    @Test
    @Order(4)
    @DisplayName("Delivery with traceparent_inbound_valid=true preserves upstream trace-flags")
    void inboundTraceFlagsPreserved() throws Exception {
        // Spec v0.1.25.28: when admin writes trace_flags + traceparent_inbound_valid=true
        // on the delivery record, events-server MUST use that flags byte on the outbound
        // traceparent instead of defaulting to "01". This test proves the full Redis →
        // dispatcher → HTTP path honours the sampling hint.
        deliveryLatch = new CountDownLatch(1);

        try (Jedis jedis = jedisPool.getResource()) {
            String subId = "whsub_flags_001";
            jedis.set("webhook:" + subId, objectMapper.writeValueAsString(Map.ofEntries(
                    Map.entry("subscription_id", subId),
                    Map.entry("tenant_id", TENANT_ID),
                    Map.entry("url", "http://localhost:" + webhookPort + "/webhook"),
                    Map.entry("event_types", List.of("tenant.created")),
                    Map.entry("status", "ACTIVE"),
                    Map.entry("disable_after_failures", 10),
                    Map.entry("consecutive_failures", 0))));
            jedis.sadd("webhooks:" + TENANT_ID, subId);
            jedis.set("webhook:secret:" + subId, SIGNING_SECRET);

            String traceId = "0123456789abcdef0123456789abcdef";
            String eventId = "evt_flags_" + UUID.randomUUID().toString().substring(0, 8);
            jedis.set("event:" + eventId, objectMapper.writeValueAsString(Map.ofEntries(
                    Map.entry("event_id", eventId),
                    Map.entry("event_type", "tenant.created"),
                    Map.entry("category", "tenant"),
                    Map.entry("timestamp", Instant.now().toString()),
                    Map.entry("tenant_id", TENANT_ID),
                    Map.entry("source", "test"),
                    Map.entry("trace_id", traceId))));

            // This mirrors EXACTLY what cycles-server-admin v0.1.25.31's
            // WebhookDispatchService.createDelivery(...) writes: trace_id +
            // trace_flags + traceparent_inbound_valid are all stamped at
            // delivery creation from the TraceContextFilter request attributes.
            String deliveryId = "del_flags_" + UUID.randomUUID().toString().substring(0, 8);
            jedis.set("delivery:" + deliveryId, objectMapper.writeValueAsString(Map.ofEntries(
                    Map.entry("delivery_id", deliveryId),
                    Map.entry("subscription_id", subId),
                    Map.entry("event_id", eventId),
                    Map.entry("event_type", "tenant.created"),
                    Map.entry("status", "PENDING"),
                    Map.entry("attempted_at", Instant.now().toString()),
                    Map.entry("attempts", 0),
                    Map.entry("trace_id", traceId),
                    // Upstream request carried a valid traceparent with sampled=0.
                    // Dispatcher MUST preserve that on the outbound header.
                    Map.entry("trace_flags", "00"),
                    Map.entry("traceparent_inbound_valid", Boolean.TRUE))));
            jedis.lpush("dispatch:pending", deliveryId);

            boolean delivered = deliveryLatch.await(15, TimeUnit.SECONDS);
            assertThat(delivered).isTrue();

            Map<String, String> webhook = receivedWebhooks.get(0);
            assertThat(webhook.get("trace_id")).isEqualTo(traceId);
            assertThat(webhook.get("traceparent"))
                    .matches("^00-" + traceId + "-[0-9a-f]{16}-00$");

            // After the delivery lands, verify the persisted delivery record
            // still carries admin's authoritative trace_id (dispatcher MUST
            // NOT overwrite admin-authored values — forward-compat guarantee).
            String persistedJson = jedis.get("delivery:" + deliveryId);
            assertThat(persistedJson)
                    .as("admin-authored trace_id must survive the dispatcher write-back")
                    .contains("\"trace_id\":\"" + traceId + "\"")
                    .contains("\"trace_flags\":\"00\"")
                    .contains("\"traceparent_inbound_valid\":true");

            jedis.srem("webhooks:" + TENANT_ID, subId);
        }
    }

    @Test
    @Order(5)
    @DisplayName("SSRF guard: restrictive default config blocks http/loopback delivery permanently")
    void ssrfGuard_defaultConfigBlocksLoopbackHttpDelivery() throws Exception {
        try (Jedis jedis = jedisPool.getResource()) {
            // Remove the permissive config seeded in @BeforeEach — the guard
            // falls back to the restrictive defaults (HTTPS required,
            // loopback/private ranges blocked), which must reject the
            // http://localhost receiver WITHOUT contacting it.
            jedis.del("config:webhook-security");

            String eventId = "evt_ssrf_" + UUID.randomUUID().toString().substring(0, 8);
            jedis.set("event:" + eventId, objectMapper.writeValueAsString(Map.of(
                    "event_id", eventId, "event_type", "tenant.created",
                    "category", "tenant", "timestamp", Instant.now().toString(),
                    "tenant_id", TENANT_ID, "source", "test")));

            String deliveryId = "del_ssrf_" + UUID.randomUUID().toString().substring(0, 8);
            jedis.set("delivery:" + deliveryId, objectMapper.writeValueAsString(Map.of(
                    "delivery_id", deliveryId, "subscription_id", SUBSCRIPTION_ID,
                    "event_id", eventId, "event_type", "tenant.created",
                    "status", "PENDING", "attempted_at", Instant.now().toString(),
                    "attempts", 0)));
            jedis.lpush("dispatch:pending", deliveryId);

            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(jedis.get("delivery:" + deliveryId))
                            .contains("\"status\":\"FAILED\""));

            assertThat(receivedWebhooks)
                    .as("policy-blocked delivery must never reach the receiver")
                    .isEmpty();
            String deliveryJson = jedis.get("delivery:" + deliveryId);
            assertThat(deliveryJson).contains("\"status\":\"FAILED\"");
            assertThat(deliveryJson).contains("blocked by webhook security policy");
            io.micrometer.core.instrument.Counter ssrfBlocked = meterRegistry
                    .find(CyclesMetrics.DELIVERY_FAILED)
                    .tags("event_type", "tenant.created", "reason", "ssrf_blocked")
                    .counter();
            assertThat(ssrfBlocked).isNotNull();
            assertThat(ssrfBlocked.count()).isGreaterThan(0.0);
        }
    }

    private static String computeHmac(String payload, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] hash = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder("sha256=");
            for (byte b : hash) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
