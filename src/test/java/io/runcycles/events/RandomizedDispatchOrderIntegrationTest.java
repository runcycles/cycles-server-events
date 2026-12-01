package io.runcycles.events;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.runcycles.events.metrics.CyclesMetrics;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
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

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Randomized end-to-end ordering check for tenant-ordered dispatch.
 *
 * <p>Deliveries from many tenants share a small set of system subscriptions, so
 * both the per-tenant FIFO and the per-subscription turn order are exercised.
 * While they drain, the receiver retargets some in-flight deliveries to another
 * subscription and fails others with 503 (dispatched retries), and a chaos thread
 * briefly removes subscription signing secrets (pre-send deferrals).
 *
 * <p>The protocol promises first-attempt order within a tenant, and the
 * dispatcher keeps admission order within a subscription. Every delivery's
 * first HTTP request must therefore arrive in enqueue order both per tenant and
 * per receiving subscription, and every delivery must finish SUCCESS at the
 * subscription its row names. Retries and re-admitted retargets are not first
 * attempts and are excluded from the order check.
 *
 * <p>Set {@code -Ddispatch.random.seed=N} to reproduce a run.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class RandomizedDispatchOrderIntegrationTest {

    /** Records queue operations so a stall can be traced without slowing Redis. */
    @org.springframework.boot.test.context.TestConfiguration
    static class TracingQueue {
        @org.springframework.context.annotation.Bean
        @org.springframework.context.annotation.Primary
        io.runcycles.events.repository.TracingDeliveryQueueRepository tracingDeliveryQueueRepository(
                JedisPool jedisPool,
                @org.springframework.beans.factory.annotation.Value("${dispatch.failed.max-len:10000}") int failedMaxLen,
                @org.springframework.beans.factory.annotation.Value("${dispatch.processing.recovery-idle-ms:180000}") long idle) {
            return new io.runcycles.events.repository.TracingDeliveryQueueRepository(jedisPool, failedMaxLen, idle);
        }
    }

    private static final int TENANTS = 12;
    private static final int SUBSCRIPTIONS = 9;
    private static final int DELIVERIES = Integer.getInteger("dispatch.random.deliveries", 720);
    private static final double RETARGET_RATE = Double.parseDouble(System.getProperty("dispatch.random.retarget-rate", "0.12"));
    private static final double RETRY_RATE = Double.parseDouble(System.getProperty("dispatch.random.retry-rate", "0.10"));
    private static final boolean DEFERRALS = Boolean.parseBoolean(System.getProperty("dispatch.random.deferrals", "true"));
    private static final String SECRET = "randomized-order-secret";
    private static final long SEED = Long.getLong("dispatch.random.seed", 20261201L);

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse(
            "redis:7-alpine@sha256:6ab0b6e7381779332f97b8ca76193e45b0756f38d4c0dcda72dbb3c32061ab99"))
            .withExposedPorts(6379);

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ExecutorService RECEIVER_THREADS = Executors.newVirtualThreadPerTaskExecutor();
    private static HttpServer receiver;
    private static int receiverPort;

    /** Static state shared with the receiver thread pool. */
    private static volatile JedisPool redisForReceiver;
    private static final Map<String, Integer> INDEX_BY_EVENT = new ConcurrentHashMap<>();
    private static final Map<Integer, String> TENANT_BY_INDEX = new ConcurrentHashMap<>();
    private static final Map<Integer, Boolean> SEEN = new ConcurrentHashMap<>();
    private static final Map<Integer, String> SUCCESS_SUBSCRIPTION = new ConcurrentHashMap<>();
    private static final List<int[]> FIRST_ATTEMPTS = new ArrayList<>(); // {index, tenant, subscription}
    private static final AtomicInteger RETARGETS = new AtomicInteger();
    private static final AtomicInteger RETRIES = new AtomicInteger();
    private static final AtomicInteger UNEXPECTED = new AtomicInteger();

    @Autowired
    private JedisPool jedisPool;

    @Autowired
    private MeterRegistry meterRegistry;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("redis.host", REDIS::getHost);
        registry.add("redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("redis.password", () -> "");
        registry.add("webhook.secret.encryption-key", () -> Base64.getEncoder().encodeToString(new byte[32]));
        registry.add("webhook.secret.allow-plaintext", () -> "true");
        registry.add("webhook.url-guard.allow-private-networks", () -> "true");
        registry.add("dispatch.pending.timeout-seconds", () -> "1");
        registry.add("dispatch.http.timeout-seconds", () -> "2");
        // Short leases and recovery so deferred heads return within seconds.
        registry.add("dispatch.ordering.lease-ms", () -> "4000");
        registry.add("dispatch.processing.recovery-idle-ms", () -> "5000");
        registry.add("dispatch.processing.recovery-interval-ms", () -> "1000");
        registry.add("dispatch.retry.poll-interval-ms", () -> "200");
        registry.add("dispatch.loop.delay-ms", () -> "5");
        registry.add("dispatch.send.concurrency", () -> "4");
        registry.add("spring.task.scheduling.pool.size", () -> System.getProperty("dispatch.random.scheduler-threads", "5"));
        registry.add("dispatch.max-delivery-age-ms", () -> "86400000");
        registry.add("events.retention.cleanup-interval-ms", () -> "3600000");
    }

    @BeforeAll
    static void startReceiver() throws IOException {
        receiver = HttpServer.create(new InetSocketAddress(0), 0);
        receiverPort = receiver.getAddress().getPort();
        receiver.setExecutor(RECEIVER_THREADS);
        receiver.createContext("/webhook/", RandomizedDispatchOrderIntegrationTest::receive);
        receiver.start();
    }

    @AfterAll
    static void stopReceiver() {
        if (receiver != null) receiver.stop(0);
        RECEIVER_THREADS.close();
    }

    @Test
    void firstAttemptsStayInTenantAndSubscriptionOrderUnderRetargetsRetriesAndDeferrals() throws Exception {
        redisForReceiver = jedisPool;
        String[] subscriptions = new String[SUBSCRIPTIONS];
        String[] deliveryIds = new String[DELIVERIES];
        Random random = new Random(SEED);
        try (Jedis jedis = jedisPool.getResource()) {
            jedis.set("config:webhook-security", "{\"allow_http\":true,\"blocked_cidr_ranges\":[]}");
            for (int s = 0; s < SUBSCRIPTIONS; s++) {
                subscriptions[s] = "whsub_rand" + s;
                jedis.set("webhook:" + subscriptions[s], MAPPER.writeValueAsString(Map.of(
                        "subscription_id", subscriptions[s], "tenant_id", "__system__", "status", "ACTIVE",
                        "url", "http://localhost:" + receiverPort + "/webhook/" + s,
                        "event_types", List.of("tenant.created"),
                        "retry_policy", Map.of("max_retries", 10, "initial_delay_ms", 100,
                                "backoff_multiplier", 1.0, "max_delay_ms", 200))));
                jedis.set("webhook:secret:" + subscriptions[s], SECRET);
            }
            String now = Instant.now().toString();
            for (int i = 0; i < DELIVERIES; i++) {
                String tenant = "tenant-" + random.nextInt(TENANTS);
                String delivery = "del_rand_" + i;
                String event = "evt_rand_" + i;
                deliveryIds[i] = delivery;
                INDEX_BY_EVENT.put(event, i);
                TENANT_BY_INDEX.put(i, tenant);
                jedis.set("event:" + event, MAPPER.writeValueAsString(Map.of(
                        "event_id", event, "event_type", "tenant.created", "category", "tenant",
                        "timestamp", now, "tenant_id", tenant, "source", "randomized-order-test")));
                jedis.set("delivery:" + delivery, MAPPER.writeValueAsString(Map.of(
                        "delivery_id", delivery, "event_id", event,
                        "subscription_id", subscriptions[random.nextInt(SUBSCRIPTIONS)],
                        "event_type", "tenant.created", "attempted_at", now, "attempts", 0, "status", "PENDING")));
            }
        }

        double deferralsBefore = missingSecretCount();
        AtomicBoolean running = new AtomicBoolean(true);
        Thread chaos = Thread.ofVirtual().start(() -> { if (DEFERRALS) removeSecretsBriefly(subscriptions, running); });
        try (Jedis jedis = jedisPool.getResource()) {
            // LPUSH + BLMOVE RIGHT is FIFO: index order is admission order.
            for (String id : deliveryIds) jedis.lpush("dispatch:pending", id);
            try {
                long[] progress = {0, System.nanoTime(), 0};
                await().atMost(Duration.ofSeconds(300)).pollInterval(Duration.ofMillis(250)).until(() -> {
                    int done = 0;
                    for (String id : deliveryIds) {
                        if (jedis.get("delivery:" + id).contains("\"status\":\"SUCCESS\"")) done++;
                    }
                    if (done != progress[0]) {
                        progress[0] = done;
                        progress[1] = System.nanoTime();
                        progress[2] = 0;
                    } else if (progress[2] == 0 && System.nanoTime() - progress[1] > STALL_DUMP_NANOS) {
                        progress[2] = 1;
                        System.out.println("GAP no delivery succeeded for " + STALL_DUMP_NANOS / 1_000_000_000 + "s at done=" + done);
                        dumpState(jedis, deliveryIds);
                        var trace = new java.util.ArrayList<>(io.runcycles.events.repository.TracingDeliveryQueueRepository.TRACE);
                        trace.subList(0, Math.max(0, trace.size() - 120)).clear();
                        trace.forEach(line -> System.out.println("GAPTRACE " + line));
                    }
                    return done == deliveryIds.length;
                });
            } catch (org.awaitility.core.ConditionTimeoutException timeout) {
                dumpState(jedis, deliveryIds);
                throw timeout;
            }
        } finally {
            running.set(false);
            chaos.join();
        }

        String[] drainKeys = {"dispatch:pending", "dispatch:processing", "dispatch:retry", "dispatch:recovery:staged",
                "dispatch:ordering:members", "dispatch:send:members", "dispatch:send:ready", "dispatch:sending"};
        try (Jedis jedis = jedisPool.getResource()) {
            await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(jedis.exists(drainKeys)).isZero());
            for (int i = 0; i < DELIVERIES; i++) {
                String row = jedis.get("delivery:" + deliveryIds[i]);
                String target = MAPPER.readTree(row).get("subscription_id").asText();
                assertThat(SUCCESS_SUBSCRIPTION.get(i))
                        .as("delivery %d succeeded at the subscription its row names", i)
                        .isEqualTo(target);
            }
        }

        assertThat(UNEXPECTED.get()).as("requests for unknown events").isZero();
        assertThat(SEEN).hasSize(DELIVERIES);
        assertOrdered(1, "tenant");
        assertOrdered(2, "subscription");

        double deferrals = missingSecretCount() - deferralsBefore;
        System.out.printf("randomized dispatch order: seed=%d deliveries=%d tenants=%d subscriptions=%d "
                        + "retargets=%d retries=%d deferrals=%.0f%n",
                SEED, DELIVERIES, TENANTS, SUBSCRIPTIONS, RETARGETS.get(), RETRIES.get(), deferrals);
        if (RETARGET_RATE > 0) assertThat(RETARGETS.get()).as("retargets exercised").isPositive();
        if (RETRY_RATE > 0) assertThat(RETRIES.get()).as("dispatched retries exercised").isPositive();
        if (DEFERRALS) assertThat(deferrals).as("pre-send deferrals exercised").isPositive();
        assertThat(retargetedResults()).as("retargeted results counted").isEqualTo(RETARGETS.get());
    }

    private static final long STALL_DUMP_NANOS = Long.getLong("dispatch.random.stall-dump-seconds", 60) * 1_000_000_000L;

    private static void dumpState(Jedis jedis, String[] deliveryIds) {
        for (String key : jedis.keys("dispatch:ordering:tenant:*")) {
            for (String id : jedis.lrange(key, 0, 1)) {
                String needle = id + "/";
                String bare = id + " ";
                System.out.println("TRACE for " + id + " (" + key + ")");
                io.runcycles.events.repository.TracingDeliveryQueueRepository.TRACE.stream()
                        .filter(line -> line.contains(needle) || line.contains(bare) || line.contains(id + "]") || line.contains(id + ","))
                        .forEach(line -> System.out.println("TRACE   " + line));
            }
        }
        Map<String, Integer> statuses = new java.util.TreeMap<>();
        List<String> stuck = new ArrayList<>();
        for (int i = 0; i < deliveryIds.length; i++) {
            String row = jedis.get("delivery:" + deliveryIds[i]);
            String status = row.replaceAll(".*\"status\":\"([A-Z_]+)\".*", "$1");
            statuses.merge(status, 1, Integer::sum);
            if (!"SUCCESS".equals(status) && stuck.size() < 15) {
                stuck.add(i + " " + TENANT_BY_INDEX.get(i) + " seen=" + SEEN.containsKey(i) + " " + row);
            }
        }
        System.out.println("STATE statuses=" + statuses + " retargets=" + RETARGETS.get() + " retries=" + RETRIES.get());
        for (String key : jedis.keys("dispatch:*")) {
            String type = jedis.type(key);
            String value = switch (type) {
                case "list" -> jedis.llen(key) + " " + jedis.lrange(key, 0, 5);
                case "zset" -> jedis.zcard(key) + " " + jedis.zrangeWithScores(key, 0, 5);
                case "hash" -> jedis.hlen(key) + " " + jedis.hgetAll(key).entrySet().stream()
                        .filter(e -> !e.getKey().startsWith("order:") && !e.getKey().startsWith("del_rand_")).toList();
                case "set" -> jedis.scard(key) + " " + jedis.smembers(key).stream().limit(6).toList();
                default -> jedis.get(key);
            };
            System.out.println("STATE " + key + " (" + type + ") " + value);
        }
        stuck.forEach(line -> System.out.println("STUCK " + line));
        Thread.getAllStackTraces().forEach((thread, stack) -> {
            String name = thread.getName();
            if (name.startsWith("scheduling") || name.startsWith("webhook-send")) {
                System.out.println("THREAD " + name + " " + thread.getState());
                for (int i = 0; i < Math.min(stack.length, 40); i++) System.out.println("THREAD   at " + stack[i]);
            }
        });
    }

    /** First attempts grouped by {@code column} must arrive in index (enqueue) order. */
    private static void assertOrdered(int column, String label) {
        Map<Integer, Integer> last = new HashMap<>();
        synchronized (FIRST_ATTEMPTS) {
            for (int[] attempt : FIRST_ATTEMPTS) {
                Integer previous = last.put(attempt[column], attempt[0]);
                assertThat(previous == null || previous < attempt[0])
                        .as("%s %d: delivery %d arrived after later delivery %d", label, attempt[column], attempt[0], previous)
                        .isTrue();
            }
        }
    }

    private static void receive(HttpExchange exchange) throws IOException {
        try (exchange) {
            exchange.getRequestBody().readAllBytes();
            String path = exchange.getRequestURI().getPath();
            int subscription = Integer.parseInt(path.substring(path.lastIndexOf('/') + 1));
            Integer index = INDEX_BY_EVENT.get(exchange.getRequestHeaders().getFirst("X-Cycles-Event-Id"));
            if (index == null) {
                UNEXPECTED.incrementAndGet();
                respond(exchange, 400);
                return;
            }
            boolean first = SEEN.putIfAbsent(index, Boolean.TRUE) == null;
            if (first) {
                int tenant = Integer.parseInt(TENANT_BY_INDEX.get(index).substring("tenant-".length()));
                synchronized (FIRST_ATTEMPTS) {
                    FIRST_ATTEMPTS.add(new int[] {index, tenant, subscription});
                }
                // Per-delivery decisions so a seed reproduces the same faults.
                double roll = new java.util.SplittableRandom(SEED * 31 + index).nextDouble();
                if (roll < RETARGET_RATE) {
                    retarget(index, subscription);
                    RETARGETS.incrementAndGet();
                    respond(exchange, 200);
                    return;
                }
                if (roll < RETARGET_RATE + RETRY_RATE) {
                    RETRIES.incrementAndGet();
                    respond(exchange, 503);
                    return;
                }
            }
            SUCCESS_SUBSCRIPTION.put(index, "whsub_rand" + subscription);
            respond(exchange, 200);
        }
    }

    /** Another writer moves the delivery while its first request is in flight. */
    private static void retarget(int index, int current) throws IOException {
        int target = (current + 1 + new java.util.SplittableRandom(SEED * 17 + index).nextInt(SUBSCRIPTIONS - 1)) % SUBSCRIPTIONS;
        try (Jedis jedis = redisForReceiver.getResource()) {
            String key = "delivery:del_rand_" + index;
            ObjectNode row = (ObjectNode) MAPPER.readTree(jedis.get(key));
            row.put("subscription_id", "whsub_rand" + target);
            jedis.set(key, row.toString());
        }
    }

    private static void respond(HttpExchange exchange, int status) throws IOException {
        byte[] body = "ok".getBytes();
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    /** Remove one subscription's secret for a moment so its next head defers before HTTP. */
    private void removeSecretsBriefly(String[] subscriptions, AtomicBoolean running) {
        Random chaos = new Random(SEED * 7);
        try (Jedis jedis = jedisPool.getResource()) {
            while (running.get()) {
                String subscription = subscriptions[chaos.nextInt(subscriptions.length)];
                jedis.del("webhook:secret:" + subscription);
                Thread.sleep(Long.getLong("dispatch.random.secret-off-ms", 150));
                jedis.set("webhook:secret:" + subscription, SECRET);
                Thread.sleep(Long.getLong("dispatch.random.secret-on-ms", 250));
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private double missingSecretCount() {
        return meterRegistry.find(CyclesMetrics.DELIVERY_FAILED).tag("reason", "missing_signing_secret")
                .counters().stream().mapToDouble(Counter::count).sum();
    }

    private int retargetedResults() {
        return (int) meterRegistry.find(CyclesMetrics.DELIVERY_RETARGETED_RESULT)
                .counters().stream().mapToDouble(Counter::count).sum();
    }
}
