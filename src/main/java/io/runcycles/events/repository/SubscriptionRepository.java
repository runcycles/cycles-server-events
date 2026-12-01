package io.runcycles.events.repository;

import static io.runcycles.events.logging.LogSanitizer.safe;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.runcycles.events.config.CryptoService;
import io.runcycles.events.model.Delivery;
import io.runcycles.events.model.DeliveryStatus;
import io.runcycles.events.model.DispatcherEventTask;
import io.runcycles.events.model.Subscription;
import io.runcycles.events.model.WebhookStatus;
import io.runcycles.events.repository.DeliveryQueueRepository.ClaimedDelivery;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Repository;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.exceptions.JedisDataException;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;

@Repository
public class SubscriptionRepository {

    private static final Logger LOG = LoggerFactory.getLogger(SubscriptionRepository.class);
    static final int MAX_CAS_ATTEMPTS = 128;
    private static final Duration HEALTH_REPAIR_HORIZON = Duration.ofDays(365);

    // Compare even a corrupt snapshot so a concurrent repair never loses a health update.
    private static final String CHECK_HEALTH_SNAPSHOT_LUA = """
            if ARGV[3] == 'wrongtype' then
              local kind = redis.call('TYPE', KEYS[2]).ok
              if kind == 'string' or kind == 'none' then return 0 end
            else
              local subscription = redis.call('GET', KEYS[2])
              if ARGV[3] == '0' then
                if subscription then return 0 end
              elseif subscription ~= ARGV[4] then return 0 end
            end
            """;

    // Redis Lua isolates commands but does not roll back earlier writes on an error.
    // Validate every sorted-set destination and every required command before publishing anything.
    private static final String TERMINAL_WRITES_LUA = """
            local writes = {}
            local function write(...)
              table.insert(writes, {...})
            end
            local function restore_history(source, contacted, id)
              if source then
                local score = redis.call('ZSCORE', source, id)
                if score then
                  redis.call('ZCARD', contacted)
                  write('ZADD', contacted, 'NX', score, id)
                  write('ZREM', source, id)
                end
              end
            end
            local function commit()
              -- Redis 7+ enforces the caller's ACL on individual script commands.
              if redis.acl_check_cmd then
                for _, command in ipairs(writes) do
                  if not redis.acl_check_cmd(unpack(command)) then
                    error('NOPERM terminal finalization requires ' .. command[1])
                  end
                end
              end
              for _, command in ipairs(writes) do redis.call(unpack(command)) end
            end
            """;

    private static final String FINALIZE_DELIVERY_FAILURE_LUA = TERMINAL_WRITES_LUA + """
            if redis.call('HGET', KEYS[6], ARGV[13]) ~= ARGV[14] then return -3 end
            local delivery = redis.call('GET', KEYS[1])
            if not delivery then return -2 end
            if delivery ~= ARGV[1] then return 0 end
            """ + CHECK_HEALTH_SNAPSHOT_LUA + """
            redis.call('ZCARD', KEYS[4])
            restore_history(KEYS[7], KEYS[8], ARGV[13])
            if ARGV[15] ~= 'staged' then
              write('SET', KEYS[3], ARGV[5], 'NX')
              write('ZADD', KEYS[4], ARGV[6], ARGV[7])
            end
            if ARGV[9] == '1' then
              write('SET', KEYS[5], ARGV[10], 'NX')
              write('ZADD', KEYS[4], ARGV[11], ARGV[12])
            end
            if ARGV[3] == '1' then write('SET', KEYS[2], ARGV[8], 'KEEPTTL') end
            write('SET', KEYS[1], ARGV[2], 'KEEPTTL')
            commit()
            if ARGV[9] == '1' then return 2 end
            if ARGV[3] == '1' then return 1 end
            return 3
            """;

