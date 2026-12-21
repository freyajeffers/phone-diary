#!/usr/bin/env python3
"""Verify a bundle on the command line, and print the cover sheet a court can read.

    python3 tools/verify/verify_bundle.py export/verify-bundle.json \\
        --last-ok ~/.pd-witness/last_ok.json --cover-sheet cover.html --pdf cover.pdf

Exit codes: `0` verified, `1` a finding, `3` the file could not be read at all. A verifier
that answers 0 because it could not open the file is a verifier that says "verified" to a
truncated download.

Every number on the cover sheet comes from `Derived`, which is filled only from rows that
passed verification. The bundle's own `summary` is never read — `fixtures/bundles.json` has a
`summary_lie` case whose cover sheet must be identical to the honest one, and the test asserts
exactly that.

Two documents are called "bundle" here, and this CLI reads both: that `verify-bundle.json`
(verified by `bundle.py`) and a *witness bundle* -- the dead-man monitor's own evidence, as a
directory or zip of `checkpoints/<family>/chk_<012d>.json` objects, the write token's bucket
policy and the parent's `last_ok.json`. The witness bundle is verified by `witness_bundle.py`,
which validates every checkpoint against the contract's schema, checks WORM slot discipline
and the token scope, and recomputes the RED P0 classification from the checkpoint stream:

    python3 tools/verify/verify_bundle.py tools/verify/fixtures/witness/valid
"""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(HERE.parent / "witness"))

import bundle as bundle_module  # noqa: E402
import witness_bundle as witness_module  # noqa: E402

EXIT_VERIFIED = 0
EXIT_FINDING = 1
EXIT_UNREADABLE = 3

PROVES = [
    "Each checkpoint's contents hash to the digest it records, and each one links to the one before it.",
    "The first checkpoint points at sixty-four zeroes, so the chain has a defined beginning.",
    "Every checkpoint named here was anchored in a public transparency log, and that anchor was "
    "checked offline against a key compiled into this verifier.",
    "Every event row hashes to the value a watched checkpoint recorded for its batch, so a row "
    "cannot be added, edited, reordered or dropped without this verification failing.",
    "The per-day event counts in the bundle agree with the counts the witness recorded.",
]

CANNOT_PROVE = [
    "That the phone was telling the truth when it recorded an event. Signing proves origin, not accuracy.",
    "That nothing was ever deleted before it was witnessed: a host that stops writing checkpoints is "
    "visible to the watchdog, not to this file.",
    "Who was holding the phone. Identity claims come from enrollment, not from this bundle.",
    "That the diary text shown here is complete beyond the rows exported — the daily counts are what "
    "make a filtered export visible, and they cover days, not individual entries.",
]


def _read_last_ok(path: str | None) -> int | None:
    if not path:
        return None
    try:
        value = json.loads(Path(path).expanduser().read_text("utf-8"))
    except (OSError, json.JSONDecodeError):
        return None
    sequence = value.get("latest_checkpoint_seq")
    return sequence if isinstance(sequence, int) else None


def _qr_svg(url: str, scale: int = 4) -> str:
    """A QR for the log entry, when the optional encoder is installed.

    `tools/requirements-qr.lock` pins it for the release tooling. When it is absent the sheet
    prints the URL instead and says so: an omitted QR is a rendering gap, and a *wrong* QR
    would be a lie about where the evidence lives.
    """
    try:
        import qrcode  # noqa: PLC0415 - optional by design
        import qrcode.image.svg  # noqa: F401,PLC0415
    except Exception:
        return ""
    try:
        image = qrcode.make(url, image_factory=qrcode.image.svg.SvgPathImage, box_size=scale, border=2)
        import io  # noqa: PLC0415

        buffer = io.BytesIO()
        image.save(buffer)
        return buffer.getvalue().decode("utf-8")
    except Exception:
        return ""


