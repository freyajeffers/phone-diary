# `KB-S0-5A2` — Normative implementation contract: dead-man witness monitor, WORM checkpoints, scoped write token, offline verifiers

- **Status:** Normative. Where this document and any other prose disagree, this document
  governs for `KB-S0-5A2`; where this document and the shipped code disagree, one of them is
  a defect and `tools/witness/test_witnessing_contract.py` names which table drifted.
- **Card:** `KB-S0-5A2` (`P0`, `[Ops/Verify]`, Wave `S0-5`), Packet 28 Part B.
- **Findings covered:** `R9-WO-01`, `R9-WO-02`, `R9-WO-03`, `R6-03`, `R9-VF-01`, `R9-VF-02`,
  `R9-VF-03` (and the `R10-09`/`R10-10` key-format reconciliation they depend on).
- **Plan baseline:** `phone-diary-v10-ordered-plan-v10.15`, `02-KANBAN-TASK-PLAN.md` line
  for `KB-S0-5A2`, `03-CODING-AGENT-PROMPT-PACKETS.md` Packet 28, `reference/W12-02E-parent-worm-deadman-monitor.md`,
  `reference/checklists/WAVE-S0-5-PR-REVIEW-CHECKLIST-v10.14.md` §2–§3.
- **Machine-readable half:** `tools/witnessing_contract.py` (check tables, field tables,
  token-scope vocabulary, verifier finding table, bundle shape).
- **Implementation:** `tools/witness/` (monitor, checkpoint, store, Rekor, canonical JSON),
  `tools/verify/` (`bundle.py`, `verify_bundle.py`, `verify_core.js`, `verify_ui.js`,
  `build_verify.py`, `gen-fixtures.py`, `verify.html`).
- **Narrative companion:** `docs/16-witnessing-and-verification.md` explains *why* each rule
  is shaped the way it is. This document states *what* must be true, in a form two
  implementers can build from without talking to each other.

---

## 0. Vocabulary and conventions

| Term | Meaning here |
| :--- | :--- |
| **checkpoint** | One immutable JSON object at `checkpoints/<family_id_sha256>/chk_<012d checkpoint_seq>.json` in the parent's WORM bucket. The unit of everything in this document. |
| **WORM bucket** | A parent-owned S3-compatible bucket (AWS S3 or Cloudflare R2) with Object Lock in **Compliance** mode. The server can only append; the parent's monitor can only read. |
| **server write token** | The S3/R2 credential the *server* holds. Its bucket policy, not the credential's name, is what this contract checks. |
| **monitor** | `tools/witness/deadman_monitor.py`, run by the parent in their own account. |
| **verifier** | Either offline implementation: `tools/verify/verify_bundle.py` (Python) or `tools/verify/verify.html` (browser). They apply one rule set. |
| **RED P0** | Severity `RED`: `exit 1`, always delivered, never debounced, never quieted. |
| **AMBER** | Severity `AMBER`: `exit 0`, respects quiet hours. |
| **GREEN** | No alert. |
| **JCS** | RFC 8785 canonical JSON. Every digest in this document is `sha256(JCS(value))` unless stated otherwise. |
| **family_id_sha256** | `left(hex(sha256(witness_salt \| '\|family\|' \| family_uuid)), 32)` — 32 lower-case hex characters. The salt is host-only and never leaves Postgres. |
| **device_id_sha256** | `left(hex(sha256(witness_salt \| '\|device\|' \| device_uuid)), 32)`. |
| **window (`N`)** | The last `N` checkpoint objects in lexicographic key order. Default `N = 20`. It is an input to a check, never the whole state. |

**Zero-PII invariant.** A checkpoint body contains salted digests, chain hashes, integers and
UTC date strings only. No name, e-mail, package name, diary text, raw UUID, device nickname or
member identifier may appear in it, in a monitor alert, in `last_ok.json`, or in a bundle's
witness section. This is a property of the object that leaves the host and lands in a bucket
a court could subpoena.

---

## 1. Component 1 — the `W12-02E` dead-man monitor state machine

### 1.1 Inputs

| Input | Source | Notes |
| :--- | :--- | :--- |
| `store` | `--store 's3:<endpoint>\|<bucket>\|<region>'` or `--store local:<dir>` | Read-only in production. `PD_WORM_ACCESS_KEY`, `PD_WORM_SECRET_KEY`, optional `PD_WORM_SESSION_TOKEN` from the environment. A local directory is a mirror for tests: it is reported as immutable only when a `worm-lock.json` sidecar describes a compliant storage, and a missing directory is an error, never an empty bucket. |
| `family_hash` | `--family-hash` | Must match the key prefix and every body's `family_id_sha256`. |
| `state` | `--state <path>` | Parent-owned, mutable, `0600`, parent's own storage. |
| `last_ok` | `--last-ok <path>` | Parent-origin heartbeat, parent's own storage, **never** inside the server-writable bucket. |
| `now` | wall clock, or `--now` for a replay | All ages are `now - timestamp`. |
| `window` | `--window`, default 20 | |
| `retention_days` | `--retention-days`, default 90 | The operator's floor; it can raise the requirement above the storage's own default. |
| `quiet_hours` | `--quiet-hours`, default `21-7` | Local hours; `start == end` disables quiet hours. |
| `rekor_probe` | `--probe-rekor` | Probes `https://rekor.sigstore.dev/api/v1/log/publicKey`. |
| `notifier` | `--notify <ntfy-url>` | The only sink; its failure is itself an alert. |
| storage metadata | `ListObjectsV2`, `HEAD`, `GET ?object-lock`, `GET ?policy` | The **storage's** `LastModified` and Object Lock headers are evidence; the object's `anchored_at` is a claim by the host under watch. |

