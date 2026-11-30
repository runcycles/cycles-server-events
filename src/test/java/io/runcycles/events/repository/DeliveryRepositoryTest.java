package io.runcycles.events.repository;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.runcycles.events.model.Delivery;
import io.runcycles.events.model.DeliveryStatus;
import io.runcycles.events.repository.DeliveryQueueRepository.ClaimedDelivery;
import io.runcycles.events.repository.DeliveryRepository.CorruptDeliveryRecordException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.exceptions.JedisAccessControlException;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DeliveryRepositoryTest {

    @Mock
    private JedisPool jedisPool;
    @Mock
    private Jedis jedis;

    private ObjectMapper objectMapper;
    private DeliveryRepository repository;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        objectMapper.registerModule(new JavaTimeModule());
        objectMapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        lenient().when(jedisPool.getResource()).thenReturn(jedis);
        repository = new DeliveryRepository(jedisPool, objectMapper);
    }

    @Test
    void findById_found() throws Exception {
        Delivery delivery = Delivery.builder()
                .deliveryId("del-1")
                .subscriptionId("sub-1")
                .eventId("evt-1")
                .status(DeliveryStatus.PENDING)
                .attemptedAt(Instant.now())
                .attempts(0)
                .build();
        String json = objectMapper.writeValueAsString(delivery);
        when(jedis.get("delivery:del-1")).thenReturn(json);

        Delivery result = repository.findById("del-1");

        assertThat(result).isNotNull();
        assertThat(result.getDeliveryId()).isEqualTo("del-1");
        assertThat(result.getSubscriptionId()).isEqualTo("sub-1");
        assertThat(result.getStatus()).isEqualTo(DeliveryStatus.PENDING);
    }

    @Test
    void emptyAndMissingWireIdentifiersAreCorrupt() throws Exception {
        for (String field : java.util.List.of("delivery_id", "event_id", "subscription_id")) {
            for (String value : java.util.Arrays.asList(null, " ")) {
                var row = objectMapper.createObjectNode();
                row.put("delivery_id", "del").put("event_id", "evt").put("subscription_id", "sub")
                        .put("status", "PENDING").put("attempted_at", Instant.EPOCH.toString());
                row.put(field, value);
                when(jedis.get("delivery:del")).thenReturn(row.toString());
                assertThatThrownBy(() -> repository.findById("del"))
                        .isInstanceOf(CorruptDeliveryRecordException.class).hasMessageContaining("identity");
            }
        }
    }

    @Test
    void numericSubscriptionIdCannotBypassTheSendReservation() {
        when(jedis.get("delivery:del")).thenReturn("""
                {"delivery_id":"del","event_id":"evt","subscription_id":123,
                 "status":"PENDING","attempted_at":"2026-01-01T00:00:00Z"}
                """);
        assertThatThrownBy(() -> repository.findById("del"))
                .isInstanceOf(CorruptDeliveryRecordException.class).hasMessageContaining("identity");
    }

    @Test
    void numericStatusCannotBeInterpretedAsAnEnumOrdinal() {
        when(jedis.get("delivery:del")).thenReturn("""
                {"delivery_id":"del","event_id":"evt","subscription_id":"sub",
                 "status":0,"attempted_at":"2026-01-01T00:00:00Z"}
                """);
        assertThatThrownBy(() -> repository.findById("del"))
                .isInstanceOf(CorruptDeliveryRecordException.class).hasMessageContaining("JSON");
    }

    @Test
    void wrongRedisTypeIsQuarantinedAndOtherRedisErrorsRemainRetryable() {
        var wrongType = new redis.clients.jedis.exceptions.JedisDataException("WRONGTYPE key holds a list");
        var unavailable = new redis.clients.jedis.exceptions.JedisDataException("LOADING dataset");
        when(jedis.get("delivery:bad")).thenThrow(wrongType, unavailable);
        assertThatThrownBy(() -> repository.findById("bad"))
                .isInstanceOf(DeliveryRepository.CorruptDeliveryRecordException.class);
        assertThatThrownBy(() -> repository.findById("bad")).isSameAs(unavailable);
    }

    @Test
    void findById_notFound() {
        when(jedis.get("delivery:del-missing")).thenReturn(null);

        Delivery result = repository.findById("del-missing");

        assertThat(result).isNull();
    }

    @Test
    void findById_deserializationError() {
        when(jedis.get("delivery:del-bad")).thenReturn("not-valid-json{{{");

        assertThatThrownBy(() -> repository.findById("del-bad"))
                .isInstanceOfSatisfying(CorruptDeliveryRecordException.class,
                        exception -> {
                            assertThat(exception).hasMessage("stored delivery JSON is invalid");
                            assertThat(exception.deliveryId()).isEqualTo("del-bad");
                        });
    }

    @Test
    void corruptTimestampsAndTrailingJsonAreQuarantinedAtReadTime() throws Exception {
        var row = Delivery.builder().deliveryId("bad").subscriptionId("sub").eventId("evt")
                .status(DeliveryStatus.PENDING).build();
        String missingTime = objectMapper.writeValueAsString(row);
        row.setAttemptedAt(Instant.EPOCH);
        String trailing = objectMapper.writeValueAsString(row) + " {}";
        row.setNextRetryAt(Instant.MAX);
        when(jedis.get("delivery:bad")).thenReturn(missingTime, trailing, objectMapper.writeValueAsString(row));
        for (String diagnostic : java.util.List.of("attempted_at", "JSON", "next_retry_at")) {
            assertThatThrownBy(() -> repository.findById("bad"))
                    .isInstanceOf(CorruptDeliveryRecordException.class).hasMessageContaining(diagnostic);
        }
    }

    @Test
    void jsonNullIsACorruptDelivery() {
        when(jedis.get("delivery:null-record")).thenReturn("null");
        assertThatThrownBy(() -> repository.findById("null-record"))
                .isInstanceOf(CorruptDeliveryRecordException.class);
    }

    @Test
    void findByIdRejectsMissingOrMismatchedRequiredIdentity() {
        when(jedis.get("delivery:del-bad"))
                .thenReturn("{\"delivery_id\":\"other\",\"event_id\":\"evt-1\","
                        + "\"subscription_id\":\"sub-1\",\"status\":\"PENDING\"}",
                        "{\"delivery_id\":\"del-bad\",\"event_id\":\"evt-1\","
                                + "\"subscription_id\":\"sub-1\"}");

        assertThatThrownBy(() -> repository.findById("del-bad"))
                .isInstanceOf(CorruptDeliveryRecordException.class)
                .hasMessage("stored delivery identity or status is invalid")
                .hasNoCause();
        assertThatThrownBy(() -> repository.findById("del-bad"))
                .isInstanceOf(CorruptDeliveryRecordException.class)
                .hasMessage("stored delivery identity or status is invalid");
    }

    @Test
    void updateOwned_existingKeyPreservesTtlAtomically() throws Exception {
        Delivery delivery = Delivery.builder()
                .deliveryId("del-1")
                .status(DeliveryStatus.FAILED)
                .completedAt(Instant.now())
                .build();
        ClaimedDelivery claim = new ClaimedDelivery("del-1", "token");
        when(jedis.eval(anyString(), eq(java.util.List.of("delivery:del-1",
                "dispatch:processing:claim_owner")), anyList())).thenReturn(1L);

        assertThat(repository.updateOwned(delivery, claim)).isTrue();

        verify(jedis).eval(anyString(), eq(java.util.List.of("delivery:del-1",
                "dispatch:processing:claim_owner")), anyList());
    }

    @Test
    void updateOwned_rejectsSupersededMissingOrTerminalState() throws Exception {
        Delivery delivery = Delivery.builder()
                .deliveryId("del-1")
                .status(DeliveryStatus.FAILED)
                .completedAt(Instant.now())
                .build();
        ClaimedDelivery claim = new ClaimedDelivery("del-1", "token");
        when(jedis.eval(anyString(), anyList(), anyList())).thenReturn(-1L, -2L, -3L);

        assertThat(repository.updateOwned(delivery, claim)).isFalse();
        assertThat(repository.updateOwned(delivery, claim)).isFalse();
        assertThat(repository.updateOwned(delivery, claim)).isFalse();
        when(jedis.eval(anyString(), anyList(), anyList())).thenReturn(-4L);
        assertThatThrownBy(() -> repository.updateOwned(delivery, claim))
                .isInstanceOf(CorruptDeliveryRecordException.class)
                .hasMessage("stored delivery status is invalid")
                .hasNoCause();
        verify(jedis, never()).set(anyString(), anyString());
    }

    @Test
    void staleTargetRejectsDirectFailureAndRetryWithoutTreatingThemAsCompleted() {
        var row = Delivery.builder().deliveryId("moving").subscriptionId("old").status(DeliveryStatus.FAILED).build();
        var claim = new ClaimedDelivery("moving", "token", DeliveryQueueRepository.Stage.SEND, "old");
        when(jedis.eval(anyString(), anyList(), anyList())).thenReturn(-6L);
        assertThatThrownBy(() -> repository.updateOwned(row, claim))
                .isInstanceOf(DeliveryQueueRepository.DeliveryTargetChangedException.class);
        row.setStatus(DeliveryStatus.RETRYING);
        assertThatThrownBy(() -> repository.updateOwnedAndScheduleRetry(row, claim, 100, false))
                .isInstanceOf(DeliveryQueueRepository.DeliveryTargetChangedException.class);
        for (String missing : java.util.Arrays.asList(null, " ")) {
            var unbound = new ClaimedDelivery("moving", "token", DeliveryQueueRepository.Stage.SEND, missing);
            assertThatThrownBy(() -> repository.updateOwnedAndScheduleRetry(row, unbound, 100, false))
                    .isInstanceOf(DeliveryQueueRepository.DeliveryTargetChangedException.class);
        }
        verify(jedis, times(2)).eval(anyString(), anyList(), anyList());
    }

    @Test
    void updateOwned_serializationError() {
        ObjectMapper brokenMapper = mock(ObjectMapper.class);
        when(brokenMapper.readerFor(Delivery.class)).thenReturn(objectMapper.readerFor(Delivery.class));
        DeliveryRepository brokenRepo = new DeliveryRepository(jedisPool, brokenMapper);
        Delivery delivery = Delivery.builder().deliveryId("del-1")
                .status(DeliveryStatus.FAILED).build();

        try {
            when(brokenMapper.writeValueAsString(any())).thenThrow(new com.fasterxml.jackson.core.JsonProcessingException("fail") {});
        } catch (Exception e) {
            // won't happen
        }

        assertThatThrownBy(() -> brokenRepo.updateOwned(
                delivery, new ClaimedDelivery("del-1", "token")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Failed to update owned webhook delivery");
        verify(jedis, never()).eval(anyString(), anyList(), anyList());
    }

    @Test
    void updateOwnedRejectsInvalidOrMismatchedInputs() {
        Delivery delivery = Delivery.builder().deliveryId("del-1")
                .status(DeliveryStatus.FAILED).build();
        assertThatThrownBy(() -> repository.updateOwned(null,
                new ClaimedDelivery("del-1", "token")))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> repository.updateOwned(delivery, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> repository.updateOwned(delivery,
                new ClaimedDelivery("different", "token")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repository.updateOwned(
                Delivery.builder().build(), new ClaimedDelivery("del-1", "token")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repository.updateOwned(
                Delivery.builder().deliveryId(" ").build(),
                new ClaimedDelivery("del-1", "token")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repository.updateOwned(
                Delivery.builder().deliveryId("del-1").status(DeliveryStatus.SUCCESS).build(),
                new ClaimedDelivery("del-1", "token")))
                .isInstanceOf(IllegalArgumentException.class);
        verify(jedis, never()).eval(anyString(), anyList(), anyList());
    }

    @Test
    void updateOwnedAndScheduleRetryIsOneFencedRedisTransition() throws Exception {
        Delivery delivery = Delivery.builder().deliveryId("del-1")
                .status(DeliveryStatus.RETRYING).build();
        ClaimedDelivery claim = new ClaimedDelivery("del-1", "token");
        when(jedis.eval(anyString(), anyList(), anyList())).thenReturn(1L);

        assertThat(repository.updateOwnedAndScheduleRetry(delivery, claim, 1234L)).isTrue();

        verify(jedis).eval(anyString(), eq(java.util.List.of("delivery:del-1",
                        "dispatch:processing:claim_owner", "dispatch:retry", "dispatch:ordering:members", "dispatch:pending", "dispatch:processing",
                        "dispatch:processing:claimed_at", "dispatch:send:members", "dispatch:send:ready", "dispatch:sending:subscriptions", "delivery:del-1")),
                eq(java.util.List.of(objectMapper.writeValueAsString(delivery),
                        "del-1", "token", "1234", "unsent", "ADMISSION", "skip", "", "", "", "")));
        assertThatThrownBy(() -> repository.updateOwnedAndScheduleRetry(delivery, claim, -1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repository.updateOwnedAndScheduleRetry(
                Delivery.builder().deliveryId("del-1").status(DeliveryStatus.FAILED).build(),
                claim, 1L)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void retryWithAnExistingHttpResponseReleasesItsTenant() throws Exception {
        var claim = new ClaimedDelivery("del", "owner");
        var row = Delivery.builder().deliveryId("del").status(DeliveryStatus.RETRYING).responseStatus(503).build();
        when(jedis.eval(anyString(), anyList(),
                eq(java.util.List.of(objectMapper.writeValueAsString(row), "del", "owner", "1234", "sent", "ADMISSION", "skip", "", "", "", ""))))
                .thenReturn(1L);
        assertThat(repository.updateOwnedAndScheduleRetry(row, claim, 1234)).isTrue();
        assertThatThrownBy(() -> repository.updateOwnedAndScheduleRetry(null, claim, 1234))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void dispatchedRetryRecomputesTimestampAgainstConcurrentSubscriptionEdits() throws Exception {
        var row = Delivery.builder().deliveryId("del").subscriptionId("shared").status(DeliveryStatus.RETRYING).build();
        String adminEdit = "{\"status\":\"PAUSED\",\"last_triggered_at\":\"" + Instant.now().plusSeconds(30) + "\"}";
        when(jedis.get("webhook:shared")).thenReturn(null, adminEdit);
        when(jedis.eval(anyString(), anyList(), anyList())).thenReturn(-5L, 1L);
        assertThat(repository.updateOwnedAndScheduleRetry(row, new ClaimedDelivery("del", "owner"), 100, true)).isTrue();
        verify(jedis).eval(anyString(), anyList(), eq(java.util.List.of(objectMapper.writeValueAsString(row),
                "del", "owner", "100", "sent", "ADMISSION", "present", adminEdit, adminEdit, "", "")));
    }

    @Test
    void twoSnapshotConflictsCommitOnlyTheRetryWithoutOpeningAnotherSnapshot() {
        var row = Delivery.builder().deliveryId("del").subscriptionId("sub").status(DeliveryStatus.RETRYING).build();
        var claim = new ClaimedDelivery("del", "owner", DeliveryQueueRepository.Stage.SEND, "sub");
        when(jedis.get("webhook:sub")).thenReturn("{}");
        when(jedis.eval(anyString(), anyList(), anyList())).thenReturn(-5L, -5L, 2L);

        assertThat(repository.updateOwnedAndScheduleRetry(row, claim, 100, true)).isTrue();
        verify(jedis, times(2)).get("webhook:sub");
        verify(jedis).eval(anyString(), argThat((java.util.List<String> keys) -> keys.getLast().equals("delivery:del")),
                argThat((java.util.List<String> args) -> args.get(6).equals("omit") && args.getLast().equals("sub")));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"NOPERM No permissions to access a key",
            "NOPERM this user has no permissions to access one of the keys used as arguments"})
    void keyPermissionFallbackPropagatesARejectionOfTheRequiredDeliveryKeys(String message) {
        var row = Delivery.builder().deliveryId("del").subscriptionId("sub").status(DeliveryStatus.RETRYING).build();
        var claim = new ClaimedDelivery("del", "owner");
        var denied = new JedisAccessControlException(message);
        when(jedis.get("webhook:sub")).thenReturn("{}");
        when(jedis.eval(anyString(), anyList(), anyList())).thenThrow(denied);

        assertThatThrownBy(() -> repository.updateOwnedAndScheduleRetry(row, claim, 100, true)).hasCause(denied);
        verify(jedis, times(2)).eval(anyString(), anyList(), anyList());
        verify(jedis).get("webhook:sub");
    }

    @Test
    void commandPermissionFailureDuringTheScriptIsNeverReplayed() {
        var row = Delivery.builder().deliveryId("del").subscriptionId("sub").status(DeliveryStatus.RETRYING).build();
        var denied = new JedisAccessControlException("NOPERM this user has no permissions to run a command");
        when(jedis.get("webhook:sub")).thenReturn("[]");
        when(jedis.eval(anyString(), anyList(), anyList())).thenThrow(denied);

        assertThatThrownBy(() -> repository.updateOwnedAndScheduleRetry(row, new ClaimedDelivery("del", "owner"), 100, true))
                .hasCause(denied);
        verify(jedis).eval(anyString(), anyList(), anyList());
    }

    @Test
    void failedSnapshotReadStillChecksTheDeliveryTargetOnTheWriteConnection() {
        var row = Delivery.builder().deliveryId("del").subscriptionId("old").status(DeliveryStatus.RETRYING).build();
        var claim = new ClaimedDelivery("del", "owner", DeliveryQueueRepository.Stage.SEND, "old");
        var readConnection = mock(Jedis.class);
        when(jedisPool.getResource()).thenReturn(readConnection, jedis);
        when(readConnection.get("webhook:old"))
                .thenThrow(new redis.clients.jedis.exceptions.JedisConnectionException("read lost"));
        when(jedis.eval(anyString(), anyList(), anyList())).thenReturn(-6L);
        assertThatThrownBy(() -> repository.updateOwnedAndScheduleRetry(row, claim, 100, true))
                .isInstanceOf(DeliveryQueueRepository.DeliveryTargetChangedException.class);
        verify(readConnection).close();
        verify(jedis).eval(anyString(), anyList(), argThat((java.util.List<String> args) ->
                args.get(6).equals("omit") && args.getLast().equals("old")));
    }

    @Test
    void traceBindingRequiresAnUnchangedOwnedRowAndKeepsAnExistingValidTrace() {
        var claim = new ClaimedDelivery("del", "owner", DeliveryQueueRepository.Stage.SEND, "sub");
        String original = "a".repeat(32);
        String candidate = "b".repeat(32);
        when(jedis.get("delivery:del")).thenReturn(null, "{bad", "{\"trace_id\":\"" + original + "\"}");
        assertThat(repository.bindTrace(claim, candidate)).isNull();
        assertThatThrownBy(() -> repository.bindTrace(claim, candidate)).isInstanceOf(CorruptDeliveryRecordException.class);
        when(jedis.eval(anyString(), anyList(), anyList())).thenReturn(1L, 0L, -6L, -4L);
        assertThat(repository.bindTrace(claim, candidate)).isEqualTo(original);
        assertThat(repository.bindTrace(claim, candidate)).isNull();
        assertThatThrownBy(() -> repository.bindTrace(claim, candidate))
                .isInstanceOf(DeliveryQueueRepository.DeliveryTargetChangedException.class);
        assertThatThrownBy(() -> repository.bindTrace(claim, candidate))
                .isInstanceOf(CorruptDeliveryRecordException.class);
        when(jedis.get("delivery:del")).thenReturn("null", "{}");
        assertThatThrownBy(() -> repository.bindTrace(claim, candidate)).isInstanceOf(CorruptDeliveryRecordException.class);
        when(jedis.eval(anyString(), anyList(), anyList())).thenReturn(1L);
        assertThat(repository.bindTrace(claim, candidate)).isEqualTo(candidate);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "SUCCESS,current,true", "FAILED,current,true", "SUCCESS,legacy,true", "FAILED,staged,true",
            "SUCCESS,staged,false", "FAILED,missing-disable,false", "SUCCESS,extra-disable,false",
            "FAILED,changed-status,false", "FAILED,changed-outcome,false",
            // A row retargeted after the send keeps the receipt for the subscription actually contacted.
            "FAILED,changed-target,true", "SUCCESS,changed-target,true",
            "FAILED,blank-receipt-target,false", "FAILED,missing-completion,false"})
    void storedTerminalReceiptMustDescribeTheSameDelivery(DeliveryStatus status, String change, boolean valid) throws Exception {
        var event = io.runcycles.events.model.Event.builder().eventType("webhook.disabled").build();
        var task = io.runcycles.events.model.DispatcherEventTask.create("task", event);
        boolean failure = status == DeliveryStatus.FAILED;
        var receipt = new Delivery.TerminalHealth("sub", "tenant", Instant.EPOCH, 10,
                failure ? task : null, failure ? task : null, false);
        var delivery = Delivery.builder().deliveryId("del").subscriptionId("sub").eventId("evt")
                .status(status).completedAt(Instant.EPOCH).attemptedAt(Instant.EPOCH).terminalHealth(receipt).build();
        com.fasterxml.jackson.databind.node.ObjectNode row = objectMapper.valueToTree(delivery);
        var health = (com.fasterxml.jackson.databind.node.ObjectNode)row.get("_terminal_health");
        switch (change) {
            case "legacy" -> health.remove("outcome");
            case "staged" -> health.put("failureStaged", true);
            case "missing-disable" -> health.remove("disabled");
            case "extra-disable" -> health.set("disabled", objectMapper.valueToTree(task));
            case "changed-status" -> row.put("status", "SUCCESS");
            case "changed-outcome" -> health.put("outcome", "SUCCESS");
            case "changed-target" -> row.put("subscription_id", "reassigned");
            case "blank-receipt-target" -> health.put("subscriptionId", " ");
            case "missing-completion" -> row.remove("completed_at");
            default -> { }
        }
        String raw = objectMapper.writeValueAsString(row);
        when(jedis.get("delivery:del")).thenReturn(raw);
        if (valid) assertThat(repository.findById("del").getCheckpointSnapshot()).isEqualTo(raw);
        else assertThatThrownBy(() -> repository.findById("del"))
                .isInstanceOfSatisfying(CorruptDeliveryRecordException.class, ex -> assertThat(ex.snapshot()).isEqualTo(raw));
    }

    @Test
    void recoveredRetryChecksTheSnapshotAndKeepsItsOriginalTimestamp() {
        var delivery = Delivery.builder().deliveryId("del").subscriptionId("sub").status(DeliveryStatus.RETRYING)
                .nextRetryAt(Instant.ofEpochMilli(50)).attemptedAt(Instant.EPOCH).build();
        delivery.setCheckpointSnapshot("stored receipt");
        var claim = new ClaimedDelivery("del", "owner");
        when(jedis.eval(anyString(), anyList(), anyList())).thenReturn(-7L);
        assertThatThrownBy(() -> repository.updateOwnedAndScheduleRetry(delivery, claim, 50, false))
                .hasRootCauseMessage("Retry checkpoint changed during recovery");
        verify(jedis).eval(anyString(), anyList(), argThat((java.util.List<String> args) -> args.get(9).equals("stored receipt")));
    }

    @Test
    void invalidPersistedRetryCheckpointsCarryTheExactRecordForQuarantine() throws Exception {
        var delivery = Delivery.builder().deliveryId("del").subscriptionId("sub").eventId("evt")
                .status(DeliveryStatus.RETRYING).attemptedAt(Instant.EPOCH).build();
        delivery.setRetryCommit(new Delivery.RetryCommit("sub", "tenant", 1, null));
        String missingDeadline = objectMapper.writeValueAsString(delivery);
        delivery.setNextRetryAt(Instant.EPOCH.plusSeconds(1));
        delivery.setStatus(DeliveryStatus.SUCCESS);
        String wrongStatus = objectMapper.writeValueAsString(delivery);
        delivery.setStatus(DeliveryStatus.RETRYING);
        String valid = objectMapper.writeValueAsString(delivery);
        var blankTarget = (com.fasterxml.jackson.databind.node.ObjectNode)objectMapper.readTree(valid);
        ((com.fasterxml.jackson.databind.node.ObjectNode)blankTarget.get("_retry_commit")).put("subscriptionId", "");
        when(jedis.get("delivery:del")).thenReturn(missingDeadline, blankTarget.toString(), wrongStatus, valid);
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> repository.findById("del")).isInstanceOfSatisfying(CorruptDeliveryRecordException.class,
                    error -> assertThat(error.snapshot()).isNotEmpty());
        }
        assertThat(repository.findById("del").getCheckpointSnapshot()).isEqualTo(valid);
    }

    @Test
    void retryCheckpointForAPreviousTargetIsIgnoredInsteadOfQuarantined() throws Exception {
        var delivery = Delivery.builder().deliveryId("del").subscriptionId("sub").eventId("evt")
                .status(DeliveryStatus.RETRYING).attemptedAt(Instant.EPOCH)
                .nextRetryAt(Instant.EPOCH.plusSeconds(1)).build();
        delivery.setRetryCommit(new Delivery.RetryCommit("sub", "tenant", 1, null));
        var retargeted = (com.fasterxml.jackson.databind.node.ObjectNode)objectMapper.valueToTree(delivery);
        retargeted.put("subscription_id", "new");
        when(jedis.get("delivery:del")).thenReturn(retargeted.toString());

        Delivery loaded = repository.findById("del");
        assertThat(loaded.getSubscriptionId()).isEqualTo("new");
        assertThat(loaded.getRetryCommit()).isNull();
        // No receipt means no compare-and-set snapshot: the next owned write drops the stale field.
        assertThat(loaded.getCheckpointSnapshot()).isNull();
        assertThat(objectMapper.writeValueAsString(loaded)).doesNotContain("_retry_commit");
    }

    @Test
    void checkpointsAreWrittenOnlyWhileTheStoredRowHoldsThePreSendAttemptCount() {
        var claim = new ClaimedDelivery("del", "owner");
        var delivery = Delivery.builder().deliveryId("del").subscriptionId("sub").status(DeliveryStatus.RETRYING)
                .attempts(3).nextRetryAt(Instant.EPOCH).build();
        var receipt = new Delivery.RetryCommit("sub", "tenant", 5, Instant.EPOCH);
        when(jedis.eval(anyString(), anyList(), anyList())).thenReturn(-8L, 1L);

        // -8: the earlier commit already applied, so no stale receipt is written over it.
        assertThat(repository.checkpointRetry(delivery, claim, receipt)).isFalse();
        assertThat(repository.checkpointRetry(delivery, claim, receipt)).isTrue();
        verify(jedis, times(2)).eval(argThat((String script) -> script.contains("tonumber(decoded.attempts)")), anyList(),
                argThat((java.util.List<String> args) -> args.size() == 5 && args.get(3).equals("2") && args.get(4).isEmpty()));

        // A first attempt expects a stored count of zero (null attempts in the row).
        delivery.setAttempts(null);
        repository.checkpointRetry(delivery, claim, receipt);
        verify(jedis).eval(anyString(), anyList(), argThat((java.util.List<String> args) -> args.size() == 5 && args.get(3).equals("0")));
    }

    @Test
    void terminalCheckpointRequiresATerminalStatusAndSkipsOutboxAfterClaimLoss() {
        var claim = new ClaimedDelivery("del", "owner");
        var row = Delivery.builder().deliveryId("del").status(DeliveryStatus.RETRYING).build();
        var health = new Delivery.TerminalHealth("sub", "tenant", null, 0, null, null, false);
        assertThatThrownBy(() -> repository.checkpointTerminal(row, claim, health)).isInstanceOf(IllegalArgumentException.class);
        row.setStatus(DeliveryStatus.FAILED);
        when(jedis.eval(anyString(), anyList(), anyList())).thenReturn(-1L, 1L);
        assertThat(repository.checkpointTerminal(row, claim, health)).isFalse();
        row.setStatus(DeliveryStatus.SUCCESS);
        assertThat(repository.checkpointTerminal(row, claim, health)).isTrue();
        verify(jedis, times(2)).eval(anyString(), anyList(), anyList());
    }

    @Test
    void retryTransitionReportsSupersededOwnerAndWrapsSerializationFailure() throws Exception {
        Delivery delivery = Delivery.builder().deliveryId("del-1")
                .status(DeliveryStatus.RETRYING).build();
        ClaimedDelivery claim = new ClaimedDelivery("del-1", "token");
        when(jedis.eval(anyString(), anyList(), anyList())).thenReturn(-1L);
        assertThat(repository.updateOwnedAndScheduleRetry(delivery, claim, 1L)).isFalse();
        when(jedis.eval(anyString(), anyList(), anyList())).thenReturn(-4L);
        assertThatThrownBy(() -> repository.updateOwnedAndScheduleRetry(delivery, claim, 1L))
                .isInstanceOf(CorruptDeliveryRecordException.class)
                .hasMessage("stored delivery status is invalid")
                .hasNoCause();

        ObjectMapper brokenMapper = mock(ObjectMapper.class);
        when(brokenMapper.readerFor(Delivery.class)).thenReturn(objectMapper.readerFor(Delivery.class));
        DeliveryRepository brokenRepo = new DeliveryRepository(jedisPool, brokenMapper);
        when(brokenMapper.writeValueAsString(delivery)).thenThrow(
                new com.fasterxml.jackson.core.JsonProcessingException("fail") { });
        assertThatThrownBy(() -> brokenRepo.updateOwnedAndScheduleRetry(delivery, claim, 1L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Failed to persist owned webhook retry");
    }
}