    private static final String FINALIZE_DELIVERY_SUCCESS_LUA = TERMINAL_WRITES_LUA + """
            if redis.call('HGET', KEYS[3], ARGV[6]) ~= ARGV[7] then return -3 end
            local delivery = redis.call('GET', KEYS[1])
            if not delivery then return -2 end
            if delivery ~= ARGV[1] then return 0 end
            """ + CHECK_HEALTH_SNAPSHOT_LUA + """
            restore_history(KEYS[4], KEYS[5], ARGV[6])
            if ARGV[3] == '1' then write('SET', KEYS[2], ARGV[5], 'KEEPTTL') end
            write('SET', KEYS[1], ARGV[2], 'KEEPTTL')
            commit()
            if ARGV[3] == '1' then return 1 end
            return 2
            """;

    private final JedisPool jedisPool;
    private final ObjectMapper objectMapper;
    private final CryptoService cryptoService;

    public SubscriptionRepository(JedisPool jedisPool, ObjectMapper objectMapper, CryptoService cryptoService) {
        this.jedisPool = jedisPool;
        this.objectMapper = objectMapper;
        this.cryptoService = cryptoService;
    }

    public Subscription findById(String subscriptionId) {
        try (Jedis jedis = jedisPool.getResource()) {
            String data = jedis.get("webhook:" + subscriptionId);
            if (data == null) return null;
            ObjectNode row = readStoredSubscription(data, subscriptionId);
            JsonNode encrypted = row.remove("encrypted_headers");
            if (encrypted != null) {
                row.set("headers", objectMapper.readTree(cryptoService.decrypt(encrypted.asText())));
            }
            Instant triggered = readTimestamp(objectMapper, row.remove("last_triggered_at"));
            Instant success = readTimestamp(objectMapper, row.remove("last_success_at"));
            Instant failure = readTimestamp(objectMapper, row.remove("last_failure_at"));
            Subscription subscription = objectMapper.treeToValue(row, Subscription.class);
            subscription.setSubscriptionId(subscriptionId); // legacy rows can rely on the Redis key for identity
            subscription.setLastTriggeredAt(triggered);
            subscription.setLastSuccessAt(success);
            subscription.setLastFailureAt(failure);
            return subscription;
        } catch (JsonProcessingException invalid) {
            throw new CorruptSubscriptionException(invalid);
        } catch (CorruptSubscriptionException corrupt) {
            throw corrupt;
        } catch (JedisDataException redisFailure) {
            if (redisFailure.getMessage().startsWith("WRONGTYPE")) throw new CorruptSubscriptionException(redisFailure);
            throw redisFailure;
        } catch (Exception e) {
            LOG.error("Failed to read webhook subscription: subscription_id={}", safe(subscriptionId), e);
            throw new IllegalStateException("Failed to read webhook subscription", e);
        }
    }

    public String getSigningSecret(String subscriptionId) {
        try (Jedis jedis = jedisPool.getResource()) {
            String encrypted = jedis.get("webhook:secret:" + subscriptionId);
            return cryptoService.decrypt(encrypted);
        } catch (Exception e) {
            LOG.error("Failed to read webhook signing secret: subscription_id={} secret_present=unknown",
                    safe(subscriptionId), e);
            throw new IllegalStateException("Failed to read webhook signing secret", e);
        }
    }

    /**
     * Atomically commits the exhausted-retry delivery state, subscription
     * failure counter/optional disable transition, and every mandatory
     * dispatcher Event outbox task. This is the terminal failure transaction;
     * there is no state/event crash window between its parts.
     */
    public TerminalFailureUpdate finalizeDeliveryFailure(
            String subscriptionId,
            ClaimedDelivery claim,
            Delivery failedDelivery,
            Instant occurredAt,
            int defaultDisableAfter,
            DispatcherEventTask disableEventTask,
            DispatcherEventTask deliveryFailedEventTask) {
        return finalizeDeliveryFailure(subscriptionId, claim, failedDelivery, occurredAt, defaultDisableAfter,
                disableEventTask, deliveryFailedEventTask, true);
    }

