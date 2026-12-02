package io.runcycles.events.repository;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.runcycles.events.config.CryptoService;
import io.runcycles.events.evidence.EvidenceQueueConsumer.ClaimedEvidence;
import io.runcycles.events.evidence.EvidenceQueueConsumer;
import io.runcycles.events.metrics.CyclesMetrics;
import io.runcycles.events.model.Delivery;
import io.runcycles.events.model.DeliveryStatus;
import io.runcycles.events.model.DispatcherEventTask;
import io.runcycles.events.model.Event;
import io.runcycles.events.repository.DeliveryQueueRepository.ClaimedDelivery;
import io.runcycles.events.service.DeliveryHandler;
import io.runcycles.events.service.DispatcherEventOutboxPublisher;
import io.runcycles.events.transport.Transport;
import io.runcycles.events.transport.TransportResult;
import io.runcycles.events.transport.webhook.WebhookUrlGuard;
import io.runcycles.events.validation.EventPayloadValidator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.exceptions.JedisDataException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

@Testcontainers
class RedisAtomicityIntegrationTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse(
            "redis:7-alpine@sha256:6ab0b6e7381779332f97b8ca76193e45b0756f38d4c0dcda72dbb3c32061ab99"))
            .withExposedPorts(6379);

    private static JedisPool pool;
    private static ObjectMapper mapper;

    @BeforeAll
    static void setUp() {
        pool = new JedisPool(REDIS.getHost(), REDIS.getMappedPort(6379));
        mapper = new ObjectMapper().registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    @AfterAll
    static void tearDown() {
        if (pool != null) pool.close();
    }

    @BeforeEach
    void resetTestDatabase() {
        try (var jedis = pool.getResource()) {
            jedis.flushDB();
        }
    }

    @Test
    void admissionReplayCompletesPartialHandoffAndPreservesFifo() {
        var queue = new DeliveryQueueRepository(pool);
        String lane = "dispatch:send:tenant:original";
        try (var jedis = pool.getResource()) {
            jedis.lpush("dispatch:pending", "first", "second");
            var original = queue.claimPending(1);
            jedis.set("dispatch:send:ready", "wrong type");
            assertThatThrownBy(() -> queue.enqueueForSend(original, "original"))
                    .isInstanceOf(JedisDataException.class);
            assertThat(queue.returnAdmissionToFront(original)).isTrue();
            assertThat(queue.tryAcquireOrderingLock("retry", 1000)).isTrue();

            jedis.del("dispatch:send:ready");
            var retry = queue.claimPending(1);
            assertThat(retry.deliveryId()).isEqualTo("first");
            assertThat(queue.returnAdmissionToFront(original)).isFalse();
            assertThat(queue.enqueueForSend(retry, "changed")).isTrue();
            assertThat(queue.returnAdmissionToFront(retry)).isFalse();
            assertThat(queue.enqueueForSend(queue.claimPending(1), "original")).isFalse();
            assertThat(jedis.lrange(lane, 0, -1)).containsExactly("first", "second");
            assertThat(jedis.lrange("dispatch:send:ready", 0, -1)).containsExactly("first");

            var head = queue.claimReady();
            assertThat(head.deliveryId()).isEqualTo("first");
            // Re-admitting an active head must not expose a second send generation.
            jedis.rpush("dispatch:pending", "first");
            assertThat(queue.enqueueForSend(queue.claimPending(1), "changed")).isFalse();
            assertThat(queue.claimReady()).isNull();
            jedis.set("dispatch:send:ready", "wrong type");
            assertThatThrownBy(() -> queue.ack(head)).isInstanceOf(JedisDataException.class);
            jedis.del("dispatch:send:ready");
            assertThat(queue.ack(head)).isTrue();
            var follower = queue.claimReady();
            assertThat(follower.deliveryId()).isEqualTo("second");
            assertThat(queue.ack(follower)).isTrue();
            assertThat(queue.claimReady()).isNull();
        }
    }

    /** A pool whose user may run every command except RPUSH. */
    private JedisPool withoutRpush() {
        return without("rpush");
    }

    /** A pool whose user may run every command except the given one. */
    private JedisPool without(String command) {
        String user = "no-" + command;
        try (var admin = pool.getResource()) {
            admin.aclSetUser(user, "reset", "on", ">fixture", "~*", "&*", "+@all", "-" + command);
        }
        var config = redis.clients.jedis.DefaultJedisClientConfig.builder().user(user).password("fixture").build();
        return new JedisPool(new redis.clients.jedis.HostAndPort(REDIS.getHost(), REDIS.getMappedPort(6379)), config);
    }

    private void admit(DeliveryQueueRepository queue, Jedis jedis, String id, String sub, String tenant) {
        jedis.set("delivery:" + id, "{\"subscription_id\":\"" + sub + "\"}");
        jedis.lpush("dispatch:pending", id);
        queue.enqueueForSend(queue.claimPending(1), tenant);
    }

    @Test
    void followerParkedWhileItsWakeupWasDroppedIsWokenByItsOwnRetainAck() {
        var queue = new DeliveryQueueRepository(pool);
        var pending = Delivery.builder().status(DeliveryStatus.PENDING).build();
        try (var db = pool.getResource()) {
            admit(queue, db, "head", "sub-head", "one");
            admit(queue, db, "follower", "sub-follower", "one");
            var head = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(head, "one", pending)).isFalse();
            // A pre-HTTP deferral keeps the head's place and offers the follower.
            assertThat(queue.deferOwned(head)).isTrue();
            var follower = queue.claimReady();
            assertThat(follower.deliveryId()).isEqualTo("follower");
            assertThat(queue.waitForTenantPredecessor(follower, "one", pending)).isTrue();

            // The head resumes and finishes before the follower's RETAIN ack lands.
            assertThat(queue.popRetryReady(Long.MAX_VALUE, 1)).containsExactly("head");
            queue.enqueueForSend(queue.claimPending(1), "one");
            var resumed = queue.claimReady();
            assertThat(resumed.deliveryId()).isEqualTo("head");
            assertThat(queue.waitForTenantPredecessor(resumed, "one", pending)).isFalse();
            assertThat(queue.ack(resumed)).isTrue();
            // The head's wakeup is admitted while the follower still owns its send,
            // so admission drops it as a duplicate.
            var wakeup = queue.claimPending(1);
            assertThat(wakeup.deliveryId()).isEqualTo("follower");
            assertThat(queue.enqueueForSend(wakeup, "one")).isFalse();
            assertThat(queue.ack(follower, DeliveryQueueRepository.TenantPosition.RETAIN)).isTrue();

            // The RETAIN ack must replace the dropped wakeup.
            var readmitted = queue.claimPending(1);
            assertThat(readmitted).as("follower must be readmitted").isNotNull();
            assertThat(readmitted.deliveryId()).isEqualTo("follower");
            queue.enqueueForSend(readmitted, "one");
            var send = queue.claimReady();
            assertThat(send.deliveryId()).isEqualTo("follower");
            assertThat(queue.waitForTenantPredecessor(send, "one", pending)).isFalse();
            assertThat(queue.ack(send)).isTrue();
            assertThat(queue.claimPending(1)).isNull();
            assertThat(db.keys("dispatch:*")).doesNotContain("dispatch:ordering:tenant:one", "dispatch:pending",
                    "dispatch:send:ready", "dispatch:sending:subscriptions");
        }
    }

    @Test
    void operatorReadmissionDrainsAFollowerStrandedByAnEarlierVersion() {
        var queue = new DeliveryQueueRepository(pool);
        var pending = Delivery.builder().status(DeliveryStatus.PENDING).build();
        try (var db = pool.getResource()) {
            admit(queue, db, "head", "sub-head", "one");
            admit(queue, db, "follower", "sub-follower", "one");
            admit(queue, db, "behind", "sub-follower", "two");
            var head = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(head, "one", pending)).isFalse();
            assertThat(queue.deferOwned(head)).isTrue();
            var follower = queue.claimReady();
            assertThat(follower.deliveryId()).isEqualTo("follower");
            assertThat(queue.waitForTenantPredecessor(follower, "one", pending)).isTrue();
            assertThat(queue.popRetryReady(Long.MAX_VALUE, 1)).containsExactly("head");
            queue.enqueueForSend(queue.claimPending(1), "one");
            var resumed = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(resumed, "one", pending)).isFalse();
            assertThat(queue.ack(resumed)).isTrue();
            assertThat(queue.enqueueForSend(queue.claimPending(1), "one")).isFalse();
            assertThat(queue.ack(follower, DeliveryQueueRepository.TenantPosition.RETAIN)).isTrue();
            // Reproduce the state an earlier version left: no replacement wakeup.
            db.lrem("dispatch:pending", 0, "follower");
            db.srem("dispatch:send:readmitting", "follower");
            assertThat(queue.claimReady()).as("tenant two is blocked behind the stranded follower").isNull();

            // Repair with the shipped script. Repeating it publishes no second wakeup.
            String repair;
            try {
                repair = java.nio.file.Files.readString(java.nio.file.Path.of("tools/repair/readmit-stranded-tenant-head.lua"));
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            // A rejected publication leaves no marker, so a rerun can still repair.
            try (var denied = withoutRpush(); var limited = denied.getResource()) {
                assertThatThrownBy(() -> limited.eval(repair, List.of("dispatch:ordering:tenant:one"), List.of()))
                        .isInstanceOf(JedisDataException.class).hasMessageContaining("'rpush'");
            }
            assertThat(db.sismember("dispatch:send:readmitting", "follower")).isFalse();
            assertThat(db.exists("dispatch:pending")).isFalse();
            assertThat(db.eval(repair, List.of("dispatch:ordering:tenant:one"), List.of())).isEqualTo("follower");
            assertThat(db.eval(repair, List.of("dispatch:ordering:tenant:one"), List.of())).isNull();
            assertThat(db.lrange("dispatch:pending", 0, -1)).containsExactly("follower");
            queue.enqueueForSend(queue.claimPending(1), "one");
            for (String id : List.of("follower", "behind")) {
                var send = queue.claimReady();
                assertThat(send.deliveryId()).isEqualTo(id);
                if ("follower".equals(id)) {
                    assertThat(queue.waitForTenantPredecessor(send, "one", pending)).isFalse();
                }
                assertThat(queue.ack(send)).isTrue();
            }
            assertThat(queue.claimPending(1)).isNull();
            assertThat(queue.claimReady()).isNull();
            assertThat(db.keys("dispatch:ordering:tenant:*")).isEmpty();
        }
    }

    @Test
    void retriesHoldingTheirPlaceAreAdmittedAheadOfNewIngressInDueOrder() {
        var queue = new DeliveryQueueRepository(pool);
        var pending = Delivery.builder().status(DeliveryStatus.PENDING).build();
        try (var db = pool.getResource()) {
            // Two heads defer before HTTP and keep their order entries; they hold no lane.
            for (String id : List.of("held-first", "held-later")) {
                admit(queue, db, id, "sub-" + id, "tenant-" + id);
                var head = queue.claimReady();
                assertThat(head.deliveryId()).isEqualTo(id);
                assertThat(queue.waitForTenantPredecessor(head, "tenant-" + id, pending)).isFalse();
                assertThat(queue.deferOwned(head)).isTrue();
                assertThat(db.hexists(DeliveryQueueRepository.SEND_SUBSCRIPTIONS, "order:" + id)).isTrue();
            }
            db.lpush("dispatch:pending", "fresh-1", "fresh-2");
            db.zadd("dispatch:retry", 3, "held-later");
            db.zadd("dispatch:retry", 2, "dispatched");
            db.zadd("dispatch:retry", 1, "held-first");
            assertThat(queue.popRetryReady(10, 10)).containsExactly("held-first", "dispatched", "held-later");
            // A dispatched retry holds no position and joins behind earlier ingress.
            for (String id : List.of("held-first", "held-later", "fresh-1", "fresh-2", "dispatched")) {
                var claim = queue.claimPending(1);
                assertThat(claim.deliveryId()).isEqualTo(id);
                if (id.startsWith("held")) {
                    queue.enqueueForSend(claim, "tenant-" + id);
                } else {
                    assertThat(queue.ack(claim)).isTrue();
                }
            }
        }
    }

    @Test
    void rejectedRetryPromotionLeavesTheBatchScheduled() {
        var queue = new DeliveryQueueRepository(pool);
        var pending = Delivery.builder().status(DeliveryStatus.PENDING).build();
        try (var db = pool.getResource()) {
            admit(queue, db, "held", "sub-held", "one");
            var head = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(head, "one", pending)).isFalse();
            assertThat(queue.deferOwned(head)).isTrue();
            db.zadd("dispatch:retry", 1, "held");
            db.zadd("dispatch:retry", 2, "dispatched");
            try (var denied = withoutRpush()) {
                assertThatThrownBy(() -> new DeliveryQueueRepository(denied).popRetryReady(10, 10))
                        .isInstanceOf(JedisDataException.class).hasMessageContaining("'rpush'");
            }
            // The marker is written first, so the retry stays scheduled and a later poll
            // publishes it once, behind earlier work.
            assertThat(db.zrange("dispatch:retry", 0, -1)).containsExactly("held", "dispatched");
            assertThat(db.exists("dispatch:pending")).isFalse();
            assertThat(db.smembers("dispatch:send:readmitting")).containsExactly("held");
            assertThat(queue.popRetryReady(10, 10)).containsExactly("held", "dispatched");
            assertThat(db.lrange("dispatch:pending", 0, -1)).containsExactly("dispatched", "held");
        }
    }

    @Test
    void partiallyRejectedRetryPromotionHandsEachRetryOffOnce() {
        var queue = new DeliveryQueueRepository(pool);
        var pending = Delivery.builder().status(DeliveryStatus.PENDING).build();
        try (var db = pool.getResource()) {
            admit(queue, db, "held", "sub-held", "one");
            var head = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(head, "one", pending)).isFalse();
            assertThat(queue.deferOwned(head)).isTrue();
            db.zadd("dispatch:retry", 1, "held");
            db.zadd("dispatch:retry", 2, "dispatched");
            // The front handoff succeeds; the back publication is rejected on every poll.
            try (var denied = without("lpush")) {
                var limited = new DeliveryQueueRepository(denied);
                for (int poll = 0; poll < 2; poll++) {
                    assertThatThrownBy(() -> limited.popRetryReady(10, 10))
                            .isInstanceOf(JedisDataException.class).hasMessageContaining("'lpush'");
                }
            }
            assertThat(db.lrange("dispatch:pending", 0, -1)).containsExactly("held");
            assertThat(db.zrange("dispatch:retry", 0, -1)).containsExactly("dispatched");
            assertThat(db.smembers("dispatch:send:readmitting")).containsExactlyInAnyOrder("held", "dispatched");
            assertThat(queue.popRetryReady(10, 10)).containsExactly("dispatched");
            assertThat(db.lrange("dispatch:pending", 0, -1)).containsExactly("dispatched", "held");
        }
    }

    @Test
    void wakeupForAFollowerStillSendingJoinsBehindEarlierIngress() {
        var queue = new DeliveryQueueRepository(pool);
        var pending = Delivery.builder().status(DeliveryStatus.PENDING).build();
        try (var db = pool.getResource()) {
            admit(queue, db, "head", "sub-head", "one");
            admit(queue, db, "follower", "sub-follower", "one");
            var head = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(head, "one", pending)).isFalse();
            assertThat(queue.deferOwned(head)).isTrue();
            var follower = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(follower, "one", pending)).isTrue();
            assertThat(queue.popRetryReady(Long.MAX_VALUE, 1)).containsExactly("head");
            queue.enqueueForSend(queue.claimPending(1), "one");
            var resumed = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(resumed, "one", pending)).isFalse();
            db.lpush("dispatch:pending", "fresh");
            // The follower still owns its send lane, so its wakeup keeps FIFO order.
            assertThat(queue.ack(resumed)).isTrue();
            assertThat(db.lrange("dispatch:pending", 0, -1)).containsExactly("follower", "fresh");
            assertThat(queue.ack(follower, DeliveryQueueRepository.TenantPosition.RETAIN)).isTrue();
            assertThat(db.lrange("dispatch:pending", 0, -1)).containsExactly("follower", "fresh");
            var fresh = queue.claimPending(1);
            assertThat(fresh.deliveryId()).isEqualTo("fresh");
            assertThat(queue.ack(fresh)).isTrue();
            queue.enqueueForSend(queue.claimPending(1), "one");
            var send = queue.claimReady();
            assertThat(send.deliveryId()).isEqualTo("follower");
            assertThat(queue.waitForTenantPredecessor(send, "one", pending)).isFalse();
            assertThat(queue.ack(send)).isTrue();
            assertThat(queue.claimPending(1)).isNull();
        }
    }

    @Test
    void aSecondPublicationOfAFrontReadmissionJoinsBehindEarlierWork() {
        var queue = new DeliveryQueueRepository(pool);
        var pending = Delivery.builder().status(DeliveryStatus.PENDING).build();
        try (var db = pool.getResource()) {
            admit(queue, db, "head", "sub-head", "one");
            admit(queue, db, "follower", "sub-follower", "one");
            var head = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(head, "one", pending)).isFalse();
            assertThat(queue.deferOwned(head)).isTrue();
            var follower = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(follower, "one", pending)).isTrue();
            // The follower is also deferred, as after a lost reply to its predecessor check.
            assertThat(queue.deferOwned(follower)).isTrue();
            db.zadd("dispatch:retry", 1, "head");
            db.zadd("dispatch:retry", 2, "follower");
            assertThat(queue.popRetryReady(1, 1)).containsExactly("head");
            queue.enqueueForSend(queue.claimPending(1), "one");
            var resumed = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(resumed, "one", pending)).isFalse();
            db.lpush("dispatch:pending", "fresh");
            // The wakeup sees the follower's scheduled retry, and the retry poll sees the
            // readmission in flight, so neither copy takes priority over earlier work.
            assertThat(queue.ack(resumed)).isTrue();
            assertThat(queue.popRetryReady(2, 10)).containsExactly("follower");
            assertThat(db.lrange("dispatch:pending", 0, -1)).containsExactly("follower", "follower", "fresh");
        }
    }

    @Test
    void wakeupForAFollowerWithACopyInAdmissionJoinsBehindEarlierWork() {
        var queue = new DeliveryQueueRepository(pool);
        var pending = Delivery.builder().status(DeliveryStatus.PENDING).build();
        try (var db = pool.getResource()) {
            admit(queue, db, "head", "sub-head", "one");
            admit(queue, db, "follower", "sub-follower", "one");
            var head = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(head, "one", pending)).isFalse();
            assertThat(queue.deferOwned(head)).isTrue();
            var follower = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(follower, "one", pending)).isTrue();
            assertThat(queue.ack(follower, DeliveryQueueRepository.TenantPosition.RETAIN)).isTrue();
            assertThat(queue.popRetryReady(Long.MAX_VALUE, 1)).containsExactly("head");
            queue.enqueueForSend(queue.claimPending(1), "one");
            var resumed = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(resumed, "one", pending)).isFalse();
            // A duplicate ingress copy of the follower is mid-admission when it is woken.
            db.lpush("dispatch:pending", "follower");
            var duplicate = queue.claimPending(1);
            assertThat(duplicate.deliveryId()).isEqualTo("follower");
            db.lpush("dispatch:pending", "fresh");
            assertThat(queue.ack(resumed)).isTrue();
            assertThat(db.lrange("dispatch:pending", 0, -1)).containsExactly("follower", "fresh");
        }
    }

    @Test
    void wakeupForAFollowerWithACopyStillPendingJoinsBehindEarlierWork() {
        var queue = new DeliveryQueueRepository(pool);
        var pending = Delivery.builder().status(DeliveryStatus.PENDING).build();
        try (var db = pool.getResource()) {
            admit(queue, db, "head", "sub-head", "one");
            admit(queue, db, "follower", "sub-follower", "one");
            var head = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(head, "one", pending)).isFalse();
            assertThat(queue.deferOwned(head)).isTrue();
            var follower = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(follower, "one", pending)).isTrue();
            assertThat(queue.ack(follower, DeliveryQueueRepository.TenantPosition.RETAIN)).isTrue();
            assertThat(queue.popRetryReady(Long.MAX_VALUE, 1)).containsExactly("head");
            queue.enqueueForSend(queue.claimPending(1), "one");
            var resumed = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(resumed, "one", pending)).isFalse();
            // A duplicate ingress copy of the follower is still pending when it is woken.
            db.lpush("dispatch:pending", "follower");
            db.lpush("dispatch:pending", "fresh");
            assertThat(queue.ack(resumed)).isTrue();
            assertThat(db.lrange("dispatch:pending", 0, -1)).containsExactly("follower", "fresh", "follower");
        }
    }

    @Test
    void reroutedDeliveriesKeepTheirAdmissionOrder() {
        var queue = new DeliveryQueueRepository(pool);
        try (var db = pool.getResource()) {
            admit(queue, db, "a", "sub-a", "one");
            admit(queue, db, "b", "sub-b", "one");
            // Both rows move to a new subscription before either sends.
            db.set("delivery:a", "{\"subscription_id\":\"sub-new\"}");
            db.set("delivery:b", "{\"subscription_id\":\"sub-new\"}");
            var first = queue.claimReady();
            assertThat(first.deliveryId()).isEqualTo("a");
            assertThat(queue.requeueChangedTarget(first)).isTrue();
            var second = queue.claimReady();
            assertThat(second.deliveryId()).isEqualTo("b");
            assertThat(queue.requeueChangedTarget(second)).isTrue();
            db.lpush("dispatch:pending", "fresh");
            for (String id : List.of("a", "b")) {
                var admission = queue.claimPending(1);
                assertThat(admission.deliveryId()).isEqualTo(id);
                queue.enqueueForSend(admission, "one");
            }
            for (String id : List.of("a", "b")) {
                var send = queue.claimReady();
                assertThat(send.deliveryId()).isEqualTo(id);
                assertThat(send.subscriptionId()).isEqualTo("sub-new");
                assertThat(queue.ack(send)).isTrue();
            }
            assertThat(queue.claimPending(1).deliveryId()).isEqualTo("fresh");
        }
    }

    @Test
    void wokenTenantSuccessorIsAdmittedAheadOfNewIngress() {
        var queue = new DeliveryQueueRepository(pool);
        var pending = Delivery.builder().status(DeliveryStatus.PENDING).build();
        try (var db = pool.getResource()) {
            admit(queue, db, "head", "sub-head", "one");
            admit(queue, db, "follower", "sub-follower", "one");
            var head = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(head, "one", pending)).isFalse();
            assertThat(queue.deferOwned(head)).isTrue();
            var follower = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(follower, "one", pending)).isTrue();
            assertThat(queue.ack(follower, DeliveryQueueRepository.TenantPosition.RETAIN)).isTrue();
            db.lpush("dispatch:pending", "fresh-1", "fresh-2");

            // The resumed head is admitted ahead of the backlog, then wakes its follower.
            assertThat(queue.popRetryReady(Long.MAX_VALUE, 1)).containsExactly("head");
            var retry = queue.claimPending(1);
            assertThat(retry.deliveryId()).isEqualTo("head");
            queue.enqueueForSend(retry, "one");
            var resumed = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(resumed, "one", pending)).isFalse();
            assertThat(queue.ack(resumed)).isTrue();
            var woken = queue.claimPending(1);
            assertThat(woken.deliveryId()).isEqualTo("follower");
            queue.enqueueForSend(woken, "one");
            var send = queue.claimReady();
            assertThat(send.deliveryId()).isEqualTo("follower");
            assertThat(queue.waitForTenantPredecessor(send, "one", pending)).isFalse();
            assertThat(queue.ack(send)).isTrue();
            assertThat(queue.claimPending(1).deliveryId()).isEqualTo("fresh-1");
        }
    }

    @Test
    void failedWakeupPublicationLeavesTheRetainAckRetryable() {
        var queue = new DeliveryQueueRepository(pool);
        var pending = Delivery.builder().status(DeliveryStatus.PENDING).build();
        try (var db = pool.getResource()) {
            admit(queue, db, "head", "sub-head", "one");
            admit(queue, db, "follower", "sub-follower", "one");
            admit(queue, db, "behind", "sub-follower", "two");
            var head = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(head, "one", pending)).isFalse();
            assertThat(queue.deferOwned(head)).isTrue();
            var follower = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(follower, "one", pending)).isTrue();
            assertThat(queue.popRetryReady(Long.MAX_VALUE, 1)).containsExactly("head");
            queue.enqueueForSend(queue.claimPending(1), "one");
            var resumed = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(resumed, "one", pending)).isFalse();
            assertThat(queue.ack(resumed)).isTrue();
            assertThat(queue.enqueueForSend(queue.claimPending(1), "one")).isFalse();

            // Reads and SADD are allowed; only the pending publication (LPUSH) is rejected.
            try (var denied = without("lpush")) {
                assertThatThrownBy(() -> new DeliveryQueueRepository(denied).ack(follower, DeliveryQueueRepository.TenantPosition.RETAIN))
                        .isInstanceOf(JedisDataException.class).hasMessageContaining("'lpush'");
            }
            assertThat(db.sismember("dispatch:send:readmitting", "follower")).isFalse();
            assertThat(db.hexists(DeliveryQueueRepository.SEND_MEMBERS, "follower")).isTrue();
            assertThat(db.exists("dispatch:pending")).isFalse();
            assertThat(queue.ack(follower, DeliveryQueueRepository.TenantPosition.RETAIN)).isTrue();

            queue.enqueueForSend(queue.claimPending(1), "one");
            for (String id : List.of("follower", "behind")) {
                var send = queue.claimReady();
                assertThat(send.deliveryId()).isEqualTo(id);
                assertThat(queue.ack(send)).isTrue();
            }
            assertThat(queue.claimPending(1)).isNull();
            assertThat(queue.claimReady()).isNull();
        }
    }

    @Test
    void retainedFollowerIsNotWokenTwiceWhileItsWakeupIsStillQueued() {
        var queue = new DeliveryQueueRepository(pool);
        var pending = Delivery.builder().status(DeliveryStatus.PENDING).build();
        try (var db = pool.getResource()) {
            admit(queue, db, "head", "sub-head", "one");
            admit(queue, db, "follower", "sub-follower", "one");
            var head = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(head, "one", pending)).isFalse();
            assertThat(queue.deferOwned(head)).isTrue();
            var follower = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(follower, "one", pending)).isTrue();
            assertThat(queue.popRetryReady(Long.MAX_VALUE, 1)).containsExactly("head");
            queue.enqueueForSend(queue.claimPending(1), "one");
            var resumed = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(resumed, "one", pending)).isFalse();
            assertThat(queue.ack(resumed)).isTrue();
            // The wakeup is still queued when the RETAIN ack lands.
            assertThat(queue.ack(follower, DeliveryQueueRepository.TenantPosition.RETAIN)).isTrue();
            assertThat(db.lrange("dispatch:pending", 0, -1)).containsExactly("follower");
            queue.enqueueForSend(queue.claimPending(1), "one");
            var send = queue.claimReady();
            assertThat(send.deliveryId()).isEqualTo("follower");
            assertThat(queue.waitForTenantPredecessor(send, "one", pending)).isFalse();
            assertThat(queue.ack(send)).isTrue();
            assertThat(queue.claimPending(1)).isNull();
            assertThat(queue.claimReady()).isNull();
        }
    }

    @Test
    void corruptAdmissionAfterPartialHandoffQuarantinesOnceAndReleasesBothLanes() {
        var queue = new DeliveryQueueRepository(pool);
        try (var jedis = pool.getResource()) {
            jedis.set("delivery:a", "{\"subscription_id\":\"shared\"}");
            jedis.lpush("dispatch:pending", "a");
            var admission = queue.claimPending(1);
            jedis.set("dispatch:send:ready", "invalid");
            assertThatThrownBy(() -> queue.enqueueForSend(admission, "one")).isInstanceOf(JedisDataException.class);
            assertThat(queue.returnAdmissionToFront(admission)).isTrue();
            jedis.del("dispatch:send:ready");
            jedis.set("delivery:a", "{invalid");
            assertThat(queue.deadLetterCorruptOwned(queue.claimPending(1), 100)).isTrue();
            admit(queue, jedis, "b", "shared", "one");
            admit(queue, jedis, "c", "shared", "two");
            assertThat(jedis.llen("dispatch:failed")).isOne();
            for (String id : List.of("b", "c")) {
                var next = queue.claimReady();
                assertThat(next.deliveryId()).isEqualTo(id);
                assertThat(queue.ack(next)).isTrue();
            }
            assertThat(queue.claimReady()).isNull();
            assertThat(jedis.exists(DeliveryQueueRepository.SEND_MEMBERS, DeliveryQueueRepository.SEND_SUBSCRIPTIONS)).isZero();
        }
    }

    @Test
    void corruptDuplicateAdmissionLeavesPublishedAndInFlightSendsResponsibleForQuarantine() {
        var queue = new DeliveryQueueRepository(pool);
        try (var jedis = pool.getResource()) {
            admit(queue, jedis, "a", "shared", "one");
            jedis.set("delivery:a", "{invalid");
            jedis.lpush("dispatch:pending", "a");
            assertThat(queue.deadLetterCorruptOwned(queue.claimPending(1), 100)).isFalse();
            var send = queue.claimReady();
            jedis.lpush("dispatch:pending", "a");
            assertThat(queue.deadLetterCorruptOwned(queue.claimPending(1), 101)).isFalse();
            assertThat(queue.deadLetterCorruptOwned(send, 102)).isTrue();
            assertThat(queue.deadLetterCorruptOwned(send, 103)).isFalse();
            assertThat(jedis.llen("dispatch:failed")).isOne();
            assertThat(queue.claimReady()).isNull();
            assertThat(queue.recoverStaleSends(Long.MAX_VALUE)).isZero();
        }
    }

    @Test
    void damagedSubscriptionFifoAllowsHealthyClaimsAndAdmissionsThenDrainsBothSegmentsInOrder() {
        var queue = new DeliveryQueueRepository(pool);
        try (var jedis = pool.getResource()) {
            for (boolean wrongType : List.of(false, true)) {
                String fifo = "dispatch:send:order:subscription:shared";
                admit(queue, jedis, "a", "shared", "1");
                admit(queue, jedis, "b", "shared", "2");
                jedis.rename(fifo, "backup");
                if (wrongType) jedis.set(fifo, "repairing");
                admit(queue, jedis, "c", "shared", "3");
                admit(queue, jedis, "healthy", "other", "4");
                var healthy = queue.claimReady();
                assertThat(healthy.deliveryId()).isEqualTo("healthy");
                admit(queue, jedis, "tail", "shared", "4");
                assertThat(queue.ack(healthy)).isTrue();
                assertThat(queue.claimReady()).isNull();
                assertThat(queue.recoverStaleSends(Long.MAX_VALUE)).isZero();
                jedis.rename("backup", fifo);
                admit(queue, jedis, "d", "shared", "4");
                assertThat(queue.recoverStaleSends(Long.MAX_VALUE)).isPositive();
                for (String id : List.of("a", "b", "c", "tail", "d")) {
                    var next = queue.claimReady();
                    assertThat(next.deliveryId()).isEqualTo(id);
                    assertThat(queue.claimReady()).isNull();
                    assertThat(queue.ack(next)).isTrue();
                }
                assertThat(jedis.exists(fifo, "dispatch:send:overflow:" + fifo, DeliveryQueueRepository.SEND_SUBSCRIPTIONS)).isZero();
            }
        }
    }

    @Test
    void firstAdmissionToDamagedEmptyFifoResumesWhenKeyIsCleared() {
        var queue = new DeliveryQueueRepository(pool);
        try (var jedis = pool.getResource()) {
            String fifo = "dispatch:send:order:subscription:new";
            jedis.set(fifo, "invalid");
            admit(queue, jedis, "a", "new", "1");
            assertThat(queue.claimReady()).isNull();
            jedis.del(fifo);
            assertThat(queue.recoverStaleSends(Long.MAX_VALUE)).isOne();
            var head = queue.claimReady();
            assertThat(head.deliveryId()).isEqualTo("a");
            assertThat(queue.ack(head)).isTrue();
        }
    }

    @Test
    void documentedKeyAclSupportsAdmissionAndOverflowPromotion() {
        try (var admin = pool.getResource()) {
            admin.aclSetUser("dispatch-test", "on", ">fixture", "+@all", "~delivery:*", "~dispatch:pending",
                    "~dispatch:failed", "~dispatch:processing*", "~dispatch:retry", "~dispatch:ordering:*",
                    "~dispatch:send:*", "~dispatch:sending*", "~dispatch:recovery:staged");
            var config = redis.clients.jedis.DefaultJedisClientConfig.builder().user("dispatch-test").password("fixture").build();
            try (var limited = new JedisPool(new redis.clients.jedis.HostAndPort(REDIS.getHost(), REDIS.getMappedPort(6379)), config)) {
                var queue = new DeliveryQueueRepository(limited);
                String fifo = "dispatch:send:order:subscription:shared";
                admit(queue, admin, "a", "shared", "one");
                admin.rename(fifo, "backup");
                admit(queue, admin, "b", "shared", "two");
                admin.rename("backup", fifo);
                for (String id : List.of("a", "b")) {
                    var send = queue.claimReady();
                    assertThat(send.deliveryId()).isEqualTo(id);
                    assertThat(queue.ack(send)).isTrue();
                }
                assertThat(admin.keys("dispatch:send:overflow:*")).isEmpty();
            } finally {
                admin.aclDelUser("dispatch-test");
            }
        }
    }

    @Test
    void tenantRepairPreservesOriginalOrderThroughDuplicateAndFreshAdmissions() {
        var queue = new DeliveryQueueRepository(pool);
        try (var db = pool.getResource()) {
            for (boolean wrongType : List.of(false, true)) {
                String lane = "dispatch:send:tenant:t";
                admit(queue, db, "head", "first", "t");
                admit(queue, db, "follower", "second", "t");
                db.rename(lane, "backup");
                if (wrongType) db.set(lane, "repairing");
                db.lpush("dispatch:pending", "follower");
                queue.enqueueForSend(queue.claimPending(1), "t");
                admit(queue, db, "new", "third", "t");
                admit(queue, db, "healthy", "other", "u");
                var healthy = queue.claimReady();
                assertThat(healthy.deliveryId()).isEqualTo("healthy");
                assertThat(queue.ack(healthy)).isTrue();
                assertThat(queue.claimReady()).isNull();
                assertThat(queue.recoverStaleSends(Long.MAX_VALUE)).isZero();
                db.rename("backup", lane);
                assertThat(queue.recoverStaleSends(Long.MAX_VALUE)).isOne();
                for (String id : List.of("head", "follower", "new")) {
                    var send = queue.claimReady();
                    assertThat(send.deliveryId()).isEqualTo(id);
                    assertThat(queue.ack(send)).isTrue();
                }
                assertThat(queue.claimReady()).isNull();
                assertThat(db.exists(lane, "dispatch:sending:claimed_at", "dispatch:send:lanes",
                        "dispatch:send:overflow:" + lane)).isZero();
            }
        }
    }

    @Test
    void oldSubscriptionOverflowIsAdoptedBeforeTheNextAdmissionOrCompletion() {
        var queue = new DeliveryQueueRepository(pool);
        try (var db = pool.getResource()) {
            for (boolean append : List.of(false, true)) {
                String fifo = "dispatch:send:order:subscription:shared";
                admit(queue, db, "a", "shared", "1");
                db.rename(fifo, "backup");
                admit(queue, db, "b", "shared", "2");
                db.rename("dispatch:send:overflow:" + fifo, "dispatch:overflow:" + fifo);
                db.hset(DeliveryQueueRepository.SEND_SUBSCRIPTIONS, fifo, "1");
                db.rename("backup", fifo);
                if (append) admit(queue, db, "c", "shared", "3");
                for (String id : append ? List.of("a", "b", "c") : List.of("a", "b")) {
                    var send = queue.claimReady();
                    assertThat(send.deliveryId()).isEqualTo(id);
                    assertThat(queue.ack(send)).isTrue();
                }
                assertThat(db.exists("dispatch:overflow:" + fifo, "dispatch:send:overflow:" + fifo)).isZero();
            }
        }
    }

    @Test
    void retargetedHeadJoinsBehindDeferredDestinationAndItsOwnTenantFollower() {
        var queue = new DeliveryQueueRepository(pool);
        try (var db = pool.getResource()) {
            var pending = Delivery.builder().status(DeliveryStatus.PENDING).build();
            admit(queue, db, "deferred", "new", "one");
            var first = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(first, "one", pending)).isFalse();
            assertThat(queue.deferOwned(first)).isTrue();
            admit(queue, db, "earlier", "other", "two");
            var earlier = queue.claimReady();
            admit(queue, db, "moving", "old", "two");
            admit(queue, db, "follower", "new", "two");
            db.set("delivery:moving", "{\"subscription_id\":\"new\"}");
            assertThat(queue.ack(earlier)).isTrue();
            var moving = queue.claimReady();
            assertThat(moving.subscriptionId()).isEqualTo("old");
            queue.requeueChangedTarget(moving);
            assertThat(queue.enqueueForSend(queue.claimPending(1), "two")).isFalse();
            assertThat(queue.claimReady()).isNull();
            assertThat(queue.popRetryReady(Long.MAX_VALUE, 1)).containsExactly("deferred");
            queue.enqueueForSend(queue.claimPending(1), "one");
            for (String id : List.of("deferred", "follower", "moving")) {
                var send = queue.claimReady();
                assertThat(send.deliveryId()).isEqualTo(id);
                assertThat(send.subscriptionId()).isEqualTo("new");
                assertThat(queue.ack(send)).isTrue();
            }
            assertThat(queue.claimReady()).isNull();
        }
    }

    @Test
    void olderReservationForAChangedTargetMustReenterTheDestinationFifo() {
        var queue = new DeliveryQueueRepository(pool);
        try (var db = pool.getResource()) {
            admit(queue, db, "first", "new", "one");
            var first = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(first, "one", Delivery.builder().status(DeliveryStatus.PENDING).build())).isFalse();
            assertThat(queue.deferOwned(first)).isTrue();
            admit(queue, db, "moving", "old", "two");
            // Previous workers could offer a follower using its repaired row, while
            // its durable order still referred to the original subscription.
            db.set("delivery:moving", "{\"subscription_id\":\"new\"}");
            String index = DeliveryQueueRepository.SEND_SUBSCRIPTIONS;
            db.hdel(index, "subscription:old");
            db.hset(index, "subscription:new", "moving");
            db.hset(index, "delivery:moving", "subscription:new");
            var moving = queue.claimReady();
            assertThat(moving.subscriptionId()).isNull();
            queue.requeueChangedTarget(moving);
            assertThat(queue.enqueueForSend(queue.claimPending(1), "two")).isFalse();
            assertThat(queue.claimReady()).isNull();
            queue.popRetryReady(Long.MAX_VALUE, 1);
            queue.enqueueForSend(queue.claimPending(1), "one");
            for (String id : List.of("first", "moving")) {
                var send = queue.claimReady();
                assertThat(send.deliveryId()).isEqualTo(id);
                assertThat(send.subscriptionId()).isEqualTo("new");
                assertThat(queue.ack(send)).isTrue();
            }
        }
    }

    @Test
    void changedTargetMustAcquireItsNewReservationAndOnlyCurrentOwnerCanRequeue() {
        var queue = new DeliveryQueueRepository(pool);
        try (var jedis = pool.getResource()) {
            admit(queue, jedis, "moving", "old", "1");
            admit(queue, jedis, "busy", "new", "2");
            var moving = queue.claimReady();
            var busy = queue.claimReady();
            assertThat(moving.subscriptionId()).isEqualTo("old");
            assertThat(busy.subscriptionId()).isEqualTo("new");
            jedis.set("delivery:moving", "{\"subscription_id\":\"new\"}");
            assertThat(queue.requeueChangedTarget(moving)).isTrue();
            assertThat(queue.enqueueForSend(queue.claimPending(1), "1")).isFalse();
            assertThat(queue.claimReady()).isNull();
            assertThat(queue.ack(busy)).isTrue();
            var replacement = queue.claimReady();
            assertThat(replacement.deliveryId()).isEqualTo("moving");
            assertThat(replacement.subscriptionId()).isEqualTo("new");
            assertThat(queue.requeueChangedTarget(moving)).isFalse();
            assertThat(queue.claimReady()).isNull();
            assertThat(queue.ack(replacement)).isTrue();
        }
    }

    @Test
    void duplicateIngressAndStaleAdmissionRecoveryPreserveOperationalDeferralDeadline() {
        var queue = new DeliveryQueueRepository(pool);
        try (var jedis = pool.getResource()) {
            admit(queue, jedis, "waiting", "shared", "one");
            var send = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(send, "one", Delivery.builder().status(DeliveryStatus.PENDING).build())).isFalse();
            assertThat(queue.deferOwned(send)).isTrue();
            long due = jedis.zscore("dispatch:retry", "waiting").longValue();
            for (boolean crash : List.of(false, true)) {
                jedis.lpush("dispatch:pending", "waiting");
                var duplicate = queue.claimPending(1);
                if (crash) {
                    assertThat(queue.recoverStaleProcessing(System.currentTimeMillis() + 1000, 100)).isZero();
                    assertThat(jedis.llen("dispatch:pending")).isZero();
                }
                assertThat(queue.enqueueForSend(duplicate, "one")).isFalse();
                jedis.lpush(DeliveryQueueRepository.READY_KEY, "waiting");
                jedis.sadd(DeliveryQueueRepository.READY_KEY + ":members", "waiting");
                assertThat(queue.claimReady()).isNull();
                assertThat(jedis.zscore("dispatch:sending:claimed_at", "waiting")).isNull();
                assertThat(queue.popRetryReady(due - 1, 10)).isEmpty();
                assertThat(jedis.zscore("dispatch:retry", "waiting")).isEqualTo((double) due);
            }
            assertThat(queue.popRetryReady(due, 10)).containsExactly("waiting");
            var admission = queue.claimPending(1);
            jedis.lpush(DeliveryQueueRepository.READY_KEY, "waiting");
            jedis.sadd(DeliveryQueueRepository.READY_KEY + ":members", "waiting");
            assertThat(queue.claimReady()).isNull();
            assertThat(jedis.zscore("dispatch:sending:claimed_at", "waiting")).isNull();
            assertThat(queue.enqueueForSend(admission, "one")).isTrue();
            assertThat(jedis.exists("dispatch:send:readmitting")).isFalse();
            assertThat(queue.ack(queue.claimReady())).isTrue();
            assertThat(queue.claimReady()).isNull();
        }
    }

    @Test
    void promotedDispatchedRetryIgnoresAReadyReplayWithoutARetainedFifo() {
        var queue = new DeliveryQueueRepository(pool);
        try (var db = pool.getResource()) {
            admit(queue, db, "retry", "sub", "tenant");
            var first = queue.claimReady();
            assertThat(queue.scheduleRetryOwned(first, 1)).isTrue();
            assertThat(queue.ack(first)).isTrue();
            assertThat(queue.popRetryReady(1, 1)).containsExactly("retry");
            db.lpush(DeliveryQueueRepository.READY_KEY, "retry");
            db.sadd(DeliveryQueueRepository.READY_KEY + ":members", "retry");
            assertThat(queue.claimReady()).isNull();
            assertThat(db.zscore("dispatch:sending:claimed_at", "retry")).isNull();
            assertThat(queue.enqueueForSend(queue.claimPending(1), "tenant")).isTrue();
            assertThat(queue.ack(queue.claimReady())).isTrue();
            assertThat(queue.claimReady()).isNull();
        }
    }

    @Test
    void recoveryRestoresAnAlreadyStrandedPreUpgradeRetryExactlyOnce() {
        var queue = new DeliveryQueueRepository(pool);
        try (var db = pool.getResource()) {
            admit(queue, db, "old", "sub", "tenant");
            var head = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(head, "tenant", Delivery.builder().status(DeliveryStatus.PENDING).build())).isFalse();
            assertThat(queue.deferOwned(head)).isTrue();
            // The earlier worker consumed the due ingress, leaving only its retained order
            // and an unowned timestamp from a replayed ready entry.
            db.zrem("dispatch:retry", "old");
            db.zadd("dispatch:sending:claimed_at", 1, "old");
            assertThat(queue.recoverStaleSends(2)).isOne();
            assertThat(queue.recoverStaleSends(2)).isZero();
            assertThat(db.lrange("dispatch:pending", 0, -1)).containsExactly("old");
            assertThat(queue.enqueueForSend(queue.claimPending(1), "tenant")).isTrue();
            assertThat(queue.ack(queue.claimReady())).isTrue();
            assertThat(db.exists("dispatch:send:readmitting", "dispatch:sending:claimed_at",
                    DeliveryQueueRepository.SEND_SUBSCRIPTIONS)).isZero();
        }
    }

    @Test
    void failedSendClaimRetainsOneReadyCopyThroughRepairAndRecovery() {
        var queue = new DeliveryQueueRepository(pool);
        try (var jedis = pool.getResource()) {
            for (String broken : List.of("dispatch:sending", "dispatch:sending:claimed_at",
                    "dispatch:sending:claim_owner")) {
                jedis.lpush("dispatch:pending", "head");
                queue.enqueueForSend(queue.claimPending(1), "tenant");
                jedis.set(broken, "wrong type");
                assertThatThrownBy(queue::claimReady).isInstanceOf(JedisDataException.class);
                assertThat(jedis.lrange("dispatch:send:ready", 0, -1)).containsExactly("head");

                jedis.del(broken);
                assertThat(queue.recoverStaleSends(Long.MAX_VALUE)).isZero();
                var send = queue.claimReady();
                assertThat(send.deliveryId()).isEqualTo("head");
                assertThat(queue.claimReady()).isNull();
                assertThat(queue.ack(send)).isTrue();
            }
        }
    }

    @Test
    void ackSurvivesOrderingIndexFaultAndReleasesBothFollowersOnce() {
        var queue = new DeliveryQueueRepository(pool);
        try (var jedis = pool.getResource()) {
            for (String id : List.of("head", "follower")) {
                jedis.rpush("dispatch:pending", id);
                queue.enqueueForSend(queue.claimPending(1), "tenant");
            }
            var head = queue.claimReady();
            assertThat(queue.waitForTenantPredecessor(head, "tenant",
                    Delivery.builder().status(DeliveryStatus.PENDING).build())).isFalse();
            String members = "dispatch:ordering:members";
            jedis.hset(members, "parked", "dispatch:ordering:tenant:tenant");
            jedis.rpush("dispatch:ordering:tenant:tenant", "parked");
            jedis.rename(members, "backup");
            jedis.set(members, "wrong type");
            assertThatThrownBy(() -> queue.ack(head)).isInstanceOf(JedisDataException.class);
            jedis.rename("backup", members);
            jedis.set("dispatch:pending", "wrong type");
            assertThatThrownBy(() -> queue.ack(head)).isInstanceOf(JedisDataException.class);
            jedis.del("dispatch:pending");
            assertThat(queue.ack(head)).isTrue();
            assertThat(queue.ack(head)).isFalse();
            assertThat(jedis.lrange("dispatch:pending", 0, -1)).containsExactly("parked");
            assertThat(jedis.lrange("dispatch:send:ready", 0, -1)).containsExactly("follower");
        }
    }

    @Test
    void missingSendingListRestoresOnlyItsLaneHeadAndFencesTheOldOwner() {
        var queue = new DeliveryQueueRepository(pool);
        try (var jedis = pool.getResource()) {
            for (String id : List.of("head", "follower")) {
                jedis.set("delivery:" + id, "{\"subscription_id\":\"shared\"}");
                jedis.rpush("dispatch:pending", id);
                queue.enqueueForSend(queue.claimPending(1), "tenant");
            }
            var lost = queue.claimReady();
            jedis.del("dispatch:sending");
            assertThat(queue.ack(lost)).isFalse();
            assertThat(queue.deadLetterCorruptOwned(lost, 1)).isFalse();
            assertThat(queue.recoverStaleSends(Long.MAX_VALUE)).isOne();
            assertThat(queue.recoverStaleSends(Long.MAX_VALUE)).isZero();
            assertThat(jedis.hget("dispatch:sending:subscriptions", "subscription:shared")).isEqualTo("head");
            var recovered = queue.claimReady();
            assertThat(recovered.deliveryId()).isEqualTo("head");
            assertThat(queue.ack(lost)).isFalse();
            assertThat(jedis.hget("dispatch:sending:subscriptions", "subscription:shared")).isEqualTo("head");
            assertThat(queue.ack(recovered)).isTrue();
            assertThat(queue.claimReady().deliveryId()).isEqualTo("follower");
            assertThat(queue.claimReady()).isNull();
        }
    }

    @Test
    void oneSubscriptionSerializesAcrossTenantsWhileAnotherCanSend() {
        var queue = new DeliveryQueueRepository(pool);
        try (var jedis = pool.getResource()) {
            for (String id : List.of("one", "two", "independent")) {
                String sub = id.equals("independent") ? "other" : "shared";
                jedis.set("delivery:" + id, "{\"subscription_id\":\"" + sub + "\"}");
                jedis.rpush("dispatch:pending", id);
                queue.enqueueForSend(queue.claimPending(1), id);
            }
            var first = queue.claimReady();
            jedis.rpush("dispatch:send:ready", first.deliveryId()); // replayed copy of an active head
            var other = queue.claimReady();
            assertThat(first.deliveryId()).isEqualTo("one");
            assertThat(other.deliveryId()).isEqualTo("independent");
            assertThat(queue.claimReady()).isNull();
            assertThat(queue.ack(other)).isTrue();
            assertThat(queue.ack(first)).isTrue();
            var second = queue.claimReady();
            assertThat(second.deliveryId()).isEqualTo("two");
            assertThat(queue.ack(second)).isTrue();
            assertThat(jedis.exists("dispatch:sending:subscriptions")).isFalse();
        }
    }

    @Test
    void duplicateAdmissionAndReadyReplayCannotReplaceALiveOwnerDuringRepair() {
        var queue = new DeliveryQueueRepository(pool);
        try (var jedis = pool.getResource()) {
            for (String unavailable : List.of("dispatch:sending", "dispatch:sending:claim_owner")) {
                jedis.lpush("dispatch:pending", "head");
                queue.enqueueForSend(queue.claimPending(1), "tenant");
                var head = queue.claimReady();
                jedis.rename(unavailable, "repairing");
                jedis.lpush("dispatch:pending", "head");
                assertThat(queue.enqueueForSend(queue.claimPending(1), "tenant")).isFalse();
                jedis.lpush("dispatch:send:ready", "head");
                assertThat(queue.claimReady()).isNull();
                jedis.rename("repairing", unavailable);
                assertThat(jedis.hget(head.ownerKey(), "head")).isEqualTo(head.claimToken());
                assertThat(queue.ack(head)).isTrue();
            }
        }
    }

    @Test
    void soleReservationSurvivesIndexRepairEvenAfterTheRowExpires() {
        var queue = new DeliveryQueueRepository(pool);
        try (var jedis = pool.getResource()) {
            jedis.set("delivery:only", "{\"subscription_id\":\"shared\"}");
            jedis.lpush("dispatch:pending", "only");
            queue.enqueueForSend(queue.claimPending(1), "a");
            var head = queue.claimReady();
            jedis.del("delivery:only");
            String index = DeliveryQueueRepository.SEND_SUBSCRIPTIONS;
            jedis.rename(index, "repairing");
            assertThatThrownBy(() -> queue.ack(head)).isInstanceOf(JedisDataException.class);
            jedis.set("delivery:next", "{\"subscription_id\":\"shared\"}");
            jedis.lpush("dispatch:pending", "next");
            var admission = queue.claimPending(1);
            assertThatThrownBy(() -> queue.enqueueForSend(admission, "b")).isInstanceOf(JedisDataException.class);
            assertThat(jedis.hget(head.ownerKey(), "only")).isEqualTo(head.claimToken());
            jedis.rename("repairing", index);
            assertThat(queue.enqueueForSend(admission, "b")).isFalse();
            assertThat(queue.ack(head)).isTrue();
            var next = queue.claimReady();
            assertThat(next.deliveryId()).isEqualTo("next");
            assertThat(queue.ack(next)).isTrue();
            assertThat(jedis.exists(index, index + ":in-use", "dispatch:send:ready:members")).isZero();
        }
    }

    @Test
    void lateReadyReplayCannotReserveACompletedDelivery() {
        var queue = new DeliveryQueueRepository(pool);
        try (var jedis = pool.getResource()) {
            for (String id : List.of("finished", "next")) {
                jedis.set("delivery:" + id, "{\"subscription_id\":\"shared\"}");
                jedis.lpush("dispatch:pending", id);
                queue.enqueueForSend(queue.claimPending(1), id);
            }
            var first = queue.claimReady();
            jedis.lpush("dispatch:send:ready", "finished");
            assertThat(queue.ack(first)).isTrue();
            var next = queue.claimReady();
            assertThat(next.deliveryId()).isEqualTo("next");
            assertThat(queue.ack(next)).isTrue();
            assertThat(queue.claimReady()).isNull();
            assertThat(queue.recoverStaleSends(Long.MAX_VALUE)).isZero();
            assertThat(jedis.exists(DeliveryQueueRepository.SEND_SUBSCRIPTIONS)).isFalse();
        }
    }

    @Test
    void indexedReadyHeadCanBeRecoveredAfterTenantMembershipRepair() {
        var queue = new DeliveryQueueRepository(pool);
        try (var jedis = pool.getResource()) {
            jedis.lpush("dispatch:pending", "head");
            queue.enqueueForSend(queue.claimPending(1), "tenant");
            String members = DeliveryQueueRepository.SEND_MEMBERS;
            jedis.rename(members, "repairing");
            assertThat(queue.claimReady()).isNull();
            assertThat(queue.recoverStaleSends(Long.MAX_VALUE)).isZero();
            jedis.rename("repairing", members);
            assertThat(queue.recoverStaleSends(Long.MAX_VALUE)).isOne();
            assertThat(queue.recoverStaleSends(Long.MAX_VALUE)).isZero();
            var head = queue.claimReady();
            assertThat(head.deliveryId()).isEqualTo("head");
            assertThat(queue.ack(head)).isTrue();
        }
    }

    @Test
    void repeatedRecoveryUsesReadyMembershipWithoutScanningTheBacklog() {
        var queue = new DeliveryQueueRepository(pool);
        try (var jedis = pool.getResource()) {
            String ready = DeliveryQueueRepository.READY_KEY;
            jedis.lpush("dispatch:pending", "stale");
            queue.enqueueForSend(queue.claimPending(1), "tenant");
            var old = queue.claimReady();
            // Recovery needs to recognize an already published head after an interrupted handoff.
            jedis.lpush(ready, "stale");
            jedis.sadd(ready + ":members", "stale");
            var scansBefore = jedis.info("commandstats").lines().filter(s -> s.startsWith("cmdstat_lpos:")).findFirst();
            assertThat(queue.recoverStaleSends(Long.MAX_VALUE)).isZero();
            var scansAfter = jedis.info("commandstats").lines().filter(s -> s.startsWith("cmdstat_lpos:")).findFirst();
            assertThat(scansAfter).isEqualTo(scansBefore);
            assertThat(jedis.lrange(ready, 0, -1)).containsExactly("stale");
            var current = queue.claimReady();
            assertThat(current.deliveryId()).isEqualTo("stale");
            assertThat(queue.ack(old)).isFalse();
            assertThat(queue.ack(current)).isTrue();
            assertThat(jedis.exists(ready, ready + ":members")).isZero();
        }
    }

    @Test
    void systemReplayPreservesAdmissionOrderAcrossTenantsAndDeferredFirstAttempts() {
        var queue = new DeliveryQueueRepository(pool);
        try (var jedis = pool.getResource()) {
            var events = List.of("A1", "A2", "B3", "B4", "A5", "C6");
            for (String id : events) {
                jedis.set("delivery:" + id, "{\"subscription_id\":\"system\"}");
                jedis.lpush("dispatch:pending", id);
                queue.enqueueForSend(queue.claimPending(1), id.substring(0, 1));
            }
            var first = queue.claimReady();
            assertThat(first.deliveryId()).isEqualTo("A1");
            assertThat(queue.waitForTenantPredecessor(first, "A", Delivery.builder().status(DeliveryStatus.PENDING).build())).isFalse();
            assertThat(queue.deferOwned(first)).isTrue();
            assertThat(queue.claimReady()).isNull();
            assertThat(queue.popRetryReady(Long.MAX_VALUE, 1)).containsExactly("A1");
            assertThat(queue.enqueueForSend(queue.claimPending(1), "A")).isTrue();
            for (String id : events) {
                var next = queue.claimReady();
                assertThat(next.deliveryId()).isEqualTo(id);
                assertThat(queue.claimReady()).isNull();
                assertThat(queue.ack(next)).isTrue();
            }
            assertThat(jedis.exists("dispatch:send:order:subscription:system", "dispatch:send:resume:A1",
                    DeliveryQueueRepository.SEND_SUBSCRIPTIONS)).isZero();
        }
    }

    @Test
    void legacyReadyHeadSurvivesMissingMembershipWithoutBlockingNewerWork() {
        var queue = new DeliveryQueueRepository(pool);
        try (var jedis = pool.getResource()) {
            String members = DeliveryQueueRepository.SEND_MEMBERS;
            String counter = DeliveryQueueRepository.READY_KEY + ":legacy-remaining";
            admit(queue, jedis, "previous-upgrade", "s", "tenant");
            assertThat(queue.ack(queue.claimReady())).isTrue();
            assertThat(jedis.get(counter)).isEqualTo("0");
            jedis.del(counter); // drained rollback, before restarting the older workers
            String lane = "dispatch:send:tenant:old";
            jedis.hset(members, "old", lane);
            jedis.rpush(lane, "old");
            jedis.lpush(DeliveryQueueRepository.READY_KEY, "old");
            jedis.rename(members, "repairing");
            jedis.lpush("dispatch:pending", "new");
            queue.enqueueForSend(queue.claimPending(1), "other");
            var healthy = queue.claimReady();
            assertThat(healthy.deliveryId()).isEqualTo("new");
            assertThat(queue.ack(healthy)).isTrue();
            assertThat(queue.claimReady()).isNull();
            assertThat(queue.recoverStaleSends(Long.MAX_VALUE)).isZero();
            jedis.rename("repairing", members);
            assertThat(queue.recoverStaleSends(Long.MAX_VALUE)).isOne();
            var restored = queue.claimReady();
            assertThat(restored.deliveryId()).isEqualTo("old");
            assertThat(queue.ack(restored)).isTrue();
            assertThat(queue.recoverStaleSends(Long.MAX_VALUE)).isZero();
        }
    }

    @Test
    void retryAndDeferralRetainOwnershipUntilTheInFlightListIsRestored() throws Exception {
        var queue = new DeliveryQueueRepository(pool);
        var deliveries = new DeliveryRepository(pool, mapper);
        try (var jedis = pool.getResource()) {
            for (boolean defer : List.of(false, true)) {
                String id = defer ? "deferred" : "retry";
                var row = Delivery.builder().deliveryId(id).eventId("evt").subscriptionId(id)
                        .attemptedAt(Instant.now()).status(DeliveryStatus.PENDING).build();
                jedis.set("delivery:" + id, mapper.writeValueAsString(row));
                jedis.lpush("dispatch:pending", id);
                queue.enqueueForSend(queue.claimPending(1), id);
                var claim = queue.claimReady();
                assertThat(queue.waitForTenantPredecessor(claim, id, row)).isFalse();
                jedis.rename("dispatch:sending", "repairing");
                row.setStatus(DeliveryStatus.RETRYING);
                if (defer) assertThat(queue.deferOwned(claim)).isFalse();
                else assertThatThrownBy(() -> deliveries.updateOwnedAndScheduleRetry(row, claim, 100, true))
                        .isInstanceOf(IllegalStateException.class);
                assertThat(jedis.hget(claim.ownerKey(), id)).isEqualTo(claim.claimToken());
                assertThat(jedis.zscore(claim.timeKey(), id)).isNotNull();
                assertThat(jedis.zscore("dispatch:retry", id)).isNull();
                assertThat(deliveries.findById(id).getStatus()).isEqualTo(DeliveryStatus.PENDING);
                jedis.rename("repairing", "dispatch:sending");
                if (defer) assertThat(queue.deferOwned(claim)).isTrue();
                else assertThat(deliveries.updateOwnedAndScheduleRetry(row, claim, 100, true)).isTrue();
                assertThat(jedis.exists("dispatch:sending")).isFalse();
                assertThat(queue.popRetryReady(Long.MAX_VALUE, 1)).containsExactly(id);
                queue.enqueueForSend(queue.claimPending(1), id);
                assertThat(queue.ack(queue.claimReady())).isTrue();
            }
        }
    }

    @Test
    void retryAdvancesOnlyTheLastDispatchTimestampAndPreservesSubscriptionData() throws Exception {
        var queue = new DeliveryQueueRepository(pool);
        var deliveries = new DeliveryRepository(pool, mapper);
        try (var jedis = pool.getResource()) {
            String key = "webhook:shared";
            jedis.setex(key, 300, "{\"last_triggered_at\":\"invalid\",\"consecutive_failures\":3,\"labels\":[],\"n\":9007199254740993}");
            for (int i = 0; i < 3; i++) {
                String id = "attempt-" + i;
                var row = Delivery.builder().deliveryId(id).eventId("evt").subscriptionId("shared")
                        .attemptedAt(Instant.now()).status(DeliveryStatus.PENDING).build();
                jedis.set("delivery:" + id, mapper.writeValueAsString(row));
                jedis.lpush("dispatch:pending", id);
                queue.enqueueForSend(queue.claimPending(1), id);
                var claim = queue.claimReady();
                row.setStatus(DeliveryStatus.RETRYING);
                Instant before = Instant.now();
                assertThat(deliveries.updateOwnedAndScheduleRetry(row, claim, 100, i != 0)).isTrue();
                var saved = mapper.readTree(jedis.get(key));
                if (i == 0) {
                    assertThat(saved.path("last_triggered_at").asText()).isEqualTo("invalid");
                    queue.popRetryReady(Long.MAX_VALUE, 1);
                    queue.enqueueForSend(queue.claimPending(1), id);
                    assertThat(queue.ack(queue.claimReady())).isTrue();
                } else if (i == 1) {
                    assertThat(Instant.parse(saved.path("last_triggered_at").asText())).isBetween(before, Instant.now());
                    ((com.fasterxml.jackson.databind.node.ObjectNode) saved).put("last_triggered_at", "2099-01-01T00:00:00Z");
                    jedis.set(key, saved.toString(), redis.clients.jedis.params.SetParams.setParams().keepttl());
                } else {
                    assertThat(Instant.parse(saved.path("last_triggered_at").asText())).isBetween(before, Instant.now());
                }
                assertThat(saved.path("consecutive_failures").asInt()).isEqualTo(3);
                assertThat(saved.path("n").asLong()).isEqualTo(9007199254740993L);
                assertThat(saved.path("labels").isArray()).isTrue();
                assertThat(jedis.ttl(key)).isPositive();
            }
        }
    }

    @Test
    void serializedOutcomesDetermineHealthAcrossReplicaClockSkew() throws Exception {
        var subscriptions = new SubscriptionRepository(pool, mapper, new CryptoService("", true));
        var queue = new DeliveryQueueRepository(pool);
        var base = Instant.parse("2026-11-29T00:00:00Z");
        try (var jedis = pool.getResource()) {
            jedis.set("webhook:shared", """
                    {"tenant_id":"__system__","status":"ACTIVE","disable_after_failures":1}
                    """);
            for (int millis : List.of(100, 60, 120, 110, 130)) {
                String id = "shared-" + millis;
                var delivery = Delivery.builder().deliveryId(id).subscriptionId("shared")
                        .eventId("event-" + millis).status(DeliveryStatus.PENDING).build();
                jedis.set("delivery:" + id, mapper.writeValueAsString(delivery));
                jedis.lpush("dispatch:pending", id);
                queue.enqueueForSend(queue.claimPending(1), "tenant-" + millis);
                var claim = queue.claimReady();
                var at = base.plusMillis(millis);
                if (millis == 60) {
                    delivery.setStatus(DeliveryStatus.SUCCESS);
                    assertThat(subscriptions.finalizeDeliverySuccess("shared", claim, delivery, at).applied()).isTrue();
                } else {
                    delivery.setStatus(DeliveryStatus.FAILED);
                    var result = subscriptions.finalizeDeliveryFailure("shared", claim, delivery, at, 1,
                            DispatcherEventTask.create("disable-" + id, new Event()),
                            DispatcherEventTask.create("failure-" + id, new Event()), millis != 130);
                    assertThat(result.applied()).isTrue();
                    assertThat(result.disabledNow()).isEqualTo(millis == 110);
                }
                assertThat(queue.ack(claim)).isTrue();
                var row = mapper.readTree(jedis.get("webhook:shared"));
                int expectedFailures = switch (millis) { case 60 -> 0; case 110 -> 2; case 130 -> 3; default -> 1; };
                assertThat(row.path("consecutive_failures").intValue()).isEqualTo(expectedFailures);
                assertThat(row.path("status").textValue()).isEqualTo(expectedFailures >= 2 ? "DISABLED" : "ACTIVE");
            }
            var row = mapper.readTree(jedis.get("webhook:shared"));
            assertThat(row.path("last_triggered_at").textValue()).isEqualTo(base.plusMillis(120).toString());
            assertThat(row.path("last_failure_at").textValue()).isEqualTo(base.plusMillis(130).toString());
            assertThat(row.path("last_success_at").textValue()).isEqualTo(base.plusMillis(60).toString());
        }
    }

    @Test
    void staleHeadRetainsItsClaimUntilTheTenantIndexIsRestored() {
        var queue = new DeliveryQueueRepository(pool);
        try (var jedis = pool.getResource()) {
            for (String id : List.of("head", "follower")) {
                jedis.lpush("dispatch:pending", id);
                queue.enqueueForSend(queue.claimPending(1), "tenant");
            }
            var first = queue.claimReady();
            String members = DeliveryQueueRepository.SEND_MEMBERS;
            jedis.rename(members, "repair-backup");
            assertThat(queue.recoverStaleSends(Long.MAX_VALUE)).isZero();
            assertThatThrownBy(() -> queue.ack(first)).isInstanceOf(JedisDataException.class);
            assertThat(jedis.hget(first.ownerKey(), "head")).isEqualTo(first.claimToken());
            assertThat(jedis.zscore(first.timeKey(), "head")).isNotNull();

            jedis.rename("repair-backup", members);
            assertThat(queue.recoverStaleSends(Long.MAX_VALUE)).isOne();
            assertThat(queue.recoverStaleSends(Long.MAX_VALUE)).isZero();
            var replacement = queue.claimReady();
            assertThat(replacement.deliveryId()).isEqualTo("head");
            assertThat(queue.ack(first)).isFalse();
            assertThat(queue.ack(replacement)).isTrue();
            var follower = queue.claimReady();
            assertThat(follower.deliveryId()).isEqualTo("follower");
            assertThat(queue.ack(follower)).isTrue();
            assertThat(queue.claimReady()).isNull();
        }
    }

    @Test
    void unresolvedRecoveryBatchLeavesOtherTenantsRecoverable() {
        var queue = new DeliveryQueueRepository(pool);
        try (var jedis = pool.getResource()) {
            jedis.lpush("dispatch:pending", "healthy");
            queue.enqueueForSend(queue.claimPending(1), "healthy-tenant");
            var healthy = queue.claimReady();
            jedis.zadd(healthy.timeKey(), 2, "healthy");
            String damagedLane = "dispatch:send:tenant:damaged";
            jedis.set(damagedLane, "wrong type");
            try (var pipeline = jedis.pipelined()) {
                for (int i = 0; i < 1000; i++) {
                    String id = "unresolved-" + i;
                    pipeline.zadd(healthy.timeKey(), 1, id);
                    pipeline.hset(DeliveryQueueRepository.SEND_MEMBERS, id, damagedLane);
                }
                pipeline.sync();
            }
            assertThat(queue.recoverStaleSends(10)).isZero();
            assertThat(queue.recoverStaleSends(10)).isOne();
            var reissued = queue.claimReady();
            assertThat(reissued.deliveryId()).isEqualTo("healthy");
            assertThat(queue.ack(healthy)).isFalse();
            assertThat(queue.ack(reissued)).isTrue();
            assertThat(jedis.zcard(healthy.timeKey())).isEqualTo(1000);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"one", "another-tenant"})
    void inheritedLaneFollowersKeepTheirTargetAndPositionAfterTheLegacyTailDrains(String newerTenant) {
        var queue = new DeliveryQueueRepository(pool);
        try (var db = pool.getResource()) {
            String lane = "dispatch:send:tenant:one";
            for (String id : List.of("f1", "f2", "f3")) {
                db.rpush(lane, id);
                db.hset(DeliveryQueueRepository.SEND_MEMBERS, id, lane);
                db.set("delivery:" + id, "{\"subscription_id\":\"shared\"}");
            }
            db.lpush(DeliveryQueueRepository.READY_KEY, "f1");
            var first = queue.claimReady();
            assertThat(first.subscriptionId()).isEqualTo("shared");
            admit(queue, db, "newer", "shared", newerTenant);
            assertThat(queue.ack(first)).isTrue();
            for (String id : List.of("f2", "f3", "newer")) {
                var next = queue.claimReady();
                assertThat(next.deliveryId()).isEqualTo(id);
                assertThat(next.subscriptionId()).isEqualTo("shared");
                if ("f2".equals(id)) {
                    assertThat(queue.waitForTenantPredecessor(next, "one", Delivery.builder().status(DeliveryStatus.PENDING).build())).isFalse();
                    assertThat(queue.deferOwned(next)).isTrue();
                    assertThat(queue.claimReady()).isNull();
                    assertThat(queue.popRetryReady(Long.MAX_VALUE, 1)).containsExactly(id);
                    queue.enqueueForSend(queue.claimPending(1), "one");
                    next = queue.claimReady();
                    assertThat(next.deliveryId()).isEqualTo(id);
                    assertThat(next.subscriptionId()).isEqualTo("shared");
                }
                assertThat(queue.ack(next)).isTrue();
            }
        }
    }

    @Test
    void modernAdmissionWithoutATargetStillReadmitsARepairedRowAtTheTail() {
        var queue = new DeliveryQueueRepository(pool);
        try (var db = pool.getResource()) {
            db.lpush("dispatch:pending", "repair");
            queue.enqueueForSend(queue.claimPending(1), "tenant");
            admit(queue, db, "already-admitted", "shared", "tenant");
            db.set("delivery:repair", "{\"subscription_id\":\"shared\"}");
            var unbound = queue.claimReady();
            assertThat(unbound.subscriptionId()).isNull();
            queue.requeueChangedTarget(unbound);
            queue.enqueueForSend(queue.claimPending(1), "tenant");
            for (String id : List.of("already-admitted", "repair")) {
                var send = queue.claimReady();
                assertThat(send.deliveryId()).isEqualTo(id);
                assertThat(send.subscriptionId()).isEqualTo("shared");
                assertThat(queue.ack(send)).isTrue();
            }
            assertThat(db.exists(DeliveryQueueRepository.SEND_SUBSCRIPTIONS)).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void oldPreHttpRetryRunsBeforeItsParkedTenantFollower(boolean followerPredatesUpgrade) {
        var queue = new DeliveryQueueRepository(pool);
        try (var db = pool.getResource()) {
            String nativeLane = "dispatch:ordering:tenant:one";
            var pending = Delivery.builder().status(DeliveryStatus.PENDING).build();
            db.rpush(nativeLane, "a");
            db.hset(DeliveryQueueRepository.TENANT_MEMBERS_KEY, "a", nativeLane);
            db.set("delivery:a", "{\"subscription_id\":\"shared\"}");
            if (followerPredatesUpgrade) {
                db.rpush(nativeLane, "b");
                db.hset(DeliveryQueueRepository.TENANT_MEMBERS_KEY, "b", nativeLane);
                db.set("delivery:b", "{\"subscription_id\":\"shared\"}");
            } else {
                admit(queue, db, "b", "shared", "one");
                var parked = queue.claimReady();
                assertThat(queue.waitForTenantPredecessor(parked, "one", pending)).isTrue();
                assertThat(queue.ack(parked, DeliveryQueueRepository.TenantPosition.RETAIN)).isTrue();
            }
            db.zadd("dispatch:retry", 1, "a");
            assertThat(queue.popRetryReady(1, 1)).containsExactly("a");
            queue.enqueueForSend(queue.claimPending(1), "one");
            for (String id : List.of("a", "b")) {
                var next = queue.claimReady();
                assertThat(next.deliveryId()).isEqualTo(id);
                assertThat(next.subscriptionId()).isEqualTo("shared");
                assertThat(queue.waitForTenantPredecessor(next, "one", pending)).isFalse();
                assertThat(queue.ack(next)).isTrue();
                if ("a".equals(id)) {
                    var follower = queue.claimPending(1);
                    assertThat(follower.deliveryId()).isEqualTo("b");
                    queue.enqueueForSend(follower, "one");
                }
            }
            assertThat(db.exists(nativeLane, DeliveryQueueRepository.SEND_SUBSCRIPTIONS)).isZero();
        }
    }

    @Test
    void missingAdmissionListEntryCannotStrandAnOwnedScheduledRetry() {
        var queue = new DeliveryQueueRepository(pool);
        try (var db = pool.getResource()) {
            db.lpush("dispatch:pending", "a");
            var current = queue.claimPending(1);
            assertThat(queue.scheduleRetryOwned(current, 1)).isTrue();
            db.del(current.processingKey());
            assertThat(queue.ack(new ClaimedDelivery("a", "old"))).isFalse();
            assertThat(queue.popRetryReady(1, 1)).isEmpty();
            assertThat(queue.ack(current)).isFalse();
            assertThat(queue.popRetryReady(1, 1)).containsExactly("a");
            assertThat(db.exists(current.ownerKey(), current.timeKey())).isZero();
        }
    }

    @Test
    void persistentAdmissionFailureLeavesSecondClaimForStaleRecovery() {
        var queue = new DeliveryQueueRepository(pool);
        try (var db = pool.getResource()) {
            db.lpush("dispatch:pending", "bad", "next");
            assertThat(queue.returnAdmissionToFront(queue.claimPending(1))).isTrue();
            var second = queue.claimPending(1);
            assertThat(queue.returnAdmissionToFront(second)).isFalse();
            assertThat(db.hget(second.ownerKey(), "bad")).isEqualTo(second.claimToken());
            assertThat(queue.tryAcquireOrderingLock("another-replica", 5000)).isFalse();
            assertThat(queue.recoverStaleProcessing(System.currentTimeMillis() + 10_000, 1)).isOne();
            var recovered = queue.claimPending(1);
            assertThat(recovered.deliveryId()).isEqualTo("bad");
            queue.enqueueForSend(recovered, "tenant");
            assertThat(queue.claimPending(1).deliveryId()).isEqualTo("next");
        }
    }

    @Test
    void legacyReadyBacklogParksBusyHeadsAndClaimsIndependentWorkInOnePoll() {
        var queue = new DeliveryQueueRepository(pool);
        try (var jedis = pool.getResource()) {
            for (int i = 0; i <= 65; i++) {
                String id = "legacy-" + i;
                // The previous format published tenant heads without reserving a subscription.
                jedis.lpush("dispatch:send:ready", id);
                String lane = "dispatch:send:tenant:" + id;
                jedis.hset(DeliveryQueueRepository.SEND_MEMBERS, id, lane);
                jedis.rpush(lane, id);
                String sub = i == 65 ? "independent" : "shared";
                jedis.set("delivery:" + id, "{\"subscription_id\":\"" + sub + "\"}");
            }
            var head = queue.claimReady();
            assertThat(head.deliveryId()).isEqualTo("legacy-0");
            var other = queue.claimReady();
            assertThat(other.deliveryId()).isEqualTo("legacy-65");
            assertThat(queue.ack(other)).isTrue();
            assertThat(jedis.llen("dispatch:send:wait:subscription:shared")).isEqualTo(64);

            // A temporarily unavailable reservation index must leave the owner and FIFO recoverable.
            jedis.rename(DeliveryQueueRepository.SEND_SUBSCRIPTIONS, "reservations-under-repair");
            assertThatThrownBy(() -> queue.ack(head)).isInstanceOf(JedisDataException.class);
            assertThat(jedis.hget(head.ownerKey(), head.deliveryId())).isEqualTo(head.claimToken());
            jedis.rename("reservations-under-repair", DeliveryQueueRepository.SEND_SUBSCRIPTIONS);
            assertThat(queue.ack(head)).isTrue();
            // If a ready row was repaired, transfer its original reservation to the next waiter.
            jedis.set("delivery:legacy-1", "{\"subscription_id\":\"repaired\"}");
            var repaired = queue.claimReady();
            assertThat(repaired.deliveryId()).isEqualTo("legacy-1");
            assertThat(repaired.subscriptionId()).isEqualTo("shared");
            queue.requeueChangedTarget(repaired);
            assertThat(queue.enqueueForSend(queue.claimPending(1), "legacy-1")).isTrue();
            assertThat(queue.claimReady().deliveryId()).isEqualTo("legacy-2");
            assertThat(queue.claimReady().subscriptionId()).isEqualTo("repaired");
            assertThat(queue.claimReady()).isNull();
        }
    }

    @Test
    void missingLegacyWaitListKeepsTheOwnerAndAdmitsOtherTenantsDuringRepair() {
        var queue = new DeliveryQueueRepository(pool);
        try (var db = pool.getResource()) {
            for (String id : List.of("owner", "waiter")) {
                String lane = "dispatch:send:tenant:" + id;
                db.rpush(lane, id);
                db.hset(DeliveryQueueRepository.SEND_MEMBERS, id, lane);
                db.lpush(DeliveryQueueRepository.READY_KEY, id);
                db.set("delivery:" + id, "{\"subscription_id\":\"shared\"}");
            }
            var owner = queue.claimReady();
            assertThat(owner.deliveryId()).isEqualTo("owner");
            assertThat(queue.claimReady()).isNull();
            String wait = "dispatch:send:wait:subscription:shared";
            db.rename(wait, "repair");
            assertThatThrownBy(() -> queue.ack(owner)).isInstanceOf(JedisDataException.class);
            admit(queue, db, "third", "shared", "three");
            admit(queue, db, "other", "independent", "four");
            var other = queue.claimReady();
            assertThat(other.deliveryId()).isEqualTo("other");
            assertThat(queue.ack(other)).isTrue();
            assertThat(queue.claimReady()).isNull();
            db.rename("repair", wait);
            db.hdel(DeliveryQueueRepository.SEND_SUBSCRIPTIONS, "subscription:shared");
            db.lpush(DeliveryQueueRepository.READY_KEY, "waiter");
            assertThat(queue.claimReady()).isNull();
            assertThat(queue.recoverStaleSends(Long.MAX_VALUE)).isOne();
            var recovered = queue.claimReady();
            assertThat(recovered.deliveryId()).isEqualTo("owner");
            assertThat(queue.ack(owner)).isFalse();
            assertThat(queue.ack(recovered)).isTrue();
            for (String id : List.of("waiter", "third")) {
                var next = queue.claimReady();
                assertThat(next.deliveryId()).isEqualTo(id);
                assertThat(queue.claimReady()).isNull();
                assertThat(queue.ack(next)).isTrue();
            }
            assertThat(db.exists(wait, DeliveryQueueRepository.SEND_SUBSCRIPTIONS)).isZero();
        }
    }

    @Test
    void reclaimedOwnerRepairsItsReverseBindingBeforeCompleting() {
        var queue = new DeliveryQueueRepository(pool);
        try (var db = pool.getResource()) {
            admit(queue, db, "head", "shared", "tenant");
            var original = queue.claimReady();
            db.hdel(DeliveryQueueRepository.SEND_SUBSCRIPTIONS, "delivery:head");
            assertThat(queue.recoverStaleSends(Long.MAX_VALUE)).isOne();
            var recovered = queue.claimReady();
            assertThat(recovered.subscriptionId()).isEqualTo("shared");
            assertThat(queue.ack(original)).isFalse();
            assertThat(queue.ack(recovered)).isTrue();
            assertThat(db.exists(DeliveryQueueRepository.SEND_SUBSCRIPTIONS)).isFalse();
        }
    }

    @Test
    void unownedLegacyWaitListHandsOffToItsOldestBoundWaiter() {
        var queue = new DeliveryQueueRepository(pool);
        try (var db = pool.getResource()) {
            String legacy = "older";
            String lane = "dispatch:send:tenant:older";
            String wait = "dispatch:send:wait:subscription:shared";
            db.rpush(lane, legacy);
            db.hset(DeliveryQueueRepository.SEND_MEMBERS, legacy, lane);
            db.rpush(wait, legacy);
            db.hset(DeliveryQueueRepository.SEND_SUBSCRIPTIONS, "delivery:" + legacy, "subscription:shared");
            db.set("delivery:newer", "{\"subscription_id\":\"shared\"}");
            db.lpush("dispatch:pending", "newer");
            var admission = queue.claimPending(1);
            db.set(DeliveryQueueRepository.READY_KEY, "under repair");
            assertThatThrownBy(() -> queue.enqueueForSend(admission, "new-tenant")).isInstanceOf(JedisDataException.class);
            assertThat(db.lindex(wait, 0)).isEqualTo(legacy);
            db.del(DeliveryQueueRepository.READY_KEY);
            queue.enqueueForSend(admission, "new-tenant");
            for (String id : List.of(legacy, "newer")) {
                var send = queue.claimReady();
                assertThat(send.deliveryId()).isEqualTo(id);
                assertThat(send.subscriptionId()).isEqualTo("shared");
                assertThat(queue.claimReady()).isNull();
                assertThat(queue.ack(send)).isTrue();
            }
            assertThat(db.exists(wait, DeliveryQueueRepository.SEND_SUBSCRIPTIONS)).isZero();
        }
    }

    @Test
    void mistypedWaitListBeforeFirstAdmissionIsIsolatedAndRecoversWithoutFreshWork() {
        var queue = new DeliveryQueueRepository(pool);
        try (var db = pool.getResource()) {
            String wait = "dispatch:send:wait:subscription:broken";
            db.set(wait, "under repair");
            admit(queue, db, "first", "broken", "one");
            admit(queue, db, "second", "broken", "two");
            admit(queue, db, "other", "healthy", "three");
            var other = queue.claimReady();
            assertThat(other.deliveryId()).isEqualTo("other");
            assertThat(queue.ack(other)).isTrue();
            assertThat(queue.claimReady()).isNull();
            assertThat(queue.recoverStaleSends(Long.MAX_VALUE)).isZero();
            db.del(wait);
            assertThat(queue.recoverStaleSends(Long.MAX_VALUE)).isOne();
            for (String id : List.of("first", "second")) {
                var send = queue.claimReady();
                assertThat(send.deliveryId()).isEqualTo(id);
                assertThat(queue.ack(send)).isTrue();
            }
            assertThat(db.exists(wait, DeliveryQueueRepository.SEND_SUBSCRIPTIONS)).isZero();
        }
    }

    @Test
    void terminalReadySnapshotAndOlderUnownedTimestampAreRetired() {
        var queue = new DeliveryQueueRepository(pool);
        try (var db = pool.getResource()) {
            for (String status : List.of("SUCCESS", "FAILED")) {
                admit(queue, db, "done", "shared", "tenant");
                var ready = DeliveryQueueRepository.READY_KEY;
                var keys = List.of(ready, ready + ":members", ready + ":legacy-remaining");
                for (var key : keys) db.copy(key, "snapshot:" + key, true);
                var send = queue.claimReady();
                db.set("delivery:done", "{\"subscription_id\":\"shared\",\"status\":\"" + status + "\"}");
                assertThat(queue.ack(send)).isTrue();
                for (var key : keys) db.copy("snapshot:" + key, key, true);
                assertThat(queue.claimReady()).isNull();
                String times = "dispatch:sending:claimed_at";
                assertThat(db.zcard(times)).isZero();
                db.zadd(times, 1, "done");
                assertThat(queue.recoverStaleSends(1)).isZero();
                assertThat(db.zcard(times)).isZero();
            }
        }
    }

    @Test
    void aThousandBusyTenantHeadsLeaveIndependentWorkImmediatelyClaimable() {
        var queue = new DeliveryQueueRepository(pool);
        try (var jedis = pool.getResource()) {
            for (int i = 0; i <= 1024; i++) {
                String id = "busy-" + i;
                jedis.set("delivery:" + id, "{\"subscription_id\":\"shared\"}");
                jedis.lpush("dispatch:pending", id);
                assertThat(queue.enqueueForSend(queue.claimPending(1), id)).isEqualTo(i == 0);
            }
            var busy = queue.claimReady();
            assertThat(busy.deliveryId()).isEqualTo("busy-0");
            String waiting = "dispatch:send:order:subscription:shared";
            assertThat(jedis.llen(waiting)).isEqualTo(1025);
            assertThat(jedis.llen("dispatch:send:ready")).isZero();
            jedis.set("delivery:healthy", "{\"subscription_id\":\"independent\"}");
            jedis.lpush("dispatch:pending", "healthy");
            assertThat(queue.enqueueForSend(queue.claimPending(1), "other")).isTrue();
            var healthy = queue.claimReady();
            assertThat(healthy.deliveryId()).isEqualTo("healthy");
            assertThat(queue.ack(healthy)).isTrue();

            // A duplicate ingress admission for a parked head must keep its existing position.
            jedis.lpush("dispatch:pending", "busy-1");
            assertThat(queue.enqueueForSend(queue.claimPending(1), "busy-1")).isFalse();
            assertThat(jedis.llen(waiting)).isEqualTo(1025);
            for (int i = 1; i <= 1024; i++) {
                assertThat(queue.ack(busy)).isTrue();
                busy = queue.claimReady();
                assertThat(busy.deliveryId()).isEqualTo("busy-" + i);
            }
            assertThat(queue.ack(busy)).isTrue();
            assertThat(queue.claimReady()).isNull();
            assertThat(jedis.exists(waiting, "dispatch:sending:subscriptions")).isZero();
        }
    }

    @ParameterizedTest
    @CsvSource({"204,0", "503,0", "503,3"})
    void retargetInsideHttpAttemptPreservesRowAndReadmitsOnEveryOutcome(int status, int retries) throws Exception {
        var queue = new DeliveryQueueRepository(pool);
        var store = new DeliveryRepository(pool, mapper);
        var registry = new SimpleMeterRegistry();
        var metrics = new CyclesMetrics(registry, true);
        var subscriptions = new SubscriptionRepository(pool, mapper, new CryptoService("", true));
        var transport = mock(Transport.class);
        var handler = new DeliveryHandler(store, new EventRepository(pool, mapper),
                subscriptions, queue, transport, metrics, new EventPayloadValidator(metrics),
                mock(WebhookUrlGuard.class), 86_400_000);
        try (var db = pool.getResource()) {
            var row = Delivery.builder().deliveryId("moving").eventId("evt").eventType("tenant.created")
                    .subscriptionId("old").attemptedAt(Instant.now()).attempts(0).status(DeliveryStatus.PENDING).build();
            String webhook = "{\"subscription_id\":\"old\",\"tenant_id\":\"__system__\",\"status\":\"ACTIVE\","
                    + "\"url\":\"https://example.test\",\"retry_policy\":{\"max_retries\":" + retries + "}}";
            db.set("webhook:old", webhook);
            db.set("webhook:secret:old", "test");
            db.set("delivery:moving", mapper.writeValueAsString(row));
            db.set("event:evt", mapper.writeValueAsString(Event.builder().eventId("evt").eventType("tenant.created")
                    .category("tenant").tenantId("tenant").timestamp(Instant.now())
                    .data(Map.of("tenant_id", "tenant", "new_status", "ACTIVE")).build()));
            when(transport.deliver(any(), any(), anyString(), any(), any())).thenAnswer(call -> {
                row.setSubscriptionId("new");
                db.set("delivery:moving", mapper.writeValueAsString(row));
                return TransportResult.builder().success(status == 204)
                        .statusCode(status).latencyMs(1).build();
            });
            db.lpush("dispatch:pending", "moving");
            queue.enqueueForSend(queue.claimPending(1), "tenant");
            var send = queue.claimReady();
            assertThat(handler.handle(send)).isEqualTo(DeliveryQueueRepository.TenantPosition.CLAIM_RESOLVED);
            assertThat(registry.get(CyclesMetrics.DELIVERY_RETARGETED_RESULT)
                    .tag("status_code_family", status == 204 ? "2xx" : "5xx").counter().count()).isEqualTo(1);
            assertThat(registry.find(CyclesMetrics.DELIVERY_SUCCESS).counter()).isNull();
            assertThat(queue.ack(send)).isFalse();
            assertThat(db.get("delivery:moving")).isEqualTo(mapper.writeValueAsString(row));
            assertThat(db.get("webhook:old")).isEqualTo(webhook);
            assertThat(db.zcard("dispatch:retry")).isZero();
            assertThat(db.lrange("dispatch:pending", 0, -1)).containsExactly("moving");
            queue.enqueueForSend(queue.claimPending(1), "tenant");
            var current = queue.claimReady();
            assertThat(current.subscriptionId()).isEqualTo("new");
            assertThat(queue.ack(current)).isTrue();
        }
    }

    private void seedPending(Jedis db, String webhook) throws Exception {
        db.set("webhook:sub", webhook);
        db.set("webhook:secret:sub", "test");
        var row = Delivery.builder().deliveryId("del").eventId("evt").eventType("tenant.created")
                .subscriptionId("sub").attemptedAt(Instant.now()).attempts(0).status(DeliveryStatus.PENDING).build();
        db.set("delivery:del", mapper.writeValueAsString(row));
        db.set("event:evt", mapper.writeValueAsString(Event.builder().eventId("evt").eventType("tenant.created")
                .category("tenant").tenantId("tenant").timestamp(Instant.now())
                .data(Map.of("tenant_id", "tenant", "new_status", "ACTIVE")).build()));
    }

    @Test
    void retryScheduleRecoveryUsesSavedAttemptBeforeSendingAgain() throws Exception {
        var queue = new DeliveryQueueRepository(pool);
        var store = new DeliveryRepository(pool, mapper);
        var transport = mock(Transport.class);
        var metrics = new CyclesMetrics(new SimpleMeterRegistry(), true);
        var handler = new DeliveryHandler(store, new EventRepository(pool, mapper),
                new SubscriptionRepository(pool, mapper, new CryptoService("", true)), queue,
                transport, metrics, new EventPayloadValidator(metrics), mock(WebhookUrlGuard.class), 86_400_000);
        try (var db = pool.getResource()) {
            seedPending(db, "{\"subscription_id\":\"sub\",\"tenant_id\":\"__system__\",\"status\":\"ACTIVE\","
                    + "\"url\":\"https://example.test\",\"retry_policy\":{\"max_retries\":1,\"initial_delay_ms\":100}}");
            db.lpush("dispatch:pending", "del");
            queue.enqueueForSend(queue.claimPending(1), "tenant");
            var claim = queue.claimReady();
            when(transport.deliver(any(), any(), anyString(), any(), any())).thenAnswer(call -> {
                db.set("dispatch:retry", "under repair");
                return TransportResult.builder().statusCode(503).latencyMs(1).build();
            });
            assertThatThrownBy(() -> handler.handle(claim)).isInstanceOf(IllegalStateException.class);
            var saved = store.findById("del");
            assertThat(saved.getAttempts()).isOne();
            assertThat(saved.getRetryCommit().dispatchedAt()).isNotNull();
            assertThatThrownBy(() -> handler.handle(claim)).isInstanceOf(IllegalStateException.class);
            db.del("dispatch:retry");
            db.set("event:evt", "{broken"); // scheduling only needs the stored HTTP outcome
            assertThat(queue.deferOwned(claim)).isTrue();
            assertThat(queue.popRetryReady(Long.MAX_VALUE, 1)).containsExactly("del");
            var admission = queue.claimPending(1);
            queue.enqueueForSend(admission, handler.routingTenant(admission));
            assertThat(handler.handle(queue.claimReady())).isEqualTo(DeliveryQueueRepository.TenantPosition.CLAIM_RESOLVED);
            assertThat(store.findById("del").getRetryCommit()).isNull();
            assertThat(db.zscore("dispatch:retry", "del")).isEqualTo((double)saved.getNextRetryAt().toEpochMilli());
            org.mockito.Mockito.verify(transport).deliver(any(), any(), anyString(), any(), any());
        }
    }

    /** One delivered HTTP result whose subscription finalization initially failed. */
    private class TerminalRecovery {
        final DeliveryQueueRepository queue = new DeliveryQueueRepository(pool);
        final DeliveryRepository store = new DeliveryRepository(pool, mapper);
        final Transport transport = mock(Transport.class);
        final DeliveryHandler handler;
        final Jedis db;
        final String webhook = "{\"subscription_id\":\"sub\",\"tenant_id\":\"__system__\",\"status\":\"ACTIVE\","
                + "\"url\":\"https://example.test\",\"retry_policy\":{\"max_retries\":0,\"initial_delay_ms\":100}}";
        Instant returnedAt;

        TerminalRecovery(Jedis db, int code, boolean concurrentEdits) throws Exception {
            this.db = db;
            var metrics = new CyclesMetrics(new SimpleMeterRegistry(), true);
            var healthMapper = spy(mapper);
            var subscriptions = new SubscriptionRepository(pool, healthMapper, new CryptoService("", true));
            var events = new EventRepository(pool, mapper);
            ReflectionTestUtils.setField(events, "eventTtlDays", 90);
            handler = new DeliveryHandler(store, events, subscriptions, queue,
                    transport, metrics, new EventPayloadValidator(metrics), mock(WebhookUrlGuard.class), 86_400_000);
            seedPending(db, webhook);
            if (concurrentEdits) {
                var remainingEdits = new AtomicInteger(SubscriptionRepository.MAX_CAS_ATTEMPTS);
                doAnswer(call -> {
                    int revision = remainingEdits.getAndDecrement();
                    if (revision > 0) db.set("webhook:sub", webhook.substring(0, webhook.length() - 1) + ",\"revision\":" + revision + "}");
                    return call.callRealMethod();
                }).when(healthMapper).writeValueAsString(any(ObjectNode.class));
            }
            when(transport.deliver(any(), any(), anyString(), any(), any())).thenAnswer(call -> {
                Delivery sent = call.getArgument(3);
                assertThat(store.findById("del").getTraceId()).isEqualTo(sent.getTraceId());
                Thread.sleep(20);
                returnedAt = Instant.now();
                if (!concurrentEdits) db.set("webhook:sub", "{broken");
                return TransportResult.builder().statusCode(code).success(code == 200).latencyMs(1).build();
            });
            db.lpush("dispatch:pending", "del");
            var first = claim();
            assertThatThrownBy(() -> handler.handle(first)).isInstanceOf(IllegalStateException.class);
            var delivery = store.findById("del");
            assertThat(delivery.getStatus()).isEqualTo(code == 200 ? DeliveryStatus.SUCCESS : DeliveryStatus.FAILED);
            assertThat(delivery.getAttempts()).isOne();
            assertThat(delivery.getTerminalHealth().failureStaged()).isFalse();
            assertThat(db.zcard(EventRepository.DISPATCHER_OUTBOX_PENDING_KEY)).isZero();
            assertThat(queue.deferOwned(first)).isTrue();
            assertThat(queue.popRetryReady(Long.MAX_VALUE, 1)).containsExactly("del");
        }

        DeliveryQueueRepository.ClaimedDelivery claim() {
            var admission = queue.claimPending(1);
            queue.enqueueForSend(admission, handler.routingTenant(admission));
            return queue.claimReady();
        }

        void reconcile() {
            var claim = claim();
            assertThat(queue.ack(claim, handler.handle(claim))).isTrue();
            assertThat(store.findById("del").getTerminalHealth()).isNull();
            assertThat(db.zcard(EventRepository.DISPATCHER_OUTBOX_PENDING_KEY)).isZero();
            org.mockito.Mockito.verify(transport).deliver(any(), any(), anyString(), any(), any());
        }
    }

    @ParameterizedTest
    @CsvSource({"200,false", "503,false", "200,true", "503,true"})
    void terminalResponseSurvivesHealthFailureWithoutAnotherSend(int code, boolean concurrentEdits) throws Exception {
        try (var db = pool.getResource()) {
            var recovery = new TerminalRecovery(db, code, concurrentEdits);
            if (!concurrentEdits) db.set("webhook:sub", recovery.webhook);
            recovery.reconcile();
            var health = mapper.readTree(db.get("webhook:sub"));
            assertThat(health.has(code == 200 ? "last_success_at" : "last_failure_at")).isTrue();
            assertThat(Instant.parse(health.path("last_triggered_at").asText())).isBefore(recovery.returnedAt);
            if (concurrentEdits) assertThat(health.path("revision").asInt()).isOne();
        }
    }

    @ParameterizedTest
    @CsvSource({"200,false", "503,false", "503,true"})
    void permanentCorruptionSkipsHealthAndPreservesTheFinalOutcome(int code, boolean wrongType) throws Exception {
        try (var db = pool.getResource()) {
            var recovery = new TerminalRecovery(db, code, false);
            var checkpoint = recovery.store.findById("del").getTerminalHealth();
            if (wrongType) {
                db.del("webhook:sub");
                db.rpush("webhook:sub", "corrupt");
            }
            recovery.reconcile();
            if (wrongType) assertThat(db.lindex("webhook:sub", 0)).isEqualTo("corrupt");
            else assertThat(db.get("webhook:sub")).isEqualTo("{broken");
            if (code == 503) assertThat(db.exists("event:" + checkpoint.failed().event().getEventId())).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"outbox", "health"})
    void refusedTerminalWriteKeepsTheReceiptAndRecoveryAccountsExactlyOnce(String deniedWrite) throws Exception {
        try (var db = pool.getResource()) {
            var recovery = new TerminalRecovery(db, 503, false);
            var webhook = (ObjectNode)mapper.readTree(recovery.webhook);
            webhook.put("consecutive_failures", 10);
            db.set("webhook:sub", mapper.writeValueAsString(webhook));
            var claim = recovery.claim();
            var row = recovery.store.findById("del");
            var receipt = row.getTerminalHealth();

            if (deniedWrite.equals("outbox")) {
                db.aclSetUser("terminal-test", "on", ">fixture", "+@all", "~*", "-zadd");
            } else {
                // Allow EVAL for every key and SET for outbox/delivery keys, but deny SET on the subscription.
                db.aclSetUser("terminal-test", "on", ">fixture", "+@all", "~*", "-set", "(+set ~dispatcher:* ~delivery:*)");
            }
            var config = redis.clients.jedis.DefaultJedisClientConfig.builder().user("terminal-test").password("fixture").build();
            try (var restricted = new JedisPool(new redis.clients.jedis.HostAndPort(REDIS.getHost(), REDIS.getMappedPort(6379)), config)) {
                var repository = new SubscriptionRepository(restricted, mapper, new CryptoService("", true));
                assertThatThrownBy(() -> repository.finalizeDeliveryFailure("sub", claim, row, row.getCompletedAt(),
                        receipt.disableAfter(), receipt.disabled(), receipt.failed(), true)).isInstanceOf(IllegalStateException.class);
            } finally {
                db.aclDelUser("terminal-test");
            }
            assertThat(db.get("delivery:del")).isEqualTo(row.getCheckpointSnapshot());
            assertThat(mapper.readTree(db.get("webhook:sub"))).isEqualTo(webhook);
            assertThat(db.exists(EventRepository.dispatcherOutboxTaskKey(receipt.failed().taskId()))).isFalse();
            assertThat(db.zcard(EventRepository.DISPATCHER_OUTBOX_PENDING_KEY)).isZero();

            assertThat(recovery.queue.ack(claim, recovery.handler.handle(claim))).isTrue();
            assertThat(recovery.store.findById("del").getTerminalHealth()).isNull();
            var health = mapper.readTree(db.get("webhook:sub"));
            assertThat(health.path("consecutive_failures").asInt()).isEqualTo(11);
            assertThat(health.path("status").asText()).isEqualTo("DISABLED");
            assertThat(db.exists("event:" + receipt.failed().event().getEventId())).isTrue();
            assertThat(db.exists("event:" + receipt.disabled().event().getEventId())).isTrue();
            org.mockito.Mockito.verify(recovery.transport).deliver(any(), any(), anyString(), any(), any());
        }
    }

    @Test
    void legacyReceiptHonorsItsStagedEventAndNormalizesItsThreshold() throws Exception {
        try (var db = pool.getResource()) {
            var recovery = new TerminalRecovery(db, 503, false);
            var event = recovery.store.findById("del").getTerminalHealth().failed().event();
            var row = (ObjectNode)mapper.readTree(db.get("delivery:del"));
            var receipt = (ObjectNode)row.get("_terminal_health");
            receipt.remove("outcome");
            receipt.put("failureStaged", true);
            receipt.put("disableAfter", 0);
            db.set("delivery:del", mapper.writeValueAsString(row));
            db.set("webhook:sub", recovery.webhook);
            recovery.reconcile();
            assertThat(mapper.readTree(db.get("webhook:sub")).path("consecutive_failures").asInt()).isOne();
            assertThat(db.exists("event:" + event.getEventId())).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 503})
    void aTerminalReceiptForARetargetedRowFinalizesTheContactedSubscription(int code) throws Exception {
        try (var db = pool.getResource()) {
            var recovery = new TerminalRecovery(db, code, false);
            db.set("webhook:sub", recovery.webhook);
            var row = (ObjectNode)mapper.readTree(db.get("delivery:del"));
            row.put("subscription_id", "replacement");
            db.set("delivery:del", mapper.writeValueAsString(row));
            db.set("webhook:replacement", recovery.webhook.replace("\"sub\"", "\"replacement\""));
            db.zadd("deliveries:replacement", 123, "del");
            db.zadd("deliveries:replacement", 124, "other");
            // Some retargets leave the original admin index entry in place.
            if (code == 503) db.zadd("deliveries:sub", 121, "del");

            recovery.reconcile();

            var stored = recovery.store.findById("del");
            assertThat(stored.getSubscriptionId()).isEqualTo("sub");
            assertThat(db.zscore("deliveries:replacement", "del")).isNull();
            assertThat(db.zscore("deliveries:replacement", "other")).isEqualTo(124.0);
            assertThat(db.zscore("deliveries:sub", "del")).isEqualTo(code == 503 ? 121.0 : 123.0);
            assertThat(stored.getStatus()).isEqualTo(code == 200 ? DeliveryStatus.SUCCESS : DeliveryStatus.FAILED);
            // Health belongs to the endpoint that answered, not to the new target.
            assertThat(mapper.readTree(db.get("webhook:sub")).has(code == 200 ? "last_success_at" : "last_failure_at")).isTrue();
            assertThat(mapper.readTree(db.get("webhook:replacement")).has("last_triggered_at")).isFalse();
        }
    }

    @Test
    void aCheckpointIsRefusedOnceTheAttemptWasAlreadyCommitted() throws Exception {
        var queue = new DeliveryQueueRepository(pool);
        var store = new DeliveryRepository(pool, mapper);
        try (var db = pool.getResource()) {
            seedPending(db, "{\"subscription_id\":\"sub\",\"status\":\"ACTIVE\"}");
            db.lpush("dispatch:pending", "del");
            var claim = queue.claimPending(1);
            var committed = store.findById("del");
            committed.setStatus(DeliveryStatus.RETRYING);
            committed.setAttempts(1);
            committed.setNextRetryAt(Instant.now().plusSeconds(60));
            db.set("delivery:del", mapper.writeValueAsString(committed));
            String before = db.get("delivery:del");
            var receipt = new Delivery.RetryCommit("sub", "tenant", 5, Instant.now());

            // The stored row already holds attempt 1: the retry commit applied and only its reply was lost.
            assertThat(store.checkpointRetry(committed, claim, receipt)).isFalse();
            assertThat(db.get("delivery:del")).isEqualTo(before);

            // A following attempt that really failed to commit is checkpointed.
            committed.setAttempts(2);
            assertThat(store.checkpointRetry(committed, claim, receipt)).isTrue();
            assertThat(store.findById("del").getRetryCommit()).isEqualTo(receipt);
        }
    }

    @ParameterizedTest
    @CsvSource({"status,SUCCESS"})
    void inconsistentCheckpointQuarantineRequiresTheExactSnapshot(String field, String value) throws Exception {
        try (var db = pool.getResource()) {
            var recovery = new TerminalRecovery(db, 503, false);
            var event = recovery.store.findById("del").getTerminalHealth().failed().event();
            var row = (ObjectNode)mapper.readTree(db.get("delivery:del"));
            row.put(field, value);
            String invalid = mapper.writeValueAsString(row);
            db.set("delivery:del", invalid);
            var admission = recovery.queue.claimPending(1);
            assertThatThrownBy(() -> recovery.handler.routingTenant(admission))
                    .isInstanceOfSatisfying(DeliveryRepository.CorruptDeliveryRecordException.class,
                            corrupt -> assertThat(corrupt.snapshot()).isEqualTo(invalid));
            assertThat(recovery.queue.quarantineOwned(admission, 1, null, "obsolete snapshot"))
                    .isEqualTo(DeliveryQueueRepository.QuarantineOutcome.SNAPSHOT_CHANGED);
            assertThat(recovery.queue.deadLetterCorruptOwned(admission, 1, null, "obsolete snapshot")).isFalse();
            assertThat(recovery.queue.deadLetterCorruptOwned(admission, 2, null, invalid)).isTrue();
            assertThat(db.llen("dispatch:failed")).isOne();
            assertThat(db.zcard(EventRepository.DISPATCHER_OUTBOX_PENDING_KEY)).isZero();
            assertThat(db.exists("event:" + event.getEventId())).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"{broken", "[]", "{} {}", "wrong-type"})
    void brokenHealthSnapshotDuringHttpCannotResetTheRetryBudget(String damage) throws Exception {
        var queue = new DeliveryQueueRepository(pool);
        var store = new DeliveryRepository(pool, mapper);
        var metrics = new CyclesMetrics(new SimpleMeterRegistry(), true);
        var subscriptions = new SubscriptionRepository(pool, mapper, new CryptoService("", true));
        var transport = mock(Transport.class);
        var handler = new DeliveryHandler(store, new EventRepository(pool, mapper), subscriptions, queue,
                transport, metrics, new EventPayloadValidator(metrics), mock(WebhookUrlGuard.class), 86_400_000);
        try (var db = pool.getResource()) {
            String webhook = "{\"subscription_id\":\"sub\",\"tenant_id\":\"__system__\",\"status\":\"ACTIVE\","
                    + "\"url\":\"https://example.test\",\"retry_policy\":{\"max_retries\":1,\"initial_delay_ms\":100}}";
            db.set("webhook:sub", webhook);
            db.set("webhook:secret:sub", "test");
            var row = Delivery.builder().deliveryId("del").eventId("evt").eventType("tenant.created")
                    .subscriptionId("sub").attemptedAt(Instant.now()).attempts(0).status(DeliveryStatus.PENDING).build();
            db.set("delivery:del", mapper.writeValueAsString(row));
            db.set("event:evt", mapper.writeValueAsString(Event.builder().eventId("evt").eventType("tenant.created")
                    .category("tenant").tenantId("tenant").timestamp(Instant.now())
                    .data(Map.of("tenant_id", "tenant", "new_status", "ACTIVE")).build()));
            var failed = TransportResult.builder().statusCode(503).latencyMs(1).build();
            when(transport.deliver(any(), any(), anyString(), any(), any())).thenAnswer(call -> {
                if ("wrong-type".equals(damage)) {
                    db.del("webhook:sub");
                    db.rpush("webhook:sub", "under repair");
                } else {
                    db.set("webhook:sub", damage);
                }
                return failed;
            }).thenReturn(failed);
            db.lpush("dispatch:pending", "del");
            queue.enqueueForSend(queue.claimPending(1), "tenant");
            var first = queue.claimReady();
            assertThat(handler.handle(first)).isEqualTo(DeliveryQueueRepository.TenantPosition.CLAIM_RESOLVED);
            var retry = store.findById("del");
            assertThat(retry.getStatus()).isEqualTo(DeliveryStatus.RETRYING);
            assertThat(retry.getAttempts()).isOne();
            assertThat(db.zscore("dispatch:retry", "del")).isEqualTo((double) retry.getNextRetryAt().toEpochMilli());
            assertThat(queue.ack(first)).isFalse();
            if ("wrong-type".equals(damage)) assertThat(db.lindex("webhook:sub", 0)).isEqualTo("under repair");
            else assertThat(db.get("webhook:sub")).isEqualTo(damage);
            db.set("webhook:sub", webhook);
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() ->
                    assertThat(queue.popRetryReady(System.currentTimeMillis(), 1)).containsExactly("del"));
            queue.enqueueForSend(queue.claimPending(1), "tenant");
            var second = queue.claimReady();
            assertThat(queue.ack(second, handler.handle(second))).isTrue();
            assertThat(store.findById("del").getAttempts()).isEqualTo(2);
            assertThat(store.findById("del").getStatus()).isEqualTo(DeliveryStatus.FAILED);
            assertThat(db.zcard("dispatch:retry")).isZero();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void subscriptionKeyPermissionsDoNotBlockAnOwnedRetry(boolean canRead) throws Exception {
        var queue = new DeliveryQueueRepository(pool);
        try (var db = pool.getResource()) {
            db.aclSetUser("retry-test", "on", ">fixture", "+@all", "~delivery:*", "~dispatch:*");
            if (canRead) db.aclSetUser("retry-test", "%R~webhook:*");
            var config = redis.clients.jedis.DefaultJedisClientConfig.builder().user("retry-test").password("fixture").build();
            try (var limited = new JedisPool(new redis.clients.jedis.HostAndPort(REDIS.getHost(), REDIS.getMappedPort(6379)), config)) {
                var store = new DeliveryRepository(limited, mapper);
                db.set("webhook:sub", "{\"status\":\"ACTIVE\"}");
                var row = Delivery.builder().deliveryId("limited").subscriptionId("sub").eventId("evt")
                        .status(DeliveryStatus.PENDING).attemptedAt(Instant.now()).build();
                db.set("delivery:limited", mapper.writeValueAsString(row));
                db.lpush("dispatch:pending", "limited");
                queue.enqueueForSend(queue.claimPending(1), "tenant");
                var send = queue.claimReady();
                row.setStatus(DeliveryStatus.RETRYING);
                row.setAttempts(1);
                assertThat(store.updateOwnedAndScheduleRetry(row, send, 100, true)).isTrue();
                assertThat(store.findById("limited").getAttempts()).isOne();
                assertThat(db.zscore("dispatch:retry", "limited")).isEqualTo(100d);
                assertThat(db.get("webhook:sub")).isEqualTo("{\"status\":\"ACTIVE\"}");
                assertThat(queue.ack(send)).isFalse();
            } finally {
                db.aclDelUser("retry-test");
            }
        }
    }

    @Test
    void repeatedConcurrentHealthEditsPreserveTheLastAdminWriteAndCommitTheRetry() throws Exception {
        var queue = new DeliveryQueueRepository(pool);
        var racingMapper = spy(mapper);
        var store = new DeliveryRepository(pool, racingMapper);
        try (var db = pool.getResource()) {
            var row = Delivery.builder().deliveryId("racing").eventId("evt").subscriptionId("sub")
                    .attemptedAt(Instant.now()).status(DeliveryStatus.PENDING).attempts(0).build();
            db.set("delivery:racing", mapper.writeValueAsString(row));
            db.set("webhook:sub", "{}");
            var revisions = new AtomicInteger();
            doAnswer(call -> {
                db.set("webhook:sub", "{\"revision\":" + revisions.incrementAndGet() + "}");
                return call.callRealMethod();
            }).when(racingMapper).writeValueAsString(any(ObjectNode.class));
            db.lpush("dispatch:pending", "racing");
            queue.enqueueForSend(queue.claimPending(1), "tenant");
            var send = queue.claimReady();
            row.setStatus(DeliveryStatus.RETRYING);
            row.setAttempts(1);
            row.setNextRetryAt(Instant.now().plusSeconds(1));
            long due = row.getNextRetryAt().toEpochMilli();
            assertThat(store.updateOwnedAndScheduleRetry(row, send, due, true)).isTrue();
            assertThat(revisions.get()).isEqualTo(2);
            assertThat(db.get("webhook:sub")).isEqualTo("{\"revision\":2}");
            assertThat(db.zscore("dispatch:retry", "racing")).isEqualTo((double) due);
            assertThat(store.findById("racing").getAttempts()).isOne();
            assertThat(queue.ack(send)).isFalse();
            assertThat(store.updateOwnedAndScheduleRetry(row, send, due + 1000, true)).isFalse();
            assertThat(db.zscore("dispatch:retry", "racing")).isEqualTo((double) due);
        }
    }

    @Test
    void retryCommitFinishesTheSendClaimAndWakesExactlyOneFollower() throws Exception {
        var queue = new DeliveryQueueRepository(pool);
        var store = new DeliveryRepository(pool, mapper);
        var row = Delivery.builder().deliveryId("send-commit").eventId("evt-send-commit")
                .subscriptionId("sub-send-commit").attemptedAt(Instant.now()).status(DeliveryStatus.PENDING).build();
        try (var jedis = pool.getResource()) {
            jedis.set("delivery:send-commit", mapper.writeValueAsString(row));
            for (var id : List.of("send-commit", "send-successor")) {
                jedis.rpush("dispatch:pending", id);
                queue.enqueueForSend(queue.claimPending(1), "commit-tenant");
            }
            jedis.set("delivery:cross-tenant", "{\"subscription_id\":\"sub-send-commit\"}");
            jedis.rpush("dispatch:pending", "cross-tenant");
            assertThat(queue.enqueueForSend(queue.claimPending(1), "other-tenant")).isFalse();
            var send = queue.claimReady();
            assertThat(send.deliveryId()).isEqualTo("send-commit");
            assertThat(queue.waitForTenantPredecessor(send, "commit-tenant", row)).isFalse();
            long due = System.currentTimeMillis() + 60_000;
            row.setStatus(DeliveryStatus.RETRYING);
            row.setNextRetryAt(Instant.ofEpochMilli(due));
            jedis.set("dispatch:send:ready", "wrong type");
            assertThatThrownBy(() -> store.updateOwnedAndScheduleRetry(row, send, due, true))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(store.findById("send-commit").getStatus()).isEqualTo(DeliveryStatus.PENDING);
            jedis.del("dispatch:send:ready");
            assertThat(store.updateOwnedAndScheduleRetry(row, send, due, true)).isTrue();
            assertThat(queue.recoverStaleSends(Long.MAX_VALUE)).isZero();
            assertThat(queue.ack(send)).isFalse();
            assertThat(jedis.zscore("dispatch:retry", "send-commit")).isEqualTo((double) due);
            var waiter = queue.claimReady();
            assertThat(waiter.deliveryId()).isEqualTo("cross-tenant");
            assertThat(queue.ack(waiter)).isTrue();
            var next = queue.claimReady();
            assertThat(next.deliveryId()).isEqualTo("send-successor");
            assertThat(queue.ack(next)).isTrue();
            assertThat(queue.claimReady()).isNull();
            jedis.zrem("dispatch:retry", "send-commit");
        }
    }

    @Test
    void independentTenantsCanBeClaimedWhileACrashedHeadKeepsItsPosition() {
        var queue = new DeliveryQueueRepository(pool);
        try (Jedis jedis = pool.getResource()) {
            for (String id : List.of("lane-a1", "lane-a2", "lane-b1", "lane-c1")) {
                jedis.lpush("dispatch:pending", id);
                var ingress = queue.claimPending(1);
                queue.enqueueForSend(ingress, id.substring(0, 6));
                queue.enqueueForSend(ingress, "wrong-tenant"); // late admission replay
            }
            var a = queue.claimReady();
            var b = queue.claimReady();
            assertThat(a.deliveryId()).isEqualTo("lane-a1");
            assertThat(b.deliveryId()).isEqualTo("lane-b1");
            jedis.zadd("dispatch:sending:claimed_at", 1, a.deliveryId());
            assertThat(queue.recoverStaleSends(1)).isOne();
            var c = queue.claimReady();
            assertThat(c.deliveryId()).isEqualTo("lane-c1");
            var replacement = queue.claimReady();
            assertThat(replacement.deliveryId()).isEqualTo(a.deliveryId());
            assertThat(queue.ack(a)).isFalse();
            assertThat(queue.claimReady()).isNull();
            assertThat(queue.ack(replacement)).isTrue();
            var follower = queue.claimReady();
            assertThat(follower.deliveryId()).isEqualTo("lane-a2");
            assertThat(queue.ack(follower)).isTrue();
            assertThat(queue.ack(b)).isTrue();
            assertThat(queue.ack(c)).isTrue();
            assertThat(jedis.exists("dispatch:send:members", "dispatch:sending", "dispatch:send:ready")).isZero();
        }
    }

    @Test
    void concurrentFailuresAreNeverLostAndDisableExactlyOnce() throws Exception {
        SubscriptionRepository repository = new SubscriptionRepository(pool, mapper, new CryptoService("", true));
        int calls = 50;
        try (Jedis jedis = pool.getResource()) {
            jedis.set("webhook:concurrent", """
                    {"subscription_id":"concurrent","status":"ACTIVE",
                     "consecutive_failures":0,"disable_after_failures":25,
                     "url":"https://operator-edited.example/hook"}
                    """);
            for (int i = 0; i < calls; i++) {
                String id = "concurrent-" + i;
                jedis.set("delivery:" + id, mapper.writeValueAsString(Delivery.builder()
                        .deliveryId(id)
                        .subscriptionId("concurrent")
                        .eventId("event-" + i)
                        .eventType("tenant.created")
                        .status(DeliveryStatus.PENDING)
                        .attempts(5)
                        .build()));
                jedis.hset("dispatch:processing:claim_owner", id, "claim-" + id);
            }
        }

        ExecutorService executor = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        List<Callable<SubscriptionRepository.TerminalFailureUpdate>> tasks = new ArrayList<>();
        for (int i = 0; i < calls; i++) {
            int sequence = i;
            tasks.add(() -> {
                start.await();
                String id = "concurrent-" + sequence;
                Delivery failed = Delivery.builder()
                        .deliveryId(id)
                        .subscriptionId("concurrent")
                        .eventId("event-" + sequence)
                        .eventType("tenant.created")
                        .status(DeliveryStatus.FAILED)
                        .attempts(6)
                        .completedAt(Instant.now())
                        .build();
                return repository.finalizeDeliveryFailure(
                        "concurrent", new ClaimedDelivery(id, "claim-" + id), failed,
                        Instant.now(), 10,
                        DispatcherEventTask.create("disable-" + id, Event.builder()
                                .eventType("webhook.disabled")
                                .data(new java.util.LinkedHashMap<>())
                                .build()),
                        DispatcherEventTask.create("failure-" + id, Event.builder()
                                .eventType("system.webhook_delivery_failed")
                                .build()));
            });
        }
        List<Future<SubscriptionRepository.TerminalFailureUpdate>> futures = new ArrayList<>();
        for (Callable<SubscriptionRepository.TerminalFailureUpdate> task : tasks) {
            futures.add(executor.submit(task));
        }
        start.countDown();

        int disableTransitions = 0;
        for (Future<SubscriptionRepository.TerminalFailureUpdate> future : futures) {
            SubscriptionRepository.TerminalFailureUpdate result = future.get();
            assertThat(result.deliveryFound()).isTrue();
            if (result.disabledNow()) disableTransitions++;
        }
        executor.shutdownNow();

        try (Jedis jedis = pool.getResource()) {
            JsonNode stored = mapper.readTree(jedis.get("webhook:concurrent"));
            assertThat(stored.path("consecutive_failures").asInt()).isEqualTo(calls);
            assertThat(stored.path("status").asText()).isEqualTo("DISABLED");
            assertThat(stored.path("url").asText())
                    .isEqualTo("https://operator-edited.example/hook");
            List<String> staged = jedis.zrange(EventRepository.DISPATCHER_OUTBOX_PENDING_KEY, 0, -1)
                    .stream()
                    .filter(id -> id.startsWith("disable-concurrent-")
                            || id.startsWith("failure-concurrent-"))
                    .toList();
            assertThat(staged.stream().filter(id -> id.startsWith("disable-")).count()).isEqualTo(1);
            assertThat(staged.stream().filter(id -> id.startsWith("failure-")).count()).isEqualTo(calls);
            for (int i = 0; i < calls; i++) {
                assertThat(mapper.readTree(jedis.get("delivery:concurrent-" + i)).path("status").asText())
                        .isEqualTo("FAILED");
            }
        }
        assertThat(disableTransitions).isEqualTo(1);
    }

    @Test
    void deliveryUpdatePreservesTtlAndNeverResurrectsDeletedRecord() throws Exception {
        DeliveryRepository repository = new DeliveryRepository(pool, mapper);
        Delivery delivery = Delivery.builder().deliveryId("ttl").status(DeliveryStatus.FAILED).build();
        try (Jedis jedis = pool.getResource()) {
            jedis.psetex("delivery:ttl", 60_000, "{\"delivery_id\":\"ttl\",\"status\":\"PENDING\"}");
            jedis.hset("dispatch:processing:claim_owner", "ttl", "claim-ttl");
        }

        assertThat(repository.updateOwned(delivery,
                new ClaimedDelivery("ttl", "claim-ttl"))).isTrue();

        try (Jedis jedis = pool.getResource()) {
            assertThat(jedis.pttl("delivery:ttl")).isBetween(1L, 60_000L);
            jedis.del("delivery:ttl");
        }
        assertThat(repository.updateOwned(delivery,
                new ClaimedDelivery("ttl", "claim-ttl"))).isFalse();
        try (Jedis jedis = pool.getResource()) {
            assertThat(jedis.exists("delivery:ttl")).isFalse();
        }
    }

    @Test
    void terminalFailureAtomicallyStagesBothRequiredEventsAndDisablesPausedSubscription() throws Exception {
        SubscriptionRepository repository = new SubscriptionRepository(pool, mapper, new CryptoService("", true));
        Delivery failed = Delivery.builder()
                .deliveryId("terminal-atomic")
                .subscriptionId("paused-sub")
                .eventId("source-event")
                .eventType("tenant.created")
                .status(DeliveryStatus.FAILED)
                .attempts(6)
                .completedAt(Instant.parse("2026-07-15T12:00:00Z"))
                .build();
        DispatcherEventTask disableTask = DispatcherEventTask.create("disable-paused",
                Event.builder().eventType("webhook.disabled")
                        .data(new java.util.LinkedHashMap<>()).build());
        DispatcherEventTask failureTask = DispatcherEventTask.create("failure-terminal",
                Event.builder().eventType("system.webhook_delivery_failed").build());
        try (Jedis jedis = pool.getResource()) {
            jedis.set("delivery:terminal-atomic", mapper.writeValueAsString(
                    Delivery.builder().deliveryId("terminal-atomic").subscriptionId("paused-sub")
                            .eventId("source-event").eventType("tenant.created")
                            .status(DeliveryStatus.PENDING).attempts(5).build()));
            jedis.set("webhook:paused-sub", """
                    {"subscription_id":"paused-sub","status":"PAUSED",
                     "consecutive_failures":10,"disable_after_failures":10}
                    """);
            jedis.hset("dispatch:processing:claim_owner", "terminal-atomic", "claim-terminal");
        }

        SubscriptionRepository.TerminalFailureUpdate result = repository.finalizeDeliveryFailure(
                "paused-sub", new ClaimedDelivery("terminal-atomic", "claim-terminal"), failed,
                Instant.parse("2026-07-15T12:00:00Z"), 10,
                disableTask, failureTask);

        assertThat(result.deliveryFound()).isTrue();
        assertThat(result.disabledNow()).isTrue();
        assertThat(result.previousStatus()).isEqualTo(io.runcycles.events.model.WebhookStatus.PAUSED);
        try (Jedis jedis = pool.getResource()) {
            assertThat(mapper.readTree(jedis.get("delivery:terminal-atomic")).path("status").asText())
                    .isEqualTo("FAILED");
            JsonNode subscription = mapper.readTree(jedis.get("webhook:paused-sub"));
            assertThat(subscription.path("status").asText()).isEqualTo("DISABLED");
            assertThat(subscription.path("consecutive_failures").asInt()).isEqualTo(11);
            assertThat(jedis.zrange(EventRepository.DISPATCHER_OUTBOX_PENDING_KEY, 0, -1))
                    .contains("disable-paused", "failure-terminal");
            JsonNode stagedDisable = mapper.readTree(jedis.get(
                    EventRepository.dispatcherOutboxTaskKey("disable-paused")));
            assertThat(stagedDisable.path("event").path("data").path("previous_status").asText())
                    .isEqualTo("PAUSED");
        }
    }

    @Test
    void durableOutboxPublishesAndAcknowledgesWithDeterministicEventId() throws Exception {
        String taskId = "publisher-integration";
        Event event = Event.builder()
                .eventType("system.webhook_delivery_failed")
                .category("system")
                .tenantId("__system__")
                .source("cycles-events")
                .build();
        DispatcherEventTask task = DispatcherEventTask.create(taskId, event);
        try (Jedis jedis = pool.getResource()) {
            jedis.del(EventRepository.DISPATCHER_OUTBOX_PENDING_KEY);
            for (String key : jedis.keys("dispatcher:event-outbox:task:*")) {
                jedis.del(key);
            }
            jedis.set(EventRepository.dispatcherOutboxTaskKey(taskId), mapper.writeValueAsString(task));
            jedis.zadd(EventRepository.DISPATCHER_OUTBOX_PENDING_KEY,
                    System.currentTimeMillis() - 1, taskId);
        }
        EventRepository events = new EventRepository(pool, mapper);
        ReflectionTestUtils.setField(events, "eventTtlDays", 90);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        DispatcherEventOutboxPublisher publisher = new DispatcherEventOutboxPublisher(
                events, new CyclesMetrics(registry, false), 10, 30_000, 1_000, 100, 10_000);

        publisher.publishDue();

        try (Jedis jedis = pool.getResource()) {
            assertThat(jedis.get("event:" + event.getEventId()))
                    .contains("system.webhook_delivery_failed");
            assertThat(jedis.exists(EventRepository.dispatcherOutboxTaskKey(taskId))).isFalse();
            assertThat(jedis.zscore(EventRepository.DISPATCHER_OUTBOX_PENDING_KEY, taskId)).isNull();
        }
        assertThat(registry.find(CyclesMetrics.DISPATCHER_EVENT_PUBLISHED)
                .tag("event_type", "system.webhook_delivery_failed").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    void claimedOutboxTaskCannotBeAcknowledgedByInlinePublisher() throws Exception {
        String taskId = "outbox-owned-ack";
        String owner = "publisher-a";
        DispatcherEventTask task = DispatcherEventTask.create(taskId,
                Event.builder().eventType("system.webhook_delivery_failed").build());
        EventRepository events = new EventRepository(pool, mapper);
        try (Jedis jedis = pool.getResource()) {
            jedis.del(EventRepository.DISPATCHER_OUTBOX_PENDING_KEY,
                    EventRepository.dispatcherOutboxTaskKey(taskId),
                    "dispatcher:event-outbox:lock:" + taskId,
                    "dispatcher:event-outbox:attempts");
            jedis.set(EventRepository.dispatcherOutboxTaskKey(taskId), mapper.writeValueAsString(task));
            jedis.zadd(EventRepository.DISPATCHER_OUTBOX_PENDING_KEY,
                    System.currentTimeMillis() - 1, taskId);
        }

        assertThat(events.tryClaimDispatcherEvent(taskId, owner, 30_000)).isTrue();
        assertThat(events.ackDispatcherEvent(taskId)).isFalse();
        assertThat(events.ackClaimedDispatcherEvent(taskId, owner)).isTrue();
        assertThat(events.ackClaimedDispatcherEvent(taskId, owner)).isFalse();
        try (Jedis jedis = pool.getResource()) {
            assertThat(jedis.exists(EventRepository.dispatcherOutboxTaskKey(taskId))).isFalse();
            assertThat(jedis.zscore(EventRepository.DISPATCHER_OUTBOX_PENDING_KEY, taskId)).isNull();
            assertThat(jedis.exists("dispatcher:event-outbox:lock:" + taskId)).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"string", "list"})
    void poisonOutboxTaskMovesToBoundedDeadLetterQueue(String payloadType) throws Exception {
        String taskId = "outbox-poison";
        String malformedTask = "{not-json";
        try (Jedis jedis = pool.getResource()) {
            jedis.del(EventRepository.DISPATCHER_OUTBOX_PENDING_KEY,
                    EventRepository.DISPATCHER_OUTBOX_FAILED_KEY,
                    EventRepository.dispatcherOutboxTaskKey(taskId),
                    "dispatcher:event-outbox:lock:" + taskId,
                    "dispatcher:event-outbox:attempts");
            String key = EventRepository.dispatcherOutboxTaskKey(taskId);
            if (payloadType.equals("string")) jedis.set(key, malformedTask);
            else jedis.rpush(key, malformedTask);
            jedis.zadd(EventRepository.DISPATCHER_OUTBOX_PENDING_KEY,
                    System.currentTimeMillis() - 1, taskId);
        }
        EventRepository events = new EventRepository(pool, mapper);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        DispatcherEventOutboxPublisher publisher = new DispatcherEventOutboxPublisher(
                events, new CyclesMetrics(registry, false), 10, 30_000, 1_000, 1, 10);

        publisher.publishDue();
        publisher.publishDue(); // the quarantined task must stay out of the next batch

        try (Jedis jedis = pool.getResource()) {
            List<String> failed = jedis.lrange(EventRepository.DISPATCHER_OUTBOX_FAILED_KEY, 0, -1);
            assertThat(failed).hasSize(1);
            JsonNode deadLetter = mapper.readTree(failed.getFirst());
            assertThat(deadLetter.path("task_id").asText()).isEqualTo(taskId);
            assertThat(deadLetter.path("payload").asText()).isEqualTo(payloadType.equals("string") ? malformedTask : "");
            assertThat(deadLetter.path("payload_type").asText()).isEqualTo(payloadType);
            assertThat(deadLetter.path("payload_key").asText()).isEqualTo(EventRepository.dispatcherOutboxTaskKey(taskId));
            assertThat(jedis.exists(EventRepository.dispatcherOutboxTaskKey(taskId))).isFalse();
            assertThat(jedis.zscore(EventRepository.DISPATCHER_OUTBOX_PENDING_KEY, taskId)).isNull();
            assertThat(jedis.hexists("dispatcher:event-outbox:attempts", taskId)).isFalse();
            assertThat(jedis.exists("dispatcher:event-outbox:lock:" + taskId)).isFalse();
        }
        assertThat(registry.find(CyclesMetrics.DISPATCHER_EVENT_DEAD_LETTERED)
                .tag("event_type", CyclesMetrics.TAG_UNKNOWN)
                .tag("reason", "attempts_exhausted").counter().count()).isEqualTo(1.0);
    }

    @Test
    void youngCrashOrphansBecomeRecoverableOnPeriodicPass() {
        DeliveryQueueRepository deliveries = new DeliveryQueueRepository(pool);
        long now = 100_000L;
        try (Jedis jedis = pool.getResource()) {
            jedis.del("dispatch:pending", "dispatch:processing", "dispatch:processing:claimed_at",
                    "dispatch:processing:claim_owner");
            jedis.lpush("dispatch:processing", "delivery-orphan");
            jedis.zadd("dispatch:processing:claimed_at", now, "delivery-orphan");
            jedis.hset("dispatch:processing:claim_owner", "delivery-orphan", "claim-orphan");
        }

        assertThat(deliveries.recoverStaleProcessing(now + 10, 100)).isZero();
        assertThat(deliveries.recoverStaleProcessing(now + 101, 100)).isEqualTo(1);
        try (Jedis jedis = pool.getResource()) {
            assertThat(jedis.lrange("dispatch:pending", 0, -1)).containsExactly("delivery-orphan");
        }
    }

    @Test
    void staleDeliveryAckCannotRemoveSuccessorClaim() {
        DeliveryQueueRepository deliveries = new DeliveryQueueRepository(pool);
        try (Jedis jedis = pool.getResource()) {
            jedis.del("dispatch:pending", "dispatch:processing", "dispatch:processing:claimed_at",
                    "dispatch:processing:claim_owner");
            jedis.lpush("dispatch:pending", "owned-delivery", "later-delivery");
        }

        ClaimedDelivery first = deliveries.claimPending(1);
        assertThat(first.deliveryId()).isEqualTo("owned-delivery");
        // The old worker crashed before HTTP. Its lease has expired but its claim is still young.
        assertThat(deliveries.tryAcquireOrderingLock("successor", 60_000)).isFalse();
        assertThat(deliveries.recoverStaleProcessing(System.currentTimeMillis() + 1_000, 100))
                .isEqualTo(1);
        ClaimedDelivery successor = deliveries.claimPending(1);
        assertThat(successor.deliveryId()).isEqualTo(first.deliveryId());
        assertThat(successor.claimToken()).isNotEqualTo(first.claimToken());

        assertThat(deliveries.ack(first)).isFalse();
        try (Jedis jedis = pool.getResource()) {
            assertThat(jedis.lrange("dispatch:processing", 0, -1)).containsExactly("owned-delivery");
            assertThat(jedis.hget("dispatch:processing:claim_owner", "owned-delivery"))
                    .isEqualTo(successor.claimToken());
        }
        assertThat(deliveries.ack(successor)).isTrue();
        ClaimedDelivery later = deliveries.claimPending(1);
        assertThat(later.deliveryId()).isEqualTo("later-delivery");
        assertThat(deliveries.ack(later)).isTrue();
    }

    @Test
    void lateClaimRecorderCannotOverwriteSuccessorOwner() {
        String deliveryId = "late-claim-recorder";
        String successorOwner = "successor-owner";
        try (Jedis jedis = pool.getResource()) {
            jedis.del("dispatch:processing", "dispatch:processing:claimed_at",
                    "dispatch:processing:claim_owner");
            jedis.lpush("dispatch:processing", deliveryId);
            jedis.zadd("dispatch:processing:claimed_at", 20_000, deliveryId);
            jedis.hset("dispatch:processing:claim_owner", deliveryId, successorOwner);

            // A duplicate pending entry reaches the claim recorder after a
            // successor has already claimed the same delivery.
            jedis.rpush("dispatch:pending", deliveryId);
            assertThat(new DeliveryQueueRepository(pool).claimPending(1)).isNull();
            assertThat(jedis.hget("dispatch:processing:claim_owner", deliveryId))
                    .isEqualTo(successorOwner);
            assertThat(jedis.zscore("dispatch:processing:claimed_at", deliveryId))
                    .isEqualTo(20_000.0);
            jedis.del("dispatch:processing", "dispatch:processing:claimed_at",
                    "dispatch:processing:claim_owner");
        }
    }

    @Test
    void corruptDeliveryQuarantineIsOwnedBoundedAndRetainsSourceRecord() throws Exception {
        DeliveryQueueRepository deliveries = new DeliveryQueueRepository(pool, 2);
        String deliveryId = "corrupt-delivery";
        String rawPayload = "{not-valid-json";
        ClaimedDelivery claim = new ClaimedDelivery(deliveryId, "current-owner");
        try (Jedis jedis = pool.getResource()) {
            jedis.del("dispatch:failed", "dispatch:processing", "dispatch:processing:claimed_at",
                    "dispatch:processing:claim_owner", "delivery:" + deliveryId);
            jedis.rpush("dispatch:failed", "oldest", "newer");
            jedis.lpush("dispatch:processing", deliveryId);
            jedis.zadd("dispatch:processing:claimed_at", 1_000, deliveryId);
            jedis.hset("dispatch:processing:claim_owner", deliveryId, claim.claimToken());
            jedis.set("delivery:" + deliveryId, rawPayload);
            jedis.zadd("dispatch:retry", 10_000, deliveryId);
        }

        assertThat(deliveries.deadLetterCorruptOwned(
                new ClaimedDelivery(deliveryId, "stale-owner"), 2_000)).isFalse();
        assertThat(deliveries.deadLetterCorruptOwned(claim, 2_000)).isTrue();

        try (Jedis jedis = pool.getResource()) {
            assertThat(jedis.zscore("dispatch:retry", deliveryId)).isNull();
            assertThat(jedis.llen("dispatch:failed")).isEqualTo(2);
            JsonNode deadLetter = mapper.readTree(jedis.lindex("dispatch:failed", 0));
            assertThat(deadLetter.path("delivery_id").asText()).isEqualTo(deliveryId);
            assertThat(deadLetter.path("reason").asText()).isEqualTo("corrupt_record");
            assertThat(deadLetter.path("quarantined_at_ms").asLong()).isEqualTo(2_000);
            assertThat(deadLetter.path("payload").asText()).isEqualTo(rawPayload);
            assertThat(jedis.get("delivery:" + deliveryId)).isEqualTo(rawPayload);
            assertThat(jedis.lrange("dispatch:processing", 0, -1)).isEmpty();
            assertThat(jedis.zscore("dispatch:processing:claimed_at", deliveryId)).isNull();
            assertThat(jedis.hget("dispatch:processing:claim_owner", deliveryId)).isNull();
            jedis.del("dispatch:failed", "delivery:" + deliveryId);
        }
    }

    @Test
    void sameDeliveryTerminalTransitionAppliesExactlyOnceUnderContention() throws Exception {
        SubscriptionRepository repository = new SubscriptionRepository(pool, mapper, new CryptoService("", true));
        String deliveryId = "same-terminal";
        ClaimedDelivery claim = new ClaimedDelivery(deliveryId, "same-owner");
        try (Jedis jedis = pool.getResource()) {
            jedis.set("delivery:" + deliveryId, mapper.writeValueAsString(Delivery.builder()
                    .deliveryId(deliveryId).subscriptionId("same-sub").eventId("same-event")
                    .eventType("tenant.created").status(DeliveryStatus.PENDING).attempts(5).build()));
            jedis.set("webhook:same-sub", """
                    {"subscription_id":"same-sub","status":"ACTIVE",
                     "consecutive_failures":0,"disable_after_failures":10}
                    """);
            jedis.hset("dispatch:processing:claim_owner", deliveryId, claim.claimToken());
        }

        int calls = 32;
        ExecutorService executor = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<SubscriptionRepository.TerminalFailureUpdate>> futures = new ArrayList<>();
        for (int i = 0; i < calls; i++) {
            futures.add(executor.submit(() -> {
                start.await();
                Delivery failed = Delivery.builder().deliveryId(deliveryId)
                        .subscriptionId("same-sub").eventId("same-event")
                        .eventType("tenant.created").status(DeliveryStatus.FAILED)
                        .attempts(6).completedAt(Instant.now()).build();
                return repository.finalizeDeliveryFailure("same-sub", claim, failed,
                        Instant.now(), 10,
                        DispatcherEventTask.create("same-disable", Event.builder()
                                .eventType("webhook.disabled")
                                .data(new java.util.LinkedHashMap<>()).build()),
                        DispatcherEventTask.create("same-failure", Event.builder()
                                .eventType("system.webhook_delivery_failed").build()));
            }));
        }
        start.countDown();
        int applied = 0;
        for (Future<SubscriptionRepository.TerminalFailureUpdate> future : futures) {
            if (future.get().applied()) applied++;
        }
        executor.shutdownNow();

        assertThat(applied).isEqualTo(1);
        try (Jedis jedis = pool.getResource()) {
            assertThat(mapper.readTree(jedis.get("delivery:" + deliveryId)).path("status").asText())
                    .isEqualTo("FAILED");
            assertThat(mapper.readTree(jedis.get("webhook:same-sub"))
                    .path("consecutive_failures").asInt()).isEqualTo(1);
            assertThat(jedis.zscore(EventRepository.DISPATCHER_OUTBOX_PENDING_KEY,
                    "same-failure")).isNotNull();
        }
    }

    @Test
    void staleDeliveryOwnerCannotOverwriteSuccessorOrScheduleRetry() throws Exception {
        SubscriptionRepository subscriptions = new SubscriptionRepository(pool, mapper, new CryptoService("", true));
        DeliveryRepository deliveries = new DeliveryRepository(pool, mapper);
        String deliveryId = "successor-fence";
        ClaimedDelivery stale = new ClaimedDelivery(deliveryId, "old-owner");
        ClaimedDelivery successor = new ClaimedDelivery(deliveryId, "new-owner");
        try (Jedis jedis = pool.getResource()) {
            jedis.set("delivery:" + deliveryId, mapper.writeValueAsString(Delivery.builder()
                    .deliveryId(deliveryId).subscriptionId("successor-sub").eventId("source")
                    .eventType("tenant.created").status(DeliveryStatus.PENDING).attempts(1).build()));
            jedis.set("webhook:successor-sub", """
                    {"subscription_id":"successor-sub","status":"ACTIVE",
                     "consecutive_failures":0,"disable_after_failures":10}
                    """);
            jedis.hset("dispatch:processing:claim_owner", deliveryId, successor.claimToken());
            jedis.zrem("dispatch:retry", deliveryId);
        }

        Delivery staleSuccess = Delivery.builder().deliveryId(deliveryId)
                .subscriptionId("successor-sub").eventId("source")
                .eventType("tenant.created").status(DeliveryStatus.SUCCESS).attempts(2).build();
        assertThat(subscriptions.finalizeDeliverySuccess("successor-sub", stale,
                staleSuccess, Instant.now()).applied()).isFalse();
        Delivery staleRetry = Delivery.builder().deliveryId(deliveryId)
                .subscriptionId("successor-sub").eventId("source")
                .eventType("tenant.created").status(DeliveryStatus.RETRYING).attempts(2).build();
        assertThat(deliveries.updateOwnedAndScheduleRetry(staleRetry, stale, 1234L)).isFalse();

        Delivery failed = Delivery.builder().deliveryId(deliveryId)
                .subscriptionId("successor-sub").eventId("source")
                .eventType("tenant.created").status(DeliveryStatus.FAILED).attempts(2).build();
        assertThat(subscriptions.finalizeDeliveryFailure("successor-sub", successor, failed,
                Instant.now(), 10,
                DispatcherEventTask.create("successor-disable", Event.builder()
                        .eventType("webhook.disabled").data(new java.util.LinkedHashMap<>()).build()),
                DispatcherEventTask.create("successor-failure", Event.builder()
                        .eventType("system.webhook_delivery_failed").build())).applied()).isTrue();

        try (Jedis jedis = pool.getResource()) {
            assertThat(mapper.readTree(jedis.get("delivery:" + deliveryId)).path("status").asText())
                    .isEqualTo("FAILED");
            assertThat(jedis.zscore("dispatch:retry", deliveryId)).isNull();
            assertThat(mapper.readTree(jedis.get("webhook:successor-sub"))
                    .path("consecutive_failures").asInt()).isEqualTo(1);
        }
    }

    @Test
    void evidenceRecoveryDoesNotStealFreshReplicaWork() {
        EvidenceQueueConsumer evidence = new EvidenceQueueConsumer(
                pool, "evidence:test:pending", "evidence:test:processing", "evidence:test:failed", 100);
        String record = "{\"artifact_type\":\"reserve\"}";
        long now = 200_000L;
        try (Jedis jedis = pool.getResource()) {
            jedis.del("evidence:test:pending", "evidence:test:processing",
                    "evidence:test:processing:claimed_at", "evidence:test:processing:claim_owner",
                    "evidence:test:processing:payload");
            jedis.lpush("evidence:test:processing", record);
            jedis.zadd("evidence:test:processing:claimed_at", now, record);
            jedis.hset("evidence:test:processing:claim_owner", record, "legacy-owner");
        }

        assertThat(evidence.recoverStale(now + 10, 100, 10)).isZero();
        assertThat(evidence.recoverStale(now + 101, 100, 10)).isEqualTo(1);
    }

    @Test
    void evidenceAckAndDeadLetterScriptsExecuteAgainstRealRedis() {
        EvidenceQueueConsumer evidence = new EvidenceQueueConsumer(
                pool, "evidence:lua:pending", "evidence:lua:processing", "evidence:lua:failed", 2);
        String valid = "{\"artifact_type\":\"reserve\",\"sequence\":1}";
        String poison = "{ not valid json";
        try (Jedis jedis = pool.getResource()) {
            jedis.del("evidence:lua:pending", "evidence:lua:processing",
                    "evidence:lua:processing:claimed_at", "evidence:lua:processing:claim_owner",
                    "evidence:lua:processing:payload", "evidence:lua:failed");
            jedis.lpush("evidence:lua:pending", valid);
        }

        ClaimedEvidence validClaim = evidence.claim(1);
        assertThat(validClaim.recordJson()).isEqualTo(valid);
        assertThat(evidence.ack(validClaim)).isTrue();
        try (Jedis jedis = pool.getResource()) {
            assertThat(jedis.llen("evidence:lua:processing")).isZero();
            assertThat(jedis.zscore("evidence:lua:processing:claimed_at",
                    validClaim.claimToken())).isNull();
            jedis.lpush("evidence:lua:pending", poison);
        }

        ClaimedEvidence poisonClaim = evidence.claim(1);
        assertThat(poisonClaim.recordJson()).isEqualTo(poison);
        assertThat(evidence.deadLetterAndAck(poisonClaim)).isTrue();
        try (Jedis jedis = pool.getResource()) {
            assertThat(jedis.lrange("evidence:lua:failed", 0, -1)).containsExactly(poison);
            assertThat(jedis.llen("evidence:lua:processing")).isZero();
            assertThat(jedis.zscore("evidence:lua:processing:claimed_at",
                    poisonClaim.claimToken())).isNull();
        }
    }

    @Test
    void staleEvidenceOwnerCannotAckOrDeadLetterSuccessorClaim() {
        EvidenceQueueConsumer evidence = new EvidenceQueueConsumer(
                pool, "evidence:fence:pending", "evidence:fence:processing",
                "evidence:fence:failed", 10);
        String record = "{\"artifact_type\":\"reserve\",\"sequence\":7}";
        try (Jedis jedis = pool.getResource()) {
            jedis.del("evidence:fence:pending", "evidence:fence:processing",
                    "evidence:fence:processing:claimed_at", "evidence:fence:processing:claim_owner",
                    "evidence:fence:processing:payload", "evidence:fence:failed");
            jedis.lpush("evidence:fence:pending", record);
        }

        ClaimedEvidence stale = evidence.claim(1);
        assertThat(evidence.recoverStale(System.currentTimeMillis() + 1_000, 100, 10))
                .isEqualTo(1);
        ClaimedEvidence successor = evidence.claim(1);
        assertThat(successor.claimToken()).isNotEqualTo(stale.claimToken());

        assertThat(evidence.ack(stale)).isFalse();
        assertThat(evidence.deadLetterAndAck(stale)).isFalse();
        try (Jedis jedis = pool.getResource()) {
            assertThat(jedis.lrange("evidence:fence:processing", 0, -1))
                    .containsExactly(successor.claimToken());
            assertThat(jedis.lrange("evidence:fence:failed", 0, -1)).isEmpty();
        }
        assertThat(evidence.ack(successor)).isTrue();
    }

    @Test
    void identicalEvidencePayloadsReceiveIndependentProcessingIdentities() {
        EvidenceQueueConsumer evidence = new EvidenceQueueConsumer(
                pool, "evidence:duplicate:pending", "evidence:duplicate:processing",
                "evidence:duplicate:failed", 10);
        String record = "{\"artifact_type\":\"reserve\",\"same\":true}";
        try (Jedis jedis = pool.getResource()) {
            jedis.del("evidence:duplicate:pending", "evidence:duplicate:processing",
                    "evidence:duplicate:processing:claimed_at",
                    "evidence:duplicate:processing:claim_owner",
                    "evidence:duplicate:processing:payload", "evidence:duplicate:failed");
            jedis.lpush("evidence:duplicate:pending", record, record);
            // Simulate recovery observing the BLMOVE member before claim-ID
            // installation; the claim script must not leak these raw-key entries.
            jedis.zadd("evidence:duplicate:processing:claimed_at", 1, record);
            jedis.hset("evidence:duplicate:processing:claim_owner", record, "__orphan__");
        }

        ClaimedEvidence first = evidence.claim(1);
        ClaimedEvidence second = evidence.claim(1);
        assertThat(first.recordJson()).isEqualTo(record);
        assertThat(second.recordJson()).isEqualTo(record);
        assertThat(first.claimToken()).isNotEqualTo(second.claimToken());
        try (Jedis jedis = pool.getResource()) {
            assertThat(jedis.lrange("evidence:duplicate:processing", 0, -1))
                    .containsExactlyInAnyOrder(first.claimToken(), second.claimToken());
            assertThat(jedis.zscore("evidence:duplicate:processing:claimed_at", record)).isNull();
            assertThat(jedis.hget("evidence:duplicate:processing:claim_owner", record)).isNull();
        }
        assertThat(evidence.ack(first)).isTrue();
        assertThat(evidence.ack(second)).isTrue();
    }

    @Test
    void explicitlyDeferredClaimFreesTheQueueAndPreservesItsPriorRetrySchedule() {
        DeliveryQueueRepository deliveries = new DeliveryQueueRepository(pool);
        var pendingDelivery = Delivery.builder().status(DeliveryStatus.PENDING).build();
        try (Jedis jedis = pool.getResource()) {
            jedis.del("dispatch:pending", "dispatch:processing", "dispatch:processing:claim_owner",
                    "dispatch:processing:claimed_at", "dispatch:ordering:lock", "dispatch:retry");
            jedis.lpush("dispatch:pending", "waiting", "next");
            ClaimedDelivery claim = deliveries.claimPending(1);
            assertThat(deliveries.deferOwned(claim)).isFalse(); // tenant still unknown
            assertThat(deliveries.waitForTenantPredecessor(claim, "defer-test", pendingDelivery)).isFalse();
            assertThat(deliveries.deferOwned(new ClaimedDelivery("waiting", "superseded"))).isFalse();
            assertThat(deliveries.tryAcquireOrderingLock("successor", 60_000)).isFalse();
            jedis.zadd("dispatch:retry", 123456, "waiting");
            assertThat(deliveries.deferOwned(claim)).isTrue();
            assertThat(jedis.zscore("dispatch:retry", "waiting")).isEqualTo(123456);
            assertThat(deliveries.tryAcquireOrderingLock("successor", 60_000)).isTrue();
            try {
                ClaimedDelivery next = deliveries.claimPending(1);
                assertThat(next.deliveryId()).isEqualTo("next");
                assertThat(deliveries.ack(next)).isTrue();
            } finally {
                deliveries.releaseOrderingLock("successor");
            }
        }
    }

    @Test
    void recoveredFollowerIsParkedOnceAndAQuarantinedHeadReleasesIt() {
        var deliveries = new DeliveryQueueRepository(pool);
        String tenant = "tenant-recovery";
        String head = "ordered-head";
        String follower = "ordered-follower";
        var pendingDelivery = Delivery.builder().status(DeliveryStatus.PENDING).build();
        try (Jedis jedis = pool.getResource()) {
            jedis.del("dispatch:pending", "dispatch:processing", "dispatch:processing:claim_owner",
                    "dispatch:processing:claimed_at", "dispatch:recovery:staged", "dispatch:retry",
                    "dispatch:ordering:tenant:" + tenant);
            jedis.lpush("dispatch:pending", head, follower);
            var first = deliveries.claimPending(1);
            assertThat(deliveries.waitForTenantPredecessor(first, tenant, pendingDelivery)).isFalse();
            // DNS failed: the normal retry transaction has scheduled the head before ack.
            jedis.set("delivery:" + head, "{\"status\":\"RETRYING\"}");
            jedis.zadd("dispatch:retry", 0, head);
            assertThat(deliveries.ack(first, DeliveryQueueRepository.TenantPosition.RETAIN)).isTrue();
            var parked = deliveries.claimPending(1);
            assertThat(deliveries.waitForTenantPredecessor(parked, tenant, pendingDelivery)).isTrue();

            // Crash after parking but before ack. The replacement must not append B twice.
            assertThat(deliveries.recoverStaleProcessing(System.currentTimeMillis() + 1000, 100)).isOne();
            var recovered = deliveries.claimPending(1);
            assertThat(deliveries.waitForTenantPredecessor(recovered, tenant, pendingDelivery)).isTrue();
            assertThat(deliveries.ack(parked)).isFalse();
            assertThat(deliveries.ack(recovered, DeliveryQueueRepository.TenantPosition.RETAIN)).isTrue();
            assertThat(jedis.lrange("dispatch:ordering:tenant:" + tenant, 0, -1)).containsExactly(head, follower);

            // A crash can also leave a parked follower whose record is later corrupted.
            jedis.lpush("dispatch:pending", "corrupt-follower");
            var corruptFollower = deliveries.claimPending(1);
            assertThat(deliveries.waitForTenantPredecessor(corruptFollower, tenant, pendingDelivery)).isTrue();
            assertThat(deliveries.recoverStaleProcessing(System.currentTimeMillis() + 1000, 100)).isOne();
            var corruptRecovered = deliveries.claimPending(1);
            jedis.set("delivery:corrupt-follower", "{bad-json");
            assertThat(deliveries.deadLetterCorruptOwned(corruptRecovered, 9)).isTrue();
            assertThat(jedis.hexists("dispatch:ordering:members", "corrupt-follower")).isFalse();
            assertThat(jedis.lrange("dispatch:ordering:tenant:" + tenant, 0, -1)).containsExactly(head, follower);

            assertThat(deliveries.popRetryReady(1, 1)).containsExactly(head);
            var retry = deliveries.claimPending(1);
            assertThat(deliveries.waitForTenantPredecessor(retry, tenant, pendingDelivery)).isFalse();
            jedis.set("delivery:" + head, "{bad-json");
            jedis.lpush("dispatch:pending", "ready-other-tenant");
            assertThat(deliveries.deadLetterCorruptOwned(retry, 10)).isTrue();
            // A legacy-only follower has no subscription order entry, so it keeps
            // its FIFO place behind earlier ingress (#205).
            var unrelated = deliveries.claimPending(1);
            assertThat(unrelated.deliveryId()).isEqualTo("ready-other-tenant");
            assertThat(deliveries.ack(unrelated)).isTrue();
            var next = deliveries.claimPending(1);
            assertThat(next.deliveryId()).isEqualTo(follower);
            assertThat(deliveries.waitForTenantPredecessor(next, tenant, pendingDelivery)).isFalse();
            assertThat(deliveries.ack(next)).isTrue();
            assertThat(jedis.exists("dispatch:ordering:tenant:" + tenant)).isFalse();
        }
    }

    @Test
    void lostReplyReleasesParkedFollowerInTheRetryCommitBeforeAck() throws Exception {
        var queue = new DeliveryQueueRepository(pool);
        var repository = new DeliveryRepository(pool, mapper);
        var row = Delivery.builder().deliveryId("sent-no-reply").eventId("evt-sent")
                .subscriptionId("sub-sent").status(DeliveryStatus.PENDING).attemptedAt(Instant.now()).build();
        String tenant = "lost-reply";
        String id = row.getDeliveryId();
        try (Jedis jedis = pool.getResource()) {
            jedis.del("dispatch:pending", "dispatch:processing", "dispatch:retry", "dispatch:recovery:staged");
            jedis.set("delivery:" + id, mapper.writeValueAsString(row));
            jedis.lpush("dispatch:pending", id, "waiting-follower");
            var first = queue.claimPending(1);
            assertThat(queue.waitForTenantPredecessor(first, tenant, row)).isFalse();
            assertThat(queue.deferOwned(first)).isTrue();
            var follower = queue.claimPending(1);
            assertThat(queue.waitForTenantPredecessor(follower, tenant, row)).isTrue();
            assertThat(queue.ack(follower, DeliveryQueueRepository.TenantPosition.RETAIN)).isTrue();

            assertThat(queue.popRetryReady(Long.MAX_VALUE, 1)).containsExactly(id);
            var retry = queue.claimPending(1);
            row.setStatus(DeliveryStatus.RETRYING);
            long due = System.currentTimeMillis() + 60_000;
            row.setNextRetryAt(Instant.ofEpochMilli(due));
            assertThat(repository.updateOwnedAndScheduleRetry(row, retry, due, true)).isTrue();
            assertThat(jedis.lrange("dispatch:pending", 0, -1)).containsExactly("waiting-follower");
            // Even if the scheduler sees this retry as due, the live claim owns it.
            assertThat(queue.popRetryReady(due, 1)).isEmpty();
            // The worker dies here. Recovery must preserve both the retry and one wakeup.
            assertThat(queue.recoverStaleProcessing(System.currentTimeMillis() + 1000, 100)).isZero();
            assertThat(queue.popRetryReady(due - 1, 1)).isEmpty();
            assertThat(queue.ack(retry)).isFalse();
            assertThat(jedis.zscore("dispatch:retry", id)).isEqualTo((double) due);
            var next = queue.claimPending(1);
            assertThat(next.deliveryId()).isEqualTo("waiting-follower");
            assertThat(queue.ack(next)).isTrue();
            assertThat(jedis.exists("dispatch:ordering:tenant:" + tenant)).isFalse();
            assertThat(queue.popRetryReady(due, 1)).containsExactly(id);
            var recovered = queue.claimPending(1);
            assertThat(recovered.deliveryId()).isEqualTo(id);
            assertThat(queue.ack(recovered)).isTrue();
        }
    }

    @Test
    void dispatchedRetryCanBeDeferredAgainWithoutRejoiningTheTenantQueue() {
        var queue = new DeliveryQueueRepository(pool);
        var retry = Delivery.builder().status(DeliveryStatus.RETRYING).responseStatus(503).build();
        try (Jedis jedis = pool.getResource()) {
            String id = "retry-after-response";
            String fifo = "dispatch:ordering:tenant:retry-test";
            jedis.del("dispatch:pending", "dispatch:processing", "dispatch:retry", fifo);
            jedis.rpush(fifo, "waiting-for-secret", id);
            jedis.hset("dispatch:ordering:members", id, fifo);
            jedis.lpush("dispatch:pending", id);
            var claim = queue.claimPending(1);
            // Reconcile a retry enrolled by a previous worker.
            assertThat(queue.waitForTenantPredecessor(claim, "retry-test", retry)).isFalse();
            assertThat(jedis.lrange(fifo, 0, -1)).containsExactly("waiting-for-secret");
            assertThat(jedis.hexists("dispatch:ordering:members", id)).isFalse();

            // The most recent retry lost its response. Its prior dispatch still counts.
            retry.setResponseStatus(null);
            jedis.set("delivery:" + id, "{\"status\":\"RETRYING\"}");
            assertThat(queue.deferOwned(claim)).isTrue();
            assertThat(queue.popRetryReady(Long.MAX_VALUE, 1)).containsExactly(id);
            var next = queue.claimPending(1);
            assertThat(queue.waitForTenantPredecessor(next, "retry-test", retry)).isFalse();
            assertThat(queue.ack(next)).isTrue();
            assertThat(jedis.lrange(fifo, 0, -1)).containsExactly("waiting-for-secret");
            jedis.del(fifo);
        }
    }

    @Test
    void restoresLegacyRotatedProcessingByClaimTimeAcrossBatches() {
        DeliveryQueueRepository deliveries = new DeliveryQueueRepository(pool);
        long now = 300_000L;
        try (Jedis jedis = pool.getResource()) {
            jedis.del("dispatch:pending", "dispatch:processing", "dispatch:processing:claimed_at",
                    "dispatch:processing:claim_owner", "dispatch:recovery:staged");
            for (int i = 0; i <= 1_000; i++) {
                String id = "upgrade-" + i;
                jedis.lpush("dispatch:processing", id);
                jedis.zadd("dispatch:processing:claimed_at", now + i, id);
                jedis.hset("dispatch:processing:claim_owner", id, "owner-" + i);
            }
            jedis.eval("""
                    for i = 1, 1000 do
                      redis.call('LMOVE', KEYS[1], KEYS[1], 'RIGHT', 'LEFT')
                    end
                    """, List.of("dispatch:processing"), List.of());
            assertThat(jedis.lindex("dispatch:processing", -1)).isEqualTo("upgrade-1000");
            jedis.lpush("dispatch:pending", "later-event");
            assertThat(deliveries.recoverStaleProcessing(now + 2_000, 100)).isZero();
            assertThat(deliveries.tryAcquireOrderingLock("successor", 60_000)).isFalse();
            assertThat(deliveries.recoverStaleProcessing(now + 2_001, 100)).isEqualTo(1_000);
            assertThat(deliveries.tryAcquireOrderingLock("successor", 60_000)).isFalse();
            assertThat(deliveries.recoverStaleProcessing(now + 2_002, 100)).isOne();
            assertThat(deliveries.tryAcquireOrderingLock("successor", 60_000)).isTrue();
            try {
                for (int i = 0; i <= 1_000; i++) {
                    assertThat(jedis.rpop("dispatch:pending")).isEqualTo("upgrade-" + i);
                }
                assertThat(jedis.rpop("dispatch:pending")).isEqualTo("later-event");
            } finally {
                deliveries.releaseOrderingLock("successor");
            }
        }
    }

    @Test
    void quarantinesMalformedQueueIdsAndKeepsDispatching() throws Exception {
        var queue = new DeliveryQueueRepository(pool, 2);
        try (Jedis jedis = pool.getResource()) {
            jedis.del("dispatch:pending", "dispatch:processing", "dispatch:failed");
            jedis.lpush("dispatch:pending", "", " ", "\u2003", "valid");
            for (int i = 0; i < 3; i++) assertThat(queue.claimPending(1)).isNull();
            assertThat(jedis.llen("dispatch:processing")).isZero();
            assertThat(jedis.llen("dispatch:failed")).isEqualTo(2);
            var entry = mapper.readTree(jedis.lindex("dispatch:failed", 0));
            assertThat(entry.path("reason").asText()).isEqualTo("invalid_delivery_id");
            assertThat(entry.path("delivery_id").asText()).isEqualTo("\u2003");
            byte[] invalidUtf8 = {(byte) 0xff};
            jedis.rpush("dispatch:pending".getBytes(java.nio.charset.StandardCharsets.UTF_8), invalidUtf8);
            assertThat(queue.claimPending(1)).isNull();
            var binary = mapper.readTree(jedis.lindex("dispatch:failed", 0));
            assertThat(binary.path("reason").asText()).isEqualTo("invalid_delivery_id");
            assertThat(binary.path("delivery_id_base64").binaryValue()).containsExactly(invalidUtf8);
            assertThat(jedis.llen("dispatch:failed")).isEqualTo(2);
            var valid = queue.claimPending(1);
            assertThat(valid.deliveryId()).isEqualTo("valid");
            assertThat(queue.ack(valid)).isTrue();
        }
    }
}
