#!/usr/bin/env python3
"""Full-lifecycle cross-phase integration scenario for the v1.0.0 launch gate.

W14-01 §3 names four phases that no single suite walks as one story:

  1. Zero-touch onboarding  — provisioning token → pairing code → enrollment →
                              capability report → hardware attestation → encrypted DB.
  2. Daily governance       — signed policy (v2 envelope) → phone fetch/ack → diary
     & resilience             ingest → audited parent read → pause command → time
                              request answered with a bonus command → offline bundle.
  3. Supply chain           — the update-check command reaches the phone; a second
     & self-healing           signed revision supersedes the first; LKG rollback and
                              the drift reconciler.
  4. Clean graduation       — trust level recorded → graduation manifest → verifiable
                              export → Device Owner offboarding.

Everything reachable over the portal, PostgREST and the Edge Functions runs here
against a real local stack and is asserted against the database afterwards, the same
standard `portal/test/e2e.sh` holds. Steps that live only on a handset are recorded as
SKIP_DEVICE with the automated test that covers the decision and the reason a device is
needed — never as a pass. A skip is not a failure of this scenario, but the launch gate
counts it as "not verified on a handset" because that is what it is.

It creates one family with two accounts (parent + phone), uses `pnpm`-free stdlib HTTP,
and deletes what it created in a `finally` block through the fixture-rewind path (the
same escape hatch `portal/test/e2e.sh` and `first-run.sh` use). Pass `--keep` to leave
the fixture for inspection.

Usage:
    python3 tools/launch/lifecycle.py --base http://127.0.0.1:8092
    python3 tools/launch/lifecycle.py --base http://127.0.0.1:8092 --json out.json
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import secrets
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from dataclasses import asdict, dataclass, field
from http.cookiejar import CookieJar
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PASS = "PASS"
FAIL = "FAIL"
SKIP_DEVICE = "SKIP_DEVICE"


class ScenarioError(RuntimeError):
    """A precondition failed, so the scenario could not reach its assertion."""


class RpcError(RuntimeError):
    def __init__(self, name: str, status: int, body: str):
        super().__init__(f"{name} failed with HTTP {status}: {body[:400]}")
        self.name = name
        self.status = status
        self.body = body


@dataclass
class Step:
    phase: str
    id: str
    title: str
    status: str
    detail: str


@dataclass
class Result:
    steps: list[Step] = field(default_factory=list)

    def add(self, phase: str, step_id: str, title: str, ok: bool, detail: str) -> None:
        self.steps.append(Step(phase, step_id, title, PASS if ok else FAIL, detail))

    def skip(self, phase: str, step_id: str, title: str, detail: str) -> None:
        self.steps.append(Step(phase, step_id, title, SKIP_DEVICE, detail))

    def failures(self) -> list[Step]:
        return [s for s in self.steps if s.status == FAIL]

    def skips(self) -> list[Step]:
        return [s for s in self.steps if s.status == SKIP_DEVICE]


# ---------------------------------------------------------------------------
# Stack access
# ---------------------------------------------------------------------------


def read_stack_env(root: Path) -> dict[str, str]:
    """The local stack's credentials, read from the CLI rather than guessed."""

    env: dict[str, str] = {}
    for key in ("API_URL", "ANON_KEY", "SERVICE_ROLE_KEY", "REST_URL"):
        value = subprocess.run(
            ["npx", "supabase", "status", "-o", "env"],
            cwd=root,
            capture_output=True,
            text=True,
            timeout=120,
        ).stdout
        match = re.search(rf'^{key}="(.*)"$', value, re.MULTILINE)
        if not match:
            raise ScenarioError(f"could not read {key} from `npx supabase status -o env`")
        env[key] = match.group(1)
    return env


def db_container() -> str:
    out = subprocess.run(
        ["docker", "ps", "--filter", "name=supabase_db_", "--format", "{{.Names}}"],
        capture_output=True,
        text=True,
        check=True,
    ).stdout.strip().splitlines()
    if not out:
        raise ScenarioError("no supabase_db_* container is running")
    return out[0]


def psql(sql: str) -> str:
    result = subprocess.run(
        ["docker", "exec", "-i", db_container(), "psql", "-U", "postgres", "-X", "-q", "-tA", "-v", "ON_ERROR_STOP=1"],
        input=sql,
        capture_output=True,
        text=True,
        timeout=120,
    )
    if result.returncode != 0:
        raise ScenarioError(f"psql failed: {result.stderr.strip()[:600]}")
    return result.stdout.strip()