### 1.2 The dead-man / heartbeat semantics

1. **The heartbeat is the newest object's storage timestamp.** The monitor reads the newest
   `LastModified` from the storage (`S3WormStore.list`) or from the mirror's metadata
   (`LocalWormStore.list`, sidecar first, file mtime otherwise). It never uses
   `anchored_at` for age; `anchored_at` is written by the host being watched.
2. **Silence escalates in stages, once per stage.** `WITNESS_SILENT` is AMBER at `>= 3h`
   and at `>= 12h`, and RED at `>= 24h`. The stage reached is recorded in
   `state.alert_stages["WITNESS_SILENT"]` (`3h`, `12h`, `24h`); a stage already announced is
   not announced again.
3. **Recovery is announced once, and only with an intact chain.** When objects are fresh
   again after a silence stage, `WITNESS_RESTORED` (AMBER) is emitted once and the stage is
   cleared. The chain checks run first: a fork across the pause is reported as a fork, not as
   a recovery.
4. **A bucket that never had a checkpoint is a starting state, not a pass.**
   `WITNESS_STARTING` (AMBER) for the first 24h after `state.first_run_at`, then
   `WITNESS_NEVER_STARTED` (RED).
5. **A future-dated body is a red flag.** If `anchored_at - storage_last_modified > 15 min`
   for any object in the window → `CHECKPOINT_FUTURE_DATED` (RED).
6. **Unreadable is not healthy.** If the store or the state file cannot be read, the run is
   `exit 3`, state is **not** written, and `last_ok.json` is rewritten with
   `state: "unknown"`. "We did not look" is never reported as a pass.

### 1.3 The checks, in the order they run

The monitor runs, in this order: lock posture, write-token scope, freshness, chain, audit,
devices, Rekor. A check that returns early (e.g. the first device rollback) still leaves the
others to run; the ordering matters only for which detail is reported first for the same
condition.

| # | Code | Severity | Exact trigger |
| :-- | :--- | :--- | :--- |
| 1 | `WORM_LOCK_UNVERIFIED` | RED | Bucket Object Lock absent, `GOVERNANCE`, retention `< 90` days, or retention `< --retention-days`. |
| 2 | `WORM_OBJECT_RETENTION_MISSING` | RED | Newest object (S3 source only) carries no `COMPLIANCE` retention metadata. |
| 3 | `WORM_OBJECT_RETENTION_EXPIRED` | RED | Newest object's `retain_until` is in the past. |
| 4 | `WORM_TOKEN_OVERBROAD` | RED | Bucket policy missing/unreadable/empty, or an `Allow` statement grants a destructive action, or grants a write whose `Resource` is not under `checkpoints/<family>/` or `backups/<family>/`. |
| 5 | `WITNESS_STARTING` | AMBER | Window empty and monitor running `< 24h`. |
| 6 | `WITNESS_NEVER_STARTED` | RED | Window empty and monitor running `>= 24h`. |
| 7 | `WITNESS_SILENT` | AMBER | Newest storage timestamp `>= 3h` and `< 24h` old (stage 3h or 12h). |
| 8 | `WITNESS_SILENT` | **RED** | Newest storage timestamp `>= 24h` old. |
| 9 | `CHECKPOINT_FUTURE_DATED` | RED | `anchored_at` ahead of storage time by `> 15 min`. |
| 10 | `CHECKPOINT_GAP_OR_FORK` | RED | Within the window: `seq` skip, or `prev` ≠ digest of the previous body. Against state (`kept_seq`, `kept_sha`): if the oldest object's `seq` equals `kept_seq`, its digest must still equal `kept_sha`; if it equals `kept_seq + 1`, its `prev` must equal `kept_sha`; if it is greater than `kept_seq + 1`, objects are missing between the recorded head and the oldest object. |
| 11 | `CHECKPOINT_REGRESSION` | RED | Newest `seq` below `state.checkpoint_seq`. |
| 12 | `AUDIT_HISTORY_FORK_DETECTED` | RED | Within the window or against state: `audit_seq` decreased, or held with a different `audit_head_hash`. |
| 13 | `DEVICE_BATCH_ROLLBACK_OR_FORK` | RED | Within the window: a device's `last_sync_seq` decreased, or held with a different `last_batch_sha256`. |
| 14 | `DEVICE_DISAPPEARED_FROM_WITNESS` | RED | A device in `state.active_device_ids` is absent from the newest body's heads and is not in `retired_device_ids`. |
| 15 | `EMERGENCY_STOP_COLLECTION` | RED | Newest body's `emergency_stop_devices` is non-empty (re-raised every tick until a parent resumes). |
| 16 | `MEMBERSHIP_SET_CHANGED` | RED | `membership_set_sha256` differs from `state.membership_set_sha256`, when both are non-empty. |
| 17 | `REKOR_PENDING_RETRY_EXCEEDED` | RED | Newest `rekor_status == "pending_retry"` and (`streak > 6` consecutive checkpoints **or** `>= 12h` since the streak began). |
| 18 | `REKOR_DIGEST_MISMATCH` | RED | An embedded `rekor_entry`'s SET fails against the pinned key, or it attests a digest other than the checkpoint's own. |
| 19 | `REKOR_UPSTREAM_UNREACHABLE` | AMBER | The probe returned anything but a reachable public key (5xx, 429, timeout, unparseable). |
| 20 | `MONITOR_CANNOT_RUN` | AMBER, `exit 3` | Store or state unreadable. Always delivered, even in quiet hours. |
| 21 | `MONITOR_NOTIFY_FAILED` | AMBER | The sink refused an alert. It never masks the verdict the checks produced. |
| 22 | `WITNESS_WEEKLY_ALL_CLEAR` | GREEN | Sunday at the weekly hour (08:00 UTC), nothing else to say, no all-clear in six days. |

