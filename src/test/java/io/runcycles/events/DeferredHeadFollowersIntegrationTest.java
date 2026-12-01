package io.runcycles.events;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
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

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A tenant head deferred before HTTP (missing signing secret) must not strand the
 * tenant's followers once it resumes, when those followers target other subscriptions.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class DeferredHeadFollowersIntegrationTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse(
            "redis:7-alpine@sha256:6ab0b6e7381779332f97b8ca76193e45b0756f38d4c0dcda72dbb3c32061ab99"))
            .withExposedPorts(6379);

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final CopyOnWriteArrayList<String> RECEIVED = new CopyOnWriteArrayList<>();
    private static HttpServer receiver;

    @Autowired
    private JedisPool jedisPool;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("redis.host", REDIS::getHost);
        registry.add("redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("redis.password", () -> "");
        registry.add("webhook.secret.encryption-key", () -> Base64.getEncoder().encodeToString(new byte[32]));
        registry.add("webhook.secret.allow-plaintext", () -> "true");
        registry.add("webhook.url-guard.allow-private-networks", () -> "true");
        registry.add("dispatch.pending.timeout-seconds", () -> "1");
        registry.add("dispatch.retry.poll-interval-ms", () -> "200");
    }

    @BeforeAll
    static void startReceiver() throws Exception {
        receiver = HttpServer.create(new InetSocketAddress(0), 0);
        receiver.createContext("/webhook", exchange -> {
            exchange.getRequestBody().readAllBytes();
            RECEIVED.add(exchange.getRequestHeaders().getFirst("X-Cycles-Event-Id"));
            exchange.sendResponseHeaders(200, 2);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write("ok".getBytes());
            }
        });
        receiver.start();
    }

    @AfterAll
    static void stopReceiver() {
        if (receiver != null) receiver.stop(0);
    }

    @Test
    void followersOnOtherSubscriptionsResumeAfterDeferredHead() throws Exception {
        String url = "http://localhost:" + receiver.getAddress().getPort() + "/webhook";
        List<String> ids = List.of("del_head", "del_follower1", "del_follower2");
        try (Jedis jedis = jedisPool.getResource()) {
            jedis.set("config:webhook-security", "{\"allow_http\":true,\"blocked_cidr_ranges\":[]}");
            String now = Instant.now().toString();
            for (int i = 0; i < ids.size(); i++) {
                String sub = "whsub_dfh" + i;
                jedis.set("webhook:" + sub, MAPPER.writeValueAsString(Map.of(
                        "subscription_id", sub, "tenant_id", "__system__", "status", "ACTIVE",
                        "url", url, "event_types", List.of("tenant.created"))));
                // The head's secret is missing, so it defers before HTTP.
                if (i > 0) jedis.set("webhook:secret:" + sub, "secret");
                String id = ids.get(i);
                jedis.set("event:evt_" + id, MAPPER.writeValueAsString(Map.of(
                        "event_id", "evt_" + id, "event_type", "tenant.created", "category", "tenant",
                        "timestamp", now, "tenant_id", "tenant-dfh", "source", "test")));
                jedis.set("delivery:" + id, MAPPER.writeValueAsString(Map.of(
                        "delivery_id", id, "event_id", "evt_" + id, "subscription_id", sub,
                        "event_type", "tenant.created", "attempted_at", now, "attempts", 0, "status", "PENDING")));
            }
            for (String id : ids) jedis.lpush("dispatch:pending", id);

            await().atMost(Duration.ofSeconds(10))
                    .until(() -> jedis.zscore("dispatch:retry", "del_head") != null);
            // Give the followers time to be offered while the head is deferred.
            Thread.sleep(1000);
            assertThat(RECEIVED).as("followers must wait for the deferred head").isEmpty();

            jedis.set("webhook:secret:whsub_dfh0", "secret");
            jedis.zadd("dispatch:retry", System.currentTimeMillis(), "del_head");
            try {
                await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                        assertThat(RECEIVED).containsExactly("evt_del_head", "evt_del_follower1", "evt_del_follower2"));
            } finally {
                Map<String, String> state = new TreeMap<>();
                for (String key : jedis.keys("dispatch:*")) {
                    String type = jedis.type(key);
                    state.put(key, type + " " + switch (type) {
                        case "list" -> jedis.lrange(key, 0, -1).toString();
                        case "zset" -> jedis.zrangeWithScores(key, 0, -1).toString();
                        case "hash" -> jedis.hgetAll(key).toString();
                        case "set" -> jedis.smembers(key).toString();
                        default -> jedis.get(key);
                    });
                }
                state.forEach((key, value) -> System.out.println("DFH " + key + " = " + value));
                System.out.println("DFH received = " + RECEIVED);
            }
        }
    }
}
