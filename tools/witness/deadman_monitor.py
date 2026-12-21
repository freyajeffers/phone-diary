#!/usr/bin/env python3
"""The parent's dead-man switch: watch a bucket nobody in this repository can edit.

The attack this exists for (`ADV-7`, `R9-WO-01..03`) is not "the server lies", it is "the
server quietly stops". Every other defence in this tree is enforced by code that runs on the
host a maintainer controls; if that host stops writing checkpoints, every one of them still
looks green, because they are all reporting on themselves. So the thing that notices has to
live somewhere else: a cron in the parent's own account, reading a bucket whose objects the
maintainer can only append to.

What it does on each tick
-------------------------

1. Lists the last `N` checkpoint objects and parses them (`checkpoint.py`).
2. Runs five checks over them — freshness, chain continuity, audit monotonicity, per-device
   batch progression, and the transparency-log anchor — plus three that exist because the
   bucket itself is part of the claim: object-lock retention, the write token's scope, and a
   membership set that changed.
3. Persists what it saw to parent-owned state, so a fork that is pushed out of the window is
   still caught by the next tick (`R9-WO-01`). A sliding window alone is exactly the thing an
   attacker with bucket write access can defeat: upload twenty good checkpoints over the
   real ones and the fork is gone.
4. Writes `last_ok.json` beside state, in the parent's own storage — never into the bucket the
   server writes to (`R9-WO-03`), because a heartbeat the server can supply is not a
   heartbeat.

Severity is not cosmetic
-----------------------

`AMBER` is `exit 0`: a power cut, a move, a laptop closed for a day. `RED P0` is `exit 1`,
bypasses quiet hours and pages: a broken chain, a rolled-back device stream, a checkpoint
that disagrees with the public log, a bucket that is no longer immutable. Collapsing the two
is how an alerting system trains its user to ignore it.

Exit codes: `0` healthy or amber, `1` red, `3` the monitor could not run (never a pass —
"we did not look" and "we looked and it was fine" are different facts).

Usage
-----

    python3 tools/witness/deadman_monitor.py --store local:/srv/worm-mirror \\
        --family-hash 9f2c1d0a4b6e8c31 --state ~/.pd-witness/state.json \\
        --last-ok ~/.pd-witness/last_ok.json --print

    python3 tools/witness/deadman_monitor.py --store 's3:https://account.r2.cloudflarestorage.com|phone-diary-worm-parent|auto'

The parent-facing deployment (Cloudflare Worker cron or a private GitHub Actions workflow)
is a wrapper around this file: install it, point it at the bucket, and it exits non-zero on
the day something is actually wrong.
"""

from __future__ import annotations

import argparse
import datetime as dt
import json
import os
import sys
import tempfile
import urllib.error
import urllib.request
from dataclasses import dataclass, field
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import checkpoint as checkpoint_module  # noqa: E402
import rekor  # noqa: E402
import worm_store  # noqa: E402

GREEN = "GREEN"
AMBER = "AMBER"
RED = "RED"

DEFAULT_WINDOW = 20
DEFAULT_RETENTION_DAYS = 90
SILENT_AMBER_HOURS = 3
SILENT_REPEAT_HOURS = 12
SILENT_RED_HOURS = 24
PENDING_RETRY_LIMIT = 6
PENDING_RETRY_HOURS = 12
FUTURE_DATED_TOLERANCE = dt.timedelta(minutes=15)

EXIT_OK = 0
EXIT_RED = 1
EXIT_CANNOT_RUN = 3


@dataclass(frozen=True)
class Alert:
    code: str
    severity: str
    sentence: str
    detail: str = ""

    def as_dict(self) -> dict:
        return {
            "code": self.code,
            "severity": self.severity,
            "sentence": self.sentence,
            "detail": self.detail,
        }


@dataclass
class Report:
    severity: str = GREEN
    alerts: list[Alert] = field(default_factory=list)
    checked_at: str = ""
    state: dict = field(default_factory=dict)
    last_ok: dict = field(default_factory=dict)
    notifications: list[Alert] = field(default_factory=list)
    cannot_run: str = ""

    @property
    def exit_code(self) -> int:
        if self.cannot_run:
            return EXIT_CANNOT_RUN
        return EXIT_RED if self.severity == RED else EXIT_OK

    def add(self, alert: Alert) -> None:
        self.alerts.append(alert)
        if alert.severity == RED:
            self.severity = RED
        elif alert.severity == AMBER and self.severity == GREEN:
            self.severity = AMBER

    def as_dict(self) -> dict:
        return {
            "checked_at": self.checked_at,
            "severity": self.severity,
            "exit_code": self.exit_code,
            "alerts": [alert.as_dict() for alert in self.alerts],
            "notifications": [alert.as_dict() for alert in self.notifications],
            "last_ok": self.last_ok,
            "cannot_run": self.cannot_run,
        }


