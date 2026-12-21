# KB-S0-5A2 integration report: the monitor and both offline verifiers, end to end

**Task:** t_bbb23e5d. **Branch:** `wt/t_bbb23e5d`.
**Base commit of this report:** `37397505`.
**Nature of this change:** one integration harness (`tools/verify/integration_run.py`), its
gate wiring, and this report. No production code, SQL, fixture or generated page was
modified.

The unit suites prove each component in isolation and the drill proves the monitor against
a live endpoint; what none of them can show is the *seam*: that the bytes a real monitor
cycle leaves in a bucket are the bytes the two verifiers accept, that a RED tick is RED in
all three programs, and that each tamper a verifier claims to catch is caught by both.

## 0. How this was run

`python3 tools/verify/integration_run.py --out <dir>` does, in one process:

1. starts the drill's loopback S3-compatible endpoint (`tools/witness/drill_worm_checkpoints.py`:
   SigV4 verified per request, write-once enforced with `412`);
2. appends `chk_<012d>.json` objects with the real append client (`tools/witness/worm_put.mjs`)
   and ticks the real monitor CLI (`tools/witness/deadman_monitor.py`);
3. packages the bucket's objects plus `worm-policy.json`, `worm-lock.json` and the parent's
   `last_ok.json` as a witness bundle;
4. runs `tools/verify/verify_bundle.py` on it (the Python verifier);
5. opens the shipped `tools/verify/verify.html` in headless Chromium over `file://`, drops the
   same checkpoints as the one JSON document the page's file input takes, and reads the
   rendered verdict back over CDP, recording every network request;
6. repeats 3–5 on a dead-man tick and on three tampers.

Re-running it: `python3 tools/verify/integration_run.py` (exit 0 = every scenario passed).

## 1. Pass/fail matrix

| # | Acceptance criterion | Where it comes from | Result | Evidence |
|---|---|---|---|---|
| 1 | A live monitor cycle produces real `chk_<012d>.json` checkpoints conforming to the contract §2.2 schema | contract §1.8, §2.5; card body | **PASS** | `live_cycle`: 3 appends over HTTP accepted, monitor exit 0, `3 checkpoint(s) conform to CHECKPOINT_SCHEMA`, `last_ok` `state: green` `#3` |
| 2 | On the untampered bundle, `verify_bundle.py` passes | card body (a) | **PASS** | exit 0, `PASS`, `RED P0 recomputed GREEN, declared green -- confirmed`, all 12 checks PASS |
| 3 | On the same bundle, the parent-hosted `verify.html` passes | card body (b) | **PASS** | page bundle verdict `VERIFIED`; classification `GREEN`; zero network requests beyond the page |
| 4 | The dead-man condition trips and RED P0 is raised | card body; §1.2–1.4 | **PASS** | 25h of silence, inside quiet hours: monitor exit 1, `WITNESS_SILENT` delivered, `last_ok` `state: red` |
| 5 | Both verifiers report that RED | card body | **PASS** | Python: `RED P0 recomputed GREEN, declared red -- confirmed` (exit 0: a declared RED nothing offline can refute is a note, §5c). Page: `WITNESS_SILENT` printed only in the not-checked table with its reason. |
| 6 | A checkpoint field edit makes both verifiers FAIL with the right reason | card body | **PASS** | Python: exit 1, `checkpoint_fork` + `audit_fork`, `red-p0` FAIL. Page: `NOT VERIFIED` + `checkpoint_fork`. |
| 7 | A duplicated slot makes the verifier FAIL | card body | **PASS** | zip with `chk_000000000002.json` stored twice: `checkpoint_slot_written_twice` (exit 1) |
| 8 | An out-of-scope token makes both verifiers FAIL | card body | **PASS** | Python: `worm_token_overbroad` (exit 1). Page: `RED` + `WORM_TOKEN_OVERBROAD`. |
| 9 | The monitor's own run is green: 6 scenarios against the live endpoint | §1.8 | **PASS** | `drill_worm_checkpoints.py` exit 0: negative_controls, happy_path, missed_signal, duplicate_slot, restart, tampered; 20 checkpoints validated |
| 10 | The shared rule set agrees between the two verifiers | §5c, §4.5 | **PASS** | `test_verify_bundle.py` and `test_verify_html.mjs` both green; `browser_check.mjs` 36/36 in Chromium |
| 11 | The page is one file, offline, CSP-sealed, textContent only | §5b | **PASS** | 36 browser cases with zero non-`file://` requests; `build_verify.py --check` clean; page tests 17 pass |
| 12 | The witness-bundle verifier's own rules hold | §4.1–4.5 | **PASS** | `test_witness_bundle.py` 52 OK; `gen-witness-fixtures.py --check` clean |
| 13 | The contract and the code agree | §9.2 | **PASS** | `test_witnessing_contract.py` 17 OK |
| 14 | Object Lock posture is judged on both sides | §1.3 #1–#3 | **PASS (with limitation)** | `worm-lock.json` COMPLIANCE/90d judged PASS by the Python verifier; the page's posture record (collected from the live endpoint) judges the same. No real S3/R2 bucket exists here (§7). |
| 15 | The write token can append but not delete or write elsewhere | §3.4 | **PASS (with defect noted)** | Scoped policy quiet in all three; bucket-wide grant RED in all three. `worm_store.check_write_scope` accepts a *mixed* statement where §3.3 refuses it — recorded, not fixed here (§4). |
| 16 | No PII in a checkpoint, alert, `last_ok.json` or bundle | §9.6 | **PASS** | Every object the run produced holds only salted digests, hashes, integers and UTC strings. |

