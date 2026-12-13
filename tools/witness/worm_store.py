#!/usr/bin/env python3
"""Reading the parent's WORM bucket: a local mirror, or S3/R2 over signed requests.

The monitor runs inside the *parent's* account, so it needs credentials the maintainer never
sees, and it needs to work with nothing installed. Both points rule out the AWS SDK: the
parent is a person who was told "two minutes", not someone with a Python environment. So the
S3 path is `urllib` plus SigV4 signed by hand (`sigv4_headers`, pinned against botocore's own
output in `fixtures/sigv4-vectors.json`).

Two things this module deliberately does *not* do:

* **It never trusts a body it has not hashed.** `StoredObject` carries the bytes; the digest
  is computed by the caller from those bytes, never read out of the object's own JSON.
* **It never decides that a bucket is immutable because someone said so.** Retention is read
  from the storage's own metadata (`x-amz-object-lock-mode` / `x-amz-object-lock-retain-until-date`
  per object, `?object-lock` per bucket) and from the bucket policy, and the monitor refuses
  to report healthy when it cannot see them. A local mirror is not WORM and says so.

The write-token scope check (`check_write_scope`) is the counterpart of that paranoia: the
server holds a token that may only ever append under two prefixes (`R9-WO-03`), and the
parent's bucket policy is where that is actually enforced. The monitor reads the policy and
refuses a policy that could delete, overwrite or reach outside those prefixes.
"""

from __future__ import annotations

import datetime as dt
import hashlib
import hmac
import json
import os
import re
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ElementTree
from dataclasses import dataclass, field
from pathlib import Path

S3_NAMESPACE = "{http://s3.amazonaws.com/doc/2006-03-01/}"

# S3 answers with XML, and this code parses it with the standard library. There is no
# third-party dependency to reach for here (that is the whole point of this module), so the
# mitigations are the ones available: the endpoint is the bucket the parent configured, a
# body larger than this cap is refused before it is parsed, and `ElementTree` refuses
# undefined entities. Internal entity amplification ("billion laughs") is bounded by that
# size cap because expansion grows from the input that arrived.
MAX_XML_BYTES = 8 * 1024 * 1024

# Actions that would let the holder rewrite history rather than append to it. `s3:PutObject`
# is deliberately absent: appending is the token's whole job, and immutability comes from
# Object Lock, not from withholding the write.
DESTRUCTIVE_ACTIONS = {
    "s3:DeleteObject",
    "s3:DeleteObjectVersion",
    "s3:DeleteObjectTagging",
    "s3:PutObjectAcl",
    "s3:PutObjectVersionAcl",
    "s3:PutObjectTagging",
    "s3:PutBucketPolicy",
    "s3:PutBucketObjectLockConfiguration",
    "s3:PutBucketVersioning",
    "s3:PutLifecycleConfiguration",
    "s3:BypassGovernanceRetention",
    "s3:*",
    "*",
}


class StoreError(Exception):
    """The store could not be read. Never conflated with 'the store is empty'."""


@dataclass(frozen=True)
class ObjectMeta:
    key: str
    size: int
    last_modified: dt.datetime
    etag: str | None = None
    retention_mode: str | None = None
    retain_until: dt.datetime | None = None
    source: str = "local"


@dataclass(frozen=True)
class StoredObject:
    meta: ObjectMeta
    body: bytes

    def json(self) -> dict:
        try:
            value = json.loads(self.body)
        except json.JSONDecodeError as error:
            raise StoreError(f"{self.meta.key} is not JSON: {error}") from None
        if not isinstance(value, dict):
            raise StoreError(f"{self.meta.key} is not a JSON object")
        return value


@dataclass(frozen=True)
class LockPosture:
    """What the storage itself says about immutability, and whether that is enough."""

    mode: str | None
    retain_days: int | None
    source: str
    problems: tuple[str, ...] = field(default_factory=tuple)

    @property
    def compliant(self) -> bool:
        return self.mode == "COMPLIANCE" and not self.problems

    @property
    def retain_until(self) -> dt.datetime | None:
        if not self.retain_days:
            return None
        return dt.datetime.now(dt.timezone.utc) + dt.timedelta(days=self.retain_days)


# --------------------------------------------------------------------------- SigV4


def _uri_encode(value: str, safe: str = "-_.~") -> str:
    return urllib.parse.quote(value, safe=safe)


