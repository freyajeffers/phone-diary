# Witnessing, the dead-man monitor, and the offline verifiers

This is the part of the system that keeps working when the host does not. Everything else in
this repository is enforced by code that runs on a machine a maintainer controls, so if that
machine stops writing, everything else still reports green — it is reporting on itself.
Witnessing moves the *noticing* somewhere else: a bucket in the parent's own cloud account
that the server can only append to, a monitor that runs in the parent's account, and two
verifiers that can check an export years later with no network.

Two audiences, two halves:

| Half | Run by | Lives in | Answers |
| :--- | :--- | :--- | :--- |
| Dead-man monitor | the parent (cron, Worker or Action) | `tools/witness/` | "is the record still arriving, and is it still the same record?" |
| Offline verifiers | a parent, a mediator, a court | `tools/verify/`, `tools/verify-standalone/`, `tools/verify-family-chain.mjs` | "does this bundle hold up, and what exactly does it prove?" |

Threat model references: `ADV-7` (child-maintainer blackhole / witness suppression),
`R6-03` (split-view: the portal filters rows while Postgres and Rekor stay green), `R9-WO-01..03`
(stateful anchor, unconditional RED escalation, isolated `last_ok.json` origin), `R9-VF-01..03`
(fail-closed bundle, link 2↔3, tamper-resistant cover sheet), `R10-09`/`R10-10` (WORM key format
and retention verification).

---

## 1. The checkpoint object

One object per hourly checkpoint, written by the server:

```
checkpoints/<family_id_sha256>/chk_<012d checkpoint_seq>.json
```

```json
{
  "v": 2,
  "family_id_sha256": "9f2c1d0a4b6e8c31",
  "checkpoint_seq": 104,
  "prev_checkpoint_sha256": "<sha256 of checkpoint 103's canonical bytes>",
  "audit_seq": 412,
  "audit_head_hash": "<64-hex>",
  "device_chains_merkle_root": "<64-hex>",
  "device_batch_heads": [
    { "device_id_sha256": "<salted sha256>", "last_sync_seq": 891, "last_batch_sha256": "<64-hex>" }
  ],
  "latest_policy_sha256": "<64-hex>",
  "rekor_status": "anchored",
  "anchored_at": "2026-12-13T17:00:00Z",
  "daily_counts": [{ "day": "2026-12-12", "events": 214 }]
}
```

Three properties the shape exists to give the readers:

* **Order without trusting anybody.** `chk_<012d>` is zero-padded decimal, so a plain
  lexicographic listing is chronological. A server-authored timestamp is not part of the key
  (`R10-10`): a compromised host can write any `anchored_at` it likes, and the monitor never
  sorts on it.
* **One spelling per digest.** Every hash is over RFC 8785 canonical JSON
  (`tools/witness/canonical.py`, `tools/verify/verify_core.js`), so `prev_checkpoint_sha256`
  means the same thing on the phone, in the monitor, and in a browser. The two
  implementations are held together by `tools/verify/fixtures/jcs-vectors.json`, whose expected
  values were produced by V8's own `Number::toString` and `JSON.stringify`, not by either
  implementation.
* **Zero PII.** Households and devices appear only as salted digests; volumes as counts. There
  is no name, no package, no diary text, no raw UUID. This object leaves the host and lands in
  a bucket a court could subpoena.

Validation is strict and lives in `tools/witness/checkpoint.py`. A malformed object makes the
monitor *stop* rather than guess: a monitor that crashes on bad input is a monitor an attacker
silences with one bad write.

**Anchors are not inside the body.** A Rekor entry names the checkpoint's digest, so the entry
can only exist after that digest does; recording it in the body would make the body depend on
its own hash. Anchors therefore travel beside the checkpoints (`rekor_anchors[]` in the bundle,
`rekor_log_index` on the body only as a pointer for the pending-retry streak).

---

## 1a. Server-side anchoring (KB-W12-02E)

The parent's monitor only sees what the server appends, so the server has a daemon that
appends it: `tools/witness/anchor-chains.mjs`, run by `deploy/systemd/pd-witness.timer` every
five minutes. Each tick:

