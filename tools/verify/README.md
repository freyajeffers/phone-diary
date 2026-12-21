# `tools/verify` — offline verification of an exported record

Two verifiers, one rule set, no network.

| File | What it is |
| :--- | :--- |
| `verify_bundle.py` | The command-line verifier. Also writes a printable HTML cover sheet and a one-page PDF. |
| `bundle.py` | The rules, as a library: findings, the recorded checks, and the derived statistics every printed number comes from. |
| `verify.html` | The page a parent opens from a folder: drop a bundle, read the verdict. Generated — see `build_verify.py`. |
| `verify_core.js` | The same rules in JavaScript, with RFC 8785, SHA-256 and P-256 written out so nothing has to be installed or fetched. |
| `verify_posture.js` | The monitor's RED/AMBER classification in the page: the contract's checkpoint schema, WORM slot discipline, the scoped write-token rule and the verdict. The browser half of `posture.py`. |
| `verify_ui.js` | Reading the file and rendering the result, `textContent` only. |
| `build_verify.py` | Assembles `verify.html` and computes its CSP hashes. `--check` fails when the shipped file has drifted. |
| `gen-fixtures.py` | Builds `fixtures/bundles.json` (18 bundles, their expected findings, and the derived numbers both halves must agree on). `--check` fails when it is stale. |
| `posture.py` | The RED P0 classification recomputed offline from a bundle (optionally with a parent-collected bucket posture record), as a CLI. |
| `gen-posture-fixtures.py` | Builds `fixtures/posture-cases.json`, the classification cases both halves are asserted against. |
| `browser_check.mjs` | Opens the shipped page over `file://` in Chromium, drops every fixture through the real file input, and refuses any network request. Skipped where no browser is installed. |
| `witness_bundle.py` | The rules for a *witness bundle*: the monitor's `chk_<012d>.json` objects, the write token's policy and the parent's `last_ok.json`, as a directory or zip. Recomputes the RED P0. |
| `integration_run.py` | The end-to-end run: a live monitor cycle over the drill's loopback endpoint, its objects packaged as a witness bundle, and that bundle handed to both verifiers (the CLI and the shipped page in Chromium) -- then the same on a dead-man tick and on three tampers. Skipped where no browser is installed. |
| `gen-witness-fixtures.py` | Builds `fixtures/witness/` (a valid witness bundle plus six tampers, each as a directory and a zip) and the verdicts they must produce. `--check` fails when it is stale. |
| `fixtures/rekor-hashedrekord.json` | A real Sigstore Public Good entry, so SET verification is tested against the real log rather than a mock. |
| `fixtures/jcs-vectors.json` | Canonical-JSON vectors produced by V8's own serialisation, shared with `tools/witness/canonical.py`. |

```bash
python3 tools/verify/verify_bundle.py verify-bundle.json \
    --last-ok ~/.pd-witness/last_ok.json --cover-sheet cover.html --pdf cover.pdf

python3 tools/verify/posture.py --bundle verify-bundle.json --posture posture.json
python3 tools/verify/posture.py --collect local:/srv/worm-mirror \
    --family-hash 9f2c1d0a4b6e8c31 --out posture.json

python3 tools/verify/test_verify_bundle.py     # rules, fixtures, PDF structure
python3 tools/verify/test_posture.py            # the classification, both halves, the CLI
python3 tools/verify/test_witness_bundle.py    # witness bundles: containers, WORM slots, RED P0
node --test tools/verify/test_verify_html.mjs  # the shipped page: CSP, parity, no markup injection
node tools/verify/browser_check.mjs             # the page in a real browser, zero network
python3 tools/verify/integration_run.py         # monitor -> bundle -> both verifiers, end to end
python3 tools/verify/gen-fixtures.py --check
python3 tools/verify/gen-posture-fixtures.py --check
python3 tools/verify/gen-witness-fixtures.py --check
python3 tools/verify/build_verify.py --check
```

A witness bundle is verified with the same CLI:

```bash
python3 tools/verify/verify_bundle.py tools/verify/fixtures/witness/valid
python3 tools/verify/verify_bundle.py tools/verify/fixtures/witness/tampered-token.zip --json
```

Exit codes: `0` verified, `1` a finding, `3` the file could not be read.

`verify.html` is served from the parent's own host, or opened from a folder over
`file://`; it is never served by the diary host it verifies. It reads only the files the
parent chooses and makes no network request (its CSP allows no network source).

What the bundle contains, why `rows_sha256` exists beside the device's own `batch_sha256`, and
what the verifier can and cannot prove are in
[`docs/16-witnessing-and-verification.md`](../../docs/16-witnessing-and-verification.md).
