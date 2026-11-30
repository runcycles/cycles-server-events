package io.runcycles.events.service;

import static io.runcycles.events.logging.LogSanitizer.safe;

import io.runcycles.events.metrics.CyclesMetrics;
import io.runcycles.events.repository.DeliveryQueueRepository;
import io.runcycles.events.repository.DeliveryQueueRepository.ClaimedDelivery;
import io.runcycles.events.repository.DeliveryRepository.CorruptDeliveryRecordException;
import io.runcycles.events.repository.DeliveryQueueRepository.NoClaim;
import io.runcycles.events.repository.DeliveryQueueRepository.QuarantineOutcome;
import io.runcycles.events.repository.DeliveryQueueRepository.TenantPosition;
import io.runcycles.events.service.DeliveryHandler.RecoverableDeliveryException;
import io.runcycles.events.repository.EventRepository.CorruptEventRecordException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import redis.clients.jedis.exceptions.JedisConnectionException;

import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

@Service
public class DispatchLoop {

    private static final Logger LOG = LoggerFactory.getLogger(DispatchLoop.class);

    private final DeliveryQueueRepository queueRepository;
    private final DeliveryHandler deliveryHandler;
    private final CyclesMetrics metrics;
    private final int timeoutSeconds;
    private final long orderingLeaseMs;
    private final long contentionBackoffMs;
    private final LongSupplier nanoTime;
    private volatile long nextOrderingAttemptNanos;

    @Autowired
    public DispatchLoop(DeliveryQueueRepository queueRepository, DeliveryHandler deliveryHandler,
                        CyclesMetrics metrics,
                        @Value("${dispatch.pending.timeout-seconds:5}") int timeoutSeconds,
                        @Value("${dispatch.ordering.lease-ms:120000}") long orderingLeaseMs,
                        @Value("${dispatch.http.timeout-seconds:30}") int httpTimeoutSeconds,
                        @Value("${dispatch.ordering.contention-backoff-ms:500}") long contentionBackoffMs) {
        this(queueRepository, deliveryHandler, metrics, timeoutSeconds, orderingLeaseMs,
                httpTimeoutSeconds, contentionBackoffMs, System::nanoTime);
    }

    DispatchLoop(DeliveryQueueRepository queueRepository, DeliveryHandler deliveryHandler,
                 CyclesMetrics metrics,
                 int timeoutSeconds, long orderingLeaseMs, int httpTimeoutSeconds,
                 long contentionBackoffMs, LongSupplier nanoTime) {
        this.queueRepository = queueRepository;
        this.deliveryHandler = deliveryHandler;
        this.metrics = java.util.Objects.requireNonNull(metrics, "delivery metrics are required");
        this.nanoTime = java.util.Objects.requireNonNull(nanoTime, "monotonic clock is required");
        if (timeoutSeconds <= 0) {
            throw new IllegalArgumentException("dispatch pending timeout must be positive");
        }
        if (httpTimeoutSeconds <= 0) {
            throw new IllegalArgumentException("dispatch HTTP timeout must be positive");
        }
        if (contentionBackoffMs <= 0 || contentionBackoffMs > 60_000) {
            throw new IllegalArgumentException(
                    "dispatch ordering contention backoff must be between 1 and 60000 ms");
        }
        long minimumLeaseMs = (timeoutSeconds + (long) httpTimeoutSeconds) * 1_000L;
        if (orderingLeaseMs <= minimumLeaseMs) {
            throw new IllegalArgumentException(
                    "dispatch ordering lease must exceed pending plus HTTP timeouts");
        }
        this.timeoutSeconds = timeoutSeconds;
        this.orderingLeaseMs = orderingLeaseMs;
        this.contentionBackoffMs = contentionBackoffMs;
    }

