# Operator tools

Standalone helpers for operating and testing the events service.

## Webhook dispatch load test

From the repository root, run the released worker, Redis and a paced webhook load generator on an isolated Docker Compose network. The services publish no host ports. The command exits unsuccessfully for missing, duplicate or out-of-order deliveries, unexpected Redis delivery states, quarantine or a drain timeout.

```sh
docker compose -p cycles-dispatch-load -f tools/load-test/compose.yaml up --build --scale worker=1 --attach load --exit-code-from load
docker compose -p cycles-dispatch-load -f tools/load-test/compose.yaml down --volumes
```

To test this checkout, first run `docker build -t cycles-server-events:load-test .` and set `EVENTS_IMAGE=cycles-server-events:load-test` in the Compose environment.

Repeat with `--scale worker=2` to measure replica scaling. Each run warms up with 32 deliveries and then alternates the order of two scenarios across repeats. The producer enqueues round-robin across the configured tenants on a fixed schedule independent of completion. All receivers reply immediately in the baseline. In the mixed scenario, tenant zero delays its response headers. Event and subscription setup completes before timing starts.

| Environment variable | Default | Meaning |
| --- | ---: | --- |
| `EVENTS_IMAGE` | `ghcr.io/runcycles/cycles-server-events:0.1.25.34` | Worker image under test |
| `LOAD_COUNT` | 160 | Deliveries per measured scenario |
| `LOAD_TENANTS` | 8 | Number of tenants sharing the input evenly. Tenant zero is slow in the mixed phase. |
| `LOAD_HEALTHY_P95_LIMIT_MS` | 0 | Optional p95 ceiling for healthy tenants. Zero disables the timing assertion. |
| `LOAD_RATE` | 20 | Target enqueues per second. Set to zero for an unpaced burst. |
| `LOAD_SLOW_MS` | 500 | Response delay for one tenant in the mixed scenario |
| `LOAD_REPEATS` | 2 | Number of baseline and mixed pairs |

Each JSON result reports the observed input rate, completions per second across the full run, and time to drain after input stops. Healthy-tenant latency runs from issuing the Redis enqueue to reading the POST body at the receiver. Percentiles exclude tenant zero in both scenarios. The backlog count covers requests the receiver had yet to read when the last enqueue returned. An immediate-response run that keeps up with paced input measures that input rate. Use a burst to measure how fast the worker drains a backlog. Set `LOAD_TENANTS=16` at 20 deliveries/s to offer the slow tenant 1.25/s, below its 2/s ceiling. Set `LOAD_HEALTHY_P95_LIMIT_MS=250` to fail the run if any measured phase exceeds the healthy-tenant latency target.

### Comparing deployments