1. Calls `job_witness_checkpoint_inputs_v1()` as the narrow `pd_witness_worker` role
   (`tools/ops/worker-token.mjs mint --role pd_witness_worker` → `PD_WITNESS_WORKER_TOKEN`).
   The database returns per-family salted hashes, chain heads, per-device batch heads, UTC
   daily event counts, membership and emergency-stop digests. `families.id` is returned for
   the host to record the anchor; it is never copied into the checkpoint body.
2. Anchors a family when it is due: every 60 minutes, or immediately when
   `witness_anchor_requests` holds a pending action (an `AFTER INSERT` trigger on `audit_log`
   queues `PUBLISH_POLICY`, `UNENROLL_DEVICE_OWNER`, `CONSENT_GRANTED`, `DELETE_FAMILY` and
   `FAMILY_DELETION_REQUESTED`).
3. Builds the version-2 checkpoint body from an explicit allow-list, hashes the RFC 8785
   canonical bytes, submits the digest to Rekor (`hashedrekord`, Ed25519 key at
   `PD_WITNESS_SIGNING_KEY`) and/or an RFC 3161 TSA (`PD_TSA_URL`; a real DER TimeStampReq),
   appends the exact bytes to `checkpoints/<family_id_sha256>/chk_<012d>.json` with
   `If-None-Match: *`, then records the receipts through `job_record_witness_anchor_v1()`.

Failure behaviour is deliberate:

* a public sink refusal still writes the WORM object with `rekor_status: "pending_retry"`,
  records the checkpoint, logs a JSON alert and exits non-zero — the monitor's pending-retry
  streak sees it; nothing in the daemon touches `audit_log`;
* a WORM append failure records nothing, so the next tick retries the same sequence;
* the database refuses a sequence gap, a wrong predecessor, a body naming another family
  hash, or a receipt without a WORM entry (`PT409`/`PT400`).

`device_sync_proofs` rows now come from `rpc_sync_v1` as well as the sneakernet path: each
accepted sync envelope records its `cycle_id`, the device key fingerprint, an optional
`proof.device_signature` and a per-device `sync_seq`/`prev_batch_sha256` chain. The new
columns are `sync_seq`, `prev_batch_sha256`, `cycle_id`; the existing `key_fingerprint` and
`proof_signature` hold the device material. `device_batch_heads[].last_batch_sha256` is the
proof's `batch_sha256` for now; the rows digest that `W12-02F` exports is computed by the
exporter (see §3).

Install on the deployment host:

```sh
install -d -o root -g phone-diary -m 0750 /usr/local/lib/phone-diary
install -m 0640 tools/witness/anchor-chains.mjs /usr/local/lib/phone-diary/
install -m 0640 tools/witness/jcs.mjs /usr/local/lib/phone-diary/
install -m 0640 tools/witness/worm_put.mjs /usr/local/lib/phone-diary/
install -m 0640 tools/ops/witness-credential.mjs /usr/local/lib/phone-diary/ops/
install -m 0640 tools/ops/worker-token.mjs /usr/local/lib/phone-diary/ops/
install -m 0644 deploy/systemd/pd-witness.service deploy/systemd/pd-witness.timer /etc/systemd/system/
systemctl daemon-reload && systemctl enable --now pd-witness.timer
```

`/etc/phone-diary/witness.env` (0600) carries `PD_SUPABASE_URL`,
`PD_WITNESS_WORKER_TOKEN`, `PD_REKOR_URL` + `PD_WITNESS_SIGNING_KEY` and/or `PD_TSA_URL`,
`PD_WORM_ENDPOINT`, `PD_WORM_BUCKET`, `PD_WORM_REGION` and the write-only
`PD_WORM_ACCESS_KEY`/`PD_WORM_SECRET_KEY`. A service-role key in this file is refused by
name.

---

## 2. The parent's dead-man monitor

`tools/witness/deadman_monitor.py` — standard-library Python, no install:

```bash
python3 tools/witness/deadman_monitor.py \
  --store 's3:https://<account>.r2.cloudflarestorage.com|phone-diary-worm-parent|auto' \
  --family-hash 9f2c1d0a4b6e8c31 \
  --state ~/.pd-witness/state.json \
  --last-ok ~/.pd-witness/last_ok.json \
  --probe-rekor --notify https://ntfy.sh/<parent-topic>
```

