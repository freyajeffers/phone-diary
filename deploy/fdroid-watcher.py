#!/usr/bin/env python3
# Installed at ~/.local/bin/fdroid-watcher.py and run by fdroid-watcher.service.
# Source of truth is this file; copy it there, do not edit the installed copy in place.
"""
fdroid-watcher.py
Watches project build output dirs for new or rebuilt *.apk files, copies them
atomically into /home/freya/Projects/fdroid-repo-public/repo, and runs fdroid update.

How rebuilds/updates work:
- Uses inotifywait on close_write,create,moved_to under /home/freya/Projects.
- Ignores events inside /home/freya/Projects/fdroid-repo-public and ignores test APKs.
- Debounces rapid events per APK path and waits until file size is stable.
- Derives the package name and `versionCode` with `aapt` and archives each APK as
  `packageName_versionCode.apk`, preserving older versions in the native F-Droid repo.
- Replaces only an existing APK with the same package/versionCode when the hash changes.
- Runs `fdroid update --create-metadata --clean` so rebuilt APKs are always re-scanned.
"""

import hashlib
import os
import re
import shutil
import subprocess
import threading
import sys
import time
from pathlib import Path

WATCH_ROOTS = ["/home/freya/Projects"]
FDROID_ROOT = Path("/home/freya/Projects/fdroid-repo-public").resolve()
REPO_DIR = FDROID_ROOT / "repo"
MIN_STABLE_SECONDS = 2
POLL_INTERVAL = 15
DEBOUNCE_SECONDS = 3
# A mirror sync uploads the whole repository the first time and only changed files
# afterwards; an hour is generous for a remote bucket and still bounds the loop.
MIRROR_TIMEOUT_SECONDS = 3600

_last_processed: dict[str, tuple[float, str]] = {}


def log(*a, **kw):
    print(time.strftime("%Y-%m-%d %H:%M:%S"), *a, file=sys.stdout, **kw)
    sys.stdout.flush()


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


def stable_file(path: Path, wait_seconds=MIN_STABLE_SECONDS) -> bool:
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


def derive_dest_name(path: Path) -> str:
    parts = path.parts
    # Look for .../ <project> / <module> / build / outputs / apk / <variant...> / <file.apk>
    for idx in range(len(parts) - 3):
        if parts[idx : idx + 3] == ("build", "outputs", "apk"):
            project = parts[idx - 2] if idx >= 2 else parts[idx - 1]
            variant_parts = parts[idx + 3 : -1]
            variant = "-".join(variant_parts) if variant_parts else "default"
            return f"{project.lower()}-{variant.lower()}.apk"
    return f"{path.parent.name.lower()}-{path.name.lower()}"


def publish_apk(src: Path, dest_dir: Path, dest_name: str) -> tuple[Path | None, bool]:
    """Publish an APK as an independently owned file using an atomic replacement."""
    dest_dir.mkdir(parents=True, exist_ok=True)
    dest = dest_dir / dest_name
    src_hash = sha256_file(src)
    if dest.exists():
        try:
            if sha256_file(dest) == src_hash and dest.stat().st_ino != src.stat().st_ino:
                log("ALREADY-CURRENT", dest)
                return dest, False
        except FileNotFoundError:
            pass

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


def index_repo(repo_root: Path) -> bool:
    # --clean forces fdroidserver to re-read rebuilt APKs even if filename/mtime/versionCode match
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


