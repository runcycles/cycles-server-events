package io.runcycles.events.service;

import io.runcycles.events.metrics.CyclesMetrics;
import io.runcycles.events.repository.DeliveryQueueRepository;
import io.runcycles.events.repository.DeliveryQueueRepository.ClaimedDelivery;
import io.runcycles.events.repository.DeliveryQueueRepository.NoClaim;
import io.runcycles.events.repository.DeliveryQueueRepository.TenantPosition;
import io.runcycles.events.repository.DeliveryRepository.CorruptDeliveryRecordException;
import io.runcycles.events.service.DeliveryHandler.RecoverableDeliveryException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.concurrent.atomic.AtomicLong;

import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(MockitoExtension.class)
class DispatchLoopTest {

    @Mock private DeliveryQueueRepository queueRepository;
    @Mock private DeliveryHandler deliveryHandler;
    @Mock private CyclesMetrics metrics;

    private DispatchLoop dispatchLoop;
    private final AtomicLong nanoTime = new AtomicLong(1_000L);

    @BeforeEach
    void setUp() {
        dispatchLoop = new DispatchLoop(queueRepository, deliveryHandler, metrics,
                5, 120_000L, 30, 500,
                nanoTime::get);
        lenient().when(deliveryHandler.handle(any())).thenReturn(TenantPosition.RELEASE);
        lenient().when(queueRepository.tryAcquireOrderingLock(anyString(), eq(120_000L))).thenReturn(true);
    }

    @Test
    void admissionRoutesBeforeReleasingItsLease() {
        var claim = new ClaimedDelivery("first", "owner");
        when(queueRepository.claimNext(5)).thenReturn(claim);
        when(deliveryHandler.routingTenant(claim)).thenReturn("tenant");
        when(queueRepository.enqueueForSend(claim, "tenant")).thenReturn(true);
        assertThat(dispatchLoop.processNext()).isTrue();
        var ordered = inOrder(queueRepository);
        ordered.verify(queueRepository).enqueueForSend(claim, "tenant");
        ordered.verify(queueRepository).releaseOrderingLock(anyString());
        verify(deliveryHandler, never()).handle(claim);
    }

    @Test
    void transientRoutingFailureReturnsTheOldestClaimBeforeBackingOff() {
        var first = new ClaimedDelivery("first", "owner-1");
        var retry = new ClaimedDelivery("first", "owner-2");
        when(queueRepository.claimNext(5)).thenReturn(first, retry);
        when(deliveryHandler.routingTenant(first)).thenThrow(new IllegalStateException("read unavailable"));
        when(deliveryHandler.routingTenant(retry)).thenReturn("tenant");
        when(queueRepository.enqueueForSend(retry, "tenant")).thenReturn(true);

        assertThat(dispatchLoop.processNext()).isFalse();
        var ordered = inOrder(queueRepository);
        ordered.verify(queueRepository).returnAdmissionToFront(first);
        ordered.verify(queueRepository).releaseOrderingLock(anyString());
        assertThat(dispatchLoop.processNext()).isFalse();
        verify(queueRepository).claimNext(5);
        nanoTime.addAndGet(500_000_000L);
        assertThat(dispatchLoop.processNext()).isTrue();
    }

    @Test
    void unavailableRedisDuringAdmissionReturnStillReleasesTheLeaseAndBacksOff() {
        var claim = new ClaimedDelivery("first", "owner");
        when(queueRepository.claimNext(5)).thenReturn(claim);
        var readFailure = new IllegalStateException("read");
        when(deliveryHandler.routingTenant(claim)).thenThrow(readFailure);
        var requeueFailure = new IllegalStateException("requeue");
        when(queueRepository.returnAdmissionToFront(claim)).thenThrow(requeueFailure);

        assertThat(dispatchLoop.processNext()).isFalse();
        assertThat(readFailure.getSuppressed()).containsExactly(requeueFailure);
        verify(queueRepository).releaseOrderingLock(anyString());
        assertThat(dispatchLoop.processNext()).isFalse();
        verify(queueRepository).claimNext(5);
    }

    @Test
    void corruptIngressIsQuarantinedBeforeDispatch() {
        var claim = new ClaimedDelivery("bad", "owner");
        when(queueRepository.claimNext(5)).thenReturn(claim);
        when(deliveryHandler.routingTenant(claim)).thenThrow(new CorruptDeliveryRecordException("bad", "invalid", null));
        dispatchLoop.processNext();
        verify(queueRepository).deadLetterCorruptOwned(eq(claim), anyLong(), isNull());
        verify(deliveryHandler, never()).handle(any());
    }

