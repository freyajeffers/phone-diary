#!/usr/bin/env python3
"""Replicate the signed F-Droid repository to untrusted mirrors, and prove failover.

Why mirrors, and why untrusted:

The repository has one signed identity — ``entry.jar`` (JAR-signed, carries
``entry.json``), the index it names (``index-v2.json``, whose SHA-256 and size are in
``entry.json``), the APKs the index names (each with its own SHA-256 and signer
fingerprint), and nothing else. The F-Droid client walks that chain and refuses what
does not verify, so a mirror does not need to be trusted: it needs to serve the same
bytes. That is what makes a bucket, a GitHub Pages branch, or somebody else's disk an
acceptable place to publish a copy.

``sync`` publishes to every configured target in an order that never leaves a client
holding a signed index it cannot satisfy:

    APKs and assets → diffs and the legacy v1 index → index-v2.json → entry.json → entry.jar

``entry.jar`` goes last and is the commit point. A client that reads it during a sync
gets either the previous complete generation or the new one, never a signed index
whose files are still in flight. Every published file is read back from the target and
compared before the mirror is reported healthy.

``check`` walks the mirrors in order and verifies each one the way a client would,
exiting zero when at least one serves a verifiable copy. No single mirror is
load-bearing: that is the failover property, and it is what this script tests.

Configuration lives outside the repository — ``$PD_MIRROR_CONFIG`` or
``~/.config/phone-diary/mirrors.toml`` — because it names buckets, hosts and paths.
``deploy/mirrors.example.toml`` documents the shape.

Usage:

    python3 deploy/fdroid-mirror.py sync            # publish to every mirror
    python3 deploy/fdroid-mirror.py check           # which mirrors verify today?
    python3 deploy/fdroid-mirror.py verify-origin    # just the local repository

Exit codes: sync 0 all mirrors healthy, 1 a mirror failed, 2 precondition failure;
check 0 at least one mirror healthy, 3 none healthy, 2 precondition failure.
"""

from __future__ import annotations

import argparse
import hashlib
import http.client
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import tomllib
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from dataclasses import dataclass
from pathlib import Path
from typing import Any

DEFAULT_REPO_ROOT = Path.home() / "Projects/fdroid-repo-public"
DEFAULT_CONFIG = Path.home() / ".config/phone-diary/mirrors.toml"
DEFAULT_STATE = Path.home() / ".local/state/phone-diary/mirrors.json"
DEFAULT_PACKAGE = "com.jeffers.phonediary"
HTTP_TIMEOUT = 60
# Files whose bytes are the signed identity. Published in this order, with entry.jar
# last: a client reads it first and then fetches what it names.
ENTRY_LAST = ("entry.json", "entry.jar")
INDEX_LAST = ("index-v2.json",)


class MirrorError(RuntimeError):
    """A precondition or the origin repository itself failed verification."""


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def sha256_bytes(payload: bytes) -> str:
    return hashlib.sha256(payload).hexdigest()


def run(
    command: list[str],
    *,
    cwd: Path | None = None,
    timeout: int = 600,
    check: bool = True,
) -> subprocess.CompletedProcess[str]:
    result = subprocess.run(
        command,
        cwd=str(cwd) if cwd else None,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        timeout=timeout,
    )
    if check and result.returncode != 0:
        raise MirrorError(
            f"command failed ({result.returncode}): {' '.join(command)}\n"
            f"{result.stdout[-1500:]}{result.stderr[-1500:]}"
        )
    return result


# ------------------------------------------------------------------------ config


@dataclass
class Mirror:
    name: str
    kind: str
    base_url: str = ""
    path: str = ""
    remote: str = ""
    repo: str = ""
    branch: str = "gh-pages"

    @property
    def target(self) -> str:
        return self.base_url or self.path or self.remote or self.repo


@dataclass
class Config:
    repo_root: Path
    state: Path
    package: str
    mirrors: list[Mirror]


