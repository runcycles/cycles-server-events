# Cycles Protocol v0.1.25 — Events Server Implementation Audit

## 2026-12-30 — Release preparation for 0.1.25.36

The Maven revision, `CLAUDE.md` and the load-test image default are aligned at 0.1.25.36. The release carries #218 (Jackson 2.21.10 / 3.1.10, below) and no other runtime change.

## 2026-12-30 — Jackson 2.21.10 / 3.1.10 security update (0.1.25.36)

**Problem.** Spring Boot 4.0.11 manages Jackson 2.21.9 and 3.1.9. Both are affected by CVE-2026-142547 (`jackson-core`: property names built to collide use excessive CPU when JSON is parsed from bytes) and by CVE-2026-142546, CVE-2026-150521 and GHSA-268j-6pjg-73vh (`jackson-databind`: polymorphic types). The published CVEs are rated medium. Dependabot did not report them.

**Exposure.** The worker parses JSON from Redis as strings, which the affected `jackson-core` code does not handle. HTTP requests to it are parsed from bytes, so CVE-2026-142547 applies to them. No type here uses `@JsonTypeInfo` or default typing, so no exposure to the three `jackson-databind` issues was found. No attack was tried.

**Change.** `jackson-2-bom.version` is 2.21.10 and `jackson-bom.version` is 3.1.10. #216 removed such overrides because they had fallen below Boot's versions, so the comment in `pom.xml` says when to remove these: once Boot manages Jackson releases with the fixes. The newest releases of each Boot 4 line (4.0.11, 4.1.4 and 4.2.1) do not yet. No application code or YAML contract changes.

**Verification.** The full suite passes, including the real-Redis integration tests, and the coverage gate is met. Every packaged `jackson-core` and `jackson-databind` is 2.21.10 or 3.1.10. This matches the same change in cycles-server and cycles-server-admin.

## 2026-12-28 — Release preparation for 0.1.25.35

The Maven revision, `CLAUDE.md` and the load-test image default are aligned at 0.1.25.35. The release carries #216 (Spring Boot 4.0.11, below) and no other runtime change.

Stale facts in this file are corrected: the service version, the Jedis (8.1.0) and JaCoCo (0.8.16) versions, and the Current Assessment bullet that still described one fleet-wide send lane.

## 2026-12-27 — Spring Boot 4.0.11 security update (no version bump)

**Problem.** The `tomcat.version` override held Tomcat at 11.0.27, covered by GHSA-hjgg-fgrg-v37h (critical, CVE-2026-118028, `RewriteValve`). Dependabot did not report it. This service does not use `RewriteValve`, so no exposure was found. The Boot advisory fixed in the same line (GHSA-qrf8-rpgm-gx6r) does not apply here, because the service has no Spring Security dependency.

**Change.** The parent moves from Boot 4.0.8 to 4.0.11, which manages Spring Framework 7.0.12, Tomcat 11.0.30 and the Jackson 2.21.9 / 3.1.9 BOMs. The `tomcat.version`, `jackson-2-bom.version` and `jackson-bom.version` overrides are removed because they would now hold those libraries below Boot's versions. No application code or YAML contract changes. This matches cycles-server #317.

## 2026-12-09 — Release preparation for 0.1.25.34

The Maven revision, `CLAUDE.md` and the load-test image default are aligned at 0.1.25.34. The release carries #210 (RESP3 warning, below) and no other code change.

## 2026-12-07 — Silence the Jedis RESP3 auto-negotiation warning

**Symptom.** While Redis was unreachable (`UnknownHostException: redis`), every reconnect attempt by `DispatchLoop`, `EvidenceWorker` and `DispatcherEventOutboxPublisher` logged two WARN lines. One was the real connection failure. The other was Jedis saying it "does not support RESP3 protocol auto-negotiation", so the noise doubled during an outage. The warning also appears once per new pooled connection in normal operation.

**Cause.** Since Jedis 7/8, `DefaultJedisClientConfig` enables protocol auto-negotiation by default. The legacy `Jedis`/`JedisPool` API cannot use RESP3, so it turns negotiation off and logs a WARN each time it creates a connection.

**Fix.** `RedisConfig.clientConfig()` sets `autoNegotiateProtocol(false)`. The wire protocol stays RESP2, the same as before, so no commands or Lua scripts change. `RedisConfigTest.clientConfigDisablesResp3AutoNegotiationForLegacyJedisApi` checks the setting.

## 2026-12-02 — Release preparation for 0.1.25.33

This release includes PR #201 (multi-architecture release images), PR #202 (`tools/load-test/run-benchmark.sh`), PR #204 (the #203 dispatch stall fix and the randomized dispatch-order test) and PR #206 (#205, readmissions ahead of new ingress). The Lua changes introduce no new Redis keys or command names, so the namespace grants in OPERATIONS.md are unchanged. An ACL that restricts commands per key needs `HEXISTS` on `dispatch:send:members` and `ZSCORE` on `dispatch:recovery:staged`, which `front_eligible` now reads. The repair script also needs `TYPE` on the staged key and the membership command for its type.

A rolling upgrade preserves first-send order. Codex's static review of `v0.1.25.32..main` found no mixed-version interleaving that reverses tenant or subscription order, duplicates a send, or adds a deadlock: a 0.1.25.33 worker declines front priority when a 0.1.25.32 copy or marker exists. Older workers still publish readmissions behind new ingress. Until the last 0.1.25.32 worker exits, they can also strand a tenant head through #203, because their `RETAIN` ack parks a follower without republishing a dropped wakeup. Heads stranded this way need the repair script. The Maven revision and load-test image default are 0.1.25.33. `run-benchmark.sh` keeps 0.1.25.32 as its comparison baseline, and its note that releases through 0.1.25.32 are amd64-only remains accurate.

## 2026-12-01 — Readmissions go ahead of new ingress (#205)

**Symptom.** Every `RandomizedDispatchOrderIntegrationTest` run had one fleet-wide gap of 19–39 s starting 1–3 s in, with no delivery succeeding for any tenant. The stall watchdog showed retargeted and retried heads in `dispatch:pending` behind about 357 entries not yet admitted for the first time. Admission ran at roughly 25 per second.

**Cause.** `dispatch:pending` is consumed from the right (`BLMOVE ... RIGHT`), and admin ingress `LPUSH`es new deliveries on the left. Every readmission also `LPUSH`ed, so a readmitted delivery waited behind the whole backlog. That matters for readmissions that still hold an ordering position: a woken tenant successor, a resumed pre-send deferral, a pre-send retry, and the #203 rewake. Each keeps its tenant FIFO, send lane or resume marker, so its tenant, and every subscription order list it heads, waits for it. Stale-processing recovery and `returnAdmissionToFront` already restored entries to the right.

**Fix.** A readmission goes to the consuming end (`RPUSH`) only when it holds its place and is the only copy of the delivery in the admission pipeline. One Lua function, `front_eligible`, is shared by the three worker scripts that can publish to the front. The standalone repair script applies equivalent guards of its own. The function requires:

- a subscription order entry (`order:{id}` in `dispatch:sending:subscriptions`)
- no send lane (`dispatch:send:members`) and no send claim (`dispatch:sending:claim_owner`)
- no other readmission in flight (`dispatch:send:readmitting`)
- no copy staged by recovery (`dispatch:recovery:staged`), mid-admission (`dispatch:processing`, read directly to cover the moment between `BLMOVE` and claim registration) or already in `dispatch:pending`
- for a wakeup, also no scheduled retry (`dispatch:retry`)

Such a delivery holds its place. Its tenant, and every subscription order list it heads, wait for it, and admission registers no new positions for it: it joins its own `dispatch:send:resume:{id}` lane. Every front publisher adds the readmitting marker, and admission clears it, so at most one front copy of a delivery exists at a time. A second publication (a wakeup and a due retry, or a repeated poll) joins behind earlier work. Any other copy, whether pending, staged or mid-admission, could change the delivery's state before the front copy is consumed: it could clear the marker or be rerouted. So any other copy also disqualifies the front.

Paths that can publish to the front:

- `advance_head` successor wakeups for a parked follower
- the retry batch. Within one poll, front retries are pushed in reverse so the earliest due is admitted first.
- the stale-send ingress restore of a detached resume
- `tools/repair/readmit-stranded-tenant-head.lua` (requires a resume marker and no readmission or retry)

Paths that keep the back (`LPUSH`), as before:

- retargets (`REROUTE`) and dispatched retries, which take new positions on admission
- retries or successors that still own a send lane
- legacy-only tenant FIFO members without an order entry, which are ordered on a shared subscription only by admission order
- the #203 `RETAIN` rewake. It is published before the same script removes the lane, so a later failure in that script must not leave a priority copy next to a live lane. It is rare, so its latency does not matter.

The retry batch hands each retry off completely (marker, publication, removal from `dispatch:retry`) before the next, in the same order as before this change. A rejected write leaves that retry scheduled with its marker, so a later poll publishes it once, behind earlier work.

Partial-write cases assume the documented worker ACL. Stale-processing recovery already `RPUSH`es to `dispatch:pending`, so a worker that may `LPUSH` but not `RPUSH` there, or may not write the hashes and sets it already uses, is misconfigured.

Codex review shaped the rule over six rounds:

1. **Every readmission to the front.** Rejected. Two retargets were admitted last-in first-out. A promoted dispatched retry could overtake a partially admitted delivery replayed by `returnAdmissionToFront`, leaving the two in opposite orders in the subscription FIFO and the tenant lane, with neither able to send.
2. **Tenant FIFO membership or a send lane as the test.** Rejected. An inherited-lane retry could be claimed through a replayed ready hint and rerouted while its front copy remained. Two legacy-only retries on one subscription could swap first attempts.
3. **An order entry and no send lane.** Not enough: a successor woken while still sending got a front copy that could outlive its lane.
4. **One front copy per delivery.** A wakeup and a due retry for the same delivery, as after a lost reply, could otherwise both publish front copies. The second one could run after the first rerouted, and take new positions ahead of a replay.
5. **No copy mid-admission.** A duplicate ingress copy being admitted when the wakeup fired could clear the marker, be rerouted, and leave the front copy to take new positions ahead of an earlier retarget.
6. **Only copy in the pipeline.** Adopted. A duplicate still in pending, or staged by recovery, could run after the front copy rerouted the delivery, and take new positions ahead of an earlier retarget. All conditions now live in one function.

**Trade-off.** New ingress waits while front readmissions are queued. Across polls and replicas, front readmissions follow push order rather than due order. This does not change delivery order, because each one already has its subscription order entry and tenant position. Their volume is bounded by tenant handoffs, due pre-send retries (`dispatch.retry.batch-size` per poll, 100 by default) and recovery, so a sustained stream of them can delay new ingress while it lasts.

**Tests.**

- `retriesHoldingTheirPlaceAreAdmittedAheadOfNewIngressInDueOrder`: two heads deferred before HTTP go ahead of earlier ingress, earliest due first, while a dispatched retry from the same batch joins behind it.
- `wokenTenantSuccessorIsAdmittedAheadOfNewIngress`: a resumed head, and then the parked follower it wakes, are admitted before ingress that arrived while they waited.
- `wakeupForAFollowerStillSendingJoinsBehindEarlierIngress`: a follower woken while it owns its send lane is admitted after earlier ingress.
- `wakeupForAFollowerWithACopyStillPendingJoinsBehindEarlierWork`: the same with the duplicate still in pending.
- `wakeupForAFollowerWithACopyInAdmissionJoinsBehindEarlierWork`: a follower woken while a duplicate copy is mid-admission gets a back copy.
- `aSecondPublicationOfAFrontReadmissionJoinsBehindEarlierWork`: a deferred follower woken by its predecessor and then promoted by the retry scheduler gets two copies, both behind earlier ingress.
- `rejectedRetryPromotionLeavesTheBatchScheduled` and `partiallyRejectedRetryPromotionHandsEachRetryOffOnce`: with `RPUSH` or `LPUSH` denied, each retry is handed off at most once and the rest stay scheduled.
- `reroutedDeliveriesKeepTheirAdmissionOrder`: two retargets keep their order on the new subscription.
- `recoveredFollowerIsParkedOnceAndAQuarantinedHeadReleasesIt` (a legacy-only follower) keeps its original expectation: earlier ingress goes first.
- The #203 ACL tests deny `LPUSH`, which again publishes the rewake.
- Mocked `DeliveryQueueRepositoryTest` stubs are unchanged: the shared function names its keys directly.

**Result.** Same machine, randomized run with default fault rates, final rule:

- **Seed 20261201** (two runs): the largest gap in the first 30 s fell from 28.7 s to 5.1–5.2 s, and total drain time from 133 s to 123–139 s.
- **Seed 3** (three runs): the largest first-30-second gap fell from 21.8 s to 5.0–5.1 s in two runs. One run, which also drained slowest, had 14.4 s. Total drain time went from 131 s to 114–134 s.
- **Remaining gaps:** usually one or two overlapping 5 s deferral windows (`recovery-idle-ms=5000`). Drain time varies by about 20 s between identical runs on this machine, so this change claims no drain-time improvement.

`mvn -B verify -Pintegration-tests`: 777 tests, coverage checks met.

## 2026-12-01 — Load-test runner for deployment comparisons

`tools/load-test` measured one deployment per Compose invocation and left result collection to the operator. The runner behind the published per-tenant dispatch comparison lived only in the documentation site. It now lives here as `tools/load-test/run-benchmark.sh`, next to the harness it drives, and accepts a local image reference as well as a release, so a checkout can be compared against a published release with the same script.

The runner gives each invocation a unique Compose project, runs Compose in the background so an interrupt reaches its trap, and removes containers, volumes, network and the built load image on exit or signal. A teardown failure fails the run. Before appending, every measured record must match the field sequence `dispatch.py` prints and arrive in the harness's fast/mixed order, and the count must equal `2 × LOAD_REPEATS`. Worker count, tenant count (2 to `LOAD_COUNT`, as `dispatch.py` requires), `LOAD_COUNT` and `LOAD_REPEATS` are validated before Docker starts. An image reference is checked only for characters that would break the JSON label (quotes, backslashes, whitespace, control characters); Docker validates the reference itself, so registry forms such as `[::1]:5000/team/worker:dev` work. Numbers in a record must be valid JSON numbers (no leading zeros). `.gitattributes` keeps shell scripts LF so they run from Windows checkouts mounted into Linux.

Verification: stub-Docker tests cover a good release and an image reference (records identical to the published format), invalid characters, malformed and duplicated records, a leading-zero number, tenant bounds, teardown failure and an octal-looking `LOAD_REPEATS`. The argument check behaves identically under Git Bash, bash, BusyBox `sh` and dash. Real runs at `LOAD_COUNT=160` passed for a local build of main (1 worker, 8 tenants) and 0.1.25.32 (2 workers, 16 tenants) with no containers or load images left behind. No application code changed.

