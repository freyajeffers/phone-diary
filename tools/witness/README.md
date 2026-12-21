# `tools/witness` — the parent's side of witnessing

Standard-library Python only, because this runs in the parent's own account and "install these
packages first" is where a watchdog goes to die.

| File | What it is |
| :--- | :--- |
| `anchor-chains.mjs` | Server-side anchoring daemon: builds zero-PII checkpoints, anchors Rekor/TSA, appends to the parent WORM bucket, records receipts. |
| `jcs.mjs` | RFC 8785 canonical JSON for the daemon, checked against the same vectors as the Python/browser halves. |
| `worm_put.mjs` | Append-only PutObject client (SigV4 + local mirror), shared by the anchoring daemon and backup shipping. |
| `deadman_monitor.py` | The monitor: reads the bucket, runs the checks, keeps state, writes `last_ok.json`, alerts by exit code and webhook. |
| `drill_worm_checkpoints.py` | The simulated run: a loopback S3-compatible endpoint (SigV4 verified, write-once enforced), the real append client, the real monitor, and every produced checkpoint validated against the contract schema. |
| `worm_store.py` | The bucket: a local directory mirror, or S3/R2 read over `urllib` with SigV4 signed by hand. Also the write-token scope check. |
| `checkpoint.py` | The `chk_<012d>.json` object contract: keys, fields, validation, canonical digest. |
| `rekor.py` | Sigstore entries verified offline: SET against a compiled-in key, the logID-derived-from-key rule, the artifact-digest binding, RFC 6962 inclusion proofs. |
| `ecdsa_p256.py` | P-256 verification with no imports beyond `hashlib`. Verification only; there is no signing or secret material here. |
| `canonical.py` | RFC 8785 canonical JSON — the one serialisation every digest uses. |
| `github-action/deadman.yml` | The template a parent copies into her own private repository. |
| `fixtures/sigv4-vectors.json` | Known answers from botocore, so a hand-rolled signer is checked against the reference implementation. |

```bash
python3 tools/witness/test_deadman_monitor.py      # the parent's monitor, no network
python3 tools/witness/drill_worm_checkpoints.py     # a simulated run against a loopback endpoint
node --test tools/witness/anchor-chains.test.mjs   # the server's anchoring daemon, no network
```

Design notes, the check table, severities, the state file and the deployment options are in
[`docs/16-witnessing-and-verification.md`](../../docs/16-witnessing-and-verification.md).
