#!/usr/bin/env python3
# Installed at ~/.local/bin/fdroid-watcher.py and run by fdroid-watcher.service.
# Source of truth is this file; copy it there, do not edit the installed copy in place.
"""
fdroid-watcher.py
Publishes verified release APKs into the signed F-Droid repository.

It watches one directory — the post-verification staging directory — and nothing else.

That is the whole design (R10-SC-02). It used to watch every `build/outputs/apk` tree under
the projects directory, which meant the watcher's input was whatever a build had last left
on disk: a debug build, an APK that failed the Device Owner manifest gate, an APK from a
worktree mid-edit. Every one of those is an artifact nobody verified, and publishing one
cannot be undone — F-Droid clients keep it, and a debug-signed build with the release
package name can never be updated in place.

So the input is a hand-off, not a directory scan:

  * `tools/build-release.sh` copies an APK into the staging directory only after it has
    proved the signer, the scheme, the manifest and the version order, and it puts a
    `<apk>.provenance.json` beside it saying what it proved.
  * This watcher re-derives every one of those facts from the bytes it is about to publish
    (hash, package, versionCode, signer, signature scheme) and refuses the artifact unless
    the derived values agree with the provenance file.
  * A package named in `FDROID_PINNED_SIGNERS` must be signed by exactly that certificate.
    With `FDROID_REQUIRE_SIGNER_PIN=1` an unpinned package is refused too, so a host that
    owns its release key can make the allowlist mandatory rather than advisory.

Publishing is an independent atomic copy (never a hardlink: the build tree is mutable) into
`<repo>/<package>_<versionCode>.apk`, then `fdroid update --create-metadata --clean`, so a
rebuilt APK with the same versionCode is re-scanned rather than quietly skipped.
"""

import fcntl
import hashlib
import json
import os
import re
import shutil
import subprocess
import tempfile
import threading
import sys
import time
import urllib.request
from pathlib import Path

FDROID_ROOT = Path(os.environ.get("FDROID_ROOT", "/home/freya/Projects/fdroid-repo-public")).resolve()
REPO_DIR = FDROID_ROOT / "repo"
STAGING_DIR = Path(
    os.environ.get("FDROID_STAGING_DIR", str(FDROID_ROOT / "staging"))
).resolve()
MIN_STABLE_SECONDS = 2
POLL_INTERVAL = 15
DEBOUNCE_SECONDS = 3
# Periodic polling of GitHub releases to ingest newly published signed APKs.
GITHUB_RELEASE_REPOS = [
    r.strip()
    for r in os.environ.get("FDROID_GITHUB_REPOS", "freyajeffers/phone-diary").split(",")
    if r.strip()
]
GITHUB_POLL_INTERVAL = int(os.environ.get("FDROID_GITHUB_POLL_INTERVAL", "60"))
GITHUB_INGEST_ENABLED = os.environ.get("FDROID_GITHUB_INGEST_ENABLED", "1").lower() in {
    "1",
    "true",
    "yes",
}
# A mirror sync uploads the whole repository the first time and only changed files
# afterwards; an hour is generous for a remote bucket and still bounds the loop.
MIRROR_TIMEOUT_SECONDS = 3600
PROVENANCE_SUFFIX = ".provenance.json"
SIGNATURE_SCHEME = "v3"
PRODUCTION_ENV = "production"
EVIDENCE_SCHEMA = "pd-release-evidence-v1"
EVIDENCE_SUFFIX = ".txt"
EVIDENCE_REQUIRED = frozenset(
    {
        "schema",
        "package",
        "versionName",
        "versionCode",
        "apkSha256",
        "signerSha256",
        "commit",
        "source",
        "reproducible",
        "runUrl",
        "builtAt",
    }
)
RELEASE_VERSION_NAME = re.compile(r"^[0-9]+\.[0-9]+\.[0-9]+$")
EVIDENCE_SHA256 = re.compile(r"^[0-9a-f]{64}$")
EVIDENCE_COMMIT = re.compile(r"^[0-9a-f]{40}$")
EVIDENCE_RUN_URL = re.compile(
    r"^https://github\.com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+/actions/runs/[0-9]+$"
)
EVIDENCE_BUILT_AT = re.compile(r"^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$")
# `apksigner verify --print-certs` labels the signer by scheme: `V2 Signer:`, `V3.0 Signer:`
# for a v2/v3-only APK, and `Signer #1:` for the v1 (JAR) shape it prints for multi-signer
# archives. Both are certificate digests; `public key SHA-256 digest` on the next line is a
# different value and is not matched.
SIGNER_DIGEST_LINE = re.compile(
    r"^(?:Signer #\d+|V\d+(?:\.\d+)? Signer(?: #\d+)?):? certificate SHA-256 digest:\s*"
    r"([0-9a-fA-F:]+)",
    re.MULTILINE,
)

_last_processed: dict[str, tuple[float, str]] = {}


def log(*a, **kw):
    print(time.strftime("%Y-%m-%d %H:%M:%S"), *a, file=sys.stdout, **kw)
    sys.stdout.flush()


class Refusal(Exception):
    """An artifact this watcher will not publish, with the reason in the message."""


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def run_cmd(cmd, cwd=None, timeout=300):
    log("RUN:", " ".join(cmd))
    p = subprocess.run(
        cmd,
        cwd=cwd,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        timeout=timeout,
    )
    if p.returncode != 0:
        log("CMD-ERR", p.returncode, p.stderr.strip())
    return p


def stable_file(path: Path, wait_seconds: float | None = None) -> bool:
    # Read the module setting at call time: the constant is patched in tests, and a default
    # argument would capture the import-time value instead.
    wait_seconds = MIN_STABLE_SECONDS if wait_seconds is None else wait_seconds
    last_size = -1
    stable_for = 0
    while True:
        try:
            size = path.stat().st_size
        except FileNotFoundError:
            return False
        if size > 0 and size == last_size:
            stable_for += 1
            if stable_for >= wait_seconds:
                return True
        else:
            stable_for = 0
            last_size = size
        time.sleep(1)


def pinned_signers() -> dict[str, str]:
    """`package=sha256hex` pairs from FDROID_PINNED_SIGNERS; a malformed entry is fatal.

    A pin that silently fails to parse is a pin that is not enforced, so the bad entry is
    an error rather than a skipped one. In production the map must also be the one the
    release allowlist names (`FDROID_SIGNING_ALLOWLIST`, tools/signing-allowlist.json):
    a host whose pin file drifted from the pipeline's allowlist would publish a package
    the release script refuses, or refuse one it stages (R10-SC-02).
    """
    raw = os.environ.get("FDROID_PINNED_SIGNERS", "")
    pins: dict[str, str] = {}
    for entry in raw.replace(";", ",").split(","):
        entry = entry.strip()
        if not entry:
            continue
        package, _, digest = entry.partition("=")
        normalized = digest.replace(":", "").strip().lower()
        if not package or not re.fullmatch(r"[0-9a-f]{64}", normalized):
            raise SystemExit(f"FDROID_PINNED_SIGNERS entry is malformed: {entry!r}")
        pins[package.strip()] = normalized
    allowlist = os.environ.get("FDROID_SIGNING_ALLOWLIST", "").strip()
    if production_mode() and allowlist:
        try:
            named = json.loads(Path(allowlist).read_text(encoding="utf-8"))["packages"]
        except (OSError, KeyError, ValueError) as error:
            raise SystemExit(f"FDROID_SIGNING_ALLOWLIST {allowlist} is unreadable: {error}")
        for package, digest in pins.items():
            if package in named and named[package] != digest:
                raise SystemExit(
                    f"{package} is pinned to {digest[:16]}…, the allowlist says {named[package][:16]}…"
                )
    return pins


def require_signer_pin() -> bool:
    # A production watcher publishes clean-CI artifacts only, and an unpinned package is
    # refused there even when the flag is forgotten: the allowlist is part of the gate.
    if production_mode():
        return True
    return os.environ.get("FDROID_REQUIRE_SIGNER_PIN", "").lower() in {"1", "true", "yes"}


def production_mode() -> bool:
    """Whether this process is the production publisher (`PD_ENV=production`)."""
    return os.environ.get("PD_ENV", "").strip().lower() == PRODUCTION_ENV


