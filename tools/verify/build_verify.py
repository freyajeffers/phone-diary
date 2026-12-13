#!/usr/bin/env python3
"""Assemble `verify.html` from its parts, and refuse to let the shipped file drift.

`verify.html` is one file a parent can open from a downloaded folder with no server, no
network and no install. That means three sources have to be inlined, and inlining by hand is
how a page ends up shipping an older copy of the rule it claims to apply:

* `tools/verify/verify_core.js` — the verification rules (also run directly by the test suite).
* `tools/verify/verify_ui.js` — reading the file and rendering the result.
* `portal/src/lib/qr-svg.js` — the QR encoder the portal already uses, so the printed cover
  sheet carries a square that leads to the public log entry without anyone fetching an image
  from a third party.

The transform applied to `qr-svg.js` is one substitution (`export ` at the start of a line is
removed, and the two names the page needs are published on `globalThis`), so the geometry in
the page is the same code the portal's own reference test pins — not a second encoder that
drifted.

The CSP is a hash of each inline block, computed here. A page whose script does not match its
own policy refuses to run at all: that is a loud failure rather than a silent one, and it means
an edit that forgets `--check` breaks visibly instead of shipping a rule nobody reviewed.

Run:

    python3 tools/verify/build_verify.py            # rewrite verify.html
    python3 tools/verify/build_verify.py --check    # fail if it is out of date
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import re
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent
OUTPUT = HERE / "verify.html"

CORE = HERE / "verify_core.js"
UI = HERE / "verify_ui.js"
QR = REPO / "portal" / "src" / "lib" / "qr-svg.js"


def strip_exports(source: str) -> str:
    """Turn an ES module of `export function`/`export const` into a classic script."""
    lines = []
    for line in source.splitlines():
        if line.startswith("export "):
            lines.append(line[len("export ") :])
        elif line.startswith("// @ts-check"):
            continue
        else:
            lines.append(line)
    return "\n".join(lines).strip() + "\n"


def qr_bundle() -> str:
    body = strip_exports(QR.read_text("utf-8"))
    return body + "\nglobalThis.PDQr = { qrMatrix: qrMatrix, QUIET_ZONE: QUIET_ZONE };\n"


STYLE = """
:root { color-scheme: light dark; }
* { box-sizing: border-box; }
body {
  font: 16px/1.55 system-ui, -apple-system, "Segoe UI", sans-serif;
  margin: 0 auto; padding: 1.5rem 1.25rem 4rem; max-width: 52rem; color: #16171a; background: #fbfaf8;
}
h1 { font-size: 1.5rem; margin: 0 0 .25rem; }
h2 { font-size: 1.15rem; margin: 1.75rem 0 .5rem; }
h3 { font-size: 1rem; margin: 1.25rem 0 .4rem; }
p { margin: .5rem 0; }
.meta { color: #52525b; font-size: .85rem; }
.verdict { font-size: 1.1rem; font-weight: 600; margin-top: 1rem; }
.verdict.ok { color: #0b5f33; }
.verdict.bad { color: #a4161a; }
table { border-collapse: collapse; width: 100%; margin: .4rem 0 1rem; }
td, th { border-bottom: 1px solid #d9d9d9; padding: .35rem .4rem; text-align: left; }
th { font-weight: 600; }
.num { text-align: right; font-variant-numeric: tabular-nums; }
ul.findings { padding-left: 1.2rem; }
#pd-drop {
  border: 2px dashed #b7b3a9; border-radius: .6rem; padding: 1.5rem 1rem; text-align: center;
  margin: 1rem 0; background: #f4f1ea;
}
#pd-drop.over { border-color: #0b5f33; background: #eef5ef; }
label.pd-pick {
  display: inline-block; min-height: 48px; line-height: 48px; padding: 0 1.1rem; border-radius: .4rem;
  background: #16171a; color: #fbfaf8; font-weight: 600; cursor: pointer;
}
label.pd-pick:focus-within { outline: 3px solid #0b5f33; outline-offset: 2px; }
input[type=file] { position: absolute; width: 1px; height: 1px; opacity: 0; }
button {
  min-height: 48px; padding: 0 1.1rem; border-radius: .4rem; border: 1px solid #16171a;
  background: transparent; font: inherit; cursor: pointer;
}
.qr { margin: 1rem 0; }
.qr svg { width: 9rem; height: 9rem; }
details { margin: .75rem 0; }
summary { cursor: pointer; font-weight: 600; }
@media (prefers-color-scheme: dark) {
  body { color: #f2efe9; background: #16171a; }
  .meta { color: #a8a8b3; }
  td, th { border-bottom-color: #3a3a42; }
  #pd-drop { background: #1f2024; border-color: #4a4a55; }
  label.pd-pick { background: #f2efe9; color: #16171a; }
  button { border-color: #f2efe9; color: inherit; }
}
@media print {
  body { background: #fff; color: #000; max-width: none; }
  #pd-drop, label.pd-pick, #pd-print, details { display: none; }
}
"""

TEMPLATE = """<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta http-equiv="Content-Security-Policy" content="{csp}">
<title>Phone Diary — offline integrity verifier</title>
<style>{style}</style>
</head>
<body>
<main>
<h1>Phone Diary — offline integrity verifier</h1>
<p class="meta">This page checks a <code>verify-bundle.json</code> export. It runs entirely on
this computer: no network requests, no analytics, no upload. The transparency-log key it uses
is written into this file, not fetched.</p>

<div id="pd-drop">
  <p><strong>Drop the bundle here</strong>, or choose the file.</p>
  <p><label class="pd-pick" for="pd-file">Choose the bundle file</label>
  <input type="file" id="pd-file" accept="application/json,.json"></p>
  <p class="meta">Nothing leaves this page. Opening this file from a folder is enough.</p>
</div>

<p id="pd-status" role="status" aria-live="polite"></p>
<div id="pd-result"></div>
<p><button type="button" id="pd-print">Print this sheet</button></p>

<details>
  <summary>What this verification proves</summary>
  <ul>
    <li>Each checkpoint's contents hash to the digest it records, and each links to the one before it.</li>
    <li>The chain has a defined beginning: the first checkpoint points at sixty-four zeroes.</li>
    <li>Every anchor verifies offline against a Sigstore key compiled into this page, and names
        this checkpoint's digest.</li>
    <li>Every event row hashes to the value a watched checkpoint recorded for its batch, so a
        row cannot be added, edited, reordered or dropped without this page failing.</li>
    <li>Per-day row counts agree with the counts the witness recorded, so filtering a day out of
        the export fails rather than passing quietly.</li>
  </ul>
</details>
<details>
  <summary>What it cannot prove</summary>
  <ul>
    <li>That the phone recorded an accurate event. A signature proves origin, not truth.</li>
    <li>That nothing was deleted before it was witnessed. A host that stops writing checkpoints
        is the watchdog's job, not this file's.</li>
    <li>Who was holding the phone; that comes from enrollment, not from these rows.</li>
    <li>That entries beyond the days covered are complete. The daily counts are the guard, and
        they count days, not individual entries.</li>
  </ul>
</details>

<p class="meta">A terminal equivalent ships in the same release:
<code>python3 tools/verify/verify_bundle.py verify-bundle.json</code>, which also prints a
one-page PDF cover sheet. Both verifiers apply the same rules to the same fixture file.</p>
</main>
<script>{core}</script>
<script>{qr}</script>
<script>{ui}</script>
</body>
</html>
"""


def _hash(text: str) -> str:
    return "sha256-" + base64.b64encode(hashlib.sha256(text.encode("utf-8")).digest()).decode("ascii")


def build() -> str:
    core = CORE.read_text("utf-8").strip() + "\n"
    ui = UI.read_text("utf-8").strip() + "\n"
    qr = qr_bundle()
    style = STYLE.strip() + "\n"
    # The quotes are part of the syntax: an unquoted `sha256-…` is an invalid source that
    # Chromium drops with a console error while blocking the very script it was meant to
    # allow. The page then looks blank for a reason nothing on screen explains.
    def quoted(text: str) -> str:
        return f"'{_hash(text)}'"

    csp = (
        "default-src 'none'; "
        f"script-src {quoted(core)} {quoted(qr)} {quoted(ui)}; "
        f"style-src {quoted(style)}; "
        "base-uri 'none'; form-action 'none'; connect-src 'none'"
    )
    return TEMPLATE.format(csp=csp, style=style, core=core, qr=qr, ui=ui)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--check", action="store_true", help="fail if verify.html is out of date")
    args = parser.parse_args(argv)

    rendered = build()
    if args.check:
        current = OUTPUT.read_text("utf-8") if OUTPUT.is_file() else ""
        if current != rendered:
            print(
                f"{OUTPUT.name} is out of date: run python3 tools/verify/build_verify.py",
                file=sys.stderr,
            )
            return 1
        print(f"{OUTPUT.name} matches its sources ({len(rendered)} bytes)")
        return 0
    OUTPUT.write_text(rendered, "utf-8")
    lines = rendered.count("\n") + 1
    hashes = len(re.findall(r"script-src|style-src", rendered))
    print(f"wrote {OUTPUT} ({len(rendered)} bytes, {lines} lines, {hashes} policy clauses)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
