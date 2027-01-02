#!/usr/bin/env python3
"""Verify privacy disclosures match live Android capture and collection code.

Reads the live Android capability sources (MediaCaptureGuard, CallLogCollector,
SmsLogCollector, AppGuardService.gatherText) and verifies that OnboardingScreen.kt,
README.md, PRIVACY.md, AndroidManifest.xml, and AppGuardService.kt KDoc do not
contain contradicted privacy promises and disclose active capabilities accurately.

Offline and deterministic: no network, database, or Gradle invocation required.
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parent.parent

MEDIA_GUARD_PATH = "android/app/src/main/java/com/jeffers/phonediary/media/MediaCaptureGuard.kt"
CALL_LOG_PATH = "android/app/src/main/java/com/jeffers/phonediary/comms/CallLogCollector.kt"
SMS_LOG_PATH = "android/app/src/main/java/com/jeffers/phonediary/comms/SmsLogCollector.kt"
APP_GUARD_PATH = "android/feature-guard/src/main/java/com/jeffers/phonediary/guard/AppGuardService.kt"
ONBOARDING_PATH = "android/app/src/main/java/com/jeffers/phonediary/screens/OnboardingScreen.kt"
MANIFEST_PATH = "android/app/src/main/AndroidManifest.xml"
README_PATH = "README.md"
PRIVACY_PATH = "PRIVACY.md"

REQUIRED_FILES = (
    MEDIA_GUARD_PATH,
    CALL_LOG_PATH,
    SMS_LOG_PATH,
    APP_GUARD_PATH,
    ONBOARDING_PATH,
    MANIFEST_PATH,
    README_PATH,
    PRIVACY_PATH,
)


@dataclass(frozen=True)
class Finding:
    rule: str
    path: str
    problem: str


@dataclass(frozen=True)
class Capabilities:
    media_capture: bool
    call_log_raw: bool
    sms_raw_and_body: bool
    unredacted_screen_text: bool


def read_tree(root: Path = ROOT) -> dict[str, str]:
    tree: dict[str, str] = {}
    for rel in REQUIRED_FILES:
        full = root / rel
        tree[rel] = full.read_text(encoding="utf-8") if full.is_file() else ""
    return tree


def _extract_gather_text_body(app_guard_source: str) -> str:
    match = re.search(
        r"private\s+fun\s+gatherText\s*\([^)]*\)\s*\{(?P<body>.*?)\n    \}",
        app_guard_source,
        flags=re.DOTALL,
    )
    return match.group("body") if match else ""


def _extract_kotlin_block(source: str, declaration_prefix: str) -> str:
    idx = source.find(declaration_prefix)
    if idx == -1:
        return ""
    tail = source[idx:]
    end = tail.find("\n\n")
    return tail if end == -1 else tail[:end]


def detect_capabilities(tree: dict[str, str]) -> Capabilities:
    media_src = tree.get(MEDIA_GUARD_PATH, "")
    manifest_src = tree.get(MANIFEST_PATH, "")
    call_src = tree.get(CALL_LOG_PATH, "")
    sms_src = tree.get(SMS_LOG_PATH, "")
    guard_src = tree.get(APP_GUARD_PATH, "")

    media_kinds_present = all(
        token in media_src for token in ("PHOTO", "SCREENSHOT", "AUDIO", "VIDEO", "MAX_CAPTURE_MILLIS")
    )
    media_perms_present = any(
        perm in manifest_src
        for perm in (
            "android.permission.CAMERA",
            "android.permission.RECORD_AUDIO",
            "android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION",
        )
    )
    media_capture = media_kinds_present or media_perms_present

    call_log_raw = 'put("number",' in call_src and 'put("cached_name",' in call_src
    sms_raw_and_body = 'put("address",' in sms_src and 'put("text", body)' in sms_src

    gather_body = _extract_gather_text_body(guard_src)
    unredacted_screen_text = (
        bool(gather_body)
        and "node.text" in gather_body
        and "isPassword" not in gather_body
    )

    return Capabilities(
        media_capture=media_capture,
        call_log_raw=call_log_raw,
        sms_raw_and_body=sms_raw_and_body,
        unredacted_screen_text=unredacted_screen_text,
    )


def _check_banned(
    findings: list[Finding],
    rule: str,
    path: str,
    text: str,
    patterns: list[tuple[str, str]],
) -> None:
    for pattern, reason in patterns:
        if re.search(pattern, text, flags=re.IGNORECASE | re.DOTALL):
            findings.append(Finding(rule=rule, path=path, problem=reason))


def check_tree(tree: dict[str, str]) -> list[Finding]:
    findings: list[Finding] = []
    for rel in REQUIRED_FILES:
        if not tree.get(rel, "").strip():
            findings.append(Finding(rule="P0", path=rel, problem="required file is missing or empty"))
    if findings:
        return findings

    caps = detect_capabilities(tree)
    onboarding = tree[ONBOARDING_PATH]
    readme = tree[README_PATH]
    privacy = tree[PRIVACY_PATH]
    manifest = tree[MANIFEST_PATH]
    app_guard = tree[APP_GUARD_PATH]

    guarantee = _extract_kotlin_block(onboarding, "private const val PRIVACY_GUARANTEE")
    disclosure = _extract_kotlin_block(onboarding, "private val DISCLOSURE")

    if caps.media_capture:
        _check_banned(
            findings,
            "P1",
            ONBOARDING_PATH,
            onboarding,
            [
                (r"cannot\s+record\s+audio", "claims app cannot record audio while MediaCaptureGuard supports AUDIO"),
                (r"cannot\s+record\s+video", "claims app cannot record video while MediaCaptureGuard supports VIDEO"),
                (
                    r"cannot\s+take\s+screenshots",
                    "claims app cannot take screenshots while MediaCaptureGuard supports SCREENSHOT",
                ),
                (r"never\s+records\s+audio\s+or\s+video", "claims app never records audio or video"),
            ],
        )
        for token, label in (
            ("30 seconds", "30-second capture limit"),
            ("accept", "child acceptance requirement"),
            ("visible system indicators", "visible system indicators"),
        ):
            if token not in guarantee.lower():
                findings.append(
                    Finding(
                        rule="P1",
                        path=ONBOARDING_PATH,
                        problem=f"PRIVACY_GUARANTEE does not disclose {label} (missing {token!r})",
                    )
                )

        media_doc_bans = [
            (r"never\s+records\s+audio\s+or\s+video", "claims app never records audio or video"),
            (r"cannot\s+record\s+audio", "claims app cannot record audio"),
            (r"cannot\s+record\s+video", "claims app cannot record video"),
            (r"cannot\s+take\s+screenshots", "claims app cannot take screenshots"),
        ]
        _check_banned(findings, "P2", README_PATH, readme, media_doc_bans)
        _check_banned(findings, "P2", PRIVACY_PATH, privacy, media_doc_bans)

    if caps.call_log_raw:
        _check_banned(
            findings,
            "P3",
            PRIVACY_PATH,
            privacy,
            [
                (r"no\s+raw\s+phone\s+number", "claims no raw phone number is written while CallLogCollector stores number"),
                (
                    r"no\s+contact\s+name\s+is\s+written",
                    "claims no contact name is written while CallLogCollector stores cached_name",
                ),
                (r"never\s+raw\s+peers", "claims raw peers are never written while CallLogCollector stores number"),
                (
                    r"metadata\s+only[^|\n]*family-salted\s+hash",
                    "claims calls/messages are metadata-only with family-salted hashes",
                ),
            ],
        )
        _check_banned(
            findings,
            "P3",
            MANIFEST_PATH,
            manifest,
            [
                (
                    r"raw\s+peer\s+values\s+are\s+never\s+read",
                    "manifest comment claims raw peer values are never read",
                ),
                (
                    r"Metadata-only\s+communication\s+collection",
                    "manifest comment claims communication collection is metadata-only",
                ),
            ],
        )
        if "call logs" not in disclosure.lower() or "phone numbers" not in disclosure.lower():
            findings.append(
                Finding(
                    rule="P3",
                    path=ONBOARDING_PATH,
                    problem="DISCLOSURE does not disclose call logs and phone numbers",
                )
            )

    if caps.sms_raw_and_body:
        _check_banned(
            findings,
            "P4",
            PRIVACY_PATH,
            privacy,
            [
                (r"no\s+message\s+body", "claims no message body is written while SmsLogCollector stores text"),
                (r"never\s+bodies", "claims SMS bodies are never read while SmsLogCollector stores text"),
                (
                    r"the\s+content\s+of\s+messages,\s+emails,\s+or\s+calls",
                    "claims message content is never recorded while SmsLogCollector stores consented text",
                ),
            ],
        )
        _check_banned(
            findings,
            "P4",
            MANIFEST_PATH,
            manifest,
            [
                (
                    r"Bodies,\s+audio\s+and\s+raw\s+peer\s+values\s+are\s+never\s+read",
                    "manifest comment claims SMS bodies are never read",
                ),
            ],
        )
        if "sms" not in disclosure.lower() or "message bodies" not in disclosure.lower():
            findings.append(
                Finding(
                    rule="P4",
                    path=ONBOARDING_PATH,
                    problem="DISCLOSURE does not disclose SMS collection and consented message bodies",
                )
            )

    if caps.unredacted_screen_text:
        _check_banned(
            findings,
            "P5",
            README_PATH,
            readme,
            [
                (
                    r"never\s+reads\s+password\s+fields",
                    "claims app never reads password fields while AppGuardService.gatherText lacks isPassword check",
                ),
            ],
        )
        _check_banned(
            findings,
            "P5",
            PRIVACY_PATH,
            privacy,
            [
                (
                    r"Keystrokes\s+typed\s+into\s+password\s+fields\.\s+Screen\s+text\s+skips\s+them",
                    "claims screen text skips password fields while gatherText lacks isPassword check",
                ),
            ],
        )
        _check_banned(
            findings,
            "P5",
            APP_GUARD_PATH,
            app_guard,
            [
                (
                    r"skip\s+blocked\s+\*?\s*apps\s+and\s+password\s+fields",
                    "KDoc claims password fields are skipped while gatherText lacks isPassword check",
                ),
                (
                    r"password\s+fields\s+are\s+skipped",
                    "KDoc claims password fields are skipped while gatherText lacks isPassword check",
                ),
            ],
        )

    return findings


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Check privacy disclosures against live Android capture code.")
    parser.add_argument("--root", type=Path, default=ROOT, help="Repository root directory")
    args = parser.parse_args(argv)

    tree = read_tree(args.root)
    findings = check_tree(tree)
    if not findings:
        print(f"PRIVACY CLAIMS: PASS — {len(REQUIRED_FILES)} files aligned with live capture capabilities")
        return 0

    print(f"PRIVACY CLAIMS: FAIL — {len(findings)} finding(s)", file=sys.stderr)
    for finding in findings:
        print(f"  {finding.rule}  {finding.path}: {finding.problem}", file=sys.stderr)
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
