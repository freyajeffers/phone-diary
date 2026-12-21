#!/usr/bin/env python3
"""Prove the release APK is reproducible: build it twice, compare the bytes.

§20.3 of the specification says a third party must be able to rebuild the APK that
was published and get the same file. That claim is only worth what a gate proves,
so this script copies the tracked tree into two independent directories, builds
``:app:assembleRelease`` in each with the same pinned inputs, and compares the two
APKs.

**The signed APKs are not expected to be byte-identical.** apksigner signs APK
Signature Scheme v2/v3 with RSASSA-PSS, whose salt is random, so two signatures over
the same content differ by design. The claim a published APK can actually carry is the
*unsigned* APK's SHA-256: that is what a third party reproduces from source, and the
signature is then checked with apksigcopier, which copies the published signature block
onto the rebuild and expects a match. This script therefore compares the APKs with the
signing block removed (the unsigned APK), and reports the signed digests alongside so a
release record can carry both.

Why two directories instead of two builds in place:

* the release build writes to ``app/build``, and Gradle's build cache is enabled in
  this repository (``org.gradle.caching=true``) — a second build in the same tree
  could reuse the first one's outputs and compare a file with itself;
* a copy of the *tracked* tree is what a third party gets from ``git clone``, so the
  gate exercises that tree rather than a developer's build directory;
* outputs land outside ``~/Projects``, so ``fdroid-watcher`` cannot publish a
  throwaway-key artifact.

The key is generated per run. Reproducibility is a property of the bytes, not of
the key: both builds are signed with the same throwaway RSA key, so a difference
between the two APKs is a difference the build produced. The signing key is
deliberately not the release key — nothing this gate builds may be published.

Usage:

    python3 tools/reproducible_build.py                 # build twice, compare
    python3 tools/reproducible_build.py --keep          # keep the work directory
    python3 tools/reproducible_build.py --compare a.apk b.apk
    python3 tools/reproducible_build.py --print-plan     # show the build command

Exit codes: 0 reproducible, 1 not reproducible, 2 precondition failure.
"""

from __future__ import annotations

import argparse
import hashlib
import io
import json
import os
import platform
import re
import shutil
import struct
import subprocess
import sys
import tarfile
import tempfile
import time
import zipfile
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

# The release configuration requires a valid policy pin, HTTPS portal URL, and a
# non-empty HTTPS backend even for this unsigned-evidence build (R10-NET-01 made an
# empty backend a hard refusal). These public-only fixtures keep both trees
# byte-identical without introducing a signing secret or a real deployment into the
# reproducibility gate.
REPRO_POLICY_PIN = (
    "evidence-policy:LS0tLS1CRUdJTiBQVUJMSUMgS0VZLS0tLS0KTUNvd0JRWURLMlZ3QXlFQTc2VysyaE9vUE5reWtOUnVEVTRIdURnLytBZHNqWWpvV0RxYXUxZGl5NDg9Ci0tLS0tRU5EIFBVQkxJQyBLRVktLS0tLQo="
)
REPRO_PORTAL_URL = "https://portal.example.invalid"

PACKAGE = "com.jeffers.phonediary"
# The exact diffoscope CI installs (R12-SC-01). CI fetches these two all-architecture
# packages by their recorded SHA-256, so the tool that explains a reproducibility
# difference is the same program on every run instead of whatever the runner image's apt
# index resolves that day (ubuntu-24.04 served 249, then 259). `require` refuses any other
# version: a pin nobody checks is a comment. tools/install_diffoscope.py installs exactly
# these archives after checking the digests.
DIFFOSCOPE_VERSION = "259"
DIFFOSCOPE_PACKAGES: dict[str, str] = {
    "diffoscope": "7b6ac611d36568a3028d4b5d8a6490a644fe36b0150d804a10bd3df0ac5c008f",
    "diffoscope-minimal": "5f2ea88bd74eca80733534cb89c93749f6836ecb7d800b8add30a9304b1c6c59",
}
# A synthetic code no release allocator can hand out (they are YYYYMMDDNN), pinned so
# the two builds share every input. The APK's own versionCode is irrelevant to
# reproducibility; leaving it to the counter would make the two builds differ by
# construction.
DEFAULT_VERSION_CODE = "2000000001"
# Fixed signing identity for the gate. PKCS#12 with a known password, generated per
# run; RSA because PKCS#1 v1.5 signatures are deterministic, so a signature difference
# is a build difference rather than signing randomness.
KEY_ALIAS = "phonediary"
KEY_PASSWORD = "phone-diary-reproducible-test-only"
# Some tools honour these, AGP does not today. Pinning them documents the intent and
# costs nothing: if AGP starts reading SOURCE_DATE_EPOCH, this gate is already stable.
SOURCE_DATE_EPOCH = "1700000000"
BUILD_TIMEOUT_SECONDS = 3600
# Entries bearing a signature or container bookkeeping rather than built content.
CONTAINER_PREFIXES = ("META-INF/",)


