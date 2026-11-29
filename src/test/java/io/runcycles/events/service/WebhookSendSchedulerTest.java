package io.runcycles.events.service;

import io.runcycles.events.repository.DeliveryQueueRepository;
import io.runcycles.events.repository.DeliveryQueueRepository.ClaimedDelivery;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class WebhookSendSchedulerTest {
    @Test
    void admissionHintWakesTheSenderOnlyWhenANewHeadIsReady() {
        var queue = mock(DeliveryQueueRepository.class);
        var dispatcher = mock(DispatchLoop.class);
        var scheduler = new WebhookSendScheduler(queue, dispatcher, 1);
        when(dispatcher.processNext()).thenReturn(false, true);
        try {
            scheduler.admitNext();
            verifyNoInteractions(queue);
            scheduler.admitNext();
            verify(queue).claimReady();
        } finally {
            scheduler.close();
        }
    }

    @Test
    void backsOffAfterRedisFailureThenResumes() {
        var queue = mock(DeliveryQueueRepository.class);
        var scheduler = new WebhookSendScheduler(queue, mock(DispatchLoop.class), 1);
        when(queue.claimReady()).thenThrow(new redis.clients.jedis.exceptions.JedisConnectionException("unavailable"))
                .thenReturn(null);
        try {
            scheduler.sendReady();
            scheduler.sendReady();
            verify(queue).claimReady();
            org.awaitility.Awaitility.await().untilAsserted(() -> {
                scheduler.sendReady();
                verify(queue, times(2)).claimReady();
            });
        } finally {
            scheduler.close();
        }
    }

    @Test
    void reservesCapacityBeforeClaimAndDrainsAcceptedWorkOnClose() throws Exception {
        var queue = mock(DeliveryQueueRepository.class);
        var dispatcher = mock(DispatchLoop.class);
        var scheduler = new WebhookSendScheduler(queue, dispatcher, 2);
        var first = new ClaimedDelivery("a", "1");
        var second = new ClaimedDelivery("b", "2");
        when(queue.claimReady()).thenReturn(first, second);
        var bothSending = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            bothSending.countDown();
            release.await(5, TimeUnit.SECONDS);
            return null;
        }).when(dispatcher).processClaim(any());
        try {
            scheduler.sendReady();
            assertThat(bothSending.await(5, TimeUnit.SECONDS)).isTrue();
            scheduler.sendReady();
            verify(queue, times(2)).claimReady();
        } finally {
            release.countDown();
            scheduler.close();
        }
        scheduler.sendReady();
        verify(queue, times(2)).claimReady();
    }

    @Test
    void anUnexpectedSendFailureFreesCapacityForTheNextTenant() {
        var queue = mock(DeliveryQueueRepository.class);
        var dispatcher = mock(DispatchLoop.class);
        var scheduler = new WebhookSendScheduler(queue, dispatcher, 1);
        var first = new ClaimedDelivery("a", "1");
        var second = new ClaimedDelivery("b", "2");
        when(queue.claimReady()).thenReturn(null, first, second, null);
        doThrow(new IllegalStateException("temporary Redis error")).when(dispatcher).processClaim(first);
        try {
            scheduler.sendReady();
            scheduler.sendReady();
            org.awaitility.Awaitility.await().untilAsserted(() -> {
                scheduler.sendReady();
                verify(dispatcher).processClaim(second);
            });
        } finally {
            scheduler.close();
        }
        assertThatThrownBy(() -> new WebhookSendScheduler(queue, dispatcher, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