`PD_WORM_ACCESS_KEY` / `PD_WORM_SECRET_KEY` (read-only) come from the environment. `--store
local:/path` reads a directory, which is what the tests use and what a parent's own mirror
would be.

### What it checks

| Check | Condition | Code | Severity |
| :--- | :--- | :--- | :--- |
| Freshness | newest object's **storage** timestamp ≥ 3h / ≥ 12h old | `WITNESS_SILENT` | AMBER |
| Freshness | ≥ 24h old | `WITNESS_SILENT` | **RED P0** |
| Freshness | `anchored_at` ahead of the storage timestamp by > 15 min | `CHECKPOINT_FUTURE_DATED` | **RED P0** |
| Chain | `seq` skips, or `prev` ≠ digest of the previous body | `CHECKPOINT_GAP_OR_FORK` | **RED P0** |
| Chain | newest `seq` below what was already accepted | `CHECKPOINT_REGRESSION` | **RED P0** |
| Audit | `audit_seq` decreased, or held with a different head | `AUDIT_HISTORY_FORK_DETECTED` | **RED P0** |
| Devices | `last_sync_seq` decreased, or held with a different batch | `DEVICE_BATCH_ROLLBACK_OR_FORK` | **RED P0** |
| Devices | a known device vanished and was not retired | `DEVICE_DISAPPEARED_FROM_WITNESS` | **RED P0** |
| Devices | `emergency_stop_devices` non-empty | `EMERGENCY_STOP_COLLECTION` | **RED P0** |
| Family | `membership_set_sha256` changed | `MEMBERSHIP_SET_CHANGED` | **RED P0** |
| Rekor | `rekor_status = pending_retry` for > 6 checkpoints or > 12h | `REKOR_PENDING_RETRY_EXCEEDED` | **RED P0** |
| Rekor | embedded entry's SET fails, or names another digest | `REKOR_DIGEST_MISMATCH` | **RED P0** |
| Rekor | log unreachable (5xx/429/timeout) | `REKOR_UPSTREAM_UNREACHABLE` | AMBER |
| Bucket | Object Lock absent, GOVERNANCE, or < 90 days | `WORM_LOCK_UNVERIFIED` | **RED P0** |
| Bucket | write policy can delete, or reaches outside the two prefixes | `WORM_TOKEN_OVERBROAD` | **RED P0** |
| Bucket | the store could not be read at all | `MONITOR_CANNOT_RUN` | AMBER, **exit 3** |

`AMBER` is exit 0 and respects quiet hours (21:00–07:00 by default). `RED` is exit 1, always
delivered, never debounced. Exit 3 is "we did not look", which is not a pass.

### Why state, and not just a window

`state.json` records `(checkpoint_seq, checkpoint_sha256, audit_seq, audit_head_hash,
device_batch_heads, active_device_ids, membership_set_sha256, rekor pending streak)`. Without
it, the twenty-object window is defeatable by exactly the party it is watching: upload twenty
good objects over a fork and the fork is gone. With it, a delivered fork is invisible only until
the next tick, because the next object must link to a digest the monitor already recorded.

State is written atomically (temp file, fsync, rename, mode 0600) and only after a successful
read. A failed read leaves state untouched and rewrites `last_ok.json` with `state: "unknown"`,
so a parent's dashboard shows a hole rather than yesterday's green tick.

### `last_ok.json`

Written beside state, in the parent's own storage — never into the bucket the server writes to
(`R9-WO-03`), because a heartbeat the server can supply is not a heartbeat. Contents:
`checked_at`, `state`, `latest_checkpoint_seq`, `latest_audit_seq`, `latest_checkpoint_sha256`,
`rekor_log_index`, `rekor_pending_streak`, `forks`, `gaps`, `alerts`, `origin: "parent"`. It is
also the out-of-band floor the verifier accepts (`--last-ok`).

### Alerts

* A healthy tick sends **nothing**. On Sundays at 08:00 UTC the monitor sends one calm line
  (`168/168 hourly records matched · 0 edits · 0 gaps`), so independent liveness is visible
  without alert fatigue.
* `WITNESS_SILENT` escalates at 3h → 12h → 24h exactly once per stage; recovery is announced
  once, and only when the chain has no gap across the pause.
* A failed delivery is recorded as `MONITOR_NOTIFY_FAILED` and in `last_ok.json`, and never
  masks the verdict the checks produced.