## 2026-12-01 — Retained follower stranded when its wakeup was dropped (#203)

**Symptom.** Under pre-send deferrals, dispatch intermittently stopped for every tenant. Followers of a deferred tenant head were left in `dispatch:ordering:tenant:{tenant}` with `resume:` markers in `dispatch:sending:subscriptions`, but in no send lane, the ready list, pending, processing or retry. Each stranded follower headed a subscription order list, so other tenants' heads on those subscriptions never ran.

**Root cause.** A deferred head resumes through its own lane (`dispatch:send:resume:{id}`), so its tenant's next delivery can hold a send claim at the same time. Inside the handler, `waitForTenantPredecessor` serializes the two through the tenant FIFO. The losing interleaving:

1. Follower F calls `waitForTenantPredecessor` while resumed head P is the FIFO head, so the handler will return `RETAIN`.
2. P's `RELEASE` ack runs `advance_head` and pushes F to pending as its only wakeup.
3. Admission claims that wakeup. `enqueueForSend` sees F's outstanding send claim and drops the entry as a duplicate, removing F from `dispatch:send:readmitting`.
4. F's `RETAIN` ack parks it with a `resume:` marker. Nothing else will wake it.

The trace that showed this came from a test-only `TracingDeliveryQueueRepository`, which records each queue call with its thread and result. Redis `MONITOR` slowed Redis enough to hide the race.

**Fix.** A SEND-stage `RETAIN` ack now checks whether the retained delivery already heads its tenant FIFO. If no readmission is in flight (`dispatch:send:readmitting`) and no retry is scheduled (`dispatch:retry`), the ack pushes the wakeup itself, in the same script that parks the delivery. A waiting follower can only become the head after its predecessor advanced. A pre-send retry can also head the FIFO when it returns `RETAIN`, but it has a `dispatch:retry` score, so the guard keeps it from being sent before its due time. When the original wakeup is still queued, the readmitting marker prevents a second copy. The replacement wakeup is written before any other write in the script, `dispatch:pending` first. If that write is rejected (an ACL that denies `LPUSH`, or a wrong-typed key), the claim and lane are preserved, no readmitting marker is left, and the ack can be retried. Only `prepare_finish`'s legacy bookkeeping initialization may already have run. The worker already needs these writes for `advance_head` and `REROUTE`. The repair script uses the same order. ADMISSION-stage claims are unchanged: the dispatcher hands admissions to `enqueueForSend`, and an ADMISSION ack clears its readmitting marker first, so the check would not be reliable there.

**Tests.**

- `RedisAtomicityIntegrationTest.followerParkedWhileItsWakeupWasDroppedIsWokenByItsOwnRetainAck` reproduces the interleaving step by step. It failed before the fix ("follower must be readmitted").
- `retainedFollowerIsNotWokenTwiceWhileItsWakeupIsStillQueued` covers the ordering where the wakeup is still queued.
- `RandomizedDispatchOrderIntegrationTest` runs the real dispatcher against Testcontainers Redis with 720 deliveries from 12 tenants across nine shared system subscriptions. While they drain, the receiver retargets about 12% of first requests in flight and answers about 10% with 503, and a chaos thread briefly removes signing secrets so heads defer before HTTP. It asserts that every delivery succeeds at the subscription its row names, that the queues drain, that first attempts arrive in enqueue order per tenant and per subscription, and that `cycles_webhook_delivery_retargeted_result_total` equals the injected retargets. `-Ddispatch.random.seed`, `-Ddispatch.random.deliveries`, `-Ddispatch.random.retarget-rate`, `-Ddispatch.random.retry-rate`, `-Ddispatch.random.deferrals`, `-Ddispatch.random.secret-off-ms` and `-Ddispatch.random.secret-on-ms` reproduce or narrow a run. On a timeout it prints delivery statuses, every `dispatch:*` key, the queue trace for stranded deliveries, and the scheduler threads. The seed fixes the workload and the receiver's per-delivery faults, but thread timing decides which sends meet a missing secret, so a seed does not replay an interleaving exactly. The trace records Java call completions, which can be ordered differently from Redis execution. This was the run PR #189 cited but never committed.
- `DeferredHeadFollowersIntegrationTest` covers the single-deferral case.
- `failedWakeupPublicationLeavesTheRetainAckRetryable` acks through a Redis ACL user denied only `LPUSH`. The ack fails with the lane intact and no readmitting marker, and succeeds as the normal user. The repair test applies the same ACL to the script. Both tests fail if the two publication writes are reversed.
- `operatorReadmissionDrainsAFollowerStrandedByAnEarlierVersion` recreates a strand left by an earlier version and runs `tools/repair/readmit-stranded-tenant-head.lua`. The script readmits the follower once (a second run returns nil), and the follower and a delivery from another tenant blocked behind it on the same subscription both drain. The script changes nothing unless the head has a `resume:` marker, is in no lane, send claim, processing or pending entry, recovery staging or scheduled retry, and has no readmission in flight.

**Randomized-run budget.** Isolated runs took 109–176 s and one under the full `verify` took 185 s, so the drain budget is now 300 s. Every run had one fleet-wide gap of 19–39 s starting 1–3 s in. A stall watchdog (`-Ddispatch.random.stall-dump-seconds`, default 60) dumps Redis state, the recent queue trace and the scheduler threads while a gap is live (sender threads are virtual and do not appear in `Thread.getAllStackTraces()`). It showed retargeted and retried heads waiting behind about 357 not-yet-admitted entries in `dispatch:pending`, at roughly 25 admissions per second. That is readmission latency, not a lost wakeup: it drains on its own and is tracked separately in #205. Later gaps of 10–15 s match two or three overlapping 5 s deferral windows (`recovery-idle-ms=5000`).

## 2026-12-01 — Multi-platform release images

Release images were published for `linux/amd64` only, so ARM hosts (including Apple Silicon) ran the worker under emulation. That distorts timings in the `tools/load-test` benchmark and in any local evaluation.

The release workflow now builds `linux/amd64` and `linux/arm64` images separately, loads each for a blocking Trivy scan, and pushes them only after both scans pass. Trivy runs with `TRIVY_IMAGE_SRC=docker`, so a failed local lookup cannot fall back to scanning an already published tag. The version and `latest` tags are then created with `docker buildx imagetools create` from the registry digests this run pushed, so an overlapping run cannot mix its builds into the index. The privileged binfmt image used by `setup-qemu-action` is pinned by digest, and each SARIF upload runs only if its report exists. The per-platform `VERSION-amd64` and `VERSION-arm64` tags remain published. The Dockerfile's Maven stage runs on `$BUILDPLATFORM`, so the JAR is built natively and only the runtime layer is emulated during the arm64 build. SARIF results upload under separate categories (`trivy-container`, `trivy-container-arm64`).

Verification: local `docker buildx build` for both platforms succeeded (62 s and 84 s); the arm64 image reported `linux/arm64`, ran as `aarch64` under emulation against Redis and returned `{"status":"UP"}` from `/actuator/health/readiness`. The push and `imagetools` steps run on a published release or a manual `workflow_dispatch`, and were not executed locally. No application code changed, so test coverage is unaffected.

## 2026-12-01 — Release preparation for 0.1.25.32

This release includes PR #198 and PR #199. It preserves terminal checkpoints across Redis 7 ACL denials, restores delivery history after retargeting, quarantines unreadable outbox tasks and matches IPv6 allowlist literals across equivalent spellings. The upgrade notes list the Redis permissions for both terminal scripts and explain partial writes on Redis 6. The Maven revision and load-test image default are 0.1.25.32.

## 2026-12-01 — IPv6 allowlist literals and #198 follow-ups

`WebhookUrlGuard` now canonicalizes a bracketed IPv6 pattern host with okhttp, the same parser that produces the target host. The admin `WebhookUrlValidator` compares IPv6 literals exactly as written, so it accepted `https://[2001:0db8::1]/*` together with that URL, while events compared the canonical target `[2001:db8::1]` against the literal pattern and blocked every delivery. Admin is stricter only in the safe direction: there, a pattern and URL written in different forms are rejected when the subscription is saved. A malformed literal such as `[2001::db8::1]` matches nothing. `WebhookUrlGuardTest.patternsRespectOriginAndPathBoundaries` covers non-canonical, different and malformed literals.

The CHANGELOG now records #198, including the new history-index ACL commands and dead-letter fields. OPERATIONS.md states that all-or-nothing terminal writes need Redis 7. The #198 entry below now has a date in its heading.

## 2026-12-01 — Terminal delivery writes, outbox quarantine and IPv6 allowlists

Terminal failure and success scripts check their Redis inputs before writing. On Redis 7 and later they check permission for each planned write, including the optional auto-disable alert. The scripts clear the terminal receipt last. When a delivery was retargeted after HTTP, the final row identifies the subscription that answered, and any moved history index entry returns to that subscription with its original score.

Outbox quarantine records the task ID, payload key and Redis type when the payload cannot be read as a string. A host wildcard now covers an IPv6 literal under the same scheme, port and path rules as the admin service.

## 2026-11-30 — Release preparation for 0.1.25.31

The Maven revision, version example and load-test image default are aligned at 0.1.25.31. The release includes PR #195 and PR #196. It ships with `cycles-server-admin` 0.1.25.57, whose `WebhookUrlValidator` applies the same per-component allowlist rules (admin PR #271). Before the release, `mvn -B verify -Pintegration-tests` passed 759 tests at 98.00% line and 96.09% branch coverage.

## 2026-11-30 — Allowlist compatibility and checkpoint follow-ups