def load_config(config_path: Path | None, repo_root: Path | None, state: Path | None) -> Config:
    path = config_path or Path(os.environ.get("PD_MIRROR_CONFIG") or DEFAULT_CONFIG)
    data: dict[str, Any] = {}
    if path.is_file():
        data = tomllib.loads(path.read_text(encoding="utf-8"))
    elif config_path:
        raise MirrorError(f"mirror config not found: {path}")
    repo = data.get("repo", {})
    mirrors = []
    for entry in data.get("mirrors", []):
        kind = entry.get("kind", "")
        if kind not in ("dir", "rclone", "git"):
            raise MirrorError(f"mirror {entry.get('name')!r} has unknown kind {kind!r}")
        mirrors.append(
            Mirror(
                name=entry.get("name") or kind,
                kind=kind,
                base_url=entry.get("base_url", ""),
                path=entry.get("path", ""),
                remote=entry.get("remote", ""),
                repo=entry.get("repo", ""),
                branch=entry.get("branch", "gh-pages"),
            )
        )
    return Config(
        repo_root=Path(repo_root or repo.get("root") or DEFAULT_REPO_ROOT).expanduser(),
        state=Path(state or repo.get("state") or DEFAULT_STATE).expanduser(),
        package=repo.get("package") or DEFAULT_PACKAGE,
        mirrors=mirrors,
    )


# ------------------------------------------------------------------------ origin


@dataclass
class Origin:
    repo_root: Path
    entry_jar: Path
    entry: dict[str, Any]
    index_name: str
    index_path: Path
    index: dict[str, Any]
    files: dict[str, tuple[str, int]]  # "/x.apk" -> (sha256, size)


def verify_entry_jar(jar: Path) -> dict[str, Any]:
    """The signed envelope: JAR signature valid, and entry.json readable from it."""
    if not jar.is_file():
        raise MirrorError(f"missing {jar}")
    verification = run(["jarsigner", "-verify", str(jar)], check=False)
    output = verification.stdout + verification.stderr
    if "jar verified" not in output:
        raise MirrorError(f"{jar} is not a valid signed entry.jar:\n{output.strip()[:800]}")
    try:
        with zipfile.ZipFile(jar) as archive:
            if "entry.json" not in archive.namelist():
                raise MirrorError(f"{jar} does not contain entry.json")
            return json.loads(archive.read("entry.json"))
    except (zipfile.BadZipFile, json.JSONDecodeError) as error:
        raise MirrorError(f"{jar} is not a readable entry.jar: {error}") from error


def verify_origin(repo_root: Path, require_signer: str | None = None) -> Origin:
    """Verify the local repository the way a client would, before mirroring it."""
    repo = repo_root / "repo"
    entry_jar = repo / "entry.jar"
    entry = verify_entry_jar(entry_jar)
    index = entry.get("index") or {}
    index_name = index.get("name") or ""
    if not index_name.startswith("/"):
        raise MirrorError(f"entry.json names no index: {entry.get('index')!r}")
    index_path = repo / index_name.lstrip("/")
    if not index_path.is_file():
        raise MirrorError(f"entry.json names {index_name}, which does not exist")
    payload = index_path.read_bytes()
    digest, size = sha256_bytes(payload), len(payload)
    if digest != index.get("sha256") or size != index.get("size"):
        raise MirrorError(
            f"{index_path.name} does not match entry.json "
            f"(sha256 {digest[:16]}… != {str(index.get('sha256'))[:16]}…, {size} != {index.get('size')})"
        )
    document = json.loads(payload)
    files: dict[str, tuple[str, int]] = {}
    for package, record in (document.get("packages") or {}).items():
        for version_id, version in (record.get("versions") or {}).items():
            spec = version.get("file") or {}
            name = spec.get("name") or ""
            if not name.startswith("/"):
                raise MirrorError(f"{package} {version_id} has no file name")
            files[name] = ((spec.get("sha256") or "").lower(), int(spec.get("size") or -1))
            if require_signer:
                manifest = version.get("manifest") or {}
                signers = [value.lower() for value in (manifest.get("signer") or {}).get("sha256", [])]
                if require_signer.lower() not in signers:
                    raise MirrorError(
                        f"{name} is signed by {signers or 'nothing'}, not the pinned {require_signer}"
                    )
    icon = ((document.get("repo") or {}).get("icon") or {}).get("en-US") or {}
    if icon.get("name"):
        files[icon["name"]] = ((icon.get("sha256") or "").lower(), int(icon.get("size") or -1))

    for name, (expected, expected_size) in files.items():
        path = repo / name.lstrip("/")
        if not path.is_file():
            raise MirrorError(f"index names {name}, which is missing from the repository")
        actual_size = path.stat().st_size
        if actual_size != expected_size:
            raise MirrorError(f"{name} is {actual_size} bytes, index says {expected_size}")
        actual = sha256_file(path)
        if actual != expected:
            raise MirrorError(f"{name} has sha256 {actual[:16]}…, index says {expected[:16]}…")
    return Origin(
        repo_root=repo_root,
        entry_jar=entry_jar,
        entry=entry,
        index_name=index_name,
        index_path=index_path,
        index=document,
        files=files,
    )


