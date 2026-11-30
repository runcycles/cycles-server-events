package io.runcycles.events.repository;

import static io.runcycles.events.logging.LogSanitizer.safe;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.runcycles.events.model.Delivery;
import io.runcycles.events.transport.webhook.TraceContext;
import io.runcycles.events.model.DeliveryStatus;
import io.runcycles.events.repository.DeliveryQueueRepository.ClaimedDelivery;
import io.runcycles.events.repository.DeliveryQueueRepository.DeliveryTargetChangedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Repository;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.exceptions.JedisAccessControlException;
import redis.clients.jedis.exceptions.JedisDataException;
import redis.clients.jedis.exceptions.JedisException;

import java.time.Instant;
import java.util.List;

@Repository
public class DeliveryRepository {

    private static final Logger LOG = LoggerFactory.getLogger(DeliveryRepository.class);
    // Refresh a stale subscription snapshot once before committing the retry by itself.
    private static final int MAX_TRIGGER_SNAPSHOTS = 2;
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

    private static final String SAVE_TRACE_LUA = CHECK_OWNED_DELIVERY_LUA + """
            if current ~= ARGV[4] then return 0 end
            redis.call('SET', KEYS[1], ARGV[1], 'KEEPTTL')
            return 1
            """;

    private static final String WRITE_DELIVERY_LUA = """
            redis.call('SET', KEYS[1], ARGV[1], 'KEEPTTL')
            """;

    private static final String UPDATE_OWNED_LUA = CHECK_OWNED_DELIVERY_LUA + WRITE_DELIVERY_LUA + "return 1";

    // A checkpoint follows a failed commit whose reply may simply have been lost. Write it only
    // while the stored row still holds the pre-send attempt count (ARGV[4]); otherwise the commit
    // already applied and the receipt would replay it.
    private static final String CHECKPOINT_OWNED_LUA = CHECK_OWNED_DELIVERY_LUA + """
            local attempts = tonumber(decoded.attempts) or 0
            if attempts ~= tonumber(ARGV[4]) then return -8 end
            """ + WRITE_DELIVERY_LUA + "return 1";