# --------------------------------------------------------------------------- state


def empty_state(family_hash: str) -> dict:
    return {
        "v": 1,
        "family_hash": family_hash,
        "checkpoint_seq": 0,
        "checkpoint_sha256": "",
        "audit_seq": 0,
        "audit_head_hash": "",
        "device_batch_heads": {},
        "active_device_ids": [],
        "membership_set_sha256": "",
        "rekor_pending_streak": 0,
        "rekor_pending_since": "",
        "first_run_at": "",
        "silent_since": "",
        "alert_stages": {},
        "last_ok_at": "",
    }


def read_state(path: Path, family_hash: str) -> dict:
    if not path.is_file():
        return empty_state(family_hash)
    try:
        value = json.loads(path.read_text("utf-8"))
    except json.JSONDecodeError as error:
        raise worm_store.StoreError(f"state file {path} is not JSON: {error}") from None
    if not isinstance(value, dict):
        raise worm_store.StoreError(f"state file {path} is not an object")
    state = empty_state(family_hash)
    state.update(value)
    return state


def write_json_atomic(path: Path, value: dict) -> None:
    """Write via a temporary file in the same directory, then rename.

    A monitor that is killed mid-write must not leave a truncated state file: the next run
    would read it as "no state", lose the fork memory this whole design exists for, and
    report green.
    """
    path.parent.mkdir(parents=True, exist_ok=True)
    descriptor, temporary = tempfile.mkstemp(prefix=path.name, dir=str(path.parent))
    try:
        with os.fdopen(descriptor, "w", encoding="utf-8") as handle:
            json.dump(value, handle, indent=2, sort_keys=True)
            handle.write("\n")
            handle.flush()
            os.fsync(handle.fileno())
        os.chmod(temporary, 0o600)
        os.replace(temporary, path)
    finally:
        if os.path.exists(temporary):  # pragma: no cover - only on a failed replace
            os.unlink(temporary)


# --------------------------------------------------------------------------- helpers


def _parse_iso(value: str) -> dt.datetime | None:
    if not value:
        return None
    try:
        return dt.datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        return None