    @Test
    void processNext_claimsHandlesAndAcks() {
        ClaimedDelivery claim = new ClaimedDelivery("del-1", "claim-1");
        when(queueRepository.ack(claim, TenantPosition.RELEASE)).thenReturn(true);

        dispatchLoop.processClaim(claim);

        verify(deliveryHandler).handle(claim);
        verify(queueRepository).ack(claim, TenantPosition.RELEASE);
    }

    @Test
    void supersededClaimIsNotTreatedAsSuccessfullyAcknowledged() {
        ClaimedDelivery claim = new ClaimedDelivery("del-stale", "claim-stale");
        when(queueRepository.ack(claim, TenantPosition.RELEASE)).thenReturn(false);

        dispatchLoop.processClaim(claim);

        verify(deliveryHandler).handle(claim);
        verify(queueRepository).ack(claim, TenantPosition.RELEASE);
    }

    @Test
    void reportsOnlyCommittedInvalidIdQuarantines() {
        when(queueRepository.claimNext(5)).thenReturn(NoClaim.QUARANTINED, NoClaim.EMPTY);
        dispatchLoop.processNext();
        dispatchLoop.processNext();
        verify(metrics).recordDeliveryDeadLettered("invalid_delivery_id");
        verifyNoInteractions(deliveryHandler);
    }

    @Test
    void processNext_timeout_noOp() {
        when(queueRepository.claimNext(5)).thenReturn(NoClaim.EMPTY);

        dispatchLoop.processNext();

        verify(deliveryHandler, never()).handle(any(ClaimedDelivery.class));
        verify(queueRepository, never()).ack(any(), any());
    }

    @Test
    void processNext_handlerException_caughtAndNotAcked() {
        ClaimedDelivery claim = new ClaimedDelivery("del-1", "claim-1");
        doThrow(new RuntimeException("handler error")).when(deliveryHandler).handle(claim);

        assertThatThrownBy(() -> dispatchLoop.processClaim(claim)).isInstanceOf(RuntimeException.class);

        verify(queueRepository, never()).ack(any(), any());
    }

    @Test
    void corruptEventIsQuarantinedWithItsSourceId() {
        var claim = new ClaimedDelivery("del-1", "claim-1");
        doThrow(new io.runcycles.events.repository.EventRepository.CorruptEventRecordException("evt-1", null))
                .when(deliveryHandler).handle(claim);
        when(queueRepository.deadLetterCorruptOwned(eq(claim), anyLong(), eq("evt-1"))).thenReturn(true);
        dispatchLoop.processClaim(claim);
        verify(metrics).recordDeliveryDeadLettered("corrupt_event");
        verify(queueRepository, never()).ack(any(), any());
    }

    @Test
    void expectedHandlerFailureIsDurablyDeferredWithoutQuarantine() {
        ClaimedDelivery claim = new ClaimedDelivery("del-wait", "claim-wait");
        doThrow(new RecoverableDeliveryException("missing_signing_secret", "not ready"))
                .when(deliveryHandler).handle(claim);

        dispatchLoop.processClaim(claim);

        verify(queueRepository, never()).ack(any(), any());
        verify(queueRepository).deferOwned(claim);
        verify(queueRepository, never()).deadLetterCorruptOwned(any(), anyLong(), any());
        verifyNoInteractions(metrics);
    }

    @Test
    void corruptRecordIsOwnerFencedAndQuarantinedOnce() {
        ClaimedDelivery claim = new ClaimedDelivery("del-corrupt", "claim-corrupt");
        doThrow(new CorruptDeliveryRecordException(
                "del-corrupt", "stored delivery JSON is invalid", null))
                .when(deliveryHandler).handle(claim);
        when(queueRepository.deadLetterCorruptOwned(eq(claim), anyLong(), isNull())).thenReturn(true);

        dispatchLoop.processClaim(claim);

        verify(queueRepository).deadLetterCorruptOwned(eq(claim), anyLong(), isNull());
        verify(queueRepository, never()).ack(any(), any());
        verify(metrics).recordDeliveryDeadLettered("corrupt_record");
    }

    @Test
    void aRowRewrittenBeforeQuarantineIsDeferredForAnotherRead() {
        ClaimedDelivery claim = new ClaimedDelivery("del-corrupt", "claim-corrupt");
        var corrupt = mock(CorruptDeliveryRecordException.class);
        when(corrupt.snapshot()).thenReturn("{\"stale\":true}");
        doThrow(corrupt).when(deliveryHandler).handle(claim);
        when(queueRepository.quarantineOwned(eq(claim), anyLong(), isNull(), eq("{\"stale\":true}")))
                .thenReturn(DeliveryQueueRepository.QuarantineOutcome.SNAPSHOT_CHANGED);

        dispatchLoop.processClaim(claim);

        verify(queueRepository).deferOwned(claim);
        verify(metrics, never()).recordDeliveryDeadLettered(anyString());
    }