# -------------------------------------------------------------------- publish plan


@dataclass
class Published:
    name: str  # "/com.jeffers.phonediary_123.apk"
    path: Path
    sha256: str
    size: int

    @property
    def key(self) -> str:
        return self.name.lstrip("/")


def publish_plan(origin: Origin) -> list[Published]:
    """Every file under repo/, ordered so entry.jar is the last thing written."""
    root = origin.repo_root / "repo"
    plan = []
    for path in sorted(root.rglob("*")):
        if not path.is_file():
            continue
        name = "/" + path.relative_to(root).as_posix()
        plan.append(Published(name=name, path=path, sha256=sha256_file(path),
                              size=path.stat().st_size))

    def rank(item: Published) -> tuple[int, str]:
        leaf = item.name.rsplit("/", 1)[-1]
        if leaf == "entry.jar":
            return (3, item.name)
        if leaf in ENTRY_LAST:
            return (2, item.name)
        if leaf in INDEX_LAST:
            return (1, item.name)
        return (0, item.name)

    return sorted(plan, key=rank)


# ------------------------------------------------------------------------ targets


@dataclass
class SyncResult:
    mirror: str
    kind: str
    target: str
    status: str = "ok"
    changed: int = 0
    verified: int = 0
    error: str = ""

    def as_dict(self) -> dict[str, Any]:
        return {
            "mirror": self.mirror,
            "kind": self.kind,
            "target": self.target,
            "status": self.status,
            "changed": self.changed,
            "verified": self.verified,
            "error": self.error,
        }


def _copy_atomically(source: Path, destination: Path) -> None:
    destination.parent.mkdir(parents=True, exist_ok=True)
    temporary = destination.with_name(f".{destination.name}.{os.getpid()}.tmp")
    try:
        shutil.copyfile(source, temporary)
        with temporary.open("rb") as handle:
            os.fsync(handle.fileno())
        os.replace(temporary, destination)
    finally:
        temporary.unlink(missing_ok=True)


def sync_dir(mirror: Mirror, plan: list[Published], result: SyncResult) -> None:
    if not mirror.path:
        raise MirrorError(f"mirror {mirror.name} has no path")
    root = Path(mirror.path).expanduser()
    for item in plan:
        destination = root / item.key
        if destination.is_file() and sha256_file(destination) == item.sha256:
            continue
        _copy_atomically(item.path, destination)
        result.changed += 1
    verified = 0
    for item in plan:
        destination = root / item.key
        if not destination.is_file() or sha256_file(destination) != item.sha256:
            raise MirrorError(f"{item.name} did not survive the copy to {root}")
        verified += 1
    result.verified = verified


def sync_rclone(mirror: Mirror, plan: list[Published], result: SyncResult, repo_root: Path) -> None:
    if not mirror.remote:
        raise MirrorError(f"mirror {mirror.name} has no remote")
    listing = run(["rclone", "lsjson", "--hash", "-R", mirror.remote], timeout=900, check=False)
    remote_state: dict[str, str] = {}
    if listing.returncode == 0 and listing.stdout.strip():
        for row in json.loads(listing.stdout):
            remote_state[row["Path"]] = (row.get("Hashes") or {}).get("sha256", "")
    for item in plan:
        if remote_state.get(item.key) == item.sha256:
            continue
        run(["rclone", "copyto", str(item.path), f"{mirror.remote}/{item.key}"], timeout=1800)
        result.changed += 1
    # `rclone check` re-reads the remote and compares hashes: a copy that was accepted
    # but not stored (quota, eventual consistency, a proxy that truncated it) fails here.
    check = run(["rclone", "check", "--checksum", "--one-way",
                 str(repo_root / "repo"), mirror.remote], timeout=3600, check=False)
    if check.returncode != 0:
        raise MirrorError(f"rclone check failed for {mirror.remote}:\n{check.stdout[-1500:]}{check.stderr[-1500:]}")
    result.verified = len(plan)