def canonical_query(query: str) -> str:
    """Sort and encode query parameters the way SigV4 requires."""
    pairs = []
    for key, value in urllib.parse.parse_qsl(query, keep_blank_values=True):
        pairs.append((_uri_encode(key), _uri_encode(value)))
    pairs.sort()
    return "&".join(f"{key}={value}" for key, value in pairs)


def sigv4_headers(
    method: str,
    url: str,
    *,
    region: str,
    access_key: str,
    secret_key: str,
    timestamp: dt.datetime,
    payload_sha256: str,
    session_token: str | None = None,
    service: str = "s3",
) -> dict[str, str]:
    """The headers that authenticate one request. Pure function of its arguments."""
    parsed = urllib.parse.urlsplit(url)
    amz_date = timestamp.strftime("%Y%m%dT%H%M%SZ")
    datestamp = timestamp.strftime("%Y%m%d")
    canonical_uri = "/".join(_uri_encode(segment) for segment in parsed.path.split("/")) or "/"
    if not canonical_uri.startswith("/"):
        canonical_uri = "/" + canonical_uri

    headers = {
        "host": parsed.netloc,
        "x-amz-content-sha256": payload_sha256,
        "x-amz-date": amz_date,
    }
    if session_token:
        headers["x-amz-security-token"] = session_token
    signed_headers = ";".join(sorted(headers))
    canonical_headers = "".join(f"{name}:{headers[name].strip()}\n" for name in sorted(headers))

    canonical_request = "\n".join(
        [
            method.upper(),
            canonical_uri,
            canonical_query(parsed.query),
            canonical_headers,
            signed_headers,
            payload_sha256,
        ]
    )
    scope = f"{datestamp}/{region}/{service}/aws4_request"
    string_to_sign = "\n".join(
        [
            "AWS4-HMAC-SHA256",
            amz_date,
            scope,
            hashlib.sha256(canonical_request.encode("utf-8")).hexdigest(),
        ]
    )

    def _sign(key: bytes, message: str) -> bytes:
        return hmac.new(key, message.encode("utf-8"), hashlib.sha256).digest()

    signing_key = _sign(
        _sign(_sign(_sign(("AWS4" + secret_key).encode("utf-8"), datestamp), region), service),
        "aws4_request",
    )
    signature = hmac.new(signing_key, string_to_sign.encode("utf-8"), hashlib.sha256).hexdigest()

    out = {
        "Host": parsed.netloc,
        "x-amz-date": amz_date,
        "x-amz-content-sha256": payload_sha256,
        "Authorization": (
            f"AWS4-HMAC-SHA256 Credential={access_key}/{scope}, "
            f"SignedHeaders={signed_headers}, Signature={signature}"
        ),
    }
    if session_token:
        out["x-amz-security-token"] = session_token
    return out


def _parse_http_date(value: str | None) -> dt.datetime:
    if not value:
        raise StoreError("response has no Last-Modified")
    try:
        parsed = dt.datetime.strptime(value, "%a, %d %b %Y %H:%M:%S %Z")
    except ValueError:
        try:
            parsed = dt.datetime.strptime(value, "%Y-%m-%dT%H:%M:%S.%fZ")
        except ValueError as error:
            raise StoreError(f"unreadable timestamp {value!r}") from error
    return parsed.replace(tzinfo=dt.timezone.utc)