class GateError(RuntimeError):
    """A precondition failed: the gate could not run, which is not a verdict."""


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def run(
    command: list[str],
    *,
    cwd: Path | None = None,
    env: dict[str, str] | None = None,
    timeout: int | None = None,
    check: bool = True,
) -> subprocess.CompletedProcess[str]:
    result = subprocess.run(
        command,
        cwd=str(cwd) if cwd else None,
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        timeout=timeout,
    )
    if check and result.returncode != 0:
        raise GateError(
            f"command failed ({result.returncode}): {' '.join(command)}\n"
            f"{result.stdout[-2000:]}{result.stderr[-2000:]}"
        )
    return result


def android_tool(name: str, android_home: Path) -> Path:
    """Resolve a build-tools binary the way build-release.sh does: newest wins."""
    candidates = sorted(
        (path for path in android_home.glob(f"build-tools/*/{name}") if path.is_file()),
        key=lambda path: path.parent.name,
    )
    if not candidates:
        raise GateError(f"{name} not found under {android_home}/build-tools")
    return candidates[-1]


def repo_root() -> Path:
    return Path(__file__).resolve().parent.parent


# --------------------------------------------------------------------------- tree


def tracked_files(source: Path) -> list[str]:
    result = run(["git", "-C", str(source), "ls-files", "-z"])
    return [name for name in result.stdout.split("\0") if name]


def export_tracked_tree(source: Path, destination: Path) -> int:
    """Copy the tracked working tree — uncommitted edits included — into a new tree.

    ``git archive`` would export HEAD, which is not what a pre-commit gate has to
    test. Tracking the file list instead means a new but unstaged file is not in the
    build (neither would it be in a clone), while an edited existing file is.
    """
    names = tracked_files(source)
    if not names:
        raise GateError(f"no tracked files under {source}")
    destination.mkdir(parents=True, exist_ok=True)
    listing = "\0".join(names).encode("utf-8") + b"\0"
    archive = destination / ".tree.tar"
    try:
        with archive.open("wb") as out:
            producer = subprocess.run(
                ["tar", "-C", str(source), "--null", "--files-from", "-", "-cf", "-"],
                input=listing,
                stdout=out,
                stderr=subprocess.PIPE,
            )
        if producer.returncode != 0:
            raise GateError(producer.stderr.decode("utf-8", "replace")[-2000:])
        run(["tar", "-xf", str(archive)], cwd=destination)
    finally:
        archive.unlink(missing_ok=True)
    count = sum(1 for path in destination.rglob("*") if path.is_file())
    if count < len(names):
        raise GateError(f"exported {count} files, expected at least {len(names)}")
    return count


# -------------------------------------------------------------------------- build


def make_test_keystore(path: Path, keytool: str) -> None:
    path.unlink(missing_ok=True)
    run(
        [
            keytool, "-genkeypair",
            "-keystore", str(path),
            "-storetype", "PKCS12",
            "-alias", KEY_ALIAS,
            "-keyalg", "RSA",
            "-keysize", "3072",
            "-validity", "10000",
            "-storepass", KEY_PASSWORD,
            "-keypass", KEY_PASSWORD,
            "-dname", "CN=Phone Diary reproducibility gate, O=test, C=US",
        ]
    )
    os.chmod(path, 0o600)


