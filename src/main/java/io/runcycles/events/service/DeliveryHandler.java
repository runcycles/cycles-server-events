package io.runcycles.events.service;

import static io.runcycles.events.logging.LogSanitizer.safe;

import io.runcycles.events.metrics.CyclesMetrics;
import io.runcycles.events.model.Actor;
import io.runcycles.events.model.ActorType;
import io.runcycles.events.model.Delivery;
import io.runcycles.events.model.DeliveryStatus;
import io.runcycles.events.model.DispatcherEventTask;
import io.runcycles.events.model.Event;
import io.runcycles.events.model.EventCategory;
import io.runcycles.events.model.EventType;
import io.runcycles.events.model.RetryPolicy;
import io.runcycles.events.model.Subscription;
import io.runcycles.events.model.WebhookStatus;
import io.runcycles.events.repository.DeliveryQueueRepository;
import io.runcycles.events.repository.DeliveryQueueRepository.ClaimedDelivery;
import io.runcycles.events.repository.DeliveryQueueRepository.TenantPosition;
import io.runcycles.events.repository.DeliveryRepository;
import io.runcycles.events.repository.EventRepository;
import io.runcycles.events.repository.SubscriptionRepository;
import io.runcycles.events.repository.SubscriptionRepository.TerminalFailureUpdate;
import io.runcycles.events.transport.Transport;
import io.runcycles.events.transport.TransportResult;
import io.runcycles.events.transport.webhook.WebhookUrlGuard;
import io.runcycles.events.transport.webhook.TraceContext;
import io.runcycles.events.validation.EventPayloadValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.InetAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class DeliveryHandler {

    private static final Logger LOG = LoggerFactory.getLogger(DeliveryHandler.class);

    // Failure reason codes for cycles_webhook_delivery_failed_total
    static final String REASON_EVENT_NOT_FOUND = "event_not_found";
    static final String REASON_SUBSCRIPTION_NOT_FOUND = "subscription_not_found";
    static final String REASON_SUBSCRIPTION_CORRUPT = "subscription_corrupt";
    static final String REASON_SUBSCRIPTION_INACTIVE = "subscription_inactive";
    static final String REASON_HTTP_4XX = "http_4xx";
    static final String REASON_HTTP_5XX = "http_5xx";
    static final String REASON_TRANSPORT_ERROR = "transport_error";
    static final String REASON_CONSECUTIVE_FAILURES = "consecutive_failures";
    static final String REASON_SSRF_BLOCKED = "ssrf_blocked";
    static final String REASON_MISSING_SIGNING_SECRET = "missing_signing_secret";

    private final DeliveryRepository deliveryRepository;
    private final EventRepository eventRepository;
    private final SubscriptionRepository subscriptionRepository;
    private final DeliveryQueueRepository queueRepository;
    private final Transport transport;
    private final CyclesMetrics metrics;
    private final EventPayloadValidator validator;
    private final WebhookUrlGuard urlGuard;
    private final long maxDeliveryAgeMs;

    public DeliveryHandler(DeliveryRepository deliveryRepository, EventRepository eventRepository,
                           SubscriptionRepository subscriptionRepository, DeliveryQueueRepository queueRepository,
                           Transport transport,
                           CyclesMetrics metrics,
                           EventPayloadValidator validator,
                           WebhookUrlGuard urlGuard,
                           @Value("${dispatch.max-delivery-age-ms:86400000}") long maxDeliveryAgeMs) {
        this.deliveryRepository = deliveryRepository;
        this.eventRepository = eventRepository;
        this.subscriptionRepository = subscriptionRepository;
        this.queueRepository = queueRepository;
        this.transport = transport;
        this.metrics = metrics;
        this.validator = validator;
        this.urlGuard = urlGuard;
        if (maxDeliveryAgeMs <= 0) {
            throw new IllegalArgumentException("dispatch max delivery age must be positive");
        }
        this.maxDeliveryAgeMs = maxDeliveryAgeMs;
    }

    /** Source events are immutable. Reload at dispatch for validation and current policy checks. */
    public String routingTenant(ClaimedDelivery claim) {
        Delivery delivery = deliveryRepository.findById(claim.deliveryId());
        if (delivery == null || delivery.getRetryCommit() != null
                || delivery.getStatus() == DeliveryStatus.SUCCESS || delivery.getStatus() == DeliveryStatus.FAILED) return null;
        Event event = eventRepository.findById(delivery.getEventId());
        return event == null ? null : event.getTenantId();
    }

    public TenantPosition handle(ClaimedDelivery claim) {
        java.util.Objects.requireNonNull(claim, "delivery claim is required");
        try {
            return handleOwned(claim);
        } catch (DeliveryQueueRepository.DeliveryTargetChangedException changed) {
            if (queueRepository.requeueChangedTarget(claim)) {
                LOG.info("Webhook target changed, delivery returned to admission: delivery_id={} previous_subscription_id={}",
                        safe(claim.deliveryId()), safe(claim.subscriptionId()));
            } else {
                LOG.warn("Webhook target changed, readmission rejected for stale or missing claim: delivery_id={} previous_subscription_id={}",
                        safe(claim.deliveryId()), safe(claim.subscriptionId()));
            }
            return TenantPosition.CLAIM_RESOLVED;
        }
    }

    private TenantPosition handleOwned(ClaimedDelivery claim) {
        String deliveryId = claim.deliveryId();
        Delivery delivery = deliveryRepository.findById(deliveryId);
        if (delivery == null) {
            LOG.warn("Webhook delivery not found: delivery_id={}", safe(deliveryId));
            return TenantPosition.RELEASE;
        }

        DeliveryStatus status = delivery.getStatus();
        if (delivery.getTerminalHealth() != null) {
            delivery.setDispatchStartedAt(delivery.getTerminalHealth().dispatchedAt());
            finishTerminal(claim, delivery, delivery.getTerminalHealth());
            return TenantPosition.RELEASE;
        }
        if (status != DeliveryStatus.PENDING && status != DeliveryStatus.RETRYING) {
            LOG.debug("Webhook delivery skipped because status is terminal or in-flight: delivery_id={} status={} event_id={} subscription_id={} trace_id={}",
                    safe(deliveryId), status, safe(delivery.getEventId()), safe(delivery.getSubscriptionId()),
                    safe(delivery.getTraceId()));
            return TenantPosition.RELEASE;
        }

        if (claim.stage() == DeliveryQueueRepository.Stage.SEND
                && !delivery.getSubscriptionId().equals(claim.subscriptionId())) {
            throw new DeliveryQueueRepository.DeliveryTargetChangedException();
        }

        var retry = delivery.getRetryCommit();
        if (retry != null) {
            delivery.setDispatchStartedAt(retry.dispatchedAt());
            return commitRetry(claim, delivery, retry);
        }

        // Skip stale deliveries (e.g., after prolonged outage)
        Instant attemptedAt = delivery.getAttemptedAt();
        Instant now = Instant.now();
        if (attemptedAt.isBefore(now.minusMillis(maxDeliveryAgeMs))) {
            long ageHours = Duration.between(attemptedAt, now).toHours();
            markFailed(claim, delivery, "Delivery expired: " + ageHours
                            + "h old (max " + (maxDeliveryAgeMs / 3600000) + "h)",
                    () -> metrics.recordDeliveryStale(null)); // tenant unknown
            return TenantPosition.RELEASE;
        }

        // A crash after persisting RETRYING but before adding/acking the retry
        // queue leaves the record in processing. Recovery may requeue it before
        // its backoff expires; restore the ZSET schedule instead of sending early.
        if (status == DeliveryStatus.RETRYING && delivery.getNextRetryAt() != null
                && delivery.getNextRetryAt().isAfter(Instant.now())) {
            if (queueRepository.scheduleRetryOwned(claim, delivery.getNextRetryAt().toEpochMilli())) {
                LOG.debug("Webhook retry schedule restored without early delivery: delivery_id={} event_id={} subscription_id={} next_retry_at={} trace_id={}",
                        safe(deliveryId), safe(delivery.getEventId()), safe(delivery.getSubscriptionId()),
                        delivery.getNextRetryAt(), safe(delivery.getTraceId()));
            }
            return delivery.getResponseStatus() != null && delivery.getResponseStatus() > 0
                    ? TenantPosition.RELEASE : TenantPosition.RETAIN;
        }

        Event event = eventRepository.findById(delivery.getEventId());
        if (event == null) {
            LOG.warn("Webhook delivery cannot load event: delivery_id={} event_id={} event_type={} subscription_id={} trace_id={}",
                    safe(delivery.getDeliveryId()), safe(delivery.getEventId()), safe(delivery.getEventType()),
                    safe(delivery.getSubscriptionId()), safe(delivery.getTraceId()));
            markFailed(claim, delivery, "Event not found: " + delivery.getEventId(),
                    () -> metrics.recordDeliveryFailure(
                            null, delivery.getEventType(), REASON_EVENT_NOT_FOUND, 0));
            return TenantPosition.RELEASE;
        }

        if (queueRepository.waitForTenantPredecessor(claim, event.getTenantId(), delivery)) {
            return TenantPosition.RETAIN;
        }

        // Persist correlation on every terminal path that has an authoritative
        // source event, including config/security failures before transport.
        if (!TraceContext.isValidTraceId(delivery.getTraceId()) && TraceContext.isValidTraceId(event.getTraceId())) {
            delivery.setTraceId(event.getTraceId());
        }

        // Non-fatal shape check (warn + metric, never blocks delivery)
        validator.validate(event);

        Subscription sub;
        try {
            sub = subscriptionRepository.findById(delivery.getSubscriptionId());
        } catch (SubscriptionRepository.CorruptSubscriptionException corrupt) {
            // The delivery row is valid; only its subscription is unreadable. Fail it like a
            // missing subscription instead of quarantining a healthy delivery record.
            LOG.warn("Webhook delivery cannot parse subscription: delivery_id={} event_id={} event_type={} subscription_id={} tenant_id={} trace_id={} error={}",
                    safe(delivery.getDeliveryId()), safe(delivery.getEventId()), safe(delivery.getEventType()),
                    safe(delivery.getSubscriptionId()), safe(event.getTenantId()), safe(effectiveTraceId(delivery, event)),
                    safe(corrupt.getMessage()));
            markFailed(claim, delivery, "Subscription record is corrupt",
                    () -> metrics.recordDeliveryFailure(null, delivery.getEventType(),
                            REASON_SUBSCRIPTION_CORRUPT, 0));
            return TenantPosition.RELEASE;
        }
        if (sub == null) {
            LOG.warn("Webhook delivery cannot load subscription: delivery_id={} event_id={} event_type={} subscription_id={} tenant_id={} trace_id={}",
                    safe(delivery.getDeliveryId()), safe(delivery.getEventId()), safe(delivery.getEventType()),
                    safe(delivery.getSubscriptionId()), safe(event.getTenantId()), safe(effectiveTraceId(delivery, event)));
            markFailed(claim, delivery, "Subscription not found",
                    () -> metrics.recordDeliveryFailure(null, delivery.getEventType(),
                            REASON_SUBSCRIPTION_NOT_FOUND, 0));
            return TenantPosition.RELEASE;
        }
        if (sub.getStatus() != WebhookStatus.ACTIVE) {
            LOG.warn("Webhook delivery skipped because subscription is inactive: delivery_id={} event_id={} event_type={} subscription_id={} tenant_id={} status={} trace_id={}",
                    safe(delivery.getDeliveryId()), safe(delivery.getEventId()), safe(delivery.getEventType()),
                    safe(sub.getSubscriptionId()), safe(sub.getTenantId()), sub.getStatus(),
                    safe(effectiveTraceId(delivery, event)));
            markFailed(claim, delivery, "Subscription not active: " + sub.getStatus(),
                    () -> metrics.recordDeliveryFailure(sub.getTenantId(), delivery.getEventType(),
                            REASON_SUBSCRIPTION_INACTIVE, 0));
            return TenantPosition.RELEASE;
        }

        // Recheck the current event and subscription on every attempt, including recovered sends.
        boolean missingTenant = event.getTenantId() == null || event.getTenantId().isBlank();
        if (missingTenant || WebhookOwnershipBoundary.isBlocked(event.getEventType(), event.getCategory(),
                event.getTenantId(), sub.getTenantId())) {
            LOG.warn("Webhook delivery blocked by ownership boundary: delivery_id={} event_id={} event_type={} category={} subscription_id={} event_tenant_id={} subscription_tenant_id={} trace_id={}",
                    safe(delivery.getDeliveryId()), safe(delivery.getEventId()), safe(event.getEventType()),
                    safe(event.getCategory()), safe(sub.getSubscriptionId()), safe(event.getTenantId()),
                    safe(sub.getTenantId()), safe(effectiveTraceId(delivery, event)));
            markFailed(claim, delivery, "Delivery blocked by webhook ownership boundary: "
                            + (missingTenant ? "source event is missing tenant_id"
                            : "event is ineligible for the subscription owner"),
                    () -> metrics.recordDeliveryBoundarySkipped(sub.getTenantId(),
                            event.getEventType(), event.getCategory()));
            return TenantPosition.RELEASE;
        }

        if (!TraceContext.isValidTraceId(delivery.getTraceId())) {
            String saved = deliveryRepository.bindTrace(claim, TraceContext.newTraceId());
            if (saved == null) throw new RecoverableDeliveryException("trace_binding", "Delivery changed before trace binding");
            delivery.setTraceId(saved);
        }

        // Delivery-time SSRF guard: re-validate the target URL against the
        // CURRENT admin webhook-security config. A CONFIRMED violation is a
        // permanent fail, no retry (the target is policy-blocked, not
        // unhealthy) and no consecutive-failure increment (the endpoint was
        // never contacted, so this says nothing about its health — and a
        // config tightening must not auto-disable subscriptions as a side
        // effect). An INDETERMINATE config (Redis read/parse failure inside
        // the guard) defers the claim until the policy can be checked again.
        List<InetAddress> approved = new ArrayList<>();
        String violation;
        try {
            violation = urlGuard.check(sub.getUrl(), approved);
        } catch (WebhookUrlGuard.HostResolutionException unresolved) {
            recordAttempt(delivery, sub);
            return handleFailure(claim, delivery, sub, event,
                    TransportResult.builder().latencyMs(-1).errorMessage(unresolved.getMessage()).build());
        } catch (RuntimeException configIndeterminate) {
            metrics.recordSecurityConfigIndeterminate();
            LOG.warn("Webhook security config indeterminate; leaving delivery for retry: delivery_id={} event_id={} subscription_id={} tenant_id={} trace_id={}",
                    safe(delivery.getDeliveryId()), safe(delivery.getEventId()),
                    safe(sub.getSubscriptionId()), safe(sub.getTenantId()),
                    safe(effectiveTraceId(delivery, event)));
            throw configIndeterminate;
        }
        if (violation != null) {
            LOG.warn("Webhook delivery blocked by security policy: delivery_id={} event_id={} event_type={} subscription_id={} tenant_id={} reason={} trace_id={}",
                    safe(delivery.getDeliveryId()), safe(delivery.getEventId()), safe(delivery.getEventType()),
                    safe(sub.getSubscriptionId()), safe(sub.getTenantId()), safe(violation),
                    safe(effectiveTraceId(delivery, event)));
            markFailed(claim, delivery,
                    "Delivery blocked by webhook security policy: " + violation,
                    () -> metrics.recordDeliveryFailure(sub.getTenantId(), delivery.getEventType(),
                            REASON_SSRF_BLOCKED, 0));
            return TenantPosition.RELEASE;
        }

        String secret = subscriptionRepository.getSigningSecret(delivery.getSubscriptionId());
        if (secret == null || secret.isBlank()) {
            metrics.recordDeliveryFailure(sub.getTenantId(), delivery.getEventType(),
                    REASON_MISSING_SIGNING_SECRET, 0);
            LOG.warn("Webhook delivery deferred because signing secret is not yet available: delivery_id={} event_id={} subscription_id={} tenant_id={} trace_id={}",
                    safe(delivery.getDeliveryId()), safe(delivery.getEventId()),
                    safe(sub.getSubscriptionId()), safe(sub.getTenantId()),
                    safe(effectiveTraceId(delivery, event)));
            throw new RecoverableDeliveryException(
                    "missing_signing_secret", "Webhook signing secret is not yet available");
        }

        recordAttempt(delivery, sub);
        delivery.setDispatchStartedAt(Instant.now());
        TransportResult result = transport.deliver(event, sub, secret, delivery, approved);

        try {
            if (result.isSuccess()) {
                handleSuccess(claim, delivery, sub, result);
                return TenantPosition.RELEASE;
            }
            return handleFailure(claim, delivery, sub, event, result);
        } catch (DeliveryQueueRepository.DeliveryTargetChangedException changed) {
            metrics.recordRetargetedResult(sub.getTenantId(), delivery.getEventType(), result.getStatusCode());
            throw changed;
        }
    }

    private void recordAttempt(Delivery delivery, Subscription sub) {
        delivery.setAttempts(delivery.getAttempts() != null ? delivery.getAttempts() + 1 : 1);
        metrics.recordDeliveryAttempt(sub.getTenantId(), delivery.getEventType());
    }

    private void handleSuccess(ClaimedDelivery claim, Delivery delivery, Subscription sub,
                               TransportResult result) {
        Instant now = Instant.now();
        delivery.setStatus(DeliveryStatus.SUCCESS);
        delivery.setResponseStatus(result.getStatusCode());
        delivery.setResponseTimeMs(result.getLatencyMs());
        delivery.setCompletedAt(now);
        delivery.setErrorMessage(null);
        delivery.setNextRetryAt(null);
        finishTerminal(claim, delivery, new Delivery.TerminalHealth(sub.getSubscriptionId(), sub.getTenantId(),
                delivery.getDispatchStartedAt(), 0, null, null, false));
    }

    /** A saved terminal response resumes here without loading the source event or sending HTTP. */
    private void finishTerminal(ClaimedDelivery claim, Delivery delivery, Delivery.TerminalHealth health) {
        String subscriptionId = health.subscriptionId();
        boolean success = delivery.getStatus() == DeliveryStatus.SUCCESS;
        TerminalFailureUpdate failure = null;
        boolean applied;
        try {
            if (success) {
                applied = subscriptionRepository.finalizeDeliverySuccess(subscriptionId, claim, delivery,
                        delivery.getCompletedAt()).applied();
            } else {
                failure = subscriptionRepository.finalizeDeliveryFailure(subscriptionId, claim, delivery,
                        delivery.getCompletedAt(), health.disableAfter(), health.disabled(), health.failed(),
                        health.dispatchedAt() != null);
                applied = failure.applied();
            }
        } catch (DeliveryQueueRepository.DeliveryTargetChangedException changed) {
            throw changed;
        } catch (IllegalArgumentException invalid) {
            // Deterministic: replaying the same inputs fails again. Keep the response so the
            // webhook is never resent, then quarantine instead of deferring forever.
            var quarantine = new DeliveryRepository.CorruptDeliveryRecordException(delivery.getDeliveryId(),
                    "terminal result cannot be finalized: " + invalid.getMessage(), invalid);
            checkpointBeforeRethrow(quarantine, () -> {
                if (delivery.getTerminalHealth() == null) deliveryRepository.checkpointTerminal(delivery, claim, health);
            });
            throw quarantine;
        } catch (RuntimeException unavailable) {
            // The delivery and receipt share the original TTL and generation/target fence. A retry
            // sees a terminal state even if subscription parsing or optimistic locking keeps failing.
            checkpointBeforeRethrow(unavailable, () -> {
                if (delivery.getTerminalHealth() == null) deliveryRepository.checkpointTerminal(delivery, claim, health);
            });
            throw unavailable;
        }
        if (!applied) {
            if (delivery.getTerminalHealth() != null) {
                throw new RecoverableDeliveryException("checkpoint_changed", "Refresh the terminal delivery checkpoint");
            }
            LOG.warn("Webhook terminal result discarded after ownership or state change: delivery_id={}", safe(delivery.getDeliveryId()));
            return;
        }
        int code = delivery.getResponseStatus() == null ? 0 : delivery.getResponseStatus();
        int latency = delivery.getResponseTimeMs() == null ? -1 : delivery.getResponseTimeMs();
        if (success) {
            metrics.recordDeliverySuccess(health.tenantId(), delivery.getEventType(), code, latency);
            LOG.info("Webhook delivery succeeded: delivery_id={} event_id={} event_type={} subscription_id={} tenant_id={} status={} latency_ms={} attempts={} trace_id={}",
                    safe(delivery.getDeliveryId()), safe(delivery.getEventId()), safe(delivery.getEventType()),
                    safe(subscriptionId), safe(health.tenantId()), code, latency, delivery.getAttempts(), safe(delivery.getTraceId()));
            return;
        }
        metrics.recordDeliveryFailure(health.tenantId(), delivery.getEventType(), failureReason(code), latency);
        if (failure.disabledNow()) {
            if (failure.previousStatus() != null) {
                health.disabled().event().getData().put("previous_status", failure.previousStatus().name());
            }
            metrics.recordSubscriptionAutoDisabled(health.tenantId(), REASON_CONSECUTIVE_FAILURES);
            LOG.warn("Webhook subscription auto-disabled: subscription_id={} tenant_id={} failures={} disable_after={} delivery_id={} event_id={} trace_id={}",
                    safe(subscriptionId), safe(health.tenantId()), failure.consecutiveFailures(), health.disableAfter(),
                    safe(delivery.getDeliveryId()), safe(delivery.getEventId()), safe(delivery.getTraceId()));
            publishOutboxed(health.disabled());
        }
        logPermanentFailure(delivery, delivery.getErrorMessage());
        if (!health.failureStaged()) publishOutboxed(health.failed());
    }

    private TenantPosition handleFailure(ClaimedDelivery claim, Delivery delivery, Subscription sub,
                               Event event, TransportResult result) {
        RetryPolicy policy = sub.getRetryPolicy() != null ? sub.getRetryPolicy() : RetryPolicy.builder().build();
        int maxRetries = policy.getMaxRetries() != null ? policy.getMaxRetries() : 5;

        if (delivery.getAttempts() > maxRetries) {
            String requestId = event.getRequestId();
            Instant failedAt = Instant.now();
            delivery.setResponseStatus(result.getStatusCode() > 0 ? result.getStatusCode() : null);
            delivery.setResponseTimeMs(result.getLatencyMs() >= 0 ? result.getLatencyMs() : null);
            delivery.setStatus(DeliveryStatus.FAILED);
            delivery.setErrorMessage(result.getErrorMessage());
            delivery.setCompletedAt(failedAt);
            delivery.setNextRetryAt(null);
            DispatcherEventTask failureTask = buildDeliveryFailedTask(sub, delivery, result, requestId);
            DispatcherEventTask disableTask = buildWebhookDisabledTask(sub, delivery, requestId);
            int defaultDisableAfter = sub.getDisableAfterFailures() != null ? sub.getDisableAfterFailures() : 10;
            finishTerminal(claim, delivery, new Delivery.TerminalHealth(sub.getSubscriptionId(), sub.getTenantId(),
                    result.wasDispatched() ? delivery.getDispatchStartedAt() : null, defaultDisableAfter, disableTask, failureTask, false));
            return TenantPosition.RELEASE;
        }

        // Schedule retry with exponential backoff
        int initialDelay = policy.getInitialDelayMs() != null ? policy.getInitialDelayMs() : 1000;
        double multiplier = policy.getBackoffMultiplier() != null ? policy.getBackoffMultiplier() : 2.0;
        int maxDelay = policy.getMaxDelayMs() != null ? policy.getMaxDelayMs() : 60000;
        long delay = Math.min((long) (initialDelay * Math.pow(multiplier, delivery.getAttempts() - 1)), maxDelay);
        long nextRetryAt = System.currentTimeMillis() + delay;

        delivery.setStatus(DeliveryStatus.RETRYING);
        delivery.setResponseStatus(result.getStatusCode() > 0 ? result.getStatusCode() : null);
        delivery.setResponseTimeMs(result.getLatencyMs() >= 0 ? result.getLatencyMs() : null);
        delivery.setErrorMessage(result.getErrorMessage());
        delivery.setNextRetryAt(Instant.ofEpochMilli(nextRetryAt));
        return commitRetry(claim, delivery, new Delivery.RetryCommit(delivery.getSubscriptionId(), sub.getTenantId(),
                maxRetries, result.wasDispatched() ? delivery.getDispatchStartedAt() : null));
    }

    private TenantPosition commitRetry(ClaimedDelivery claim, Delivery delivery, Delivery.RetryCommit receipt) {
        try {
            if (!deliveryRepository.updateOwnedAndScheduleRetry(delivery, claim, delivery.getNextRetryAt().toEpochMilli(), receipt.dispatchedAt() != null)) {
                return TenantPosition.RELEASE;
            }
        } catch (DeliveryQueueRepository.DeliveryTargetChangedException | DeliveryRepository.CorruptDeliveryRecordException fenced) {
            throw fenced;
        } catch (RuntimeException unavailable) {
            checkpointBeforeRethrow(unavailable, () -> {
                if (delivery.getRetryCommit() == null) deliveryRepository.checkpointRetry(delivery, claim, receipt);
            });
            throw unavailable;
        }
        int statusCode = delivery.getResponseStatus() == null ? 0 : delivery.getResponseStatus();
        int latency = delivery.getResponseTimeMs() == null ? -1 : delivery.getResponseTimeMs();
        String reason = failureReason(statusCode);
        metrics.recordDeliveryFailure(receipt.tenantId(), delivery.getEventType(), reason, latency);
        metrics.recordDeliveryRetried(receipt.tenantId(), delivery.getEventType());
        LOG.info("Webhook delivery scheduled for retry: delivery_id={} event_id={} event_type={} subscription_id={} tenant_id={} status={} attempts={} max_retries={} next_retry_at={} latency_ms={} trace_id={} reason={}",
                safe(delivery.getDeliveryId()), safe(delivery.getEventId()), safe(delivery.getEventType()), safe(receipt.subscriptionId()),
                safe(receipt.tenantId()), statusCode, delivery.getAttempts(), receipt.maxRetries(), delivery.getNextRetryAt(),
                latency, safe(delivery.getTraceId()), safe(reason));
        return claim.stage() == DeliveryQueueRepository.Stage.SEND ? TenantPosition.CLAIM_RESOLVED : TenantPosition.RETAIN;
    }

    /**
     * Write a checkpoint after a failed commit. An availability failure of the checkpoint is
     * attached to the original error. A fencing signal (retargeted or corrupt row) decides how the
     * claim is resolved, so it replaces the original error, which is attached to it instead.
     */
    private static void checkpointBeforeRethrow(RuntimeException original, Runnable checkpoint) {
        try {
            checkpoint.run();
        } catch (DeliveryQueueRepository.DeliveryTargetChangedException
                 | DeliveryRepository.CorruptDeliveryRecordException fenced) {
            fenced.addSuppressed(original);
            throw fenced;
        } catch (RuntimeException checkpointFailure) {
            original.addSuppressed(checkpointFailure);
        }
    }

    private void markFailed(ClaimedDelivery claim, Delivery delivery, String errorMessage,
                            Runnable onApplied) {
        delivery.setStatus(DeliveryStatus.FAILED);
        delivery.setErrorMessage(errorMessage);
        delivery.setCompletedAt(Instant.now());
        delivery.setNextRetryAt(null);
        boolean updated = deliveryRepository.updateOwned(delivery, claim);
        if (updated) {
            logPermanentFailure(delivery, errorMessage);
            onApplied.run();
        }
    }

    private void logPermanentFailure(Delivery delivery, String errorMessage) {
        LOG.warn("Webhook delivery permanently failed: delivery_id={} event_id={} event_type={} subscription_id={} attempts={} response_status={} trace_id={} error={}",
                safe(delivery.getDeliveryId()), safe(delivery.getEventId()), safe(delivery.getEventType()),
                safe(delivery.getSubscriptionId()), delivery.getAttempts(), delivery.getResponseStatus(),
                safe(delivery.getTraceId()), safe(errorMessage));
    }

    /** Build the webhook.disabled Event staged atomically with auto-disable. */
    private DispatcherEventTask buildWebhookDisabledTask(Subscription sub, Delivery delivery,
                                                         String requestId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("subscription_id", sub.getSubscriptionId());
        String owner = sub.getTenantId() == null ? WebhookOwnershipBoundary.SYSTEM_TENANT : sub.getTenantId();
        data.put("tenant_id", owner);
        data.put("new_status", WebhookStatus.DISABLED.name());
        data.put("changed_fields", List.of());
        data.put("disable_reason", "consecutive_failures_exceeded_threshold");

        String correlationId = "webhook_auto_disable:" + sub.getSubscriptionId()
                + ":" + delivery.getDeliveryId();
        Event event = Event.builder()
                .eventType(EventType.WEBHOOK_DISABLED.getValue())
                .category(EventCategory.WEBHOOK.getValue())
                .tenantId(owner)
                .actor(Actor.builder().type(ActorType.SYSTEM.getValue()).build())
                .source("cycles-events")
                .data(data)
                .correlationId(correlationId)
                .requestId(requestId)
                .traceId(delivery.getTraceId())
                .build();
        return DispatcherEventTask.create("webhook-disabled:" + sub.getSubscriptionId()
                + ":" + delivery.getDeliveryId(), event);
    }

    /** Build the terminal meta-event staged atomically with delivery FAILED. */
    private DispatcherEventTask buildDeliveryFailedTask(Subscription sub, Delivery delivery,
                                                         TransportResult result, String requestId) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("subscription_id", sub.getSubscriptionId());
        details.put("tenant_id", sub.getTenantId() == null ? WebhookOwnershipBoundary.SYSTEM_TENANT : sub.getTenantId());
        details.put("delivery_id", delivery.getDeliveryId());
        details.put("event_id", delivery.getEventId());
        if (delivery.getEventType() != null) {
            details.put("event_type", delivery.getEventType());
        }
        details.put("attempts", delivery.getAttempts());
        if (result.getStatusCode() > 0) {
            details.put("last_response_status", result.getStatusCode());
        }
        if (result.getErrorMessage() != null) {
            details.put("error", result.getErrorMessage());
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("component", "webhook_dispatcher");
        data.put("message", "Webhook delivery failed after " + delivery.getAttempts()
                + " attempts: subscription " + sub.getSubscriptionId());
        data.put("severity", "warning");
        data.put("details", details);

        Event event = Event.builder()
                .eventType(EventType.SYSTEM_WEBHOOK_DELIVERY_FAILED.getValue())
                .category(EventCategory.SYSTEM.getValue())
                .tenantId("__system__")
                .actor(Actor.builder().type(ActorType.SYSTEM.getValue()).build())
                .source("cycles-events")
                .data(data)
                .correlationId("webhook_delivery_failed:" + sub.getSubscriptionId()
                        + ":" + delivery.getDeliveryId())
                .requestId(requestId)
                .traceId(delivery.getTraceId())
                .build();
        return DispatcherEventTask.create("delivery-failed:" + sub.getSubscriptionId()
                + ":" + delivery.getDeliveryId(), event);
    }

    /** Best-effort inline publish; the atomic outbox remains on any failure. */
    private void publishOutboxed(DispatcherEventTask task) {
        try {
            eventRepository.save(task.event());
            if (eventRepository.ackDispatcherEvent(task.taskId())) {
                metrics.recordDispatcherEventPublished(task.event().getEventType());
            }
        } catch (Exception e) {
            metrics.recordDispatcherEventDeferred(task.event().getEventType(), "inline_publish_failure");
            LOG.warn("Dispatcher Event inline publish failed; durable outbox will retry: task_id={} event_id={} event_type={} correlation_id={} trace_id={}",
                    safe(task.taskId()), safe(task.event().getEventId()), safe(task.event().getEventType()),
                    safe(task.event().getCorrelationId()), safe(task.event().getTraceId()), e);
        }
    }

    private static String effectiveTraceId(Delivery delivery, Event event) {
        if (delivery.getTraceId() != null) {
            return delivery.getTraceId();
        }
        return event.getTraceId();
    }

    private static String failureReason(int statusCode) {
        if (statusCode >= 400 && statusCode < 500) return REASON_HTTP_4XX;
        if (statusCode >= 500 && statusCode < 600) return REASON_HTTP_5XX;
        return REASON_TRANSPORT_ERROR;
    }

    /** A pre-send dependency is unavailable. The dispatcher defers this claim for retry. */
    public static final class RecoverableDeliveryException extends IllegalStateException {
        private final String reason;

        RecoverableDeliveryException(String reason, String message) {
            super(message);
            this.reason = reason;
        }

        public String reason() {
            return reason;
        }
    }
}