def sync_git(mirror: Mirror, plan: list[Published], result: SyncResult, work: Path,
             repo_root: Path) -> None:
    if not mirror.repo:
        raise MirrorError(f"mirror {mirror.name} has no repo")
    branch = mirror.branch

    def clone(destination: Path) -> bool:
        probe = run(["git", "ls-remote", "--heads", mirror.repo, branch], check=False)
        if probe.returncode != 0:
            raise MirrorError(f"cannot read {mirror.repo}: {probe.stderr.strip()[:400]}")
        if not probe.stdout.strip():
            return False
        run(["git", "clone", "--quiet", "--depth", "1", "--branch", branch,
             mirror.repo, str(destination)], timeout=1800)
        return True

    checkout = work / f"git-{mirror.name}"
    if checkout.exists():
        shutil.rmtree(checkout)
    if not clone(checkout):
        run(["git", "init", "--quiet", str(checkout)])
        run(["git", "-C", str(checkout), "checkout", "--quiet", "--orphan", branch])
        run(["git", "-C", str(checkout), "remote", "add", "origin", mirror.repo])

    for item in plan:
        destination = checkout / item.key
        if destination.is_file() and sha256_file(destination) == item.sha256:
            continue
        _copy_atomically(item.path, destination)
        result.changed += 1

    run(["git", "-C", str(checkout), "add", "-A"])
    staged = run(["git", "-C", str(checkout), "diff", "--cached", "--name-only"], check=False)
    if staged.stdout.strip():
        identity = ["-c", f"user.name={os.environ.get('GIT_AUTHOR_NAME', 'fdroid-mirror')}",
                    "-c", f"user.email={os.environ.get('GIT_AUTHOR_EMAIL', 'fdroid-mirror@localhost')}"]
        run(["git", *identity, "-C", str(checkout), "commit", "--quiet",
             "-m", f"publish from entry.jar {(repo_root / 'repo/entry.jar').stat().st_size}"
                   f" bytes, {len(plan)} files"])
    run(["git", "-C", str(checkout), "push", "--quiet", "origin", f"HEAD:{branch}"], timeout=1800)

    # Read the branch back from the remote: the commit that was pushed, not the one in
    # the working copy, is what a mirror serves.
    verify = work / f"verify-{mirror.name}"
    if verify.exists():
        shutil.rmtree(verify)
    run(["git", "clone", "--quiet", "--depth", "1", "--branch", branch,
         mirror.repo, str(verify)], timeout=1800)
    verified = 0
    for item in plan:
        destination = verify / item.key
        if not destination.is_file() or sha256_file(destination) != item.sha256:
            raise MirrorError(f"{item.name} is not on {branch} after the push")
        verified += 1
    result.verified = verified
    shutil.rmtree(verify, ignore_errors=True)


# ------------------------------------------------------------------------- sync


def sync(config: Config, only: str | None = None, keep: bool = False,
         require_signer: str | None = None) -> int:
    origin = verify_origin(config.repo_root, require_signer)
    plan = publish_plan(origin)
    print(f"origin:  {config.repo_root}")
    print(f"index:   {origin.index_name} sha256={sha256_file(origin.index_path)[:16]}… "
          f"({len(plan)} files)")
    if not config.mirrors:
        print("no mirrors configured; nothing to publish")
        return 0
    results: list[SyncResult] = []
    work = Path(tempfile.mkdtemp(prefix="pd-mirror-", dir=os.environ.get("TMPDIR") or None))
    try:
        for mirror in config.mirrors:
            if only and mirror.name != only:
                continue
            result = SyncResult(mirror=mirror.name, kind=mirror.kind, target=mirror.target)
            try:
                if mirror.kind == "dir":
                    sync_dir(mirror, plan, result)
                elif mirror.kind == "rclone":
                    sync_rclone(mirror, plan, result, config.repo_root)
                elif mirror.kind == "git":
                    sync_git(mirror, plan, result, work, config.repo_root)
            except (MirrorError, subprocess.TimeoutExpired, OSError) as error:
                result.status = "failed"
                result.error = str(error)[:1200]
            results.append(result)
            print(f"  {result.status:<6} {result.mirror:<12} {result.kind:<7} "
                  f"{result.changed} changed, {result.verified} verified"
                  + (f" — {result.error}" if result.error else ""))
    finally:
        if keep:
            print(f"kept:    {work}")
        else:
            shutil.rmtree(work, ignore_errors=True)

    record = {
        "generated_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "repo": str(config.repo_root),
        "entry_jar_sha256": sha256_file(origin.entry_jar),
        "index": origin.index_name,
        "index_sha256": sha256_file(origin.index_path),
        "files": len(plan),
        "mirrors": [result.as_dict() for result in results],
    }
    config.state.parent.mkdir(parents=True, exist_ok=True)
    config.state.write_text(json.dumps(record, indent=2) + "\n", encoding="utf-8")
    print(f"state:   {config.state}")
    failed = [result for result in results if result.status != "ok"]
    return 1 if failed else 0