def build_environment(keystore: Path, java_home: Path, gradle_home: Path) -> dict[str, str]:
    env = dict(os.environ)
    env.update(
        {
            "JAVA_HOME": str(java_home),
            "PATH": f"{java_home / 'bin'}{os.pathsep}{env.get('PATH', '')}",
            "TZ": "UTC",
            "LC_ALL": "C",
            "SOURCE_DATE_EPOCH": SOURCE_DATE_EPOCH,
            "PD_RELEASE_KEYSTORE": str(keystore),
            "PD_RELEASE_KEYSTORE_PASSWORD": KEY_PASSWORD,
            "PD_RELEASE_KEY_ALIAS": KEY_ALIAS,
            "GRADLE_USER_HOME": str(gradle_home),
        }
    )
    # A debug-key build must never inherit the release signing switch.
    env.pop("PD_SIGN_DEBUG_WITH_RELEASE", None)
    return env


FIXTURE_BACKEND_URL = "https://backend.example.invalid"
FIXTURE_ANON_KEY = "fixture-anon-key"


def gradle_arguments(version_code: str, state_file: Path) -> list[str]:
    return [
        "--no-daemon",
        "--no-build-cache",
        "--no-configuration-cache",
        "--console=plain",
        ":app:assembleRelease",
        f"-PpdVersionCode={version_code}",
        # Explicit versionCode makes the counter unused, but keep the gate's hands off
        # the host's published-code bookkeeping in case that ever changes.
        f"-PpdBuildStateFile={state_file}",
        f"-PpdPinnedSigningKeys={REPRO_POLICY_PIN}",
        f"-PpdPortalUrl={REPRO_PORTAL_URL}",
        # The release configuration refuses an empty backend URL or anon key, so the
        # gate supplies its own public-only fixtures. Reading them from the environment
        # made the gate depend on whoever ran it: CI has no such variable and failed at
        # configuration time, while a developer machine with a release.env quietly built
        # against a real backend. Both trees get the same values, so reproducibility is
        # unaffected.
        f"-PpdSupabaseUrl={FIXTURE_BACKEND_URL}",
        f"-PpdAnonKey={FIXTURE_ANON_KEY}",
    ]


def build_once(
    tree: Path,
    *,
    keystore: Path,
    java_home: Path,
    gradle_home: Path,
    version_code: str,
    destination: Path,
) -> dict[str, Any]:
    android = tree / "android"
    if not (android / "gradlew").is_file():
        raise GateError(f"{android} has no gradlew")
    state_file = tree / ".repro-version-code.properties"
    started = time.time()
    result = run(
        ["./gradlew", *gradle_arguments(version_code, state_file)],
        cwd=android,
        env=build_environment(keystore, java_home, gradle_home),
        timeout=BUILD_TIMEOUT_SECONDS,
        check=False,
    )
    elapsed = round(time.time() - started, 1)
    if result.returncode != 0:
        tail = (result.stdout[-4000:] + result.stderr[-4000:]).strip()
        raise GateError(f"release build failed in {tree} after {elapsed}s\n{tail}")
    outputs = android / "app/build/outputs/apk/release"
    apks = sorted(outputs.glob("*.apk"))
    if len(apks) != 1:
        raise GateError(f"expected one release APK under {outputs}, found {len(apks)}")
    # Move it out of the watched build directory at once, then drop the rest: a
    # throwaway-key APK must not sit where fdroid-watcher looks.
    shutil.move(str(apks[0]), destination)
    shutil.rmtree(outputs, ignore_errors=True)
    unsigned = unsigned_apk(destination)
    return {
        "path": destination,
        "elapsed_seconds": elapsed,
        "sha256": sha256_file(destination),
        "unsigned_sha256": hashlib.sha256(unsigned).hexdigest(),
        "unsigned_size": len(unsigned),
        "size": destination.stat().st_size,
    }


# ---------------------------------------------------------------------- compare


@dataclass
class Entry:
    name: str
    crc: int
    size: int
    sha256: str


SIGNING_BLOCK_MAGIC = b"APK Sig Block 42"


def signing_block_bounds(data: bytes) -> tuple[int, int] | None:
    """Locate the APK Signing Block: (start, central-directory offset), or None."""
    eocd = data.rfind(b"PK\x05\x06")
    if eocd < 0:
        return None
    cd_offset = struct.unpack_from("<I", data, eocd + 16)[0]
    if cd_offset == 0xFFFFFFFF or cd_offset < 24 or cd_offset > len(data):
        return None
    if data[cd_offset - 16:cd_offset] != SIGNING_BLOCK_MAGIC:
        return None
    size = struct.unpack_from("<Q", data, cd_offset - 24)[0]
    start = cd_offset - (size + 8)
    if start < 0 or start >= cd_offset:
        return None
    return start, cd_offset