## 2. What each verifier said, verbatim

Untampered bundle (`verify_bundle.py`):

```
PASS  <bundle>  (witness bundle, directory)
  family         9f2c1d0a4b6e8c31
  checkpoints    3 (#1-#3)
  RED P0         recomputed GREEN, declared green -- confirmed
  [PASS] container  [PASS] checkpoints  [PASS] schema  [PASS] chain  [PASS] audit
  [PASS] devices    [PASS] floor        [PASS] token-scope  [PASS] lock
  [PASS] rekor-entries  [PASS] red-p0
  [NOTE] unjudged   WITNESS_SILENT/WITNESS_NEVER_STARTED ... (the rows a bundle cannot decide)
```

The same checkpoints on the page: `VERIFIED`, classification `GREEN`, every §1.3 row
`pass`, and the same rows listed under "What this page cannot decide from a bundle".

## 3. The failure paths

| Tamper | Python verifier | Page |
|---|---|---|
| `audit_seq` of #2 edited (+7) | exit 1; `checkpoint_fork`, `audit_fork`; RED P0 recomputed RED, declared green → `red-p0` FAIL | `NOT VERIFIED`, `checkpoint_fork` |
| `chk_000000000002.json` stored twice in a zip, second copy rewritten | exit 1; `checkpoint_slot_written_twice` | not reachable: the page takes one file, not a zip |
| `PutObject` added on the whole bucket | exit 1; `worm_token_overbroad`; `token-scope` FAIL | `RED`, `WORM_TOKEN_OVERBROAD` |
| 25h of silence (dead man) | exit 0, `declared red -- confirmed` (§1 row 5) | classification GREEN, `WITNESS_SILENT` listed as not checked |

The dead-man row is where the two verifiers legitimately differ from the monitor, and it is
the contract's own rule, not a defect: `WITNESS_SILENT` needs the storage clock, which a
bundle cannot carry, so the offline verifiers refuse to claim it either way (§1.3 row 8 is
in the "not judged offline" list). They confirm the parent's RED declaration instead of
contradicting it.

## 4. Discrepancies found

1. **`worm_store.check_write_scope` accepts a mixed statement.** A statement whose
   `Resource` list holds both `checkpoints/<family>/*` and `<bucket>/*` is accepted by the
   monitor (`any(...)` over resources), while contract §3.3 says every writable resource must
   be inside the two prefixes. `posture.py` / `verify_posture.js` refuse it, and
   `test_posture.py` records the difference as a known monitor defect. Not fixed here: it is
   in the monitor's rule, changes which policies page the operator, and deserves its own
   card.
2. **The page judges the bundle and the classification separately, and the bundle half
   fails on the monitor's own output.** The witness bundle has no `events` rows and no
   public `rekor_anchors`, so the page's §5c half reports `unanchored_bundle` and a
   `daily_count_mismatch` for the checkpoint's `daily_counts` (0 exported rows vs the
   witness's count) even though the chain is intact and the classification is GREEN. The
   Python witness verifier does not compare daily counts at all. This is a gap in the
   bundle format, not a bug in either half: the witness bundle carries no rows to compare
   against. Recorded, not worked around by weakening a check.

Nothing else diverged: every check both verifiers share agreed on every case.

## 5. Gate wiring

`integration_run.py` needs node and a Chromium for the page half, so it is wired where the
browser check is: in `tools/check-ci.sh` it runs beside `browser_check.mjs` and prints
`SKIPPED` where no browser exists; in `.github/workflows/ci.yml` the step probes for a
browser first and skips rather than failing on the missing one; `tools/test-ci-config.sh`
asserts the step cannot be silently dropped.

## 6. What this integration did not establish

- **No real WORM bucket.** The endpoint is the drill's loopback server, not AWS S3 or
  Cloudflare R2, so real bucket-policy evaluation and real Object Lock remain unobserved
  (contract §7). A live-bucket run is an operator step.
- **No real Rekor anchoring.** Nothing in this run uploads to Sigstore; the checkpoints carry
  no embedded `rekor_entry`, so `rekor-entries` is exercised as "nothing to check". The
  verifiers' SET logic is proven separately against a genuine public entry
  (`fixtures/rekor-hashedrekord.json`).
- **The page's bundle half cannot pass on a witness bundle** (§4.2): the format has no rows
  or public anchors. What the page proves here is the classification half plus the
  chain-level rules that do run.
- **`./tools/check-ci.sh` was not run end to end** for this report (it rebuilds Android
  twice); each witnessing and verification gate was run individually.

## 7. Artifacts

- `tools/verify/integration_run.py` -- the harness (committed).
- The run's own output: `integration-report.json`, `drill-report.json`, and the bundles
  (`untampered/`, `dead-man/`, `duplicated-slot.zip`), kept outside the repository when
  `--out` points there.

## 8. Follow-ups

- Monitor's token scope: make `check_write_scope` require *every* writable resource to be
  inside the prefixes (a one-line rule change plus a case), or decide the mixed statement is
  acceptable and say so in §3.3. Owner: the next card that touches `worm_store.py`.
- Witness bundle format: either the page's bundle half needs a witness-shaped document, or
  the page needs a witness mode that skips the row-based rules and says so. Owner:
  `KB-W12-02E`/`KB-W12-02F` when the bundle producer is built.
