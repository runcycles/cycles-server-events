package io.runcycles.events.repository;

import io.runcycles.events.model.Delivery;
import io.runcycles.events.model.DeliveryStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Repository;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.args.ListDirection;
import redis.clients.jedis.exceptions.JedisNoScriptException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

@Repository
public class DeliveryQueueRepository {

    static final String PENDING_KEY = "dispatch:pending";
    static final String PROCESSING_KEY = "dispatch:processing";
    static final String PROCESSING_CLAIMED_AT_KEY = "dispatch:processing:claimed_at";
    static final String PROCESSING_CLAIM_OWNER_KEY = "dispatch:processing:claim_owner";
    private static final String ADMISSION_RETRY_KEY = "dispatch:ordering:admission-retry";
    static final String RETRY_KEY = "dispatch:retry";
    public static final String FAILED_KEY = "dispatch:failed";
    static final String ORDERING_LOCK_KEY = "dispatch:ordering:lock";
    static final String RECOVERED_KEY = "dispatch:recovery:staged";
    static final String TENANT_MEMBERS_KEY = "dispatch:ordering:members";
    private static final String TENANT_QUEUE_PREFIX = "dispatch:ordering:tenant:";
    private static final int RECOVERY_SCAN_LIMIT = 1_000;

    static final String READY_KEY = "dispatch:send:ready";
    static final String SEND_MEMBERS = "dispatch:send:members";
    private static final String SEND_QUEUE_PREFIX = "dispatch:send:tenant:";
    private static final String SENDING_KEY = "dispatch:sending";
    private static final String SEND_OWNERS = "dispatch:sending:claim_owner";
    private static final String SEND_TIMES = "dispatch:sending:claimed_at";

    static final String SEND_SUBSCRIPTIONS = "dispatch:sending:subscriptions";

    private static final String READY_QUEUE_LUA = """
            -- Before the first upgraded write, count the inherited FIFO tail. Later
            -- publications enter at the opposite end, so no migration scan is needed.
            local function legacy_remaining(ready)
              local key = ready .. ':legacy-remaining'
              local remaining = redis.call('GET', key)
              if remaining then return tonumber(remaining) end
              remaining = redis.call('LLEN', ready)
              redis.call('SET', key, remaining)
              return remaining
            end
            local function publish_ready(ready, id)
              local members = ready .. ':members'
              local indexed = redis.call('SISMEMBER', members, id) == 1
              if indexed and redis.call('LLEN', ready) > 0 then return 0 end
              legacy_remaining(ready)
              redis.call('LPUSH', ready, id)
              redis.call('SADD', members, id)
              return 1
            end
            """;

    private static final String ORDER_AVAILABLE_LUA = """
            local lane_index = 'dispatch:send:lanes'
            local function overflow_key(fifo)
              return 'dispatch:send:overflow:' .. fifo
            end
            local function fifo_marker(index, fifo)
              local marker = redis.call('HGET', index, fifo)
              if marker == '1' or marker == 'overflow-only' then
                -- Only prerelease subscription queues have these markers. Adopt any
                -- existing overflow before reading a successor or accepting more work.
                local old = 'dispatch:overflow:' .. fifo
                if redis.call('EXISTS', old) == 1 then
                  if redis.call('EXISTS', overflow_key(fifo)) == 1 then error('Conflicting overflow segments') end
                  redis.call('RENAME', old, overflow_key(fifo))
                end
                marker = marker == '1' and 'present' or 'new-overflow'
                redis.call('HSET', index, fifo, marker)
              end
              return marker
            end
            local function detached_resume(index, id)
              if redis.call('HEXISTS', index, 'resume:' .. id) == 0
                 or redis.call('HEXISTS', index, 'delivery:' .. id) == 1 then return false end
              local lane = 'dispatch:send:resume:' .. id
              return redis.call('EXISTS', lane) == 0 and redis.call('HEXISTS', lane_index, lane) == 0
            end
            local function retired_delivery(index, members, sending, id)
              if redis.call('HEXISTS', index, 'order:' .. id) == 1
                 or redis.call('HEXISTS', index, 'unbound:' .. id) == 1
                 or redis.call('HEXISTS', index, 'delivery:' .. id) == 1
                 or redis.call('HEXISTS', index, 'resume:' .. id) == 1
                 or (redis.call('EXISTS', index) == 0 and redis.call('EXISTS', index .. ':in-use') == 1)
                 or (redis.call('EXISTS', members) == 0 and redis.call('EXISTS', lane_index) == 1) then
                return false
              end
              local key = 'delivery:' .. id
              if redis.call('TYPE', key).ok ~= 'string' then return false end
              local ok, row = pcall(cjson.decode, redis.call('GET', key))
              return ok and type(row) == 'table' and (row.status == 'SUCCESS' or row.status == 'FAILED')
                     and not row._terminal_health and not row._retry_commit and not redis.call('LPOS', sending, id)
            end
            local function order_available(index, fifo)
              if not fifo then return true end
              local kind = redis.call('TYPE', fifo).ok
              if kind == 'list' then return true end
              -- The private key had the wrong type before its first admission.
              if kind == 'none' and fifo_marker(index, fifo) == 'new-overflow'
                 and redis.call('TYPE', overflow_key(fifo)).ok == 'list' then
                redis.call('RENAME', overflow_key(fifo), fifo)
                redis.call('HSET', index, fifo, 'present')
                return true
              end
              return false
            end
            local function wait_key(sub)
              return 'dispatch:send:wait:' .. sub
            end
            local function wait_available(index, queue)
              return (redis.call('EXISTS', queue) == 0 and not redis.call('HGET', index, queue))
                     or order_available(index, queue)
            end
            """;

