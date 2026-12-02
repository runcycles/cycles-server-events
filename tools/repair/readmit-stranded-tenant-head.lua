-- Readmit the head of one legacy tenant FIFO that an events worker before the
-- #203 fix left stranded. Safe to run against a live deployment and to repeat:
-- it changes nothing unless the head is detached from every queue, lane, claim
-- and scheduled retry, and it publishes at most one wakeup.
--
--   redis-cli --scan --pattern 'dispatch:ordering:tenant:*' | while read -r fifo; do
--     redis-cli --eval tools/repair/readmit-stranded-tenant-head.lua "$fifo"
--   done
--
-- Returns the readmitted delivery ID, or nil when the head was not stranded.
local fifo = KEYS[1]
local id = redis.call('LINDEX', fifo, 0)
if not id then return nil end
if redis.call('HGET', 'dispatch:ordering:members', id) ~= fifo then return nil end
if redis.call('HEXISTS', 'dispatch:sending:subscriptions', 'resume:' .. id) == 0 then return nil end
if redis.call('HEXISTS', 'dispatch:send:members', id) == 1 then return nil end
if redis.call('HEXISTS', 'dispatch:sending:claim_owner', id) == 1
   or redis.call('ZSCORE', 'dispatch:sending:claimed_at', id)
   or redis.call('LPOS', 'dispatch:sending', id) then return nil end
if redis.call('HEXISTS', 'dispatch:processing:claim_owner', id) == 1
   or redis.call('LPOS', 'dispatch:processing', id)
   or redis.call('LPOS', 'dispatch:pending', id) then return nil end
if redis.call('SISMEMBER', 'dispatch:send:readmitting', id) == 1
   or redis.call('ZSCORE', 'dispatch:retry', id) then return nil end
local staged = redis.call('TYPE', 'dispatch:recovery:staged').ok
if staged == 'list' and redis.call('LPOS', 'dispatch:recovery:staged', id) then return nil end
if staged == 'zset' and redis.call('ZSCORE', 'dispatch:recovery:staged', id) then return nil end
if staged == 'set' and redis.call('SISMEMBER', 'dispatch:recovery:staged', id) == 1 then return nil end
if staged == 'hash' and redis.call('HEXISTS', 'dispatch:recovery:staged', id) == 1 then return nil end
if staged == 'string' then return nil end
-- Pending first: if that write is rejected, nothing changed and a rerun retries.
-- RPUSH puts it at the consuming end, ahead of any pending backlog.
redis.call('RPUSH', 'dispatch:pending', id)
redis.call('SADD', 'dispatch:send:readmitting', id)
return id