# -------------------------------------------------------------------- failover


@dataclass
class Health:
    mirror: str
    target: str
    healthy: bool = False
    entry: bool = False
    index: bool = False
    checked: int = 0
    failed: int = 0
    error: str = ""

    def as_dict(self) -> dict[str, Any]:
        return {
            "mirror": self.mirror,
            "target": self.target,
            "healthy": self.healthy,
            "entry_jar": self.entry,
            "index": self.index,
            "artifacts_checked": self.checked,
            "artifacts_failed": self.failed,
            "error": self.error,
        }


def _fetch(url: str, *, head: bool = False) -> bytes:
    request = urllib.request.Request(url, method="HEAD" if head else "GET")
    request.add_header("Cache-Control", "no-cache")
    request.add_header("Pragma", "no-cache")
    request.add_header("User-Agent", "phone-diary-mirror-check/1")
    with urllib.request.urlopen(request, timeout=HTTP_TIMEOUT) as response:
        return b"" if head else response.read()


def _base_path(base: str) -> str:
    """A `file://` base is a directory, not a URL to fetch."""
    return base[7:] if base.startswith("file://") else base


def _read(base: str, name: str, *, head: bool = False) -> bytes:
    base = _base_path(base)
    if base.startswith(("http://", "https://")):
        return _fetch(urllib.parse.urljoin(base.rstrip("/") + "/", name), head=head)
    path = Path(base).expanduser() / name
    if head:
        if not path.is_file():
            raise MirrorError(f"{path} does not exist")
        return b""
    return path.read_bytes()


def _size(base: str, name: str) -> int:
    base = _base_path(base)
    if base.startswith(("http://", "https://")):
        request = urllib.request.Request(urllib.parse.urljoin(base.rstrip("/") + "/", name), method="HEAD")
        request.add_header("Cache-Control", "no-cache")
        request.add_header("User-Agent", "phone-diary-mirror-check/1")
        with urllib.request.urlopen(request, timeout=HTTP_TIMEOUT) as response:
            length = response.headers.get("Content-Length")
            if length is None:
                raise MirrorError(f"{name} has no Content-Length")
            return int(length)
    path = Path(base).expanduser() / name
    if not path.is_file():
        raise MirrorError(f"{path} does not exist")
    return path.stat().st_size


def probe(mirror: Mirror, package: str, downloads: int) -> Health:
    health = Health(mirror=mirror.name, target=mirror.target)
    base = mirror.base_url or mirror.path
    if not base:
        health.error = "no base_url or path to read back from"
        return health
    try:
        with tempfile.TemporaryDirectory(prefix="pd-mirror-probe-") as scratch:
            jar = Path(scratch) / "entry.jar"
            jar.write_bytes(_read(base, "entry.jar"))
            entry = verify_entry_jar(jar)
            health.entry = True
            index = entry.get("index") or {}
            name = (index.get("name") or "").lstrip("/")
            payload = _read(base, name)
            if sha256_bytes(payload) != index.get("sha256") or len(payload) != index.get("size"):
                raise MirrorError(f"{name} does not match the signed entry.json")
            health.index = True
            document = json.loads(payload)

            # Download and hash the newest versions of the package under test — the
            # ones a client will actually install — and size-check everything else.
            # A full download of every historical APK would be hundreds of megabytes
            # per mirror for a check that proves nothing more about the chain.
            newest = sorted(
                [
                    version
                    for version in (((document.get("packages") or {}).get(package) or {})
                                    .get("versions") or {}).values()
                    if version.get("file")
                ],
                key=lambda version: int((version.get("manifest") or {}).get("versionCode") or 0),
                reverse=True,
            )
            download_names = {row["file"]["name"].lstrip("/") for row in newest[:max(downloads, 0)]}

            for record in (document.get("packages") or {}).values():
                for version in (record.get("versions") or {}).values():
                    spec = version.get("file") or {}
                    target = (spec.get("name") or "").lstrip("/")
                    if not target:
                        continue
                    expected = (spec.get("sha256") or "").lower()
                    expected_size = int(spec.get("size") or -1)
                    if target in download_names:
                        actual = sha256_bytes(_read(base, target))
                        if actual != expected:
                            health.failed += 1
                            raise MirrorError(f"{target} has sha256 {actual[:16]}…, index says {expected[:16]}…")
                    elif _size(base, target) != expected_size:
                        health.failed += 1
                        raise MirrorError(f"{target} is not {expected_size} bytes on the mirror")
                    health.checked += 1
            icon = ((document.get("repo") or {}).get("icon") or {}).get("en-US") or {}
            if icon.get("name"):
                icon_name = icon["name"].lstrip("/")
                if sha256_bytes(_read(base, icon_name)) != (icon.get("sha256") or "").lower():
                    health.failed += 1
                    raise MirrorError(f"{icon_name} does not match the index")
                health.checked += 1
        health.healthy = True
    except (MirrorError, urllib.error.URLError, http.client.HTTPException,
            OSError, ValueError, KeyError) as error:
        health.error = str(error)[:600]
    return health