    // Only the first eligible tenant head for a subscription enters ready. Other tenant heads
    // wait in FIFO order until completion transfers the reservation to the next one.
    private static final String SUBSCRIPTION_QUEUE_LUA = READY_QUEUE_LUA + ORDER_AVAILABLE_LUA + """
            -- A nonempty binding hash has a separate lifetime marker. Its temporary
            -- removal must not look like an idle system, even if the delivery expired.
            local function verify_index(index)
              if redis.call('EXISTS', index) == 0 and redis.call('EXISTS', index .. ':in-use') == 1 then
                error('Subscription reservations are unavailable')
              end
            end
            local function delivery_subscription(id)
              local key = 'delivery:' .. id
              if redis.call('TYPE', key).ok ~= 'string' then return nil end
              local ok, row = pcall(cjson.decode, redis.call('GET', key))
              if ok and type(row) == 'table' and type(row.subscription_id) == 'string' then
                return 'subscription:' .. row.subscription_id
              end
            end
            local function append_fifo(index, fifo, id)
              -- New admissions wait behind the unavailable segment without recreating its key.
              local overflow = overflow_key(fifo)
              local kind = redis.call('TYPE', fifo).ok
              local tail_queue = fifo
              local marker = fifo_marker(index, fifo)
              if redis.call('EXISTS', overflow) == 1 or (kind ~= 'list'
                 and (kind ~= 'none' or marker)) then
                tail_queue = overflow
                marker = marker or 'new-overflow'
              end
              local size
              if redis.call('LINDEX', tail_queue, -1) == id then size = redis.call('LLEN', tail_queue)
              else size = redis.call('RPUSH', tail_queue, id) end
              redis.call('HSET', index, fifo, marker or 'present')
              return size == 1 and (tail_queue == fifo or marker == 'new-overflow')
            end
            -- The producer admits replays chronologically. Record both tenant heads
            -- and followers here, before scheduling can reorder different tenants.
            local function register_order(index, id)
              if redis.call('HEXISTS', index, 'order:' .. id) == 1
                 or redis.call('HEXISTS', index, 'unbound:' .. id) == 1 then return end
              local sub = delivery_subscription(id)
              if not sub then
                -- A row repaired after a modern admission must join its new destination at the tail.
                redis.call('HSET', index, 'unbound:' .. id, '1')
                redis.call('SET', index .. ':in-use', '1', 'NX')
                return
              end
              local fifo = 'dispatch:send:order:' .. sub
              append_fifo(index, fifo, id)
              redis.call('HSET', index, 'order:' .. id, fifo)
              redis.call('SET', index .. ':in-use', '1', 'NX')
            end
            local function in_turn(index, id)
              local fifo = redis.call('HGET', index, 'order:' .. id)
              if not fifo then return true end
              if not order_available(index, fifo) then return nil end
              return redis.call('LINDEX', fifo, 0) == id
            end
            local function fifo_successor(fifo)
              return redis.call('LINDEX', fifo, 1) or redis.call('LINDEX', overflow_key(fifo), 0)
            end
            local function pop_head(index, fifo)
              redis.call('LPOP', fifo)
              if redis.call('EXISTS', fifo) == 0 then
                local overflow = overflow_key(fifo)
                if redis.call('EXISTS', overflow) == 1 then redis.call('RENAME', overflow, fifo)
                else redis.call('HDEL', index, fifo) end
              end
            end
            local function active_reservation(index, sub)
              return redis.call('HGET', index, sub) or redis.call('HGET', index, 'wait-owner:' .. sub)
            end
            local function reserve(index, ready, sub, id)
              if not sub then return true end
              local active = active_reservation(index, sub)
              local queue = wait_key(sub)
              local available = wait_available(index, queue)
              if active == id and not available then return nil end
              if active == id or (not active and available and redis.call('LLEN', queue) == 0) then
                redis.call('HSET', index, sub, id, 'delivery:' .. id, sub)
                redis.call('SET', index .. ':in-use', '1', 'NX')
                return true
              end
              -- During repair, append new waiters behind the original FIFO. An already
              -- bound waiter may be in the hidden segment and keeps its position.
              if not redis.call('HGET', index, 'delivery:' .. id) or
                 (available and not redis.call('LPOS', queue, id)
                  and not redis.call('LPOS', overflow_key(queue), id)) then
                append_fifo(index, queue, id)
              end
              redis.call('HSET', index, 'delivery:' .. id, sub)
              redis.call('SET', index .. ':in-use', '1', 'NX')
              if active then
                -- Keep the current owner identifiable if its forward field is under repair.
                redis.call('HSET', index, 'wait-owner:' .. sub, active)
                return false
              end
              if not available then return nil end
              -- Adopt a restored legacy FIFO whose previous owner already finished.
              local head = redis.call('LINDEX', queue, 0)
              if redis.call('HGET', index, 'delivery:' .. head) ~= sub then return nil end
              if head ~= id then publish_ready(ready, head) end
              redis.call('HSET', index, sub, head)
              pop_head(index, queue)
              if redis.call('EXISTS', queue) == 1 then redis.call('HSET', index, 'wait-owner:' .. sub, head) end
              return head == id
            end
            local function next_in_order(index, id)
              local fifo = redis.call('HGET', index, 'order:' .. id)
              if not fifo then return end
              if redis.call('LINDEX', fifo, 0) ~= id then error('Cannot resolve subscription FIFO head') end
              fifo_marker(index, fifo)
              return fifo, fifo_successor(fifo)
            end
            local function advance_order(index, ready, members, id)
              local fifo, next_id = next_in_order(index, id)
              if not fifo then
                if redis.call('HDEL', index, 'unbound:' .. id) == 1 and redis.call('HLEN', index) == 0 then
                  redis.call('DEL', index .. ':in-use')
                end
                return
              end
              if next_id then
                local lane = redis.call('HGET', members, next_id)
                if not lane or redis.call('TYPE', lane).ok ~= 'list' or redis.call('LINDEX', lane, 0) == next_id then
                  publish_ready(ready, next_id)
                end
              end
              pop_head(index, fifo)
              redis.call('HDEL', index, 'order:' .. id, 'resume:' .. id)
              if redis.call('HLEN', index) == 0 then redis.call('DEL', index .. ':in-use') end
            end
            local function admitted_subscription(index, id)
              local fifo = redis.call('HGET', index, 'order:' .. id)
              local ordered = fifo and string.sub(fifo, #'dispatch:send:order:' + 1)
              local sub = redis.call('HGET', index, 'delivery:' .. id) or ordered
              -- Old physical tenant heads and retained native retries have no modern order entry.
              -- Reserve their stored target in place, even after the inherited ready tail drains.
              if not sub and redis.call('HEXISTS', index, 'unbound:' .. id) == 0 then sub = delivery_subscription(id) end
              -- An older worker could reserve a changed target before advancing the old
              -- FIFO. Finish that reservation through readmission before allowing HTTP.
              return sub, not ordered or ordered == sub
            end
            local function offer(index, ready, id)
              local eligible = in_turn(index, id)
              if eligible == nil then return publish_ready(ready, id) end
              if not eligible then return 0 end
              local sub = admitted_subscription(index, id)
              if reserve(index, ready, sub, id) == false then return 0 end
              return publish_ready(ready, id)
            end
            local function verify_lane_members(members)
              if redis.call('EXISTS', members) == 0 and redis.call('EXISTS', lane_index) == 1 then
                error('Tenant send membership is unavailable')
              end
            end
            local function restore_lane(index, ready, lane, id)
              -- Existing membership is authoritative. Its original list may be under repair.
              redis.call('HSETNX', lane_index, lane, 'present')
              if not order_available(lane_index, lane) then return publish_ready(ready, id) end
              if redis.call('LINDEX', lane, 0) == id and redis.call('SISMEMBER', ready .. ':members', id) == 0
                 and not redis.call('LPOS', ready, id) then return offer(index, ready, id) end
              return 0
            end
            local function release(index, ready, sub, id, successor)
              if not sub then return end
              local queue = wait_key(sub)
              local parked = redis.call('LINDEX', queue, 0)
              local next_id = parked
              -- Inherited tenant followers were queued before modern admissions. Hand the
              -- reservation directly to a same-target follower ahead of a modern waiter.
              if parked and successor and redis.call('HEXISTS', index, 'order:' .. parked) == 1
                 and redis.call('HEXISTS', index, 'order:' .. successor) == 0
                 and redis.call('HEXISTS', index, 'delivery:' .. successor) == 0
                 and admitted_subscription(index, successor) == sub then next_id = successor end
              if next_id then
                publish_ready(ready, next_id)
                redis.call('HSET', index, sub, next_id)
                if next_id == parked then pop_head(index, queue)
                else redis.call('HSET', index, 'delivery:' .. next_id, sub) end
              else redis.call('HDEL', index, sub) end
              if next_id and redis.call('EXISTS', queue) == 1 then
                redis.call('HSET', index, 'wait-owner:' .. sub, next_id)
              else redis.call('HDEL', index, 'wait-owner:' .. sub) end
              redis.call('HDEL', index, 'delivery:' .. id)
              if redis.call('HLEN', index) == 0 then redis.call('DEL', index .. ':in-use') end
            end
            """;