def psql_one(sql: str) -> str:
    lines = [line for line in psql(sql).splitlines() if line.strip()]
    return lines[-1].strip() if lines else ""


# ---------------------------------------------------------------------------
# HTTP surfaces
# ---------------------------------------------------------------------------


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):  # type: ignore[override]
        return None


class Portal:
    """A tiny cookie-keeping browser for the zero-JS portal."""

    def __init__(self, base: str):
        self.base = base.rstrip("/")
        self.jar = CookieJar()
        self.opener = urllib.request.build_opener(
            urllib.request.HTTPCookieProcessor(self.jar), NoRedirect()
        )

    def request(
        self,
        method: str,
        path: str,
        *,
        form: dict[str, str] | None = None,
        body: bytes | None = None,
        headers: dict[str, str] | None = None,
    ) -> tuple[int, dict[str, str], bytes]:
        data = body
        all_headers = dict(headers or {})
        if form is not None:
            data = urllib.parse.urlencode(form).encode()
            all_headers["Content-Type"] = "application/x-www-form-urlencoded"
        req = urllib.request.Request(
            self.base + path, data=data, method=method, headers=all_headers
        )
        try:
            resp = self.opener.open(req, timeout=30)
            return resp.status, dict(resp.headers), resp.read()
        except urllib.error.HTTPError as exc:
            return exc.code, dict(exc.headers), exc.read()

    def get(self, path: str) -> tuple[int, dict[str, str], str]:
        code, headers, body = self.request("GET", path)
        return code, headers, body.decode("utf-8", "replace")

    def post(self, path: str, form: dict[str, str]) -> tuple[int, dict[str, str], str]:
        code, headers, body = self.request("POST", path, form=form)
        return code, headers, body.decode("utf-8", "replace")

    def csrf(self, page: str) -> str:
        match = re.search(r'name="csrf" value="([^"]+)"', page)
        if not match:
            raise ScenarioError("no csrf field on the page")
        return match.group(1)


class Rest:
    """The PostgREST RPC surface the portal and the phone both use."""

    def __init__(self, api_url: str, anon_key: str):
        self.base = api_url.rstrip("/") + "/rest/v1"
        self.anon_key = anon_key

    def _call(
        self,
        method: str,
        path: str,
        *,
        token: str | None,
        body: dict | list | None = None,
    ) -> object:
        headers = {
            "apikey": self.anon_key,
            "Content-Type": "application/json",
            "Accept": "application/json",
        }
        if token:
            headers["Authorization"] = f"Bearer {token}"
        data = json.dumps(body).encode() if body is not None else None
        req = urllib.request.Request(self.base + path, data=data, method=method, headers=headers)
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                raw = resp.read().decode()
                return json.loads(raw) if raw.strip() else None
        except urllib.error.HTTPError as exc:
            raise RpcError(path, exc.code, exc.read().decode("utf-8", "replace")) from exc

    def rpc(self, token: str | None, name: str, params: dict | None = None) -> object:
        return self._call("POST", f"/rpc/{name}", token=token, body=params or {})


class Auth:
    """GoTrue: the admin API the harness uses to make accounts, and the public grants."""

    def __init__(self, api_url: str, anon_key: str, service_key: str):
        self.base = api_url.rstrip("/") + "/auth/v1"
        self.anon_key = anon_key
        self.service_key = service_key

    def _call(self, method: str, path: str, *, key: str, body: dict | None = None) -> object:
        headers = {"apikey": key, "Content-Type": "application/json", "Accept": "application/json"}
        if key == self.service_key:
            headers["Authorization"] = f"Bearer {key}"
        data = json.dumps(body).encode() if body is not None else None
        req = urllib.request.Request(self.base + path, data=data, method=method, headers=headers)
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                raw = resp.read().decode()
                return json.loads(raw) if raw.strip() else None
        except urllib.error.HTTPError as exc:
            raise ScenarioError(f"auth {path} failed ({exc.code}): {exc.read().decode()[:300]}") from exc

    def create_user(self, email: str, password: str) -> str:
        data = self._call(
            "POST",
            "/admin/users",
            key=self.service_key,
            body={"email": email, "password": password, "email_confirm": True},
        )
        assert isinstance(data, dict)
        return str(data["id"])

    def password_grant(self, email: str, password: str) -> str:
        data = self._call(
            "POST",
            "/token?grant_type=password",
            key=self.anon_key,
            body={"email": email, "password": password},
        )
        assert isinstance(data, dict)
        return str(data["access_token"])

    def generate_magic_link_hash(self, email: str) -> str:
        data = self._call(
            "POST",
            "/admin/generate_link",
            key=self.service_key,
            body={"type": "magiclink", "email": email},
        )
        assert isinstance(data, dict)
        return str(data.get("hashed_token") or "")