def strip_signing_block(data: bytes) -> bytes:
    """The unsigned APK: the APK with the signing block removed.

    This is the artifact a third party reproduces. Removing the block shifts the
    central directory, so the EOCD's central-directory offset is rewritten to match —
    the result is a valid, zipaligned, unsigned APK.
    """
    bounds = signing_block_bounds(data)
    if bounds is None:
        return data
    start, cd_offset = bounds
    eocd = data.rfind(b"PK\x05\x06")
    suffix = data[cd_offset:]
    eocd_in_suffix = eocd - cd_offset
    payload = bytearray(data[:start] + suffix)
    struct.pack_into("<I", payload, start + eocd_in_suffix + 16, start)
    return bytes(payload)


def unsigned_apk(path: Path) -> bytes:
    return strip_signing_block(path.read_bytes())


def apk_entries_bytes(payload: bytes) -> dict[str, Entry] | None:
    """Built content, keyed by entry name. ``None`` when the payload is not a ZIP."""
    if not payload.startswith(b"PK"):
        return None
    entries: dict[str, Entry] = {}
    with zipfile.ZipFile(io.BytesIO(payload)) as archive:
        for info in archive.infolist():
            if info.is_dir() or info.filename.startswith(CONTAINER_PREFIXES):
                continue
            digest = hashlib.sha256()
            with archive.open(info) as handle:
                for chunk in iter(lambda: handle.read(1024 * 1024), b""):
                    digest.update(chunk)
            entries[info.filename] = Entry(
                name=info.filename,
                crc=info.CRC,
                size=info.file_size,
                sha256=digest.hexdigest(),
            )
    return entries


@dataclass
class Comparison:
    unsigned_identical: bool
    signed_identical: bool
    a_unsigned_sha256: str
    b_unsigned_sha256: str
    a_signed_sha256: str
    b_signed_sha256: str
    a_size: int
    b_size: int
    a_unsigned_size: int
    b_unsigned_size: int
    changed: list[tuple[Entry, Entry]] = field(default_factory=list)
    only_in_a: list[str] = field(default_factory=list)
    only_in_b: list[str] = field(default_factory=list)
    notes: list[str] = field(default_factory=list)
    unsigned_a: Path | None = None
    unsigned_b: Path | None = None

    @property
    def reproducible(self) -> bool:
        return self.unsigned_identical


def compare_artifacts(a: Path, b: Path, scratch: Path | None = None) -> Comparison:
    a_bytes, b_bytes = a.read_bytes(), b.read_bytes()
    unsigned_a, unsigned_b = strip_signing_block(a_bytes), strip_signing_block(b_bytes)
    comparison = Comparison(
        unsigned_identical=unsigned_a == unsigned_b,
        signed_identical=a_bytes == b_bytes,
        a_unsigned_sha256=hashlib.sha256(unsigned_a).hexdigest(),
        b_unsigned_sha256=hashlib.sha256(unsigned_b).hexdigest(),
        a_signed_sha256=hashlib.sha256(a_bytes).hexdigest(),
        b_signed_sha256=hashlib.sha256(b_bytes).hexdigest(),
        a_size=len(a_bytes),
        b_size=len(b_bytes),
        a_unsigned_size=len(unsigned_a),
        b_unsigned_size=len(unsigned_b),
    )
    a_entries, b_entries = apk_entries_bytes(unsigned_a), apk_entries_bytes(unsigned_b)
    if a_entries is None or b_entries is None:
        comparison.notes.append("not ZIP archives; compared as opaque bytes")
        return comparison

    for name in sorted(set(a_entries) | set(b_entries)):
        left, right = a_entries.get(name), b_entries.get(name)
        if left is None:
            comparison.only_in_b.append(name)
        elif right is None:
            comparison.only_in_a.append(name)
        elif left.sha256 != right.sha256 or left.size != right.size or left.crc != right.crc:
            comparison.changed.append((left, right))
    if comparison.unsigned_identical:
        comparison.notes.append(
            f"{len(a_entries)} built entries, identical unsigned APKs "
            f"({comparison.a_unsigned_size} bytes)"
        )
        if comparison.signed_identical:
            comparison.notes.append("the signed APKs are byte-identical as well")
        else:
            comparison.notes.append(
                "the signed APKs differ in the signing block only: APK Signature Scheme "
                "v2 uses RSASSA-PSS, whose salt is random, so the signature is not "
                "reproducible and the published unsigned digest is the claim"
            )
    elif scratch is not None:
        scratch.mkdir(parents=True, exist_ok=True)
        comparison.unsigned_a = scratch / f"{a.stem}-unsigned.apk"
        comparison.unsigned_b = scratch / f"{b.stem}-unsigned.apk"
        comparison.unsigned_a.write_bytes(unsigned_a)
        comparison.unsigned_b.write_bytes(unsigned_b)
    return comparison