def local_watch_root_problem(path: Path) -> str | None:
    """Why a path is a developer tree rather than a production watch root, or None.

    A production publish is a release; it must not read from a checkout, a build output
    directory, or any other tree a developer can rewrite between verification and
    publication. The same string is used by the startup guard and by the per-artifact
    guard, so a runtime patch of STAGING_DIR cannot quietly bypass the lockout.
    """
    try:
        resolved = path.resolve()
    except OSError:
        resolved = path
    parts = resolved.parts
    for index, part in enumerate(parts):
        if (
            part in ("home", "Users")
            and index + 2 < len(parts)
            and parts[index + 2].lower() == "projects"
        ):
            return (
                f"{resolved} is inside {part}/{parts[index + 1]}/Projects, a local developer tree"
            )
        if (
            part == "build"
            and index + 2 < len(parts)
            and parts[index + 1] == "outputs"
        ):
            return f"{resolved} is inside a Gradle build/outputs tree"
    return None


def production_root_problem(root: Path, staging: Path) -> str | None:
    """Why these roots cannot run the production watcher, or None."""
    if not production_mode():
        return None
    for path in (root, staging):
        problem = local_watch_root_problem(path)
        if problem:
            return problem
    return None


def evidence_path(apk: Path, version_name: str) -> Path:
    if not RELEASE_VERSION_NAME.fullmatch(version_name):
        raise Refusal(
            f"versionName {version_name!r} is not an X.Y.Z release, so no release evidence can name it"
        )
    return apk.parent / f"release-evidence-v{version_name}{EVIDENCE_SUFFIX}"


