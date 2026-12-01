package io.runcycles.events.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.With;

import java.time.Instant;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class Delivery {

    @JsonProperty("delivery_id")
    private String deliveryId;

    @JsonProperty("subscription_id")
    @With
    private String subscriptionId;

    @JsonProperty("event_id")
    private String eventId;

    @JsonProperty("event_type")
    private String eventType;

    @JsonProperty("status")
    private DeliveryStatus status;

    @JsonProperty("attempted_at")
    private Instant attemptedAt;

    @JsonProperty("completed_at")
    private Instant completedAt;

    @JsonProperty("attempts")
    private Integer attempts;

    @JsonProperty("response_status")
    private Integer responseStatus;

    @JsonProperty("response_time_ms")
    private Integer responseTimeMs;

    @JsonProperty("error_message")
    private String errorMessage;

    @JsonProperty("next_retry_at")
    private Instant nextRetryAt;

    /**
     * W3C Trace Context trace-id (32 lowercase hex) captured from the
     * originating Event at dispatch time. Populated by the dispatcher
     * even when the upstream admin server hasn't yet stamped it on the
     * delivery record itself, so admin's GET /webhooks/deliveries
     * readback can JOIN with Event / AuditLogEntry on trace_id.
     * Spec: cycles-governance-admin-v0.1.25.yaml info.version 0.1.25.28.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonProperty("trace_id")
    private String traceId;

    /**
     * W3C Trace Context trace-flags byte (2 lowercase hex) to use when
     * constructing the outbound traceparent header. Preserves the inbound
     * sampling decision when the originating HTTP request carried a valid
     * traceparent; the dispatcher falls back to "01" (sampled) when this
     * field is absent or {@link #traceparentInboundValid} is not TRUE.
     * Spec: cycles-governance-admin-v0.1.25.yaml info.version 0.1.25.28.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonProperty("trace_flags")
    private String traceFlags;

    /**
     * Whether the originating HTTP request presented a valid W3C
     * traceparent. When TRUE, {@link #traceFlags} is used on the outbound
     * delivery; when FALSE or null, the dispatcher defaults trace-flags
     * to "01". Spec: cycles-governance-admin-v0.1.25.yaml info.version
     * 0.1.25.28.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonProperty("traceparent_inbound_valid")
    private Boolean traceparentInboundValid;

    @JsonIgnore
    private Instant dispatchStartedAt;

    public Instant dispatchTimeOr(Instant fallback) {
        return dispatchStartedAt == null ? fallback : dispatchStartedAt;
    }

    // Present in Redis only while a terminal response awaits subscription/outbox reconciliation.
    @JsonProperty("_terminal_health")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @With
    private TerminalHealth terminalHealth;

    // Stored only if persisting the retry schedule failed after the attempt.
    @JsonProperty("_retry_commit")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @With
    private RetryCommit retryCommit;

    public record RetryCommit(String subscriptionId, String tenantId, int maxRetries, Instant dispatchedAt) {}

    // Keep the exact stored bytes for a compare-and-set when reconciling an existing receipt.
    // Excluded from toString/equals so logs never dump the raw stored row.
    @JsonIgnore
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private String checkpointSnapshot;

    public record TerminalHealth(String subscriptionId, String tenantId, Instant dispatchedAt,
                                 int disableAfter, DispatcherEventTask disabled, DispatcherEventTask failed,
                                 boolean failureStaged, DeliveryStatus outcome) {
        public TerminalHealth {
            if (failed != null && disableAfter <= 0) disableAfter = 10;
        }

        public TerminalHealth(String subscriptionId, String tenantId, Instant dispatchedAt, int disableAfter,
                              DispatcherEventTask disabled, DispatcherEventTask failed, boolean failureStaged) {
            this(subscriptionId, tenantId, dispatchedAt, disableAfter, disabled, failed, failureStaged,
                    failed == null ? DeliveryStatus.SUCCESS : DeliveryStatus.FAILED);
        }

        /**
         * The receipt names the subscription that was actually contacted. A row
         * retargeted after the send still carries a valid receipt for that
         * subscription, so the current subscription_id is not compared here.
         */
        public boolean matches(Delivery delivery) {
            // Older receipts encode their outcome solely through the mandatory failure tasks.
            DeliveryStatus taskOutcome = failed == null ? DeliveryStatus.SUCCESS : DeliveryStatus.FAILED;
            return (outcome == null || outcome == taskOutcome) && delivery.getStatus() == taskOutcome
                    && delivery.getCompletedAt() != null && subscriptionId != null && !subscriptionId.isBlank()
                    && (failed == null) == (disabled == null) && (!failureStaged || failed != null);
        }
    }

    // Use the same string identity as the Redis subscription reservation. Other JSON
    // types leave the ID missing and are quarantined by the repository's identity check.
    @JsonSetter("subscription_id")
    private void readSubscriptionId(JsonNode value) {
        subscriptionId = value == null ? null : value.textValue();
    }
}