    public boolean processNext() {
        long retryAt = nextOrderingAttemptNanos;
        if (retryAt != 0 && retryAt - nanoTime.getAsLong() > 0) return false;
        // A fresh token per invocation prevents an over-time invocation from
        // deleting a newer lease acquired by the same replica after expiry.
        String orderingOwner = UUID.randomUUID().toString();
        try {
            if (!queueRepository.tryAcquireOrderingLock(orderingOwner, orderingLeaseMs)) {
                deferOrderingAttempt();
                return false;
            }
            nextOrderingAttemptNanos = 0;
            try {
                var outcome = queueRepository.claimNext(timeoutSeconds);
                if (outcome == NoClaim.QUARANTINED) {
                    metrics.recordDeliveryDeadLettered("invalid_delivery_id");
                } else if (outcome instanceof ClaimedDelivery claim) {
                    try {
                        return queueRepository.enqueueForSend(claim, deliveryHandler.routingTenant(claim));
                    } catch (CorruptDeliveryRecordException | CorruptEventRecordException corrupt) {
                        quarantine(claim, corrupt, () -> queueRepository.returnAdmissionToFront(claim));
                    } catch (RuntimeException unavailable) {
                        try {
                            queueRepository.returnAdmissionToFront(claim);
                        } catch (RuntimeException requeueFailure) {
                            unavailable.addSuppressed(requeueFailure);
                        }
                        throw unavailable;
                    }
                }
            } finally {
                queueRepository.releaseOrderingLock(orderingOwner);
            }
        } catch (JedisConnectionException e) {
            deferOrderingAttempt();
            LOG.warn("Dispatch loop Redis connection failure: queue=dispatch:pending processing_queue=dispatch:processing timeout_seconds={} error={}",
                    timeoutSeconds, safe(e.getMessage()));
        } catch (Exception e) {
            deferOrderingAttempt();
            LOG.error("Dispatch loop failed before ack: queue=dispatch:pending processing_queue=dispatch:processing timeout_seconds={} ordering_lease_ms={}",
                    timeoutSeconds, orderingLeaseMs, e);
        }
        return false;
    }

    void processClaim(ClaimedDelivery claim) {
        TenantPosition position;
        try {
            position = deliveryHandler.handle(claim);
        } catch (CorruptDeliveryRecordException | CorruptEventRecordException corrupt) {
            quarantine(claim, corrupt, () -> queueRepository.deferOwned(claim));
            return;
        } catch (RecoverableDeliveryException unavailable) {
            if (queueRepository.deferOwned(claim)) {
                LOG.debug("Webhook delivery deferred: delivery_id={} reason={}",
                        safe(claim.deliveryId()), safe(unavailable.reason()));
            }
            return;
        } catch (RuntimeException failed) {
            queueRepository.deferOwned(claim);
            throw failed;
        }
        if (position != TenantPosition.CLAIM_RESOLVED && !queueRepository.ack(claim, position)) {
            LOG.warn("Webhook delivery ack rejected because ownership changed or the processing entry disappeared: delivery_id={} claim_token={}",
                    safe(claim.deliveryId()), safe(claim.claimToken()));
        }
    }

    private void quarantine(ClaimedDelivery claim, RuntimeException corrupt, Runnable reread) {
        String eventId = corrupt instanceof CorruptEventRecordException event ? event.eventId() : null;
        String snapshot = corrupt instanceof CorruptDeliveryRecordException delivery ? delivery.snapshot() : null;
        QuarantineOutcome outcome = snapshot == null
                ? (queueRepository.deadLetterCorruptOwned(claim, System.currentTimeMillis(), eventId)
                        ? QuarantineOutcome.QUARANTINED : QuarantineOutcome.NOT_RESOLVED)
                : queueRepository.quarantineOwned(claim, System.currentTimeMillis(), eventId, snapshot);
        if (outcome == QuarantineOutcome.QUARANTINED) {
            metrics.recordDeliveryDeadLettered(eventId == null ? "corrupt_record" : "corrupt_event");
            LOG.error("Corrupt webhook delivery quarantined: delivery_id={} failed_queue={} reason={}",
                    safe(claim.deliveryId()), DeliveryQueueRepository.FAILED_KEY, safe(corrupt.getMessage()));
        } else if (outcome == QuarantineOutcome.SNAPSHOT_CHANGED) {
            // The row was rewritten after it was judged corrupt. Reread it now rather than
            // leaving the claim in processing until stale-claim recovery.
            LOG.warn("Webhook delivery changed before quarantine; returning it for another read: delivery_id={} claim_token={}",
                    safe(claim.deliveryId()), safe(claim.claimToken()));
            reread.run();
        } else {
            LOG.warn("Webhook delivery quarantine left to the responsible send or current claim owner: delivery_id={} claim_token={}",
                    safe(claim.deliveryId()), safe(claim.claimToken()));
        }
    }

    private void deferOrderingAttempt() {
        long minimum = Math.max(1L, contentionBackoffMs / 2L);
        long delayMs = ThreadLocalRandom.current().nextLong(minimum, contentionBackoffMs + 1L);
        nextOrderingAttemptNanos = nanoTime.getAsLong() + TimeUnit.MILLISECONDS.toNanos(delayMs);
    }
}