def cover_sheet_html(result: bundle_module.Result, bundle_digest: str, source: str) -> str:
    derived = result.derived
    family = result.bundle.get("family") or {}
    verdict = "VERIFIED" if result.ok else "NOT VERIFIED"
    rekor_url = ""
    if derived.rekor_log_indexes:
        rekor_url = f"https://search.sigstore.dev/?logIndex={max(derived.rekor_log_indexes)}"

    daily_rows = "".join(
        f"<tr><td>{day}</td><td class='num'>{count}</td></tr>"
        for day, count in sorted(derived.daily_event_counts.items())
    ) or "<tr><td colspan='2'>No rows in this export.</td></tr>"
    device_rows = "".join(
        f"<tr><td><code>{device[:16]}…</code></td><td class='num'>{count}</td></tr>"
        for device, count in sorted(derived.per_device_event_counts.items())
    ) or "<tr><td colspan='2'>No devices with rows.</td></tr>"
    findings = "".join(
        f"<li><strong>{finding.code}</strong> — {finding.sentence()} <span class='meta'>{finding.detail}</span></li>"
        for finding in result.findings
    ) or "<li>No findings. Every check passed.</li>"
    qr = _qr_svg(rekor_url) if rekor_url else ""

    return f"""<!doctype html>
<html lang="en"><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; img-src data:">
<title>Integrity record — cover sheet</title>
<style>
  body {{ font: 15px/1.5 system-ui, sans-serif; margin: 2rem auto; max-width: 46rem; color: #16171a; }}
  h1 {{ font-size: 1.4rem; margin-bottom: .25rem; }}
  .meta {{ color: #52525b; font-size: .85rem; }}
  table {{ border-collapse: collapse; margin: .5rem 0 1.5rem; width: 100%; }}
  td, th {{ border-bottom: 1px solid #d9d9d9; padding: .3rem .4rem; text-align: left; }}
  .num {{ text-align: right; font-variant-numeric: tabular-nums; }}
  .verdict {{ font-weight: 600; }}
  .verdict.ok {{ color: #0b5f33; }}
  .verdict.bad {{ color: #a4161a; }}
  ul {{ padding-left: 1.2rem; }}
  .box {{ border: 1px solid #d9d9d9; border-radius: .4rem; padding: .8rem 1rem; margin: 1rem 0; }}
  .qr svg {{ width: 8rem; height: 8rem; }}
  @media print {{ body {{ margin: 0; max-width: none; }} .box {{ break-inside: avoid; }} }}
</style></head>
<body>
<h1>Integrity record — cover sheet</h1>
<p class="meta">Family <code>{family.get("family_id_sha256", "")[:16]}…</code> ·
bundle SHA-256 <code>{bundle_digest}</code> · produced by <code>{source}</code></p>
<p class="verdict {"ok" if result.ok else "bad"}">{verdict}</p>
<ul>{findings}</ul>

<h2>What the record contains</h2>
<table>
<tr><th>Measure</th><th class="num">Value</th></tr>
<tr><td>Witness checkpoints verified</td><td class="num">{derived.checkpoints} (#{derived.lowest_checkpoint_seq}–#{derived.highest_checkpoint_seq})</td></tr>
<tr><td>Checkpoints anchored in the public transparency log</td><td class="num">{derived.anchored_checkpoints}</td></tr>
<tr><td>Devices</td><td class="num">{derived.devices}</td></tr>
<tr><td>Sync proofs verified</td><td class="num">{derived.proofs}</td></tr>
<tr><td>Event rows verified</td><td class="num">{derived.events}</td></tr>
<tr><td>First / last observed (UTC)</td><td class="num">{derived.first_observed_at or "—"} / {derived.last_observed_at or "—"}</td></tr>
<tr><td>Events dropped for queue overflow (counted, not hidden)</td><td class="num">{derived.evicted_events}</td></tr>
<tr><td>Events with an unanchored clock</td><td class="num">{derived.unanchored_clock_events}</td></tr>
</table>

<h2>Rows per day (recounted from the exported rows)</h2>
<table>{daily_rows}</table>
<h2>Rows per device</h2>
<table>{device_rows}</table>

<div class="box">
<h2>What this record proves</h2>
<ul>{"".join(f"<li>{item}</li>" for item in PROVES)}</ul>
</div>
<div class="box">
<h2>What this record cannot prove</h2>
<ul>{"".join(f"<li>{item}</li>" for item in CANNOT_PROVE)}</ul>
</div>

{"<p class='qr'>" + qr + "</p>" if qr else ""}
<p>{"Public log entry: <code>" + rekor_url + "</code>" if rekor_url else "No public log entry is included in this bundle."}</p>
<p class="meta">Verified with <code>tools/verify/verify_bundle.py</code> from the same public
release as the phone's app. No network access is used: the transparency-log keys are compiled in.</p>
</body></html>
"""


def _pdf_escape(text: str) -> str:
    return text.replace("\\", r"\\").replace("(", r"\(").replace(")", r"\)")