def diffoscope_command(mode: str) -> list[str] | None:
    """How to run diffoscope, or ``None`` when it is not installed and not required.

    ``require`` is resolved before the builds, not when a difference is found: a
    requirement that is only evaluated on the failing path proves nothing on a green
    run, and a missing tool should fail in seconds rather than after two release builds.
    """
    if mode == "off":
        return None
    if shutil.which("diffoscope"):
        return ["diffoscope"]
    if mode == "require":
        raise GateError(
            "diffoscope is required but not on PATH; install it from the distribution "
            "(sudo apt-get install -y --no-install-recommends diffoscope) or pass "
            "--diffoscope auto"
        )
    # `auto` uses a tool that is already installed and never fetches one. The old fallback
    # was `uv tool run --from diffoscope`, which downloads whatever is newest at that
    # moment: a reproducibility gate explained by an unpinned program is a gate whose
    # explanation cannot be reproduced (R12-SC-01).
    return None


def diffoscope_version(command: list[str] | None) -> str | None:
    if command is None:
        return None
    output = run([*command, "--version"], check=False).stdout.strip().splitlines()
    return output[0].strip() if output else None


def diffoscope_version_number(version: str | None) -> str | None:
    """The bare version from ``diffoscope --version`` ("diffoscope 259" -> "259")."""
    if not version:
        return None
    match = re.search(r"(\d+(?:\.\d+)*)", version)
    return match.group(1) if match else None


def check_diffoscope_pin(version: str | None) -> None:
    """Refuse a diffoscope that is not the pinned one (R12-SC-01).

    Only a required run is checked: ``auto`` may legitimately find nothing, and the whole
    point of ``require`` is that the tool is a precondition rather than an explanation
    that may or may not exist.
    """
    found = diffoscope_version_number(version)
    if found != DIFFOSCOPE_VERSION:
        raise GateError(
            f"diffoscope is {found or 'not installed'}, but CI pins "
            f"{DIFFOSCOPE_VERSION}: the tool that explains a difference must be the "
            "same program on every run (install the pinned package with "
            "tools/install_diffoscope.py, or update DIFFOSCOPE_VERSION and "
            "DIFFOSCOPE_PACKAGES together)"
        )


def diffoscope_excerpt(
    a: Path, b: Path, report: Path, command: list[str] | None
) -> dict[str, Any]:
    """Run diffoscope if it can run, and keep a bounded report."""
    if command is None:
        return {"command": None, "note": "diffoscope not installed; entry diff is the comparison"}
    version = diffoscope_version(command)
    result = run(
        [*command, "--text", str(report), "--max-report-size", "4000000", str(a), str(b)],
        check=False,
        timeout=900,
    )
    excerpt: list[str] = []
    if report.exists():
        with report.open("r", encoding="utf-8", errors="replace") as handle:
            for line in handle:
                if re.match(r"^[+-] |^@@|^--- |^\+\+\+ |^ │ ", line):
                    excerpt.append(line.rstrip())
                if len(excerpt) >= 120:
                    excerpt.append("… (report truncated)")
                    break
    return {
        "command": " ".join(command),
        "version": version,
        "exit_code": result.returncode,
        "report": str(report) if report.exists() else None,
        "excerpt": excerpt,
    }


# --------------------------------------------------------------------------- gate


