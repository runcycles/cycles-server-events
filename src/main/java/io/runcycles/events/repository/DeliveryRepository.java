package io.runcycles.events.repository;

import static io.runcycles.events.logging.LogSanitizer.safe;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.runcycles.events.model.Delivery;
import io.runcycles.events.model.DeliveryStatus;
import io.runcycles.events.repository.DeliveryQueueRepository.ClaimedDelivery;
import io.runcycles.events.repository.DeliveryQueueRepository.DeliveryTargetChangedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Repository;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.exceptions.JedisDataException;

import java.time.Instant;
import java.util.List;

@Repository
public class DeliveryRepository {

    private static final Logger LOG = LoggerFactory.getLogger(DeliveryRepository.class);
    private static final String CHECK_OWNED_DELIVERY_LUA = """
            if redis.call('HGET', KEYS[2], ARGV[2]) ~= ARGV[3] then return -1 end
            local current = redis.call('GET', KEYS[1])
            if not current then return -2 end
            local ok, decoded = pcall(cjson.decode, current)
            if not ok or type(decoded) ~= 'table' then return -4 end
            local status = decoded['status']
            if status == 'SUCCESS' or status == 'FAILED' then return -3 end
            if status ~= 'PENDING' and status ~= 'RETRYING' then return -4 end
            -- Both write forms pass the admitted send target as their last argument.
            local target = ARGV[#ARGV]
            if target ~= '' and decoded.subscription_id ~= target then return -6 end
            """;

    private static final String WRITE_DELIVERY_LUA = """
            redis.call('SET', KEYS[1], ARGV[1], 'KEEPTTL')
            """;

    private static final String UPDATE_OWNED_LUA = CHECK_OWNED_DELIVERY_LUA + WRITE_DELIVERY_LUA + "return 1";

    private static final String UPDATE_OWNED_AND_SCHEDULE_RETRY_LUA =
            DeliveryQueueRepository.FINISH_SEND_LUA + DeliveryQueueRepository.ADVANCE_TENANT_HEAD_LUA + CHECK_OWNED_DELIVERY_LUA + """
            if ARGV[6] == 'SEND' and not redis.call('LPOS', KEYS[6], ARGV[2]) then error('Owned send is missing from the in-flight list') end
            if ARGV[7] == 'present' and redis.call('GET', KEYS[11]) ~= ARGV[8] then return -5 end
            if ARGV[7] == 'absent' and redis.call('EXISTS', KEYS[11]) == 1 then return -5 end
            local lane, successor = prepare_finish(ARGV[6], KEYS[8], KEYS[9], ARGV[2], KEYS[10])
            redis.call('ZSCORE', KEYS[3], ARGV[2])
            if ARGV[6] == 'SEND' then
              redis.call('ZSCORE', KEYS[7], ARGV[2])
            end
            if ARGV[5] == 'sent' then advance_head(KEYS[4], KEYS[5], ARGV[2]) end
            """ + WRITE_DELIVERY_LUA + """
            if ARGV[7] == 'present' then redis.call('SET', KEYS[11], ARGV[9], 'KEEPTTL') end
            redis.call('ZADD', KEYS[3], ARGV[4], ARGV[2])
            if ARGV[6] == 'SEND' then
              finish_send(lane, successor, KEYS[8], KEYS[9], ARGV[2], KEYS[10], ARGV[5] == 'unsent')
              redis.call('LREM', KEYS[6], 1, ARGV[2])
              redis.call('ZREM', KEYS[7], ARGV[2])
              redis.call('HDEL', KEYS[2], ARGV[2])
            end
            return 1
            """;

    private final JedisPool jedisPool;
    private final ObjectMapper objectMapper;
    private final ObjectReader deliveryReader;