class S3WormStore:
    """An S3-compatible bucket (AWS S3 or Cloudflare R2), read-only."""

    def __init__(
        self,
        endpoint: str,
        bucket: str,
        *,
        access_key: str,
        secret_key: str,
        region: str = "auto",
        session_token: str | None = None,
        timeout: float = 20.0,
        now=None,
    ) -> None:
        self.endpoint = endpoint.rstrip("/")
        self.bucket = bucket
        self.access_key = access_key
        self.secret_key = secret_key
        self.region = region
        self.session_token = session_token
        self.timeout = timeout
        self._now = now or (lambda: dt.datetime.now(dt.timezone.utc))

    # -- transport ---------------------------------------------------------
    def _request(self, method: str, url: str, payload: bytes = b"") -> tuple[int, dict, bytes]:
        digest = hashlib.sha256(payload).hexdigest()
        headers = sigv4_headers(
            method,
            url,
            region=self.region,
            access_key=self.access_key,
            secret_key=self.secret_key,
            timestamp=self._now(),
            payload_sha256=digest,
            session_token=self.session_token,
        )
        request = urllib.request.Request(url, method=method, headers=headers, data=payload or None)
        try:
            with urllib.request.urlopen(request, timeout=self.timeout) as response:
                return response.status, dict(response.headers), response.read()
        except urllib.error.HTTPError as error:
            body = error.read()
            if error.code in (403, 404):
                return error.code, dict(error.headers or {}), body
            raise StoreError(f"{method} {url} -> HTTP {error.code}") from None
        except (urllib.error.URLError, TimeoutError, OSError) as error:
            raise StoreError(f"{method} {url} unreachable: {error}") from None

    def _bucket_url(self, query: str = "") -> str:
        suffix = f"/{self.bucket}"
        return f"{self.endpoint}{suffix}" + (f"?{query}" if query else "")

    def _object_url(self, key: str) -> str:
        return f"{self.endpoint}/{self.bucket}/{_uri_encode(key, safe='-_.~/')}"

    # -- reading -----------------------------------------------------------
    def list(self, prefix: str) -> list[ObjectMeta]:
        collected: list[ObjectMeta] = []
        token = None
        while True:
            query = f"list-type=2&prefix={_uri_encode(prefix, safe='')}&max-keys=1000"
            if token:
                query += f"&continuation-token={_uri_encode(token, safe='')}"
            status, _, body = self._request("GET", self._bucket_url(query))
            if status != 200:
                raise StoreError(f"list {prefix} -> HTTP {status}")
            if len(body) > MAX_XML_BYTES:
                raise StoreError("list response is larger than the parse cap")
            root = ElementTree.fromstring(body)
            for item in root.findall(f"{S3_NAMESPACE}Contents"):
                key = item.findtext(f"{S3_NAMESPACE}Key") or ""
                size_text = item.findtext(f"{S3_NAMESPACE}Size") or "0"
                modified = item.findtext(f"{S3_NAMESPACE}LastModified")
                etag = (item.findtext(f"{S3_NAMESPACE}ETag") or "").strip('"') or None
                collected.append(
                    ObjectMeta(
                        key=key,
                        size=int(size_text),
                        last_modified=_parse_http_date(modified),
                        etag=etag,
                        source="s3",
                    )
                )
            token = root.findtext(f"{S3_NAMESPACE}NextContinuationToken")
            truncated = (root.findtext(f"{S3_NAMESPACE}IsTruncated") or "false").lower() == "true"
            if not truncated or not token:
                return collected

    def head(self, key: str) -> ObjectMeta:
        status, headers, _ = self._request("HEAD", self._object_url(key))
        if status != 200:
            raise StoreError(f"head {key} -> HTTP {status}")
        lowered = {name.lower(): value for name, value in headers.items()}
        retain_until = None
        if lowered.get("x-amz-object-lock-retain-until-date"):
            retain_until = _parse_http_date(lowered["x-amz-object-lock-retain-until-date"])
        return ObjectMeta(
            key=key,
            size=int(lowered.get("content-length") or 0),
            last_modified=_parse_http_date(lowered.get("last-modified")),
            etag=(lowered.get("etag") or "").strip('"') or None,
            retention_mode=lowered.get("x-amz-object-lock-mode"),
            retain_until=retain_until,
            source="s3",
        )

    def get(self, key: str) -> StoredObject:
        status, headers, body = self._request("GET", self._object_url(key))
        if status != 200:
            raise StoreError(f"get {key} -> HTTP {status}")
        lowered = {name.lower(): value for name, value in headers.items()}
        retain_until = None
        if lowered.get("x-amz-object-lock-retain-until-date"):
            retain_until = _parse_http_date(lowered["x-amz-object-lock-retain-until-date"])
        meta = ObjectMeta(
            key=key,
            size=len(body),
            last_modified=_parse_http_date(lowered.get("last-modified")),
            etag=(lowered.get("etag") or "").strip('"') or None,
            retention_mode=lowered.get("x-amz-object-lock-mode"),
            retain_until=retain_until,
            source="s3",
        )
        return StoredObject(meta=meta, body=body)

    def bucket_policy(self) -> dict | None:
        status, _, body = self._request("GET", self._bucket_url("policy"))
        if status != 200:
            return None
        try:
            return json.loads(body)
        except json.JSONDecodeError:
            raise StoreError("bucket policy is not JSON") from None

    def lock_posture(self) -> LockPosture:
        status, _, body = self._request("GET", self._bucket_url("object-lock"))
        if status != 200:
            return LockPosture(None, None, "s3", ("object_lock_not_enabled",))
        if len(body) > MAX_XML_BYTES:
            raise StoreError("object-lock response is larger than the parse cap")
        root = ElementTree.fromstring(body)
        mode = root.findtext(f".//{S3_NAMESPACE}Mode")
        days_text = root.findtext(f".//{S3_NAMESPACE}Days")
        days = int(days_text) if days_text and days_text.isdigit() else None
        problems: list[str] = []
        if mode != "COMPLIANCE":
            problems.append(f"lock_mode_{mode or 'absent'}")
        if not days or days < 90:
            problems.append("retention_below_90_days")
        return LockPosture(mode, days, "s3", tuple(problems))


