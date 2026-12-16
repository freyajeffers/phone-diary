#!/usr/bin/env python3
"""Read the highest published versionCode for a package from an F-Droid index.

The release workflow has no F-Droid checkout and no build-counter file it can
trust: the counter is local state, and a runner starts empty. The published
index is the one authority on what users already have, so the next
versionCode is derived from it rather than from a number a workflow guessed.

    tools/fdroid_next_version_code.py --index index-v2.json --package com.jeffers.phonediary
    tools/fdroid_next_version_code.py --url https://fdroid.freyajeffers.rocks/repo/index-v2.json

It prints the highest published versionCode and the next one as shell
assignments (``PD_PUBLISHED_VERSION_CODE=`` / ``PD_NEXT_VERSION_CODE=``) and a
human summary on stderr. It fails closed (exit 2) on an unreadable index, an
absent package, or a malformed versionCode: a release that silently starts from
zero would republish an existing number.

The F-Droid index is signed (entry.json holds the signature over the index);
this reads an already-fetched index and does not verify that signature. The
caller fetches it over TLS from the repository the release is published to.
"""

from __future__ import annotations

import argparse
import json
import sys
import urllib.request
from pathlib import Path


def published_codes(index: dict, package: str) -> list[int]:
    try:
        versions = index["packages"][package]["versions"]
    except KeyError as error:
        raise SystemExit(f"error: {package} is not in the index: {error}") from error
    codes: list[int] = []
    for entry in versions.values():
        raw = entry.get("manifest", {}).get("versionCode")
        try:
            code = int(raw)
        except (TypeError, ValueError) as error:
            raise SystemExit(f"error: malformed versionCode {raw!r} in {package}") from error
        if code <= 0:
            raise SystemExit(f"error: non-positive versionCode {code} in {package}")
        codes.append(code)
    if not codes:
        raise SystemExit(f"error: {package} has no published versions")
    return codes


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=(__doc__ or "").splitlines()[0])
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--index", type=Path, help="a local index-v2.json")
    source.add_argument("--url", help="the repository's index-v2.json URL")
    parser.add_argument("--package", default="com.jeffers.phonediary")
    args = parser.parse_args(argv)

    if args.index is not None:
        text = args.index.read_text(encoding="utf-8")
    else:
        with urllib.request.urlopen(args.url, timeout=60) as response:  # noqa: S310 - caller-supplied https URL
            text = response.read().decode("utf-8")
    try:
        index = json.loads(text)
    except json.JSONDecodeError as error:
        raise SystemExit(f"error: the index is not JSON: {error}") from error

    highest = max(published_codes(index, args.package))
    print(f"PD_PUBLISHED_VERSION_CODE={highest}")
    print(f"PD_NEXT_VERSION_CODE={highest + 1}")
    print(
        f"{args.package}: highest published versionCode is {highest}; next is {highest + 1}",
        file=sys.stderr,
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