### 1.4 The exact condition under which a RED P0 status is raised

**The report's severity is `RED` if and only if at least one check above produced an alert
with severity `RED` on this tick.** `RED` ⇒ `exit 1`. `AMBER` (and only `AMBER`) ⇒ `exit 0`.
`MONITOR_CANNOT_RUN` ⇒ `exit 3`, regardless of anything else.

In terms of the checkpoint stream, a tick is RED when any of these holds:

```
newest_storage_ts  is >= 24h before now                                  (WITNESS_SILENT)
or window was never populated and monitor_age >= 24h                     (WITNESS_NEVER_STARTED)
or any anchored_at > storage_ts + 15min                                  (CHECKPOINT_FUTURE_DATED)
or any seq skip or prev-link break, in-window or against state           (CHECKPOINT_GAP_OR_FORK)
or newest_seq < state.checkpoint_seq                                    (CHECKPOINT_REGRESSION)
or audit_seq decreased, or held with a changed head                      (AUDIT_HISTORY_FORK_DETECTED)
or a device's last_sync_seq decreased, or held with a changed batch      (DEVICE_BATCH_ROLLBACK_OR_FORK)
or a known, unretired device vanished                                    (DEVICE_DISAPPEARED_FROM_WITNESS)
or emergency_stop_devices is non-empty                                   (EMERGENCY_STOP_COLLECTION)
or membership_set_sha256 changed                                        (MEMBERSHIP_SET_CHANGED)
or pending_retry streak > 6 or pending for >= 12h                        (REKOR_PENDING_RETRY_EXCEEDED)
or an embedded Rekor entry fails its SET or names another digest         (REKOR_DIGEST_MISMATCH)
or Object Lock is absent/governance/short, or an object is unlocked/expired (WORM_*)
or the write policy can delete or write outside the two prefixes         (WORM_TOKEN_OVERBROAD)
```

**Delivery.** An `AMBER` alert is suppressed during quiet hours, with one exception:
`MONITOR_CANNOT_RUN` is always delivered (a monitor that cannot run must be visible at any
hour). A `RED` alert is never suppressed. Whether an alert was delivered does not change the
exit code or the severity.

### 1.5 State (`state.json`, `v: 1`)

| Field | Written from | Purpose |
| :--- | :--- | :--- |
| `family_hash` | argument | Refuses a state file for another household. |
| `checkpoint_seq`, `checkpoint_sha256` | newest body | The recorded head the next tick must continue. |
| `audit_seq`, `audit_head_hash` | newest body | Audit monotonicity across the window. |
| `device_batch_heads` | newest body | `{device_id_sha256: {last_sync_seq, last_batch_sha256}}`. |
| `active_device_ids` | union of every device ever seen in a newest body's heads, minus `retired_device_ids` | Disappearance detection. |
| `membership_set_sha256` | newest body | Membership change detection. |
| `rekor_pending_streak`, `rekor_pending_since` | pending-retry run | The `> 6` / `>= 12h` escalation. |
| `first_run_at` | first tick | The never-started test. |
| `silent_since`, `alert_stages` | freshness check | Announce each stage once. |
| `last_ok_at`, `last_all_clear_at` | each tick / weekly message | Heartbeat and weekly cadence. |

**Write discipline.** State is written atomically (temp file in the same directory, `fsync`,
`chmod 0600`, `os.replace`) and **only after a successful read**. A crash mid-write must not
leave a truncated state file that the next run reads as "no state" and reports green.

**Why state and not just a window.** The window is defeatable by exactly the party it
watches: twenty good objects uploaded over a fork evict it. State makes a delivered fork
invisible only until the next tick, because the next object must link to a digest the monitor
already recorded. `R9-WO-01` is this requirement, and the test `test_a_fork_evicted_from_the_window_is_still_caught_by_state`
is its acceptance criterion.

### 1.6 `last_ok.json` (`v: 1`)

Fields: `v`, `state` (`"green"|"amber"|"red"|"unknown"`), `checked_at`,
`latest_checkpoint_seq`, `latest_audit_seq`, `latest_checkpoint_sha256`, `rekor_log_index`,
`rekor_pending_streak`, `forks`, `gaps`, `alerts`, `origin: "parent"` (plus `notify_failed`
when delivery failed, and `reason`/`detail` when the run could not proceed).

It lives beside state in the parent's own storage, never in the server-writable bucket
(`R9-WO-03`) — a heartbeat the server can supply is not a heartbeat. It is also the
out-of-band floor the verifier accepts (`--last-ok` → `latest_checkpoint_seq`).

### 1.7 Deployment shapes