def cover_sheet_pdf(result: bundle_module.Result, bundle_digest: str) -> bytes:
    """A one-page PDF built from the same derived numbers as the HTML sheet.

    Written by hand rather than with a library: the verifier has to run on a parent's machine
    with nothing installed, and a PDF library would be the only dependency in the whole tool.
    The structure is the minimum a reader requires — catalog, page tree, one page, one font,
    one content stream — and it is byte-stable for a given input, which is what lets the test
    assert that changing the bundle's `summary` changes nothing.
    """
    derived = result.derived
    verdict = "VERIFIED" if result.ok else "NOT VERIFIED"
    lines: list[tuple[int, str]] = [
        (16, "Phone Diary — integrity record cover sheet"),
        (10, f"Family {str((result.bundle.get('family') or {}).get('family_id_sha256', ''))[:16]}..."),
        (10, f"Bundle SHA-256 {bundle_digest}"),
        (12, f"{verdict}: {len(result.findings)} finding(s)"),
        (10, ""),
        (11, "What the record contains"),
        (10, f"  Witness checkpoints verified: {derived.checkpoints} (#{derived.lowest_checkpoint_seq}-#{derived.highest_checkpoint_seq})"),
        (10, f"  Anchored in the public transparency log: {derived.anchored_checkpoints}"),
        (10, f"  Devices: {derived.devices}    Sync proofs: {derived.proofs}    Rows verified: {derived.events}"),
        (10, f"  First observed (UTC): {derived.first_observed_at or '-'}"),
        (10, f"  Last observed  (UTC): {derived.last_observed_at or '-'}"),
        (10, f"  Events dropped for overflow: {derived.evicted_events}    Unanchored clocks: {derived.unanchored_clock_events}"),
        (10, ""),
        (11, "Rows per day (recounted from the exported rows)"),
    ]
    for day, count in sorted(derived.daily_event_counts.items()):
        lines.append((10, f"  {day}: {count}"))
    lines.append((10, ""))
    lines.append((11, "Findings"))
    if result.findings:
        for finding in result.findings[:14]:
            lines.append((10, f"  {finding.code}: {finding.sentence()}"[:110]))
    else:
        lines.append((10, "  None. Every check passed."))
    lines.append((10, ""))
    lines.append((9, "This sheet prints only numbers recomputed from verified rows. Its limits are stated in"))
    lines.append((9, "docs/16-witnessing-and-verification.md: signing proves origin, not accuracy."))

    y = 780
    content = ["BT"]
    for size, text in lines:
        content.append(f"/F1 {size} Tf 1 0 0 1 56 {y} Tm ({_pdf_escape(text)}) Tj")
        y -= size + 6
        if y < 60:
            break
    content.append("ET")
    stream = "\n".join(content).encode("latin-1", "replace")

    objects: list[bytes] = [
        b"<< /Type /Catalog /Pages 2 0 R >>",
        b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
        b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Resources << /Font << /F1 4 0 R >> >> "
        b"/Contents 5 0 R >>",
        b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>",
        b"<< /Length " + str(len(stream)).encode("ascii") + b" >>\nstream\n" + stream + b"\nendstream",
    ]

    out = bytearray(b"%PDF-1.4\n%\xe2\xe3\xcf\xd3\n")
    offsets: list[int] = []
    for index, payload in enumerate(objects, start=1):
        offsets.append(len(out))
        out += f"{index} 0 obj\n".encode("ascii") + payload + b"\nendobj\n"
    xref_at = len(out)
    out += f"xref\n0 {len(objects) + 1}\n".encode("ascii")
    out += b"0000000000 65535 f \n"
    for offset in offsets:
        out += f"{offset:010d} 00000 n \n".encode("ascii")
    out += f"trailer\n<< /Size {len(objects) + 1} /Root 1 0 R >>\nstartxref\n{xref_at}\n%%EOF\n".encode("ascii")
    return bytes(out)


def _print_witness_report(result: witness_module.Result, source: str) -> None:
    """The witness bundle's report: a verdict, each check with its reason, then findings."""
    print(f"{'PASS' if result.ok else 'FAIL'}  {source}  (witness bundle, {result.kind or 'unreadable'})")
    if result.family:
        print(f"  family         {result.family}")
    print(f"  checkpoints    {result.checkpoints} (#{result.lowest}-#{result.highest})")
    severity = result.severity
    print(
        f"  RED P0         recomputed {severity.recomputed}, declared {severity.declared or 'nothing'}"
        f"{' -- confirmed' if severity.confirmed else ''}"
    )
    if severity.reasons:
        print(f"                 from {', '.join(severity.reasons)}")
    for check in result.checks:
        reason = f"  {check.reason}" if check.reason else ""
        print(f"  [{check.status}] {check.name:<14}{reason}")
    for finding in result.findings:
        print(f"  {finding.code}: {finding.sentence()} [{finding.detail}]")