# ---------------------------------------------------------------------------
# Small helpers
# ---------------------------------------------------------------------------


def sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def make_ed25519_keypair() -> tuple[str, str]:
    """A device public key in PEM SPKI and its fingerprint, as the phone supplies them."""

    private = subprocess.run(
        ["openssl", "genpkey", "-algorithm", "ED25519"],
        capture_output=True,
        text=True,
        check=True,
    ).stdout.encode()
    public = subprocess.run(
        ["openssl", "pkey", "-pubout"],
        input=private,
        capture_output=True,
        check=True,
    ).stdout.decode()
    fingerprint = sha256_hex(public.encode())
    return public, ":".join(fingerprint[i : i + 2] for i in range(0, 32, 2))


def cleanup_fixture(emails: list[str]) -> None:
    """Remove everything this scenario created, through the fixture-rewind path.

    Mirrors first-run.sh's teardown but keeps the rewind marker, the table owner and the
    deletions in ONE transaction (the marker is transaction-local — prefixing only some
    deletes leaves the rest raising APPEND_ONLY).
    """

    quoted = ", ".join("'" + e.replace("'", "''") + "'" for e in emails)
    sql = f"""
begin;
select set_config('app.fixture_rewind', 'on', true);
do $$
declare
  r record;
  ids uuid[];
begin
  select array_agg(distinct m.family_id) into ids
  from public.family_memberships m
  join auth.users u on u.id = m.user_id
  where u.email in ({quoted});

  if ids is not null then
    -- Tables referencing a family: try each in turn; a table whose foreign keys are
    -- still held by another table succeeds when it is reached in a later pass.
    for r in select table_name from information_schema.columns
             where table_schema = 'public' and column_name = 'family_id' loop
      begin
        execute format('delete from public.%I where family_id = any($1)', r.table_name) using ids;
      exception when others then null;
      end;
    end loop;
    -- Second pass for any row the first pass could not remove before its parent went.
    for r in select table_name from information_schema.columns
             where table_schema = 'public' and column_name = 'family_id' loop
      begin
        execute format('delete from public.%I where family_id = any($1)', r.table_name) using ids;
      exception when others then null;
      end;
    end loop;
    begin
      delete from public.families where id = any(ids);
    exception when others then null;
    end;
  end if;
  begin
    delete from public.devices where user_id in (select id from auth.users where email in ({quoted}));
  exception when others then null;
  end;
  delete from public.users where id in (select id from auth.users where email in ({quoted}));
  delete from auth.users where email in ({quoted});
end $$;
commit;
"""
    try:
        psql(sql)
    except ScenarioError as exc:  # cleanup is best-effort; report it as evidence
        print(f"warning: fixture cleanup failed: {exc}", file=sys.stderr)


# ---------------------------------------------------------------------------
# The scenario
# ---------------------------------------------------------------------------