LOCK_FILE = "worm-lock.json"
POLICY_FILE = "worm-policy.json"
# Sidecars are how a directory records what a real bucket would answer with a response
# header. They are metadata *about* an object and must never be read as one.
META_SUFFIX = ".meta.json"


class LocalWormStore:
    """A directory that behaves like a bucket, for tests and for a parent's own mirror.

    A directory is *not* WORM, and this class says so unless `worm-lock.json` describes a
    storage that is: the point of the monitor's lock check is that it fails when nobody
    configured immutability, and a fake store that always looked compliant would test the
    happy path of a control that never fires.
    """

    def __init__(self, root: str | Path) -> None:
        self.root = Path(root)
        if not self.root.is_dir():
            raise StoreError(f"{self.root} is not a directory")

    def _meta_path(self, key: str) -> Path:
        return self.root / key

    def list(self, prefix: str) -> list[ObjectMeta]:
        if not self.root.is_dir():
            # A missing directory is not an empty bucket. Reporting "no checkpoints yet" for a
            # mirror that was unmounted would be the monitor's own version of the silence it
            # exists to notice.
            raise StoreError(f"{self.root} is not a directory")
        out: list[ObjectMeta] = []
        for path in sorted(self.root.rglob("*.json")):
            key = path.relative_to(self.root).as_posix()
            if not key.startswith(prefix):
                continue
            if key in (LOCK_FILE, POLICY_FILE) or key.endswith(META_SUFFIX):
                continue
            stat = path.stat()
            sidecar = _read_sidecar(path)
            out.append(
                ObjectMeta(
                    key=key,
                    size=stat.st_size,
                    last_modified=sidecar.get("last_modified")
                    or dt.datetime.fromtimestamp(stat.st_mtime, dt.timezone.utc),
                    etag=hashlib.sha256(path.read_bytes()).hexdigest(),
                    retention_mode=sidecar.get("retention_mode"),
                    retain_until=sidecar.get("retain_until"),
                    source="local",
                )
            )
        return out

    def head(self, key: str) -> ObjectMeta:
        path = self._meta_path(key)
        if not path.is_file():
            raise StoreError(f"{key} not found")
        stat = path.stat()
        sidecar = _read_sidecar(path)
        return ObjectMeta(
            key=key,
            size=stat.st_size,
            last_modified=sidecar.get("last_modified")
            or dt.datetime.fromtimestamp(stat.st_mtime, dt.timezone.utc),
            etag=hashlib.sha256(path.read_bytes()).hexdigest(),
            retention_mode=sidecar.get("retention_mode"),
            retain_until=sidecar.get("retain_until"),
            source="local",
        )

    def get(self, key: str) -> StoredObject:
        return StoredObject(meta=self.head(key), body=self._meta_path(key).read_bytes())

    def bucket_policy(self) -> dict | None:
        path = self.root / POLICY_FILE
        if not path.is_file():
            return None
        try:
            return json.loads(path.read_text("utf-8"))
        except json.JSONDecodeError:
            raise StoreError("bucket policy is not JSON") from None

    def lock_posture(self) -> LockPosture:
        path = self.root / LOCK_FILE
        if not path.is_file():
            return LockPosture(None, None, "local", ("object_lock_not_enabled",))
        try:
            value = json.loads(path.read_text("utf-8"))
        except json.JSONDecodeError:
            return LockPosture(None, None, "local", ("object_lock_unreadable",))
        mode = value.get("mode")
        days = value.get("retain_days")
        problems: list[str] = []
        if mode != "COMPLIANCE":
            problems.append(f"lock_mode_{mode or 'absent'}")
        if not isinstance(days, int) or days < 90:
            problems.append("retention_below_90_days")
        return LockPosture(mode, days if isinstance(days, int) else None, "local", tuple(problems))


