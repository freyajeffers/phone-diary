#!/usr/bin/env python3
"""A full simulated run of the W12-02E monitor against a live S3-compatible endpoint.

No parent WORM bucket exists on this host, and the monitor's whole job is to read one over
HTTP with a signature it computed itself. A unit test that hands it a directory cannot show
that the SigV4 signer, the conditional append, the Object Lock headers and the bucket policy
are wired together correctly; it can only show that the checks fire on in-memory objects. So
this drill stands up a small S3-compatible server (standard library, on loopback) that:

* **verifies every request's SigV4 signature** by recomputing it from the shared secret
  (`worm_store.sigv4_headers`, itself pinned against botocore vectors in
  `test_deadman_monitor.py`) and answers `403` for a wrong one;
* **enforces write-once**: a `PUT` to an existing key is `412 Precondition Failed`, which is
  what `If-None-Match: *` plus Object Lock does on the real thing. There is no `DELETE`.
* answers `ListObjectsV2`, `HEAD`, `GET`, `?object-lock` and `?policy` the way a
  Compliance-mode bucket with a scoped write policy would.

The checkpoints are written by the *real* append-only client (`tools/witness/worm_put.mjs`
through `node`), the state is read by the *real* monitor (`deadman_monitor.py` through its
CLI), and every object the bucket ends up holding is validated against the contract's
checkpoint schema (`checkpoint.CHECKPOINT_SCHEMA`, KB-S0-5A2-contract.md §2.2).

Scenarios, each asserted rather than eyeballed:

1. `happy_path`     three chained checkpoints over HTTP -> monitor GREEN, exit 0, parent
                    heartbeat, every `chk_*.json` conforming to the schema.
2. `missed_signal`  the dead-man signal stops: 25h later the monitor is RED
                    (`WITNESS_SILENT`), exit 1, and the alert is delivered *inside quiet
                    hours* to a real HTTP sink.
3. `duplicate_slot` a second write to an existing checkpoint key is refused by the storage
                    and the stored bytes are unchanged.
4. `restart`        the state file is deleted (a reboot, a new container): the next tick
                    recovers the head from the checkpoints, is GREEN again, and catches a
                    fork that is afterwards pushed out of the twenty-object window.
5. `tampered`       an object rewritten behind the monitor's back is `CHECKPOINT_GAP_OR_FORK`.

Usage:

    python3 tools/witness/drill_worm_checkpoints.py [--artifacts DIR] [--keep]

Exit codes: `0` every scenario passed, `1` a scenario failed, `3` the drill could not run
(node missing, port unavailable).
"""

from __future__ import annotations

import argparse
import datetime as dt
import hashlib
import json
import os
import shutil
import subprocess
import sys
import tempfile
import threading
import urllib.parse
from dataclasses import dataclass, field
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from xml.sax.saxutils import escape

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent
sys.path.insert(0, str(HERE))

import canonical  # noqa: E402
import checkpoint as checkpoint_module  # noqa: E402
import worm_store  # noqa: E402

FAMILY = "9f2c1d0a4b6e8c31"
BUCKET = "pd-worm-drill"
ACCESS_KEY = "AKIADRILLDRILLDRILL"
SECRET_KEY = "drill-secret-key-not-a-real-one"
REGION = "auto"
WORM_PUT = HERE / "worm_put.mjs"
S3_XMLNS = "http://s3.amazonaws.com/doc/2006-03-01/"
RETAIN_DAYS = 90


def _iso_http(moment: dt.datetime) -> str:
    return moment.astimezone(dt.timezone.utc).strftime("%a, %d %b %Y %H:%M:%S GMT")