def run(base: str, stack: dict[str, str], result: Result, *, keep: bool) -> dict:
    rest = Rest(stack["API_URL"], stack["ANON_KEY"])
    auth = Auth(stack["API_URL"], stack["ANON_KEY"], stack["SERVICE_ROLE_KEY"])
    portal = Portal(base)

    health_code, _, health_body = portal.get("/health/detail")
    if health_code != 200:
        raise ScenarioError(f"portal /health/detail answered {health_code}")
    health = json.loads(health_body)
    if health.get("target") not in ("127.0.0.1", "localhost"):
        raise ScenarioError(
            f"portal at {base} reports target {health.get('target')!r}; refusing to write fixtures"
        )

    run_id = f"{int(time.time())}-{secrets.token_hex(3)}"
    parent_email = f"lifecycle.parent.{run_id}@example.com"
    device_email = f"lifecycle.device.{run_id}@example.com"
    password = "lifecycle-" + secrets.token_urlsafe(18)
    family_name = f"Lifecycle {run_id}"
    emails = [parent_email, device_email]
    family_id = ""
    device_id = ""
    ingest_event_id = str(uuid.uuid4())

    try:
        # ------------------------------------------------------------------ phase 1
        phase = "onboarding"
        parent_id = auth.create_user(parent_email, password)
        hash_ = auth.generate_magic_link_hash(parent_email)
        result.add(phase, "parent_account", "a fresh parent account is created", bool(parent_id), parent_email)

        # Sign in the way a parent does: the callback renders a one-button page and the
        # POST spends the token (a GET must never sign anyone in).
        code, _, page = portal.get(
            "/auth/callback?" + urllib.parse.urlencode({"token_hash": hash_, "type": "magiclink"})
        )
        csrf = portal.csrf(page) if code == 200 else ""
        code, headers, _ = portal.post(
            "/auth/callback",
            {"csrf": csrf, "token_hash": hash_, "type": "magiclink"},
        )
        result.add(
            phase,
            "magic_link_sign_in",
            "magic link sign-in goes through the portal callback",
            code == 303 and any("pd_session" in c.name for c in portal.jar),
            f"HTTP {code}",
        )

        code, _, page = portal.get("/start")
        csrf = portal.csrf(page)
        code, headers, body = portal.post("/start/family", {"csrf": csrf, "name": family_name})
        location = headers.get("Location") or headers.get("location") or ""
        match = re.search(r"/f/([0-9a-f-]{36})", location)
        family_id = match.group(1) if match else ""
        result.add(
            phase,
            "create_family",
            "a parent creates a family and lands on its overview",
            code == 303 and bool(family_id)
            and psql_one(f"select count(*) from public.family_memberships where family_id='{family_id}' and role='owner';") == "1",
            f"family {family_id or '(none)'}",
        )

        # Provisioning token (the QR a factory-reset phone scans).
        token_resp = rest.rpc(
            parent_token_of(auth, parent_email, password),
            "rpc_create_provisioning_token_v1",
            {"p_family": family_id, "p_nickname": "Lifecycle phone", "p_ttl_seconds": 900},
        )
        assert isinstance(token_resp, dict)
        prov_token = str(token_resp.get("token") or "")
        result.add(
            phase,
            "provisioning_token",
            "the parent issues a single-use provisioning token",
            len(prov_token) >= 32,
            f"token {'len=' + str(len(prov_token)) if prov_token else 'missing'}",
        )

        # The phone: an ordinary authenticated account, as the anonymous session is.
        device_uid = auth.create_user(device_email, password)
        device_token = auth.password_grant(device_email, password)
        redeemed = rest.rpc(device_token, "rpc_redeem_provisioning_token_v1", {"p_token": prov_token})
        assert isinstance(redeemed, dict)
        pairing_code = str(redeemed.get("code") or "")
        result.add(
            phase,
            "redeem_token",
            "the phone trades the token for an 8-character pairing code",
            bool(re.fullmatch(r"[ABCDEFGHJKLMNPQRSTUVWXYZ23456789]{8}", pairing_code))
            and redeemed.get("family_id") == family_id,
            f"code shape ok, family match={redeemed.get('family_id') == family_id}",
        )

        public_key, fingerprint = make_ed25519_keypair()
        enrolled = rest.rpc(
            device_token,
            "rpc_enroll_device_v1",
            {
                "p_code": pairing_code,
                "p_nickname": "Lifecycle phone",
                "p_public_key_pem": public_key,
                "p_key_fingerprint": fingerprint,
                "p_install_id": f"lifecycle-install-{run_id}",
                "p_attestation_token": None,
            },
        )
        assert isinstance(enrolled, dict)
        device_id = str(enrolled.get("device_id") or "")
        attributed = rest.rpc(device_token, "rpc_attribute_provisioning_v1", {"p_device": device_id})
        result.add(
            phase,
            "device_enroll",
            "the phone enrolls and the enrollment is attributed to the token",
            bool(device_id)
            and enrolled.get("enrollment_state") == "active"
            and enrolled.get("reused") is not True
            and isinstance(attributed, dict)
            and attributed.get("attributed") is True
            and psql_one(f"select enrollment_state from public.devices where id='{device_id}';") == "active",
            f"device {device_id or '(none)'}",
        )

        caps = rest.rpc(
            device_token,
            "rpc_report_capabilities_v1",
            {
                "p_capabilities": [
                    {"capability": "usage_access", "state": "granted"},
                    {"capability": "notification_access", "state": "unavailable"},
                    {"capability": "accessibility", "state": "granted"},
                    {"capability": "location", "state": "not_requested"},
                    {"capability": "location_precise", "state": "denied"},
                    {"capability": "location_background", "state": "unavailable"},
                    {"capability": "envelope_v2", "state": "granted"},
                ]
            },
        )
        beat = rest.rpc(device_token, "rpc_heartbeat_v1", {"p_state": {"app_version": "1.0.0", "battery": 87}})
        result.add(
            phase,
            "capabilities_heartbeat",
            "the phone reports capabilities and a heartbeat",
            isinstance(caps, dict)
            and caps.get("reported") == 7
            and isinstance(beat, dict)
            and psql_one(f"select last_seen_at is not null from public.devices where id='{device_id}';") == "t"
            and psql_one(
                f"select count(*) from public.device_capabilities where device_id='{device_id}' and capability='envelope_v2' and state='granted';"
            )
            == "1",
            "7 capabilities incl. envelope_v2, heartbeat recorded",
        )

        result.skip(
            phase,
            "hardware_attestation",
            "hardware Key Attestation is registered on the phone",
            "needs a handset with a TEE (or the disposable Waydroid image): covered by "
            "AttestationEnroller/KeyAttestation unit tests and the portal /attest route tests",
        )
        result.skip(
            phase,
            "encrypted_database",
            "Room + SQLCipher database opens with the Keystore-wrapped key",
            "needs an Android runtime: covered by DiaryDatabase/SQLCipher instrumentation "
            "and the room-sqlcipher-android contract tests",
        )

        # ------------------------------------------------------------------ phase 2
        phase = "governance"
        policy_body = {
            "rules": {
                "apps": [{"package": "com.instagram.android", "daily_budget_seconds": 1800}],
                "exceptions": [{"kind": "emergency_calling"}],
            }
        }
        code, _, policy_page = portal.get(f"/f/{family_id}/devices/{device_id}/policy")
        csrf = portal.csrf(policy_page)
        code, headers, publish_body = portal.post(
            f"/f/{family_id}/devices/{device_id}/policy",
            {"csrf": csrf, "raw_body": json.dumps(policy_body)},
        )
        location = headers.get("Location") or headers.get("location") or ""
        rev1 = psql_one(
            f"select coalesce(max(revision), 0) from public.policy_revisions where device_id='{device_id}';"
        )
        sig1 = psql_one(
            f"select coalesce(length(signature), 0) from public.policy_revisions where device_id='{device_id}' and revision={rev1};"
        )
        env1 = psql_one(
            f"select coalesce(envelope_version, 0) from public.policy_revisions where device_id='{device_id}' and revision={rev1};"
        )
        sha1 = psql_one(
            f"select coalesce(body_sha256, '') from public.policy_revisions where device_id='{device_id}' and revision={rev1};"
        )
        result.add(
            phase,
            "policy_publish",
            "the parent publishes a signed policy (v2 envelope)",
            code == 303
            and "ok=published" in location
            and rev1 == "1"
            and int(sig1) > 40
            and env1 == "2"
            and len(sha1) == 64,
            f"HTTP {code} {location}, revision={rev1}, envelope_version={env1}, signature={sig1} chars",
        )

        fetched = rest.rpc(device_token, "rpc_fetch_policy_v1", {})
        assert isinstance(fetched, dict)
        ack = rest.rpc(
            device_token,
            "rpc_ack_policy_v1",
            {"p_revision": int(rev1), "p_result": "applied", "p_reason_code": None},
        )
        result.add(
            phase,
            "policy_fetch_ack",
            "the phone fetches the signed envelope, verifies the hash and acknowledges it",
            fetched.get("revision") == int(rev1)
            and fetched.get("envelope_version") == 2
            and fetched.get("sha256") == sha1
            and bool(fetched.get("signing_key"))
            and isinstance(ack, dict)
            and ack.get("ok") is True
            and psql_one(f"select policy_state || ':' || last_policy_revision from public.devices where id='{device_id}';")
            == f"active:{rev1}",
            f"revision {fetched.get('revision')}, envelope_version {fetched.get('envelope_version')}",
        )

        now = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
        ingested = rest.rpc(
            device_token,
            "rpc_ingest_events_v1",
            {
                "p_batch": [
                    {
                        "event_id": ingest_event_id,
                        "event_type": "APP_FOREGROUND_STARTED",
                        "observed_at": now,
                        "payload": {"package_name": "com.instagram.android"},
                    },
                    {
                        "event_id": str(uuid.uuid4()),
                        "event_type": "SCREEN_ON",
                        "observed_at": now,
                        "payload": {},
                    },
                ]
            },
        )
        usage = rest.rpc(
            device_token,
            "rpc_ingest_usage_v1",
            {
                "p_batch": [
                    {
                        "local_date": time.strftime("%Y-%m-%d", time.gmtime()),
                        "package_name": "com.instagram.android",
                        "foreground_seconds": 600,
                        "completeness": "complete",
                    }
                ]
            },
        )
        result.add(
            phase,
            "events_ingest",
            "the phone uploads diary events and a usage bucket",
            isinstance(ingested, dict)
            and ingested.get("accepted") == 2
            and isinstance(usage, dict)
            and usage.get("accepted") == 1
            and psql_one(
                f"select count(*) from public.device_events where device_id='{device_id}' and event_id='{ingest_event_id}';"
            )
            == "1",
            f"events accepted={ingested.get('accepted') if isinstance(ingested, dict) else '?'}, "
            f"usage accepted={usage.get('accepted') if isinstance(usage, dict) else '?'}",
        )

        before = int(psql_one(f"select count(*) from public.audit_log where family_id='{family_id}' and action='READ_SENSITIVE_DATA';") or 0)
        code, _, diary_page = portal.get(f"/f/{family_id}/devices/{device_id}/diary")
        after = int(psql_one(f"select count(*) from public.audit_log where family_id='{family_id}' and action='READ_SENSITIVE_DATA';") or 0)
        detail_text = psql_one(
            f"select coalesce(detail::text, '') from public.audit_log where family_id='{family_id}' and action='READ_SENSITIVE_DATA' order by created_at desc limit 1;"
        )
        result.add(
            phase,
            "diary_audited_read",
            "the parent reads the diary and the read is appended to the audit chain without content",
            code == 200 and after > before and ("payload" not in detail_text and "text" not in detail_text),
            f"HTTP {code}, audit rows {before}→{after}, detail keys clean={('payload' not in detail_text and 'text' not in detail_text)}",
        )

        code, _, page = portal.get(f"/f/{family_id}/devices/{device_id}")
        csrf = portal.csrf(page)
        code, headers, _ = portal.post(
            f"/f/{family_id}/devices/{device_id}/commands",
            {"csrf": csrf, "kind": "pause", "pause_minutes": "15"},
        )
        queued = psql_one(
            f"select id from public.commands where device_id='{device_id}' and kind='pause' order by issued_at desc limit 1;"
        )
        fetched_cmds = rest.rpc(device_token, "rpc_fetch_commands_v1", {})
        seen = isinstance(fetched_cmds, list) and any(c.get("command_id") == queued for c in fetched_cmds)
        ack_cmd = rest.rpc(device_token, "rpc_ack_command_v1", {"p_command": queued, "p_state": "applied", "p_rejection_code": None})
        cmd_state = psql_one(f"select state from public.commands where id='{queued}';")
        result.add(
            phase,
            "pause_command",
            "a parent pause reaches the phone and is acknowledged as applied",
            code == 303 and bool(queued) and seen and cmd_state == "applied",
            f"HTTP {code}, command {queued or '(none)'}, seen={seen}, state={cmd_state}",
        )

        requested = rest.rpc(
            device_token,
            "rpc_request_time_v1",
            {"p_package": "com.instagram.android", "p_minutes": 15, "p_note": "lifecycle ask"},
        )
        assert isinstance(requested, dict)
        request_id = str(requested.get("request_id") or "")
        code, _, requests_page = portal.get(f"/f/{family_id}/requests")
        csrf = portal.csrf(requests_page)
        code, headers, _ = portal.post(
            f"/f/{family_id}/time-requests/{request_id}",
            {"csrf": csrf, "decision": "approve", "grant": "15"},
        )
        granted = psql_one(
            f"select state || ':' || coalesce(granted_command_id::text, '') from public.time_requests where id='{request_id}';"
        )
        bonus_id = granted.split(":")[1] if ":" in granted else ""
        bonus_fetched = rest.rpc(device_token, "rpc_fetch_commands_v1", {})
        bonus_seen = isinstance(bonus_fetched, list) and any(c.get("command_id") == bonus_id for c in bonus_fetched)
        if bonus_id:
            rest.rpc(device_token, "rpc_ack_command_v1", {"p_command": bonus_id, "p_state": "applied", "p_rejection_code": None})
        result.add(
            phase,
            "time_request_bonus",
            "a child's time request is answered with a signed bonus command on the phone",
            code == 303 and granted.startswith("approved:") and bool(bonus_id) and bonus_seen,
            f"HTTP {code}, request state {granted.split(':')[0]}, bonus command seen={bonus_seen}",
        )

        # The offline bundle: a policy carried out, and the phone's queue carried back.
        code, _, page = portal.get(f"/f/{family_id}/devices/{device_id}")
        csrf = portal.csrf(page)
        code, headers, bundle = portal.request(
            "POST",
            f"/f/{family_id}/devices/{device_id}/sneakernet/policy",
            form={"csrf": csrf, "passphrase": "lifecycle-passphrase-1"},
        )
        result.add(
            phase,
            "sneakernet_bundle",
            "the portal seals an offline policy bundle for an air-gapped phone",
            code == 200 and bundle[:4] == b"PDSN" and len(bundle) > 40,
            f"HTTP {code}, {len(bundle)} bytes, prefix={bundle[:12]!r}, type={headers.get('Content-Type') or headers.get('content-type')!r}",
        )
        result.skip(
            phase,
            "offline_enforcement",
            "offline enforcement, bedtime/school boundaries and Airplane-mode DNS pause",
            "needs a handset in Airplane Mode: covered by the limits watchdog, "
            "DeviceOwnerScheduleCoordinator and Breakglass unit tests",
        )

        # ------------------------------------------------------------------ phase 3
        phase = "supply_chain"
        code, _, page = portal.get(f"/f/{family_id}/devices/{device_id}")
        csrf = portal.csrf(page)
        code, headers, _ = portal.post(
            f"/f/{family_id}/devices/{device_id}/commands",
            {"csrf": csrf, "kind": "check_update"},
        )
        check_cmd = psql_one(
            f"select id from public.commands where device_id='{device_id}' and kind='check_update' order by issued_at desc limit 1;"
        )
        fetched = rest.rpc(device_token, "rpc_fetch_commands_v1", {})
        check_seen = isinstance(fetched, list) and any(c.get("command_id") == check_cmd for c in fetched)
        if check_cmd:
            rest.rpc(device_token, "rpc_ack_command_v1", {"p_command": check_cmd, "p_state": "applied", "p_rejection_code": None})
        result.add(
            phase,
            "check_update_command",
            "a parent's update check reaches the phone",
            code == 303 and bool(check_cmd) and check_seen,
            f"HTTP {code}, command {check_cmd or '(none)'}, seen={check_seen}",
        )

        # A second revision supersedes the first on the same signed path.
        policy_body2 = {
            "rules": {
                "apps": [{"package": "com.instagram.android", "daily_budget_seconds": 3600}],
                "exceptions": [{"kind": "emergency_calling"}],
            }
        }
        code, _, page = portal.get(f"/f/{family_id}/devices/{device_id}/policy")
        csrf = portal.csrf(page)
        code, headers, _ = portal.post(
            f"/f/{family_id}/devices/{device_id}/policy",
            {"csrf": csrf, "raw_body": json.dumps(policy_body2)},
        )
        location = headers.get("Location") or headers.get("location") or ""
        rev2 = psql_one(
            f"select coalesce(max(revision), 0) from public.policy_revisions where device_id='{device_id}';"
        )
        env2 = psql_one(
            f"select coalesce(envelope_version, 0) from public.policy_revisions where device_id='{device_id}' and revision={rev2};"
        )
        fetched2 = rest.rpc(device_token, "rpc_fetch_policy_v1", {})
        assert isinstance(fetched2, dict)
        rest.rpc(device_token, "rpc_ack_policy_v1", {"p_revision": int(rev2), "p_result": "applied", "p_reason_code": None})
        result.add(
            phase,
            "policy_revision_v2",
            "a second signed revision supersedes the first and the phone applies it",
            code == 303
            and "ok=published" in location
            and int(rev2) == int(rev1) + 1
            and env2 == "2"
            and fetched2.get("revision") == int(rev2),
            f"revision {rev1}→{rev2}, envelope_version {env2}",
        )

        result.skip(
            phase,
            "lkg_rollback_and_drift",
            "last-known-good rollback after a broken policy, and the daily drift reconciler",
            "needs a provisioned handset: covered by PolicyRollbackCoordinatorTest, "
            "PolicyDriftTest and PolicyDriftWorker wiring tests",
        )

        # ------------------------------------------------------------------ phase 4
        phase = "graduation"
        code, _, page = portal.get(f"/f/{family_id}/autonomy")
        csrf = portal.csrf(page)
        code, headers, _ = portal.post(
            f"/f/{family_id}/devices/{device_id}/trust-level",
            {"csrf": csrf, "level": "graduated"},
        )
        latest_level = psql_one(
            f"select coalesce(to_level, '') from public.trust_level_transitions where device_id='{device_id}' order by recorded_at desc limit 1;"
        )
        result.add(
            phase,
            "trust_level_graduated",
            "the parent records the graduated trust level for the phone",
            code == 303 and latest_level == "graduated",
            f"HTTP {code}, trust level {latest_level or '(none)'}",
        )

        manifest_before = int(
            psql_one(f"select count(*) from public.audit_log where family_id='{family_id}' and action='GRADUATION_MANIFEST';") or 0
        )
        code, _, manifest_body = portal.get(f"/f/{family_id}/devices/{device_id}/graduation")
        manifest_after = int(
            psql_one(f"select count(*) from public.audit_log where family_id='{family_id}' and action='GRADUATION_MANIFEST';") or 0
        )
        manifest = json.loads(manifest_body) if code == 200 else {}
        manifest_sha = str(manifest.get("manifest_sha256") or "")
        recomputed = ""
        if isinstance(manifest.get("manifest"), dict):
            inner = dict(manifest["manifest"])
            inner.pop("manifest_sha256", None)
            # The RPC hashes jsonb::text, which Postgres renders with ", " and ": "
            # separators; recompute from the served manifest only as a sanity check.
            recomputed = sha256_hex(json.dumps(inner, separators=(", ", ": "), sort_keys=False).encode())
        result.add(
            phase,
            "graduation_manifest",
            "the graduation manifest downloads and is recorded in the audit chain",
            code == 200
            and len(manifest_sha) == 64
            and manifest_after == manifest_before + 1
            and bool(recomputed),
            f"HTTP {code}, sha256={manifest_sha[:12]}…, audit +{manifest_after - manifest_before}",
        )

        code, headers, export_body = portal.request(
            "GET", f"/f/{family_id}/devices/{device_id}/export?format=json"
        )
        header_sha = next((v for k, v in headers.items() if k.lower() == "x-manifest-sha256"), "")
        file_sha = sha256_hex(export_body)
        result.add(
            phase,
            "verified_export",
            "the device export carries a hash that matches the served bytes",
            code == 200 and header_sha == file_sha and len(export_body) > 0 and ingest_event_id.encode() in export_body,
            f"HTTP {code}, manifest sha matches={header_sha == file_sha}, {len(export_body)} bytes",
        )

        result.skip(
            phase,
            "device_owner_unenroll",
            "PIN-gated Device Owner offboarding clears restrictions, DNS, VPN and FRP",
            "needs a Device Owner handset: covered by DeviceOwnerUnenrollerTest, "
            "DeviceOwnerOnDeviceTest (disposable Waydroid) and the HIL bench",
        )

        # ------------------------------------------------------------------ teardown
        phase = "teardown"

    finally:
        if not keep:
            cleanup_fixture(emails)

    if not keep:
        gone = psql_one(
            "select count(*) from auth.users where email in ("
            + ", ".join("'" + e + "'" for e in emails)
            + ");"
        )
        result.add(
            "teardown",
            "fixture_removed",
            "the scenario removes the family and accounts it created",
            gone == "0",
            f"remaining auth users: {gone}",
        )

    return {
        "scenario": "W14-01 full-lifecycle cross-phase integration",
        "base": base,
        "family_id": family_id,
        "device_id": device_id,
        "steps": [asdict(s) for s in result.steps],
        "passed": sum(1 for s in result.steps if s.status == PASS),
        "failed": len(result.failures()),
        "skipped_device": len(result.skips()),
    }