def _witness_argument(path: str) -> bool:
    """Is this path a witness bundle (a directory, or a zip) rather than a JSON document?"""
    target = Path(path).expanduser()
    if target.is_dir():
        return True
    if target.is_file() and zipfile.is_zipfile(target):
        return True
    return False


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("bundle", help="path to verify-bundle.json, or to a witness bundle directory/zip")
    parser.add_argument("--json", action="store_true", dest="as_json", help="print the result as JSON")
    parser.add_argument("--min-checkpoint-seq", type=int, default=None, help="out-of-band floor")
    parser.add_argument("--last-ok", default=None, help="the parent monitor's last_ok.json, for the floor")
    parser.add_argument("--now", default="", help="ISO-8601 instant, for a replay")
    parser.add_argument("--max-age-hours", type=float, default=3.0)
    parser.add_argument("--cover-sheet", default="", help="write a printable HTML cover sheet here")
    parser.add_argument("--pdf", default="", help="write a one-page PDF cover sheet here")
    args = parser.parse_args(argv)

    import datetime as dt

    if _witness_argument(args.bundle):
        if args.cover_sheet or args.pdf:
            print("verify_bundle: the cover sheet is for a verify-bundle.json, not a witness bundle", file=sys.stderr)
            return EXIT_UNREADABLE
        loaded = witness_module.load_bundle(args.bundle)
        result = witness_module.verify_witness_bundle(
            loaded,
            min_checkpoint_seq=args.min_checkpoint_seq,
            last_ok_path=args.last_ok,
        )
        if args.as_json:
            print(json.dumps(result.as_dict(), indent=2, sort_keys=True))
        else:
            _print_witness_report(result, args.bundle)
        return EXIT_VERIFIED if result.ok else EXIT_FINDING

    try:
        payload = Path(args.bundle).read_bytes()
        data = json.loads(payload)
    except (OSError, json.JSONDecodeError) as error:
        print(f"verify_bundle: cannot read {args.bundle}: {error}", file=sys.stderr)
        return EXIT_UNREADABLE

    floor = args.min_checkpoint_seq
    if floor is None:
        floor = _read_last_ok(args.last_ok)
    now = None
    if args.now:
        try:
            now = dt.datetime.fromisoformat(args.now.replace("Z", "+00:00"))
        except ValueError:
            print(f"verify_bundle: --now is not an ISO-8601 instant: {args.now}", file=sys.stderr)
            return EXIT_UNREADABLE

    result = bundle_module.verify_bundle(
        data,
        now=now,
        min_checkpoint_seq=floor,
        max_age=dt.timedelta(hours=args.max_age_hours),
    )
    digest = hashlib.sha256(payload).hexdigest()

    if args.as_json:
        print(json.dumps({**result.as_dict(), "bundle_sha256": digest}, indent=2, sort_keys=True))
    else:
        print(f"{'VERIFIED' if result.ok else 'NOT VERIFIED'}  {args.bundle}")
        print(f"  bundle sha256  {digest}")
        for finding in result.findings:
            print(f"  {finding.code}: {finding.sentence()} [{finding.detail}]")
        derived = result.derived
        print(
            f"  checkpoints {derived.checkpoints} (#{derived.lowest_checkpoint_seq}-#{derived.highest_checkpoint_seq}), "
            f"anchored {derived.anchored_checkpoints}, devices {derived.devices}, "
            f"proofs {derived.proofs}, rows {derived.events}"
        )

    if args.cover_sheet:
        Path(args.cover_sheet).write_text(cover_sheet_html(result, digest, "tools/verify/verify_bundle.py"), "utf-8")
        print(f"  cover sheet    {args.cover_sheet}")
    if args.pdf:
        Path(args.pdf).write_bytes(cover_sheet_pdf(result, digest))
        print(f"  pdf            {args.pdf}")

    return EXIT_VERIFIED if result.ok else EXIT_FINDING


if __name__ == "__main__":
    raise SystemExit(main())