def handle_apk(path: Path):
    # A debug build must never reach the repo. It carries the same applicationId as
    # the release and a different signature, so anyone who installed it could never
    # receive an update — the F-Droid client would fail with a signature mismatch and
    # the only fix is an uninstall.
    if "/debug/" in str(path) or path.name.endswith("-debug.apk"):
        log("SKIP", "debug build, not publishable:", path)
        return
    try:
        resolved = path.resolve()
    except FileNotFoundError:
        return
    if str(resolved).startswith(str(FDROID_ROOT)):
        return
    if "/build/outputs/apk/" not in str(resolved):
        return
    if "androidtest" in resolved.name.lower() or "androidtest" in str(resolved.parent).lower():
        log("SKIP", "test APK", resolved)
        return
    if "/.worktrees/" in str(resolved) or "/build/chat-extract/" in str(resolved):
        log("SKIP", "worktree/extract APK", resolved)
        return
    log("EVENT", "apk", resolved)
    if not stable_file(resolved):
        log("SKIP", "file disappeared or not stable", resolved)
        return
    try:
        apk_hash = sha256_file(resolved)
    except FileNotFoundError:
        return
    identity = apk_identity(resolved)
    if identity is None:
        return
    package_name, version_code = identity
    now = time.time()
    prev = _last_processed.get(str(resolved))
    if prev and prev[1] == apk_hash and (now - prev[0]) < DEBOUNCE_SECONDS:
        return
    _last_processed[str(resolved)] = (now, apk_hash)

    dest_name = f"{package_name}_{version_code}.apk"
    dest, changed = publish_apk(resolved, REPO_DIR, dest_name)
    if dest and changed:
        ok = index_repo(FDROID_ROOT)
        if ok:
            log("INDEXED", dest, f"sha256={apk_hash[:12]}")
            # The index is what a client reads; a mirror that is not updated with it
            # serves a repository that is one release behind without saying so.
            mirror_repo()
        else:
            log("INDEX-FAILED", dest)


LAST_INOTIFY_EVENT = [0.0]
_last_diag = [0.0]
STALE_AFTER_SECONDS = 3600


def poll_loop():
    """Runs alongside inotify, not instead of it.

    inotify is the fast path; this is the one that guarantees a build is not lost
    when the fast path silently stops delivering. It logs a heartbeat every cycle so
    "no output for five days" becomes visible in the journal instead of looking
    identical to "nothing happened".
    """
    seen: dict[Path, tuple[int, int, int]] = {}
    for root in WATCH_ROOTS:
        for dirpath, _, files in os.walk(root):
            if "/build/outputs/apk" not in dirpath:
                continue
            for f in files:
                if f.lower().endswith(".apk"):
                    p = Path(dirpath) / f
                    try:
                        st = p.stat()
                        seen[p] = (st.st_ino, st.st_size, st.st_mtime_ns)
                    except FileNotFoundError:
                        pass
    log("POLL", "baseline APKs:", len(seen))
    while True:
        scanned = 0
        for root in WATCH_ROOTS:
            for dirpath, _, files in os.walk(root):
                if "/build/outputs/apk" not in dirpath:
                    continue
                for f in files:
                    if not f.lower().endswith(".apk"):
                        continue
                    p = Path(dirpath) / f
                    try:
                        st = p.stat()
                    except FileNotFoundError:
                        continue
                    scanned += 1
                    key = (st.st_ino, st.st_size, st.st_mtime_ns)
                    if seen.get(p) != key:
                        seen[p] = key
                        handle_apk(p)
        # Heartbeat: one line per cycle. Cheap, and it is the difference between a
        # watcher that is working and one that has been dead for a week.
        log("POLL", f"scan ok apks={scanned}")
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
        # Build outputs live under build/outputs; everything else in these trees is
        # churn. Without this the process watches node_modules and .git lock files
        # and pays for it in memory and log volume.
        "--exclude",
        r"(^|/)(\.git|node_modules|\.gradle|\.hermes)(/|$)",
    ] + WATCH_ROOTS
    while True:
        # stderr is merged into stdout on purpose. Capturing it separately and never
        # reading it is what wedged this service for five days: inotifywait filled its
        # stderr pipe, blocked on the write, and stopped delivering events while the
        # process still looked healthy.
        p = subprocess.Popen(
            cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, bufsize=1
        )
        log("INOTIFY", "started pid=", p.pid)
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


def main():
    REPO_DIR.mkdir(parents=True, exist_ok=True)

    # Both paths run at once. handle_apk is idempotent (content hash + hardlink
    # comparison), so a build seen twice costs nothing; a build seen by neither is
    # the failure this change exists to prevent.
    threading.Thread(target=poll_loop, name="poll", daemon=True).start()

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