    @Test
    void anAdmissionRowRewrittenBeforeQuarantineReturnsToTheFront() {
        var claim = new ClaimedDelivery("bad", "owner");
        when(queueRepository.claimNext(5)).thenReturn(claim);
        var corrupt = mock(CorruptDeliveryRecordException.class);
        when(corrupt.snapshot()).thenReturn("raw");
        when(deliveryHandler.routingTenant(claim)).thenThrow(corrupt);
        when(queueRepository.quarantineOwned(eq(claim), anyLong(), isNull(), eq("raw")))
                .thenReturn(DeliveryQueueRepository.QuarantineOutcome.SNAPSHOT_CHANGED,
                        DeliveryQueueRepository.QuarantineOutcome.QUARANTINED);

        dispatchLoop.processNext();
        verify(queueRepository).returnAdmissionToFront(claim);

        // A snapshot quarantine that commits is counted like any other.
        dispatchLoop.processNext();
        verify(metrics).recordDeliveryDeadLettered("corrupt_record");
    }

    @Test
    void supersededCorruptRecordIsNotCountedAsQuarantined() {
        ClaimedDelivery claim = new ClaimedDelivery("del-corrupt", "claim-stale");
        doThrow(new CorruptDeliveryRecordException(
                "del-corrupt", "stored delivery status is invalid", null))
                .when(deliveryHandler).handle(claim);
        when(queueRepository.deadLetterCorruptOwned(eq(claim), anyLong(), isNull())).thenReturn(false);

        dispatchLoop.processClaim(claim);

        verify(metrics, never()).recordDeliveryDeadLettered(anyString());
    }

    @Test
    void processNext_claimException_caught() {
        when(queueRepository.claimNext(5)).thenThrow(new RuntimeException("redis error"));

        // Should not throw
        dispatchLoop.processNext();

        verify(deliveryHandler, never()).handle(any(ClaimedDelivery.class));
    }

    @Test
    void processNext_standbyReplicaDoesNotClaimWithoutOrderingLock() {
        when(queueRepository.tryAcquireOrderingLock(anyString(), eq(120_000L))).thenReturn(false);

        dispatchLoop.processNext();

        verify(queueRepository, never()).claimNext(anyInt());
        verify(queueRepository, never()).releaseOrderingLock(anyString());
    }

    @Test
    void standbyReplicaBacksOffInsteadOfHammeringRedisEverySchedulerTick() {
        when(queueRepository.tryAcquireOrderingLock(anyString(), eq(120_000L))).thenReturn(false);

        dispatchLoop.processNext();
        dispatchLoop.processNext();

        verify(queueRepository, times(1)).tryAcquireOrderingLock(anyString(), eq(120_000L));
    }

    @Test
    void negativeMonotonicClockValueDoesNotLookLikeActiveBackoff() {
        nanoTime.set(-1_000L);
        when(queueRepository.tryAcquireOrderingLock(anyString(), eq(120_000L))).thenReturn(false);

        dispatchLoop.processNext();

        verify(queueRepository).tryAcquireOrderingLock(anyString(), eq(120_000L));
    }

    @Test
    void processNextUsesANewOwnerTokenAndReleasesTheMatchingLeaseEachRun() {
        when(queueRepository.claimNext(5)).thenReturn(NoClaim.EMPTY);

        dispatchLoop.processNext();
        dispatchLoop.processNext();

        ArgumentCaptor<String> acquired = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> released = ArgumentCaptor.forClass(String.class);
        verify(queueRepository, times(2)).tryAcquireOrderingLock(acquired.capture(), eq(120_000L));
        verify(queueRepository, times(2)).releaseOrderingLock(released.capture());
        assertThat(acquired.getAllValues()).containsExactlyElementsOf(released.getAllValues());
        assertThat(acquired.getAllValues()).doesNotHaveDuplicates();
    }

    @Test
    void constructorRejectsInvalidQueueTiming() {
        assertThatThrownBy(() -> new DispatchLoop(queueRepository, deliveryHandler, metrics,
                0, 120_000L, 30, 500, nanoTime::get))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DispatchLoop(queueRepository, deliveryHandler, metrics,
                5, 120_000L, 0, 500, nanoTime::get))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DispatchLoop(queueRepository, deliveryHandler, metrics,
                5, 35_000L, 30, 500, nanoTime::get))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DispatchLoop(queueRepository, deliveryHandler, metrics,
                5, 120_000L, 30, 0, nanoTime::get))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DispatchLoop(queueRepository, deliveryHandler, null,
                5, 120_000L, 30, 500, nanoTime::get))
                .isInstanceOf(NullPointerException.class);
    }
}
