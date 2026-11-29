package io.runcycles.events.service;

import static io.runcycles.events.logging.LogSanitizer.safe;

import io.runcycles.events.repository.DeliveryQueueRepository;
import io.runcycles.events.repository.DeliveryQueueRepository.ClaimedDelivery;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import redis.clients.jedis.exceptions.JedisException;

@Component
public class WebhookSendScheduler {
    private static final Logger LOG = LoggerFactory.getLogger(WebhookSendScheduler.class);

    private final DeliveryQueueRepository queue;
    private final DispatchLoop dispatcher;
    private final int concurrency;
    private long nextClaimAfterFailure;
    private final AtomicInteger active = new AtomicInteger();
    private final ExecutorService senders = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("webhook-send-", 0).factory());

    public WebhookSendScheduler(DeliveryQueueRepository queue, DispatchLoop dispatcher,
                                @Value("${dispatch.send.concurrency:4}") int concurrency) {
        if (concurrency < 1) throw new IllegalArgumentException("dispatch send concurrency must be positive");
        this.queue = queue;
        this.dispatcher = dispatcher;
        this.concurrency = concurrency;
    }

    /** Wake a local sender immediately after admission releases the global ingress lease.
     * Periodic polling also serves remote admissions, recovered heads and completions. */
    @Scheduled(fixedDelayString = "${dispatch.loop.delay-ms:25}")
    public void admitNext() {
        if (dispatcher.processNext()) sendReady();
    }

    // Serialize the admission hint and periodic poll with shutdown so a
    // claimed head is always handed to a sender before closing the executor.
    @Scheduled(fixedDelayString = "${dispatch.loop.delay-ms:25}")
    public synchronized void sendReady() {
        if (senders.isShutdown()) return;
        if (nextClaimAfterFailure != 0 && nextClaimAfterFailure - System.nanoTime() > 0) return;
        nextClaimAfterFailure = 0;
        int available = concurrency - active.get();
        for (int i = 0; i < available; i++) {
            ClaimedDelivery claim;
            try {
                claim = queue.claimReady();
            } catch (JedisException unavailable) {
                nextClaimAfterFailure = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                LOG.warn("Webhook send claim failed; retrying in one second: {}", safe(unavailable.getMessage()));
                return;
            }
            if (claim == null) return;
            active.incrementAndGet();
            senders.execute(() -> send(claim));
        }
    }

    private void send(ClaimedDelivery claim) {
        try {
            dispatcher.processClaim(claim);
        } catch (RuntimeException failure) {
            LOG.error("Webhook send failed: delivery_id={}", safe(claim.deliveryId()), failure);
        } finally {
            active.decrementAndGet();
        }
    }

    @PreDestroy
    public synchronized void close() {
        senders.close();
    }
}