`tools/load-test/run-benchmark.sh` runs the same harness across several deployments and collects every measured trial. With no arguments it runs 0.1.25.27 and 0.1.25.32 with one worker and eight tenants, then with two workers and sixteen tenants, as in the [published comparison](https://runcycles.io/blog/one-slow-webhook-receiver-stalled-every-tenant). Pass a release or an image reference, a worker count and a tenant count to run one deployment:

```sh
sh tools/load-test/run-benchmark.sh                                  # four deployments, about 20 minutes
sh tools/load-test/run-benchmark.sh 0.1.25.32 2 16                   # one published release
docker build -t cycles-server-events:load-test .
sh tools/load-test/run-benchmark.sh cycles-server-events:load-test 1 8   # this checkout
LOAD_COUNT=160 sh tools/load-test/run-benchmark.sh                   # shorter trials
```

The script appends each measured trial to `tools/load-test/my-results.jsonl` (override with `OUT`), labelled with `events_image` and `workers`. It keeps each deployment's Compose output in `tools/load-test/` and removes the deployment's containers, volumes, network and load image afterwards, including on interrupt. It exits non-zero if a deployment fails its delivery checks, if any measured trial is missing or malformed, or if teardown fails. The tenant count comes from the third argument or the default matrix, so `LOAD_TENANTS` is ignored. The script defaults `LOAD_COUNT` to 1200, the published trial size, and validates it and `LOAD_REPEATS`; `LOAD_RATE`, `LOAD_SLOW_MS` and `LOAD_HEALTHY_P95_LIMIT_MS` are read from the environment as in the table above. Releases through 0.1.25.32 are `linux/amd64` only. ARM hosts need amd64 emulation to run them (Docker Desktop includes it; on Linux, install QEMU binfmt support), and emulated timings are not comparable.

## `repair/readmit-stranded-tenant-head.lua` — readmit a stranded tenant head (#203)

Events workers before the #203 fix could leave a tenant's next delivery parked in `dispatch:ordering:tenant:{tenant}` with no wakeup, and dispatch stopped for every tenant sharing its subscriptions. Upgrading prevents new strands but does not wake existing ones. Run the script once per tenant ordering list; it is safe against a live deployment and safe to repeat:

```sh
redis-cli --scan --pattern 'dispatch:ordering:tenant:*' | while read -r fifo; do
  redis-cli --eval tools/repair/readmit-stranded-tenant-head.lua "$fifo"
done
```

It returns the readmitted delivery ID, or nil when that list's head was not stranded. Add your usual `redis-cli` connection and authentication options.

## `EvidenceKeygen.java` — CyclesEvidence identity keygen (v0.1)

Generates an Ed25519 signing keypair and prints the three environment variables
that turn CyclesEvidence **on**, in the exact formats the reference signer
validates. Use this when enabling evidence on a self-hosted deployment.

There is no hosted Cycles and no central signing key: **you** own the identity.
This helper needs nothing but your own `server_id`.

### Run

Needs a JDK 17+ (you already have one — you run this service on it). No build,
no dependencies:

```sh
java tools/EvidenceKeygen.java https://cycles.example.com/v1
```

The argument is **your deployment's canonical base URL, including `/v1`** — the
value you will set as `EVIDENCE_SERVER_ID`. It must be byte-identical on both
services. (Omit it and the tool still generates a key but emits a placeholder
for `EVIDENCE_SERVER_ID`.)

### Output

```
# ----------------------------------------------------------------------
# CyclesEvidence identity (v0.1, raw-hex signer_did). Generated locally.
# ...
EVIDENCE_SERVER_ID=https://cycles.example.com/v1
EVIDENCE_SIGNING_SIGNER_DID=653aff9f…0176d74
# v vv SECRET — events worker only, capture into your secret manager v vv
EVIDENCE_SIGNING_PRIVATE_KEY_HEX=…
```

| Variable | Where it goes | Secrecy |
|---|---|---|
| `EVIDENCE_SERVER_ID` | **both** cycles-server + cycles-server-events | public |
| `EVIDENCE_SIGNING_SIGNER_DID` | **both** services | public (Ed25519 pubkey, 64 hex) |
| `EVIDENCE_SIGNING_PRIVATE_KEY_HEX` | **cycles-server-events only** | **secret** (Ed25519 seed, 64 hex) |

Then follow [`docs/evidence-identity-enablement.md`](../docs/evidence-identity-enablement.md)
for placement, the coherence rules, and how to read the startup logs.

### Why it matches the server

Both values are the **raw 32-byte tail of the DER encoding**, lowercase-hex —
the same extraction `LocalEvidenceSigningKey` uses, and the same 32-byte
seed / pubkey that `EnvelopeSigner` re-wraps with the fixed Ed25519 DER
prefixes. Before printing, the tool **reconstructs both keys from the emitted
hex through those exact prefixes and runs the sign/verify pair probe** the
worker enforces at startup — validating the literal bytes it hands you,
independent of which provider generated them, so it cannot emit a pair the
service would reject.

### `SECURITY`

The last line is your signing **secret**. Run the tool on a trusted host,
capture the output straight into your secret manager, and never commit it or
paste it into chat, logs, or tickets. Re-running the tool makes a **new** key
(a new `signer_did`); rotating the key changes the identity, so coordinate it
across both services.

### Language-agnostic alternative (OpenSSL)

If you would rather not invoke a JDK, the same two values can come from OpenSSL
(the raw key is the last 32 bytes of each DER encoding):

```sh
openssl genpkey -algorithm ed25519 -out evidence-signing.pem      # keep this file SECRET
# EVIDENCE_SIGNING_PRIVATE_KEY_HEX (32-byte seed):
openssl pkey -in evidence-signing.pem        -outform DER | tail -c 32 | xxd -p -c 32
# EVIDENCE_SIGNING_SIGNER_DID (32-byte public key):
openssl pkey -in evidence-signing.pem -pubout -outform DER | tail -c 32 | xxd -p -c 32
```

`EvidenceKeygen.java` is preferred because it self-validates the pair; the
OpenSSL path does not.