### Deploying it (the parent's side)

Two supported shapes, both wrapper-thin:

* **Cloudflare Worker + cron** with an R2 binding on the parent's own bucket; the Worker runs
  the same script and posts to the parent's alert sink.
* **A private GitHub repository** with the template in
  `tools/witness/github-action/deadman.yml`, read-only bucket credentials in repository
  secrets, a `*/30` schedule, and a monthly keepalive commit so GitHub does not disable the
  schedule after 60 idle days.

Deploy the monitor *before* giving the server its write token: the parent then watches it say
"waiting for first checkpoint" and flip to "first checkpoint received", which is the only
liveness proof that does not come from the developer's own account.

### Running it by hand (the short runbook)

```bash
# One tick against the real bucket. Read-only credentials from the environment.
python3 tools/witness/deadman_monitor.py \
  --store 's3:https://<account>.r2.cloudflarestorage.com|phone-diary-worm-parent|auto' \
  --family-hash <family_id_sha256> \
  --state ~/.pd-witness/state.json \
  --last-ok ~/.pd-witness/last_ok.json \
  --probe-rekor --notify https://ntfy.sh/<parent-topic> --print

# The same tick replayed at a chosen instant (what the drill does, and what an incident
# review needs): the storage's timestamps are compared with --now, never with anchored_at.
python3 tools/witness/deadman_monitor.py ... --now 2026-12-15T02:00:00Z
```

Exit codes are the verdict: `0` green or amber, `1` RED P0, `3` the monitor could not run
(store or state unreadable — never a pass). `--print` emits the full report as JSON; the
default prints one line per alert. State and `last_ok.json` live beside each other in the
parent's own storage, mode `0600`; the bucket is read-only to the monitor and nothing here
writes to it.