Both are wrappers around the same script: a Cloudflare Worker with a `*/30` cron and an R2
binding, or a private GitHub repository running `tools/witness/github-action/deadman.yml`
(read-only bucket credentials in repository secrets, `*/30` schedule, monthly keepalive
commit so GitHub does not disable the schedule after 60 idle days). Stagger the cron
(`13,43 * * * *`) where the platform allows it. Deploy the monitor **before** giving the
server its write token: the parent then watches it say "waiting for first checkpoint".

### 1.8 Acceptance criteria (monitor)

1. `python3 tools/witness/test_deadman_monitor.py` → all cases pass (54 at the time of
   writing), covering: fresh scoped bucket green + parent heartbeat; atomic state write;
   nothing sent on a healthy tick; the Sunday all-clear; 3h amber / 24h red; empty bucket
   starting then red; recovery announced once; future-dated red; gap; rewritten object;
   fork evicted from the window still caught; regression; another family's checkpoint
   refused; audit truncation and head change; device rollback and fork; device
   disappearance and retirement; emergency stop; membership change; Object Lock absent /
   governance / short retention / below operator floor; write token that can delete or
   reach outside the prefixes; unreadable policy red; scoped policy quiet; pending-retry
   streak; embedded entry about another checkpoint; tampered timestamp; unreachable log
   amber; real Sigstore SET accepted; log ID derived from the key; tampered entry refused;
   unpinned log named; inclusion proof recomputed and truncated refused; unreadable store
   exit 3 writing nothing; corrupt state stops the monitor; CLI exit codes; SigV4 against
   botocore vectors; quiet hours for amber only; failed delivery reported; key ordering;
   body validation and canonical digest.
2. A RED condition yields `exit 1` and is delivered even inside quiet hours.
3. An unreadable store yields `exit 3`, leaves state byte-identical, and rewrites
   `last_ok.json` with `state: "unknown"`.
4. No alert code outside §1.3 can be emitted, and every code in §1.3 has a case that makes
   it fire.

---

## 2. Component 2 — the `chk_<012d>.json` checkpoint schema

### 2.1 Filename and key

```
checkpoints/<family_id_sha256>/chk_<012d checkpoint_seq>.json
```

- `family_id_sha256`: 16–64 lower-case hex characters (`[0-9a-f]{16,64}`); the server writes 32.
- `checkpoint_seq`: **positive integer ≥ 1**, zero-padded to exactly 12 decimal digits.
  Values above `999999999999` are out of contract.
- `chk_000000000001.json` is the genesis object.
- **No server-authored timestamp may appear in the key** (`R10-10`): a compromised host
  chooses `anchored_at` freely, so ordering must come from the key alone. Lexicographic
  order of the padded key equals chronological order of sequence, which is why Cloudflare
  R2 (no `ListObjectVersions`) needs nothing more.
- The regex is `^checkpoints/(?P<family>[0-9a-f]{16,64})/chk_(?P<seq>\d{12,})\.json$`
  (`tools/witness/checkpoint.py` `KEY_PATTERN`).

### 2.2 The body

Canonical form: RFC 8785 (JCS) of the whole object. `checkpoint_sha256 = sha256(JCS(body))`,
64 lower-case hex.

**Required fields** (a body missing any is refused):

| Field | Type | Meaning |
| :--- | :--- | :--- |
| `v` | integer, exactly `2` | Contract version. |
| `family_id_sha256` | string, non-empty | Salted family digest; must equal the key's prefix and the monitor's `--family-hash`. |
| `checkpoint_seq` | integer ≥ 1 | Must equal the key's sequence. Defines chain order. |
| `prev_checkpoint_sha256` | 64-hex | `sha256(JCS(previous body))`; `0`×64 for `checkpoint_seq = 1`. |
| `audit_seq` | integer ≥ 0 | Length of the server's `audit_log` chain at anchor time. |
| `audit_head_hash` | 64-hex | Head hash of the audit chain at that sequence. |
| `device_batch_heads` | array of objects | Per-device heads (below). Each entry needs `device_id_sha256`, `last_sync_seq`, `last_batch_sha256`; a device may appear at most once. |
| `anchored_at` | string, non-empty | The writer's claimed UTC instant (`%Y-%m-%dT%H:%M:%SZ`). **A claim, never evidence of age.** |

**Fields the writer emits and readers consume when present:**

