#!/usr/bin/env python3
"""Read the highest published versionCode and derive today's next one.

The release workflow has no F-Droid checkout and no build-counter file it can
trust: the counter is local state, and a runner starts empty. The published
index is the one authority on what users already have, so the next
versionCode is derived from it rather than from a number a workflow guessed.

    tools/fdroid_next_version_code.py --index index-v2.json --package com.jeffers.phonediary
    tools/fdroid_next_version_code.py --url https://fdroid.freyajeffers.rocks/repo/index-v2.json

versionCode is YYYYMMDDNN: the date of the build, with NN resetting each day.
So the next code is today's date followed by one more than the highest NN
already published *for today* (or 01 when today has none). It is also forced
above the published maximum, so a clock that is behind, or a release for an
earlier day, can never produce a code that goes backwards.

It prints shell assignments (``PD_PUBLISHED_VERSION_CODE=``,
``PD_NEXT_VERSION_CODE=``, ``PD_VERSION_DATE=``, ``PD_VERSION_COUNTER=``) and a
human summary on stderr. It fails closed (exit 2) on an unreadable index, an
absent package, or a malformed versionCode: a release that silently starts from
zero would republish an existing number.

The F-Droid index is signed (entry.json holds the signature over the index);
this reads an already-fetched index and does not verify that signature. The
caller fetches it over TLS from the repository the release is published to.
"""

from __future__ import annotations

import argparse
import datetime
import json
import os
import re
import sys
import urllib.request
from pathlib import Path

COUNTER_MAX = 99
OVERRIDE_RE = re.compile(r"[0-9]+")


def asset_name_pattern(package: str) -> re.Pattern[str]:
    """Compiled regex matching GitHub release APK asset names for package."""
    return re.compile(rf"{re.escape(package)}_([0-9]+)\.apk")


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


def github_release_codes(releases: object, package: str) -> list[int]:
    """Extract positive integer versionCodes from GitHub release APK assets."""
    if not isinstance(releases, list):
        raise SystemExit("error: --github-releases JSON must be a list of releases")
    pattern = asset_name_pattern(package)
    codes: list[int] = []
    for release in releases:
        if not isinstance(release, dict):
            raise SystemExit("error: malformed release entry in --github-releases")
        assets = release.get("assets", [])
        if assets is None:
            continue
        if not isinstance(assets, list):
            raise SystemExit("error: malformed assets list in --github-releases")
        for asset in assets:
            if not isinstance(asset, dict):
                continue
            name = asset.get("name")
            if not isinstance(name, str):
                continue
            match = pattern.fullmatch(name)
            if not match:
                continue
            code = int(match.group(1))
            if code <= 0:
                raise SystemExit(f"error: non-positive versionCode {code} in GitHub release asset {name!r}")
            codes.append(code)
    return codes