The append-only side (the server's daemon) writes with:

```bash
PD_WORM_FAMILY_HASH=<family_id_sha256> node tools/witness/worm_put.mjs \
  --key "checkpoints/<family_id_sha256>/chk_000000000042.json" --file checkpoint.json
```

`PD_WORM_FAMILY_HASH` is optional; when it is set, the client refuses a key outside
`checkpoints/<family>/` and `backups/<family>/` before it touches the network, so a
mistyped cron line cannot write where the bucket policy and the monitor's scope check are
not looking.

### The simulated run

`tools/witness/drill_worm_checkpoints.py` is the end-to-end proof that these pieces are
wired to each other, not just individually correct. It stands up an S3-compatible endpoint
on loopback that **verifies every SigV4 signature** and **enforces write-once** (a second
`PUT` to an existing key is `412`, as `If-None-Match: *` plus Object Lock makes it), then
writes checkpoints through the real `worm_put.mjs`, ticks the real monitor CLI over HTTP, and
validates every resulting `chk_*.json` against the contract's schema. Scenarios: a happy
path; a missed dead-man signal 25h later, inside quiet hours, which must be RED and
delivered; a duplicate-slot write refused with the stored bytes unchanged; a restart with
the state file lost, which must recover and then still catch a fork pushed out of the
window; a tampered object; and negative controls proving the endpoint refuses a wrong
signature. It runs in `tools/check-ci.sh` and the CI tools job.

---

## 3. The verification bundle

`verify-bundle.json` is what a parent exports for someone who was not there:

```json
{
  "bundle_version": 1,
  "exported_at": "2026-12-13T18:00:00Z",
  "family": { "family_id_sha256": "9f2c…", "label": "Casey's family" },
  "devices": [{ "device_id_sha256": "…", "label": "phone A", "enrolled_at": "…" }],
  "witness_checkpoints": [{ "checkpoint_seq": 4, "checkpoint_sha256": "…", "object": { … } }],
  "device_sync_proofs": [{
    "proof_id": "…", "device_id_sha256": "…", "batch_sha256": "…", "rows_sha256": "…",
    "local_seq_from": 4, "local_seq_to": 6, "event_count": 3, "received_at": "…"
  }],
  "events": [{ "sync_proof_id": "…", "local_seq": 4, "device_id_sha256": "…",
               "event_type": "app_usage", "observed_at": "…", "payload": { … },
               "clock_state": "trusted", "evicted": false }],
  "rekor_anchors": [{ "checkpoint_seq": 4, "entry": { … a full Rekor entry … } }],
  "attestation": { "apk_signer_sha256": "…", "google_roots": ["…"] },
  "summary": { "events": 12 }
}
```

`summary` is decoration. Nothing reads it, and a test asserts that replacing it with invented
numbers changes neither the derived statistics nor a single byte of the PDF cover sheet.

### Link 2 ↔ 3: why `rows_sha256` and not the device's `batch_sha256`

`device_sync_proofs.batch_sha256` is the hash of the batch the server *received*
(`ingest_events_for_device()` stores `sha256(p_batch::text)`). The rows it stores are not that
batch: the ingest core strips screen text when consent is missing and coarsens location when
precise location is not consented. So the device's hash names bytes the server never kept, and
"recompute the batch hash from the stored rows" would be a check that can never pass.

What *can* be recomputed is the digest of the rows that were kept:

```
rows_sha256 = sha256(JCS([row…]))          rows ordered by local_seq
```

and the value the checkpoint witnessed — `device_batch_heads[].last_batch_sha256` — is that
same digest. That is the link: the WORM checkpoint binds the rows, so dropping, editing,
reordering or adding a row fails `proof_rows_mismatch`, `batch_head_mismatch`,
`proof_row_count_mismatch` or `local_seq_gap`. The device's own `batch_sha256` travels beside
it as opaque evidence, which is what it honestly is.

### Daily counts (the split-view defence, `R6-03`)

Each checkpoint carries `daily_counts` — a date and a number, no PII. The verifier recounts the
rows it was given per UTC day and refuses a disagreement for any whole day the export covers
(`daily_count_mismatch`). A portal that filters rows out of an export now breaks the proof. A
partially covered day (the export's own day) is deliberately not compared: a bundle exported at
noon legitimately holds fewer rows than the checkpoint that counts that day.

---

## 4. The verifiers

Two implementations, one rule set:

| | `tools/verify/verify_bundle.py` | `tools/verify/verify.html` |
| :--- | :--- | :--- |
| Needs | Python 3 (standard library only) | a browser |
| Also produces | printable HTML + one-page PDF cover sheet | in-page cover sheet, `window.print()` |
| Transparency-log key | compiled in (`tools/witness/rekor.py`) | compiled in (`verify_core.js`) |
| Rules | `tools/verify/bundle.py` | the same rules in `verify_core.js` |
| Tested by | `test_verify_bundle.py` | `test_verify_html.mjs` (runs the **shipped** bytes) |

```bash
python3 tools/verify/verify_bundle.py verify-bundle.json \
    --last-ok ~/.pd-witness/last_ok.json --cover-sheet cover.html --pdf cover.pdf
```

Exit codes: `0` verified, `1` a finding, `3` the file could not be read. A verifier that returns
0 because it could not open the file says "verified" to a truncated download.

### The witness bundle (`witness_bundle.py`)

The verifiers above read one `verify-bundle.json`: checkpoints, proofs, rows and Sigstore
anchors in a single document. A parent handing over the *monitor's* own evidence has a
different thing to hand over, and it is verified by `tools/verify/witness_bundle.py`:

```
checkpoints/<family_id_sha256>/chk_<012d checkpoint_seq>.json   one per slot
worm-policy.json                                                the write token's authority
worm-lock.json                                                  Object Lock posture (optional)
last_ok.json                                                    the parent-origin heartbeat
```

as a directory or a zip. `verify_bundle.py <path>` dispatches to it when the path is a
directory or a zip, and prints the same shape of report: a verdict, every check with its
reason, then each finding.

| Check | Fails when |
| :--- | :--- |
| `container` | the path is neither a directory nor a zip; an archive member is absolute, `..`, a symlink, encrypted or oversized; a name appears twice |
| `checkpoints` | no checkpoint object at all (fail closed) |
| `schema` | a body violates the contract's §2.2 schema (`checkpoint.CHECKPOINT_SCHEMA`), is not JSON, repeats a JSON key, or has a key that is not a checkpoint key |
| `chain` | a sequence gap, a broken `prev_checkpoint_sha256`, or a genesis that does not point at 64 zeroes |
| `audit` / `devices` | `audit_seq` went backwards or held with a changed head; a device head went backwards or held with a different batch |
| `floor` | the bundle starts above 1 with no out-of-band floor, starts more than one past it, is below it, or the heartbeat names a different object at its own floor |
| `token-scope` | the policy grants a destructive action or a write outside `checkpoints/<family>/` and `backups/<family>/` (`worm_store.check_write_scope`, the monitor's own rule) |
| `lock` | a `worm-lock.json` is present and is not COMPLIANCE with ≥ 90 days |
| `rekor-entries` | an embedded `rekor_entry`'s SET fails, or it names a different digest |
| `red-p0` | the RED P0 recomputed from the stream is not what `last_ok.json` declares |

The floor and the declaration both come from `last_ok.json`, which the monitor writes
beside its state in the parent's own storage. RED is recomputed from what the bundle holds:
chain breaks, audit rewrites, device rollbacks, a token that can delete, a bad lock record,
a failed SET, a truncated chain below the floor, an emergency stop, or a pending-retry
streak over six. Only findings that are one of the monitor's own RED checks count towards
it, so a bundle-level defect (two objects in one slot) fails the bundle without inventing a
monitor severity.

**Not judged offline, and printed as such:** `WITNESS_SILENT`/`WITNESS_NEVER_STARTED` (the
storage clock and the monitor's first run are not in the bundle), `CHECKPOINT_FUTURE_DATED`
(needs each object's storage timestamp), and `DEVICE_DISAPPEARED_FROM_WITNESS`/
`MEMBERSHIP_SET_CHANGED` (need the monitor's state file, which holds more than
`last_ok.json`). A declared RED that nothing offline can refute is reported as a note, not
called a lie.

A zip can store one name twice, and `zipfile.read(name)` returns the last copy: an
archive that appended a rewritten checkpoint over an honest one looks clean to any reader
that keeps a dict. The reader here reads each member through its own `ZipInfo` and reports
the repetition as `checkpoint_slot_written_twice`, which is also what WORM means.

### The rules

| Rule | Finding | Why |
| :--- | :--- | :--- |
| `witness_checkpoints` / `devices` empty | `empty_witness_checkpoints`, `empty_devices` | an empty bundle proves nothing; deleting a key is not a pass |
| checkpoint digest ≠ `sha256(JCS(object))` | `checkpoint_digest_mismatch` | the body must be the body |
| `seq` skips / `prev` mismatch | `checkpoint_gap`, `checkpoint_fork` | the chain must be a chain |
| `seq == 1` and `prev` ≠ 64 zeroes | `genesis_mismatch` | a chain needs a beginning |
| starts at `seq > 1` with no floor | `truncated_chain` | truncation must be distinguishable from a short chain |
| starts later than the floor explains | `unexplained_truncation` | the floor is out of band or it is not a floor |
| highest `seq` below the floor | `below_floor` | the export is older than what the parent's monitor saw |
| no anchor at all | `unanchored_bundle` | integrity needs the public log |
| `now − integratedTime > 3h` | `stale_bundle` | measured from the log's clock, never `anchored_at` |
| SET fails / names another digest | `rekor_set_invalid`, `rekor_digest_mismatch` | the anchor must be about *this* checkpoint |
| proofs ↔ rows | `proof_rows_mismatch`, `proof_row_count_mismatch`, `proof_row_range_mismatch`, `local_seq_gap`, `row_device_mismatch` | link 2↔3 |
| witnessed head vs rows | `batch_head_mismatch`, `batch_head_unwitnessed` | the WORM value binds the rows |
| device heads across checkpoints | `device_rollback`, `device_fork` | a stream cannot go backwards |
| audit monotonicity | `audit_fork` | history cannot be rewritten |
| daily counts | `daily_count_mismatch` | split-view |

The floor comes from `--min-checkpoint-seq` or from the parent's `last_ok.json`. It cannot come
from the bundle: a bundle that decided its own floor could truncate itself honestly.

### The page

`tools/verify/verify.html` is generated by `tools/verify/build_verify.py` from three sources —
`verify_core.js`, `verify_ui.js`, and the portal's own QR encoder
(`portal/src/lib/qr-svg.js`, so the printed square leads to the log entry without an image
being fetched from anywhere). `build_verify.py --check` fails when the shipped file has drifted
from its sources.

* **CSP is a hash of each inline block, quoted.** `default-src 'none'; script-src
  'sha256-…' …` — an inline script that does not match its own policy does not run at all, which
  turns a careless edit into a visible failure. (Unquoted hashes are silently dropped by
  Chromium while it blocks the script they were meant to allow; the test asserts the quotes and
  a Chromium run confirmed zero violations.)
* **`textContent` only.** No `innerHTML`, no `insertAdjacentHTML`, no inline handlers, no
  `fetch`/`XMLHttpRequest`/`WebSocket`. A bundle is untrusted input, and a verifier that builds
  markup out of it can be made to run an attacker's script while telling the parent the record
  is intact. A source scan in the test suite enforces each of those.
* **The tests run the shipped bytes.** `test_verify_html.mjs` reads `verify.html`, extracts the
  four inline scripts it actually contains, and runs them in a `vm` context. Nothing imports
  `verify_core.js` directly, so a page that shipped an older copy of a rule fails.
* **The browser check is a script, not a memory.** `browser_check.mjs` launches Chromium
  headless, opens the shipped page over `file://`, drops every fixture bundle through the
  real file input (and each posture record through its own), reads the rendered verdict back
  from the DOM, and records every network request: 36 cases, zero requests beyond the page
  itself. It runs in `tools/check-ci.sh` and skips with a message where no Chromium is
  installed, rather than passing silently.

### The monitor's classification, recomputed offline

The page and `posture.py` also decide the rows of the monitor's §1.3 table that a bundle can
decide (§2.2 checkpoint schema, WORM slot discipline, write-token scope, the RED verdict),
report the rest as `not checked` with the reason, and take the bucket facts from a
parent-collected posture record rather than from the bundle. `posture.py --collect` builds
that record from the parent's own storage; without it, the WORM rows are `not checked`, and a
posture record with no policy is RED. Both halves are held to
`fixtures/posture-cases.json`.

### Sharing the truth between the two implementations

`tools/verify/fixtures/bundles.json` (generated by `gen-fixtures.py`, checked by `--check`)
holds eighteen bundles and the exact finding codes each must produce, the derived statistics the
Python half computes, and the sentence table. Both suites assert against it; neither is the
other's oracle. The log key in those fixtures is a **test key**: a real Sigstore entry can
anchor exactly one artifact digest, so a four-checkpoint chain cannot be built from real
entries. Real Sigstore data is exercised separately against
`fixtures/rekor-hashedrekord.json` — a genuine Public Good entry (log index 148291044) whose SET
verifies offline and whose tampered copy does not, in both implementations.

---

## 5. What this proves, and what it cannot

**Proves.** The checkpoints are internally consistent and chained to a defined beginning. Every
anchored checkpoint's digest was published in a transparency log, and that publication was
verified offline against a key compiled into the verifier. Every exported row hashes to the
value a watched checkpoint recorded for its batch. The per-day counts agree with the witness.
The bundle is not stale by the log's own clock.

**Cannot prove.** That the phone recorded an *accurate* event (a signature proves origin, not
truth). That nothing was deleted before it was witnessed (that is the monitor's job, and its
absence is visible there rather than here). Who was holding the phone (enrolment, not rows).
That entries beyond the covered days are complete — the daily counts guard days, not individual
entries. And it cannot prove that the verifier itself is honest: that is why it is small, hashed
into its own CSP, and shipped with a second implementation.

---

## 6. Running the gates

```bash
python3 tools/witness/test_deadman_monitor.py     # checks, state, alerts, SigV4
python3 tools/verify/test_verify_bundle.py        # 36 cases: rules, fixtures, PDF structure
python3 tools/verify/test_witness_bundle.py       # 52 cases: witness bundles, containers, RED P0
node --test tools/verify/test_verify_html.mjs     # 14 cases: the shipped page, CSP, parity
python3 tools/verify/gen-fixtures.py --check      # fixtures still match their generator
python3 tools/verify/gen-witness-fixtures.py --check
python3 tools/verify/build_verify.py --check      # verify.html still matches its sources
```

All of them run in `tools/check-ci.sh` and in the workflow's tools job. The monitor's own
`--print` output is the operator's evidence on the deployment host; the fixtures are the
evidence that a rule can still fail.