def resolve_java_home(explicit: str | None) -> Path:
    """A JDK 17 for this machine's architecture — not an emulated one.

    This host has both an aarch64 JDK 17 and an x86-64 JDK 17 installed (the latter
    runs only through binfmt emulation, which is slow and changes what is being
    measured), and the interactive profile exports JDK 25, which Gradle refuses to run
    the Android plugin on. So: an explicit ``--java-home`` is taken as given, then the
    native 17 is discovered, then an emulated 17, then a JAVA_HOME that really is 17.
    """
    if explicit:
        candidate = Path(explicit)
        if (candidate / "bin" / "keytool").is_file():
            return candidate
        raise GateError(f"--java-home {explicit} has no bin/keytool")
    native_suffix = {"aarch64": "arm64", "x86_64": "amd64"}.get(platform.machine())
    installed = [path for path in sorted(Path("/usr/lib/jvm").glob("java-17*"))
                 if (path / "bin" / "keytool").is_file()]
    ordered = [path for path in installed if native_suffix and path.name.endswith(native_suffix)]
    ordered += [path for path in installed if path not in ordered]
    ambient = os.environ.get("JAVA_HOME")
    if ambient:
        ordered.append(Path(ambient))
    for candidate in ordered:
        if not (candidate / "bin" / "keytool").is_file():
            continue
        if candidate in installed or _is_jdk_17(candidate):
            return candidate
    raise GateError(
        "JDK 17 not found; set --java-home (or JAVA_HOME) to an OpenJDK 17 — "
        "AGP cannot run on JDK 25"
    )


def _is_jdk_17(home: Path) -> bool:
    release = home / "release"
    if not release.is_file():
        return False
    return bool(re.search(r'JAVA_VERSION="17', release.read_text(encoding="utf-8", errors="replace")))


def keystore_signer_sha256(keytool: Path, keystore: Path) -> str:
    output = run(
        [str(keytool), "-list", "-v", "-keystore", str(keystore), "-storepass", KEY_PASSWORD]
    ).stdout
    match = re.search(r"SHA256:\s*([0-9A-Fa-f:]+)", output)
    return match.group(1).replace(":", "").lower() if match else ""


def resolve_android_home(explicit: str | None) -> Path:
    for candidate in (explicit, os.environ.get("ANDROID_HOME"), os.environ.get("ANDROID_SDK_ROOT"),
                      str(Path.home() / "Android" / "Sdk")):
        if candidate and Path(candidate).is_dir():
            return Path(candidate)
    raise GateError("Android SDK not found; set ANDROID_HOME")