def check(config: Config, downloads: int, require_all: bool, json_path: Path | None = None) -> int:
    if not config.mirrors:
        print("no mirrors configured")
        return 2
    print(f"package: {config.package}  (full SHA-256 for the newest {downloads} versions)")
    healths = [probe(mirror, config.package, downloads) for mirror in config.mirrors]
    for health in healths:
        mark = "ok" if health.healthy else "FAIL"
        detail = f"{health.checked} artifacts" + (f", {health.failed} failed" if health.failed else "")
        print(f"  {mark:<5} {health.mirror:<12} {health.target:<48} {detail}"
              + (f" — {health.error}" if health.error else ""))
    healthy = [health for health in healths if health.healthy]
    status = 0 if healthy and (not require_all or len(healthy) == len(healths)) else 3
    if json_path:
        json_path.parent.mkdir(parents=True, exist_ok=True)
        json_path.write_text(
            json.dumps(
                {
                    "healthy": status == 0,
                    "checked_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
                    "package": config.package,
                    "mirrors": [health.as_dict() for health in healths],
                },
                indent=2,
            )
            + "\n",
            encoding="utf-8",
        )
    if status != 0 and require_all and healthy:
        print("FAILOVER: FAIL — a mirror is down and --require-all was given")
        return status
    if not healthy:
        print("FAILOVER: FAIL — no mirror serves a verifiable repository")
        return status
    ordering = ", ".join(health.mirror for health in healths)
    print(f"FAILOVER: PASS — {len(healthy)}/{len(healths)} mirrors verify "
          f"(preference order: {ordering})")
    return status


# --------------------------------------------------------------------------- CLI


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("command", choices=("sync", "check", "verify-origin"), nargs="?", default="sync")
    parser.add_argument("--config", help="mirror config (TOML); default $PD_MIRROR_CONFIG")
    parser.add_argument("--repo-root", help="fdroid-repo-public checkout")
    parser.add_argument("--state", help="where to write the mirror state record")
    parser.add_argument("--only", help="sync one mirror by name")
    parser.add_argument("--keep", action="store_true", help="keep the scratch directory")
    parser.add_argument("--downloads", type=int, default=2,
                        help="how many newest versions to download and hash fully")
    parser.add_argument("--require-all", action="store_true",
                        help="check fails when any mirror is unhealthy, not only when all are")
    parser.add_argument("--json", help="write the check result here")
    parser.add_argument("--require-signer", help="refuse an index whose APKs are signed by another key")
    args = parser.parse_args(argv)
    try:
        config = load_config(Path(args.config) if args.config else None,
                             Path(args.repo_root) if args.repo_root else None,
                             Path(args.state) if args.state else None)
        if args.command == "verify-origin":
            origin = verify_origin(config.repo_root, args.require_signer)
            print(f"origin:  {config.repo_root}")
            print(f"entry:   {origin.entry_jar} (signed, {origin.entry.get('timestamp')})")
            print(f"index:   {origin.index_name} ({len(origin.files)} files verified)")
            return 0
        if args.command == "check":
            return check(config, max(args.downloads, 0), args.require_all,
                         Path(args.json) if args.json else None)
        return sync(config, args.only, args.keep, args.require_signer)
    except MirrorError as error:
        print(f"error: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