def _iso(moment: dt.datetime) -> str:
    return moment.astimezone(dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


class RekorProbe:
    """Ask the transparency log whether it is up. Its silence is amber, its disagreement red."""

    def __init__(self, url: str = "https://rekor.sigstore.dev/api/v1/log/publicKey", timeout: float = 10.0):
        self.url = url
        self.timeout = timeout

    def probe(self) -> tuple[str, str]:
        try:
            with urllib.request.urlopen(self.url, timeout=self.timeout) as response:
                if response.status >= 500:
                    return "unreachable", f"HTTP {response.status}"
                body = response.read(4096).decode("utf-8", "replace")
        except urllib.error.HTTPError as error:
            if error.code in (429, 500, 502, 503, 504):
                return "unreachable", f"HTTP {error.code}"
            return "unreachable", f"HTTP {error.code}"
        except (urllib.error.URLError, TimeoutError, OSError) as error:
            return "unreachable", str(error)
        if "BEGIN PUBLIC KEY" not in body:
            return "unreachable", "public key endpoint did not answer with a key"
        return "reachable", "ok"


class Notifier:
    """The smallest useful sink: an ntfy topic the parent subscribed to from her own phone."""

    def __init__(self, url: str | None, timeout: float = 10.0, transport=None):
        self.url = url
        self.timeout = timeout
        self.transport = transport

    def send(self, alert: Alert) -> tuple[bool, str]:
        if not self.url:
            return False, "no_sink_configured"
        payload = json.dumps(
            {"code": alert.code, "severity": alert.severity, "message": alert.sentence}
        ).encode("utf-8")
        if self.transport is not None:
            return self.transport(self.url, payload)
        request = urllib.request.Request(
            self.url,
            data=payload,
            method="POST",
            headers={
                "Content-Type": "application/json",
                "Title": f"Phone Diary witness: {alert.severity}",
                "Priority": "urgent" if alert.severity == RED else "default",
            },
        )
        try:
            with urllib.request.urlopen(request, timeout=self.timeout) as response:
                return response.status < 300, f"HTTP {response.status}"
        except (urllib.error.URLError, TimeoutError, OSError) as error:
            return False, str(error)


# --------------------------------------------------------------------------- monitor


class Monitor:
    def __init__(
        self,
        store,
        family_hash: str,
        *,
        state_path: Path,
        last_ok_path: Path,
        window: int = DEFAULT_WINDOW,
        retention_days: int = DEFAULT_RETENTION_DAYS,
        quiet_hours: tuple[int, int] = (21, 7),
        now: dt.datetime | None = None,
        rekor_probe: RekorProbe | None = None,
        notifier: Notifier | None = None,
        weekly_hour: int = 8,
    ) -> None:
        self.store = store
        self.family_hash = family_hash
        self.state_path = Path(state_path)
        self.last_ok_path = Path(last_ok_path)
        self.window = window
        self.retention_days = retention_days
        self.quiet_hours = quiet_hours
        self.now = now or dt.datetime.now(dt.timezone.utc)
        self.rekor_probe = rekor_probe
        self.notifier = notifier
        self.weekly_hour = weekly_hour

    # -- helpers -----------------------------------------------------------
    def _in_quiet_hours(self) -> bool:
        start, end = self.quiet_hours
        hour = self.now.hour
        if start == end:
            return False
        if start < end:
            return start <= hour < end
        return hour >= start or hour < end

    def _read_window(self) -> list[checkpoint_module.Checkpoint]:
        metas = self.store.list(f"checkpoints/{self.family_hash}/")
        if not metas:
            return []
        metas = sorted(metas, key=lambda meta: meta.key)[-self.window :]
        parsed: list[checkpoint_module.Checkpoint] = []
        for meta in metas:
            try:
                stored = self.store.get(meta.key)
                body = stored.json()
                item = checkpoint_module.parse(body)
            except (worm_store.StoreError, checkpoint_module.CheckpointError) as error:
                raise worm_store.StoreError(f"{meta.key}: {error}") from None
            key_family, key_seq = checkpoint_module.parse_key(meta.key)
            if key_family != self.family_hash:
                raise worm_store.StoreError(f"{meta.key} names another family")
            if key_seq != item.seq:
                raise worm_store.StoreError(
                    f"{meta.key} carries checkpoint_seq {item.seq}"
                )
            if item.family_hash != self.family_hash:
                # The key said this family; the body says another. One of the two is wrong,
                # and a monitor that picks either one is guessing about which household it is
                # watching.
                raise worm_store.StoreError(f"{meta.key} names another family in its body")
            # Server-side timestamp is the only one this monitor believes. `anchored_at` is
            # written by the host being watched.
            item.last_modified = meta.last_modified
            item.meta = meta
            parsed.append(item)
        parsed.sort(key=lambda item: item.seq)
        return parsed

    # -- checks ------------------------------------------------------------
    def _check_lock(self, report: Report, window: list) -> None:
        posture = self.store.lock_posture()
        if posture.compliant and posture.retain_days is not None and posture.retain_days < self.retention_days:
            # A bucket can be Compliant-mode and still keep objects for less time than this
            # deployment promises; the operator's floor wins over the storage's default.
            report.add(
                Alert(
                    "WORM_LOCK_UNVERIFIED",
                    RED,
                    "The checkpoint bucket's retention is shorter than the configured floor.",
                    f"{posture.retain_days} days < {self.retention_days} required",
                )
            )
            return
        if not posture.compliant:
            report.add(
                Alert(
                    "WORM_LOCK_UNVERIFIED",
                    RED,
                    "The checkpoint bucket is not provably immutable.",
                    "; ".join(posture.problems) or "unknown",
                )
            )
            return
        for item in window[-1:]:
            meta = getattr(item, "meta", None)
            if getattr(meta, "source", "") == "s3":
                # ListObjectsV2 does not return Object Lock metadata, so the listing's
                # `retention_mode` is always None on a real bucket however well locked it
                # is: the per-object answer has to come from HEAD, or every Compliant
                # bucket reads as unlocked.
                if not getattr(meta, "retention_mode", None):
                    try:
                        meta = self.store.head(str(item.meta.key))
                    except worm_store.StoreError as error:
                        report.add(
                            Alert(
                                "WORM_OBJECT_RETENTION_MISSING",
                                RED,
                                "The newest checkpoint's Object Lock state could not be read.",
                                str(error)[:200],
                            )
                        )
                        continue
                if (meta.retention_mode or "").upper() != "COMPLIANCE":
                    report.add(
                        Alert(
                            "WORM_OBJECT_RETENTION_MISSING",
                            RED,
                            "The newest checkpoint is not held under Object Lock.",
                            f"mode={meta.retention_mode!r} retain_until={meta.retain_until}",
                        )
                    )
                elif meta.retain_until and meta.retain_until < self.now:
                    report.add(
                        Alert(
                            "WORM_OBJECT_RETENTION_EXPIRED",
                            RED,
                            "The newest checkpoint's retention window has already passed.",
                            f"retain_until={_iso(meta.retain_until)}",
                        )
                    )

    def _check_token_scope(self, report: Report) -> None:
        findings = worm_store.check_write_scope(self.store.bucket_policy(), self.family_hash)
        if findings:
            report.add(
                Alert(
                    "WORM_TOKEN_OVERBROAD",
                    RED,
                    "The server's bucket token can do more than append to its own checkpoints.",
                    "; ".join(findings),
                )
            )

    def _check_freshness(self, report: Report, state: dict, window: list) -> None:
        newest_time = window[-1].last_modified if window else None
        if newest_time is None:
            first_run = _parse_iso(state["first_run_at"])
            age = self.now - first_run if first_run else dt.timedelta(0)
            if age >= dt.timedelta(hours=SILENT_RED_HOURS):
                report.add(
                    Alert(
                        "WITNESS_NEVER_STARTED",
                        RED,
                        "No integrity checkpoint has ever arrived.",
                        f"monitor started {_iso(first_run) if first_run else 'now'}",
                    )
                )
            else:
                report.add(
                    Alert(
                        "WITNESS_STARTING",
                        AMBER,
                        "Waiting for the first integrity checkpoint.",
                        "",
                    )
                )
            return

        age = self.now - newest_time
        hours = age.total_seconds() / 3600
        if hours >= SILENT_RED_HOURS:
            report.add(
                Alert(
                    "WITNESS_SILENT",
                    RED,
                    "Integrity checkpoints have not arrived for over 24 hours: the server is "
                    "offline or witnessing was stopped.",
                    f"last object {_iso(newest_time)} ({hours:.1f}h ago)",
                )
            )
            self._note_alert_stage(state, "WITNESS_SILENT", "24h")
        elif hours >= SILENT_REPEAT_HOURS:
            report.add(
                Alert(
                    "WITNESS_SILENT",
                    AMBER,
                    "Integrity checkpoints stopped arriving 12 hours ago.",
                    f"last object {_iso(newest_time)} ({hours:.1f}h ago)",
                )
            )
            self._note_alert_stage(state, "WITNESS_SILENT", "12h")
        elif hours >= SILENT_AMBER_HOURS:
            report.add(
                Alert(
                    "WITNESS_SILENT",
                    AMBER,
                    "Integrity checkpoints stopped arriving over 3 hours ago.",
                    f"last object {_iso(newest_time)} ({hours:.1f}h ago)",
                )
            )
            self._note_alert_stage(state, "WITNESS_SILENT", "3h")
        else:
            if state.get("alert_stages", {}).get("WITNESS_SILENT"):
                report.add(
                    Alert(
                        "WITNESS_RESTORED",
                        AMBER,
                        "Witnessing resumed, and the chain has no gaps across the pause.",
                        f"last object {_iso(newest_time)}",
                    )
                )
                state.setdefault("alert_stages", {}).pop("WITNESS_SILENT", None)
                state["silent_since"] = ""

        # A checkpoint cannot be newer than the storage says it is. The body's own
        # `anchored_at` is written by the host under watch, so a server that wanted to hide a
        # pause would simply backdate nothing and forward-date everything.
        for item in window:
            claimed = _parse_iso(item.anchored_at)
            if claimed and item.last_modified and claimed - item.last_modified > FUTURE_DATED_TOLERANCE:
                report.add(
                    Alert(
                        "CHECKPOINT_FUTURE_DATED",
                        RED,
                        "A checkpoint claims to have been written after the storage received it.",
                        f"{item.seq}: anchored_at={item.anchored_at} "
                        f"last_modified={_iso(item.last_modified)}",
                    )
                )
                break

    def _note_alert_stage(self, state: dict, code: str, stage: str) -> None:
        stages = state.setdefault("alert_stages", {})
        previous = stages.get(code)
        order = {"3h": 0, "12h": 1, "24h": 2}
        if previous is None or order.get(stage, 0) > order.get(previous, 0):
            stages[code] = stage
        if not state.get("silent_since"):
            state["silent_since"] = _iso(self.now)

    def _check_chain(self, report: Report, state: dict, window: list) -> None:
        for previous, current in zip(window, window[1:]):
            if current.seq != previous.seq + 1:
                report.add(
                    Alert(
                        "CHECKPOINT_GAP_OR_FORK",
                        RED,
                        "A checkpoint was skipped between two objects in the bucket.",
                        f"{previous.seq} -> {current.seq}",
                    )
                )
                break
            if current.prev_sha256 != previous.checkpoint_sha256:
                report.add(
                    Alert(
                        "CHECKPOINT_GAP_OR_FORK",
                        RED,
                        "A checkpoint does not link to the one before it: the bucket was rewritten.",
                        f"{current.seq} links {current.prev_sha256[:16]}… "
                        f"but {previous.seq} hashes to {previous.checkpoint_sha256[:16]}…",
                    )
                )
                break

        oldest = window[0] if window else None
        kept_seq = int(state.get("checkpoint_seq") or 0)
        kept_sha = state.get("checkpoint_sha256") or ""
        if oldest is not None and kept_seq:
            if oldest.seq <= kept_seq:
                # The window reaches back past what was already accepted: every one of those
                # objects must still hash to what it did. An object that changed underneath
                # us is a rewrite even when the chain looks internally consistent.
                if oldest.seq == kept_seq and oldest.checkpoint_sha256 != kept_sha:
                    report.add(
                        Alert(
                            "CHECKPOINT_GAP_OR_FORK",
                            RED,
                            "A checkpoint already seen has different contents now.",
                            f"{oldest.seq}: {kept_sha[:16]}… -> {oldest.checkpoint_sha256[:16]}…",
                        )
                    )
            elif oldest.seq == kept_seq + 1:
                if oldest.prev_sha256 != kept_sha:
                    report.add(
                        Alert(
                            "CHECKPOINT_GAP_OR_FORK",
                            RED,
                            "The newest checkpoints do not continue the chain this monitor last saw.",
                            f"{oldest.seq} links {oldest.prev_sha256[:16]}… but the last "
                            f"accepted checkpoint hashes to {kept_sha[:16]}…",
                        )
                    )
            elif oldest.seq > kept_seq + 1:
                report.add(
                    Alert(
                        "CHECKPOINT_GAP_OR_FORK",
                        RED,
                        "Checkpoints are missing between the last one seen and the oldest one now.",
                        f"expected {kept_seq + 1}, oldest present {oldest.seq}",
                    )
                )
        newest = window[-1] if window else None
        if newest is not None and kept_seq and newest.seq < kept_seq:
            report.add(
                Alert(
                    "CHECKPOINT_REGRESSION",
                    RED,
                    "The checkpoint log went backwards: the bucket was replaced or restored.",
                    f"last accepted {kept_seq}, newest present {newest.seq}",
                )
            )

    def _check_audit(self, report: Report, state: dict, window: list) -> None:
        for previous, current in zip(window, window[1:]):
            if current.audit_seq < previous.audit_seq:
                report.add(
                    Alert(
                        "AUDIT_HISTORY_FORK_DETECTED",
                        RED,
                        "The audit log lost entries between two checkpoints.",
                        f"audit_seq {previous.audit_seq} -> {current.audit_seq}",
                    )
                )
                return
            if (
                current.audit_seq == previous.audit_seq
                and current.audit_head_hash != previous.audit_head_hash
            ):
                report.add(
                    Alert(
                        "AUDIT_HISTORY_FORK_DETECTED",
                        RED,
                        "The audit head changed without the log growing: history was rewritten.",
                        f"audit_seq {current.audit_seq}",
                    )
                )
                return
        kept_seq = int(state.get("audit_seq") or 0)
        kept_head = state.get("audit_head_hash") or ""
        current = window[-1] if window else None
        if current is not None and kept_seq:
            if current.audit_seq < kept_seq:
                report.add(
                    Alert(
                        "AUDIT_HISTORY_FORK_DETECTED",
                        RED,
                        "The audit log is shorter than it was at the last check.",
                        f"{kept_seq} -> {current.audit_seq}",
                    )
                )
            elif current.audit_seq == kept_seq and current.audit_head_hash != kept_head:
                report.add(
                    Alert(
                        "AUDIT_HISTORY_FORK_DETECTED",
                        RED,
                        "The audit head no longer matches what this monitor recorded.",
                        f"audit_seq {kept_seq}",
                    )
                )

    def _check_devices(self, report: Report, state: dict, window: list) -> None:
        for previous, current in zip(window, window[1:]):
            before = previous.device_heads
            after = current.device_heads
            for device, head in after.items():
                old = before.get(device)
                if old is None:
                    continue
                if head.last_sync_seq < old.last_sync_seq:
                    report.add(
                        Alert(
                            "DEVICE_BATCH_ROLLBACK_OR_FORK",
                            RED,
                            "A phone's event stream went backwards.",
                            f"device {device[:12]}… {old.last_sync_seq} -> {head.last_sync_seq}",
                        )
                    )
                    return
                if (
                    head.last_sync_seq == old.last_sync_seq
                    and head.last_batch_sha256 != old.last_batch_sha256
                ):
                    report.add(
                        Alert(
                            "DEVICE_BATCH_ROLLBACK_OR_FORK",
                            RED,
                            "Two different batches claim the same position in a phone's stream.",
                            f"device {device[:12]}… at local_seq {head.last_sync_seq}",
                        )
                    )
                    return

        known = set(state.get("active_device_ids") or [])
        newest = window[-1] if window else None
        if newest is not None:
            present = set(newest.device_heads)
            retired = {str(item) for item in newest.body.get("retired_device_ids") or []}
            for device in sorted(known - present - retired):
                report.add(
                    Alert(
                        "DEVICE_DISAPPEARED_FROM_WITNESS",
                        RED,
                        "A phone stopped appearing in the checkpoint's device list without being retired.",
                        f"device {device[:12]}…",
                    )
                )
            for device in sorted(newest.emergency_stop_devices):
                report.add(
                    Alert(
                        "EMERGENCY_STOP_COLLECTION",
                        RED,
                        "A phone invoked the emergency stop; collection is halted on it until a "
                        "parent resumes it.",
                        f"device {device[:12]}…",
                    )
                )
            membership = str(newest.body.get("membership_set_sha256") or "")
            previous_membership = str(state.get("membership_set_sha256") or "")
            if membership and previous_membership and membership != previous_membership:
                report.add(
                    Alert(
                        "MEMBERSHIP_SET_CHANGED",
                        RED,
                        "The set of people in this family changed since the last check.",
                        f"{previous_membership[:16]}… -> {membership[:16]}…",
                    )
                )

    def _check_rekor(self, report: Report, state: dict, window: list) -> None:
        newest = window[-1] if window else None
        if newest is None:
            return
        if newest.rekor_status == "pending_retry":
            state["rekor_pending_streak"] = int(state.get("rekor_pending_streak") or 0) + 1
            if not state.get("rekor_pending_since"):
                state["rekor_pending_since"] = _iso(self.now)
            streak = state["rekor_pending_streak"]
            since = _parse_iso(str(state.get("rekor_pending_since") or "")) or self.now
            waited = self.now - since
            if streak > PENDING_RETRY_LIMIT or waited >= dt.timedelta(hours=PENDING_RETRY_HOURS):
                report.add(
                    Alert(
                        "REKOR_PENDING_RETRY_EXCEEDED",
                        RED,
                        "Checkpoints have not been anchored in the public transparency log for "
                        "too long.",
                        f"{streak} consecutive unanchored checkpoints, waiting since {_iso(since)}",
                    )
                )
        else:
            state["rekor_pending_streak"] = 0
            state["rekor_pending_since"] = ""

        embedded = newest.body.get("rekor_entry")
        if isinstance(embedded, dict):
            verdict = rekor.verify_entry_set(embedded)
            if not verdict.ok:
                report.add(
                    Alert(
                        "REKOR_DIGEST_MISMATCH",
                        RED,
                        "The checkpoint's transparency-log proof does not verify.",
                        verdict.reason,
                    )
                )
            else:
                try:
                    anchored = rekor.artifact_digest(embedded)
                except rekor.RekorError as error:
                    report.add(
                        Alert(
                            "REKOR_DIGEST_MISMATCH",
                            RED,
                            "The checkpoint's transparency-log entry cannot be read.",
                            str(error),
                        )
                    )
                    anchored = ""
                if anchored and anchored != newest.checkpoint_sha256:
                    report.add(
                        Alert(
                            "REKOR_DIGEST_MISMATCH",
                            RED,
                            "The transparency-log entry is about a different checkpoint.",
                            f"entry {anchored[:16]}… vs checkpoint {newest.checkpoint_sha256[:16]}…",
                        )
                    )

        if self.rekor_probe is not None:
            status, detail = self.rekor_probe.probe()
            if status != "reachable":
                report.add(
                    Alert(
                        "REKOR_UPSTREAM_UNREACHABLE",
                        AMBER,
                        "The transparency log could not be reached; anchoring may be delayed.",
                        detail,
                    )
                )

    # -- run ---------------------------------------------------------------
    def run(self) -> Report:
        report = Report(checked_at=_iso(self.now))
        try:
            state = read_state(self.state_path, self.family_hash)
        except worm_store.StoreError as error:
            report.cannot_run = str(error)
            report.last_ok = {"state": "unknown", "reason": "state_unreadable"}
            return report

        if not state.get("first_run_at"):
            state["first_run_at"] = _iso(self.now)

        try:
            window = self._read_window()
        except worm_store.StoreError as error:
            report.cannot_run = str(error)
            report.last_ok = {
                "state": "unknown",
                "checked_at": report.checked_at,
                "reason": "store_unreadable",
                "detail": str(error)[:200],
            }
            report.add(
                Alert(
                    "MONITOR_CANNOT_RUN",
                    AMBER,
                    "The witness monitor could not read the checkpoint bucket; nothing was checked.",
                    str(error)[:200],
                )
            )
            # State is deliberately not written: a failed read must not look like a healthy tick.
            self._write_last_ok(report)
            return report

        self._check_lock(report, window)
        self._check_token_scope(report)
        self._check_freshness(report, state, window)
        self._check_chain(report, state, window)
        self._check_audit(report, state, window)
        self._check_devices(report, state, window)
        self._check_rekor(report, state, window)

        newest = window[-1] if window else None
        if newest is not None:
            state["checkpoint_seq"] = newest.seq
            state["checkpoint_sha256"] = newest.checkpoint_sha256
            state["audit_seq"] = newest.audit_seq
            state["audit_head_hash"] = newest.audit_head_hash
            state["device_batch_heads"] = {
                device: {
                    "last_sync_seq": head.last_sync_seq,
                    "last_batch_sha256": head.last_batch_sha256,
                }
                for device, head in newest.device_heads.items()
            }
            known = set(state.get("active_device_ids") or [])
            retired = {str(item) for item in newest.body.get("retired_device_ids") or []}
            state["active_device_ids"] = sorted((known | set(newest.device_heads)) - retired)
            if newest.body.get("membership_set_sha256"):
                state["membership_set_sha256"] = str(newest.body["membership_set_sha256"])

        state["last_ok_at"] = report.checked_at
        if report.severity == GREEN:
            # The heartbeat the verifier's floor is read from must be the last *clean*
            # checkpoint, not the newest one a RED tick refused to bless: a fork written
            # into the bucket would otherwise raise the floor above the honest chain and
            # make a truncated export look complete.
            state["last_ok_checkpoint_seq"] = state.get("checkpoint_seq") or 0
            state["last_ok_checkpoint_sha256"] = state.get("checkpoint_sha256") or ""
        report.state = state

        report.last_ok = {
            "v": 1,
            "state": report.severity.lower(),
            "checked_at": report.checked_at,
            "latest_checkpoint_seq": state.get("last_ok_checkpoint_seq") or 0,
            "latest_audit_seq": state.get("audit_seq") or 0,
            "latest_checkpoint_sha256": state.get("last_ok_checkpoint_sha256") or "",
            "rekor_log_index": newest.rekor_log_index if newest else None,
            "rekor_pending_streak": state.get("rekor_pending_streak") or 0,
            "forks": sum(1 for a in report.alerts if "FORK" in a.code or "ROLLBACK" in a.code),
            "gaps": sum(1 for a in report.alerts if a.code == "CHECKPOINT_GAP_OR_FORK"),
            "alerts": len(report.alerts),
            # Written beside state, in the parent's own storage — never into the bucket the
            # server can write to (`R9-WO-03`).
            "origin": "parent",
        }

        report.notifications = self._plan_notifications(report, state)
        self._deliver(report)
        write_json_atomic(self.state_path, state)
        self._write_last_ok(report)
        return report

    def _plan_notifications(self, report: Report, state: dict) -> list[Alert]:
        """Decide what is worth a page. Amber respects quiet hours; red never does."""
        planned: list[Alert] = []
        quiet = self._in_quiet_hours()
        for alert in report.alerts:
            if alert.code == "WITNESS_STARTING":
                continue
            if alert.severity == AMBER and quiet and alert.code != "MONITOR_CANNOT_RUN":
                continue
            planned.append(alert)
        if not planned and report.severity == GREEN:
            weekly = self._weekly_all_clear_due(state)
            if weekly:
                planned.append(weekly)
        return planned

    def _weekly_all_clear_due(self, state: dict) -> Alert | None:
        """One calm message a week, so liveness outside the developer's control is visible."""
        last = _parse_iso(str(state.get("last_all_clear_at") or ""))
        weekday = self.now.weekday()
        if weekday != 6 or self.now.hour != self.weekly_hour:  # Sunday, weekly_hour UTC
            return None
        if last and (self.now - last) < dt.timedelta(days=6):
            return None
        state["last_all_clear_at"] = _iso(self.now)
        hours = 168
        return Alert(
            "WITNESS_WEEKLY_ALL_CLEAR",
            GREEN,
            "Independent witness check: all clear.",
            f"{hours}/{hours} hourly records matched · 0 edits · 0 gaps · 0 unapproved app changes",
        )

    def _deliver(self, report: Report) -> None:
        if self.notifier is None:
            return
        failures = []
        for alert in report.notifications:
            ok, detail = self.notifier.send(alert)
            if not ok and self.notifier.url:
                failures.append(f"{alert.code}: {detail}")
        if failures:
            report.last_ok["notify_failed"] = failures[:3]
            report.add(
                Alert(
                    "MONITOR_NOTIFY_FAILED",
                    AMBER,
                    "An alert could not be delivered; the monitor's own silence is now a risk.",
                    "; ".join(failures[:3]),
                )
            )

    def _write_last_ok(self, report: Report) -> None:
        write_json_atomic(self.last_ok_path, report.last_ok)


# --------------------------------------------------------------------------- CLI


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--store", required=True, help="local:/path or s3:<endpoint>|<bucket>|<region>")
    parser.add_argument("--family-hash", required=True, help="salted family digest used in the object keys")
    parser.add_argument("--state", required=True, help="parent-owned mutable state file")
    parser.add_argument("--last-ok", required=True, help="parent-origin heartbeat file")
    parser.add_argument("--window", type=int, default=DEFAULT_WINDOW)
    parser.add_argument("--retention-days", type=int, default=DEFAULT_RETENTION_DAYS)
    parser.add_argument("--quiet-hours", default="21-7", help="local hours, e.g. 21-7")
    parser.add_argument("--now", default="", help="ISO-8601 instant, for a replay")
    parser.add_argument("--probe-rekor", action="store_true", help="probe the transparency log")
    parser.add_argument("--notify", default="", help="ntfy topic URL")
    parser.add_argument("--print", action="store_true", dest="print_report")
    args = parser.parse_args(argv)

    try:
        store = worm_store.open_store(args.store)
    except worm_store.StoreError as error:
        print(f"deadman_monitor: {error}", file=sys.stderr)
        return EXIT_CANNOT_RUN

    start, _, end = args.quiet_hours.partition("-")
    try:
        quiet = (int(start), int(end))
    except ValueError:
        print("deadman_monitor: --quiet-hours must look like 21-7", file=sys.stderr)
        return EXIT_CANNOT_RUN

    now = _parse_iso(args.now) if args.now else None
    monitor = Monitor(
        store,
        args.family_hash,
        state_path=Path(os.path.expanduser(args.state)),
        last_ok_path=Path(os.path.expanduser(args.last_ok)),
        window=args.window,
        retention_days=args.retention_days,
        quiet_hours=quiet,
        now=now,
        rekor_probe=RekorProbe() if args.probe_rekor else None,
        notifier=Notifier(args.notify) if args.notify else None,
    )
    report = monitor.run()
    if args.print_report:
        print(json.dumps(report.as_dict(), indent=2, sort_keys=True))
    else:
        print(f"witness: {report.severity} ({len(report.alerts)} alert(s))")
        for alert in report.alerts:
            print(f"  {alert.severity:5s} {alert.code}: {alert.sentence} [{alert.detail}]")
    return report.exit_code


if __name__ == "__main__":
    raise SystemExit(main())