    static final String FINISH_SEND_LUA = SUBSCRIPTION_QUEUE_LUA + """
            local function prepare_finish(stage, members, ready, id, subscriptions)
              if stage ~= 'SEND' then return end
              verify_index(subscriptions)
              redis.call('SCARD', ready .. ':members')
              legacy_remaining(ready)
              local lane = redis.call('HGET', members, id)
              if not lane or redis.call('LINDEX', lane, 0) ~= id then
                error('Cannot resolve the tenant head for the owned send')
              end
              local sub = redis.call('HGET', subscriptions, 'delivery:' .. id)
              local target = sub or delivery_subscription(id)
              if target then
                local active = active_reservation(subscriptions, target)
                if (sub and active ~= id) or (not sub and active == id) then
                  error('Cannot resolve the subscription reservation for the owned send')
                end
              end
              local _, next_order = next_in_order(subscriptions, id)
              if next_order then redis.call('LLEN', ready) end
              redis.call('HLEN', lane_index)
              local successor = fifo_successor(lane)
              if sub then
                if not wait_available(subscriptions, wait_key(sub)) then error('Subscription wait FIFO is unavailable') end
                if redis.call('LLEN', wait_key(sub)) > 0 then redis.call('LLEN', ready) end
              end
              if successor then
                redis.call('LLEN', ready)
              end
              return lane, successor
            end
            local function finish_send(lane, successor, members, ready, id, subscriptions, retain_order)
              if not lane then return end
              -- An inherited send has only its physical FIFO and subscription reservation.
              -- Keep both through a timed pre-HTTP deferral. Due ingress republishes the same head.
              local ordered = redis.call('HEXISTS', subscriptions, 'order:' .. id) == 1
              if retain_order and not ordered
                 and redis.call('HEXISTS', subscriptions, 'delivery:' .. id) == 1
                 and redis.call('ZSCORE', 'dispatch:retry', id) then return end
              if retain_order and ordered then
                redis.call('HSET', subscriptions, 'resume:' .. id, '1')
              else
                advance_order(subscriptions, ready, members, id)
              end
              release(subscriptions, ready, redis.call('HGET', subscriptions, 'delivery:' .. id), id, not ordered and successor)
              if successor then offer(subscriptions, ready, successor) end
              pop_head(lane_index, lane)
              redis.call('HDEL', members, id)
            end
            """;

    // A readmission may go to the consuming end of pending, ahead of new ingress (#205),
    // only when it holds its place and is the only copy of the delivery in the admission
    // pipeline. It holds its place when it has a subscription order entry and no send lane
    // or send claim: its tenant and subscriptions wait for it, and admission registers no
    // new positions for it. Being the only copy means nothing else can change that state
    // before this copy is consumed. The pending scan runs only after every cheap check.
    static final String FRONT_ELIGIBLE_LUA = """
            local function front_eligible(id, pending)
              return redis.call('HEXISTS', 'dispatch:sending:subscriptions', 'order:' .. id) == 1
                 and redis.call('HEXISTS', 'dispatch:send:members', id) == 0
                 and redis.call('HEXISTS', 'dispatch:sending:claim_owner', id) == 0
                 and redis.call('SISMEMBER', 'dispatch:send:readmitting', id) == 0
                 and not redis.call('ZSCORE', 'dispatch:recovery:staged', id)
                 and not redis.call('LPOS', 'dispatch:processing', id)
                 and not redis.call('LPOS', pending, id)
            end
            """;

    private static final String REQUEUE_RETRY_BATCH_LUA = FRONT_ELIGIBLE_LUA + """
            local ready = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', ARGV[1],
                                     'LIMIT', 0, ARGV[2])
            local moved = {}
            if #ready == 0 then return moved end
            redis.call('LLEN', KEYS[2])
            for _, id in ipairs(ready) do
              -- An owned retry can still be awaiting ack or recovery. Only one
              -- of the scheduler and recovery should return it to pending.
              if redis.call('HEXISTS', KEYS[3], id) == 0 and redis.call('HEXISTS', KEYS[4], id) == 0 then
                table.insert(moved, id)
              end
            end
            -- A due retry that holds its place and is the only copy in admission goes to
            -- the consuming end, ahead of new ingress (#205). Every other retry joins
            -- behind earlier work, as before.
            local front, back = {}, {}
            for _, id in ipairs(moved) do
              if front_eligible(id, KEYS[2]) then
                table.insert(front, id)
              else
                table.insert(back, id)
              end
            end
            -- Hand each retry off completely (mark, publish, unschedule) before the next.
            -- A rejected write leaves that retry scheduled with its marker, so a later poll
            -- publishes it once, behind earlier work. Reverse the front so the earliest due
            -- is admitted first.
            for i = #front, 1, -1 do
              redis.call('SADD', 'dispatch:send:readmitting', front[i])
              redis.call('RPUSH', KEYS[2], front[i])
              redis.call('ZREM', KEYS[1], front[i])
            end
            for _, id in ipairs(back) do
              redis.call('SADD', 'dispatch:send:readmitting', id)
              redis.call('LPUSH', KEYS[2], id)
              redis.call('ZREM', KEYS[1], id)
            end
            return moved
            """;

    private static final byte[] PENDING_BYTES = utf8(PENDING_KEY);
    private static final byte[] PROCESSING_BYTES = utf8(PROCESSING_KEY);
    private static final List<byte[]> CLAIM_KEYS = List.of(PROCESSING_BYTES, utf8(PROCESSING_CLAIMED_AT_KEY),
            utf8(PROCESSING_CLAIM_OWNER_KEY), utf8(FAILED_KEY));

    private static final byte[] RECORD_PROCESSING_CLAIM_LUA = utf8("""
            if redis.call('LINDEX', KEYS[1], -1) ~= ARGV[1] then return 0 end
            local owner = redis.call('HGET', KEYS[3], ARGV[1])
            if owner and owner ~= '__orphan__' then return -1 end
            if ARGV[4] ~= 'valid' then
              local entry = {reason='invalid_delivery_id', quarantined_at_ms=tonumber(ARGV[2])}
              if ARGV[4] == 'binary' then entry.delivery_id_base64 = ARGV[6]
              else entry.delivery_id = ARGV[1] end
              redis.call('SREM', 'dispatch:send:readmitting', ARGV[1])
              redis.call('LPUSH', KEYS[4], cjson.encode(entry))
              redis.call('LTRIM', KEYS[4], 0, tonumber(ARGV[5]) - 1)
              redis.call('RPOP', KEYS[1])
              redis.call('ZREM', KEYS[2], ARGV[1])
              redis.call('HDEL', KEYS[3], ARGV[1])
              return 2
            end
            redis.call('ZADD', KEYS[2], ARGV[2], ARGV[1])
            redis.call('HSET', KEYS[3], ARGV[1], ARGV[3])
            return 1
            """);

    // Members store their queue key so terminal, missing, and quarantined records
    // can all advance the tenant head without loading the source event again.
    static final String ADVANCE_TENANT_HEAD_LUA = FRONT_ELIGIBLE_LUA + """
            local function advance_head(members, pending, id)
              local queue = redis.call('HGET', members, id)
              if queue and redis.call('LINDEX', queue, 0) == id then
                local successor = redis.call('LINDEX', queue, 1)
                if successor then
                  redis.call('LLEN', pending)
                  -- A parked successor that is the only copy in admission goes ahead of new
                  -- ingress (#205); a scheduled retry is another copy. A copy dropped while the
                  -- follower is still sending is replaced by its own RETAIN ack once it parks.
                  local front = not redis.call('ZSCORE', 'dispatch:retry', successor)
                     and front_eligible(successor, pending)
                  redis.call('SADD', 'dispatch:send:readmitting', successor)
                  if front then
                    redis.call('RPUSH', pending, successor)
                  else
                    redis.call('LPUSH', pending, successor)
                  end
                end
                redis.call('LPOP', queue)
                redis.call('HDEL', members, id)
              elseif queue then
                redis.call('LREM', queue, 1, id)
                redis.call('HDEL', members, id)
              end
            end
            """;