def _read_sidecar(path: Path) -> dict:
    sidecar_path = path.with_suffix(path.suffix + META_SUFFIX)
    if not sidecar_path.is_file():
        return {}
    try:
        raw = json.loads(sidecar_path.read_text("utf-8"))
    except json.JSONDecodeError:
        return {}
    out: dict = {}
    if raw.get("last_modified"):
        out["last_modified"] = dt.datetime.fromisoformat(
            str(raw["last_modified"]).replace("Z", "+00:00")
        )
    if raw.get("retention_mode"):
        out["retention_mode"] = str(raw["retention_mode"])
    if raw.get("retain_until"):
        out["retain_until"] = dt.datetime.fromisoformat(
            str(raw["retain_until"]).replace("Z", "+00:00")
        )
    return out


# --------------------------------------------------------------------------- policy


def allowed_prefixes(family_hash: str) -> tuple[str, ...]:
    """The only two places a server-side write token may touch (`R9-WO-03`)."""
    return (f"checkpoints/{family_hash}/", f"backups/{family_hash}/")


def _within_prefix(resource: str, prefix: str) -> bool:
    """True only when `resource` addresses files under `prefix` and nothing beside them.

    `checkpoints/<family>/*` and `checkpoints/<family>/2026/*` are both inside; `checkpoints/*`,
    `*` and any other family's prefix are not. Getting this the wrong way round is the failure
    that matters: a token that can rewrite the whole bucket would read as "scoped".
    """
    if not isinstance(resource, str):
        return False
    match = re.match(r"^arn:aws:s3:::([^/]+)/(.*)$", resource)
    if not match:
        return False
    _, tail = match.groups()
    return tail.startswith(prefix)


def check_write_scope(policy: dict | None, family_hash: str) -> tuple[str, ...]:
    """Findings against the write-token rule: empty means the policy is scoped.

    Every `Allow` statement that can mutate an object is examined. Statements that cannot
    write (`s3:GetObject`, `s3:ListBucket`) are ignored: reading more than the token needs is
    a separate question, and the monitor's job here is the append-only boundary.
    """
    if policy is None:
        return ("bucket_policy_unreadable",)
    statements = policy.get("Statement")
    if isinstance(statements, dict):
        statements = [statements]
    if not isinstance(statements, list) or not statements:
        return ("bucket_policy_empty",)

    prefixes = allowed_prefixes(family_hash)
    findings: list[str] = []
    for index, statement in enumerate(statements):
        if not isinstance(statement, dict) or statement.get("Effect") != "Allow":
            continue
        actions = statement.get("Action")
        if isinstance(actions, str):
            actions = [actions]
        if not isinstance(actions, list):
            continue
        writable = [str(action) for action in actions if "PutObject" in str(action) or "*" == str(action)]
        destructive = sorted({str(a) for a in actions if str(a) in DESTRUCTIVE_ACTIONS})
        if destructive:
            findings.append(f"statement_{index}_destructive:{','.join(destructive)}")
        if not writable:
            continue
        resources = statement.get("Resource")
        if isinstance(resources, str):
            resources = [resources]
        if not isinstance(resources, list) or not resources:
            findings.append(f"statement_{index}_no_resource")
            continue
        if not any(
            _within_prefix(str(resource), prefix) for resource in resources for prefix in prefixes
        ):
            findings.append(
                f"statement_{index}_outside_scoped_prefixes:{','.join(str(r) for r in resources)}"
            )
    return tuple(findings)


def open_store(spec: str, **kwargs) -> object:
    """`local:/path` or `s3:<endpoint>|<bucket>|<region>` — the monitor's one entry point."""
    if spec.startswith("local:"):
        return LocalWormStore(spec[len("local:") :])
    if spec.startswith("s3:"):
        endpoint, _, rest = spec[len("s3:") :].partition("|")
        bucket, _, region = rest.partition("|")
        if not endpoint or not bucket:
            raise StoreError("expected s3:<endpoint>|<bucket>|<region>")
        access_key = os.environ.get("PD_WORM_ACCESS_KEY", "")
        secret_key = os.environ.get("PD_WORM_SECRET_KEY", "")
        if not access_key or not secret_key:
            raise StoreError("PD_WORM_ACCESS_KEY and PD_WORM_SECRET_KEY must be set")
        return S3WormStore(
            endpoint,
            bucket,
            access_key=access_key,
            secret_key=secret_key,
            region=region or "auto",
            session_token=os.environ.get("PD_WORM_SESSION_TOKEN") or None,
            timeout=kwargs.get("timeout", 20.0),
            now=kwargs.get("now"),
        )
    raise StoreError(f"unknown store spec {spec!r}")