def next_code(codes: list[int], date_code: str) -> tuple[int, int]:
    """The next versionCode for date_code, and its daily counter.

    The counter is one above the highest NN already published for that date,
    and the whole code is kept above the published maximum so monotonicity
    holds even when the clock is behind the published builds. Any candidate
    already present in codes is skipped while enforcing COUNTER_MAX.
    """
    prefix = int(date_code)
    counter = max((code - prefix * 100 for code in codes if code // 100 == prefix), default=0) + 1
    if counter > COUNTER_MAX:
        raise SystemExit(
            f"error: no build numbers remain for {date_code}; every NN up to {COUNTER_MAX} is published"
        )
    code = prefix * 100 + counter
    highest = max(codes)
    if code <= highest:
        # The clock is behind a published build (or the index has a later date):
        # continue after the maximum instead of reusing a number.
        if highest % 100 >= COUNTER_MAX:
            raise SystemExit(
                f"error: {highest} leaves no room in its day; the next day must be used"
            )
        code = highest + 1
        counter = code - (code // 100) * 100
        if counter > COUNTER_MAX:
            raise SystemExit(
                f"error: {highest} leaves no room in its day; the next day must be used"
            )
    taken = set(codes)
    while code in taken:
        if code % 100 >= COUNTER_MAX:
            raise SystemExit(
                f"error: no build numbers remain after {code}; the next day must be used"
            )
        code += 1
        counter = code % 100
    return code, counter


def validate_override(value: str, published_max: int) -> int:
    """Validate a manual versionCode override strictly before any output."""
    if not OVERRIDE_RE.fullmatch(value):
        raise SystemExit(f"error: --override must contain only ASCII digits (0-9), got {value!r}")
    requested = int(value)
    if requested <= published_max:
        raise SystemExit(
            f"error: versionCode {requested} is not above the published maximum {published_max}"
        )
    return requested


def write_github_env(path: Path, assignments: dict[str, str]) -> None:
    """Append validated single-line KEY=VALUE assignments to a GITHUB_ENV file."""
    lines: list[str] = []
    for key, value in assignments.items():
        if "\n" in key or "\r" in key or "\n" in value or "\r" in value:
            raise SystemExit(f"error: refusing to write multiline GITHUB_ENV entry for {key!r}")
        lines.append(f"{key}={value}\n")
    with path.open("a", encoding="utf-8") as handle:
        handle.write("".join(lines))


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=(__doc__ or "").splitlines()[0])
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--index", type=Path, help="a local index-v2.json")
    source.add_argument("--url", help="the repository's index-v2.json URL")
    parser.add_argument("--package", default="com.jeffers.phonediary")
    parser.add_argument(
        "--date",
        help="the build date as YYYYMMDD (default: today in PD_BUILD_TIMEZONE, then America/Los_Angeles)",
    )
    parser.add_argument(
        "--published",
        type=int,
        help="a versionCode already published elsewhere (the GitHub release assets); "
        "the next code is kept above it",
    )
    parser.add_argument(
        "--github-releases",
        type=Path,
        help="a local JSON file from the GitHub releases API; APK asset versionCodes are "
        "included in the published maximum and skipped during allocation",
    )
    parser.add_argument(
        "--override",
        help="an optional manual versionCode override (ASCII digits only, must exceed the published maximum)",
    )
    parser.add_argument(
        "--github-env",
        type=Path,
        help="append validated single-line PD_* assignments to this GITHUB_ENV file after all checks succeed",
    )
    parser.add_argument(
        "--code-only",
        action="store_true",
        help="with --published, print only PD_NEXT_VERSION_CODE (the index is read for the day's counter)",
    )
    args = parser.parse_args(argv)

    if args.index is not None:
        try:
            text = args.index.read_text(encoding="utf-8")
        except OSError as error:
            raise SystemExit(f"error: cannot read index {args.index}: {error}") from error
    else:
        with urllib.request.urlopen(args.url, timeout=60) as response:  # noqa: S310 - caller-supplied https URL
            text = response.read().decode("utf-8")
    try:
        index = json.loads(text)
    except json.JSONDecodeError as error:
        raise SystemExit(f"error: the index is not JSON: {error}") from error

    timezone = os.environ.get("PD_BUILD_TIMEZONE") or "America/Los_Angeles"
    if args.date:
        try:
            datetime.datetime.strptime(args.date, "%Y%m%d")
        except ValueError as error:
            raise SystemExit(f"error: --date must be YYYYMMDD: {error}") from error
        date_code = args.date
    else:
        try:
            from zoneinfo import ZoneInfo

            today = datetime.datetime.now(ZoneInfo(timezone))
        except Exception:  # noqa: BLE001 - an unknown zone falls back to the documented default
            today = datetime.datetime.now(datetime.timezone(datetime.timedelta(hours=-8)))
        date_code = today.strftime("%Y%m%d")

    codes = published_codes(index, args.package)
    if args.github_releases is not None:
        try:
            releases_text = args.github_releases.read_text(encoding="utf-8")
        except OSError as error:
            raise SystemExit(
                f"error: cannot read --github-releases {args.github_releases}: {error}"
            ) from error
        try:
            releases = json.loads(releases_text)
        except json.JSONDecodeError as error:
            raise SystemExit(f"error: --github-releases is not JSON: {error}") from error
        codes = [*codes, *github_release_codes(releases, args.package)]
    if args.published is not None:
        codes = [*codes, args.published]

    highest = max(codes)
    code, counter = next_code(codes, date_code)
    resolved_date = f"{code // 100:08d}"

    has_override = args.override is not None and args.override != ""
    if has_override:
        selected_code = validate_override(args.override, highest)
    else:
        selected_code = code

    if args.github_env is not None:
        write_github_env(
            args.github_env,
            {
                "PD_PUBLISHED_VERSION_CODE": str(highest),
                "PD_NEXT_VERSION_CODE": str(code),
                "PD_VERSION_DATE": resolved_date,
                "PD_VERSION_COUNTER": f"{counter:02d}",
                "PD_VERSION_CODE": str(selected_code),
            },
        )
        if has_override:
            print(
                f"using the requested versionCode {selected_code} (published maximum {highest})"
            )
        else:
            print(
                f"using {selected_code} (one above the published maximum {highest}; "
                f"date {resolved_date}, counter {counter:02d})"
            )
        return 0

    if args.code_only:
        print(f"PD_NEXT_VERSION_CODE={code}")
        print(f"PD_VERSION_COUNTER={counter:02d}", file=sys.stderr)
        return 0
    print(f"PD_PUBLISHED_VERSION_CODE={highest}")
    print(f"PD_NEXT_VERSION_CODE={code}")
    print(f"PD_VERSION_DATE={resolved_date}")
    print(f"PD_VERSION_COUNTER={counter:02d}")
    print(
        f"{args.package}: highest published versionCode is {highest}; "
        f"next for {resolved_date} is {code} (counter {counter:02d})",
        file=sys.stderr,
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
