# `tools/verify` — offline verification of an exported record

Two verifiers, one rule set, no network.

| File | What it is |
| :--- | :--- |
| `verify_bundle.py` | The command-line verifier. Also writes a printable HTML cover sheet and a one-page PDF. |
| `bundle.py` | The rules, as a library: findings, the recorded checks, and the derived statistics every printed number comes from. |
| `verify.html` | The page a parent opens from a folder: drop a bundle, read the verdict. Generated — see `build_verify.py`. |
| `verify_core.js` | The same rules in JavaScript, with RFC 8785, SHA-256 and P-256 written out so nothing has to be installed or fetched. |
| `verify_ui.js` | Reading the file and rendering the result, `textContent` only. |
| `build_verify.py` | Assembles `verify.html` and computes its CSP hashes. `--check` fails when the shipped file has drifted. |
| `gen-fixtures.py` | Builds `fixtures/bundles.json` (18 bundles, their expected findings, and the derived numbers both halves must agree on). `--check` fails when it is stale. |
| `witness_bundle.py` | The rules for a *witness bundle*: the monitor's `chk_<012d>.json` objects, the write token's policy and the parent's `last_ok.json`, as a directory or zip. Recomputes the RED P0. |
| `gen-witness-fixtures.py` | Builds `fixtures/witness/` (a valid witness bundle plus six tampers, each as a directory and a zip) and the verdicts they must produce. `--check` fails when it is stale. |
| `fixtures/rekor-hashedrekord.json` | A real Sigstore Public Good entry, so SET verification is tested against the real log rather than a mock. |
| `fixtures/jcs-vectors.json` | Canonical-JSON vectors produced by V8's own serialisation, shared with `tools/witness/canonical.py`. |

```bash
python3 tools/verify/verify_bundle.py verify-bundle.json \
    --last-ok ~/.pd-witness/last_ok.json --cover-sheet cover.html --pdf cover.pdf

python3 tools/verify/test_verify_bundle.py     # rules, fixtures, PDF structure
python3 tools/verify/test_witness_bundle.py    # witness bundles: containers, WORM slots, RED P0
node --test tools/verify/test_verify_html.mjs  # the shipped page: CSP, parity, no markup injection
python3 tools/verify/gen-fixtures.py --check
python3 tools/verify/gen-witness-fixtures.py --check
python3 tools/verify/build_verify.py --check
```

A witness bundle is verified with the same CLI:

```bash
python3 tools/verify/verify_bundle.py tools/verify/fixtures/witness/valid
python3 tools/verify/verify_bundle.py tools/verify/fixtures/witness/tampered-token.zip --json
```

Exit codes: `0` verified, `1` a finding, `3` the file could not be read.

What the bundle contains, why `rows_sha256` exists beside the device's own `batch_sha256`, and
what the verifier can and cannot prove are in
[`docs/16-witnessing-and-verification.md`](../../docs/16-witnessing-and-verification.md).