    private static final String ACK_PROCESSING_LUA = FINISH_SEND_LUA + ADVANCE_TENANT_HEAD_LUA + """
            if redis.call('HGET', KEYS[3], ARGV[1]) ~= ARGV[2] then return 0 end
            if not redis.call('LPOS', KEYS[1], ARGV[1]) then
              if ARGV[4] ~= 'SEND' then
                redis.call('ZREM', KEYS[2], ARGV[1])
                redis.call('HDEL', KEYS[3], ARGV[1])
              end
              return 0
            end
            local lane, successor = prepare_finish(ARGV[4], KEYS[6], KEYS[7], ARGV[1], KEYS[8])
            redis.call('ZSCORE', KEYS[2], ARGV[1])
            -- A retained send that already heads its tenant FIFO was woken while it still
            -- owned this claim, and admission dropped that wakeup as a duplicate. Replace it
            -- unless a readmission or a scheduled retry already covers it. Publish before
            -- any other write, pending first, so a rejected write leaves the ack retryable.
            if ARGV[3] == 'RETAIN' and ARGV[4] == 'SEND' then
              local queue = redis.call('HGET', KEYS[4], ARGV[1])
              if queue and redis.call('LINDEX', queue, 0) == ARGV[1]
                 and redis.call('SISMEMBER', 'dispatch:send:readmitting', ARGV[1]) == 0
                 and not redis.call('ZSCORE', 'dispatch:retry', ARGV[1]) then
                -- Behind earlier work: this copy is published before the lane is removed
                -- later in the script, so it must not take priority over a replay.
                redis.call('LPUSH', KEYS[5], ARGV[1])
                redis.call('SADD', 'dispatch:send:readmitting', ARGV[1])
              end
            end
            if ARGV[4] ~= 'SEND' then redis.call('SREM', 'dispatch:send:readmitting', ARGV[1]) end
            if ARGV[3] == 'REROUTE' then
              redis.call('LLEN', KEYS[5])
              redis.call('SCARD', 'dispatch:send:readmitting')
            end
            if ARGV[3] == 'RELEASE' or ARGV[3] == 'REROUTE' then advance_head(KEYS[4], KEYS[5], ARGV[1]) end
            finish_send(lane, successor, KEYS[6], KEYS[7], ARGV[1], KEYS[8], ARGV[3] == 'RETAIN')
            if ARGV[3] == 'REROUTE' then
              -- A retarget gives up its positions and takes new ones on admission, so it
              -- joins behind earlier work to keep admission order among such deliveries.
              redis.call('SADD', 'dispatch:send:readmitting', ARGV[1])
              redis.call('LPUSH', KEYS[5], ARGV[1])
            end
            redis.call('LREM', KEYS[1], 1, ARGV[1])
            redis.call('HDEL', KEYS[3], ARGV[1])
            redis.call('ZREM', KEYS[2], ARGV[1])
            return 1
            """;

    private static final String DEAD_LETTER_CORRUPT_OWNED_LUA = FINISH_SEND_LUA + ADVANCE_TENANT_HEAD_LUA + """
            if redis.call('HGET', KEYS[4], ARGV[1]) ~= ARGV[2] then return 0 end
            if not redis.call('LPOS', KEYS[2], ARGV[1]) then
              -- A missing send list can be repaired from the stale claim and tenant lane.
              if ARGV[7] ~= 'SEND' then
                redis.call('ZREM', KEYS[3], ARGV[1])
                redis.call('HDEL', KEYS[4], ARGV[1])
              end
              return 0
            end
            local lane, successor = prepare_finish(ARGV[7], KEYS[9], KEYS[10], ARGV[1], KEYS[11])
            local payload = ''
            if redis.call('TYPE', KEYS[5]).ok == 'string' then payload = redis.call('GET', KEYS[5]) end
            -- Still owned, but the row changed since it was judged corrupt: let the owner reread it.
            if ARGV[8] ~= '' and payload ~= ARGV[8] then return -1 end
            local dead_letter = cjson.encode({
              delivery_id=ARGV[1],
              reason=ARGV[5],
              event_id=ARGV[6] ~= '' and ARGV[6] or nil,
              quarantined_at_ms=tonumber(ARGV[3]),
              payload=payload or ''
            })
            redis.call('LLEN', KEYS[1])
            redis.call('ZSCORE', KEYS[3], ARGV[1])
            redis.call('ZSCORE', KEYS[8], ARGV[1])
            if ARGV[7] ~= 'SEND' then
              verify_index(KEYS[11])
              verify_lane_members(KEYS[9])
              local id = ARGV[1]
              local admitted = redis.call('HGET', KEYS[9], id)
              local owned = redis.call('HEXISTS', KEYS[12], id) == 1 or redis.call('ZSCORE', KEYS[13], id)
              local eligible = not owned and in_turn(KEYS[11], id)
              local binding = redis.call('HGET', KEYS[11], 'delivery:' .. id)
              if eligible and not admitted then
                advance_order(KEYS[11], KEYS[10], KEYS[9], id)
              elseif eligible and admitted and order_available(lane_index, admitted) and redis.call('LINDEX', admitted, 0) == id
                     and (not binding or redis.call('HGET', KEYS[11], binding) == id)
                     and redis.call('SISMEMBER', KEYS[10] .. ':members', id) == 0
                     and not redis.call('LPOS', KEYS[10], id) then
                -- Publication failed after registering this head. Finish it here.
                lane, successor = prepare_finish('SEND', KEYS[9], KEYS[10], id, KEYS[11])
              else
                -- An existing send or a queued follower owns quarantine in FIFO order.
                if not owned and not redis.call('ZSCORE', KEYS[8], id) then
                  if not admitted then
                    admitted = 'dispatch:send:resume:' .. id
                    append_fifo(lane_index, admitted, id)
                    redis.call('HSET', KEYS[9], id, admitted)
                  end
                  restore_lane(KEYS[11], KEYS[10], admitted, id)
                end
                redis.call('SREM', 'dispatch:send:readmitting', id)
                redis.call('LREM', KEYS[2], 1, id)
                redis.call('HDEL', KEYS[4], id)
                redis.call('ZREM', KEYS[3], id)
                return 0
              end
            end
            if ARGV[7] ~= 'SEND' then redis.call('SREM', 'dispatch:send:readmitting', ARGV[1]) end
            advance_head(KEYS[6], KEYS[7], ARGV[1])
            redis.call('LPUSH', KEYS[1], dead_letter)
            redis.call('LTRIM', KEYS[1], 0, tonumber(ARGV[4]) - 1)
            finish_send(lane, successor, KEYS[9], KEYS[10], ARGV[1], KEYS[11])
            redis.call('ZREM', KEYS[8], ARGV[1])
            redis.call('LREM', KEYS[2], 1, ARGV[1])
            redis.call('HDEL', KEYS[4], ARGV[1])
            redis.call('ZREM', KEYS[3], ARGV[1])
            return 1
            """;

    private static final String SCHEDULE_RETRY_OWNED_LUA = """
            if redis.call('HGET', KEYS[1], ARGV[1]) ~= ARGV[2] then return 0 end
            redis.call('ZADD', KEYS[2], ARGV[3], ARGV[1])
            return 1
            """;