| Field | Type | Meaning |
| :--- | :--- | :--- |
| `device_chains_merkle_root` | 64-hex | Root over the per-device chain heads. |
| `latest_policy_sha256` | 64-hex | Digest of the newest signed policy revision. |
| `rekor_status` | `"anchored"` \| `"pending_retry"` | Whether a public anchor succeeded for **these bytes**. Absent reads as `anchored`. |
| `rekor_log_index` | integer \| null | Pointer into the log. Not evidence; the SET is. |
| `rekor_entry_uuid` | string \| null | The log's identifier. Not evidence. |
| `rekor_entry` | object | Optional embedded Rekor entry, checked by the monitor (§1.3 #18). |
| `daily_counts` | array of `{day: YYYY-MM-DD, events: int ≥ 0}` | Per-UTC-day event counts (`R6-03`). |
| `membership_set_sha256` | 64-hex | Salted digest of the active membership set. |
| `emergency_stop_devices` | array of device digests | Devices whose collection is stopped. |
| `retired_device_ids` | array of device digests | Devices a parent retired; exempt from disappearance. |
| `unembedded_event_count` | integer ≥ 0 | How far the derived vector index was behind (`R7-05`). |

**`device_batch_heads[]` entry:**

| Field | Type | Meaning |
| :--- | :--- | :--- |
| `device_id_sha256` | string | Salted device digest. |
| `last_sync_seq` | integer ≥ 0 | The device's `local_seq` at the head of the newest accepted batch. |
| `last_batch_sha256` | 64-hex | In this repository the digest of the **kept rows** of that batch (`rows_sha256`, §4.3), which is the value an offline verifier can recompute. |

### 2.3 Write-once (WORM) discipline

A checkpoint slot is written exactly once and never again. Enforced in layers:

1. **Client:** `PUT` with `If-None-Match: *` (`tools/witness/worm_put.mjs`). The storage
   refuses a second write to an existing key; the client never issues a `DELETE`, a
   retention change, or an ACL change.
2. **Local mirror:** an existing key is an error, not an overwrite (`writeFileSync` with flag
   `wx`), and a key containing `..` or starting with `/` is refused.
3. **Storage:** bucket Object Lock in **Compliance** mode with a minimum 90-day retention.
   Compliance mode blocks deletion by anyone, including the bucket's root account, until
   retention expires.
4. **Independent check:** the monitor reads `?object-lock` and each object's
   `x-amz-object-lock-mode` / `x-amz-object-lock-retain-until-date` and goes RED when they are
   absent, `GOVERNANCE`, or short (§1.3 #1–#3).
5. **Sequence discipline:** the database refuses a sequence gap, a wrong predecessor, a body
   naming another family hash, or a receipt without a WORM entry (`PT409`/`PT400`); a failed
   bucket append records nothing, so the next tick retries the same sequence instead of
   skipping one.

Readers never trust the body alone: a body that does not hash to the next object's
`prev_checkpoint_sha256` is a fork however well-formed it is.

### 2.4 Canonical JSON

Every digest uses RFC 8785. Two rules that bite in practice, both implemented three times
(Python `canonical.py`, Node `jcs.mjs`, browser `verify_core.js`) and held together by
`tools/verify/fixtures/jcs-vectors.json` (expected values produced by V8, not by any
implementation here):

- **Key order is UTF-16 code units**, not code points.
- **Numbers are ECMAScript `Number::toString`** (`1e-7`, not `1e-07`; `-0.0` is `0`);
  integers outside `2^53 - 1` are refused, not rounded.

### 2.5 Acceptance criteria (checkpoint)

1. `checkpoint.key_for(family, seq)` round-trips through `parse_key`, and a bad key is refused.
2. Each required field's absence is refused individually; a duplicate device head is refused.
3. The genesis body has `checkpoint_seq: 1` and `prev_checkpoint_sha256 == "0" * 64`.
4. A body's digest equals `sha256(JCS(body))` and is stable across all three implementations
   on the shared vectors.
5. A second write to an existing key is refused by the client, by the mirror, and (with
   Object Lock) by the bucket.

---

## 3. Component 3 — the scoped WORM token

### 3.1 Who holds what

| Holder | Credential | Permitted | Cannot |
| :--- | :--- | :--- | :--- |
| Server (`pd-witness.timer`) | `PD_WORM_ACCESS_KEY` / `PD_WORM_SECRET_KEY` (write) | `PutObject` (and multipart abort) under two prefixes | delete, overwrite an existing key, change retention, change the policy |
| Parent's monitor | its own read-only key | `ListBucket`, `GetObject`, `GetBucketPolicy`, `GetBucketObjectLockConfiguration` | write anything |
| Parent | bucket root | everything | delete before Compliance retention expires; silence their own monitor's alerts |

The server's database credential is separate and narrower still: `PD_WITNESS_WORKER_TOKEN`
is a JWT whose `role` claim must be `pd_witness_worker` (NOBYPASSRLS, no table access, execute
on `job_witness_checkpoint_inputs_v1` and `job_record_witness_anchor_v1` only). The daemon
refuses a service-role key by name.

### 3.2 How the token is minted

The write credential is an S3/R2 access keypair created by the parent in their own account, and
its authority is the bucket policy they attach. Minimum policy the monitor accepts:

```json
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Sid": "ServerAppendsCheckpointsAndBackups",
      "Effect": "Allow",
      "Principal": {"AWS": "arn:aws:iam::<account>:user/pd-witness"},
      "Action": ["s3:PutObject", "s3:AbortMultipartUpload"],
      "Resource": [
        "arn:aws:s3:::<bucket>/checkpoints/<family_id_sha256>/*",
        "arn:aws:s3:::<bucket>/backups/<family_id_sha256>/*"
      ]
    }
  ]
}
```

The pair is placed in `/etc/phone-diary/witness.env` (mode `0600`, root-owned) as
`PD_WORM_ENDPOINT`, `PD_WORM_BUCKET`, `PD_WORM_REGION`, `PD_WORM_ACCESS_KEY`,
`PD_WORM_SECRET_KEY`. The database worker token is minted with
`SUPABASE_JWT_SECRET=… node tools/ops/worker-token.mjs mint --role pd_witness_worker` and
lives in the same file as `PD_WITNESS_WORKER_TOKEN`.

### 3.3 What scope the token carries

Exactly two resource prefixes, both family-scoped:
`checkpoints/<family_id_sha256>/` and `backups/<family_id_sha256>/`. A resource is *inside* a
prefix only when its key tail starts with that prefix: `checkpoints/<family>/*` and
`checkpoints/<family>/2026/*` are inside; `checkpoints/*`, `*`, another family's prefix, or a
bare bucket ARN are not.

### 3.4 How it guards checkpoint writes

1. **Append only.** Object Lock prevents deletion and rewrite; the policy withholds every
   destructive action; `If-None-Match: *` prevents a same-key overwrite even where a version
   would otherwise be created.
2. **The monitor audits the guard itself.** On every tick it fetches the bucket policy and
   refuses (`WORM_TOKEN_OVERBROAD`, RED) a policy that is unreadable, empty, grants any
   action in the destructive set (`s3:DeleteObject`, `s3:DeleteObjectVersion`,
   `s3:DeleteObjectTagging`, `s3:PutObjectAcl`, `s3:PutObjectVersionAcl`,
   `s3:PutObjectTagging`, `s3:PutBucketPolicy`, `s3:PutBucketObjectLockConfiguration`,
   `s3:PutBucketVersioning`, `s3:PutLifecycleConfiguration`, `s3:BypassGovernanceRetention`,
   `s3:*`, `*`), or grants a `PutObject`/`*` action on any resource outside the two prefixes.
   Read-only grants (`s3:GetObject`, `s3:ListBucket`) are deliberately not judged here.
3. **A missing policy is not a pass.** No policy reads as `bucket_policy_unreadable` → RED.
4. **The server never holds retention rights.** No `PutObjectRetention`, no
   `BypassGovernanceRetention`, no bucket-policy call appears in any server-side client
   (`tools/witness/worm_put.mjs` has none).

### 3.5 Acceptance criteria (token)

1. A scoped policy produces no finding.
2. A policy granting `s3:DeleteObject`, `s3:*`, `*`, a bucket-wide `PutObject`, or another
   family's prefix produces `WORM_TOKEN_OVERBROAD`.
3. An unreadable or absent policy produces `WORM_TOKEN_OVERBROAD`, never silence.
4. The server-side client source contains no delete, retention or policy call.

---

## 4. Component 4 — the offline bundle layout

### 4.1 The document

`verify-bundle.json`, `bundle_version: 1`. This is the document `verify_bundle.py` and
`verify.html` consume.

| Key | Type | Read? | Meaning |
| :--- | :--- | :--- | :--- |
| `bundle_version` | integer | yes | Must be `1`. |
| `exported_at` | ISO-8601 string | yes (daily-count cut-off only) | When the exporter ran. |
| `family` | object | display only | `{family_id_sha256, label}`. `family_id_sha256` is printed on the cover sheet. |
| `devices` | array | yes | Each entry needs a string `device_id_sha256`; `label`, `enrolled_at` are display. An empty array is a finding. |
| `witness_checkpoints` | array | yes | Each `{checkpoint_seq, checkpoint_sha256, object}`. An empty array is a finding. |
| `device_sync_proofs` | array | yes | Each `{proof_id, device_id_sha256, batch_sha256, rows_sha256, local_seq_from, local_seq_to, event_count, received_at}`. |
| `events` | array | yes | Each `{sync_proof_id, local_seq, device_id_sha256, event_type, observed_at, payload, clock_state, evicted}`. |
| `rekor_anchors` | array | yes | Each `{checkpoint_seq, entry}` where `entry` is a full Sigstore Rekor entry. |
| `attestation` | object | no | `{apk_signer_sha256, google_roots}`. Carried, not checked by these verifiers. |
| `summary` | object | **never** | Decoration. A test asserts that replacing it changes neither the derived numbers nor a byte of the PDF. |

`witness_checkpoints[].object` is the §2.2 body. `witness_checkpoints[].checkpoint_sha256`
must equal `sha256(JCS(object))`. `rekor_anchors[].entry` is a `hashedrekord` entry whose
`spec.data.hash.value` must equal the anchored checkpoint's digest.

### 4.2 What the bundle is not

`rpc_verification_bundle_v1` (served by the portal at `/f/:familyId/audit/verify-bundle`)
returns a *different* document: `v`, `kind`, `generated_at`, `family`, `audit`,
`devices`, `device_chains`, `sync_proofs`, `policies`, `parent_keys`, `custody`,
`release`, `witness`. That is the observability export verified by
`tools/verify-family-chain.mjs` (six links). It is **not** this bundle: a producer that
exports it must map `witness.checkpoints → witness_checkpoints` and
`sync_proofs → device_sync_proofs` and add `events`, `rekor_anchors`, `bundle_version`,
`exported_at` and the device digests. An implementer must not assume the two documents are
the same because they share a name.

### 4.3 Row digest (`rows_sha256`)

```
rows_sha256 = sha256(JCS(rows sorted by local_seq))
```

`device_sync_proofs.batch_sha256` is the device's hash of the batch the server *received*;
`ingest_events_for_device()` rewrites the payload on the way in (consent-stripped text,
coarsened location), so the device's hash can never be recomputed from stored rows. The kept
rows' digest can, and the checkpoint's `device_batch_heads[].last_batch_sha256` is that same
digest. `batch_sha256` travels beside it as opaque evidence.

### 4.4 Offline and custody

The bundle is verified with no network. Both implementations carry the Sigstore key
compiled in (`tools/witness/rekor.py`, `verify_core.js`); the log ID is recomputed as
`sha256(SPKI DER)` so pinning the key pins the log. The bundle is untrusted input: it is read
as data, rendered with `textContent` only, never as markup, and never fetched from anywhere.

### 4.5 Acceptance criteria (bundle)

1. Both verifiers accept `fixtures/bundles.json["bundles"]["valid"]` with zero findings.
2. Each of the 18 fixture cases produces exactly its declared finding set in both
   implementations.
3. Both implementations produce identical derived numbers for every case, compared against
   the generator's table (neither is the other's oracle).
4. `summary_lie` verifies and derives identically to `valid`.
5. A real Sigstore entry (`fixtures/rekor-hashedrekord.json`, log index 148291044) verifies
   offline in both, and its tampered copy does not.

---

## 5. Component 5a — `verify_bundle.py` (the CLI verifier)

- **Interface:** `verify_bundle.py <bundle> [--json] [--min-checkpoint-seq N] [--last-ok PATH] [--now ISO] [--max-age-hours H] [--cover-sheet HTML] [--pdf PDF]`.
- **Floor:** `--min-checkpoint-seq`, else `latest_checkpoint_seq` from `--last-ok`.
  It can never come from the bundle itself.
- **Rules:** `tools/verify/bundle.py` `verify_bundle()`, exactly the table in §5c.
- **Exit codes:** `0` verified, `1` a finding, `3` the file could not be read or the options
  were malformed.
- **Output:** a one-line verdict, the bundle's SHA-256, each finding with code and detail,
  the derived counts; optionally a printable HTML cover sheet and a one-page PDF whose every
  number comes from `Derived` (filled only from rows that passed).

## 5b. Component 5a′ — `verify.html` (the page verifier)

- **Shape:** one file, opened from a folder over `file://`, no server, no network, no install.
  Generated by `build_verify.py` from `verify_core.js`, `verify_ui.js` and the portal's own QR
  encoder; `--check` fails on drift.
- **CSP:** `default-src 'none'; script-src '<sha256 of each block>'; style-src '<sha256>';
  base-uri 'none'; form-action 'none'; connect-src 'none'`. Each hash is **quoted**: an
  unquoted hash is an invalid source Chromium silently drops while blocking the script it was
  meant to allow.
- **Rules:** `verify_core.js` `verifyBundle()`, the same table as the Python half.
- **Input:** a file the user chooses or drops (`FileReader`, `readAsText`).
- **Rendering:** `textContent` only. No `innerHTML`, `insertAdjacentHTML`, `document.write`,
  inline handler, `fetch`, `XMLHttpRequest`, `WebSocket` or `sendBeacon`; no remote script or
  stylesheet.
- **Gateway note:** the page is served from the parent's host. The gateway refuses this
  deployment (see §7), so the page is deployed to the parent's static origin, not here.

## 5c. The shared rule set (both verifiers)

| Rule | Finding(s) |
| :--- | :--- |
| `bundle` is not an object | `bundle_unreadable` |
| `bundle_version != 1` | `bundle_version_unsupported` |
| `witness_checkpoints` absent/empty | `empty_witness_checkpoints` |
| `devices` absent/empty | `empty_devices` |
| a device entry without a string `device_id_sha256` | `device_unreadable` |
| a checkpoint record without `object` | `checkpoint_unreadable` |
| `checkpoint_sha256 != sha256(JCS(object))` | `checkpoint_digest_mismatch` |
| record `checkpoint_seq != object.checkpoint_seq` | `checkpoint_seq_mismatch` |
| `seq` skip between consecutive checkpoints | `checkpoint_gap` |
| `object.prev_checkpoint_sha256 != previous digest` | `checkpoint_fork` |
| `seq == 1` and `prev != 0`×64 | `genesis_mismatch` |
| `audit_seq` decreased, or held with a changed head | `audit_fork` |
| starts above 1 with no floor | `truncated_chain` |
| starts more than one past the floor | `unexplained_truncation` |
| highest `seq` below the floor | `below_floor` |
| an anchor that cannot be read | `rekor_entry_unreadable` |
| SET fails against the pinned key | `rekor_set_invalid` |
| entry's artifact digest ≠ checkpoint digest | `rekor_digest_mismatch` |
| anchor names an absent checkpoint | `rekor_anchor_unknown_checkpoint` |
| anchored `logIndex` not strictly increasing in bundle order | `rekor_index_not_monotonic` |
| no readable anchor and checkpoints exist | `unanchored_bundle` |
| `now - max(integratedTime) > max_age` (default 3h) | `stale_bundle` |
| a proof that is not an object | `proof_unreadable` |
| a proof with no rows | `proof_without_rows` |
| `event_count != len(rows)` | `proof_row_count_mismatch` |
| `local_seq_from/to != first/last row` | `proof_row_range_mismatch` |
| rows skip a `local_seq` | `local_seq_gap` |
| a row's device ≠ its proof's device | `row_device_mismatch` |
| `sha256(JCS(rows)) != rows_sha256` | `proof_rows_mismatch` |
| newest head with no proof at that `last_sync_seq` | `batch_head_unwitnessed` |
| no proof at that position matches `last_batch_sha256` | `batch_head_mismatch` |
| a device's head went backwards between checkpoints | `device_rollback` |
| a device's head held with a different batch | `device_fork` |
| rows for a whole UTC day ≠ the checkpoint's `daily_counts` | `daily_count_mismatch` |
| a `merge_records[]` entry that is not an object | `merge_record_unreadable` |
| a merge record's `record_sha256` ≠ the digest of its own numbers | `merge_record_tampered` |
| a merge record names a device `merge_device_aliases` cannot resolve | `merge_device_unknown` |
| a merge record's absorbed device is not a merged tombstone of its survivor | `merge_alias_dangling` |
| `duplicate_events` ≠ the number of ids in `duplicate_event_ids` | `merge_duplicate_count` |

The daily-count comparison skips the export's own day (`day >= exported_at[:10]`): a bundle
exported at noon legitimately holds fewer rows for today than the checkpoint that counts it.

---

## 6. Prerequisites consumed from Sprint-0 cards through `KB-S0-4A2c`

This card depends on all Sprint-0 P0 cards through `KB-S0-4A2c` (plan `02-KANBAN-TASK-PLAN.md`,
`KB-S0-5A2` line). What it actually consumes from them, by owner:

| Prerequisite | Owner | What this contract uses it for |
| :--- | :--- | :--- |
| `witness_config.witness_salt` and the `pd_witness_*` digest helpers (`pd_witness_family_sha256`, `pd_witness_device_sha256`, `pd_witness_membership_sha256`, `pd_witness_emergency_stop_devices`) | `KB-S0-1A` (`R6-02`, `R7-03`, `R9-PG-02`, `R10-01`) + `KB-W12-02E` migration | The zero-PII identity of every checkpoint field (§0, §2.2). |
| Canonical `witness_checkpoints` table, immutability triggers, `ENABLE ALWAYS` | `KB-S0-1A1` (`R6-02`, `R7-03`, `R9-PG-02`) | The server-side mirror of the WORM objects the monitor reads. |
| `device_sync_proofs` (`sync_seq`, `prev_batch_sha256`, `cycle_id`, proof chain trigger) and `rpc_sync_v1` recording each accepted batch | `KB-S0-4A2a` (`R6-01` monotonic `local_seq` + `QUEUE_OVERFLOW`), `KB-W12-02E` | The `device_batch_heads` the monitor compares and the `device_sync_proofs` rows the verifiers bind (§4.3). |
| `local_seq` at capture time and the signed `QUEUE_OVERFLOW` receipt | `KB-S0-4A2a` (`R6-01`) | `local_seq` gap checks and the `evicted` flag the cover sheet counts (§5c). |
| `EMERGENCY_STOP_COLLECTION` signed event and `CollectionGate` | `KB-S0-4A2b` (`R9-SM-01`) | `emergency_stop_devices` in the checkpoint and the monitor's RED (§1.3 #15). |
| The verification bundle's witness section and `rpc_verification_bundle_v1` | `KB-W12-02F`/`KB-W12-02G` (already shipped) | The `witness_checkpoints` source a producer exports from (§4.2). |
| Portal's zero-JS CSP and `qr-svg.js` | `KB-S0-3A` | The QR encoder inlined into `verify.html` and the strict-CSP pattern it copies (§5b). |
| The `pd_witness_worker` / `pd_embed_worker` narrow roles and `NOBYPASSRLS` work | `KB-S0-1A3` (`R10-A6-06`), `KB-S0-5A1` (`R12-SC-05`) | The `pd_witness_worker` token the anchoring daemon presents (§3.1). |
| `tools/verify-restore.sh` streaming and the backup shipping to the same WORM bucket | `KB-S0-5A1` (`R12-SC-04`) | The second prefix (`backups/<family>/`) the token scope covers (§3.3). |

Cards **after** `KB-S0-4A2c` that consume this contract: `KB-S0-5A1` (runs in parallel),
`KB-W12-02E` (the server-side anchorer is its dependency: plan line 163 lists `KB-S0-5A2` as
`KB-W12-02E`'s dependency), `KB-W12-02K1`, `KB-W12-02F`.

---

## 7. Environment facts that change what can be verified here

- `verify.html`'s CSP forbids every network request, so the page works over `file://`. Deploy
  it to the parent's static origin; this host's portal gateway is not the parent's origin.
- There is no parent WORM bucket on this development host. The S3/R2 path is exercised
  through `LocalWormStore` (a directory mirror) plus a byte-exact SigV4 known-answer suite
  generated by botocore; the Sigstore path is exercised against a genuine public entry.
  A live-bucket run is an operator step, not a CI step.
- Node 22+, Python 3 with the standard library only, no npm install for either verifier.

---

## 8. Gate commands

```bash
python3 tools/witness/test_deadman_monitor.py         # the monitor
python3 tools/witness/test_witnessing_contract.py     # this document against the code
python3 tools/verify/test_verify_bundle.py            # the Python verifier
node --test tools/verify/test_verify_html.mjs         # the shipped page
python3 tools/verify/gen-fixtures.py --check          # fixtures still match their generator
python3 tools/verify/build_verify.py --check          # verify.html still matches its sources
node --test tools/witness/anchor-chains.test.mjs      # the server-side anchoring daemon
```

All of them run in `tools/check-ci.sh` and in the CI tools job (the contract test in both; the
other seven were already wired).

---

## 9. Definitions of done

A `KB-S0-5A2` implementation is done when:

1. Every acceptance list in §1.8, §2.5, §3.5, §4.5, §5 and §5b passes on a clean checkout.
2. `tools/witness/test_witnessing_contract.py` passes: this document names every emitted
   code and the code implements every documented rule.
3. A RED condition is reachable from a fixture and produces `exit 1` in quiet hours.
4. An unreadable store produces `exit 3` and does not advance state.
5. Both verifiers agree on all 18 fixture bundles and on the real Sigstore entry, and
   disagree on each tampered one.
6. Nothing in a checkpoint, an alert, `last_ok.json` or a witness section carries PII.