    public TerminalFailureUpdate finalizeDeliveryFailure(
            String subscriptionId,
            ClaimedDelivery claim,
            Delivery failedDelivery,
            Instant occurredAt,
            int defaultDisableAfter,
            DispatcherEventTask disableEventTask,
            DispatcherEventTask deliveryFailedEventTask,
            boolean dispatched) {
        if (subscriptionId == null || subscriptionId.isBlank() || failedDelivery == null
                || failedDelivery.getDeliveryId() == null || failedDelivery.getDeliveryId().isBlank()
                || failedDelivery.getStatus() != DeliveryStatus.FAILED
                || !finalizesSubscription(subscriptionId, failedDelivery)
                || !validClaimFor(claim, failedDelivery.getDeliveryId())
                || occurredAt == null || defaultDisableAfter <= 0
                || disableEventTask == null || deliveryFailedEventTask == null) {
            throw new IllegalArgumentException("terminal delivery failure transaction inputs are required");
        }
        try (Jedis jedis = jedisPool.getResource()) {
            String deliveryKey = "delivery:" + failedDelivery.getDeliveryId();
            String subscriptionKey = "webhook:" + subscriptionId;
            String failedDeliveryJson = objectMapper.writeValueAsString(failedDelivery.withTerminalHealth(null).withSubscriptionId(subscriptionId));
            String deliveryTaskJson = objectMapper.writeValueAsString(deliveryFailedEventTask);
            for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
                String currentDelivery = jedis.get(deliveryKey);
                if (currentDelivery == null) {
                    return new TerminalFailureUpdate(false, false, false, 0, false, null);
                }
                if (!isTransitionableDelivery(currentDelivery, claim, failedDelivery)) {
                    return new TerminalFailureUpdate(false, true, false, 0, false, null);
                }
                HealthSnapshot snapshot = readHealth(jedis, subscriptionId, failedDelivery.getTerminalHealth() != null);
                boolean subscriptionFound = snapshot.row() != null;
                int failures = 0;
                boolean disabledNow = false;
                WebhookStatus previousStatus = null;
                String updatedSubscription = "";
                String disableTaskJson = "";
                if (subscriptionFound) {
                    ObjectNode sub = snapshot.row();
                    // The queue serializes this subscription across replicas. Their clocks can disagree.
                    failures = (int) Math.min((long) failureCount(sub) + 1, Integer.MAX_VALUE);
                    JsonNode thresholdNode = sub.path("disable_after_failures");
                    int threshold = thresholdNode.isIntegralNumber() && thresholdNode.canConvertToInt()
                            && thresholdNode.intValue() > 0
                            ? thresholdNode.intValue() : defaultDisableAfter;
                    String previous = sub.path("status").asText("");
                    previousStatus = parseStatus(previous);
                    boolean disableEligible = "ACTIVE".equals(previous) || "PAUSED".equals(previous);
                    disabledNow = disableEligible && failures > threshold;
                    sub.put("consecutive_failures", failures);
                    if (dispatched) putLatestTimestamp(objectMapper, sub, "last_triggered_at", failedDelivery.dispatchTimeOr(occurredAt));
                    putLatestTimestamp(objectMapper, sub, "last_failure_at", occurredAt);
                    if (disabledNow) {
                        sub.put("status", WebhookStatus.DISABLED.name());
                        ObjectNode disableTask = objectMapper.valueToTree(disableEventTask);
                        if (disableTask.path("event").path("data") instanceof ObjectNode data) {
                            data.put("previous_status", previous);
                        }
                        disableTaskJson = objectMapper.writeValueAsString(disableTask);
                    }
                    updatedSubscription = objectMapper.writeValueAsString(sub);
                }

                java.util.List<String> keys = withHistoryIndexes(failedDelivery, subscriptionId, java.util.List.of(
                        deliveryKey,
                        subscriptionKey,
                        EventRepository.dispatcherOutboxTaskKey(deliveryFailedEventTask.taskId()),
                        EventRepository.DISPATCHER_OUTBOX_PENDING_KEY,
                        EventRepository.dispatcherOutboxTaskKey(disableEventTask.taskId()),
                        claim.ownerKey()));
                java.util.List<String> args = java.util.List.of(
                        currentDelivery,
                        failedDeliveryJson,
                        snapshot.mode(),
                        snapshot.raw(),
                        deliveryTaskJson,
                        Long.toString(deliveryFailedEventTask.createdAt().toEpochMilli()),
                        deliveryFailedEventTask.taskId(),
                        updatedSubscription,
                        disabledNow ? "1" : "0",
                        disableTaskJson,
                        Long.toString(disableEventTask.createdAt().toEpochMilli()),
                        disableEventTask.taskId(),
                        claim.deliveryId(),
                        claim.claimToken(),
                        failedDelivery.getTerminalHealth() != null && failedDelivery.getTerminalHealth().failureStaged()
                                ? "staged" : "pending");
                Object result = jedis.eval(FINALIZE_DELIVERY_FAILURE_LUA, keys, args);
                if (Long.valueOf(-2L).equals(result)) {
                    return new TerminalFailureUpdate(false, false, subscriptionFound, 0, false, null);
                }
                if (Long.valueOf(-3L).equals(result)) {
                    return new TerminalFailureUpdate(false, false, subscriptionFound, 0, false, null);
                }
                if (result instanceof Long code && code >= 1L && code <= 3L) {
                    return new TerminalFailureUpdate(true, true, subscriptionFound, failures,
                            disabledNow, previousStatus);
                }
            }
            throw new CasExhaustedException(
                    "delivery or subscription changed too frequently to finalize failure");
        } catch (CasExhaustedException | DeliveryQueueRepository.DeliveryTargetChangedException e) {
            throw e;
        } catch (Exception e) {
            LOG.error("Failed to atomically finalize webhook delivery failure: delivery_id={} subscription_id={} occurred_at={} default_disable_after={}",
                    safe(failedDelivery.getDeliveryId()), safe(subscriptionId), occurredAt, defaultDisableAfter, e);
            throw new IllegalStateException("Failed to finalize webhook delivery failure", e);
        }
    }

    /**
     * Atomically commits SUCCESS and resets the subscription's operational
     * delivery fields while the caller still owns the processing claim.
     */
    public DeliverySuccessUpdate finalizeDeliverySuccess(
            String subscriptionId,
            ClaimedDelivery claim,
            Delivery successfulDelivery,
            Instant occurredAt) {
        if (subscriptionId == null || subscriptionId.isBlank() || successfulDelivery == null
                || successfulDelivery.getDeliveryId() == null
                || successfulDelivery.getDeliveryId().isBlank()
                || successfulDelivery.getStatus() != DeliveryStatus.SUCCESS
                || !finalizesSubscription(subscriptionId, successfulDelivery)
                || !validClaimFor(claim, successfulDelivery.getDeliveryId())
                || occurredAt == null) {
            throw new IllegalArgumentException("successful delivery transaction inputs are required");
        }
        try (Jedis jedis = jedisPool.getResource()) {
            String deliveryKey = "delivery:" + successfulDelivery.getDeliveryId();
            String subscriptionKey = "webhook:" + subscriptionId;
            String successfulDeliveryJson = objectMapper.writeValueAsString(successfulDelivery.withTerminalHealth(null).withSubscriptionId(subscriptionId));
            for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
                String currentDelivery = jedis.get(deliveryKey);
                if (currentDelivery == null) {
                    return new DeliverySuccessUpdate(false, false, false);
                }
                if (!isTransitionableDelivery(currentDelivery, claim, successfulDelivery)) {
                    return new DeliverySuccessUpdate(false, true, false);
                }
                HealthSnapshot snapshot = readHealth(jedis, subscriptionId, successfulDelivery.getTerminalHealth() != null);
                boolean subscriptionFound = snapshot.row() != null;
                String updatedSubscription = "";
                if (subscriptionFound) {
                    ObjectNode sub = snapshot.row();
                    sub.put("consecutive_failures", 0);
                    putLatestTimestamp(objectMapper, sub, "last_triggered_at", successfulDelivery.dispatchTimeOr(occurredAt));
                    putLatestTimestamp(objectMapper, sub, "last_success_at", occurredAt);
                    updatedSubscription = objectMapper.writeValueAsString(sub);
                }
                Object result = jedis.eval(FINALIZE_DELIVERY_SUCCESS_LUA,
                        withHistoryIndexes(successfulDelivery, subscriptionId, java.util.List.of(deliveryKey, subscriptionKey,
                                claim.ownerKey())),
                        java.util.List.of(currentDelivery, successfulDeliveryJson,
                                snapshot.mode(),
                                snapshot.raw(),
                                updatedSubscription, claim.deliveryId(), claim.claimToken()));
                if (Long.valueOf(-2L).equals(result)) {
                    return new DeliverySuccessUpdate(false, false, subscriptionFound);
                }
                if (Long.valueOf(-3L).equals(result)) {
                    return new DeliverySuccessUpdate(false, false, subscriptionFound);
                }
                if (Long.valueOf(1L).equals(result) || Long.valueOf(2L).equals(result)) {
                    return new DeliverySuccessUpdate(true, true, subscriptionFound);
                }
            }
            throw new CasExhaustedException(
                    "delivery or subscription changed too frequently to finalize success");
        } catch (CasExhaustedException | DeliveryQueueRepository.DeliveryTargetChangedException e) {
            throw e;
        } catch (Exception e) {
            LOG.error("Failed to atomically finalize webhook delivery success: delivery_id={} subscription_id={} occurred_at={}",
                    safe(successfulDelivery.getDeliveryId()), safe(subscriptionId), occurredAt, e);
            throw new IllegalStateException("Failed to finalize webhook delivery success", e);
        }
    }

    private static int failureCount(ObjectNode row) {
        JsonNode count = row.path("consecutive_failures");
        if (!count.isIntegralNumber() || !count.canConvertToLong()) return 0;
        return (int) Math.clamp(count.longValue(), 0L, Integer.MAX_VALUE);
    }

    private static Instant readTimestamp(ObjectMapper objectMapper, JsonNode value) {
        if (value == null) return null;
        try {
            return objectMapper.treeToValue(value, Instant.class);
        } catch (JsonProcessingException | DateTimeException | ArithmeticException malformed) {
            return null;
        }
    }

    static void putLatestTimestamp(ObjectMapper objectMapper, ObjectNode row, String field, Instant occurredAt) {
        Instant stored = readTimestamp(objectMapper, row.get(field));
        if (stored == null || occurredAt.isAfter(stored) || stored.isAfter(Instant.now().plus(HEALTH_REPAIR_HORIZON))) {
            row.put(field, occurredAt.toString());
        } else if (stored.isAfter(Instant.now().plus(Duration.ofMinutes(5)))) {
            LOG.warn("Preserving subscription {} ahead of the worker clock: stored={} observed={}", field, stored, occurredAt);
        }
    }

    private record HealthSnapshot(String mode, String raw, ObjectNode row) {}

    private HealthSnapshot readHealth(Jedis jedis, String subscriptionId, boolean recovering) {
        String key = "webhook:" + subscriptionId;
        String raw;
        try {
            raw = jedis.get(key);
        } catch (JedisDataException error) {
            if (!recovering || !error.getMessage().startsWith("WRONGTYPE")) throw error;
            LOG.warn("Skipping health update for wrong-type subscription: key={}", safe(key));
            return new HealthSnapshot("wrongtype", "", null);
        }
        if (raw == null) return new HealthSnapshot("0", "", null);
        try {
            return new HealthSnapshot("1", raw, readStoredSubscription(raw, subscriptionId));
        } catch (CorruptSubscriptionException corrupt) {
            if (!recovering) throw corrupt;
            LOG.warn("Skipping health update for corrupt subscription: key={}", safe(key));
            return new HealthSnapshot("corrupt", raw, null);
        }
    }

    public static final class CorruptSubscriptionException extends IllegalStateException {
        CorruptSubscriptionException(Throwable cause) { this("webhook subscription must be a JSON object", cause); }
        CorruptSubscriptionException(String message, Throwable cause) { super(message, cause); }
    }

    private ObjectNode readStoredSubscription(String json, String subscriptionId) {
        try {
            JsonNode node = objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(json);
            if (node instanceof ObjectNode object) {
                if (object.has("subscription_id") && !subscriptionId.equals(object.get("subscription_id").textValue())) {
                    throw new CorruptSubscriptionException("subscription identity differs from its Redis key", null);
                }
                return object;
            }
        } catch (JsonProcessingException invalid) {
            throw new CorruptSubscriptionException(invalid);
        }
        throw new CorruptSubscriptionException(null);
    }

    private boolean isTransitionableDelivery(String json, ClaimedDelivery claim, Delivery result) throws Exception {
        if (result.getCheckpointSnapshot() != null && !result.getCheckpointSnapshot().equals(json)) return false;
        JsonNode node = objectMapper.readTree(json);
        if (!node.isObject() || !node.path("status").isTextual()) {
            throw new IllegalStateException("webhook delivery must be an object with a valid status");
        }
        DeliveryStatus status;
        try {
            status = DeliveryStatus.valueOf(node.path("status").textValue());
        } catch (IllegalArgumentException invalidStatus) {
            throw new IllegalStateException("webhook delivery has an unknown status", invalidStatus);
        }
        if (result.getTerminalHealth() != null) {
            if (status != result.getStatus()
                    || !result.getTerminalHealth().equals(objectMapper.treeToValue(node.get("_terminal_health"), Delivery.TerminalHealth.class))
                    || !result.getCompletedAt().equals(readTimestamp(objectMapper, node.get("completed_at")))) return false;
            // The receipt records a response already received from its own subscription. A later
            // retarget of the row cannot undo that send, so recovery finalizes it without the fence.
            return true;
        } else if (status != DeliveryStatus.PENDING && status != DeliveryStatus.RETRYING) return false;
        String expected = claim.commitTarget();
        if (!expected.isEmpty() && !expected.equals(node.path("subscription_id").textValue())) {
            throw new DeliveryQueueRepository.DeliveryTargetChangedException();
        }
        return true;
    }

    private static java.util.List<String> withHistoryIndexes(Delivery delivery, String contacted, java.util.List<String> keys) {
        if (contacted.equals(delivery.getSubscriptionId())) return keys;
        var indexed = new java.util.ArrayList<>(keys);
        indexed.add("deliveries:" + delivery.getSubscriptionId());
        indexed.add("deliveries:" + contacted);
        return indexed;
    }

    /** A recovered receipt finalizes the subscription it names, even after the row was retargeted. */
    private static boolean finalizesSubscription(String subscriptionId, Delivery delivery) {
        var receipt = delivery.getTerminalHealth();
        return subscriptionId.equals(receipt == null ? delivery.getSubscriptionId() : receipt.subscriptionId());
    }

    private static boolean validClaimFor(ClaimedDelivery claim, String deliveryId) {
        return claim != null && claim.deliveryId().equals(deliveryId);
    }

    private static WebhookStatus parseStatus(String value) {
        if (value.isBlank()) return null;
        try {
            return WebhookStatus.valueOf(value);
        } catch (IllegalArgumentException unknownFutureStatus) {
            return null;
        }
    }

    public record TerminalFailureUpdate(boolean applied, boolean deliveryFound,
                                        boolean subscriptionFound,
                                        int consecutiveFailures, boolean disabledNow,
                                        WebhookStatus previousStatus) {
    }

    public record DeliverySuccessUpdate(boolean applied, boolean deliveryFound,
                                        boolean subscriptionFound) {
    }

    private static final class CasExhaustedException extends IllegalStateException {
        private CasExhaustedException(String message) {
            super(message);
        }
    }
}