    public DeliveryRepository(JedisPool jedisPool, ObjectMapper objectMapper) {
        this.jedisPool = jedisPool;
        this.objectMapper = objectMapper;
        this.deliveryReader = objectMapper.readerFor(Delivery.class)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS);
    }

    public Delivery findById(String deliveryId) {
        try (Jedis jedis = jedisPool.getResource()) {
            String data = jedis.get("delivery:" + deliveryId);
            if (data == null) return null;
            Delivery delivery = deliveryReader.readValue(data);
            if (delivery == null || delivery.getDeliveryId() == null || delivery.getDeliveryId().isBlank()
                    || !deliveryId.equals(delivery.getDeliveryId())
                    || delivery.getEventId() == null || delivery.getEventId().isBlank()
                    || delivery.getSubscriptionId() == null || delivery.getSubscriptionId().isBlank()
                    || delivery.getStatus() == null) {
                throw new CorruptDeliveryRecordException(deliveryId,
                        "stored delivery identity or status is invalid", null);
            }
            if (delivery.getAttemptedAt() == null) {
                throw new CorruptDeliveryRecordException(deliveryId, "stored delivery is missing attempted_at", null);
            }
            if (delivery.getNextRetryAt() != null) {
                // The retry queue uses signed epoch milliseconds as scores.
                try {
                    delivery.getNextRetryAt().toEpochMilli();
                } catch (ArithmeticException invalidTime) {
                    throw new CorruptDeliveryRecordException(deliveryId, "next_retry_at is outside the supported range", invalidTime);
                }
            }
            return delivery;
        } catch (JedisDataException redisError) {
            if (redisError.getMessage().startsWith("WRONGTYPE")) {
                throw new CorruptDeliveryRecordException(deliveryId, "stored delivery has invalid Redis type", redisError);
            }
            throw redisError;
        } catch (CorruptDeliveryRecordException corruptRecord) {
            throw corruptRecord;
        } catch (JsonProcessingException corruptRecord) {
            LOG.error("Corrupt webhook delivery record requires quarantine: delivery_id={}",
                    safe(deliveryId), corruptRecord);
            throw new CorruptDeliveryRecordException(deliveryId,
                    "stored delivery JSON is invalid", corruptRecord);
        } catch (Exception e) {
            LOG.error("Failed to read webhook delivery: delivery_id={}", safe(deliveryId), e);
            throw new IllegalStateException("Failed to read webhook delivery", e);
        }
    }

    /**
     * Persist a non-terminal-to-terminal delivery transition only while the
     * caller still owns the processing claim. The owner check and write are one
     * Redis operation, so stale workers cannot overwrite a recovered successor.
     *
     * @return {@code true} only when this claim applied the transition
     */
    public boolean updateOwned(Delivery delivery, ClaimedDelivery claim) {
        requireOwnedInputs(delivery, claim);
        if (delivery.getStatus() != DeliveryStatus.FAILED) {
            throw new IllegalArgumentException("owned terminal update requires FAILED status");
        }
        try (Jedis jedis = jedisPool.getResource()) {
            String json = objectMapper.writeValueAsString(delivery);
            String key = "delivery:" + delivery.getDeliveryId();
            Object updated = jedis.eval(UPDATE_OWNED_LUA,
                    java.util.List.of(key, claim.ownerKey()),
                    java.util.List.of(json, claim.deliveryId(), claim.claimToken(), claim.commitTarget()));
            if (Long.valueOf(-6L).equals(updated)) throw new DeliveryTargetChangedException();
            if (Long.valueOf(-4L).equals(updated)) {
                throw new CorruptDeliveryRecordException(delivery.getDeliveryId(),
                        "stored delivery status is invalid", null);
            }
            if (!Long.valueOf(1L).equals(updated)) {
                LOG.warn("Webhook delivery transition rejected because the claim was superseded, the record disappeared, or its state was already terminal: delivery_id={} status={} result={}",
                        safe(delivery.getDeliveryId()), delivery.getStatus(), updated);
                return false;
            }
            return true;
        } catch (CorruptDeliveryRecordException | DeliveryTargetChangedException e) {
            throw e;
        } catch (Exception e) {
            LOG.error("Failed to update owned webhook delivery: delivery_id={} event_id={} event_type={} subscription_id={} status={} attempts={} trace_id={}",
                    safe(delivery.getDeliveryId()), safe(delivery.getEventId()),
                    safe(delivery.getEventType()), safe(delivery.getSubscriptionId()),
                    delivery.getStatus(), delivery.getAttempts(), safe(delivery.getTraceId()),
                    e);
            throw new IllegalStateException("Failed to update owned webhook delivery", e);
        }
    }

    /** Atomically persist RETRYING and place the same owned delivery in the retry ZSET. */
    public boolean updateOwnedAndScheduleRetry(Delivery delivery, ClaimedDelivery claim,
                                               long nextRetryAtMillis) {
        return updateOwnedAndScheduleRetry(delivery, claim, nextRetryAtMillis,
                delivery != null && delivery.getResponseStatus() != null && delivery.getResponseStatus() > 0);
    }

    public boolean updateOwnedAndScheduleRetry(Delivery delivery, ClaimedDelivery claim,
                                               long nextRetryAtMillis, boolean requestDispatched) {
        requireOwnedInputs(delivery, claim);
        if (delivery.getStatus() != DeliveryStatus.RETRYING) {
            throw new IllegalArgumentException("owned retry update requires RETRYING status");
        }
        if (nextRetryAtMillis < 0) {
            throw new IllegalArgumentException("next retry time must be non-negative");
        }
        try (Jedis jedis = jedisPool.getResource()) {
            String json = objectMapper.writeValueAsString(delivery);
            boolean recordDispatch = requestDispatched && delivery.getSubscriptionId() != null;
            String deliveryKey = "delivery:" + delivery.getDeliveryId();
            String subscriptionKey = recordDispatch ? "webhook:" + delivery.getSubscriptionId() : deliveryKey;
            List<String> keys = List.of(deliveryKey, claim.ownerKey(),
                    DeliveryQueueRepository.RETRY_KEY, DeliveryQueueRepository.TENANT_MEMBERS_KEY,
                    DeliveryQueueRepository.PENDING_KEY, claim.processingKey(), claim.timeKey(),
                    DeliveryQueueRepository.SEND_MEMBERS, DeliveryQueueRepository.READY_KEY,
                    DeliveryQueueRepository.SEND_SUBSCRIPTIONS, subscriptionKey);
            Instant dispatchedAt = Instant.now();
            Object updated;
            for (int attempt = 1; ; attempt++) {
                String current = recordDispatch ? jedis.get(subscriptionKey) : null;
                String replacement = "";
                if (current != null) {
                    if (!(objectMapper.readTree(current) instanceof ObjectNode subscription)) {
                        throw new IllegalStateException("webhook subscription must be a JSON object");
                    }
                    SubscriptionRepository.putLatestTimestamp(objectMapper, subscription, "last_triggered_at", dispatchedAt);
                    replacement = objectMapper.writeValueAsString(subscription);
                }
                String expected = !recordDispatch ? "skip" : current == null ? "absent" : "present";
                updated = jedis.eval(UPDATE_OWNED_AND_SCHEDULE_RETRY_LUA, keys, List.of(json,
                        claim.deliveryId(), claim.claimToken(), Long.toString(nextRetryAtMillis),
                        requestDispatched ? "sent" : "unsent", claim.stage().name(), expected,
                        current == null ? "" : current, replacement, claim.commitTarget()));
                if (!Long.valueOf(-5L).equals(updated)) break;
                if (attempt == SubscriptionRepository.MAX_CAS_ATTEMPTS) {
                    throw new IllegalStateException("subscription changed too frequently to commit retry");
                }
            }
            if (Long.valueOf(-6L).equals(updated)) throw new DeliveryTargetChangedException();
            if (Long.valueOf(-4L).equals(updated)) {
                throw new CorruptDeliveryRecordException(delivery.getDeliveryId(),
                        "stored delivery status is invalid", null);
            }
            if (!Long.valueOf(1L).equals(updated)) {
                LOG.warn("Webhook retry transition rejected because the claim was superseded, the record disappeared, or its state was already terminal: delivery_id={} result={}",
                        safe(delivery.getDeliveryId()), updated);
                return false;
            }
            return true;
        } catch (CorruptDeliveryRecordException | DeliveryTargetChangedException e) {
            throw e;
        } catch (Exception e) {
            LOG.error("Failed to atomically persist and schedule owned webhook retry: delivery_id={} event_id={} subscription_id={} next_retry_at_ms={}",
                    safe(delivery.getDeliveryId()), safe(delivery.getEventId()),
                    safe(delivery.getSubscriptionId()), nextRetryAtMillis, e);
            throw new IllegalStateException("Failed to persist owned webhook retry", e);
        }
    }

    private static void requireOwnedInputs(Delivery delivery, ClaimedDelivery claim) {
        java.util.Objects.requireNonNull(delivery, "delivery is required");
        java.util.Objects.requireNonNull(claim, "delivery claim is required");
        if (delivery.getDeliveryId() == null || delivery.getDeliveryId().isBlank()
                || !delivery.getDeliveryId().equals(claim.deliveryId())) {
            throw new IllegalArgumentException("matching delivery and owned claim are required");
        }
    }

    /** Signals deterministic stored-data corruption, distinct from Redis availability failures. */
    public static final class CorruptDeliveryRecordException extends IllegalStateException {
        private final String deliveryId;

        public CorruptDeliveryRecordException(String deliveryId, String message, Throwable cause) {
            super(message, cause);
            this.deliveryId = deliveryId;
        }

        public String deliveryId() {
            return deliveryId;
        }
    }

}