    private static final String RELEASE_ORDERING_LOCK_LUA =
            "if redis.call('GET', KEYS[1]) == ARGV[1] then\n" +
            "  return redis.call('DEL', KEYS[1])\n" +
            "end\n" +
            "return 0\n";

    private static final String RECOVER_STALE_BATCH_LUA = """
            -- Old workers rotated processing during their scans. Stage stale IDs
            -- by recorded claim time before restoring any of them to pending.
            local limit = tonumber(ARGV[1])
            local count = math.min(limit, redis.call('LLEN', KEYS[1]))
            for i = 1, count do
              local id = redis.call('LMOVE', KEYS[1], KEYS[1], 'RIGHT', 'LEFT')
              local claimed_at = redis.call('ZSCORE', KEYS[2], id)
              local owner = redis.call('HGET', KEYS[4], id)
              if not owner or not claimed_at then
                redis.call('ZADD', KEYS[2], ARGV[2], id)
                if not owner then redis.call('HSET', KEYS[4], id, '__orphan__') end
              elseif tonumber(claimed_at) <= tonumber(ARGV[3]) then
                -- A scheduled delivery already has a durable next owner. Preserve
                -- its deadline, including for PENDING rows deferred before HTTP.
                if not redis.call('ZSCORE', KEYS[6], id) then redis.call('ZADD', KEYS[5], claimed_at, id) end
                redis.call('LPOP', KEYS[1])
                redis.call('ZREM', KEYS[2], id)
                redis.call('HDEL', KEYS[4], id)
              end
            end
            if redis.call('LLEN', KEYS[1]) > 0 then return 0 end
            local ready = redis.call('ZPOPMAX', KEYS[5], limit)
            for i = 1, #ready, 2 do redis.call('RPUSH', KEYS[3], ready[i]) end
            return #ready / 2
            """;

    private final JedisPool jedisPool;
    private final int failedMaxLen;
    private final long recoveryIdleMs;

    @Autowired
    public DeliveryQueueRepository(
            JedisPool jedisPool,
            @Value("${dispatch.failed.max-len:10000}") int failedMaxLen,
            @Value("${dispatch.processing.recovery-idle-ms:180000}") long recoveryIdleMs) {
        if (failedMaxLen <= 0) {
            throw new IllegalArgumentException("delivery failed queue bound must be positive");
        }
        this.jedisPool = jedisPool;
        this.failedMaxLen = failedMaxLen;
        this.recoveryIdleMs = recoveryIdleMs;
    }

    public DeliveryQueueRepository(JedisPool jedisPool, int failedMaxLen) {
        this(jedisPool, failedMaxLen, 180_000L);
    }

    DeliveryQueueRepository(JedisPool jedisPool) {
        this(jedisPool, 10_000);
    }

    /**
     * Serialize ingress until the claimed ID has a durable position in its tenant FIFO.
     */
    public boolean tryAcquireOrderingLock(String owner, long leaseMillis) {
        if (owner == null || owner.isBlank()) {
            throw new IllegalArgumentException("ordering lock owner must not be blank");
        }
        if (leaseMillis <= 0) {
            throw new IllegalArgumentException("ordering lock lease must be positive");
        }
        try (Jedis jedis = jedisPool.getResource()) {
            Object result = jedis.eval("""
                    if redis.call('LLEN', KEYS[2]) > 0 or redis.call('EXISTS', KEYS[3]) == 1 then return 0 end
                    if redis.call('SET', KEYS[1], ARGV[1], 'NX', 'PX', ARGV[2]) then return 1 end
                    return 0
                    """, List.of(ORDERING_LOCK_KEY, PROCESSING_KEY, RECOVERED_KEY),
                    List.of(owner, Long.toString(leaseMillis)));
            return Long.valueOf(1L).equals(result);
        }
    }

    /** Release only the caller's lock; never delete a successor's lease. */
    public void releaseOrderingLock(String owner) {
        try (Jedis jedis = jedisPool.getResource()) {
            jedis.eval(RELEASE_ORDERING_LOCK_LUA, List.of(ORDERING_LOCK_KEY), List.of(owner));
        }
    }

    /**
     * Atomically move one delivery from pending to processing, then attach a
     * unique claim generation before returning it. Recovery can move the list
     * entry between those operations, so the claim-recording Lua verifies the
     * entry is still in processing and has no non-orphan successor owner. A
     * failed verification means the delivery is already recoverable or owned
     * elsewhere and this invocation owns no work.
     */
    public ClaimedDelivery claimPending(int timeoutSeconds) {
        return claimNext(timeoutSeconds) instanceof ClaimedDelivery delivery ? delivery : null;
    }