Review of main at `ff61f40` (PR #195) found five important and five minor problems. All are fixed here.

- **Allowlist matching (important).** PR #195's matcher let a path `*` match one segment, rejected any query or fragment the pattern did not name, and never matched scheme-less patterns. Subscriptions that admin's `WebhookUrlValidator` accepts, including the spec example `https://*.example.com/*` with `/v1/events` or `?token=1`, were therefore failed permanently at delivery. The host is still matched per component, so a wildcard cannot move the effective host. A path `*` now spans segments. A pattern whose path ends in `*` and has no query or fragment of its own accepts any query and fragment. Scheme-less and `*://` patterns match either web scheme, still subject to `allow_http`. Literal rule host labels are converted to punycode, so Unicode hosts match the transport's ASCII form. The admin validator still matches `*` across the whole URL and needs its own fix.
- **Corrupt subscription row (important).** It no longer quarantines its valid deliveries as `corrupt_record`. They are marked FAILED with the error `Subscription record is corrupt` and the metric reason `subscription_corrupt`, like a missing subscription. The spec's `system.webhook_delivery_failed` rule covers exhausted retries only, so no meta-event is emitted.
- **Retry checkpoint after a lost reply (important).** A checkpoint is written only while the stored row still holds the pre-send attempt count. If the retry commit already applied and only its reply was lost, Redis returns `-8` and no stale receipt is written over the committed row.
- **Retargeted checkpoint (important).** A terminal receipt names the subscription actually contacted. Recovery finalizes that subscription's health and the delivery outcome even if the row was retargeted later. Such a receipt was quarantined before. A retry receipt for a previous target is ignored on read, so normal retarget handling applies and the next owned write drops the field.
- **Deterministic finalize error after HTTP (important).** An `IllegalArgumentException` from finalization now writes the terminal checkpoint, so the webhook is not resent, and the claim is quarantined rather than deferred forever.
- **Checkpoint fencing (minor).** A retarget or corruption signal raised while writing a checkpoint now decides how the claim resolves, with the original error attached as suppressed. Only availability failures of the checkpoint are suppressed.
- **Quarantine against a changed row (minor).** The quarantine script returns `-1` when it still owns the claim but the row differs from the corrupt snapshot. The worker defers the claim, or returns an admission claim to the front, so the row is reread at once instead of after stale-claim recovery.
- **Rolling deploy (minor).** Older replicas ignore `_retry_commit`. The existing OPERATIONS.md instruction to stop 0.1.25.30-and-earlier senders first now also appears in the CHANGELOG.
- **Unicode allowlist hosts (minor).** Covered by the punycode conversion above.
- **Raw row in logs (minor).** `Delivery.checkpointSnapshot` is excluded from Lombok `toString`, `equals` and `hashCode`.

Tests: `WebhookUrlGuardTest` (admin-compatible paths, queries and fragments, host-boundary bypasses, scheme-less patterns, IDN), `DeliveryHandlerTest` (corrupt subscription, deterministic finalize error on first send and on recovery, fencing errors while checkpointing), `DeliveryRepositoryTest` (retargeted receipts, attempt-fenced checkpoints), `DeliveryQueueRepositoryTest` and `DispatchLoopTest` (quarantine outcomes), and `RedisAtomicityIntegrationTest` (retargeted terminal recovery, already-committed retry checkpoint, changed-snapshot quarantine against real Redis).

## Recovery of stored webhook attempts and URL allowlist matching

- Terminal recovery validates the saved subscription and outcome, including receipts written by 0.1.25.30. An incompatible receipt enters the delivery dead-letter queue under its claim token and exact stored record. Failure alerts enter the outbox during finalization. Recovery honors the earlier version's record of an already staged event.
- A corrupt subscription blocks dispatch. If corruption occurs after HTTP and persists into recovery, finalization checks the corrupt snapshot again in Redis, preserves the delivery result and required failure event, and skips health counters for that subscription. A repaired subscription can receive its health update. Legacy nonpositive disable thresholds use the protocol default of 10.
- A failed retry schedule can persist its attempt, dispatch time and deadline on the delivery. Recovery finishes scheduling before another POST. Both kinds of fallback retain the original Redis error if the checkpoint write also fails.
- URL allowlist checks use the destination's canonical authority, path and query. A wildcard in the hostname cannot consume another URL component. Transport errors preserve the HTTP client's diagnostic message. A corrupt status during trace binding enters the existing quarantine path.

## 2026-11-30 — Webhook response recovery and destination validation in 0.1.25.30

Terminal HTTP outcomes carry their original dispatch and completion timestamps through recovery. When subscription finalization fails, the worker saves the terminal status, attempt count and pending health work under the active owner and target fence. The same subscription reservation protects recovery, which completes accounting and stages any required lifecycle events. The Redis checkpoint follows the delivery TTL.

A missing source trace is bound to the delivery before HTTP. Missing or blank event tenants fail before transport for every subscription owner. Legacy system-owned lifecycle events use the system sentinel in both the envelope and payload. Timestamp repair tolerates a year of clock skew, and retry commits distinguish top-level Redis ACL refusals from errors raised inside the script without relying on version-specific error text.

The transport connects to a checked address with the original hostname for TLS and HTTP. Its default policy includes IPv6 translation and 6to4 ranges. All-zero trace IDs remain invalid under the protocol tracing contract.

## 2026-11-30 — Release preparation for 0.1.25.29

The Maven revision, version example, and load-test image default are aligned at 0.1.25.29. The release includes PR #191. The retry, tracing, and evidence verification results are recorded below.

## 2026-11-30 — Retry persistence, subscription health, and protocol review

- An unavailable subscription health update can no longer discard a dispatched retry. The worker reloads a conflicting subscription snapshot once, then commits the delivery attempt, schedule, and claim transition under the original owner and target checks. Redis regressions exercise a malformed or mistyped subscription after HTTP, concurrent admin edits, and subscription ACL restrictions.
- The governance Event schema requires a string tenant_id and identifies system events with __system__. A concrete tenant's queued delivery with a missing source tenant records that reason and fails before transport. Handler tests cover both a missing tenant and a different tenant.
- Stored last_triggered_at, last_success_at, and last_failure_at values over five minutes ahead of the worker clock are repaired on the next relevant write. Tests cover a year-9999 value, small positive skew, and a delayed older update.
- The worker logs whether a target change returned the delivery to admission. A separate counter records transport results discarded after a target change, including an acknowledgement from the original endpoint. Tests exercise retryable failure, terminal failure, success, and stale readmission.
- Reviewing the outbound tracing contract also identified all-zero trace IDs passing through to receivers. A loopback HTTP test now verifies that absent, malformed, and all-zero source IDs produce a valid matching ID in the signed event body and both headers. The stored source event keeps its original value.
- The evidence worker rejects duplicate JSON properties and multiple top-level values before signing. A regression checks that these records reach the dead-letter queue without emitting an envelope. The bundled evidence contract matches upstream 0.2.2, which documents the existing exclusion of volatile `remaining_ttl_ms` from reserve evidence.

The Event model has all properties in governance revision 0.1.25.44. Its 51 event types and seven categories match the YAML vocabulary. The review used protocol commit `c02386da53176ab51be2aafc7b7a7d7c62cfa13c`.

Local `mvn -B clean verify` passed all 593 tests with 96.92% line and 95.37% branch coverage. The clean Docker-backed `integration-tests` build passed all 687 tests with 98.06% line and 96.23% branch coverage.

## 2026-11-30 — Release preparation for 0.1.25.28

The Maven revision and load-test default image now identify the same release. The release notes cover ordered admission, concurrent senders, and dispatch recovery from PRs #187, #188, and #189. The upgrade procedure lists the Redis ACL changes and the worker cutover sequence.

## Upgrade compatibility and admission recovery

Inherited send-lane heads bind to their stored subscription as their tenant FIFO advances. A timed pre-HTTP deferral retains the inherited head and its subscription reservation. A retry that already leads the older tenant ordering queue resumes in its own send lane. The rollback procedure clears the ready migration counter after the stopped fleet has drained.

Redis regressions cover inherited followers, pre-HTTP retries with a parked successor, rollback and re-upgrade, repeated admission failure, and a missing admission-list entry with an outstanding retry. Admission grants one fast retry across replicas before stale recovery takes over. An acknowledgement for a missing admission-list entry clears the matching generation’s owner and timestamp.

The governance YAML requires a string tenant_id on Event and assigns system events to __system__. Its webhook scoping rules limit concrete subscriptions to their tenant. The send-time ownership check rejects mismatches before HTTP.

## 2026-11-30 — In-flight target changes and Redis send recovery

A webhook response can arrive after the delivery’s subscription changes. The retry and terminal writes now compare the admitted target with the stored row. On a mismatch, the worker returns the delivery to ingress under its original claim token. Redis tests change the target inside the transport call for success, retry and permanent failure, and verify that the new row survives and enters its destination queue.

A subscription with a missing legacy wait list retains its active owner while other tenants continue through ingress. Arrivals for the affected subscription queue behind the unavailable segment. Once repaired, stale recovery can reclaim the owner and wake the parked deliveries in order. Replaying a complete ready snapshot for a terminal delivery also discards its stale hint, and recovery removes unowned timestamps left by earlier workers.

On an empty queue, two runs of 200 warmed sender polls each used 67,825 bytes of Redis input traffic, down from 2,259,625 bytes before script caching. After a Redis script-cache flush, the worker sent the script body once. A two-worker load run delivered all 320 measured webhooks on their first attempt, in tenant order. Healthy-tenant p95 was 13.8 ms in the fast trial and 11.4 ms in the trial with one receiver delaying responses by 500 ms.

## 2026-11-30 — Retry promotion, FIFO repair and target changes

The retry scheduler records the handoff to ingress before removing the deadline. A replayed ready entry during that handoff cannot strand the retry. Recovery also recognizes a retained first attempt whose previous worker left an unowned send timestamp and restores the missing admission once.

Tenant and subscription queues stage arrivals in the documented Redis send namespace during repair. Duplicate admission preserves the existing tenant position. On repair, the original list drains before its overflow segment. A changed target goes through ingress again, behind previously admitted work for both its tenant and its new subscription.

Redis regression tests exercise a worker restricted to the documented key patterns, missing and mistyped tenant queues, old overflow segments, ready replay during retry promotion, and target changes before and after claiming.

Standalone verification passed all 580 tests. The Docker-backed profile passed all 652 tests with 97.80% line coverage and 96.13% branch coverage. A randomized Redis run completed 720 deliveries across 12 tenants and nine subscriptions, including 103 target changes and 144 deferrals, with tenant and subscription order checked at every dispatch. At 20 deliveries/s on two workers, all 320 measured webhooks succeeded on the first attempt and arrived once in tenant order. Healthy-tenant p95 was 11.8 ms with fast receivers and 13.2 ms with one receiver delaying responses by 500 ms.

## 2026-11-29 — Dispatch during queue repair

A corrupt delivery whose handoff stopped before publication can be quarantined by the admission worker. Published deliveries and followers keep their place and are quarantined by their send worker. A missing or mistyped subscription FIFO parks only the affected work. New arrivals for that subscription append to a second Redis list. Once the restored list drains, Redis renames the second list into place, preserving admission order without scanning either list.

Send claims carry the reserved subscription ID. If the handler reads a different subscription from the delivery, it returns the claim to the queue for a fresh reservation before transport. Duplicate admissions, replayed ready entries and stale admission recovery preserve the deadline of a scheduled retry. Terminal DNS failures still count toward subscription health and emit the failure event. Only a dispatched request advances `last_triggered_at`.

Standalone Maven verification passed all 580 tests. The Docker-backed profile passed all 645 tests with 97.80% line coverage and 96.13% branch coverage. In a two-worker run at 20 deliveries/s across 16 tenants, all 320 measured requests arrived once, in tenant order, and succeeded on the first attempt. Healthy-tenant p95 from enqueue to receipt was 11.6 ms with fast receivers and 10.9 ms with one receiver delaying responses by 500 ms.

## 2026-11-29 — Cross-tenant replay order and retry accounting

Admission records each delivery in subscription order before tenant scheduling. A deferred first attempt retains its position and resumes without waiting behind its own successors. A Redis-backed HTTP test replays five events for three tenants to one system subscription, defers the first send until its signing secret is available, and verifies receiver order. An additional local Redis run completed 700 deliveries across 20 tenants and 13 subscriptions in order for each tenant and subscription.

Retry and deferral verify in-flight list membership before clearing ownership. During upgrade, workers count inherited ready entries once and keep unresolved entries recoverable until tenant membership is restored. A dispatched retry updates the subscription’s last dispatch timestamp atomically with the retry record and schedule. The transaction preserves later timestamps, concurrent subscription edits and the existing TTL.

Standalone verification passed 578 tests. The Docker-backed profile passed all 637 tests with 97.79% line coverage and 96.19% branch coverage. Recovering 1,000 stale sends with 50,000 ready entries took 39.3 and 36.9 ms in two local Redis runs.

## 2026-11-29 — Ready replay and stale-send recovery

Duplicate admission and ready-list replay preserve an outstanding send owner during Redis repair. Before issuing a new claim, senders check that the delivery still heads its tenant queue. A replay after completion cannot reserve the subscription again. An independent marker distinguishes a temporarily missing reservation hash from an idle dispatcher, including when the last active delivery row has expired.

Stale recovery uses a set to check ready membership. In two local Redis 7 runs with 50,000 ready entries, recovering 1,000 stale sends took 34.8 and 34.9 ms, down from 1.48 seconds before this change. Both runs verified the final queue and index sizes and that a second recovery added zero entries.

Standalone verification passed 577 tests. The Docker-backed suite passed all 631 tests with 97.86% line coverage and 96.28% branch coverage.

## 2026-11-29 — Subscription failure counts, recovery and fairness

The failure count follows the order in which sends to a subscription commit. A regression test interleaves successes and failures from replicas with skewed clocks and verifies both the disable threshold and the reported timestamps. Each timestamp retains its latest observed value.

Send recovery keeps stale claims while tenant membership is under repair. A full batch of unresolved claims yields to other tenants on the next pass. A busy subscription parks tenant heads in a FIFO and releases one waiter on completion. Redis tests cover 1,024 waiting tenants, admission replay, retry completion, recovery after repair and conversion of an existing ready backlog.

Standalone verification passed 577 tests. The Docker-backed profile passed all 626 tests with 97.86% line coverage and 96.28% branch coverage. At 20 deliveries/s across 16 tenants on two workers, all 320 measured deliveries succeeded once on their first attempt and arrived in tenant order. Healthy-tenant p95 was 13.4 ms with fast receivers and 12.1 ms with one receiver delaying responses by 500 ms.

## 2026-11-29 — Recovery and subscription health follow-up

A send retains its claim until both tenant queues have advanced. Stale recovery checks the durable tenant head and the ready list when the sending list is missing. Redis regression tests exercise both repairs and check that successors wake once.

Ready heads for the same subscription take turns across replicas. A success wins ties at the same occurrence time. A late success counts only subsequent failures, using a private timestamp index with the delivery retention period. Older rows supply their most recent failure time when detailed history is unavailable. The dispatch read path tolerates malformed operational timestamps, and the HTTP integration test verifies replacement with the actual successful delivery time.

Standalone verification passed 577 tests. The Docker-backed profile passed all 623 tests, with 97.88% line coverage and 96.34% branch coverage.

## 2026-11-29 — Dispatch ownership and recovery fixes

Concrete subscriptions require an exact match with the tenant on the source event before each send. System subscriptions retain cross-tenant delivery. Subscription success, failure and trigger timestamps retain the latest occurrence when sends complete out of order.

Admission returns a failed lookup or handoff to the front of pending under its claim token. Replaying an interrupted handoff completes the original tenant lane. Send claims move the ready ID only after recording ownership. Redis regression tests cover command failures, FIFO order after repair, stale claim rejection and out-of-order subscription updates. The Docker-backed verification profile passed all 616 tests with 97.98% line coverage and 96.44% branch coverage.

## 2026-11-29 — Bounded concurrent tenant sends

Each replica defaults to four concurrent sends. Redis exposes only one head per tenant across the fleet. The scheduler claims only when a local slot is available and waits for accepted sends during graceful shutdown. New admissions wake a local sender immediately. A periodic poll picks up work admitted by another replica, retries and successors. A Redis-backed HTTP test holds one response open and verifies another tenant completes while the held tenant's follower waits.

The candidate JAR ran on the v0.1.25.27 container runtime with production dispatch settings. At 20 deliveries/s across eight tenants on one replica, the same 60-second slow-receiver scenario measured 6.7 ms healthy p95 (previous release 51.2 s). The healthy tenants received 17.51/s against 17.5/s offered. One healthy request was in transit when input stopped. The slow tenant received 2.5/s against a 2/s service ceiling, and its backlog took 16.86 s to drain. The candidate's all-fast control measured 8.1 ms p95 (previously 5.9 ms).

With two replicas and 16 tenants, the 500 ms receiver was offered 1.25/s. The fleet completed 20.01/s, healthy p95 was 7.1 ms, and the queues drained 0.02 s after the last enqueue. A shorter two-replica overloaded run with eight tenants measured 8.9 ms healthy p95. Across the three deployments, all 5,120 measured deliveries arrived once, in tenant order, and reached SUCCESS on the first attempt. Each measured phase met the 250 ms healthy p95 target.

## 2026-11-29 — Ordered dispatch admission

Admission resolves the tenant from the source event before releasing its ingress claim. Redis atomically transfers that claim into the tenant's send FIFO, publishes only the head and fences delivery state writes by send generation. Recovery reissues a stale head without disturbing active tenants. Retry commits and acknowledgements wake the next eligible head atomically.

## 2026-11-28 — Webhook dispatch load test on v0.1.25.27

The [load test](tools/README.md#webhook-dispatch-load-test) ran the published image, Redis 7 and an HTTP receiver on a private Docker Desktop network (Linux x86-64). Input was paced at 20 deliveries/s, round-robin across eight tenants. One receiver in the mixed workload waited 500 ms before responding. The seven other tenants form the latency sample in both workloads. Workers used the released dispatch settings, including the 25 ms loop delay. Each deployment warmed up before measurement.

| Workers | Receiver workload | Completions/s | Healthy p95 enqueue to receipt | Drain after input stopped |
| ---: | --- | ---: | ---: | ---: |
| 1 | All fast | 20.07 | 5.5–6.8 ms | 0.02 s |
| 1 | One slow tenant | 10.48–10.54 | 6.95–7.04 s | 7.22–7.31 s |
| 2 | All fast | 20.07 | 6.2–7.5 ms | 0.02 s |
| 2 | One slow tenant | 10.71–10.86 | 6.62–6.69 s | 6.78–6.99 s |

Each row covers two 160-delivery trials. The fast runs kept up with the offered load. In mixed runs the backlog grew with both replica counts. The worker holds the fleet-wide ordering lease through the HTTP send, so adding a replica still leaves healthy tenants waiting for slow responses.

In a longer one-worker run (`LOAD_COUNT=1200`, `LOAD_REPEATS=1`), each scenario received 60 seconds of input at 20 deliveries/s. The fast baseline completed 20.01/s with 5.9 ms healthy p95. The mixed scenario completed 10.56/s with 51.22 s healthy p95 and 53.33 s healthy p99. When input stopped, 567 requests had yet to reach the receiver, and the run took another 53.64 s to drain. All 3,680 measured deliveries across the short and sustained trials reached Redis `SUCCESS` on their first attempt, with one receipt each and correct order within every tenant.

## 2026-11-28 — Delivery and evidence worker review

A webhook completes when the receiver returns its final HTTP status. The worker closes
the unused body immediately. Receiver tests cover 200 and 503 with a stalled body,
and a timeout before response headers. Invalid custom header diagnostics identify the
header name. The guard checks the hostname allowlist before DNS. Resolution failures
for allowed hosts use the subscription retry policy.

Blank and invalid UTF-8 delivery IDs go to the bounded dispatch quarantine.
Binary IDs are preserved as Base64. Deterministically corrupt delivery and event
records enter quarantine with their source IDs. Redis read outages remain retryable.
Confirmed HTTP retries bypass newer tenant heads, and an awakened follower joins
the ready queue behind existing work. The rollback procedure drains dispatch on
the upgraded fleet and verifies all five work keys together before starting legacy workers.

Stored deliveries require the schema's `attempted_at` and a single JSON document.
Acknowledgement uses the handler's queue decision without reparsing the delivery.
Redis commits a dispatched retry and wakes its tenant follower atomically, including
when the receiver reads the POST and closes the connection before replying.
Recovery and the retry scheduler coordinate through the claim owner so only one
can requeue an in-flight retry. Quarantine cancels a scheduled retry for that claim.
Invalid queue IDs increment the quarantine counter after the Redis move succeeds.

Redis stages stale claims by recorded claim time and restores them ahead of newer
work. A Redis upgrade test rotates 1,001 legacy claims and checks the order of every restored ID.
A durable tenant FIFO retains a delivery during a pre-send failure. The end-to-end
test withholds a signing secret, observes another tenant's webhook, restores the
secret, and verifies both same-tenant webhooks arrive in order.

The evidence worker processes up to 32 records per scheduled invocation using
nonblocking claims after the first. Budget lifecycle field checks now apply to
the event types listed under `EventDataBudgetLifecycle`. Regression tests cover
runtime budget alerts, optional ledger IDs, deadline expiry, and header diagnostics.

## 2026-11-26 — Encrypted webhook headers

Subscription reads decrypt the admin service’s AES-GCM header envelope before delivery. Existing plaintext rows remain readable. Delivery finalization updates the stored JSON tree and preserves the encrypted envelope. Deploy this reader to all workers and runtime 0.1.25.61 to event producers. Drain and stop all older admin writers before enabling admin 0.1.25.56. Older writers can discard the envelope during unrelated edits.


## 2026-11-22 — Dependabot dependency review

PR #178 updated `actions/setup-java` to upstream v6.3.0 (commit `d1374f8`) in the CI workflow. Both jobs continue to select Temurin JDK 21.

## 2026-11-16 — Flatten plugin maintenance (PR #176)

Updates flatten-maven-plugin from 1.8.0 to 1.9.0 on current main, retaining
`resolveCiFriendliesOnly` and the existing lifecycle bindings. The build
instructions now state the plugin's Maven 3.9+ prerequisite. Runtime code
and authoritative YAML contracts are unchanged. Unit tests, real Redis
integration, the existing 95% line/branch coverage gates, and container
security checks must pass before merge.

## 2026-11-08 - Dependabot dependency review

Consolidates PRs #173 (docker/login-action 4.8.0) and #171 (actions/setup-java 6.2.0). Both commit pins match upstream release tags. GHCR authentication inputs, permissions, Temurin Java 21 selection, and Redis integration coverage are preserved.

Current main is incorporated. Application source and authoritative YAML contracts are unchanged. Existing build, lint, typecheck, test, coverage, conformance, and security checks where configured must pass on the final commit before merge. The minimum 95% line coverage gate is preserved.

## 2026-11-01 — Dependabot Docker login action review

PR #168 updates docker/login-action from 4.6.0 to 4.7.0. The pinned commit
81c6f93d4bc991e510b342a00b419b3bb4efc5c6 matches the upstream v4.7.0 tag.
The release improves scoped registry credential handling; this workflow
continues to authenticate to GHCR with its existing inputs and permissions.
Current main is incorporated. Runtime code and YAML protocol contracts are
unchanged by this update. Unit tests, real Redis integration, and the existing
95% coverage gate must pass on the final commit before merge.

## 2026-10-19 — Dependabot dependency review

Consolidates the following reviewed updates on current main:

- PR #163: fix(deps): bump actions/setup-java from 6.0.1 to 6.1.0
- PR #164: fix(deps): bump ossf/scorecard-action from 2.4.4 to 2.5.0
- PR #165: fix(deps): bump github/codeql-action/upload-sarif from 4.38.3 to 4.39.0

Workflow actions remain pinned to verified upstream commit SHAs. Existing supported runtime versions, application code, and YAML protocol contracts are preserved. Existing lint, build, test, coverage, conformance, and applicable security checks must pass on the combined commit before merge; coverage requirements are not lowered.


## 2026-10-17 — PR #160 container security remediation

Upgrades to Spring Boot 4.0.8 / Spring Framework 7.0.9, with Tomcat 11.0.27
and Jackson BOMs 2.21.7 / 3.1.7. This follows the server's PR #284 remediation
for Spring MVC CVE-2026-47884 / CVE-2026-47890 and the reported Jackson
findings. Spring's fixed 6.2.20 release is enterprise-only; Spring 7.0.9 is
the supported OSS fix. The Tomcat override includes the security fixes
missing from Boot's managed 11.0.24, including CVE-2026-65182,
CVE-2026-65905 and CVE-2026-68525.

Retains the existing Jackson 2 ObjectMapper for Redis, webhook payloads,
canonical evidence, and schema validation through Boot's compatibility
module, with explicit HTTP mapper selection. That module is deprecated
upstream; migration to Jackson 3 must separately verify wire/persisted
formats and canonical signing bytes. Relocates the Boot health APIs and
adopts Boot-managed Testcontainers 2.0.5, replacing the 1.20.4 pin that
could not connect to the local Docker 29 daemon. Its JUnit module uses the
new `testcontainers-junit-jupiter` artifact name.

The branch includes current main, including Jedis 8.0.2 and JSON Schema
validator 2.0.8. Authoritative YAML, dispatch logic, webhook signatures,
evidence recipes, Redis schema, and Lua scripts are unchanged. The existing
95% line/branch coverage and HIGH/CRITICAL scanner gates remain enabled,
with no vulnerability suppressions or exclusions added.

Validation: `mvn clean verify -Pintegration-tests` passed all 559 tests with
no failures, errors or skips. JaCoCo measured 97.98% line / 95.57% branch
coverage, passing both existing 95% gates. The fresh no-cache container
build passed Trivy 0.70.0 with zero fixable HIGH/CRITICAL findings. Packaged
container smoke checks passed readiness, liveness and Prometheus on the
separate management port, using Redis and a configured encryption key.

References: [Spring XsltView advisory](https://spring.io/security/cve-2026-47884/),
[Spring SSE advisory](https://spring.io/security/cve-2026-47890/),
[Boot 4 migration guide](https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-4.0-Migration-Guide),
[Tomcat security advisories](https://tomcat.apache.org/security-11.html),
[Testcontainers 2 migration](https://github.com/testcontainers/testcontainers-java/releases/tag/2.0.0).

## 2026-09-24 — Dependency and container security maintenance

Consolidates Dependabot PRs #152, #151, #150. Docker Buildx,
Docker build/push, and CodeQL upload actions remain pinned to commit SHAs.

Pins all embedded Tomcat modules to 10.1.60. The previous 10.1.55
container failed Trivy on CVE-2026-68525, CVE-2026-65905, and
CVE-2026-65182; 10.1.60 also includes the September 23 security fixes.
Reference: https://tomcat.apache.org/security-10.html

The protocol YAML, application logic, and public interfaces are unchanged.
The existing unit, integration, 95% coverage, and container scan gates remain
enabled; the consolidated PR must pass them before merging.

## Implementation History

### 2026-07-26 — build and workflow dependency maintenance

Dependabot PRs #124–#129 update OSSF Scorecard to 2.4.4, checkout to 7.0.1,
the Maven flatten plugin to 1.8.0, the CodeQL SARIF uploader to 4.37.3, Docker
login to 4.5.1, and the explicit-mention Claude action to 1.0.183. The workflow
actions remain SHA-pinned; the Maven change affects artifact flattening only.
Server code, the event/webhook wire contract, Redis data, and the release
version are unchanged. Unit, real-Redis integration, 95% line/branch coverage,
container/security, and workflow checks passed on all six heads. The previously
documented Claude OAuth-secret issue is not claimed fixed by the action patch.

### 2026-07-22 — CI maintenance: remove the claude-review workflow

The 1.0.180 pin bump below did not resolve the `claude-review` failures: a
fresh run on #121 failed identically. The execution stream shows Claude Code
and the review plugin install and initialize normally, then the first API turn
returns `is_error: true` in ~2s with no assistant output and
`total_cost_usd: 0` — an auth-layer rejection, consistent with an expired
`CLAUDE_CODE_OAUTH_TOKEN` repository secret (last successful run 2026-07-18;
the same-day action bump in #117 was coincidental). Neither action pin version
is at fault.

`claude-code-review.yml` is removed so every PR does not carry a permanent
failing check. `claude.yml` (explicit `@claude` mentions) remains; it uses the
same secret and will also fail until the token is rotated
(`claude setup-token`, then update the repo secret). Restore the review
workflow from this commit's parent once the token is refreshed.

### 2026-07-22 — CI maintenance: claude-code-action 1.0.180

The `claude-review` job failed on every non-dependabot PR since the 1.0.177
action bump (#117), reporting an internal `result is_error:true` before any
review output (first observed on #121; reproduced twice, identical). Required
checks were unaffected. Upstream shipped three releases since; both workflow
pins advance to the v1.0.180 tag commit (`fa7e2f0`), verified against the
upstream annotated tag. If the failure persists, the fallback is reverting to
the pre-#117 pin.

### 2026-07-21 — dependency maintenance: json-schema-validator 2.0.4

Dependabot proposed `com.networknt:json-schema-validator` 2.0.0 → 3.0.6
(runcycles/cycles-server-events#118). The 3.x line migrates to Jackson 3
(`tools.jackson.*`); `CyclesEvidenceSchemaValidator` hands it
`com.fasterxml.jackson` (Jackson 2) nodes from the Spring Boot 3.5 pipeline, so
3.x cannot compile here without carrying a second Jackson generation through a
security-critical validation path. The major was declined via
`@dependabot ignore this major version`; revisit when the service moves to a
Jackson 3 framework baseline.

Adopted 2.0.4 instead — the latest patch on the Jackson 2-compatible 2.x line.
No API changes for this codebase (the 2.0.0 `SchemaRegistry`/`Schema` surface
is unchanged); 532/532 unit tests pass. Redis integration tests run in CI.

### 2026-07-18 — v0.1.25.25: fail-closed webhook security defaults

SECURITY. Direct code review confirmed two deployment defaults could be weakened
implicitly. `WebhookUrlGuard` now enforces an always-on delivery baseline for
the IPv4 `0.0.0.0/8` "this network" block, loopback, RFC 1918, IPv4/IPv6
link-local, the `169.254.169.254` metadata target, CGNAT, and IPv6 unique-local
addresses. Stored `blocked_cidr_ranges` are additive, every resolved address is
checked, and only the explicit
`WEBHOOK_URL_GUARD_ALLOW_PRIVATE_NETWORKS=true` local/development flag disables
the baseline. The semantic unspecified-address rejection remains unconditional.
The guard javadoc records the residual DNS-rebinding TOCTOU between its lookup
and `HttpClient`'s connection-time lookup; address pinning remains out of scope.

`CryptoService` now rejects missing `WEBHOOK_SECRET_ENCRYPTION_KEY` at startup
unless `WEBHOOK_SECRET_ALLOW_PLAINTEXT=true` explicitly opts into unencrypted
storage and a prominent WARN. The compatible `enc:` format is unchanged.
Non-`enc:` values remain readable after a key is installed so deployments can
migrate by reading legacy plaintext and encrypting all subsequent writes.

The authoritative `WebhookSecurityConfig` schema continues to define the shared
admin configuration wire shape. The baseline and both escape hatches are local
delivery/deployment policy and add no Redis or HTTP wire fields, so the change is
compatible with `cycles-governance-admin-v0.1.25.yaml`. Required cross-repo
follow-up: `cycles-server-admin` contains a duplicated `CryptoService` and must
adopt the same missing-key failure, explicit plaintext opt-out, warning, and
migration behavior so both services remain in lockstep. Admin was intentionally
not modified in this release. Validation used
`mvn.cmd -B clean verify -Pintegration-tests`: 559 tests passed, including 27
Docker-backed integration tests, with JaCoCo at 97.98% line / 95.57% branch.

### 2026-07-15 — v0.1.25.24: distributed reliability and evidence integrity

Closed the 9.5-readiness review findings: continuous age-gated recovery,
atomic subscription and delivery transitions, cross-replica dispatch and
maintenance leases, batched retry promotion, fail-closed webhook signing,
canonical evidence persistence, poison-vs-infrastructure failure separation,
atomic evidence DLQ movement, full bundled v0.2 payload/envelope schema
validation, bounded evidence lifecycle metrics, Redis TLS/ACL support, and
blocking real-Redis/branch-coverage CI. The follow-up review added
owner-token delivery acknowledgement, a recovery/lease startup invariant,
lossless decimal parsing before the RFC 8785 guard, real-Redis execution of
the evidence ack/DLQ scripts, bounded dispatcher-outbox poison handling, and
deduplicated outbox publication metrics.
The final ownership-fencing review extended the delivery claim generation from
acknowledgement to every state mutation: terminal success/failure, subscription
health counters, retry persistence, and retry scheduling are rejected for stale
owners. Evidence claims replace raw processing-list payloads with unique claim
IDs and retain payloads in a side hash, eliminating both stale ack/DLQ races and
identical-JSON ZSET/HASH aliasing. Real-Redis adversarial tests exercise
same-delivery terminal contention, stale success/failure/retry races, stale
evidence owners, and identical evidence payloads. IPv6 unspecified destinations
are blocked by both the default `::/128` range and a semantic any-local check.
The final hardening pass also made terminal delivery failure plus both mandatory
dispatcher meta-events one atomic Redis transition backed by a deterministic,
leased publication outbox; corrected auto-disable to the spec's strict
"exceeds threshold" rule for ACTIVE and PAUSED subscriptions; bounded blocking
Redis sockets and ordering contention; rejected lossy RFC 8785 numbers; made
CIDR parsing literal-only; surfaced indeterminate security configuration with a
dedicated alertable metric; hardened the absent-config CIDR baseline; and
retained identity-drift evidence for recovery
without draining the pending queue into the DLQ.
Regression coverage includes concurrent failure increments with exactly one
disable transition, TTL preservation/non-resurrection, young-orphan recovery,
active-replica evidence isolation, canonical stored bytes, nested and
cross-field evidence constraints, final-attempt state, retry-schedule crash
recovery, transient missing-secret recovery without unsigned delivery,
stale-owner ack rejection, fractional-precision rejection, the production
terminal-failure transaction under contention, and bounded poison outbox tasks.
The closing re-review added an owner-fenced, bounded corrupt-delivery quarantine,
late-claim owner-overwrite prevention, precise CAS-exhaustion diagnostics,
noise-free recoverable secret waits, and mutually exclusive outbox deferred/DLQ
metrics. Real-Redis tests execute the late-recorder and quarantine Lua paths.

### 2026-07-11 — v0.1.25.23: last-mile webhook ownership/category boundary at delivery (#209)

SECURITY. The load-bearing delivery half of issue
runcycles/cycles-server-admin#209. Governance authority:
`cycles-governance-admin-v0.1.25.yaml` **WEBHOOK SUBSCRIPTION INVARIANT 2**
— a subscription owned by a CONCRETE tenant (`tenant_id` present and
`!= "__system__"`) MUST NOT be delivered an admin-only event (categories
`api_key` / `policy` / `webhook` / `system`; tenant-accessible are
`budget` / `reservation` / `tenant`).

The admin service enforces the invariant at subscription create/update
(`WebhookCategoryBoundaryValidator`) and at ENQUEUE
(`WebhookDispatchService.isBlockedByOwnershipBoundary`). But this worker
performs the actual HTTP POST, retries, and recovered-processing
redeliveries, and it dequeues from the shared Redis queue without
re-checking the boundary. So the durable guarantee had a hole: deliveries
**already queued before this version deployed**, plus every retry
(`dispatch:retry`) and every recovered/orphaned redelivery (startup
`recoverStaleProcessing` re-queues stale `dispatch:processing` back to
`dispatch:pending`), bypassed the check. All three send paths converge on
the single `DeliveryHandler.handle()` funnel — `DispatchLoop` calls it for
pending/retry, and recovery just re-queues into pending for the same loop —
so enforcing the boundary once inside `handle()`, immediately before the
`transport.deliver(...)` call, covers initial + retry + recovered by
construction and is evaluated at SEND time (so pre-upgrade queued
deliveries are caught). ROLLING-DEPLOY caveat: this is a per-worker
guarantee — airtight only once ALL delivery workers run this version (or
remaining `0.1.25.22`-or-earlier workers are stopped/drained). During a
mixed-version rollout an old worker can still claim and send a violating
queued delivery; called out plainly in the CHANGELOG for operators.

Classification (`WebhookOwnershipBoundary`, new, self-contained, I/O-free):
mirrors admin's fail-closed intent but against THIS service's own models
(no dependency on admin classes). Owner: `isSystemOwner(tenantId)` =
`tenantId == null || "__system__".equals(tenantId)` — a blank/whitespace
owner is CONCRETE (matches admin `WebhookSubscription.isSystemOwner`).

Codex-review correction (REVISE-MAJOR round): the first cut classified via
the `EventCategory`/`EventType` ENUMS and treated a record as unclassifiable
only when BOTH dimensions were unknown (`type == null && category == null`).
That FAILS OPEN on a single dimension and is dangerous under VERSION SKEW:
this worker deliberately preserves unknown event strings byte-for-byte, so a
newly-introduced admin event type (a future `system.*` / `api_key.*`)
reaches an old worker before its enum knows the value, resolves to `null`,
and — with the other dimension happening to be tenant-accessible — slipped
through. The predicate now classifies by RAW STRING allowlist, fail-closed
per SUPPLIED dimension: a concrete-tenant delivery is ALLOWED only if every
supplied (non-null) dimension positively classifies AND at least one does —
the `event_type` must start with a tenant NAMESPACE prefix (`budget.` /
`reservation.` / `tenant.`) and the `category` must be exactly one of
`{budget, reservation, tenant}`. BLOCKED if a supplied type is not in a
tenant namespace, OR a supplied category is not in the tenant set, OR neither
dimension positively classifies (blank / unknown / typeless). A future
`budget.new_thing` is correctly allowed (positive namespace match); a
future/unknown `system.*` / `api_key.*` is blocked even though the enum
cannot resolve it. `null` = absent (not a violation by itself);
present-but-blank/whitespace = supplied violation = blocked. The tenant
category set and type-namespace prefixes are DERIVED from
`EventCategory.isTenantAccessible()` (single source of truth, to which
`EventType.isTenantAccessible()` now delegates), relying on the governance
alignment that a tenant type namespace is the tenant category value + `.`.
The block decision AND its emitted metric/log signal use the freshly
RELOADED `Event`, never the possibly-stale `Delivery.event_type` snapshot.

Terminal handling: a blocked delivery is DROPPED as terminal via the
existing `markFailed` (status `FAILED`, distinct error message
`"Delivery blocked by webhook ownership boundary (#209): …"`), the SAME
terminal-not-retryable pattern the delivery-time SSRF guard uses — the
event is policy-ineligible for this endpoint and re-sending can never make
it eligible, so it must NOT retry forever. It never contacts the endpoint,
never schedules a retry, and never increments the subscription's
consecutive-failure counter (a boundary skip says nothing about endpoint
health). Emits WARN with `subscription_id`/`tenant_id`/`event_type`/
`category`/`trace_id` and a new metric
`cycles_webhook_delivery_boundary_skipped_total{event_type,category}`
(parallels admin's `cycles_admin_webhook_dispatched_total{result="boundary_skipped"}`).
Placed AFTER the existing status-ACTIVE gate and BEFORE the SSRF guard, so
a blocked event short-circuits with no signing-secret fetch and no URL/DNS
check.

Design note — DeliveryStatus enum reuse: the boundary skip reuses the
existing terminal `FAILED` status (with a distinct error message + distinct
metric) rather than introducing a new `DeliveryStatus` value. `Delivery`
records are written here and read back by the admin plane; adding an enum
value would be a cross-service wire change to the shared Redis contract for
no security benefit, since `FAILED` is already terminal and non-retryable
(`handle()` early-returns on any non-`PENDING`/`RETRYING` status). This
follows the SSRF-blocked precedent exactly. The distinct signal for
operators/dashboards lives in the dedicated metric and the WARN log, not in
the status enum.

Requirement #2 (delivery-time status re-check) was already satisfied: the
pre-existing `sub.getStatus() != ACTIVE` gate in `handle()` drops
PAUSED/DISABLED subscriptions as terminal, closing the concurrent-disable
TOCTOU. Kept as-is for consistency.

Coordinated with cycles-server-admin #209 (write-path + enqueue-path +
reconciler) / #210 and governance INVARIANT 2 revisions
(v0.1.25.38–.41, `cycles-protocol` main). Tests: unit coverage for the
predicate (`WebhookOwnershipBoundaryTest`) across every classification
branch — including the version-skew fail-closed cases (future
admin-namespace type + tenant category → blocked; unknown/future category +
tenant type → blocked; blank supplied type/category → blocked; future
tenant-namespaced `budget.new_thing` → allowed) and the raw-string helper
semantics. `DeliveryHandlerTest` cases for the queued-before-upgrade drop,
the retry path, the type/category-inconsistent fail-closed block, the
version-skew future-admin-type block, classification on the RELOADED event
(stale `Delivery.event_type` snapshot must not be used), a concrete-tenant
sub still receiving tenant-accessible events, `__system__` and null-owner
subs still receiving admin events, and the SSRF-guard-not-reached
short-circuit. `RecoveredDeliveryBoundaryTest` composes
`DispatchRecovery → DispatchLoop → DeliveryHandler.handle()` end-to-end to
pin the load-bearing recovered-processing call graph (recovered admin
delivery to a concrete tenant is dropped terminal, not sent, not retried,
still acked). Jacoco gate ≥95% retained.

### 2026-07-04 — v0.1.25.22: delivery-time SSRF guard + management-port posture

Closes the "flagged, not changed" security item from the v0.1.25.21 audit.
`WebhookUrlGuard` re-validates the subscription URL against the CURRENT
admin webhook-security config (`config:webhook-security`) immediately
before every outbound POST. Semantics are a line-for-line port of admin's
create/update-time `WebhookUrlValidator` — same config key, the same
restrictive defaults when the key is absent at this release (private ranges
blocked, HTTPS required), same CIDR matching incl. IPv4-mapped IPv6, and the
same glob dialect. Read/parse failure is indeterminate, not a fallback. Under
a stored config, a URL admitted by admin is admitted here under that same
config. Gaps closed: target drift/DNS rebinding after creation
(narrowed to a single request's resolve-then-connect window — full
resolve-and-pin is not expressible with java.net.http; residual TOCTOU
accepted and documented here), config tightened after creation, and
legacy subscriptions predating admin validation.

Design choices: a blocked delivery fails PERMANENTLY (`ssrf_blocked`
metric reason, no retry — the target is policy-blocked, not unhealthy)
and does NOT increment the subscription's consecutive-failure counter (a
config tightening must not auto-disable subscriptions as a side effect;
the endpoint was never contacted, so the failure says nothing about its
health). Unresolvable hosts fail closed when CIDR ranges are configured,
mirroring admin. Review hardening (pre-release): the first cut substituted
the restrictive defaults on ANY config read failure, which converted a
transient Redis blip into a permanent no-retry policy block for
subscriptions relying on `allow_http`/custom CIDR config. Indeterminate is
now distinct from denial — a read/parse failure throws, the handler leaves
the delivery un-acked, and the stale-processing recovery retries it;
defaults apply only to the legitimately-absent key (never stored). That
v0.1.25.22 fallback matched admin; v0.1.25.24 later hardened the delivery-side
absent-key baseline with additional special-use ranges. Integration suite seeds the same permissive config the
nightly workflow sets via the admin API; a dedicated integration test
proves the restrictive defaults block an http/loopback target without
contacting it.

OPERATIONS.md now records the management-port posture as a deliberate
exception: 9980 is unauthenticated by design — the separate management
port is the isolation mechanism (unlike runtime/admin, whose actuators
share the API port and are admin-key-gated). Companion PRs de-publish
9980 from the host in the full-stack **prod** compose examples in
cycles-server and cycles-server-admin, which contradicted this posture.

### 2026-07-03 — v0.1.25.21: spec-conformance audit + retry-contract and enum-tolerance fixes

End-to-end audit of the dispatcher against cycles-protocol-v0.yaml's WEBHOOK
EVENT GUIDANCE and the governance spec's Event/WebhookDelivery schemas. The
outbound wire contract verified conformant by hand: all required delivery
headers with exact construction (traceparent `00-{trace}-{fresh-span}-{flags}`
with the inbound-flags preservation rule, HMAC `sha256=`+lowercase-hex over
raw body bytes), retry defaults (5 retries, 1s ×2.0 capped 60s) with
per-subscription overrides, auto-disable at 10 consecutive failures emitting
`webhook.disabled`, stale auto-fail at 24h, retention TTLs (90d events / 14d
deliveries / hourly ZSET trim), and the v0.1.25.28 trace fields on Delivery.

Three conformance gaps found and fixed (313 tests green, JaCoCo ≥95%):

1. **`system.webhook_delivery_failed` was never emitted** — the spec's retry
   contract requires it when retries are exhausted; the enum value existed
   unused. Now emitted from the give-up branch with an `EventDataSystem`
   payload and `tenant_id=__system__`. Save-only, loop-safe, best-effort.
2. **Closed `category`/`actor.type` enums were poison-pills.** Throwing
   `@JsonCreator`s failed the whole delivery on unrecognized values — the
   defect class spec v0.1.25.34 (`EventCategory`+`webhook`) demonstrated —
   and burned the subscription's consecutive-failure budget on events the
   subscriber never got. First cut mapped unknowns to null, but review
   caught that this corrupts the outbound payload instead: the dispatcher
   re-serializes the same `Event` object as the webhook body, so a nulled
   `category` (a required field) would reach subscribers. Final shape:
   both fields are OPEN STRINGS on the wire, mirroring `event_type` —
   unknown values round-trip verbatim to subscribers; enum resolution is a
   local-vocabulary helper only, and unknown categories surface as a new
   `unknown_category` validator WARN + metric. Also added the four
   `*_via_tenant_cascade` EventTypes (spec v0.1.25.35) so cascade events
   validate cleanly instead of warning as unknown.
3. **`request_id` propagation** — dispatcher-emitted events are causally
   downstream of the originating HTTP request, so they now carry the
   originating event's `request_id` per CORRELATION AND TRACING.

Flagged, not changed: no delivery-time SSRF/URL re-validation (admin validates
at subscription create/update; delivery-time re-checks would need the shared
`WebhookSecurityConfig` and are a behavior change — tracked as a follow-up
decision); per-tenant ordering holds for initial dispatch (single-threaded
global FIFO) but retries re-enter out of order, which any backoff scheme
implies — noted as a spec ambiguity rather than "fixed".

### 2026-06-26 — v0.1.25.20: production readiness follow-up

Addresses the follow-up production/security/ops review against the admin
deployment hardening pattern. Subscription delivery-state writes now fail
closed: `updateDeliveryState` returns `false` only when the subscription
disappeared, and throws on Redis, JSON, or write failures. `DeliveryHandler`
now persists subscription success/failure state before writing terminal
delivery state, and emits `webhook.disabled` metrics/audit events only after
the `DISABLED` state write succeeds. This prevents a claimed delivery from
being acked after losing auto-disable counters or status.

Webhook recovery is now age-gated for multi-replica deployments. Claims add a
timestamp in `dispatch:processing:claimed_at`; ack removes both the processing
list entry and timestamp; recovery requeues only entries older than
`DISPATCH_PROCESSING_RECOVERY_IDLE_MS` (default 120s). Entries first observed
without a timestamp get a full idle window before recovery, closing the
BLMOVE-to-ZADD race without requeueing another live replica's active delivery
during rolling deploys.

Deployment defaults now match the admin production hardening posture more
closely: the Docker entrypoint uses `exec java ... ${JAVA_OPTS:-} -jar app.jar`,
tenant-labelled custom metrics default off with
`CYCLES_METRICS_TENANT_TAG_ENABLED=false`, and docs/config tables document the
new recovery and JVM tuning knobs. Version bump: `pom.xml` `<revision>` ->
`0.1.25.20`; fallback webhook `User-Agent` and README examples are aligned.

### 2026-06-26 — v0.1.25.19: dependency alignment

Upgrades Jedis 7.5.0 to 7.5.2, aligning with `cycles-server` and picking up the
latest 7.5.x client patches. The application uses stable Jedis APIs. No Spring
Boot bump (3.5.16 brings no used-dependency or security change). No code,
Redis-data, webhook-wire, or spec change.

### 2026-06-25 — v0.1.25.18: operational readiness hardening

Webhook dispatch now uses the same reliable-queue shape as the evidence worker:
`BLMOVE dispatch:pending -> dispatch:processing`, `LREM` ack only after the
handler returns, and startup recovery that moves orphaned processing entries back
to pending. Retry promotion from `dispatch:retry` to `dispatch:pending` is now a
single Redis Lua operation, removing the crash window between `ZREM` and `LPUSH`.

Delivery, event, subscription, and signing-secret repository failures no longer
turn Redis/JSON/decrypt problems into normal "missing record" control flow.
Missing keys still return `null`, but infrastructure and parsing failures throw,
which leaves claimed delivery IDs unacked for recovery instead of silently
dropping work. Encrypted webhook secrets now fail closed when
`WEBHOOK_SECRET_ENCRYPTION_KEY` is missing or wrong; the transport is not called
with a null secret after decrypt failure.

Operational probes now include a custom Jedis `PING` health indicator. Docker
health uses `/actuator/health/readiness`, and readiness includes Redis while
liveness remains process-only. Docs now state that this worker has no public HTTP
API and 7980 should not be published on an ingress.

CyclesEvidence signing no longer generates an ephemeral key by default when
`EVIDENCE_SERVER_ID` is set. Production startup requires a configured
`EVIDENCE_SIGNING_PRIVATE_KEY_HEX` + `EVIDENCE_SIGNING_SIGNER_DID` pair; the
old throwaway-key path is available only with
`EVIDENCE_ALLOW_EPHEMERAL_SIGNING_KEY=true` for development. The event vocabulary
now includes the full six-event webhook lifecycle (`created`, `updated`,
`paused`, `resumed`, `deleted`, `disabled`) to prevent validator noise on
admin-emitted lifecycle events. Release image building now scans a fresh
`no-cache`/`pull` image and pushes that exact scanned local image.

Version bump: `pom.xml` `<revision>` -> `0.1.25.18`; validation:
`mvn verify` passed with 293 tests and the JaCoCo gate met.

### 2026-06-24 — v0.1.25.17: webhook trace logging and log sanitization follow-up

Follow-up to the ops-log-context PR review. `WebhookTransport` now logs the
effective trace id it resolves or mints for outbound webhook headers, not only
the original `event.trace_id`. This keeps transport-failure logs joinable even
when the incoming event lacked a trace id and the transport had to mint one for
`X-Cycles-Trace-Id` / `traceparent`.

Dynamic operator-log fields that can carry exception text, subscriber metadata,
or evidence-source metadata are flattened before logging (`CR`/`LF` -> space).
The same sanitizer covers transport failures, retry scheduling, permanent
failure logs, scheduler Redis warnings, retention cleanup warnings, delivery /
event / subscription repository failures, evidence sink ids, and evidence
dead-letter/ack-failure logs. Final review follow-up also applies it to
`DeliveryHandler` success/skip/auto-disable logs and adds a focused
`LogSanitizerTest`. No outbound webhook payload/header contract change, Redis
contract change, evidence envelope change, or spec change.

### 2026-06-24 — v0.1.25.16: ops-focused logging context review

Reviewed production `INFO`, `WARN`, and `ERROR` logging from an operator
triage perspective and tightened the logs that were either too generic or too
revealing. Webhook delivery state transitions now name the delivery, event,
event type, subscription, tenant, retry counters, response status/latency, and
trace id where available. The retry scheduler, dispatch loop, retention cleanup,
and Redis repositories now include operation and queue/key-family context in
failure logs.

Webhook transport failures no longer log raw subscriber URLs, avoiding path or
query-token leakage while preserving `target_host`, subscription, tenant, event,
delivery, trace, latency, and exception class for triage. Event payload
validation warnings gained tenant/scope/correlation/request/trace context.
Evidence worker dead-letter and ack-failure logs no longer dump source records;
they report safe source metadata (`artifact_type`, `evidence_id`, `trace_id`,
`issued_at_ms`, parseable flag) and keep payload bodies out of logs.

No outbound webhook wire change, Redis contract change, evidence envelope
change, or spec change. The same PR also aligns the PR/release Trivy SARIF
gates with `cycles-server-admin` by setting `limit-severities-for-sarif: true`
so the blocking scan honors the declared `HIGH,CRITICAL` filter instead of
failing on lower-severity fixable findings that are still present in a full
SARIF upload. Version bump: `pom.xml` `<revision>` -> `0.1.25.16`.

### 2026-06-23 — v0.1.25.15: unconfigured CyclesEvidence is a supported disabled mode

A blank `EVIDENCE_SERVER_ID` now prevents the evidence signer worker, envelope builder, and local signing key beans from being created. Webhook-only deployments no longer generate ephemeral signing identities or consume and dead-letter source records solely because `server_id` is absent.

`EvidenceWorker` no longer carries a second runtime `enabled` flag; the Spring condition is the deployment switch. A direct worker constructed with blank `serverId` remains fail-closed at build time and dead-letters rather than signing an invalid envelope. `EvidenceConfigurationConditionTest` covers both Spring startup modes and now asserts the unconfigured context has not failed. Docs and config comments state that blank `EVIDENCE_SERVER_ID` disables signing, that the events worker intentionally gates on `server_id` while signer config is validated separately, and that records already in `evidence:pending` stay pending if signing is later disabled.

The same slice fixes the startup log's unrelated retention cleanup error: `RetentionCleanupService` scans broad patterns (`events:*`, `deliveries:*`) but now checks Redis key type before trimming. Non-ZSET matches such as `events:correlation:*` are skipped, and a `WRONGTYPE` race on a key no longer aborts the rest of the cleanup pass. Version bump: `pom.xml` `<revision>` -> `0.1.25.15`; validation: `mvn -B verify` passed with 279 tests and the JaCoCo gate met.

### 2026-06-15 — signer key resolution authority loop reference verifier

Adds end-to-end validation that a key resolved from the published JWKS authenticates the envelopes the signer actually produces. This covers the v0.2 authority layer: cycles-protocol#113 `getEvidenceJwks`, cycles-server#194 publishing, and the design thread on cycles-protocol#103 / aeoess#43.

`JwksAuthorityVerifier` is a test utility that acts as a spec-faithful reference for consumers: given an envelope plus a resolved JWK Set, it reports exactly one of the five dispositions. It reuses production `CyclesEvidenceCanonicalizer` and `EnvelopeSigner`, applies raw-hex resolution, enforces the window gate (`cycles_nbf_ms <= issued_at_ms` and absent/null `cycles_exp_ms` or `issued_at_ms < cycles_exp_ms`), and selects a deterministic single match.

`JwksAuthorityLoopTest` runs the verifier over all 13 golden fixtures plus `cycles-jwks.json`, which publishes signer `ec52b49b...fc43`. The test covers `authentic`, `binding_only`, `signer_resolution_failed`, `signer_authority_failed`, and `signature_invalid`, including tampered signatures and payloads. Review fixes tightened integral window validation, 32-byte `x` validation, and `binding_only` documentation. Test-only change: 22 tests, no production, wire, spec, or JaCoCo-main impact.

### 2026-06-14 — evidence identity keygen helper

Adds `tools/EvidenceKeygen.java`, a single-file JDK source-launch helper for self-hosted operators enabling CyclesEvidence. It generates an Ed25519 keypair and prints `EVIDENCE_SERVER_ID`, `EVIDENCE_SIGNING_SIGNER_DID`, and `EVIDENCE_SIGNING_PRIVATE_KEY_HEX` in the 64-hex formats the signer validates.

Both key values use the raw 32-byte DER tail, matching `LocalEvidenceSigningKey.rawTailHex` and round-tripping through the `EnvelopeSigner` SPKI/PKCS#8 prefix path. A sign/verify probe runs before printing so the helper cannot emit a pair the worker would reject at startup. `tools/README.md` documents the helper plus an OpenSSL alternative; the enablement runbook points operators to it. Operator tooling only; no service, wire, or spec change.

### 2026-06-14 — evidence worker integration coverage

Extends `EvidenceWorkerIntegrationTest` from the single `reserve` round trip to all five artifact types: `decide`, `reserve`, `commit`, `release`, and `error`. The shared helper LPUSHes source records shaped like cycles-server `EvidenceEmitter` output, lets the live scheduled worker claim, build, sign, and store them, then reads the envelope back from Redis.

Each case asserts artifact-type payload mapping, `server_id`/`signer_did`, recomputed 64-hex `evidence_id`, Ed25519 signature verification, and per-type shape. This gives signer-tier end-to-end coverage across every shape cycles-server emits. Test-only change; no wire or behavior change.

### 2026-06-12 — v0.1.25.14: evidence worker cross-check and review fixes

Adds a producer `evidence_id` cross-check to `EvidenceWorker.build`. At that
version, mismatches were dead-lettered. The 2026-07-15 final hardening pass
supersedes that failure policy: identity drift now remains in-flight with a
claim backoff so reconciliation can recover the source record. Records without
a producer `evidence_id` keep the legacy skip behavior.

The worker now separates store from ack: if storage succeeds but ack fails, the record remains in processing for recovery instead of being dead-lettered after persistence. `artifact_type` upper-casing now uses `Locale.ROOT`, avoiding locale-sensitive enum lookup failures. Four new worker tests cover cross-check match/mismatch, stored-then-ack-fails, and locale-independent enum parsing; `mvn verify` passed with 253 tests and the 95% JaCoCo gate.

### 2026-06-12 — reliable evidence queue

Replaces destructive BRPOP consumption with a BLMOVE reliable-queue pattern. `EvidenceQueueConsumer.claim` moves a raw source record from `evidence:pending` to `evidence:processing`; the worker removes that same raw member only after durable storage or deterministic dead-lettering. A crash between claim and store leaves the record recoverable.

`EvidenceRecovery` returns orphaned in-flight records to pending on startup. Reprocessing is safe because envelopes are content-addressed and idempotent. Adds `cycles.evidence.queue.processing-key`, updates operations docs, and covers claim/ack/recover/dead-letter plus worker ack behavior and Redis round trips. No wire or spec change.

**2026-07-15 hardening note:** v0.1.25.24 later replaced raw processing-list
members with unique claim IDs and a payload side hash, adding owner-fenced
ack/DLQ transitions. Drain `evidence:processing` and stop older evidence
consumers before starting 0.1.25.24 workers because older binaries interpret
processing members as raw JSON.

### 2026-06-12 — evidence store

Adds the `EvidenceStore` interface and Redis-backed default implementation. `RedisEvidenceStore` stores envelopes at `evidence:envelope:<id>` with optional TTL (`cycles.evidence.store.ttl-seconds`, default archival/no expiry), and `StoringEvidenceSink` becomes the primary sink.

The worker now persists each built envelope so cycles-server can serve it by id in a later slice. Tests cover Redis SET/SETEX, sink delegation, and an integration round trip that reads the persisted envelope and verifies it. No wire or spec change.

### 2026-06-12 — evidence worker

Connects the producer queue to the signer. `EvidenceQueueConsumer` reads `evidence:pending` and maintains a bounded `evidence:failed` dead-letter list. `EvidenceWorker` validates source records, builds and signs envelopes with `server_id` and `signer_did`, and sends them to the sink.

Invalid records are dead-lettered instead of being signed into empty envelopes. Scheduling pool size increased from 3 to 5 to cover the additional continuous worker loop, and operations docs gained a CyclesEvidence section. The slice added 37 evidence unit tests plus Redis integration coverage; full verify passed with the JaCoCo gate.

### 2026-06-12 — evidence envelope builder

Adds `EvidenceArtifactType` and `CyclesEvidenceEnvelopeBuilder`. The builder assembles cycles-evidence/v0.1 envelopes, nests the body under `payload.<artifact_type>`, derives `evidence_id`, signs with Ed25519, and omits blank `trace_id`.

Seven tests cover builder behavior, including reproducing the fixture `evidence_id` values for all five artifact types. No wire or spec change.

### 2026-06-12 — evidence signing key seam

Adds the `EvidenceSigningKey` interface and `LocalEvidenceSigningKey`. The local implementation accepts `cycles.evidence.signing.private-key-hex` plus `signer-did`, validates configured pairs with a sign/verify probe, generates an ephemeral development key when neither value is set, and fails fast when only one value is supplied.

This isolates local signing behind a seam so a KMS implementation can replace it later. Six tests cover configured, generated, and invalid-key paths. No wire or spec change.

### 2026-06-12 — evidence canonicalizer and signer foundation

Adds `CyclesEvidenceCanonicalizer` and `EnvelopeSigner`. The canonicalizer implements the cycles-evidence-v0.1 recipe using RFC 8785 JCS plus SHA-256 for `evidence_id`, and derives signing bytes from JCS with `evidence_id` populated and `signature` empty. `EnvelopeSigner` signs and verifies Ed25519 with fixed SPKI/PKCS#8 DER prefixes around raw-hex keys.

`CyclesEvidenceCanonicalizerTest` reproduces all 13 reference fixture ids and verifies their signatures against the APS verifier. Fifteen tests; no wire or spec change.

### 2026-05-25 — v0.1.25.13: Apache Tomcat CVE patch

Reintroduces the `<tomcat.version>10.1.55</tomcat.version>` override to close Tomcat CVEs that landed against `tomcat-embed-core` 10.1.54. Covered CVEs include CVE-2026-43515, CVE-2026-43512, CVE-2026-41293, CVE-2026-43513, CVE-2026-42498, CVE-2026-41284, and CVE-2026-43514.

Property override only; no code, wire, or spec change. Remove once Spring Boot manages Tomcat 10.1.55 or newer.

### 2026-04-26 — v0.1.25.12: dependency hygiene

Upgrades Spring Boot 3.5.13 to 3.5.14 and Jedis 5.2.0 to 6.2.0. The application uses stable Jedis APIs (`JedisPool`, `Jedis`, `SetParams`, `ScanParams`, `ScanResult`, and `JedisConnectionException`), and Jedis 6.1.0 restored binary compatibility for `SetParams`.

Drops the explicit Tomcat 10.1.54 override because Spring Boot 3.5.14 manages that version. CI updates Trivy action 0.35.0 to 0.36.0 and Dependabot fetch metadata v2 to v3. `WebhookTransport` fallback version was synced to 0.1.25.12.

### 2026-04-23 — v0.1.25.11: auto-disable webhook lifecycle event

Implements the dispatcher half of the v0.1.25.33 webhook lifecycle contract. When `DeliveryHandler.incrementConsecutiveFailures` crosses `disable_after_failures`, the dispatcher writes a `webhook.disabled` Event to the shared Redis store alongside the existing status flip and metric.

`EventRepository.save` mirrors the admin-side Lua script, and the event uses a deterministic correlation id, `EventDataWebhookLifecycle` payload, system actor, `cycles-events` source, and copied trace id when present. Redis write failure is best-effort and logged without reverting the subscription status change. Operator-initiated lifecycle emits remain in `cycles-server-admin`.

### 2026-04-19 — v0.1.25.10: supply-chain CVE fix

Upgrades Spring Boot 3.5.11 to 3.5.13 and pins Tomcat 10.1.54, closing four high/critical Tomcat CVEs: CVE-2026-29145, CVE-2026-29129, CVE-2026-34483, and CVE-2026-34487. No code changes; all 195 tests passed.

### 2026-04-18 — v0.1.25.8: extend correlation and tracing onto deliveries

Adds optional `trace_id`, `trace_flags`, and `traceparent_inbound_valid` fields to `Delivery`. `TraceContext.buildTraceparent` now accepts trace flags so outbound `traceparent` preserves inbound sampling decisions when the inbound traceparent is valid, and `Transport.deliver` receives the full `Delivery` object for those hints.

`DeliveryHandler` proactively copies `Event.trace_id` onto persisted Delivery records when admin has not stamped one, bridging the gap while `cycles-server-admin` catches up to the spec. Existing values are not overwritten.

### 2026-04-18 — v0.1.25.7: three-tier correlation and tracing

Adds optional `Event.trace_id`, a `TraceContext` helper that resolves or mints trace ids and builds W3C `traceparent` v00 values, and outbound `X-Cycles-Trace-Id` / `traceparent` headers. `WebhookTransport` also forwards `X-Request-Id` when the event carries `request_id`.

`EventPayloadValidator` gained a non-fatal `trace_id_shape` rule, and the audit documents negative findings for admin-plane-only spec changes that do not affect the dispatcher.

### 2026-04-16 — v0.1.25.6: budget reset event, metrics, and validation parity

Adds `BUDGET_RESET_SPENT`, webhook Micrometer counters and latency timers mirroring cycles-server, and non-fatal `EventPayloadValidator` behavior mirroring cycles-server-admin. The change also adopts dotted metric names, a shared `tags(...)` helper, tenant-tag toggling, the `UNKNOWN` sentinel, plus downstream `CHANGELOG.md` and `OPERATIONS.md` docs.

### 2026-04-08 — v0.1.25.5: force HTTP/1.1 outbound transport

Forces outbound webhook transport to HTTP/1.1 to fix h2c body drops reported in #16.

### 2026-04-07 — v0.1.25.4: partial subscription update

Changes subscription updates to avoid overwriting admin-owned configuration fields.

### 2026-04-03 — v0.1.25.3: Prometheus and typed status enums

Adds the Prometheus registry dependency and typed `DeliveryStatus` / `WebhookStatus` enums.

### 2026-04-01 — v0.1.25.1: initial implementation

Initial Redis-driven dispatcher implementation: dispatch loop, delivery handler, retry scheduler, AES-256-GCM secret encryption, TTL-based retention, and end-to-end integration coverage.

**Specs:** `cycles-governance-admin-v0.1.25.yaml` (OpenAPI 3.1.0) is the event/webhook authority; `cycles-evidence-v0.2.yaml` is the evidence envelope, nested mirror, and signer-authority reference. Both are authoritative in `cycles-protocol`. The evidence schema is bundled for deterministic runtime validation while its compatible wire discriminator remains `cycles-evidence/v0.1`.

**Service:** Spring Boot 4.0.11 / Java 21 / Jedis 8.1.0 / Micrometer Prometheus registry. Redis-driven webhook dispatcher and evidence signer (no application API surface of its own). Spring Framework 7.0.12, Tomcat 11.0.30, Jackson 2.21.10 / 3.1.10.

**Downstream docs:**
- [`CHANGELOG.md`](CHANGELOG.md) — release notes for consumers (Keep-a-Changelog format)
- [`OPERATIONS.md`](OPERATIONS.md) — operator runbook (metrics, alerts, SLOs, incident playbook)
- [`README.md`](README.md) — quickstart, architecture, configuration

---

## Service Overview

| Field | Value |
|-------|-------|
| Service | cycles-server-events |
| Version | 0.1.25.36 |
| Java | 21 |
| Spring Boot | 4.0.11 |
| Spec Authority | [cycles-governance-admin-v0.1.25.yaml](https://github.com/runcycles/cycles-protocol/blob/main/cycles-governance-admin-v0.1.25.yaml) and [cycles-evidence-v0.2.yaml](https://github.com/runcycles/cycles-protocol/blob/main/cycles-evidence-v0.2.yaml) |

## Current Assessment

**9.5 / 10.** The release-blocking reliability, evidence-conformance,
security, atomicity, coverage, and multi-replica coordination gaps found in the
2026-07-15 review are closed and verified. The remaining half-point is
architectural rather than a correctness blocker for this release:

- sends are serialized per tenant and per subscription across the fleet: a
  delivery is eligible only when it heads both queues. Extra replicas therefore
  add no throughput within one tenant or one shared subscription, and a target
  that consumes the default 30-second timeout limits that queue to roughly two
  webhook deliveries/minute. Unrelated tenants and subscriptions proceed in
  parallel, up to `DISPATCH_SEND_CONCURRENCY` (default 4) sends per replica. The
  global dispatch lease serializes admission only, not sends;
- delayed retry completion can still occur after a later event under
  at-least-once exponential backoff;
- the Jedis 7 `JedisPool` compatibility API is deprecated, though supported;
  a follow-up migration to `RedisClient` removes the compile warning; and
- dispatcher-generated meta-events are atomically staged, durably and
  idempotently published, but intentionally not fanned out, avoiding recursive
  `system.webhook_delivery_failed` loops; a dedicated non-recursive alert fan-out
  path would be needed for webhook alerts;
- policy-terminal paths (stale, ownership/SSRF policy, missing upstream records)
  expose failure/stale metrics but do not emit `system.webhook_delivery_failed`;
  the protocol mandates that meta-event after retry exhaustion, and expanding it
  requires an upstream contract decision rather than an events-only wire change;
- the evidence schema permits the full non-negative int64 range while RFC 8785
  canonicalization is binary64-based; this worker rejects values that would
  round rather than signing altered evidence, but producer/spec bounds should
  be aligned across repositories; and
- custom-header persistence belongs to the admin producer's shared subscription
  record. This worker forwards those values but cannot add at-rest encryption
  without a coordinated producer/wire-format change.

The events-side SSRF baseline is now invariant even when the shared admin config
stores `blocked_cidr_ranges: []`. It deliberately blocks CGNAT and IPv6
link-local in addition to the protocol's current default list, while unspecified
addresses are rejected semantically. This is stricter delivery-side policy, not
a wire-schema change; weakening it through admin config would re-open SSRF.

Required cross-repository follow-up: `cycles-server-admin` has a duplicated
`CryptoService`. It must receive the same fail-closed missing-key default and
explicit plaintext opt-out so the producer and dispatcher do not drift. Until
then, events can read admin-written legacy plaintext for migration, but an admin
deployment without its encryption key can still write new plaintext secrets.

## Test Coverage

| Metric | Value |
|--------|-------|
| Total tests | 559 tests in the 2026-07-18 clean verification |
| Integration tests | 27 Docker-backed tests across webhook delivery, evidence processing, and Redis atomicity |
| JaCoCo result | 97.98% line / 95.57% branch |
| JaCoCo minimum | 95% line / 95% branch (both enforced) |

## Source Inventory

The current tree contains 55 production Java files and 42 Java test/support
files. The inventory is derived from the tree rather than duplicated per class
here, avoiding stale hand-maintained counts.
`mvn verify` runs the fast suite; `mvn verify -Pintegration-tests` removes the
`*IntegrationTest` exclusion and is blocking in CI.

## Security Audit

| Check | Status |
|-------|--------|
| No hardcoded secrets in source | PASS |
| All credentials via environment variables | PASS |
| AES-256-GCM encryption for signing secrets at rest | PASS |
| HMAC-SHA256 webhook payload signing | PASS |
| Signing secrets never logged | PASS |
| 32-byte key length enforced (CryptoService) | PASS |
| Random IV per encryption (12 bytes) | PASS |
| Backward-compatible plaintext fallback | PASS |
| Missing webhook encryption key fails startup unless plaintext is explicitly allowed | PASS |
| Plaintext opt-out emits a prominent unencrypted-storage warning | PASS |
| Encrypted webhook secrets fail closed without the decrypt key | PASS |
| Missing signing-secret write races remain recoverable and never send unsigned | PASS |
| Always-on delivery SSRF baseline covers CGNAT, link-local, private, loopback, metadata, and unique-local ranges | PASS |
| Admin webhook CIDRs are additive; only the explicit local/dev flag disables the baseline | PASS |
| Malformed webhook security configuration fails closed with an alertable metric | PASS |
| No TODO/FIXME/HACK in source | PASS |
| Actuators isolated to separate management port (0.1.25.9) | PASS |

## Configuration Audit

| Property | Default | Env Override | Status |
|----------|---------|-------------|--------|
| server.port / spring.application.name | 7980 / cycles-server-events | - | OK |
| redis.host | localhost | REDIS_HOST | OK |
| redis.port | 6379 | REDIS_PORT | OK |
| redis.username | (empty) | REDIS_USERNAME | OK |
| redis.password | (empty) | REDIS_PASSWORD | OK |
| redis.tls.enabled | false | REDIS_TLS_ENABLED | OK |
| redis.connect-timeout-ms / socket-timeout-ms | 2000 / 5000 | REDIS_CONNECT_TIMEOUT_MS / REDIS_SOCKET_TIMEOUT_MS | OK |
| redis.blocking-socket-timeout-ms | 10000 | REDIS_BLOCKING_SOCKET_TIMEOUT_MS | OK |
| webhook.secret.encryption-key | required by default | WEBHOOK_SECRET_ENCRYPTION_KEY | OK; missing key fails startup |
| webhook.secret.allow-plaintext | false | WEBHOOK_SECRET_ALLOW_PLAINTEXT | OK; explicit local/dev opt-out with WARN |
| webhook.url-guard.allow-private-networks | false | WEBHOOK_URL_GUARD_ALLOW_PRIVATE_NETWORKS | OK; explicit local/dev baseline opt-out with WARN |
| dispatch.pending.timeout-seconds | 5 | - | OK |
| dispatch.loop.delay-ms | 25 | DISPATCH_LOOP_DELAY_MS | OK |
| dispatch.ordering.lease-ms | 120000 | DISPATCH_ORDERING_LEASE_MS | OK |
| dispatch.ordering.contention-backoff-ms | 500 | DISPATCH_ORDERING_CONTENTION_BACKOFF_MS | OK |
| dispatch.processing.recovery-idle-ms | 180000 | DISPATCH_PROCESSING_RECOVERY_IDLE_MS | OK; startup requires > ordering lease and pending + HTTP timeouts |
| dispatch.processing.recovery-interval-ms | 30000 | DISPATCH_PROCESSING_RECOVERY_INTERVAL_MS | OK |
| dispatch.failed.max-len | 10000 | DISPATCH_FAILED_MAX_LEN | OK; bounded corrupt-delivery quarantine |
| dispatch.event-outbox.poll-interval-ms / batch-size | 1000 / 25 | DISPATCH_EVENT_OUTBOX_POLL_INTERVAL_MS / DISPATCH_EVENT_OUTBOX_BATCH_SIZE | OK |
| dispatch.event-outbox.claim-lease-ms / retry-delay-ms | 30000 / 5000 | DISPATCH_EVENT_OUTBOX_CLAIM_LEASE_MS / DISPATCH_EVENT_OUTBOX_RETRY_DELAY_MS | OK |
| dispatch.event-outbox.max-attempts / failed-max-len | 100 / 10000 | DISPATCH_EVENT_OUTBOX_MAX_ATTEMPTS / DISPATCH_EVENT_OUTBOX_FAILED_MAX_LEN | OK |
| dispatch.retry.poll-interval-ms | 5000 | - | OK |
| dispatch.retry.batch-size | 100 | RETRY_BATCH_SIZE | OK |
| dispatch.http.timeout-seconds | 30 | - | OK |
| dispatch.http.connect-timeout-seconds | 5 | - | OK |
| dispatch.max-delivery-age-ms | 86400000 | MAX_DELIVERY_AGE_MS | OK |
| events.retention.event-ttl-days | 90 | EVENT_TTL_DAYS | OK |
| events.retention.delivery-ttl-days | 14 | DELIVERY_TTL_DAYS | OK |
| events.retention.cleanup-interval-ms | 3600000 | RETENTION_CLEANUP_INTERVAL_MS | OK |
| events.retention.lock-lease-ms | 300000 | RETENTION_LOCK_LEASE_MS | OK |
| cycles.evidence.signing.private-key-hex / signer-did | (empty) / (empty) | EVIDENCE_SIGNING_PRIVATE_KEY_HEX / EVIDENCE_SIGNING_SIGNER_DID | OK |
| cycles.evidence.signing.allow-ephemeral | false | EVIDENCE_ALLOW_EPHEMERAL_SIGNING_KEY | OK |
| cycles.evidence.server-id | (empty) | EVIDENCE_SERVER_ID | OK |
| cycles.evidence.queue.pending-key / processing-key | evidence:pending / evidence:processing | EVIDENCE_PENDING_KEY / EVIDENCE_PROCESSING_KEY | OK |
| cycles.evidence.queue.timeout-seconds / loop-delay-ms | 5 / 25 | EVIDENCE_POP_TIMEOUT_SECONDS / EVIDENCE_LOOP_DELAY_MS | OK |
| cycles.evidence.queue.failure-backoff-ms / infrastructure-backoff-ms | 1000 / 30000 | EVIDENCE_QUEUE_FAILURE_BACKOFF_MS / EVIDENCE_INFRASTRUCTURE_BACKOFF_MS | OK |
| cycles.evidence.queue.recovery-idle-ms / interval-ms | 120000 / 30000 | EVIDENCE_RECOVERY_IDLE_MS / EVIDENCE_RECOVERY_INTERVAL_MS | OK |
| cycles.evidence.queue.recovery-batch-size | 100 | EVIDENCE_RECOVERY_BATCH_SIZE | OK |
| cycles.evidence.queue.failed-key / failed-max-len | evidence:failed / 10000 | EVIDENCE_FAILED_KEY / EVIDENCE_FAILED_MAX_LEN | OK |
| cycles.evidence.store.backend / key-prefix / ttl-seconds | redis / evidence:envelope: / 0 | EVIDENCE_STORE_BACKEND / EVIDENCE_STORE_KEY_PREFIX / EVIDENCE_STORE_TTL_SECONDS | OK |
| spring.task.scheduling.pool.size | 5 | SCHEDULING_POOL_SIZE | OK |
| cycles.metrics.tenant-tag.enabled | false | CYCLES_METRICS_TENANT_TAG_ENABLED | OK |
| management.endpoints.web.exposure.include | health,info,prometheus | - | OK |
| management.server.port | 9980 | MANAGEMENT_PORT | OK (0.1.25.9: actuators off public port) |
| management.endpoint.health.group.readiness.include | readinessState,redis | - | OK |
| management.endpoint.health.probes.enabled / liveness.include | true / livenessState | - | OK |

## Dependencies

| Dependency | Version | Purpose |
|------------|---------|---------|
| spring-boot-starter-webmvc | 4.0.11 | Embedded worker/management web server |
| spring-boot-starter-actuator | 4.0.11 | Health + metrics |
| spring-boot-jackson2 | 4.0.11 | Existing Jackson 2 serialization compatibility |
| jedis | 8.1.0 | Redis client |
| jackson-datatype-jsr310 | (parent) | Java time serialization |
| jackson-dataformat-yaml | (parent) | Bundled OpenAPI schema parsing |
| json-schema-validator | 2.0.8 | JSON Schema 2020-12 evidence conformance |
| java-json-canonicalization | 1.1 | RFC 8785 canonical evidence bytes |
| lombok | (parent) | Compile-time only |
| spring-boot-starter-test | 4.0.11 | Test framework |
| testcontainers | 2.0.5 | Integration test Redis |
| micrometer-registry-prometheus | (parent) | Prometheus metrics endpoint |
| jacoco | 0.8.16 | Coverage enforcement |

## Resilience Patterns

| Pattern | Implementation |
|---------|---------------|
| Exponential backoff | `delay = min(initialDelay * multiplier^(attempts-1), maxDelay)` |
| Auto-disable webhooks | When consecutive failures exceed the configured threshold (default 10) |
| Stale delivery pruning | Deliveries > 24h auto-failed |
| Redis connection errors | Caught and logged, schedulers continue |
| Concurrent safety | BLMOVE claim plus owner-token ack; global claim/send lease; periodic stale recovery age-gated by `dispatch:processing:claimed_at`; stale owners cannot erase successor claims |
| Durable meta-events | Atomic terminal-state staging, deterministic event IDs, owner leases, bounded retries, and a bounded poison-task DLQ |
| Evidence conformance | Full v0.2 nested payload and completed-envelope schema validation before durable storage |
| TTL-based retention | Events 90d, deliveries 14d, ZSET indexes trimmed hourly |

## Spec Compliance (v0.1.25)

| Requirement | Status |
|-------------|--------|
| 51 event types across 7 categories (incl. tenant-cascade lifecycle additions) | PASS |
| Enum serialization (lowercase) | PASS - ActorType, EventCategory, EventType |
| Status fields use enums | PASS - DeliveryStatus, WebhookStatus (not string literals) |
| Subscription model fields | PASS - all spec fields present |
| HMAC-SHA256 webhook signing | PASS |
| Retry with exponential backoff | PASS |
| Event TTL 90 days | PASS |
| Event.trace_id optional + `^[0-9a-f]{32}$` (spec v0.1.25.27) | PASS |
| Outbound webhook headers X-Cycles-Trace-Id + traceparent always present (spec v0.1.25.27 + cycles-protocol-v0.yaml) | PASS |
| Outbound X-Request-Id forwarded when Event.request_id present | PASS |
| `@JsonIgnoreProperties(ignoreUnknown=true)` on Event — tolerates additive spec evolution | PASS |
| `WebhookDelivery.trace_id` / `trace_flags` / `traceparent_inbound_valid` optional on wire (spec v0.1.25.28) | PASS |
| Outbound `traceparent` preserves inbound sampling when `traceparent_inbound_valid=true`, else defaults to `01` | PASS |
| `DeliveryHandler` proactively stamps `Event.trace_id` → `Delivery.trace_id` when admin has not pre-populated | PASS |
| Admin-authored `Delivery.trace_id` is never overwritten by the dispatcher | PASS |
| Wire-verified against `cycles-server-admin` v0.1.25.31 — field names, JSON types, enum values, `@JsonIgnoreProperties` strictness all compatible | PASS |
| Wire-verified against `cycles-server` v0.1.25.14 runtime — `EventEmitterRepository.createDelivery` writes identical field set; all 6 emitted `EventType`s (BUDGET_EXHAUSTED, BUDGET_OVER_LIMIT_ENTERED, BUDGET_DEBT_INCURRED, RESERVATION_DENIED, RESERVATION_EXPIRED, RESERVATION_COMMIT_OVERAGE) present in events-server's vocabulary | PASS |

## Changelog

| Date | Version | Change |
|------|---------|--------|
| 2026-03-31 | 0.1.25.1 | Initial implementation: dispatch loop, delivery handler, retry scheduler |
| 2026-03-31 | 0.1.25.1 | v0.1.25 spec compliance (enum serialization, Subscription fields) |
| 2026-03-31 | 0.1.25.1 | AES-256-GCM encryption for webhook signing secrets |
| 2026-03-31 | 0.1.25.1 | TTL and retention for event/delivery Redis keys |
| 2026-03-31 | 0.1.25.1 | CI-friendly ${revision} versioning |
| 2026-04-01 | 0.1.25.1 | E2E integration test with Testcontainers |
| 2026-04-01 | 0.1.25.1 | Graceful Redis connection error handling in scheduled services |
| 2026-04-01 | 0.1.25.1 | Release audit: fix README version refs (0.1.0 -> 0.1.25.1), test count (92 -> 113) |
| 2026-04-01 | 0.1.25.1 | Code validation: fix duplicate delivery bug, missing exception handler, atomic TTL, config timeout, pool health checks, scheduler pool, response body discard |
| 2026-04-03 | 0.1.25.3 | Fix: add micrometer-registry-prometheus dependency for /actuator/prometheus endpoint |
| 2026-04-03 | 0.1.25.3 | Use DeliveryStatus/WebhookStatus enums instead of string literals for type safety |
| 2026-04-03 | 0.1.25.3 | Bump version to 0.1.25.3 |
| 2026-04-07 | 0.1.25.4 | Fix: partial subscription update to prevent overwriting admin config changes |
| 2026-04-07 | 0.1.25.4 | Bump version to 0.1.25.4 |
| 2026-04-08 | 0.1.25.5 | Fix: force HTTP/1.1 in WebhookTransport to prevent h2c upgrade body drop (#16) |
| 2026-04-08 | 0.1.25.5 | Bump version to 0.1.25.5 |
| 2026-04-16 | 0.1.25.6 | Add BUDGET_RESET_SPENT to EventType enum (admin-spec v0.1.25.18 alignment; 40→41 types) |
| 2026-04-16 | 0.1.25.6 | Add cycles.webhook.* Micrometer domain counters + delivery_latency timer (mirrors cycles-server v0.1.25.10) |
| 2026-04-16 | 0.1.25.6 | Add non-fatal event-payload shape validation (warn + metric; mirrors cycles-server-admin v0.1.25.12 commit bc9f075) |
| 2026-04-16 | 0.1.25.6 | Parity refactor: adopt cycles-server's dotted metric names, tags() helper, tenant-tag cardinality toggle, and UNKNOWN sentinel. Rename payload-validation metric to cycles.webhook.events.payload.invalid{type, rule} for alignment with admin's cycles_admin_events_payload_invalid_total{type, expected_class} |
| 2026-04-16 | 0.1.25.6 | Docs: note admin v0.1.25.16 dual-auth on 6 tenant webhook REST endpoints (no code change; this service reads Redis directly) |
| 2026-04-16 | 0.1.25.6 | Docs: make README JAR run command version-agnostic (target/cycles-server-events-*.jar) |
| 2026-04-16 | 0.1.25.6 | Bump version to 0.1.25.6 |
| 2026-04-18 | 0.1.25.7 | Add `Event.trace_id` (optional `^[0-9a-f]{32}$`) — spec v0.1.25.27 three-tier correlation model |
| 2026-04-18 | 0.1.25.7 | Add `TraceContext` helper — resolves event `trace_id` or mints fresh 128-bit id; builds W3C `traceparent` v00 with fresh span-id per delivery |
| 2026-04-18 | 0.1.25.7 | WebhookTransport emits `X-Cycles-Trace-Id` + `traceparent` on every delivery (always-required per cycles-protocol-v0.yaml:261-266); forwards `X-Request-Id` when `event.request_id` present |
| 2026-04-18 | 0.1.25.7 | EventPayloadValidator: new non-fatal `trace_id_shape` rule — warns + increments metric when `trace_id` present but doesn't match `^[0-9a-f]{32}$` |
| 2026-04-18 | 0.1.25.7 | `@JsonIgnoreProperties(ignoreUnknown=true)` on `Event` to stay forward-compatible with additive spec evolution |
| 2026-04-18 | 0.1.25.7 | Bump version to 0.1.25.7 |
| 2026-04-18 | 0.1.25.8 | Add `Delivery.trace_id` / `trace_flags` / `traceparent_inbound_valid` optional fields — spec v0.1.25.28 |
| 2026-04-18 | 0.1.25.8 | `TraceContext.buildTraceparent(traceId, traceFlags)` — honors inbound sampling byte, falls back to `01` on null/blank/malformed |
| 2026-04-18 | 0.1.25.8 | `Transport.deliver` gains `Delivery` parameter; WebhookTransport reads `delivery.traceFlags` only when `traceparent_inbound_valid=true`, else defaults `01` |
| 2026-04-18 | 0.1.25.8 | Proactive `trace_id` stamping in `DeliveryHandler`: copies `Event.trace_id` onto `Delivery.trace_id` when admin has not pre-set; never overwrites admin-authored values |
| 2026-04-18 | 0.1.25.8 | Bump version to 0.1.25.8 |
| 2026-04-18 | 0.1.25.8 | Wire-verified against `cycles-server-admin` v0.1.25.31 (shipped 2026-04-18). Admin's `WebhookDispatchService.createDelivery` writes `trace_id` + `trace_flags` + `traceparent_inbound_valid` from `TraceContextFilter` request attributes (fallback `event.trace_id`). Events-server's `Delivery` model reads them unchanged. Admin's `WebhookDelivery` is `@JsonIgnoreProperties(ignoreUnknown=false)` (strict); events-server's field set matches exactly — safe. Integration test `inboundTraceFlagsPreserved` extended to mirror admin's exact write format and to assert admin-authored `trace_id` survives the dispatcher's write-back. |
| 2026-04-18 | 0.1.25.8 | Wire-verified against `cycles-server` v0.1.25.14 runtime. `EventEmitterRepository.createDelivery` writes delivery records to the same Redis keyspace (`delivery:<id>` / `dispatch:pending` list) using the same `WebhookDelivery` shape; trace fields propagate from runtime request via transient `Event.traceFlags`/`traceparentInboundValid` @JsonIgnore fields into `WebhookDelivery`. Runtime's `WebhookDelivery` has no strict `@JsonIgnoreProperties(ignoreUnknown=false)` — events-server's write-back is safe (strictest consumer is still admin, which already passes). All 6 `EventType`s emitted by cycles-server (BUDGET_EXHAUSTED, BUDGET_OVER_LIMIT_ENTERED, BUDGET_DEBT_INCURRED, RESERVATION_DENIED, RESERVATION_EXPIRED, RESERVATION_COMMIT_OVERAGE) are recognised by events-server's 41-type vocabulary. No code changes required. |

### Not applicable to events server (v0.1.25.19 → v0.1.25.27 negative findings)

Captured explicitly so a future reviewer doesn't re-litigate the gap analysis:

| Spec ver | Change | Why events server is unaffected |
|---|---|---|
| v0.1.25.19 | `BudgetLedger.tenant_id` on wire | Events already carry `tenant_id`; no dependency on BudgetLedger serialization. |
| v0.1.25.20 | `sort_by` / `sort_dir` on admin lists | Admin-read-only endpoints. |
| v0.1.25.21 | `search` on admin lists + tenants/webhooks bulk-action | Admin-read/mutate only. `system.webhook_status_changed` events from bulk PAUSE/RESUME/DELETE already dispatchable under `WebhookStatus` enum. |
| v0.1.25.22 | Editorial cleanup | No wire or schema change. |
| v0.1.25.23 | `COUNT_MISMATCH` + `LIMIT_EXCEEDED` in `ErrorCode` enum | Dispatcher does not emit `ErrorResponse`. |
| v0.1.25.24 | Audit log filter DSL upgrade | Admin-read only. |
| v0.1.25.25 | Audit `__admin__` / `__unauth__` sentinel split | Events server does not write audit entries. |
| v0.1.25.26 | `POST /v1/admin/budgets/bulk-action` | `BUDGET_RESET_SPENT` already landed in events-server v0.1.25.6; admin emits one event per row, dispatcher delivers unchanged. |

## Last Audited

- **Date:** 2026-07-18
- **Version:** 0.1.25.25
- **Build:** PASS (`mvn.cmd -B clean verify -Pintegration-tests`)
- **Coverage:** 97.98% line / 95.57% branch; 95% / 95% gates enforced
- **Total:** 559 tests (532 unit + 27 Docker-backed integration), zero failures

## Cross-Repo Spec Drift Notes (informational)

Changes in sibling repos between v0.1.25.5 and v0.1.25.18 that did **not**
require code changes here, but are worth knowing:

- **admin v0.1.25.13** — CORS allowedMethods + PUT (admin-plane only).
- **admin v0.1.25.14** — dual-auth on createBudget/createPolicy/updatePolicy (admin-plane).
- **admin v0.1.25.15** — canonical `ScopeValidator` (admin write-time validation;
  scopes stored in Redis are unchanged; pass-through here).
- **admin v0.1.25.16** — dual-auth (ApiKeyAuth + AdminKeyAuth) on 6 tenant-scoped
  webhook REST endpoints; adds `actor_type=admin_on_behalf_of` audit metadata on
  PATCH/DELETE/test. This service reads subscriptions from Redis and does not call
  those REST endpoints, so no code change was required. README updated with a
  note so operators know this is available.
- **admin v0.1.25.17** — cjson round-trip sweep for ApiKey/Policy/Tenant reads
  (admin-plane persistence; no effect here).
- **admin v0.1.25.12** — runtime event-payload shape validation (warn + metric;
  commit bc9f075 in cycles-server-admin, `EventService.validatePayloadShape`).
  Mirrored here at v0.1.25.6 via `EventPayloadValidator` +
  `cycles_webhook_events_payload_invalid_total`. Approach differs: admin uses
  Jackson `convertValue` round-trip through its typed payload DTOs
  (`EventPayloadTypeMapping`); we apply hand-rolled rules because admin's DTOs
  live in a module we don't depend on. Metric tag schema
  (`type`, `rule`) parallels admin's (`type`, `expected_class`).
- **server v0.1.25.10** — `cycles.*` Micrometer domain counters. Mirrored at
  v0.1.25.6 via `CyclesMetrics` + `cycles.webhook.*` counter family,
  adopting cycles-server's exact idiom: dotted source names (Prometheus
  normalises to `_total` on scrape), `tags(String tenant, String... kvs)`
  helper, `cycles.metrics.tenant-tag.enabled` toggle for high-cardinality
  deployments, `UNKNOWN` sentinel for null/blank tag values. Added a Timer
  for outbound webhook latency — deliberate deviation since cycles-server
  relies on Spring's auto-emitted `http.server.requests` which only covers
  inbound traffic.
- **server / admin v0.1.25.18** — `budget.reset_spent` event type and
  `EventDataBudgetLifecycle` additions (`spent`, `reserved`, `spent_override_provided`).
  `Event.data` is `Map<String,Object>` so the new payload fields pass through
  serialization untouched; only the `EventType` vocabulary needed the new
  `BUDGET_RESET_SPENT` value (added at v0.1.25.6).