def build_twice(args: argparse.Namespace) -> int:
    source = Path(args.source).resolve()
    if not (source / ".git").exists():
        raise GateError(f"{source} is not a git work tree")
    java_home = resolve_java_home(args.java_home)
    android_home = resolve_android_home(args.android_home)
    aapt2 = android_tool("aapt2", android_home)
    apksigner = android_tool("apksigner", android_home)
    keytool = java_home / "bin" / "keytool"

    work = Path(args.work).resolve() if args.work else Path(
        tempfile.mkdtemp(prefix="pd-repro-", dir=os.environ.get("TMPDIR") or None)
    )
    work.mkdir(parents=True, exist_ok=True)
    gradle_home = Path(args.gradle_home).resolve() if args.gradle_home else Path.home() / ".gradle"
    print(f"source:    {source}")
    print(f"work:      {work}")
    print(f"java:      {java_home}")
    print(f"sdk:       {android_home}")
    print(f"version:   {args.version_code} (pinned, synthetic)")

    required_diffoscope = (
        diffoscope_command(args.diffoscope) if args.diffoscope == "require" else None
    )
    diffoscope_version_record = diffoscope_version(required_diffoscope)
    if required_diffoscope is not None:
        check_diffoscope_pin(diffoscope_version_record)
        print(f"diffoscope: {diffoscope_version_record or 'installed'} (pinned {DIFFOSCOPE_VERSION})")

    keystore = work / "repro-test.p12"
    make_test_keystore(keystore, str(keytool))
    expected_signer = keystore_signer_sha256(keytool, keystore)

    results: dict[str, dict[str, Any]] = {}
    for label in ("a", "b"):
        tree = work / f"tree-{label}"
        if tree.exists():
            shutil.rmtree(tree)
        count = export_tracked_tree(source, tree)
        print(f"[{label}] exported {count} tracked files, building…")
        result = build_once(
            tree,
            keystore=keystore,
            java_home=java_home,
            gradle_home=gradle_home,
            version_code=args.version_code,
            destination=work / f"{label}.apk",
        )
        result["files"] = count
        result["signer"] = signer_sha256(apksigner, Path(result["path"]))
        result["identity"] = badging(aapt2, Path(result["path"]))
        results[label] = result
        print(
            f"[{label}] {result['size']} bytes sha256={result['sha256'][:16]}… "
            f"versionCode={result['identity'].get('versionCode')} in {result['elapsed_seconds']}s"
        )
        if result["signer"] != expected_signer:
            raise GateError(
                f"[{label}] APK is not signed by the gate's own key "
                f"({result['signer'][:16]}… != {expected_signer[:16]}…)"
            )

    a, b = Path(results["a"]["path"]), Path(results["b"]["path"])
    comparison = compare_artifacts(a, b, work / "unsigned")
    diffoscope = None
    if not comparison.unsigned_identical:
        command = required_diffoscope or diffoscope_command(args.diffoscope)
        diffoscope = diffoscope_excerpt(
            comparison.unsigned_a or a, comparison.unsigned_b or b,
            work / "diffoscope.txt", command,
        )
    print(render_report(results, comparison, diffoscope))

    record = {
        "reproducible": comparison.reproducible,
        "package": PACKAGE,
        "version_code": args.version_code,
        "source": str(source),
        "source_commit": run(["git", "-C", str(source), "rev-parse", "HEAD"], check=False)
        .stdout.strip(),
        "source_dirty": bool(
            run(["git", "-C", str(source), "status", "--porcelain", "--untracked-files=no"],
                check=False).stdout.strip()
        ),
        "a": {key: value for key, value in results["a"].items() if key != "path"},
        "b": {key: value for key, value in results["b"].items() if key != "path"},
        "unsigned_identical": comparison.unsigned_identical,
        "signed_identical": comparison.signed_identical,
        "unsigned_sha256": comparison.a_unsigned_sha256,
        "changed_entries": [entry.name for entry, _ in comparison.changed],
        "only_in_a": comparison.only_in_a,
        "only_in_b": comparison.only_in_b,
        "notes": comparison.notes,
        "diffoscope": diffoscope,
        "diffoscope_version": diffoscope_version_record,
        "checked_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
    }
    if args.json:
        Path(args.json).write_text(json.dumps(record, indent=2) + "\n", encoding="utf-8")
        print(f"record:    {args.json}")
    if args.keep:
        print(f"kept:      {work}")
    else:
        shutil.rmtree(work, ignore_errors=True)
    return 0 if comparison.reproducible else 1


def signer_sha256(apksigner: Path, apk: Path) -> str:
    output = run([str(apksigner), "verify", "--print-certs", str(apk)]).stdout
    match = re.search(r"SHA-256 digest:\s*([0-9a-fA-F:]+)", output)
    return match.group(1).replace(":", "").lower() if match else ""


def badging(aapt2: Path, apk: Path) -> dict[str, str]:
    output = run([str(aapt2), "dump", "badging", str(apk)]).stdout
    identity: dict[str, str] = {}
    match = re.search(r"^package: name='([^']*)' versionCode='([^']*)' versionName='([^']*)'",
                      output, re.MULTILINE)
    if match:
        identity = {"package": match.group(1), "versionCode": match.group(2),
                    "versionName": match.group(3)}
    identity["debuggable"] = "yes" if "application-debuggable" in output else "no"
    return identity