    public ClaimOutcome claimNext(int timeoutSeconds) {
        String claimToken = UUID.randomUUID().toString();
        try (Jedis jedis = jedisPool.getResource()) {
            byte[] rawId = jedis.blmove(PENDING_BYTES, PROCESSING_BYTES,
                    ListDirection.RIGHT, ListDirection.LEFT, timeoutSeconds);
            if (rawId == null) {
                return NoClaim.EMPTY;
            }
            String deliveryId = new String(rawId, StandardCharsets.UTF_8);
            String kind = deliveryId.isBlank() ? "blank" : "valid";
            byte[] diagnostic = new byte[0];
            if (!Arrays.equals(rawId, utf8(deliveryId))) {
                kind = "binary";
                diagnostic = Base64.getEncoder().encode(rawId);
            }
            Object recorded = jedis.eval(RECORD_PROCESSING_CLAIM_LUA, CLAIM_KEYS,
                    List.of(rawId, utf8(Long.toString(System.currentTimeMillis())), utf8(claimToken),
                            utf8(kind), utf8(Integer.toString(failedMaxLen)), diagnostic));
            if (Long.valueOf(2L).equals(recorded)) return NoClaim.QUARANTINED;
            if (Long.valueOf(1L).equals(recorded)) return new ClaimedDelivery(deliveryId, claimToken);
            return NoClaim.EMPTY;
        }
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Acknowledge only the caller's claim generation. A worker resuming after
     * stale recovery cannot remove a successor's processing marker.
     */
    public boolean ack(ClaimedDelivery claim) {
        return ack(claim, TenantPosition.RELEASE);
    }

    public boolean ack(ClaimedDelivery claim, TenantPosition position) {
        return finishClaim(claim, position.name());
    }

    private boolean finishClaim(ClaimedDelivery claim, String disposition) {
        java.util.Objects.requireNonNull(claim, "delivery claim is required");
        try (Jedis jedis = jedisPool.getResource()) {
            Object result = jedis.eval(ACK_PROCESSING_LUA,
                    List.of(claim.processingKey(), claim.timeKey(), claim.ownerKey(),
                            TENANT_MEMBERS_KEY, PENDING_KEY, SEND_MEMBERS, READY_KEY, SEND_SUBSCRIPTIONS),
                    List.of(claim.deliveryId(), claim.claimToken(), disposition, claim.stage().name()));
            return Long.valueOf(1L).equals(result);
        }
    }

    /** Join the tenant FIFO once, including after crash recovery. Followers are
     * acknowledged off processing and are woken by their predecessor's ack. */
    public boolean waitForTenantPredecessor(ClaimedDelivery claim, String tenantId, Delivery delivery) {
        String queue = TENANT_QUEUE_PREFIX + (tenantId == null ? "" : tenantId);
        String phase = "initial";
        if (delivery.getStatus() == DeliveryStatus.RETRYING) {
            Integer response = delivery.getResponseStatus();
            phase = response != null && response > 0 ? "confirmed" : "retry";
        }
        try (Jedis jedis = jedisPool.getResource()) {
            Object admitted = jedis.eval(ADVANCE_TENANT_HEAD_LUA + """
                    if redis.call('HGET', KEYS[1], ARGV[1]) ~= ARGV[2] then return 0 end
                    local queue = redis.call('HGET', KEYS[2], ARGV[1])
                    if ARGV[3] == 'confirmed' then
                      if queue then advance_head(KEYS[2], KEYS[4], ARGV[1]) end
                      return 1
                    end
                    -- A pre-send retry retains membership across ack. An already
                    -- dispatched retry has left the FIFO and never needs to rejoin.
                    if not queue and ARGV[3] == 'retry' then return 1 end
                    if not queue then
                      queue = KEYS[3]
                      redis.call('RPUSH', queue, ARGV[1])
                      redis.call('HSET', KEYS[2], ARGV[1], queue)
                    end
                    if redis.call('LINDEX', queue, 0) == ARGV[1] then return 1 end
                    return 0
                    """, List.of(claim.ownerKey(), TENANT_MEMBERS_KEY, queue, PENDING_KEY),
                    List.of(claim.deliveryId(), claim.claimToken(), phase));
            return !Long.valueOf(1L).equals(admitted);
        }
    }

    /** A completed handler invocation can defer work without holding up unrelated claims.
     * If the handler already committed a retry schedule, preserve its original due time. */
    public boolean deferOwned(ClaimedDelivery claim) {
        try (Jedis jedis = jedisPool.getResource()) {
            Object result = jedis.eval(FINISH_SEND_LUA + """
                    if redis.call('HGET', KEYS[3], ARGV[1]) ~= ARGV[2] then return 0 end
                    -- An error before tenant identification must retain its processing
                    -- position: no tenant FIFO yet protects it against overtaking.
                    if redis.call('HEXISTS', KEYS[5], ARGV[1]) == 0 then
                      local raw = redis.call('GET', KEYS[6])
                      if not raw then return 0 end
                      local ok, delivery = pcall(cjson.decode, raw)
                      if not ok or type(delivery) ~= 'table' or (delivery.status ~= 'RETRYING' and not delivery._terminal_health) then return 0 end
                    end
                    if not redis.call('LPOS', KEYS[1], ARGV[1]) then return 0 end
                    local lane, successor = prepare_finish(ARGV[4], KEYS[7], KEYS[8], ARGV[1], KEYS[9])
                    redis.call('ZSCORE', KEYS[2], ARGV[1])
                    redis.call('ZADD', KEYS[4], 'NX', ARGV[3], ARGV[1])
                    finish_send(lane, successor, KEYS[7], KEYS[8], ARGV[1], KEYS[9], true)
                    redis.call('LREM', KEYS[1], 1, ARGV[1])
                    redis.call('HDEL', KEYS[3], ARGV[1])
                    redis.call('ZREM', KEYS[2], ARGV[1])
                    return 1
                    """, List.of(claim.processingKey(), claim.timeKey(), claim.ownerKey(), RETRY_KEY,
                            TENANT_MEMBERS_KEY, "delivery:" + claim.deliveryId(), SEND_MEMBERS, READY_KEY, SEND_SUBSCRIPTIONS),
                    List.of(claim.deliveryId(), claim.claimToken(),
                            Long.toString(System.currentTimeMillis() + recoveryIdleMs), claim.stage().name()));
            return Long.valueOf(1L).equals(result);
        }
    }

    /**
     * Atomically quarantine a corrupt stored delivery and resolve only the
     * caller's processing generation. The original delivery key is retained
     * for operator inspection and repair.
     */
    public boolean deadLetterCorruptOwned(ClaimedDelivery claim, long nowMillis) {
        return deadLetterCorruptOwned(claim, nowMillis, null);
    }

    public boolean deadLetterCorruptOwned(ClaimedDelivery claim, long nowMillis, String corruptEventId) {
        return deadLetterCorruptOwned(claim, nowMillis, corruptEventId, null);
    }

    public boolean deadLetterCorruptOwned(ClaimedDelivery claim, long nowMillis, String corruptEventId, String snapshot) {
        return quarantineOwned(claim, nowMillis, corruptEventId, snapshot) == QuarantineOutcome.QUARANTINED;
    }

    /** Outcome of a fenced quarantine attempt. */
    public enum QuarantineOutcome {
        QUARANTINED,
        /** The claim is still owned but the stored row no longer equals the corrupt snapshot. */
        SNAPSHOT_CHANGED,
        /** Another owner or a missing processing entry is responsible for this delivery. */
        NOT_RESOLVED
    }

    public QuarantineOutcome quarantineOwned(ClaimedDelivery claim, long nowMillis, String corruptEventId, String snapshot) {
        requireClaim(claim);
        if (nowMillis < 0) {
            throw new IllegalArgumentException("quarantine time must be non-negative");
        }
        try (Jedis jedis = jedisPool.getResource()) {
            Object result = jedis.eval(DEAD_LETTER_CORRUPT_OWNED_LUA,
                    List.of(FAILED_KEY, claim.processingKey(), claim.timeKey(), claim.ownerKey(),
                            "delivery:" + claim.deliveryId(), TENANT_MEMBERS_KEY, PENDING_KEY, RETRY_KEY, SEND_MEMBERS, READY_KEY, SEND_SUBSCRIPTIONS,
                            SEND_OWNERS, SEND_TIMES),
                    List.of(claim.deliveryId(), claim.claimToken(), Long.toString(nowMillis), Integer.toString(failedMaxLen),
                            corruptEventId == null ? "corrupt_record" : "corrupt_event",
                            corruptEventId == null ? "" : corruptEventId, claim.stage().name(), snapshot == null ? "" : snapshot));
            if (Long.valueOf(1L).equals(result)) return QuarantineOutcome.QUARANTINED;
            return Long.valueOf(-1L).equals(result) ? QuarantineOutcome.SNAPSHOT_CHANGED : QuarantineOutcome.NOT_RESOLVED;
        }
    }

    /**
     * Move stale in-flight deliveries back to pending after a crash.
     *
     * <p>Recovery is age-gated so a newly-started replica does not requeue work
     * another live replica just claimed from the shared processing list. Entries
     * without a timestamp or owner token are first completed with recovery
     * metadata at {@code nowMillis} and get a full idle window; this closes the
     * BLMOVE-to-claim-record race without duplicating active work.
     */
    public long recoverStaleProcessing(long nowMillis, long idleMillis) {
        long cutoff = nowMillis - Math.max(0, idleMillis);
        try (Jedis jedis = jedisPool.getResource()) {
            Object result = jedis.eval(RECOVER_STALE_BATCH_LUA,
                    List.of(PROCESSING_KEY, PROCESSING_CLAIMED_AT_KEY, PENDING_KEY,
                            PROCESSING_CLAIM_OWNER_KEY, RECOVERED_KEY, RETRY_KEY),
                    List.of(Integer.toString(RECOVERY_SCAN_LIMIT), Long.toString(nowMillis), Long.toString(cutoff)));
            return result instanceof Long count ? count : 0L;
        }
    }

    /** Allow one immediate retry across replicas, then leave a persistent failure to stale recovery. */
    public boolean returnAdmissionToFront(ClaimedDelivery claim) {
        try (Jedis jedis = jedisPool.getResource()) {
            Object moved = jedis.eval("""
                    if redis.call('HGET', KEYS[3], ARGV[1]) ~= ARGV[2]
                       or redis.call('LINDEX', KEYS[1], -1) ~= ARGV[1] then return 0 end
                    if redis.call('GET', KEYS[5]) == ARGV[1] then return 0 end
                    redis.call('SET', KEYS[5], ARGV[1], 'PX', ARGV[3])
                    redis.call('ZREM', KEYS[2], ARGV[1])
                    redis.call('LMOVE', KEYS[1], KEYS[4], 'RIGHT', 'RIGHT')
                    redis.call('HDEL', KEYS[3], ARGV[1])
                    return 1
                    """, List.of(PROCESSING_KEY, PROCESSING_CLAIMED_AT_KEY, PROCESSING_CLAIM_OWNER_KEY, PENDING_KEY, ADMISSION_RETRY_KEY),
                    List.of(claim.deliveryId(), claim.claimToken(), Long.toString(recoveryIdleMs)));
            return Long.valueOf(1L).equals(moved);
        }
    }

    /** Transfer the sole ingress claim into its tenant FIFO before admitting another ID. */
    public boolean enqueueForSend(ClaimedDelivery claim, String tenantId) {
        try (Jedis jedis = jedisPool.getResource()) {
            Object ready = jedis.eval(SUBSCRIPTION_QUEUE_LUA + """
                    local id = ARGV[1]
                    if redis.call('HGET', KEYS[3], id) ~= ARGV[2]
                       or redis.call('LINDEX', KEYS[1], -1) ~= id then return 0 end
                    -- Validate the remaining ingress metadata before publishing work.
                    redis.call('ZSCORE', KEYS[2], id)
                    verify_index(KEYS[8])
                    verify_lane_members(KEYS[4])
                    local wake = 0
                    -- Only stale recovery can reissue an outstanding send, even if
                    -- the in-flight list or one of its indexes is under repair.
                    if redis.call('HEXISTS', KEYS[7], id) == 0 and not redis.call('ZSCORE', KEYS[9], id)
                       and not redis.call('ZSCORE', KEYS[11], id) then
                      local lane = redis.call('HGET', KEYS[4], id)
                      if lane then
                        -- A duplicate admission or a replay after a Lua command failed.
                        -- Complete only the missing steps in the originally selected lane.
                        wake = restore_lane(KEYS[8], KEYS[6], lane, id)
                      else
                        -- A deferred first attempt already holds its place in both ordering
                        -- FIFOs. Resume it without queuing behind its own blocked successor.
                        local retained = redis.call('HEXISTS', KEYS[10], id) == 1
                        if retained or redis.call('HEXISTS', KEYS[8], 'resume:' .. id) == 1 then
                          lane = 'dispatch:send:resume:' .. id
                        else
                          lane = KEYS[5]
                        end
                        if not retained then register_order(KEYS[8], id) end
                        local head = append_fifo(lane_index, lane, id)
                        redis.call('HSET', KEYS[4], id, lane)
                        if head then
                          if order_available(lane_index, lane) then wake = offer(KEYS[8], KEYS[6], id)
                          else wake = publish_ready(KEYS[6], id) end
                        end
                      end
                    end
                    redis.call('SREM', 'dispatch:send:readmitting', id)
                    redis.call('RPOP', KEYS[1])
                    redis.call('ZREM', KEYS[2], id)
                    redis.call('HDEL', KEYS[3], id)
                    return wake
                    """, List.of(PROCESSING_KEY, PROCESSING_CLAIMED_AT_KEY, PROCESSING_CLAIM_OWNER_KEY,
                            SEND_MEMBERS, SEND_QUEUE_PREFIX + (tenantId == null ? "" : tenantId), READY_KEY, SEND_OWNERS, SEND_SUBSCRIPTIONS, SEND_TIMES, TENANT_MEMBERS_KEY, RETRY_KEY),
                    List.of(claim.deliveryId(), claim.claimToken()));
            return Long.valueOf(1L).equals(ready);
        }
    }

    private static final String CLAIM_READY_LUA = SUBSCRIPTION_QUEUE_LUA + """
            local count = math.min(redis.call('LLEN', KEYS[1]), 32)
            if count == 0 then return nil end
            verify_index(KEYS[5])
            local legacy = legacy_remaining(KEYS[1])
            local ready_members = KEYS[1] .. ':members'
            redis.call('SCARD', ready_members)
            redis.call('LLEN', KEYS[2])
            for i = 1, count do
              local id = redis.call('LINDEX', KEYS[1], -1)
              if redis.call('HEXISTS', KEYS[4], id) == 0 and not redis.call('ZSCORE', KEYS[3], id)
                 and not redis.call('ZSCORE', KEYS[7], id) then
                local lane = redis.call('HGET', KEYS[6], id)
                if lane and order_available(lane_index, lane) then
                  local eligible = redis.call('LINDEX', lane, 0) == id and in_turn(KEYS[5], id)
                  -- A known follower will be offered by its predecessor.
                  if eligible == nil then
                    redis.call('ZADD', KEYS[3], ARGV[2], id)
                  elseif eligible then
                    -- Claim the admitted target. The handler compares it with the current
                    -- delivery and sends changes through ingress to join both destination FIFOs.
                    local sub, consistent = admitted_subscription(KEYS[5], id)
                    local reserved = reserve(KEYS[5], KEYS[1], sub, id)
                    if reserved == nil then
                      redis.call('ZADD', KEYS[3], ARGV[2], id)
                    elseif reserved then
                      redis.call('ZADD', KEYS[3], ARGV[2], id)
                      redis.call('HSET', KEYS[4], id, ARGV[1])
                      redis.call('SREM', ready_members, id)
                      local claimed = redis.call('LMOVE', KEYS[1], KEYS[2], 'RIGHT', 'LEFT')
                      if legacy > 0 then redis.call('DECR', KEYS[1] .. ':legacy-remaining') end
                      return {claimed, consistent and sub and string.sub(sub, #'subscription:' + 1) or false}
                    end
                  end
                elseif (lane or (not detached_resume(KEYS[5], id) and not retired_delivery(KEYS[5], KEYS[6], KEYS[2], id))) and
                   redis.call('SISMEMBER', 'dispatch:send:readmitting', id) == 0 and
                   (legacy > 0 or redis.call('SISMEMBER', ready_members, id) == 1
                    or redis.call('HGET', KEYS[5], 'delivery:' .. id)) then
                  -- Indexed or previously reserved work survives tenant index repair.
                  redis.call('ZADD', KEYS[3], 'NX', ARGV[2], id)
                end
              end
              -- Drop the hint for an owned, completed, parked or unresolved head.
              redis.call('SREM', ready_members, id)
              redis.call('RPOP', KEYS[1])
              if legacy > 0 then legacy = redis.call('DECR', KEYS[1] .. ':legacy-remaining') end
            end
            if redis.call('LLEN', KEYS[1]) > 0 then return 0 end
            return nil
            """;
    private static final String CLAIM_READY_SHA = scriptDigest(CLAIM_READY_LUA);
    private static final List<String> CLAIM_READY_KEYS = List.of(READY_KEY, SENDING_KEY, SEND_TIMES,
            SEND_OWNERS, SEND_SUBSCRIPTIONS, SEND_MEMBERS, RETRY_KEY);

    private static String scriptDigest(String script) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(utf8(script)));
        } catch (NoSuchAlgorithmException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    public ClaimedDelivery claimReady() {
        String token = UUID.randomUUID().toString();
        try (Jedis jedis = jedisPool.getResource()) {
            Object result;
            do {
                var args = List.of(token, Long.toString(System.currentTimeMillis()));
                try {
                    result = jedis.evalsha(CLAIM_READY_SHA, CLAIM_READY_KEYS, args);
                } catch (JedisNoScriptException coldCache) {
                    result = jedis.eval(CLAIM_READY_LUA, CLAIM_READY_KEYS, args);
                }
            } while (Long.valueOf(0L).equals(result));
            if (result == null) return null;
            List<?> binding = (List<?>) result;
            return new ClaimedDelivery((String) binding.get(0), token, Stage.SEND, (String) binding.get(1));
        }
    }

    /** A repaired target joins both destination queues as a new admission. */
    public boolean requeueChangedTarget(ClaimedDelivery claim) {
        return finishClaim(claim, "REROUTE");
    }

    /** Reissue a stale send at the head of its own tenant queue. */
    public long recoverStaleSends(long cutoff) {
        try (Jedis jedis = jedisPool.getResource()) {
            return (long) jedis.eval(READY_QUEUE_LUA + ORDER_AVAILABLE_LUA + FRONT_ELIGIBLE_LUA + """
                    local ids = redis.call('ZRANGEBYSCORE', KEYS[2], '-inf', ARGV[1], 'LIMIT', 0, ARGV[2])
                    if #ids == 0 then return 0 end
                    redis.call('LLEN', KEYS[1])
                    redis.call('HLEN', KEYS[3])
                    local moved = 0
                    for _, id in ipairs(ids) do
                      local lane = redis.call('HGET', KEYS[6], id)
                      local fifo = redis.call('HGET', KEYS[7], 'order:' .. id)
                      local sub = redis.call('HGET', KEYS[7], 'delivery:' .. id)
                      if lane and order_available(lane_index, lane) and redis.call('LINDEX', lane, 0) == id
                         and order_available(KEYS[7], fifo) and (not sub or wait_available(KEYS[7], wait_key(sub))) then
                        redis.call('ZSCORE', KEYS[5], id)
                        moved = moved + publish_ready(KEYS[4], id)
                        redis.call('ZREM', KEYS[5], id)
                        -- Keep the subscription reserved for this head during redelivery.
                        redis.call('LREM', KEYS[1], 1, id)
                        redis.call('HDEL', KEYS[3], id)
                        redis.call('ZREM', KEYS[2], id)
                      elseif not lane and not redis.call('HGET', KEYS[3], id) and detached_resume(KEYS[7], id)
                         and not redis.call('LPOS', KEYS[1], id) then
                        -- Earlier builds could consume a due admission after a replayed hint
                        -- created just a timestamp. Restore the missing ingress handoff once.
                        if not redis.call('ZSCORE', KEYS[5], id) and not redis.call('LPOS', KEYS[8], id)
                           and not redis.call('LPOS', KEYS[9], id) then
                          -- A detached resume holds its place; admit it ahead of new ingress
                          -- unless another readmission is already in flight (#205).
                          if front_eligible(id, KEYS[8]) then
                            redis.call('SADD', 'dispatch:send:readmitting', id)
                            redis.call('RPUSH', KEYS[8], id)
                          else
                            redis.call('LPUSH', KEYS[8], id)
                          end
                          moved = moved + 1
                        end
                        redis.call('ZREM', KEYS[2], id)
                      elseif lane and redis.call('TYPE', lane).ok == 'list'
                         and not redis.call('HGET', KEYS[3], id) and redis.call('LINDEX', lane, 0) ~= id
                         and (redis.call('LPOS', lane, id) or redis.call('LPOS', overflow_key(lane), id)) then
                        redis.call('ZREM', KEYS[2], id)
                      elseif not lane and not redis.call('HGET', KEYS[3], id) and retired_delivery(KEYS[7], KEYS[6], KEYS[1], id) then
                        redis.call('ZREM', KEYS[2], id)
                      elseif #ids == tonumber(ARGV[2]) then
                        -- Revisit unresolved claims after older due claims get a turn.
                        redis.call('ZADD', KEYS[2], tonumber(ARGV[1]) + 1, id)
                      end
                    end
                    return moved
                    """, List.of(SENDING_KEY, SEND_TIMES, SEND_OWNERS, READY_KEY, RETRY_KEY, SEND_MEMBERS, SEND_SUBSCRIPTIONS,
                            PENDING_KEY, PROCESSING_KEY),
                    List.of(Long.toString(cutoff), Integer.toString(RECOVERY_SCAN_LIMIT)));
        }
    }

    /** Restore a retry schedule only while the caller owns the processing claim. */
    public boolean scheduleRetryOwned(ClaimedDelivery claim, long nextRetryAtMillis) {
        requireClaim(claim);
        if (nextRetryAtMillis < 0) {
            throw new IllegalArgumentException("next retry time must be non-negative");
        }
        try (Jedis jedis = jedisPool.getResource()) {
            Object result = jedis.eval(SCHEDULE_RETRY_OWNED_LUA,
                    List.of(claim.ownerKey(), RETRY_KEY),
                    List.of(claim.deliveryId(), claim.claimToken(),
                            Long.toString(nextRetryAtMillis)));
            return Long.valueOf(1L).equals(result);
        }
    }

    /** Pop deliveries ready for retry (score <= now). Returns up to limit IDs. */
    public List<String> popRetryReady(long nowMillis, int limit) {
        try (Jedis jedis = jedisPool.getResource()) {
            if (limit <= 0) {
                return List.of();
            }
            Object result = jedis.eval(REQUEUE_RETRY_BATCH_LUA,
                    List.of(RETRY_KEY, PENDING_KEY, PROCESSING_CLAIM_OWNER_KEY, SEND_OWNERS),
                    List.of(Long.toString(nowMillis), Integer.toString(limit)));
            if (!(result instanceof List<?> values)) {
                return List.of();
            }
            return values.stream()
                    .map(value -> value instanceof byte[] bytes
                            ? new String(bytes, java.nio.charset.StandardCharsets.UTF_8)
                            : String.valueOf(value))
                    .toList();
        }
    }

    public enum TenantPosition { RELEASE, RETAIN, CLAIM_RESOLVED }

    public sealed interface ClaimOutcome permits NoClaim, ClaimedDelivery {}
    public enum NoClaim implements ClaimOutcome { EMPTY, QUARANTINED }

    /** The stored row moved to a different subscription while this send was in progress. */
    public static final class DeliveryTargetChangedException extends IllegalStateException {}

    public enum Stage { ADMISSION, SEND }

    public record ClaimedDelivery(String deliveryId, String claimToken, Stage stage, String subscriptionId) implements ClaimOutcome {
        public ClaimedDelivery(String deliveryId, String claimToken) {
            this(deliveryId, claimToken, Stage.ADMISSION, null);
        }

        String commitTarget() {
            if (stage == Stage.ADMISSION) return "";
            if (subscriptionId == null || subscriptionId.isBlank()) throw new DeliveryTargetChangedException();
            return subscriptionId;
        }

        String ownerKey() { return stage == Stage.SEND ? SEND_OWNERS : PROCESSING_CLAIM_OWNER_KEY; }
        String timeKey() { return stage == Stage.SEND ? SEND_TIMES : PROCESSING_CLAIMED_AT_KEY; }
        String processingKey() { return stage == Stage.SEND ? SENDING_KEY : PROCESSING_KEY; }

        public ClaimedDelivery {
            java.util.Objects.requireNonNull(stage, "delivery claim stage is required");
            if (deliveryId == null || deliveryId.isBlank()
                    || claimToken == null || claimToken.isBlank()) {
                throw new IllegalArgumentException("delivery claim id and token are required");
            }
        }
    }

    private static void requireClaim(ClaimedDelivery claim) {
        java.util.Objects.requireNonNull(claim, "delivery claim is required");
    }
}