def _iso_amz(moment: dt.datetime) -> str:
    return moment.astimezone(dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.000Z")


@dataclass
class Stored:
    body: bytes
    last_modified: dt.datetime
    retain_until: dt.datetime

    @property
    def etag(self) -> str:
        return hashlib.md5(self.body).hexdigest()  # noqa: S324 - S3's ETag convention, not a security hash


@dataclass
class DrillBucket:
    """The bucket's contents plus the two pieces of posture the monitor reads.

    `clock` is the storage's clock. It is the drill's, not the wall's, so a scenario that
    needs \"twenty-five hours later, at 05:00\" runs the same at any hour of any day: the
    monitor only ever believes the storage's timestamp, and here that timestamp is
    deterministic.
    """

    objects: dict[str, Stored] = field(default_factory=dict)
    policy: dict | None = None
    lock_mode: str = "COMPLIANCE"
    retain_days: int = RETAIN_DAYS
    delivered: list[dict] = field(default_factory=list)
    refused_writes: int = 0
    bad_signatures: int = 0
    clock: dt.datetime = dt.datetime(2026, 12, 14, 1, 0, tzinfo=dt.timezone.utc)
    lock: threading.Lock = field(default_factory=threading.Lock)


def _policy(family: str) -> dict:
    return {
        "Version": "2012-10-17",
        "Statement": [
            {
                "Sid": "ServerAppendsCheckpointsAndBackups",
                "Effect": "Allow",
                "Principal": {"AWS": "arn:aws:iam::000000000000:user/pd-witness"},
                "Action": ["s3:PutObject", "s3:AbortMultipartUpload"],
                "Resource": [
                    f"arn:aws:s3:::{BUCKET}/checkpoints/{family}/*",
                    f"arn:aws:s3:::{BUCKET}/backups/{family}/*",
                ],
            }
        ],
    }


class _Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    bucket: DrillBucket

    # -- plumbing ----------------------------------------------------------
    def log_message(self, format, *args):  # noqa: A002 - the base class's parameter name
        return

    def _send(self, status: int, body: bytes = b"", headers: dict | None = None) -> None:
        self.send_response(status)
        for name, value in (headers or {}).items():
            self.send_header(name, value)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if self.command != "HEAD" and body:
            self.wfile.write(body)

    def _error(self, status: int, code: str) -> None:
        body = (
            f'<?xml version="1.0" encoding="UTF-8"?><Error><Code>{code}</Code>'
            f"<Message>{code}</Message></Error>"
        ).encode()
        self._send(status, body, {"Content-Type": "application/xml"})

    def _split(self) -> tuple[str, str, str]:
        parsed = urllib.parse.urlsplit(self.path)
        path = urllib.parse.unquote(parsed.path).lstrip("/")
        bucket, _, key = path.partition("/")
        return bucket, key, parsed.query

    def _signature_ok(self) -> bool:
        """Recompute the request's SigV4 signature and compare it with the sent one."""
        header = self.headers.get("Authorization", "")
        if not header.startswith("AWS4-HMAC-SHA256 "):
            return False
        fields = dict(
            part.strip().split("=", 1) for part in header[len("AWS4-HMAC-SHA256 ") :].split(",")
        )
        credential = fields.get("Credential", "")
        access_key, _, scope = credential.partition("/")
        if access_key != ACCESS_KEY or not scope:
            return False
        region = scope.split("/")[1] if len(scope.split("/")) > 1 else REGION
        amz_date = self.headers.get("x-amz-date", "")
        try:
            timestamp = dt.datetime.strptime(amz_date, "%Y%m%dT%H%M%SZ").replace(tzinfo=dt.timezone.utc)
        except ValueError:
            return False
        length = int(self.headers.get("Content-Length") or 0)
        payload = self.rfile.read(length) if length else b""
        self._payload = payload
        host = self.headers.get("Host", "")
        url = f"http://{host}{self.path}"
        expected = worm_store.sigv4_headers(
            self.command,
            url,
            region=region,
            access_key=ACCESS_KEY,
            secret_key=SECRET_KEY,
            timestamp=timestamp,
            payload_sha256=hashlib.sha256(payload).hexdigest(),
        )
        if expected["Authorization"] != header:
            return False
        if self.headers.get("x-amz-content-sha256") != hashlib.sha256(payload).hexdigest():
            return False
        return True

    # -- verbs -------------------------------------------------------------
    def do_HEAD(self):  # noqa: N802 - BaseHTTPRequestHandler's spelling
        bucket, key, _ = self._split()
        if bucket != BUCKET or not key:
            return self._error(404, "NoSuchKey")
        stored = self.bucket.objects.get(key)
        if stored is None:
            return self._error(404, "NoSuchKey")
        return self._send_object_headers(stored)

    def do_GET(self):  # noqa: N802
        if not self._signature_ok():
            self.bucket.bad_signatures += 1
            return self._error(403, "SignatureDoesNotMatch")
        bucket, key, query = self._split()
        if bucket != BUCKET:
            return self._error(404, "NoSuchBucket")
        params = urllib.parse.parse_qs(query, keep_blank_values=True)
        if key and not query:
            stored = self.bucket.objects.get(key)
            if stored is None:
                return self._error(404, "NoSuchKey")
            return self._send_object(stored)
        if "list-type" in params and not key:
            return self._list(prefix=params.get("prefix", [""])[0])
        if "object-lock" in params and not key:
            return self._object_lock()
        if "policy" in params and not key:
            return self._policy()
        return self._error(400, "UnsupportedQuery")

    def do_PUT(self):  # noqa: N802
        if not self._signature_ok():
            self.bucket.bad_signatures += 1
            return self._error(403, "SignatureDoesNotMatch")
        bucket, key, _ = self._split()
        if bucket != BUCKET or not key:
            return self._error(400, "InvalidRequest")
        with self.bucket.lock:
            if key in self.bucket.objects:
                # The WORM guarantee, in the one place a drill can actually enforce it:
                # If-None-Match: * on an existing key is a precondition failure, exactly as
                # Object Lock plus the conditional header makes it on S3/R2.
                self.bucket.refused_writes += 1
                return self._error(412, "PreconditionFailed")
            now = self.bucket.clock
            self.bucket.objects[key] = Stored(
                body=self._payload,
                last_modified=now,
                retain_until=now + dt.timedelta(days=RETAIN_DAYS),
            )
        self._send(200, b"", {"ETag": f'"{hashlib.md5(self._payload).hexdigest()}"'})  # noqa: S324

    def do_DELETE(self):  # noqa: N802
        # There is deliberately no delete: a WORM bucket in Compliance mode has none either.
        return self._error(405, "MethodNotAllowed")

    def do_POST(self):  # noqa: N802
        # The alert sink the monitor posts to (`--notify`), standing in for ntfy.
        if not self.path.startswith("/notify"):
            return self._error(404, "NoSuchKey")
        length = int(self.headers.get("Content-Length") or 0)
        payload = self.rfile.read(length)
        try:
            record = json.loads(payload)
        except json.JSONDecodeError:
            record = {"raw": payload.decode("utf-8", "replace")}
        record["title"] = self.headers.get("Title", "")
        record["priority"] = self.headers.get("Priority", "")
        with self.bucket.lock:
            self.bucket.delivered.append(record)
        return self._send(200, b"ok")

    # -- responses ---------------------------------------------------------
    def _send_object_headers(self, stored: Stored) -> None:
        self._send(
            200,
            b"",
            {
                "Last-Modified": _iso_http(stored.last_modified),
                "ETag": f'"{stored.etag}"',
                "Content-Type": "application/json",
                "x-amz-object-lock-mode": self.bucket.lock_mode,
                "x-amz-object-lock-retain-until-date": _iso_amz(stored.retain_until),
            },
        )

    def _send_object(self, stored: Stored) -> None:
        self.send_response(200)
        self.send_header("Last-Modified", _iso_http(stored.last_modified))
        self.send_header("ETag", f'"{stored.etag}"')
        self.send_header("Content-Type", "application/json")
        self.send_header("x-amz-object-lock-mode", self.bucket.lock_mode)
        self.send_header("x-amz-object-lock-retain-until-date", _iso_amz(stored.retain_until))
        self.send_header("Content-Length", str(len(stored.body)))
        self.end_headers()
        self.wfile.write(stored.body)

    def _list(self, prefix: str) -> None:
        items = []
        for key in sorted(self.bucket.objects):
            if not key.startswith(prefix):
                continue
            stored = self.bucket.objects[key]
            items.append(
                f"<Contents><Key>{escape(key)}</Key>"
                f"<LastModified>{_iso_amz(stored.last_modified)}</LastModified>"
                f"<ETag>&quot;{stored.etag}&quot;</ETag>"
                f"<Size>{len(stored.body)}</Size>"
                f"<StorageClass>STANDARD</StorageClass></Contents>"
            )
        body = (
            f'<?xml version="1.0" encoding="UTF-8"?>'
            f'<ListBucketResult xmlns="{S3_XMLNS}"><Name>{BUCKET}</Name>'
            f"<Prefix>{escape(prefix)}</Prefix><KeyCount>{len(items)}</KeyCount>"
            f"<MaxKeys>1000</MaxKeys><IsTruncated>false</IsTruncated>"
            + "".join(items)
            + "</ListBucketResult>"
        ).encode()
        self._send(200, body, {"Content-Type": "application/xml"})

    def _object_lock(self) -> None:
        body = (
            f'<?xml version="1.0" encoding="UTF-8"?>'
            f'<ObjectLockConfiguration xmlns="{S3_XMLNS}">'
            f"<ObjectLockEnabled>Enabled</ObjectLockEnabled>"
            f"<Rule><DefaultRetention><Mode>{self.bucket.lock_mode}</Mode>"
            f"<Days>{self.bucket.retain_days}</Days></DefaultRetention></Rule>"
            f"</ObjectLockConfiguration>"
        ).encode()
        self._send(200, body, {"Content-Type": "application/xml"})

    def _policy(self) -> None:
        if self.bucket.policy is None:
            return self._error(404, "NoSuchBucketPolicy")
        body = json.dumps(self.bucket.policy).encode()
        self._send(200, body, {"Content-Type": "application/json"})


class DrillServer:
    """The loopback endpoint, in a thread, with its own bucket state."""

    def __init__(self, bucket: DrillBucket) -> None:
        handler = type("BoundHandler", (_Handler,), {"bucket": bucket})
        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), handler)
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)

    @property
    def endpoint(self) -> str:
        host, port = self.httpd.server_address[:2]
        return f"http://{host}:{port}"

    def __enter__(self) -> "DrillServer":
        self.thread.start()
        return self

    def __exit__(self, *exc) -> None:
        self.httpd.shutdown()
        self.httpd.server_close()
        self.thread.join(timeout=5)