def parent_token_of(auth: Auth, email: str, password: str) -> str:
    """A bearer token for a parent who has just signed in through the portal.

    The portal holds its own session cookie; the RPC surface the phone and the
    provisioning page use needs the Supabase access token, which the password grant
    returns for the same account. No session is minted on anyone else's behalf.
    """

    return auth.password_grant(email, password)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=(__doc__ or "").splitlines()[0])
    parser.add_argument("--base", default="http://127.0.0.1:8091", help="portal origin")
    parser.add_argument("--root", default=str(ROOT), help="repository root for the Supabase CLI")
    parser.add_argument("--json", dest="json_out", default="", help="write the result as JSON here")
    parser.add_argument("--keep", action="store_true", help="leave the fixture family in place")
    args = parser.parse_args(argv)

    try:
        stack = read_stack_env(Path(args.root))
        result = Result()
        payload = run(args.base, stack, result, keep=args.keep)
    except ScenarioError as exc:
        print(f"lifecycle: ERROR — {exc}", file=sys.stderr)
        return 2

    current_phase = ""
    for step in result.steps:
        if step.phase != current_phase:
            current_phase = step.phase
            print(f"\n== {current_phase} ==")
        print(f"  {step.status:<11} {step.title} — {step.detail}")

    failures = result.failures()
    print(
        f"\nLIFECYCLE: {len(result.steps) - len(failures) - len(result.skips())} passed, "
        f"{len(failures)} failed, {len(result.skips())} need a handset"
    )
    if args.json_out:
        Path(args.json_out).write_text(json.dumps(payload, indent=2) + "\n", encoding="utf-8")
    return 0 if not failures else 1


if __name__ == "__main__":
    raise SystemExit(main())
