#!/usr/bin/env python3
"""Extract release notes for a version from CHANGELOG.md."""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path


def extract_notes(changelog_text: str, version: str) -> str | None:
    plain = version.lstrip("v")
    pattern = rf"^## \[{re.escape(plain)}\][^\n]*\n(.*?)(?=^## |\Z)"
    match = re.search(pattern, changelog_text, re.MULTILINE | re.DOTALL)
    if match:
        body = match.group(1).strip()
        if body:
            return f"## Phone Diary {plain}\n\n{body}\n"
    return None


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("version", help="version name to extract, e.g. 0.30.1")
    parser.add_argument(
        "--changelog",
        type=Path,
        default=Path("CHANGELOG.md"),
        help="path to CHANGELOG.md",
    )
    parser.add_argument(
        "--output",
        type=Path,
        help="path to write output file (stdout if omitted)",
    )
    args = parser.parse_args(argv)

    if not args.changelog.is_file():
        return 1
    text = args.changelog.read_text(encoding="utf-8")
    notes = extract_notes(text, args.version)
    if not notes:
        return 1
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(notes, encoding="utf-8")
    else:
        sys.stdout.write(notes)
    return 0


if __name__ == "__main__":
    sys.exit(main())