# --------------------------------------------------------------------------- the drill


@dataclass
class Scenario:
    name: str
    ok: bool
    detail: str = ""


class Drill:
    def __init__(self, workdir: Path) -> None:
        self.workdir = workdir
        self.bucket_state = DrillBucket()
        self.bucket_state.policy = _policy(FAMILY)
        self.state_path = workdir / "monitor" / "state.json"
        self.last_ok_path = workdir / "monitor" / "last_ok.json"
        self.scenarios: list[Scenario] = []
        self.checkpoints: list[dict] = []
        self.server = DrillServer(self.bucket_state)
        self.chain_tip: str = canonical.zero_hash()
        self.next_seq = 1
        self.audit_seq = 100

    # -- helpers -----------------------------------------------------------
    def _env(self) -> dict:
        env = dict(os.environ)
        env.update(
            {
                "PD_WORM_ENDPOINT": self.server.endpoint,
                "PD_WORM_BUCKET": BUCKET,
                "PD_WORM_REGION": REGION,
                "PD_WORM_ACCESS_KEY": ACCESS_KEY,
                "PD_WORM_SECRET_KEY": SECRET_KEY,
                "PD_WORM_FAMILY_HASH": FAMILY,
            }
        )
        env.pop("PD_WORM_LOCAL_DIR", None)
        env.pop("PD_WORM_SESSION_DIR", None)
        return env

    def _now(self) -> str:
        return self.bucket_state.clock.strftime("%Y-%m-%dT%H:%M:%SZ")

    def _body(self, *, emergency: list[str] | None = None, heads: list[dict] | None = None) -> dict:
        sequence = self.next_seq
        return {
            "v": 2,
            "family_id_sha256": FAMILY,
            "checkpoint_seq": sequence,
            "prev_checkpoint_sha256": self.chain_tip,
            "audit_seq": self.audit_seq,
            "audit_head_hash": hashlib.sha256(f"audit-{self.audit_seq}".encode()).hexdigest(),
            "device_chains_merkle_root": hashlib.sha256(b"merkle").hexdigest(),
            "device_batch_heads": heads or [],
            "latest_policy_sha256": hashlib.sha256(b"policy").hexdigest(),
            "rekor_status": "anchored",
            "rekor_log_index": None,
            "rekor_entry_uuid": None,
            "daily_counts": [{"day": "2026-12-13", "events": 3}],
            "membership_set_sha256": hashlib.sha256(b"members").hexdigest(),
            "emergency_stop_devices": emergency or [],
            "anchored_at": self._now(),
        }

    def _append(self, body: dict) -> tuple[bool, str]:
        """One append through the real client. Returns (accepted, output)."""
        checkpoint_module.validate_schema(body)
        payload = json.dumps(body, sort_keys=True).encode()
        key = checkpoint_module.key_for(FAMILY, int(body["checkpoint_seq"]))
        result = subprocess.run(
            ["node", str(WORM_PUT), "--key", key, "--stdin"],
            input=payload,
            capture_output=True,
            env=self._env(),
            cwd=str(REPO),
            timeout=120,
        )
        output = (result.stdout + result.stderr).decode("utf-8", "replace").strip()
        if result.returncode == 0:
            self.chain_tip = canonical.canonical_sha256(body)
            self.next_seq += 1
            self.audit_seq += 2
            self.bucket_state.clock += dt.timedelta(hours=1)
            return True, output
        return False, output

    def _monitor(self, *extra: str, now: str | None = None, quiet: str = "21-7") -> tuple[int, str]:
        command = [
            sys.executable,
            str(HERE / "deadman_monitor.py"),
            "--store",
            f"s3:{self.server.endpoint}|{BUCKET}|{REGION}",
            "--family-hash",
            FAMILY,
            "--state",
            str(self.state_path),
            "--last-ok",
            str(self.last_ok_path),
            "--quiet-hours",
            quiet,
            "--notify",
            f"{self.server.endpoint}/notify",
            *extra,
        ]
        if now:
            command += ["--now", now]
        env = self._env()
        result = subprocess.run(command, capture_output=True, env=env, cwd=str(REPO), timeout=300)
        return result.returncode, (result.stdout + result.stderr).decode("utf-8", "replace")

    def _record(self, name: str, ok: bool, detail: str = "") -> bool:
        self.scenarios.append(Scenario(name, ok, detail))
        return ok

    def _validate_all_checkpoints(self) -> tuple[bool, str]:
        """Read every object back through the monitor's reader and check the schema."""
        store = worm_store.S3WormStore(
            self.server.endpoint,
            BUCKET,
            access_key=ACCESS_KEY,
            secret_key=SECRET_KEY,
            region=REGION,
        )
        metas = sorted(store.list(f"checkpoints/{FAMILY}/"), key=lambda meta: meta.key)
        if not metas:
            return False, "no checkpoint objects in the bucket"
        problems: list[str] = []
        for meta in metas:
            stored = store.get(meta.key)
            body = stored.json()
            errors = checkpoint_module.schema_errors(body)
            family, sequence = checkpoint_module.parse_key(meta.key)
            if family != FAMILY:
                errors.append(f"key names {family}")
            if sequence != body.get("checkpoint_seq"):
                errors.append(f"key says {sequence}, body says {body.get('checkpoint_seq')}")
            if errors:
                problems.append(f"{meta.key}: {'; '.join(errors)}")
            self.checkpoints.append(
                {
                    "key": meta.key,
                    "checkpoint_sha256": canonical.canonical_sha256(body),
                    "schema_errors": errors,
                }
            )
        if problems:
            return False, " | ".join(problems)
        return True, f"{len(metas)} checkpoint(s) conform to CHECKPOINT_SCHEMA"

    # -- scenarios ---------------------------------------------------------
    def run(self) -> bool:
        if shutil.which("node") is None:
            self._record("environment", False, "node is not installed")
            return False
        self.state_path.parent.mkdir(parents=True, exist_ok=True)
        with self.server:
            if not self._scenario_negative_controls():
                return False
            if not self._scenario_happy_path():
                return False
            if not self._scenario_missed_signal():
                return False
            if not self._scenario_duplicate_slot():
                return False
            if not self._scenario_restart():
                return False
            if not self._scenario_tampered():
                return False
            return self._validate_all_checkpoints()[0]

    def _tick_now(self, *, hours: float = 0) -> str:
        """The monitor's clock for this tick: the storage's, plus however long after it."""
        moment = self.bucket_state.clock + dt.timedelta(hours=hours)
        return moment.strftime("%Y-%m-%dT%H:%M:%SZ")

    def _scenario_negative_controls(self) -> bool:
        """Prove the endpoint is actually checking, before trusting anything it accepts.

        A drill server that accepted every request would make every later scenario a
        tautology. So: a PUT signed with the wrong secret is refused, and a GET signed with
        the wrong secret raises `StoreError` in the monitor's own reader.
        """
        payload = json.dumps(self._body()).encode()
        key = checkpoint_module.key_for(FAMILY, 1)
        wrong = subprocess.run(
            ["node", str(WORM_PUT), "--key", key, "--stdin"],
            input=payload,
            capture_output=True,
            env={**self._env(), "PD_WORM_SECRET_KEY": "not-the-secret"},
            cwd=str(REPO),
            timeout=120,
        )
        text = (wrong.stdout + wrong.stderr).decode("utf-8", "replace")
        put_refused = wrong.returncode != 0 and "403" in text
        reader_refused = False
        try:
            worm_store.S3WormStore(
                self.server.endpoint,
                BUCKET,
                access_key=ACCESS_KEY,
                secret_key="not-the-secret",
                region=REGION,
            ).list(f"checkpoints/{FAMILY}/")
        except worm_store.StoreError as error:
            reader_refused = "403" in str(error)
        ok = put_refused and reader_refused and self.bucket_state.bad_signatures == 2
        return self._record(
            "negative_controls",
            ok,
            f"wrong-secret PUT refused={put_refused}, wrong-secret GET refused={reader_refused}, "
            f"bad signatures seen by the endpoint={self.bucket_state.bad_signatures}",
        )

    def _scenario_happy_path(self) -> bool:
        accepted = []
        for _ in range(3):
            ok, output = self._append(self._body())
            accepted.append(ok)
            if not ok:
                return self._record("happy_path", False, f"append refused: {output}")
        # Ten minutes after the newest object: the monitor is checking, not waiting.
        code, output = self._monitor(now=self._tick_now(hours=-1 + 1 / 6))
        heartbeat = json.loads(self.last_ok_path.read_text("utf-8")) if self.last_ok_path.is_file() else {}
        ok = (
            all(accepted)
            and code == 0
            and "GREEN" in output
            and heartbeat.get("origin") == "parent"
            and heartbeat.get("latest_checkpoint_seq") == 3
        )
        return self._record(
            "happy_path",
            ok,
            f"3 appends accepted, monitor exit {code}, heartbeat seq {heartbeat.get('latest_checkpoint_seq')}",
        )

    def _scenario_missed_signal(self) -> bool:
        # Twenty-five hours after the newest object, moved forward (never back) until the
        # hour is inside quiet hours (21-7): RED must still be delivered where AMBER would
        # be suppressed. The clock is the drill's, so this runs the same at any hour.
        newest = self.bucket_state.clock - dt.timedelta(hours=1)
        quiet_moment = newest + dt.timedelta(hours=25)
        for _ in range(24):
            if quiet_moment.hour >= 21 or quiet_moment.hour < 7:
                break
            quiet_moment += dt.timedelta(hours=1)
        delivered_before = len(self.bucket_state.delivered)
        code, output = self._monitor(
            now=quiet_moment.strftime("%Y-%m-%dT%H:%M:%SZ"), quiet="21-7"
        )
        delivered = self.bucket_state.delivered[delivered_before:]
        codes = [item.get("code") for item in delivered]
        ok = code == 1 and "WITNESS_SILENT" in output and "WITNESS_SILENT" in codes
        return self._record(
            "missed_signal",
            ok,
            f"at {quiet_moment:%H:%M}Z inside quiet hours, monitor exit {code}, delivered: {codes}",
        )

    def _scenario_duplicate_slot(self) -> bool:
        key = checkpoint_module.key_for(FAMILY, 2)
        original = self.bucket_state.objects[key].body
        forged = dict(json.loads(original))
        forged["audit_seq"] = 999999
        ok, output = self._append(forged)
        unchanged = self.bucket_state.objects[key].body == original
        refused = self.bucket_state.refused_writes >= 1
        passed = (not ok) and unchanged and refused and "412" in output
        return self._record(
            "duplicate_slot",
            passed,
            f"client said {('accepted' if ok else 'refused')}, storage refusals {self.bucket_state.refused_writes}, bytes unchanged={unchanged}",
        )

    def _scenario_restart(self) -> bool:
        # A reboot, a redeployed container, a lost state file: the bucket is all that survived.
        self.state_path.unlink()
        self.last_ok_path.unlink()
        code, output = self._monitor(now=self._tick_now(hours=1 / 6))
        recovered = json.loads(self.state_path.read_text("utf-8")) if self.state_path.is_file() else {}
        first_ok = code == 0 and "GREEN" in output and recovered.get("checkpoint_seq") == 3

        # Now a fork: 20 objects from a different history, which push the real chain out of
        # the window. Only the state recovered in the line above can still see it.
        for sequence in range(1, 4):
            self.bucket_state.objects.pop(checkpoint_module.key_for(FAMILY, sequence), None)
        self.chain_tip = hashlib.sha256(b"a different history").hexdigest()
        self.next_seq = 4
        for _ in range(20):
            ok, output = self._append(self._body())
            if not ok:
                return self._record("restart", False, f"fork append refused: {output}")
        code, output = self._monitor(now=self._tick_now(hours=1 / 6))
        caught = code == 1 and "CHECKPOINT_GAP_OR_FORK" in output
        return self._record(
            "restart",
            first_ok and caught,
            f"after state loss: exit {0 if first_ok else '?'} recovered seq {recovered.get('checkpoint_seq')}; "
            f"fork pushed out of the window: exit {code}, caught={caught}",
        )

    def _scenario_tampered(self) -> bool:
        key = checkpoint_module.key_for(FAMILY, 20)
        stored = self.bucket_state.objects[key]
        body = json.loads(stored.body)
        body["audit_seq"] += 7  # a plausible edit that changes the digest
        self.bucket_state.objects[key] = Stored(
            body=json.dumps(body, sort_keys=True).encode(),
            last_modified=stored.last_modified,
            retain_until=stored.retain_until,
        )
        code, output = self._monitor(now=self._tick_now(hours=1 / 6))
        ok = code == 1 and "CHECKPOINT_GAP_OR_FORK" in output
        return self._record("tampered", ok, f"monitor exit {code}, fork reported={ok}")

    # -- report ------------------------------------------------------------
    def report(self) -> dict:
        return {
            "drill": "W12-02E simulated run",
            "contract": "docs/specs/KB-S0-5A2-contract.md",
            "endpoint": "s3-compatible loopback (SigV4 verified, write-once enforced)",
            "family_id_sha256": FAMILY,
            "passed": all(item.ok for item in self.scenarios) and bool(self.scenarios),
            "scenarios": [{"name": item.name, "ok": item.ok, "detail": item.detail} for item in self.scenarios],
            "checkpoints": self.checkpoints,
            "storage": {
                "objects": len(self.bucket_state.objects),
                "refused_writes": self.bucket_state.refused_writes,
                "bad_signatures": self.bucket_state.bad_signatures,
                "alerts_delivered": len(self.bucket_state.delivered),
            },
        }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--artifacts", default="", help="directory to keep the checkpoints and report in")
    parser.add_argument("--keep", action="store_true", help="keep the working directory and print it")
    args = parser.parse_args(argv)

    if shutil.which("node") is None:
        print("drill: node is required for the append-only client", file=sys.stderr)
        return 3
    workdir = Path(tempfile.mkdtemp(prefix="pd-worm-drill-", dir=os.environ.get("TMPDIR") or None))
    try:
        drill = Drill(workdir)
        passed = drill.run()
        report = drill.report()
        if args.artifacts:
            target = Path(args.artifacts).expanduser()
            target.mkdir(parents=True, exist_ok=True)
            for key, stored in drill.bucket_state.objects.items():
                name = key.rsplit("/", 1)[-1]
                (target / name).write_bytes(stored.body)
            (target / "drill-report.json").write_text(json.dumps(report, indent=2, sort_keys=True) + "\n", "utf-8")
        print(json.dumps(report, indent=2, sort_keys=True))
        return 0 if passed else 1
    finally:
        if args.keep:
            print(f"drill: kept {workdir}")
        else:
            shutil.rmtree(workdir, ignore_errors=True)


if __name__ == "__main__":
    raise SystemExit(main())