def read_release_evidence(
    apk: Path,
    *,
    package: str,
    version_code: int,
    version_name: str,
    apk_hash: str,
    signer: str,
) -> dict[str, str]:
    """Read and bind the clean-CI evidence file that must accompany a production APK.

    The evidence file is a closed `key: value` record. It is not a second provenance file:
    everything in it has to agree with the bytes and the values this watcher derived from
    the APK, and it adds what a local build cannot produce — that a clean CI workflow built
    and reproduced these exact bytes. Absent, malformed, or disagreeing, the publication is
    refused.
    """
    path = evidence_path(apk, version_name)
    if path.is_symlink():
        raise Refusal(f"{path.name} is a symlink; release evidence must be a plain file")
    if not path.is_file():
        raise Refusal(
            f"no release evidence at {path.name} beside {apk.name}: "
            f"PD_ENV=production publishes clean-CI artifacts only"
        )
    try:
        text = path.read_text(encoding="utf-8")
    except OSError as error:
        raise Refusal(f"{path.name} is unreadable: {error}") from error
    values: dict[str, str] = {}
    for line_number, raw in enumerate(text.splitlines(), start=1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        if ":" not in line:
            raise Refusal(f"{path.name} line {line_number} is not a 'key: value' line")
        key, _, value = line.partition(":")
        key = key.strip()
        value = value.strip()
        if key not in EVIDENCE_REQUIRED:
            raise Refusal(f"{path.name} line {line_number} names unknown field {key!r}")
        if key in values:
            raise Refusal(f"{path.name} repeats field {key!r}")
        if not value:
            raise Refusal(f"{path.name} line {line_number} leaves {key} empty")
        values[key] = value

    missing = sorted(EVIDENCE_REQUIRED - values.keys())
    if missing:
        raise Refusal(f"{path.name} is missing required fields: {', '.join(missing)}")
    if values["schema"] != EVIDENCE_SCHEMA:
        raise Refusal(
            f"{path.name} declares schema {values['schema']!r}, expected {EVIDENCE_SCHEMA!r}"
        )
    if values["package"] != package:
        raise Refusal(f"{path.name} names package {values['package']!r}, APK is {package!r}")
    if values["versionName"] != version_name:
        raise Refusal(
            f"{path.name} names versionName {values['versionName']!r}, APK is {version_name!r}"
        )
    if values["versionCode"] != str(version_code):
        raise Refusal(
            f"{path.name} names versionCode {values['versionCode']!r}, APK is {version_code}"
        )
    for field, expected in (("apkSha256", apk_hash), ("signerSha256", signer)):
        claimed = values[field].lower()
        if not EVIDENCE_SHA256.fullmatch(claimed):
            raise Refusal(f"{path.name} {field} is not a SHA-256 digest")
        if claimed != expected:
            raise Refusal(
                f"{path.name} {field} is {claimed[:16]}…, artifact gives {expected[:16]}…"
            )
    if not EVIDENCE_COMMIT.fullmatch(values["commit"]):
        raise Refusal(f"{path.name} commit is not a 40-character lowercase git SHA")
    if values["source"] != "clean-ci":
        raise Refusal(f"{path.name} source is {values['source']!r}, expected 'clean-ci'")
    if values["reproducible"] != "verified":
        raise Refusal(
            f"{path.name} reproducible is {values['reproducible']!r}, expected 'verified'"
        )
    if not EVIDENCE_RUN_URL.fullmatch(values["runUrl"]):
        raise Refusal(f"{path.name} runUrl is not a GitHub Actions run URL")
    if not EVIDENCE_BUILT_AT.fullmatch(values["builtAt"]):
        raise Refusal(f"{path.name} builtAt is not a UTC timestamp with a Z")
    return values


def publish_apk(src: Path, dest_dir: Path, dest_name: str) -> tuple[Path | None, bool]:
    """Publish an APK as an independently owned file using an atomic replacement.

    A published `<package>_<versionCode>.apk` is immutable (R3-06): if a file already
    exists under that name with a DIFFERENT hash, this refuses rather than overwriting
    it. A rebuild of the same release may legitimately differ (signature salt), but
    replacing a published artifact in place is how a release silently changes under
    clients that already pinned its hash; the fix is a monotonic versionCode bump, not an
    overwrite. The same hash is still a no-op.
    """
    dest_dir.mkdir(parents=True, exist_ok=True)
    dest = dest_dir / dest_name
    src_hash = sha256_file(src)
    if dest.exists():
        try:
            existing = sha256_file(dest)
        except FileNotFoundError:
            existing = None
        if existing == src_hash:
            if dest.stat().st_ino == src.stat().st_ino:
                # The source is already the published file itself (a hard link); nothing
                # to copy, and the caller should not re-index it.
                log("ALREADY-CURRENT", dest)
                return dest, False
            log("ALREADY-CURRENT", dest)
            return dest, False
        if existing is not None:
            log(
                "REFUSED-OVERWRITE",
                f"{dest} already exists with sha256={existing[:12]} and the new artifact "
                f"hashes to {src_hash[:12]}; a published versionCode is immutable — bump "
                "the versionCode instead of replacing it",
            )
            return None, False

    temporary = dest_dir / f".{dest.name}.{os.getpid()}.{threading.get_ident()}.tmp"
    try:
        with src.open("rb") as source, temporary.open("wb") as target:
            shutil.copyfileobj(source, target, length=1024 * 1024)
            target.flush()
            os.fsync(target.fileno())
        if sha256_file(temporary) != src_hash:
            raise OSError("temporary APK hash changed before publication")
        os.replace(temporary, dest)
        if dest.stat().st_ino == src.stat().st_ino or sha256_file(dest) != src_hash:
            raise OSError("published APK failed independent-copy verification")
        log("PUBLISHED-COPY", src, "->", dest)
        return dest, True
    except Exception as error:
        log("PUBLISH-ERROR", error)
        try:
            temporary.unlink()
        except FileNotFoundError:
            pass
        return None, False


def apk_identity(path: Path) -> tuple[str, int] | None:
    try:
        out = subprocess.run(
            ["aapt", "dump", "badging", str(path)],
            check=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            timeout=60,
        ).stdout
    except (FileNotFoundError, subprocess.CalledProcessError, subprocess.TimeoutExpired) as e:
        log("AAPT-ERROR", e, path)
        return None
    match = re.search(r"^package: name='([^']+)' versionCode='([0-9]+)'", out, re.MULTILINE)
    if not match:
        log("AAPT-ERROR", "missing package/versionCode", path)
        return None
    return match.group(1), int(match.group(2))


def apk_version_name(path: Path) -> str | None:
    try:
        out = subprocess.run(
            ["aapt", "dump", "badging", str(path)],
            check=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            timeout=60,
        ).stdout
    except (FileNotFoundError, subprocess.CalledProcessError, subprocess.TimeoutExpired) as e:
        log("AAPT-ERROR", e, path)
        return None
    match = re.search(
        r"^package: name='([^']+)' versionCode='([0-9]+)' versionName='([^']+)'",
        out,
        re.MULTILINE,
    )
    if not match:
        log("AAPT-ERROR", "missing package/versionCode/versionName", path)
        return None
    return match.group(3)


def signer_digests(path: Path) -> list[str]:
    """The distinct signer certificate digests `apksigner verify --print-certs` reports.

    The label depends on the scheme, and this is the part that was wrong first time: a
    v2/v3-only APK is reported as `V2 Signer:` / `V3.0 Signer:`, not with the v1 `Signer #N`
    label, so a parse anchored on the v1 label matched nothing, the signer count came out
    zero, and every real release would have been refused as "0 signers". The pattern below
    accepts both shapes, and only the *certificate* digest — `public key SHA-256 digest` is a
    different value on the next line and must never be read as the signer.
    """
    try:
        result = subprocess.run(
            ["apksigner", "verify", "--print-certs", str(path)],
            check=False,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            timeout=120,
        )
    except (FileNotFoundError, subprocess.TimeoutExpired) as error:
        raise Refusal(f"apksigner could not run: {error}") from error
    output = result.stdout or ""
    if result.returncode != 0:
        raise Refusal(f"apksigner rejected the APK: {output.strip()[-300:]}")
    digests: list[str] = []
    for digest in SIGNER_DIGEST_LINE.findall(output):
        normalized = digest.replace(":", "").strip().lower()
        if normalized not in digests:
            digests.append(normalized)
    return digests


def has_v3_signature(path: Path) -> bool:
    """Whether `apksigner` verified a v3 scheme on this APK.

    `--verbose` is not optional: `verify --print-certs` alone names the signers and says
    nothing about which schemes verified, so without it this function answers False for a
    correctly v3-signed APK and the watcher refuses every real release.
    """
    try:
        result = subprocess.run(
            ["apksigner", "verify", "--print-certs", "--verbose", str(path)],
            check=False,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            timeout=120,
        )
    except (FileNotFoundError, subprocess.TimeoutExpired):
        return False
    return "Verified using v3 scheme (APK Signature Scheme v3): true" in (result.stdout or "")


def provenance_path(apk: Path) -> Path:
    return apk.with_name(apk.name + PROVENANCE_SUFFIX)


def read_provenance(apk: Path) -> dict:
    path = provenance_path(apk)
    if not path.is_file():
        raise Refusal(f"no {PROVENANCE_SUFFIX} beside {apk.name}: nothing proved this artifact")
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as error:
        raise Refusal(f"{path.name} is unreadable: {error}") from error
    if not isinstance(data, dict):
        raise Refusal(f"{path.name} is not an object")
    return data


def verify_staged_apk(apk: Path) -> tuple[str, int]:
    """Re-derive every fact the release pipeline claimed, or refuse to publish.

    The provenance file is an accusation to be checked, not a credential: this function
    recomputes the hash from the bytes, reads the package and versionCode out of the
    artifact, and asks `apksigner` who signed it. A provenance file that disagrees with the
    APK beside it is treated as evidence the hand-off was tampered with.
    """

    provenance = read_provenance(apk)
    actual_hash = sha256_file(apk)
    claimed_hash = str(provenance.get("sha256", "")).lower()
    if claimed_hash != actual_hash:
        raise Refusal(
            f"{apk.name} hashes to {actual_hash[:16]}…, provenance says {claimed_hash[:16] or '<none>'}…"
        )

    identity = apk_identity(apk)
    if identity is None:
        raise Refusal(f"could not read package/versionCode from {apk.name}")
    package, version_code = identity
    if str(provenance.get("package")) != package:
        raise Refusal(f"{apk.name} is {package}, provenance says {provenance.get('package')!r}")
    if int(provenance.get("versionCode", -1)) != version_code:
        raise Refusal(
            f"{apk.name} is versionCode {version_code}, provenance says {provenance.get('versionCode')!r}"
        )

    digests = signer_digests(apk)
    if len(digests) != 1:
        raise Refusal(f"{apk.name} carries {len(digests)} signers; exactly one is publishable")
    signer = digests[0]
    claimed_signer = str(provenance.get("signerSha256", "")).replace(":", "").lower()
    if signer != claimed_signer:
        raise Refusal(f"{apk.name} is signed by {signer[:16]}…, provenance says {claimed_signer[:16] or '<none>'}…")

    if not has_v3_signature(apk):
        raise Refusal(f"{apk.name} is not v3-signed; the release pipeline publishes {SIGNATURE_SCHEME} only")

    pins = pinned_signers()
    pinned = pins.get(package)
    if pinned is not None and pinned != signer:
        raise Refusal(f"{apk.name} is signed by {signer[:16]}…, pinned signer is {pinned[:16]}…")
    if pinned is None and require_signer_pin():
        raise Refusal(f"{package} has no pinned signer and FDROID_REQUIRE_SIGNER_PIN=1")

    if production_mode():
        root_problem = local_watch_root_problem(apk.parent)
        if root_problem:
            raise Refusal(f"production watcher refuses a local watch root: {root_problem}")
        if not pins:
            raise Refusal(
                "PD_ENV=production requires FDROID_PINNED_SIGNERS so every published package is pinned"
            )
        version_name = apk_version_name(apk)
        if version_name is None:
            raise Refusal(f"could not read versionName from {apk.name}")
        claimed_version = provenance.get("versionName")
        if claimed_version is not None and str(claimed_version) != version_name:
            raise Refusal(
                f"{apk.name} is versionName {version_name}, provenance says {claimed_version!r}"
            )
        read_release_evidence(
            apk,
            package=package,
            version_code=version_code,
            version_name=version_name,
            apk_hash=actual_hash,
            signer=signer,
        )

    return package, version_code


def index_repo(repo_root: Path) -> bool:
    # --clean forces fdroidserver to re-read rebuilt APKs even if filename/mtime/versionCode match.
    # Serialized via flock: concurrent fdroid update processes race on repo/icons and crash.
    lock_file = repo_root / ".fdroid_update.lock"
    try:
        with open(lock_file, "w") as f:
            fcntl.flock(f, fcntl.LOCK_EX)
            try:
                cmd = ["fdroid", "update", "--create-metadata", "--clean", "-v"]
                r = run_cmd(cmd, cwd=str(repo_root))
                return r.returncode == 0
            finally:
                fcntl.flock(f, fcntl.LOCK_UN)
    except Exception as error:  # noqa: BLE001
        log("INDEX-LOCK-ERR", error)
        cmd = ["fdroid", "update", "--create-metadata", "--clean", "-v"]
        r = run_cmd(cmd, cwd=str(repo_root))
        return r.returncode == 0


def mirror_config_path() -> Path:
    return Path(os.environ.get("FDROID_MIRROR_CONFIG") or (FDROID_ROOT / "mirrors.toml"))


def mirror_script_path() -> Path:
    beside = Path(__file__).resolve().with_name("fdroid-mirror.py")
    return beside if beside.is_file() else Path.home() / ".local" / "bin" / "fdroid-mirror.py"


def mirror_repo() -> bool:
    """Replicate the freshly published repository to the configured mirrors.

    The index is signed, so a mirror is untrusted by design and `fdroid-mirror.py`
    re-reads every file it publishes. Nothing here may stop the watcher: a mirror that
    is down is a degraded state to report, not a reason to stop indexing locally.
    """
    config = mirror_config_path()
    if not config.is_file():
        return True
    script = mirror_script_path()
    if not script.is_file():
        log("MIRROR-SKIP", "no fdroid-mirror.py beside the watcher or in ~/.local/bin")
        return False
    try:
        result = run_cmd(
            [sys.executable, str(script), "sync",
             "--config", str(config), "--repo-root", str(FDROID_ROOT)],
            timeout=MIRROR_TIMEOUT_SECONDS,
        )
    except subprocess.TimeoutExpired:
        log("MIRROR-FAILED", f"timed out after {MIRROR_TIMEOUT_SECONDS}s")
        return False
    if result.returncode == 0:
        log("MIRRORED")
        return True
    log("MIRROR-FAILED", result.returncode, (result.stderr or result.stdout).strip()[-500:])
    return False


def is_staged(path: Path) -> bool:
    try:
        resolved = path.resolve()
    except FileNotFoundError:
        return False
    if resolved.suffix != ".apk":
        return False
    if resolved.parent != STAGING_DIR:
        return False
    if "androidtest" in resolved.name.lower():
        return False
    return True


def handle_apk(path: Path) -> bool:
    """Publish one staged APK. Returns True when the repository was re-indexed.

    Anything outside the staging directory is ignored rather than verified: this watcher
    has exactly one input, and a build tree is not it.
    """
    if not is_staged(path):
        return False
    log("EVENT", "staged apk", path)
    if not stable_file(path):
        log("SKIP", "file disappeared or not stable", path)
        return False
    try:
        package_name, version_code = verify_staged_apk(path)
    except Refusal as refusal:
        log("REFUSED", refusal)
        return False
    except FileNotFoundError:
        return False

    try:
        apk_hash = sha256_file(path)
    except FileNotFoundError:
        return False
    now = time.time()
    prev = _last_processed.get(str(path))
    if prev and prev[1] == apk_hash and (now - prev[0]) < DEBOUNCE_SECONDS:
        return False
    _last_processed[str(path)] = (now, apk_hash)

    dest_name = f"{package_name}_{version_code}.apk"
    dest, changed = publish_apk(path.resolve(), REPO_DIR, dest_name)
    if not dest or not changed:
        return False
    if not index_repo(FDROID_ROOT):
        log("INDEX-FAILED", dest)
        return False
    log("PUBLISHED", dest, f"sha256={apk_hash[:12]}")
    # The index is what a client reads; a mirror that is not updated with it serves a
    # repository that is one release behind without saying so.
    mirror_repo()
    return True


LAST_INOTIFY_EVENT = [0.0]
_last_diag = [0.0]
STALE_AFTER_SECONDS = 3600


def staged_apks() -> list[Path]:
    try:
        return sorted(p for p in STAGING_DIR.iterdir() if p.suffix == ".apk")
    except FileNotFoundError:
        return []


def poll_loop():
    """Runs alongside inotify, not instead of it.

    inotify is the fast path; this is the one that guarantees a hand-off is not lost when
    the fast path silently stops delivering. It logs a heartbeat every cycle so "no output
    for five days" becomes visible in the journal instead of looking identical to "nothing
    happened".
    """
    seen: dict[Path, tuple[int, int, int]] = {}
    for path in staged_apks():
        try:
            st = path.stat()
        except FileNotFoundError:
            continue
        seen[path] = (st.st_ino, st.st_size, st.st_mtime_ns)
    log("POLL", "baseline staged APKs:", len(seen))
    while True:
        scanned = 0
        for path in staged_apks():
            try:
                st = path.stat()
            except FileNotFoundError:
                continue
            scanned += 1
            key = (st.st_ino, st.st_size, st.st_mtime_ns)
            if seen.get(path) != key:
                seen[path] = key
                handle_apk(path)
        # Heartbeat: one line per cycle. Cheap, and it is the difference between a
        # watcher that is working and one that has been dead for a week.
        log("POLL", f"scan ok staged={scanned}")
        age = time.time() - LAST_INOTIFY_EVENT[0] if LAST_INOTIFY_EVENT[0] else None
        if age is not None and age > STALE_AFTER_SECONDS:
            log("INOTIFY-STALE", f"no event for {int(age)}s; polling is carrying the load")
        time.sleep(POLL_INTERVAL)


def inotify_loop():
    cmd = [
        "inotifywait",
        "-m",
        "-r",
        "-e",
        "close_write,create,moved_to",
        "--format",
        "%w%f",
        str(STAGING_DIR),
    ]
    while True:
        # stderr is merged into stdout on purpose. Capturing it separately and never
        # reading it is what wedged this service for five days: inotifywait filled its
        # stderr pipe, blocked on the write, and stopped delivering events while the
        # process still looked healthy.
        p = subprocess.Popen(
            cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, bufsize=1
        )
        log("INOTIFY", "started pid=", p.pid, "on", STAGING_DIR)
        assert p.stdout is not None
        try:
            for line in p.stdout:
                raw = line.strip()
                if not raw:
                    continue
                if raw.lower().endswith(".apk"):
                    LAST_INOTIFY_EVENT[0] = time.time()
                    handle_apk(Path(raw))
                    continue
                if raw.startswith("/"):
                    # An event on some other file. That is the normal stream, not a
                    # failure — logging it as INOTIFY-ERR is what buried the real
                    # problem under thousands of lines for five days.
                    LAST_INOTIFY_EVENT[0] = time.time()
                    continue
                # Anything else is inotifywait's own diagnostic output ("Failed to
                # watch ..."). Worth knowing, not worth repeating every second.
                now = time.time()
                if now - _last_diag[0] >= 60:
                    _last_diag[0] = now
                    log("INOTIFY-DIAG", raw[:200])
        except Exception as e:  # noqa: BLE001 - never let the watcher die quietly
            log("INOTIFY-EXC", e)
        finally:
            code = p.poll()
            log("INOTIFY", "exited code=", code, "- restarting in 5s")
            try:
                p.terminate()
            except Exception:
                pass
            time.sleep(5)


def fetch_github_releases(repo: str) -> list[dict]:
    """Fetch recent releases for a GitHub repository.

    Uses `gh api` if available, falling back to urllib.request.
    """
    if shutil.which("gh"):
        try:
            res = subprocess.run(
                ["gh", "api", f"repos/{repo}/releases?per_page=5"],
                capture_output=True,
                text=True,
                check=False,
                timeout=30,
            )
            if res.returncode == 0:
                data = json.loads(res.stdout)
                if isinstance(data, list):
                    return data
        except Exception as error:  # noqa: BLE001
            log("GITHUB-GH-ERR", f"gh api failed for {repo}: {error}")

    url = f"https://api.github.com/repos/{repo}/releases?per_page=5"
    req = urllib.request.Request(
        url,
        headers={
            "User-Agent": "fdroid-watcher",
            "Accept": "application/vnd.github.v3+json",
        },
    )
    token = os.environ.get("GITHUB_TOKEN") or os.environ.get("GH_TOKEN")
    if token:
        req.add_header("Authorization", f"Bearer {token}")
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            data = json.loads(resp.read().decode("utf-8"))
            if isinstance(data, list):
                return data
    except Exception as error:  # noqa: BLE001
        log("GITHUB-HTTP-ERR", f"fetch failed for {repo}: {error}")
    return []


def download_github_file(url: str, dest: Path) -> bool:
    """Download a file from an HTTPS URL to dest."""
    req = urllib.request.Request(
        url,
        headers={
            "User-Agent": "fdroid-watcher",
            "Accept": "application/octet-stream",
        },
    )
    token = os.environ.get("GITHUB_TOKEN") or os.environ.get("GH_TOKEN")
    if token:
        req.add_header("Authorization", f"Bearer {token}")
    try:
        with urllib.request.urlopen(req, timeout=300) as resp, dest.open("wb") as out:
            shutil.copyfileobj(resp, out, length=1024 * 1024)
        return True
    except Exception as error:  # noqa: BLE001
        log("GITHUB-DL-ERR", f"failed downloading {url}: {error}")
        return False


def download_release_asset(
    repo: str, tag: str, asset: dict, dest_dir: Path
) -> Path | None:
    """Download one release asset, trying `gh release download` first then HTTP."""
    asset_name = asset.get("name", "")
    dest = dest_dir / asset_name
    if shutil.which("gh") and tag:
        try:
            r = subprocess.run(
                [
                    "gh",
                    "release",
                    "download",
                    tag,
                    "--repo",
                    repo,
                    "--pattern",
                    asset_name,
                    "--dir",
                    str(dest_dir),
                    "--clobber",
                ],
                capture_output=True,
                text=True,
                check=False,
                timeout=300,
            )
            if r.returncode == 0 and dest.is_file():
                return dest
        except Exception as error:  # noqa: BLE001
            log("GITHUB-DL-GH-ERR", f"gh download failed for {asset_name}: {error}")

    url = asset.get("browser_download_url")
    if url and download_github_file(url, dest) and dest.is_file():
        return dest
    return None


def ensure_metadata_build(package: str, version_name: str, version_code: int) -> bool:
    """Ensure metadata/<package>.yml has an entry under Builds: for this version."""
    yml_path = FDROID_ROOT / "metadata" / f"{package}.yml"
    if not yml_path.is_file():
        return False
    try:
        text = yml_path.read_text(encoding="utf-8")
    except OSError:
        return False
    if re.search(rf"versionCode:\s*{version_code}\b", text):
        return False

    entry = f"- versionName: {version_name}\n  versionCode: {version_code}\n"
    if "Builds:" in text:
        new_text = text.rstrip() + "\n" + entry
    else:
        new_text = text.rstrip() + "\nBuilds:\n" + entry
    yml_path.write_text(new_text, encoding="utf-8")
    log("METADATA-UPDATED", f"added build {version_code} ({version_name}) to {yml_path.name}")
    return True


CHANGELOG_LIMIT = 500
# The summarizer is local: unless configured otherwise, the Ollama instance on
# this host. Nothing in the notes leaves the machine.
OLLAMA_URL = os.environ.get("PD_OLLAMA_URL", "http://127.0.0.1:11434").rstrip("/")
SUMMARY_MODEL = os.environ.get("PD_SUMMARY_MODEL", "qwen2.5:1.5b")


MAINTENANCE_SUMMARY = (
    "Maintenance release to keep the Android app version in sync. "
    "No user-facing changes in the Android app."
)
MAINTENANCE_SUMMARY_ES = (
    "Versión de mantenimiento para mantener la app de Android sincronizada. "
    "Sin cambios visibles en la app de Android."
)
CHANGELOG_LOCALES = tuple(
    loc.strip()
    for loc in os.environ.get("PD_CHANGELOG_LOCALES", "en-US,es-ES").split(",")
    if loc.strip()
) or ("en-US",)


def summary_prompt(notes: str, limit: int = CHANGELOG_LIMIT) -> str:
    """Prompt for store-listing notes that fit F-Droid's display window.

    The output is shown verbatim as one short paragraph under the app's \"What's
    new\". It must read as direct, friendly present-tense prose about changes an
    end user can see, without filler, developer jargon, or length padding.
    """
    budget = max(200, limit - 10)
    return (
        "Rewrite the changelog below as a short store-listing 'What's new' paragraph for "
        "people who use this Android app, not for developers.\n"
        "Rules:\n"
        "- Use present tense and plain, friendly everyday English.\n"
        "- Keep only concrete changes a user directly sees or experiences in the Android app: "
        "features, bug fixes, privacy, permissions, battery policy, and reliability.\n"
        "- Omit tests, test coverage, verification, CI, build tooling, documentation, refactors, "
        "Supabase backend changes, and parent portal changes.\n"
        "- Use only facts in the changelog; never invent, embellish, or generalize. If a change "
        "cannot be stated plainly, leave it out.\n"
        "- If there are no user-facing Android app changes in the text below, reply with "
        "exactly: NONE\n"
        "- Avoid developer terms such as PRAGMA, SQLite, hook, signer, VPN, co-signed, "
        "break-glass, DNS, redirect, HTTP 200, cache key, RLS, RPC, migration, or endpoint; "
        "describe any real change in plain everyday words.\n"
        "- Start directly with a verb such as Fixes, Adds, Resolves, Stops, or Improves. "
        "Do not write a heading, intro, or filler such as 'This release includes...' or "
        "'Addresses several changes:'.\n"
        "- No markdown, bullets, numbered lists, version numbers, release tags, repository names, "
        "or the app name.\n"
        f"- Write 1 to 3 concise sentences covering only the facts below; a single short "
        f"sentence is ideal for a small change. Never pad with vague claims, and stay under "
        f"{budget} characters.\n"
        "Return only the paragraph (or NONE).\n\n"
        + notes
    )

def normalize_summary(answer: str) -> str:
    """Reduce a model's answer to one plain-prose paragraph without filler."""
    text = " ".join(answer.split())
    text = re.sub(r"[*_`#]+", "", text).strip()
    text = re.sub(r"^(?:(?:[-*•]|\d+[.)])\s+)+", "", text)
    text = re.sub(
        r"^(?:(?:phone\s+diary|f-droid|release\s+notes?|what(?:'|’)s\s+new|summary)\b[\s:—-]*)"
        r"(?:(?:v?\d+(?:\.\d+){1,3})\b[\s:—-]*)?",
        "",
        text,
        flags=re.IGNORECASE,
    )
    filler = re.compile(
        r"^(?:(?:this|the)\s+(?:new\s+)?(?:release|update|version)\s+"
        r"(?:includes?|adds?|brings?|contains?|addresses?|covers?|offers?)\s*"
        r"|(?:addresses|includes|covers|contains)\s+"
        r"|(?:key|important|notable|summary\s+of)?\s*)"
        r"(?:(?:several|various|multiple|a\s+number\s+of|the\s+following|these)\s+)?"
        r"(?:(?:end[- ]user|user[- ]facing|user[- ]visible)(?:\s+facing)?\s+){0,2}"
        r"(?:changes?|improvements?|fixes?|updates?)"
        r"(?:\s+(?:in|for|to)\s+[^:]{1,60})?\s*[:—-]\s*(?:(?:[-*•]|\d+[.)])\s+)?",
        re.IGNORECASE,
    )
    while filler.match(text):
        text = filler.sub("", text, count=1).lstrip()
    text = re.sub(r"\s+(?:[-*•]|\d+[.)])\s+(?=[A-Z])", " ", text)
    return " ".join(text.split()).strip()


def _strip_task_ids(text: str) -> str:
    text = re.sub(r"\b(?:KB-[A-Z0-9-]+|R\d+-[A-Z0-9-]+|t_[0-9a-f]+)\b", "", text)
    text = re.sub(r"\(\s*[,\s]*\)", "", text)
    text = re.sub(r"\(\s*,\s*", "(", text)
    text = re.sub(r"[ \t]{2,}", " ", text)
    return text.strip()


def user_facing_source(notes: str) -> str:
    """Condense markdown release notes to their user-facing changes.

    Task-style release notes use descriptive ``###`` headings, followed by long
    implementation prose and test/CI/portal detail. Those headings alone give
    the local model user-facing facts without noise. Changelog-style notes use
    generic headings (Added/Fixed/Changes/Verified); there the bullet content
    carries the changes, so the body of user-facing categories is kept and the
    test, verification, CI, portal and backend categories are omitted.
    """
    sections: list[tuple[str, list[str]]] = []
    preamble: list[str] = []
    heading: str | None = None
    body: list[str] = []
    for line in notes.splitlines():
        match = re.match(r"^#{2,3}\s+(.+?)\s*$", line)
        if match:
            if heading is not None:
                sections.append((heading, body))
            candidate = match.group(1).strip()
            heading = "" if re.match(r"^(?:phone\s+diary|release\b|\[?v?\d)", candidate, re.I) else candidate
            body = []
        elif heading is None:
            preamble.append(line)
        else:
            body.append(line)
    if heading is not None:
        sections.append((heading, body))

    kept: list[str] = []
    for section_heading, section_body in sections:
        if not section_heading:
            kept.extend(_strip_task_ids(line) for line in section_body if line.strip())
            continue
        if _is_non_android_section(section_heading, section_body):
            continue
        safe_heading = re.sub(r"\s*\([^)]*(?:KB-|R\d+-|t_)[^)]*\)\s*$", "", section_heading).strip()
        safe_heading = _strip_task_ids(safe_heading)
        safe_heading = re.sub(r"[*_`]+", "", safe_heading).strip()
        if GENERIC_SECTION_RE.match(safe_heading):
            kept.extend(_strip_task_ids(line) for line in section_body if line.strip())
        elif safe_heading:
            kept.append(f"- {safe_heading}")
    kept.extend(_strip_task_ids(line) for line in preamble if line.strip())
    kept = [line for line in kept if line and not re.match(r"^\s*#", line)]
    if kept:
        return "\n".join(kept).strip()
    if sections:
        return ""
    return notes


GENERIC_SECTION_RE = re.compile(
    r"^(?:added|fixed|changed?|removed|security|verified|verification|testing|tests?|"
    r"document(?:ation|s)?|docs?|notes?|highlights?|summary|in\s+plain\s+language|"
    r"details?|improvements?|misc|other|known\s+issues|distribution)\b",
    re.IGNORECASE,
)


INTERNAL_SECTION_RE = re.compile(
    r"\bf-?droid\b|\bwatcher\b|\btests?\b|\btesting\b|\bcoverage\b|\bverification\b|"
    r"\bverified\b|\bCI\b|\bportal\b|\bsupabase\b|\bmigration\b|\bRLS\b|\bpgTAP\b|"
    r"\bworkflow\b|\bdocs?\b|\bdocumentation\b|\blint\b|\bdetekt\b|\bgradle\b|"
    r"\bpull\s+requests?\b|\bPRs?\b|\breview\s+findings?\b|\bgoldens?\b|"
    r"\bassertions?\b|\bprovenance\b|\brelease\s+pipeline\b|\bcoroutine\b",
    re.IGNORECASE,
)
NON_ANDROID_BODY_RE = re.compile(
    r"(?:\bportal/|\bsupabase/|\bdeploy/|\btools/|\.github/|"
    r"\bpgTAP\b|\baxe-core\b|\bPlaywright\b|\bhappy-dom\b|\bPa11y\b|"
    r"\bChromium\b|\?fragment=1|/assets/|\bSSR\s+SVG\b|\bparent\s+portal\b)",
    re.IGNORECASE,
)
ANDROID_SIGNAL_RE = re.compile(
    r"(?:\bandroid/|\bAndroid\b|\bAPK\b|\bTalkBack\b|\bSQLCipher\b|"
    r"\bMainActivity\b|\bAppGuardService\b|\bScreenPreview\w*\b|"
    r"\bPairedScreen\b|\bDiaryWrites\b|\bDevice\s+(?:Admin|Owner)\b|"
    r"\bRoborazzi\b|\bktlint\w*\b|\bdetekt\b|\bRoom\s+database\b)",
    re.IGNORECASE,
)
META_REFUSAL_RE = re.compile(
    r"^\s*NONE\s*\.?\s*$|"
    r"\bno\s+user[- ]facing\s+(?:android\s+(?:app\s+)?)?changes?\s+in\s+(?:the\s+)?(?:provided|given|this)\b|"
    r"\bnothing\s+(?:in\s+this\s+(?:entry|changelog|release|text)|here)\s+(?:changes?|is\s+something|affects?|applies)\b|"
    r"\bin\s+the\s+provided\s+(?:text|changelog|notes?)\b|"
    r"\bnothing\s+factual\s+to\s+(?:put|include|report)\b|"
    r"\bthere\s+(?:are|is)\s+no\s+(?:user[- ]facing|user[- ]visible)\s+changes?\b|"
    r"\b(?:changelog|entry|text)\s+(?:only\s+describes?|contains?\s+no|does\s+not\s+(?:contain|include|mention))\b",
    re.IGNORECASE,
)
INTERNAL_SUMMARY_RE = re.compile(
    r"\btests?\b|\btesting\b|\bverification\b|\bverified\b|\bCI\b|\bSupabase\b|"
    r"\bportal\b|\bRLS\b|\bRPC\b|\bpgTAP\b|\bworkflow\b|\bwatcher\b|\bF-Droid\b|"
    r"\bPRAGMA\b|\bSQLite\b|\bSQLCipher\b|\bSQL\b|\bhook\b|\bsigner\b|\bVPN\b|"
    r"\bco-signed\b|\bbreak-glass\b|\bDNS\b|\bredirect\b|\bHTTP\s*200\b|\b200\b|"
    r"\bmigration\b|\bendpoint\b|\bBouncyCastle\b|\bEd25519\b|\bpostKey\b|"
    r"\bexecute\w*\b|\bmanifest\b|\bAPK\b|\bartifact\b|\bprovenance\b|\bkeystore\b|"
    r"\bschema\b|\bJSON\b|\bAPI\b",
    re.IGNORECASE,
)


def _is_non_android_section(heading: str, body: list[str]) -> bool:
    """True when a changelog section describes internal, backend, or portal-only work."""
    if INTERNAL_SECTION_RE.search(heading):
        return True
    if not body:
        return False
    body_text = "\n".join(body)
    if NON_ANDROID_BODY_RE.search(body_text) and not ANDROID_SIGNAL_RE.search(f"{heading}\n{body_text}"):
        return True
    return False


def summarize_notes(notes: str, model: str = SUMMARY_MODEL) -> str | None:
    """A short summary of notes from the local Ollama model, or None if it cannot answer.

    A release body can be tens of thousands of characters, which a small local
    model cannot read in one pass inside a useful timeout: it is summarized in
    chunks first, then those partial summaries are summarized together.
    """
    def ask(text: str) -> str | None:
        prompt = summary_prompt(text)
        request = urllib.request.Request(
            f"{OLLAMA_URL}/api/generate",
            data=json.dumps(
                {
                    "model": model,
                    "prompt": prompt,
                    "stream": False,
                    "options": {"temperature": 0, "seed": 0},
                }
            ).encode("utf-8"),
            headers={"Content-Type": "application/json"},
        )
        try:
            with urllib.request.urlopen(request, timeout=300) as response:
                answer = json.loads(response.read().decode("utf-8")).get("response", "")
        except Exception as error:  # noqa: BLE001 - a summarizer failure must not stop ingestion
            log("SUMMARY-ERR", f"{model}: {error}")
            return None
        answer = normalize_summary(answer)
        if not answer:
            return None
        if META_REFUSAL_RE.search(answer):
            log("SUMMARY-NO-CHANGES", f"{model}: no user-facing Android changes; using maintenance summary")
            return MAINTENANCE_SUMMARY
        if INTERNAL_SUMMARY_RE.search(answer):
            log("SUMMARY-REJECT", f"{model}: internal-only wording in summary")
            return None
        return answer

    source = user_facing_source(notes)
    if not source:
        log("SUMMARY-NO-CHANGES", "all sections filtered as internal/portal; using maintenance summary")
        return MAINTENANCE_SUMMARY
    chunks = [source[i : i + 6000] for i in range(0, len(source), 6000)]
    if len(chunks) == 1:
        return ask(source) or ask_hermes(source)
    partials = [part for chunk in chunks if (part := ask(chunk))]
    if not partials:
        return ask_hermes(source)
    if all(part == MAINTENANCE_SUMMARY for part in partials):
        return MAINTENANCE_SUMMARY
    meaningful = [part for part in partials if part != MAINTENANCE_SUMMARY]
    return ask("\n".join(meaningful)) or ask_hermes(source)


def ask_hermes(notes: str, timeout: int = 600) -> str | None:
    """The last resort for notes the local model cannot finish: one-shot Hermes.

    The local model is preferred (it is free and offline), but a release body
    that times out even when chunked would otherwise be hard-truncated. Hermes
    runs once with a single prompt and its answer is reduced to one paragraph.
    """
    hermes = shutil.which("hermes")
    if not hermes:
        return None
    prompt = summary_prompt(notes)
    try:
        result = subprocess.run(
            [hermes, "-z", prompt],
            capture_output=True,
            text=True,
            timeout=timeout,
            check=False,
        )
    except (OSError, subprocess.TimeoutExpired) as error:
        log("SUMMARY-ERR", f"hermes: {error}")
        return None
    if result.returncode:
        log("SUMMARY-ERR", f"hermes exited {result.returncode}: {(result.stderr or '').strip()[-200:]}")
        return None
    answer = normalize_summary(result.stdout)
    if not answer:
        return None
    if META_REFUSAL_RE.search(answer):
        log("SUMMARY-NO-CHANGES", "hermes: no user-facing Android changes; using maintenance summary")
        return MAINTENANCE_SUMMARY
    if INTERNAL_SUMMARY_RE.search(answer):
        log("SUMMARY-REJECT", "hermes: internal-only wording in summary")
        return None
    return answer


def is_plain_summary(text: str, limit: int = CHANGELOG_LIMIT) -> bool:
    """Whether notes are already a short, plain, user-facing paragraph."""
    if not text or len(text) > limit - 1:
        return False
    if "\n" in text or "\r" in text:
        return False
    if re.search(r"[*_`#]", text):
        return False
    if re.match(r"^\s*(?:[-*•]|\d+[.)])\s+", text):
        return False
    if re.match(r"^(?:phone\s+diary|f-droid|release|version|v?\d+(?:\.\d+)+)\b", text, re.I):
        return False
    if INTERNAL_SUMMARY_RE.search(text):
        return False
    return True


def changelog_text(notes: str, limit: int = CHANGELOG_LIMIT) -> str:
    """The changelog body F-Droid will display, never longer than limit characters.

    F-Droid shows what's new in a 500-character window and truncates the rest, so
    release bodies are summarized (locally) rather than pasted: the first summary
    that fits wins, then progressively shorter cuts of it, and the raw notes only
    as a last, hard-truncated resort. Entry points are dropped first because a cut
    mid-entry reads worse than fewer complete sentences. Raw notes that already
    read as one short plain paragraph are kept; anything with markdown, bullets,
    headings, version prefixes, tests, or backend-only wording is summarized.
    """
    text = notes.strip()
    if is_plain_summary(text, limit):
        return text + "\n"
    summary = summarize_notes(text) if text else None
    candidates = [summary] if summary else []
    if summary:
        sentences = re.split(r"(?<=[.!?])\s+", summary)
        while len(sentences) > 1:
            sentences = sentences[:-1]
            candidates.append(" ".join(sentences))
    for candidate in candidates:
        if candidate and len(candidate) <= limit - 1:
            return candidate + "\n"
    fallback = candidates[0] if candidates else normalize_summary(text) or text
    clipped = fallback[: limit - 2].rstrip()
    return clipped + "…\n"


def translation_prompt(
    en_summary: str, locale: str = "es-ES", limit: int = CHANGELOG_LIMIT
) -> str:
    """Prompt to translate a verified English store-listing note into another locale."""
    budget = max(200, limit - 10)
    language = "Spanish (Spain / neutral everyday Spanish)" if locale.startswith("es") else locale
    return (
        f"Translate the short Android app 'What's new' paragraph below into natural, "
        f"plain everyday {language}.\n"
        "Rules:\n"
        "- Preserve only the exact facts stated in the English paragraph; never add, "
        "invent, or embellish anything.\n"
        "- Use present tense and friendly everyday wording suitable for F-Droid.\n"
        "- No markdown, bullets, headings, version numbers, or intro text.\n"
        f"- Stay strictly under {budget} characters.\n"
        "Return only the translated paragraph.\n\n"
        + en_summary.strip()
    )


def translate_summary(
    en_summary: str,
    locale: str = "es-ES",
    model: str = SUMMARY_MODEL,
    limit: int = CHANGELOG_LIMIT,
) -> str | None:
    """Translate a verified en-US summary to another locale via Ollama with Hermes fallback."""
    clean_en = en_summary.strip()
    if not clean_en:
        return None
    if locale.startswith("es") and clean_en == MAINTENANCE_SUMMARY:
        return MAINTENANCE_SUMMARY_ES

    prompt = translation_prompt(clean_en, locale=locale, limit=limit)

    def _validate_translation(raw: str, label: str) -> str | None:
        answer = normalize_summary(raw)
        if not answer:
            return None
        if META_REFUSAL_RE.search(answer):
            log("TRANSLATE-REJECT", f"{label} ({locale}): meta-refusal in translation")
            return None
        if INTERNAL_SUMMARY_RE.search(answer):
            log("TRANSLATE-REJECT", f"{label} ({locale}): internal-only wording in translation")
            return None
        return answer

    request = urllib.request.Request(
        f"{OLLAMA_URL}/api/generate",
        data=json.dumps(
            {
                "model": model,
                "prompt": prompt,
                "stream": False,
                "options": {"temperature": 0, "seed": 0},
            }
        ).encode("utf-8"),
        headers={"Content-Type": "application/json"},
    )
    try:
        with urllib.request.urlopen(request, timeout=300) as response:
            raw = json.loads(response.read().decode("utf-8")).get("response", "")
        translated = _validate_translation(raw, model)
        if translated:
            return translated
    except Exception as error:  # noqa: BLE001 - translation failure must not stop ingestion
        log("TRANSLATE-ERR", f"{model} ({locale}): {error}")

    hermes = shutil.which("hermes")
    if not hermes:
        return None
    try:
        result = subprocess.run(
            [hermes, "-z", prompt],
            capture_output=True,
            text=True,
            timeout=600,
            check=False,
        )
    except (OSError, subprocess.TimeoutExpired) as error:
        log("TRANSLATE-ERR", f"hermes ({locale}): {error}")
        return None
    if result.returncode:
        log("TRANSLATE-ERR", f"hermes ({locale}) exited {result.returncode}: {(result.stderr or '').strip()[-200:]}")
        return None
    return _validate_translation(result.stdout, "hermes")


def localized_changelog_text(
    en_formatted: str, locale: str = "es-ES", limit: int = CHANGELOG_LIMIT
) -> str | None:
    """Format a localized changelog entry bounded to F-Droid's 500-char limit."""
    translated = translate_summary(en_formatted, locale=locale, limit=limit)
    if not translated:
        return None
    candidates = [translated]
    sentences = re.split(r"(?<=[.!?])\s+", translated)
    while len(sentences) > 1:
        sentences = sentences[:-1]
        candidates.append(" ".join(sentences))
    for candidate in candidates:
        if candidate and len(candidate) <= limit - 1:
            return candidate + "\n"
    clipped = translated[: limit - 2].rstrip()
    return clipped + "…\n"


def changelog_path(package: str, version_code: int, locale: str = "en-US") -> Path:
    return FDROID_ROOT / "metadata" / package / locale / "changelogs" / f"{version_code}.txt"


def _write_if_changed(target: Path, content: str) -> bool:
    target.parent.mkdir(parents=True, exist_ok=True)
    if not target.is_file():
        target.write_text(content, encoding="utf-8")
        log("CHANGELOG-WRITTEN", target)
        return True
    try:
        if target.read_text(encoding="utf-8") != content:
            target.write_text(content, encoding="utf-8")
            log("CHANGELOG-WRITTEN", target)
            return True
    except OSError:
        pass
    return False


def write_release_notes(
    package: str, version_name: str, version_code: int, notes: str
) -> bool:
    """Write release notes into F-Droid metadata changelogs directory for fdroid update.

    Writes en-US first and then any additional configured locales (such as es-ES)
    by translating the verified English summary. Returns True if any changelog
    file or metadata entry was written/updated.
    """
    if not notes or not notes.strip():
        return False
    changed = False
    if ensure_metadata_build(package, version_name, version_code):
        changed = True

    formatted_en = changelog_text(notes)
    if _write_if_changed(changelog_path(package, version_code, "en-US"), formatted_en):
        changed = True

    for locale in CHANGELOG_LOCALES:
        if locale == "en-US":
            continue
        formatted_loc = localized_changelog_text(formatted_en, locale=locale)
        if formatted_loc and _write_if_changed(
            changelog_path(package, version_code, locale), formatted_loc
        ):
            changed = True

    return changed


def ingest_github_asset(
    repo: str,
    release: dict,
    apk_asset: dict,
    sidecar_asset: dict | None,
) -> bool:
    """Download, verify, and publish one APK asset from a GitHub release."""
    apk_name = apk_asset.get("name", "")
    tag = release.get("tag_name", "")
    dest_final = REPO_DIR / apk_name
    if dest_final.is_file():
        return False

    temp_dir = Path(tempfile.mkdtemp(dir=str(STAGING_DIR), prefix=".gh-dl-"))
    try:
        temp_apk = download_release_asset(repo, tag, apk_asset, temp_dir)
        if not temp_apk or not temp_apk.is_file():
            log("GITHUB-ERR", f"failed to download {apk_name} from {repo}@{tag}")
            return False

        actual_hash = sha256_file(temp_apk)

        # 1. Verify sidecar checksum if available
        if sidecar_asset:
            sidecar_path = download_release_asset(repo, tag, sidecar_asset, temp_dir)
            if sidecar_path and sidecar_path.is_file():
                content = sidecar_path.read_text(encoding="utf-8").strip()
                expected_hash = content.split()[0].lower() if content else ""
                if actual_hash != expected_hash:
                    log(
                        "REFUSED",
                        f"{apk_name} hash {actual_hash[:16]}… does not match sidecar {expected_hash[:16]}…",
                    )
                    return False

        # 2. Derive package and versionCode
        identity = apk_identity(temp_apk)
        if identity is None:
            log("REFUSED", f"could not read identity from {apk_name}")
            return False
        package, version_code = identity

        # If already published under its canonical package_versionCode name, skip
        canonical_dest = REPO_DIR / f"{package}_{version_code}.apk"
        if canonical_dest.is_file():
            try:
                if sha256_file(canonical_dest) == actual_hash:
                    log("ALREADY-CURRENT", canonical_dest)
                    return False
            except Exception:
                pass

        # 3. Verify single signer and v3 signature
        digests = signer_digests(temp_apk)
        if len(digests) != 1:
            log("REFUSED", f"{apk_name} carries {len(digests)} signers; exactly one is publishable")
            return False
        signer = digests[0]

        if not has_v3_signature(temp_apk):
            log("REFUSED", f"{apk_name} is not v3-signed; release pipeline requires v3")
            return False

        # 4. Check pinned signers
        pins = pinned_signers()
        pinned = pins.get(package)
        if pinned is not None and pinned != signer:
            log("REFUSED", f"{apk_name} signed by {signer[:16]}…, pinned is {pinned[:16]}…")
            return False
        if pinned is None and require_signer_pin():
            log("REFUSED", f"{package} has no pinned signer and FDROID_REQUIRE_SIGNER_PIN=1")
            return False

        # 5. Write release notes and provenance into STAGING_DIR
        version_name = apk_version_name(temp_apk) or tag.lstrip("v")
        notes = release.get("body", "")
        if notes:
            write_release_notes(package, version_name, version_code, notes)
        provenance_data = {
            "package": package,
            "versionCode": version_code,
            "versionName": version_name,
            "sha256": actual_hash,
            "signerSha256": signer,
            "signatureScheme": "v3",
            "signers": 1,
            "builtFrom": release.get("target_commitish") or tag,
            "releaseTag": tag,
            "releaseUrl": release.get("html_url", ""),
            "tool": "github-release-watcher",
        }

        staged_apk = STAGING_DIR / apk_name
        staged_prov = provenance_path(staged_apk)

        # Write provenance first, then move APK into STAGING_DIR
        staged_prov.write_text(json.dumps(provenance_data, indent=2) + "\n", encoding="utf-8")
        shutil.move(str(temp_apk), str(staged_apk))

        try:
            success = handle_apk(staged_apk)
            if success:
                log("GITHUB-INGESTED", f"{apk_name} from {repo}@{tag} -> {canonical_dest.name}")
            return success
        finally:
            staged_apk.unlink(missing_ok=True)
            staged_prov.unlink(missing_ok=True)
    finally:
        shutil.rmtree(temp_dir, ignore_errors=True)


def check_github_releases(repos: list[str] | None = None) -> int:
    """Check configured GitHub repositories for new published release APKs."""
    target_repos = repos if repos is not None else GITHUB_RELEASE_REPOS
    ingested_count = 0
    for repo in target_repos:
        releases = fetch_github_releases(repo)
        for release in releases:
            if release.get("draft"):
                continue
            assets = release.get("assets", [])
            sidecars = {
                a.get("name", ""): a
                for a in assets
                if a.get("name", "").endswith(".sha256")
            }
            apk_assets = [
                a for a in assets if a.get("name", "").endswith(".apk")
            ]
            for asset in apk_assets:
                name = asset.get("name", "")
                dest = REPO_DIR / name
                if dest.is_file():
                    notes = release.get("body", "")
                    if notes:
                        identity = apk_identity(dest)
                        if identity:
                            pkg, vcode = identity
                            vname = apk_version_name(dest) or release.get("tag_name", "").lstrip("v")
                            release_name = release.get("tag_name", "").lstrip("v")
                            # A GitHub release can reuse an immutable versionCode while
                            # carrying a later versionName. Never let that conflict rewrite
                            # the same F-Droid changelog on every polling cycle.
                            if release_name and vname != release_name:
                                log(
                                    "REFUSED",
                                    f"{name} already contains versionName {vname}; "
                                    f"release {release.get('tag_name')} cannot replace it",
                                )
                                continue
                            # An existing changelog is a completed note, not a cache
                            # to regenerate every poll. Re-summarizing on each pass
                            # burned the model and starved new releases of ingestion.
                            if (
                                not changelog_path(pkg, vcode).is_file()
                                and write_release_notes(pkg, vname, vcode, notes)
                            ):
                                log(
                                    "CHANGELOG-UPDATED",
                                    f"release notes added for {pkg} {vcode}; running fdroid update",
                                )
                                if index_repo(FDROID_ROOT):
                                    mirror_repo()
                                    ingested_count += 1
                    continue
                sidecar = sidecars.get(f"{name}.sha256")
                log("GITHUB-DISCOVERED", f"{name} in {repo}@{release.get('tag_name')}")
                if ingest_github_asset(repo, release, asset, sidecar):
                    ingested_count += 1
    return ingested_count


def github_release_loop():
    """Periodically check GitHub releases and ingest new signed release APKs into F-Droid."""
    log("GITHUB", f"watcher started for {', '.join(GITHUB_RELEASE_REPOS)} (interval={GITHUB_POLL_INTERVAL}s)")
    while True:
        try:
            count = check_github_releases()
            if count:
                log("GITHUB-SYNC", f"ingested {count} new APK(s) from GitHub releases")
        except Exception as error:  # noqa: BLE001
            log("GITHUB-EXC", error)
        time.sleep(GITHUB_POLL_INTERVAL)


def main():
    root_problem = production_root_problem(FDROID_ROOT, STAGING_DIR)
    if root_problem:
        raise SystemExit(f"PD_ENV=production refuses this watch root: {root_problem}")
    REPO_DIR.mkdir(parents=True, exist_ok=True)
    # Somebody has to create the hand-off directory, and the service is the one process
    # that is always running. Owner-only: a staged artifact is one no other account on this
    # host may be able to replace between verification and publication.
    STAGING_DIR.mkdir(parents=True, exist_ok=True)
    try:
        os.chmod(STAGING_DIR, 0o700)
    except OSError as error:
        log("STAGING-PERMS", error)
    # The pins are read once at start: a malformed entry must stop the service rather than
    # leave it publishing under a pin nobody enforced.
    pins = pinned_signers()
    if production_mode() and not pins:
        raise SystemExit(
            "PD_ENV=production requires FDROID_PINNED_SIGNERS so every published package is pinned"
        )
    log("PINS", ",".join(sorted(pins)) or "none",
        f"require={require_signer_pin()}", f"env={os.environ.get('PD_ENV') or 'dev'}",
        f"staging={STAGING_DIR}")

    # Both paths run at once. handle_apk is idempotent (content hash + independent copy),
    # so a hand-off seen twice costs nothing; a hand-off seen by neither is the failure
    # this change exists to prevent.
    threading.Thread(target=poll_loop, name="poll", daemon=True).start()

    if GITHUB_INGEST_ENABLED and GITHUB_RELEASE_REPOS:
        threading.Thread(target=github_release_loop, name="github-releases", daemon=True).start()

    if shutil.which("inotifywait") is None:
        log("POLL", "inotifywait not installed; polling only")
        while True:
            time.sleep(3600)
    inotify_loop()


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        log("EXIT")