def render_report(
    results: dict[str, dict[str, Any]],
    comparison: Comparison,
    diffoscope: dict[str, Any] | None,
) -> str:
    lines = ["", "reproducibility"]
    for label in ("a", "b"):
        result = results[label]
        identity = result.get("identity", {})
        lines.append(
            f"  {label}: unsigned={result['unsigned_sha256']}  {result['unsigned_size']} bytes  "
            f"signed={result['sha256'][:32]}…  versionCode={identity.get('versionCode')} "
            f"signer={result['signer'][:16]}…"
        )
    if comparison.unsigned_identical:
        lines.append("  VERDICT: REPRODUCIBLE — the two unsigned APKs are byte-identical")
        if comparison.signed_identical:
            lines.append("  the signed APKs are byte-identical too")
        else:
            lines.append(
                "  the signed APKs differ in the signing block only (APK Signature Scheme v2 "
                "uses RSASSA-PSS, whose salt is random) — publish the unsigned digest and "
                "verify with apksigcopier"
            )
        return "\n".join(lines)
    lines.append("  VERDICT: NOT REPRODUCIBLE — the two unsigned APKs differ")
    for left, right in comparison.changed:
        lines.append(f"  changed entry: {left.name} ({left.size} B -> {right.size} B)")
    for name in comparison.only_in_a:
        lines.append(f"  only in a: {name}")
    for name in comparison.only_in_b:
        lines.append(f"  only in b: {name}")
    if diffoscope:
        if diffoscope.get("command"):
            lines.append(f"  diffoscope: {diffoscope['command']} ({diffoscope.get('version')})")
        if diffoscope.get("note"):
            lines.append(f"  {diffoscope['note']}")
        for line in diffoscope.get("excerpt", [])[:60]:
            lines.append(f"    {line}")
        if diffoscope.get("report"):
            lines.append(f"  report: {diffoscope['report']}")
    return "\n".join(lines)


def compare_only(args: argparse.Namespace) -> int:
    a, b = Path(args.compare[0]), Path(args.compare[1])
    for path in (a, b):
        if not path.is_file():
            raise GateError(f"{path} does not exist")
    with tempfile.TemporaryDirectory(prefix="pd-repro-compare-") as scratch:
        comparison = compare_artifacts(a, b, Path(scratch))
        results = {
            label: {
                "sha256": comparison.a_signed_sha256 if label == "a" else comparison.b_signed_sha256,
                "unsigned_sha256": comparison.a_unsigned_sha256 if label == "a" else comparison.b_unsigned_sha256,
                "size": comparison.a_size if label == "a" else comparison.b_size,
                "unsigned_size": comparison.a_unsigned_size if label == "a" else comparison.b_unsigned_size,
                "signer": "",
            }
            for label in ("a", "b")
        }
        diffoscope = None
        if not comparison.unsigned_identical:
            command = diffoscope_command(args.diffoscope)
            diffoscope = diffoscope_excerpt(
                comparison.unsigned_a or a, comparison.unsigned_b or b,
                Path(scratch) / "diffoscope.txt", command,
            )
        print(render_report(results, comparison, diffoscope))
    if args.json:
        Path(args.json).write_text(
            json.dumps(
                {
                    "reproducible": comparison.reproducible,
                    "unsigned_identical": comparison.unsigned_identical,
                    "signed_identical": comparison.signed_identical,
                    "a_unsigned_sha256": comparison.a_unsigned_sha256,
                    "b_unsigned_sha256": comparison.b_unsigned_sha256,
                    "a_signed_sha256": comparison.a_signed_sha256,
                    "b_signed_sha256": comparison.b_signed_sha256,
                    "changed_entries": [entry.name for entry, _ in comparison.changed],
                    "only_in_a": comparison.only_in_a,
                    "only_in_b": comparison.only_in_b,
                    "notes": comparison.notes,
                },
                indent=2,
            )
            + "\n",
            encoding="utf-8",
        )
    return 0 if comparison.reproducible else 1


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--source", default=str(repo_root()), help="git work tree to build")
    parser.add_argument("--work", help="scratch directory (default: a new temp directory)")
    parser.add_argument("--keep", action="store_true", help="keep the work directory")
    parser.add_argument("--version-code", default=DEFAULT_VERSION_CODE)
    parser.add_argument("--java-home")
    parser.add_argument("--android-home")
    parser.add_argument("--gradle-home")
    parser.add_argument("--diffoscope", choices=("auto", "require", "off"), default="auto")
    parser.add_argument("--json", help="write a machine-readable record here")
    parser.add_argument("--compare", nargs=2, metavar=("A", "B"),
                        help="compare two artifacts instead of building")
    parser.add_argument("--print-plan", action="store_true",
                        help="print the build command the gate would run")
    args = parser.parse_args(argv)
    if args.print_plan:
        print(" ".join(["./gradlew", *gradle_arguments(args.version_code, Path("<work>/.version"))]))
        return 0
    try:
        if args.compare:
            return compare_only(args)
        return build_twice(args)
    except GateError as error:
        print(f"error: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
