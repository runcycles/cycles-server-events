package io.runcycles.events.repository;

import io.runcycles.events.model.Delivery;
import redis.clients.jedis.JedisPool;

import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Supplier;

/** Test-only queue repository that records each queue operation, its delivery and its result. */
public class TracingDeliveryQueueRepository extends DeliveryQueueRepository {

    public static final Queue<String> TRACE = new ConcurrentLinkedQueue<>();
    private static final long START = System.nanoTime();

    public TracingDeliveryQueueRepository(JedisPool jedisPool, int failedMaxLen, long recoveryIdleMs) {
        super(jedisPool, failedMaxLen, recoveryIdleMs);
    }

    private static <T> T trace(String operation, String detail, Supplier<T> call) {
        try {
            T result = call.get();
            record(operation, detail, String.valueOf(result));
            return result;
        } catch (RuntimeException failure) {
            record(operation, detail, "threw " + failure);
            throw failure;
        }
    }

    private static void record(String operation, String detail, String result) {
        TRACE.add(String.format("%8.3f [%s] %s %s -> %s", (System.nanoTime() - START) / 1e9,
                Thread.currentThread().getName(), operation, detail, result));
    }

    private static String claim(ClaimedDelivery claim) {
        return claim == null ? "null" : claim.deliveryId() + "/" + claim.stage() + "/" + claim.claimToken().substring(0, 8)
                + (claim.subscriptionId() == null ? "" : "/" + claim.subscriptionId());
    }

    @Override
    public ClaimOutcome claimNext(int timeoutSeconds) {
        ClaimOutcome outcome = super.claimNext(timeoutSeconds);
        if (outcome instanceof ClaimedDelivery delivery) record("claimNext", "", claim(delivery));
        return outcome;
    }

    @Override
    public boolean enqueueForSend(ClaimedDelivery claim, String tenantId) {
        return trace("enqueueForSend", claim(claim) + " tenant=" + tenantId, () -> super.enqueueForSend(claim, tenantId));
    }

    @Override
    public ClaimedDelivery claimReady() {
        ClaimedDelivery claim = super.claimReady();
        if (claim != null) record("claimReady", "", claim(claim));
        return claim;
    }

    @Override
    public boolean ack(ClaimedDelivery claim, TenantPosition position) {
        return trace("ack", claim(claim) + " " + position, () -> super.ack(claim, position));
    }

    @Override
    public boolean requeueChangedTarget(ClaimedDelivery claim) {
        return trace("requeueChangedTarget", claim(claim), () -> super.requeueChangedTarget(claim));
    }

    @Override
    public boolean deferOwned(ClaimedDelivery claim) {
        return trace("deferOwned", claim(claim), () -> super.deferOwned(claim));
    }

    @Override
    public boolean waitForTenantPredecessor(ClaimedDelivery claim, String tenantId, Delivery delivery) {
        return trace("waitForTenantPredecessor", claim(claim) + " tenant=" + tenantId + " status=" + delivery.getStatus(),
                () -> super.waitForTenantPredecessor(claim, tenantId, delivery));
    }

    @Override
    public boolean scheduleRetryOwned(ClaimedDelivery claim, long nextRetryAtMillis) {
        return trace("scheduleRetryOwned", claim(claim), () -> super.scheduleRetryOwned(claim, nextRetryAtMillis));
    }

    @Override
    public boolean returnAdmissionToFront(ClaimedDelivery claim) {
        return trace("returnAdmissionToFront", claim(claim), () -> super.returnAdmissionToFront(claim));
    }

    @Override
    public List<String> popRetryReady(long nowMillis, int limit) {
        List<String> moved = super.popRetryReady(nowMillis, limit);
        if (!moved.isEmpty()) record("popRetryReady", "", moved.toString());
        return moved;
    }

    @Override
    public long recoverStaleSends(long cutoff) {
        long moved = super.recoverStaleSends(cutoff);
        if (moved != 0) record("recoverStaleSends", "", Long.toString(moved));
        return moved;
    }

    @Override
    public long recoverStaleProcessing(long nowMillis, long idleMillis) {
        long moved = super.recoverStaleProcessing(nowMillis, idleMillis);
        if (moved != 0) record("recoverStaleProcessing", "", Long.toString(moved));
        return moved;
    }
}