    private static final String UPDATE_OWNED_AND_SCHEDULE_RETRY_LUA =
            DeliveryQueueRepository.FINISH_SEND_LUA + DeliveryQueueRepository.ADVANCE_TENANT_HEAD_LUA
            + "local ok, result = pcall(function()\n" + CHECK_OWNED_DELIVERY_LUA + """
            if ARGV[10] ~= '' and current ~= ARGV[10] then return -7 end
            if ARGV[6] == 'SEND' and not redis.call('LPOS', KEYS[6], ARGV[2]) then error('Owned send is missing from the in-flight list') end
            if ARGV[7] == 'present' and redis.pcall('GET', KEYS[11]) ~= ARGV[8] then return -5 end
            if ARGV[7] == 'absent' and redis.pcall('EXISTS', KEYS[11]) ~= 0 then return -5 end
            local lane, successor = prepare_finish(ARGV[6], KEYS[8], KEYS[9], ARGV[2], KEYS[10])
            redis.call('ZSCORE', KEYS[3], ARGV[2])
            if ARGV[6] == 'SEND' then
              redis.call('ZSCORE', KEYS[7], ARGV[2])
            end
            if ARGV[5] == 'sent' then advance_head(KEYS[4], KEYS[5], ARGV[2]) end
            """ + WRITE_DELIVERY_LUA + """
            redis.call('ZADD', KEYS[3], ARGV[4], ARGV[2])
            if ARGV[6] == 'SEND' then
              finish_send(lane, successor, KEYS[8], KEYS[9], ARGV[2], KEYS[10], ARGV[5] == 'unsent')
              redis.call('LREM', KEYS[6], 1, ARGV[2])
              redis.call('ZREM', KEYS[7], ARGV[2])
              redis.call('HDEL', KEYS[2], ARGV[2])
            end
            if ARGV[7] == 'omit' then return 2 end
            if ARGV[7] == 'present' and redis.pcall('SET', KEYS[11], ARGV[9], 'KEEPTTL').err then return 2 end
            return 1
            end)
            -- An error inside the script may follow a write. Never expose it as a
            -- top-level ACL refusal, which is safe for the client to retry.
            if not ok then return redis.error_reply('ERR owned retry transition: ' .. tostring(result)) end
            return result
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
            var health = delivery.getTerminalHealth();
            if (health != null && !health.matches(delivery)) {
                throw new CorruptDeliveryRecordException(deliveryId, "terminal checkpoint conflicts with delivery", null, data);
            }
            var retry = delivery.getRetryCommit();
            if (retry != null && (delivery.getStatus() != DeliveryStatus.RETRYING || delivery.getNextRetryAt() == null
                    || retry.subscriptionId() == null || retry.subscriptionId().isBlank())) {
                throw new CorruptDeliveryRecordException(deliveryId, "retry checkpoint conflicts with delivery", null, data);
            }
            if (retry != null && !delivery.getSubscriptionId().equals(retry.subscriptionId())) {
                // The row was retargeted after the attempt. The receipt belongs to the old target,
                // so ignore it: the next owned write omits it and normal retarget handling applies.
                LOG.warn("Ignoring retry checkpoint for a previous webhook target: delivery_id={} receipt_subscription_id={} subscription_id={}",
                        safe(deliveryId), safe(retry.subscriptionId()), safe(delivery.getSubscriptionId()));
                delivery.setRetryCommit(null);
            }
            if (health != null || delivery.getRetryCommit() != null) delivery.setCheckpointSnapshot(data);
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

    /** Preserve producer fields and refuse a raced snapshot before making the first HTTP request. */
    public String bindTrace(ClaimedDelivery claim, String candidate) {
        String key = "delivery:" + claim.deliveryId();
        try (Jedis jedis = jedisPool.getResource()) {
            String current = jedis.get(key);
            if (current == null) return null;
            ObjectNode row = objectMapper.readerFor(ObjectNode.class)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(current);
            if (row == null) throw new CorruptDeliveryRecordException(claim.deliveryId(), "stored delivery is null", null, current);
            String existing = row.path("trace_id").textValue();
            String selected = TraceContext.isValidTraceId(existing) ? existing : candidate;
            row.put("trace_id", selected);
            Object result = jedis.eval(SAVE_TRACE_LUA, List.of(key, claim.ownerKey()), List.of(
                    objectMapper.writeValueAsString(row), claim.deliveryId(), claim.claimToken(), current, claim.commitTarget()));
            if (Long.valueOf(-6L).equals(result)) throw new DeliveryTargetChangedException();
            if (Long.valueOf(-4L).equals(result)) throw new CorruptDeliveryRecordException(
                    claim.deliveryId(), "stored delivery status is invalid", null, current);
            return Long.valueOf(1L).equals(result) ? selected : null;
        } catch (JsonProcessingException invalid) {
            throw new CorruptDeliveryRecordException(claim.deliveryId(), "stored delivery JSON is invalid", invalid);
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
        return writeOwned(delivery, claim);
    }

    public boolean checkpointTerminal(Delivery delivery, ClaimedDelivery claim, Delivery.TerminalHealth health) {
        requireOwnedInputs(delivery, claim);
        if (delivery.getStatus() != DeliveryStatus.SUCCESS && delivery.getStatus() != DeliveryStatus.FAILED) {
            throw new IllegalArgumentException("terminal checkpoint requires a finished delivery");
        }
        return writeOwned(delivery.withTerminalHealth(health), claim, preSendAttempts(delivery));
    }

    public boolean checkpointRetry(Delivery delivery, ClaimedDelivery claim, Delivery.RetryCommit receipt) {
        requireOwnedInputs(delivery, claim);
        return writeOwned(delivery.withRetryCommit(receipt), claim, preSendAttempts(delivery));
    }

    /** The handler increments attempts before sending, so the stored row holds one fewer. */
    private static long preSendAttempts(Delivery delivery) {
        return Math.max(0, (delivery.getAttempts() == null ? 0 : delivery.getAttempts()) - 1);
    }

    private boolean writeOwned(Delivery delivery, ClaimedDelivery claim) {
        return writeOwned(delivery, claim, null);
    }

    private boolean writeOwned(Delivery delivery, ClaimedDelivery claim, Long expectedStoredAttempts) {
        try (Jedis jedis = jedisPool.getResource()) {
            String json = objectMapper.writeValueAsString(delivery);
            String key = "delivery:" + delivery.getDeliveryId();
            Object updated = expectedStoredAttempts == null
                    ? jedis.eval(UPDATE_OWNED_LUA, List.of(key, claim.ownerKey()),
                            List.of(json, claim.deliveryId(), claim.claimToken(), claim.commitTarget()))
                    : jedis.eval(CHECKPOINT_OWNED_LUA, List.of(key, claim.ownerKey()),
                            List.of(json, claim.deliveryId(), claim.claimToken(),
                                    Long.toString(expectedStoredAttempts), claim.commitTarget()));
            if (Long.valueOf(-6L).equals(updated)) throw new DeliveryTargetChangedException();
            if (Long.valueOf(-4L).equals(updated)) {
                throw new CorruptDeliveryRecordException(delivery.getDeliveryId(),
                        "stored delivery status is invalid", null);
            }
            if (Long.valueOf(-8L).equals(updated)) {
                LOG.info("Webhook checkpoint skipped because the attempt was already committed: delivery_id={} status={}",
                        safe(delivery.getDeliveryId()), delivery.getStatus());
                return false;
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
        try {
            String json = objectMapper.writeValueAsString(delivery.withRetryCommit(null));
            boolean recordDispatch = requestDispatched && delivery.getSubscriptionId() != null;
            String deliveryKey = "delivery:" + delivery.getDeliveryId();
            String subscriptionKey = recordDispatch ? "webhook:" + delivery.getSubscriptionId() : deliveryKey;
            Instant dispatchedAt = delivery.dispatchTimeOr(Instant.now());
            Object updated;
            String target = claim.commitTarget();
            int snapshotsLeft = MAX_TRIGGER_SNAPSHOTS;
            while (true) {
                TriggerUpdate trigger = TriggerUpdate.SKIP;
                if (recordDispatch) {
                    trigger = snapshotsLeft > 0 ? readTriggerUpdate(subscriptionKey, dispatchedAt) : TriggerUpdate.OMIT;
                    snapshotsLeft--;
                }
                List<String> keys = List.of(deliveryKey, claim.ownerKey(),
                        DeliveryQueueRepository.RETRY_KEY, DeliveryQueueRepository.TENANT_MEMBERS_KEY,
                        DeliveryQueueRepository.PENDING_KEY, claim.processingKey(), claim.timeKey(),
                        DeliveryQueueRepository.SEND_MEMBERS, DeliveryQueueRepository.READY_KEY,
                        DeliveryQueueRepository.SEND_SUBSCRIPTIONS, trigger == TriggerUpdate.OMIT ? deliveryKey : subscriptionKey);
                try (Jedis jedis = jedisPool.getResource()) {
                    updated = jedis.eval(UPDATE_OWNED_AND_SCHEDULE_RETRY_LUA, keys, List.of(json,
                            claim.deliveryId(), claim.claimToken(), Long.toString(nextRetryAtMillis),
                            requestDispatched ? "sent" : "unsent", claim.stage().name(), trigger.mode(),
                            trigger.current(), trigger.replacement(),
                            delivery.getCheckpointSnapshot() == null ? "" : delivery.getCheckpointSnapshot(), target));
                } catch (JedisAccessControlException denied) {
                    // Redis rejects EVAL's declared keys before running the script. Retry that
                    // specific rejection once without the optional subscription key.
                    if (!denied.getMessage().startsWith("NOPERM ")
                            || trigger == TriggerUpdate.SKIP || trigger == TriggerUpdate.OMIT) throw denied;
                    snapshotsLeft = 0;
                    continue;
                }
                // Redis returns this conflict before making any changes.
                if (!Long.valueOf(-5L).equals(updated)) break;
            }
            if (Long.valueOf(-7L).equals(updated)) throw new IllegalStateException("Retry checkpoint changed during recovery");
            if (Long.valueOf(2L).equals(updated)) {
                LOG.warn("Webhook retry committed without updating last_triggered_at: delivery_id={} subscription_id={}",
                        safe(delivery.getDeliveryId()), safe(delivery.getSubscriptionId()));
                return true;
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

    private record TriggerUpdate(String mode, String current, String replacement) {
        static final TriggerUpdate SKIP = new TriggerUpdate("skip", "", "");
        static final TriggerUpdate OMIT = new TriggerUpdate("omit", "", "");
    }

    private TriggerUpdate readTriggerUpdate(String key, Instant dispatchedAt) {
        // Return the read connection before the fenced commit, even when the read connection failed.
        try (Jedis jedis = jedisPool.getResource()) {
            String current = jedis.get(key);
            if (current == null) return new TriggerUpdate("absent", "", "");
            var snapshot = objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(current);
            if (!(snapshot instanceof ObjectNode subscription)) return TriggerUpdate.OMIT;
            SubscriptionRepository.putLatestTimestamp(objectMapper, subscription, "last_triggered_at", dispatchedAt);
            return new TriggerUpdate("present", current, objectMapper.writeValueAsString(subscription));
        } catch (JsonProcessingException | JedisException unavailable) {
            return TriggerUpdate.OMIT;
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
        private final String snapshot;

        public String snapshot() { return snapshot; }

        public CorruptDeliveryRecordException(String deliveryId, String message, Throwable cause) {
            this(deliveryId, message, cause, null);
        }

        private CorruptDeliveryRecordException(String deliveryId, String message, Throwable cause, String snapshot) {
            super(message, cause);
            this.deliveryId = deliveryId;
            this.snapshot = snapshot;
        }

        public String deliveryId() {
            return deliveryId;
        }
    }

}
