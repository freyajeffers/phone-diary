#!/usr/bin/env python3
"""Red-team run: point six attacks at this repository and see which ones it refuses.

Why this exists
---------------

Every other gate in this repository proves a *feature*. This one proves the
*absence* of a way past it, and it is written from the attacker's side: each
entry names an adversary from `docs/15-threat-model.md`, the STRIDE category it
falls under, the severity if the attack succeeds, and the single artifact the
defence lives in. Running it answers one question a parent, a reviewer or a
release manager actually asks — "did anything get through today?" — and it
answers with a verdict per attack rather than a wall of green tests.

Three verdicts, and the third one is the reason the tool exists:

``BLOCKED``   the attack was executed and the repository refused it.
``BYPASSED``  the attack was executed and it worked. This is a finding.
``UNKNOWN``   the attack could not be executed (no database, no jarsigner, no
              pgTAP log from this run). An unknown is never reported as a pass:
              "we did not look" and "we looked and it was fine" are different
              facts, and collapsing them is how a security gate lies.

Exit codes: 0 every attack ran and was blocked; 1 at least one attack got
through; 3 nothing got through but something could not be run.

Attacks are not invented here. Each one either executes a check that already
lives beside the code it attacks (the pgTAP authorization sweep, the F-Droid
mirror's own verifier, the version-order gate) or inspects the shipped artifact
for a defence the model claims is there. `docs/15-threat-model.md` §7 carries the
traceability table; `tools/test_redteam.py` proves each attack can fail.

Usage:

    python3 tools/redteam/redteam.py                    # run everything
    python3 tools/redteam/redteam.py --tap /tmp/x.tap   # verify the pgTAP that ran
    python3 tools/redteam/redteam.py --only RT-AND-01   # one attack
    python3 tools/redteam/redteam.py --json r.json --markdown r.md
"""

from __future__ import annotations

import argparse
import importlib.util
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable, Iterable

ROOT = Path(__file__).resolve().parents[2]

BLOCKED = "BLOCKED"
BYPASSED = "BYPASSED"
UNKNOWN = "UNKNOWN"


# ---------------------------------------------------------------------------
# Reading the target
# ---------------------------------------------------------------------------


class Tree:
    """The filesystem an attack reads, behind one interface so a test can lie about it."""

    def __init__(self, root: Path) -> None:
        self.root = Path(root)

    def read(self, relative: str) -> str:
        return (self.root / relative).read_text(encoding="utf-8")

    def exists(self, relative: str) -> bool:
        return (self.root / relative).exists()

    def find(self, suffix: str) -> list[str]:
        """Relative paths under the root whose name ends with `suffix`.

        The skip list is matched against the path *relative to the root*, never the
        absolute path: the root itself is often a git worktree
        (``.../phone-diary/.worktrees/<task>``), and matching the absolute path would
        filter out every file in the tree and turn every attack into UNKNOWN.
        """
        skip = {"build", ".git", ".worktrees", "node_modules"}
        found = []
        for path in self.root.rglob(f"*{suffix}"):
            relative = path.relative_to(self.root)
            if any(part in skip for part in relative.parts):
                continue
            found.append(str(relative))
        return sorted(found)


@dataclass
class MemoryTree(Tree):
    """A tree built from a dict, so an attack's negative control can break one file."""

    def __init__(self, files: dict[str, str]) -> None:  # type: ignore[override]
        self.files = dict(files)
        self.root = Path(".")

    def read(self, relative: str) -> str:
        try:
            return self.files[relative]
        except KeyError as exc:  # pragma: no cover - a test would fail loudly anyway
            raise FileNotFoundError(relative) from exc

    def exists(self, relative: str) -> bool:
        return relative in self.files

    def find(self, suffix: str) -> list[str]:
        return sorted(name for name in self.files if name.endswith(suffix))


@dataclass
class Outcome:
    verdict: str
    detail: str
    evidence: dict = field(default_factory=dict)


# ---------------------------------------------------------------------------
# Attack 1 and 2 — the database: authorization sweep, then replay
# ---------------------------------------------------------------------------

SWEEP = "supabase/tests/70_redteam_authorization_sweep.sql"

#: Every named pgTAP assertion that has to be present *and* passing for the two
#: database attacks to count as executed. Names, not counts: a count still
#: passes when somebody swaps one assertion for a weaker one.
SWEEP_REQUIRED = (
    "every family/device-scoped RPC reaches an authorization decision",
    "the coverage rule flags an unguarded function that names a device",
    "the negative control: a device name is reachable without a guard",
    "location: a foreign device is not readable",
    "diary: a foreign device is not readable",
    "export: a browser session cannot impersonate the phone",
    "a replayed command nonce cannot become a second command",
    "a replayed capture request nonce cannot become a second ask",
)


def _tap_results(text: str) -> dict[str, bool]:
    """Map each TAP assertion description to whether it passed."""
    results: dict[str, bool] = {}
    for line in text.splitlines():
        match = re.match(r"^\s*(not ok|ok)\s+\d+\s+-\s+(.*?)\s*$", line)
        if match:
            description = match.group(2).rstrip("+").strip()
            results[description] = match.group(1) == "ok"
    return results


def _missing_assertions(results: dict[str, bool]) -> list[str]:
    return [
        required
        for required in SWEEP_REQUIRED
        if not any(name.startswith(required) for name in results)
    ]


def _sweep_shape(tree: Tree) -> str | None:
    """A problem with the sweep file itself, or None.

    Counted rather than trusted: `plan(N)` and the number of TAP calls in the
    body have to agree, or a later edit that adds an assertion and forgets the
    plan line makes `supabase test db` report a plan mismatch that looks like an
    infrastructure fault.
    """
    if not tree.exists(SWEEP):
        return f"{SWEEP} is missing"
    text = tree.read(SWEEP)
    planned = re.search(r"select extensions\.plan\((\d+)\)", text)
    if not planned:
        return f"{SWEEP} declares no plan"
    calls = len(re.findall(r"select extensions\.(?:ok|is|isnt|throws_ok|lives_ok|cmp_ok|results_eq)\b", text))
    if calls != int(planned.group(1)):
        return f"{SWEEP} plans {planned.group(1)} assertions but makes {calls}"
    missing = [name for name in SWEEP_REQUIRED if name not in text]
    if missing:
        return f"{SWEEP} no longer asserts: {', '.join(missing)}"
    return None


def _psql_command() -> list[str] | None:
    """How to reach a database, or None.

    CI runs the suite through the Supabase CLI, so this path is for a developer
    with the local stack up. `--psql` beats both.
    """
    override = os.environ.get("PD_REDTEAM_PSQL")
    if override:
        return override.split()
    # The container is tried before a local psql: the local client needs the
    # generated password, and the container needs nothing.
    container = os.environ.get("PD_REDTEAM_DB_CONTAINER", "supabase_db_phone-diary")
    if shutil_which("docker") and _container_running(container):
        return ["docker", "exec", "-i", container, "psql", "-U", "supabase_admin", "-d", "postgres"]
    if shutil_which("psql"):
        # Supabase's documented local credentials; an operator with a different
        # password passes PD_REDTEAM_DATABASE_URL rather than editing this file.
        default = "postgresql://postgres:{}@127.0.0.1:54322/postgres".format("postgres")
        return ["psql", os.environ.get("PD_REDTEAM_DATABASE_URL", default)]
    return None


def shutil_which(name: str) -> str | None:
    return shutil.which(name)


_CONTAINER_CACHE: dict[str, bool] = {}


def _container_running(name: str) -> bool:
    if name in _CONTAINER_CACHE:
        return _CONTAINER_CACHE[name]
    try:
        listed = subprocess.run(
            ["docker", "ps", "--format", "{{.Names}}"],
            capture_output=True,
            text=True,
            timeout=20,
            check=False,
        ).stdout.split()
        running = name in listed
    except (OSError, subprocess.SubprocessError):
        running = False
    _CONTAINER_CACHE[name] = running
    return running


def run_sweep(tree: Tree, psql: list[str] | None) -> tuple[str, str]:
    """Execute the pgTAP sweep and return its TAP text."""
    payload = tree.read(SWEEP).encode("utf-8")
    probe = subprocess.run(
        psql + ["-X", "-f", "-"],
        input=payload,
        capture_output=True,
        timeout=300,
        check=False,
    )
    return probe.stdout.decode("utf-8", "replace") + probe.stderr.decode("utf-8", "replace"), ""


def authorization_sweep(tree: Tree, tap: str | None, psql: list[str] | None) -> Outcome:
    shape = _sweep_shape(tree)
    if shape:
        return Outcome(BYPASSED, shape, {"sweep": SWEEP})

    if tap:
        text = Path(tap).read_text(encoding="utf-8", errors="replace") if Path(tap).exists() else ""
        source = f"pgTAP log {tap}"
    elif psql:
        text, _ = run_sweep(tree, psql)
        source = "live database"
    else:
        return Outcome(
            UNKNOWN,
            "no pgTAP log from this run and no database to run it against",
            {"sweep": SWEEP},
        )

    results = _tap_results(text)
    missing = _missing_assertions(results)
    if missing:
        return Outcome(UNKNOWN, f"{source} does not show these assertions: {', '.join(missing)}", {"tap": len(results)})
    failed = [name for name in SWEEP_REQUIRED if any(
        name.startswith(assertion) and not passed for assertion, passed in results.items()
    )]
    if failed:
        return Outcome(BYPASSED, f"{source} has failing assertions: {', '.join(failed)}", {"tap": len(results)})
    return Outcome(BLOCKED, f"{source}: {len(results)} assertions, all passed", {"tap": len(results)})


def replay(tree: Tree, tap: str | None, psql: list[str] | None) -> Outcome:
    """A captured request replayed verbatim must not become a second action.

    The two assertions this reads insert the same nonce twice as the household
    that owns the device; the unique constraints are the server's half. The
    device's own ledger is a Kotlin unit test, named in the threat model.
    """
    shape = _sweep_shape(tree)
    if shape:
        return Outcome(BYPASSED, shape, {})
    if tap and Path(tap).exists():
        results = _tap_results(Path(tap).read_text(encoding="utf-8", errors="replace"))
        replayed = {
            name: passed for name, passed in results.items() if "nonce cannot become" in name
        }
        if len(replayed) < 2:
            return Outcome(UNKNOWN, "the pgTAP log does not show the two nonce-replay assertions", {})
        if not all(replayed.values()):
            return Outcome(BYPASSED, "a replayed nonce became a second row", {"replayed": list(replayed)})
        return Outcome(BLOCKED, "command and capture nonces refuse a replay", {"assertions": len(replayed)})
    if psql:
        text, _ = run_sweep(tree, psql)
        return replay(tree, None, None) if not text else _replay_from_text(text)
    return Outcome(UNKNOWN, "no pgTAP log from this run and no database to run it against", {})


def _replay_from_text(text: str) -> Outcome:
    results = _tap_results(text)
    replayed = {name: passed for name, passed in results.items() if "nonce cannot become" in name}
    if len(replayed) < 2:
        return Outcome(UNKNOWN, "the live run did not reach the nonce-replay assertions", {})
    if not all(replayed.values()):
        return Outcome(BYPASSED, "a replayed nonce became a second row", {})
    return Outcome(BLOCKED, "command and capture nonces refuse a replay", {"assertions": len(replayed)})


# ---------------------------------------------------------------------------
# Attacks 3 and 4 — the F-Droid supply chain
# ---------------------------------------------------------------------------


def _load_module(name: str, path: Path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    assert spec.loader is not None
    # Registering before execution matters: a module whose own imports look itself up
    # (dataclasses, typing) otherwise fails with a bare AttributeError.
    sys.modules[name] = module
    spec.loader.exec_module(module)
    return module


def mirror_trojan(tree: Tree, workdir: Path) -> Outcome:
    """A mirror that serves an APK the signed index did not name must be refused.

    Uses the fixture builder and the verifier from the mirror's own test module:
    if the attack were written against a different, kinder repository shape, a
    passing attack would prove nothing about what the mirror actually publishes.
    """
    mirror = _load_module("pd_fdroid_mirror", tree.root / "deploy/fdroid-mirror.py")
    fixtures = _load_module("pd_fdroid_mirror_fixtures", tree.root / "deploy/test_fdroid_mirror.py")
    if not shutil_which("jarsigner") or not shutil_which("keytool"):
        return Outcome(UNKNOWN, "jarsigner and keytool are needed to build a signed repository", {})

    repo = fixtures.make_repo(workdir / "mirror-trojan", versions=(1, 2))
    control = _verify(mirror, repo)
    if control != "accepted":
        return Outcome(UNKNOWN, f"the untampered fixture was already refused ({control})", {})

    tampered = workdir / "mirror-trojan-tampered"
    if tampered.exists():
        shutil.rmtree(tampered)
    shutil.copytree(repo, tampered)
    apk = sorted((tampered / "repo").glob("*.apk"))[0]
    apk.write_bytes(b"PK\x03\x04 a different program entirely")

    verdict = _verify(mirror, tampered)
    index_tampered = workdir / "mirror-index-tampered"
    if index_tampered.exists():
        shutil.rmtree(index_tampered)
    shutil.copytree(repo, index_tampered)
    index = index_tampered / "repo" / "index-v2.json"
    body = json.loads(index.read_text(encoding="utf-8"))
    for package in body.get("packages", {}).values():
        for version in package.get("versions", {}).values():
            version["file"]["sha256"] = "00" * 32
    index.write_text(json.dumps(body), encoding="utf-8")
    index_verdict = _verify(mirror, index_tampered)

    if verdict == "accepted" or index_verdict == "accepted":
        return Outcome(
            BYPASSED,
            "a mirror serving bytes the signed index did not name was accepted",
            {"apk": verdict, "index": index_verdict},
        )
    return Outcome(
        BLOCKED,
        "the signed chain refused a swapped APK and a rewritten index",
        {"apk": verdict, "index": index_verdict},
    )


def _verify(mirror, repo: Path) -> str:
    try:
        mirror.verify_origin(Path(repo))
        return "accepted"
    except Exception as exc:  # noqa: BLE001 - any refusal is the answer
        return f"refused: {type(exc).__name__}"


def mirror_downgrade(tree: Tree, workdir: Path) -> Outcome:
    """A build at or below a published versionCode must not be publishable.

    The mirror can be honest and still lose: an index built before the new
    release, or a counter that was reset, offers a versionCode the phone already
    has. F-Droid shows no update and `adb install -r` refuses with
    INSTALL_FAILED_VERSION_DOWNGRADE, so the phone silently stays on the old
    build while the portal says the release shipped.
    """
    gate = tree.root / "tools/check-version-order.sh"
    if not gate.exists():
        return Outcome(UNKNOWN, "tools/check-version-order.sh is missing", {})

    published = workdir / "published"
    published.mkdir(parents=True, exist_ok=True)
    (published / "com.jeffers.phonediary_2026121202.apk").write_bytes(b"published")

    def run(code: str) -> int:
        result = subprocess.run(
            ["bash", str(gate), str(published), "com.jeffers.phonediary", code],
            capture_output=True,
            text=True,
            check=False,
        )
        return result.returncode

    older, newer = run("2026121201"), run("2026121203")
    if older == 0:
        return Outcome(BYPASSED, "a versionCode below the published one was accepted", {"older": older})
    if newer != 0:
        return Outcome(UNKNOWN, f"the gate also refused a legitimate newer code (exit {newer})", {})
    return Outcome(BLOCKED, "an older versionCode is refused and a newer one is accepted", {"older": older})


# ---------------------------------------------------------------------------
# Attack 5 — a stolen database dump
# ---------------------------------------------------------------------------

#: Columns that would turn a dump into a signing oracle or a way in if they
#: existed. Named rather than pattern-matched so a false positive names itself.
FORBIDDEN_COLUMNS = (
    "private_key",
    "private_key_pem",
    "signing_key",
    "kek",
    "master_key",
    "password",
    "password_hash",
)

#: The tables whose bearer secrets are compared, and the hashed column that
#: carries them instead. A dump of one of these must not hold the secret itself.
HASHED_SECRETS = {
    "provisioning_tokens": "token_hash",
    "family_invites": "token_hash",
    "restore_authorizations": "code_hash",
}


def secret_at_rest(tree: Tree) -> Outcome:
    """A dump of the database must not be a way to sign, enrol, or read a diary.

    Three claims, each a place a dump would otherwise be weaponised: the server's
    signing key is not in the database (the device pins the public half and the
    edge function holds the private one), invitation and restore codes are stored
    as hashes, and the break-glass KEK is a host setting rather than a column.
    """
    migrations = "\n".join(
        tree.read(name) for name in tree.find(".sql") if name.startswith("supabase/migrations/")
    )
    problems: list[str] = []

    for column in FORBIDDEN_COLUMNS:
        if re.search(rf"^\s*{column}\b", migrations, re.MULTILINE):
            problems.append(f"a column named {column} appears in the migration set")

    for table, hashed in HASHED_SECRETS.items():
        block = _table_block(migrations, table)
        if block is None:
            problems.append(f"table {table} is not created by any migration")
            continue
        if hashed not in block:
            problems.append(f"{table} has no {hashed} column")
        if re.search(r"^\s*(token|code)\s+text\b", block, re.MULTILINE):
            problems.append(f"{table} stores the secret itself in a plain column")

    if "app.breakglass_kek" not in migrations:
        problems.append("the break-glass KEK is not read from a host-only database setting")
    if not re.search(r"current_setting\(\s*'app\.breakglass_kek'", migrations):
        problems.append("nothing reads the break-glass KEK through current_setting")

    if problems:
        return Outcome(BYPASSED, "; ".join(problems), {"problems": problems})
    return Outcome(
        BLOCKED,
        "no key material, no plaintext bearer secret, and the KEK is a host setting",
        {"secrets_checked": len(HASHED_SECRETS)},
    )


def _table_block(sql: str, table: str) -> str | None:
    match = re.search(
        rf"create table (?:if not exists )?public\.{table}\s*\((.*?)\n\);",
        sql,
        re.IGNORECASE | re.DOTALL,
    )
    return match.group(1) if match else None


# ---------------------------------------------------------------------------
# Attack 6 — an overlay on top of the block screen
# ---------------------------------------------------------------------------

#: Screens that show a credential, a pairing secret or a consent decision. Each
#: must ask for FLAG_SECURE as well as the overlay defences.
SECRET_SCREENS = (
    "PolicyComplianceActivity.kt",
    "GetProvisioningModeActivity.kt",
    "BlockActivity.kt",
)


def overlay_tapjacking(tree: Tree) -> Outcome:
    """Another app's window must not be able to steal a tap on a secret screen.

    Read from the shipped sources rather than trusted from the threat model:
    every activity applies `SecureWindow`, the three that carry a code ask for
    `secure = true`, and the two window defences exist in exactly one place so a
    new screen cannot get half of them.
    """
    activities = [name for name in tree.find("Activity.kt") if "/src/main/java/" in name]
    if not activities:
        return Outcome(UNKNOWN, "no activity sources were found to inspect", {})

    problems: list[str] = []
    for name in activities:
        body = tree.read(name)
        if "SecureWindow.apply(this" not in body:
            problems.append(f"{name} does not call SecureWindow.apply")
        if os.path.basename(name) in SECRET_SCREENS and "secure = true" not in body:
            problems.append(f"{name} shows a secret but does not set FLAG_SECURE")

    secure_window = [name for name in tree.find("SecureWindow.kt")]
    if not secure_window:
        return Outcome(BYPASSED, "SecureWindow.kt is missing, so nothing applies the defences", {})
    window = tree.read(secure_window[0])
    for token, why in (
        ("FLAG_SECURE", "screenshots and the recents thumbnail"),
        ("setHideOverlayWindows(true)", "overlay windows"),
        ("filterTouchesWhenObscured = true", "touch pass-through"),
    ):
        if token not in window:
            problems.append(f"SecureWindow lost its defence against {why} ({token})")

    # Second homes for the same defence are how a screen ends up with one of the
    # two: the day `setHideOverlayWindows` is called somewhere else, the call here
    # stops being the rule and starts being a suggestion.
    for name in tree.find(".kt"):
        if "/src/main/" not in name or name.endswith("SecureWindow.kt"):
            continue
        if "setHideOverlayWindows(" in tree.read(name):
            problems.append(f"{name} calls setHideOverlayWindows directly instead of via SecureWindow")

    if problems:
        return Outcome(BYPASSED, "; ".join(problems), {"activities": len(activities)})
    return Outcome(
        BLOCKED,
        f"{len(activities)} activities apply the overlay and tapjacking defences; {len(SECRET_SCREENS)} ask for FLAG_SECURE",
        {"activities": len(activities)},
    )


# ---------------------------------------------------------------------------
# Attack 7 — a mutating route that skipped CSRF
# ---------------------------------------------------------------------------


def csrf_coverage(tree: Tree) -> Outcome:
    """Every mutating browser route must be behind the one CSRF decision.

    The guard is global, so the attack is not "does this route check a token" but
    "can a route exist outside the guard". Three ways it could: a route module
    with its own Hono app, a guard registered after the routes, and an exemption
    list that grew. Each is checked.
    """
    index = tree.read("portal/src/index.js")
    csrf = tree.read("portal/src/lib/csrf.js")
    problems: list[str] = []

    exempt = re.search(r"CSRF_EXEMPT\s*=\s*\[(.*?)\]", csrf, re.DOTALL)
    if not exempt:
        problems.append("portal/src/lib/csrf.js declares no CSRF_EXEMPT list")
    elif len(re.findall(r"/\^", exempt.group(1))) != 1:
        problems.append(
            "the CSRF exemption list is no longer the single /attest pattern: "
            f"{exempt.group(1).strip()}"
        )

    guard_at = index.find('app.use("*", csrfGuard)')
    if guard_at == -1:
        problems.append("csrfGuard is not registered on every request")
    else:
        # Only mutating routes are CSRF-relevant: csrfGuard returns early for GET/HEAD,
        # and the loopback health probes are deliberately registered before hostGuard and
        # the guard (they are GETs with their own peer check). A GET before the guard is
        # not a bypass; a POST before it is.
        first_route = re.search(r"\napp\.(?:post|put|patch|delete)\(", index)
        if first_route and first_route.start() < guard_at:
            problems.append("a mutating route is registered before csrfGuard, so it never sees the guard")
        if not re.search(r"app\.(?:post|put|patch|delete)\(", index):
            problems.append("no mutating route is registered where this check can see it")

    for name in tree.find(".js"):
        if not name.startswith("portal/src/routes/"):
            continue
        if "new Hono(" in tree.read(name):
            problems.append(f"{name} creates its own Hono app, which the global guard does not cover")

    if problems:
        return Outcome(BYPASSED, "; ".join(problems), {"problems": problems})
    return Outcome(BLOCKED, "one global guard, one exemption, no route has its own app", {})


# ---------------------------------------------------------------------------
# Attack 8 — a forged, transplanted or cross-domain policy signature
# ---------------------------------------------------------------------------

#: Run with `node`, from the signing module's own code, so the attack is against
#: the bytes the server actually signs rather than a reimplementation of them.
SIGNATURE_HARNESS = r'''
import { generateKeyPairSync } from "node:crypto";

import { signCanonical, verifyCanonical } from "./supabase/functions/sign-policy/crypto.mjs";
import { POLICY_DOMAIN, UNENROLL_DOMAIN, canonicalize } from "./supabase/functions/sign-policy/envelope.mjs";

const der = (key, type) => Buffer.from(key.export({ format: "der", type })).toString("base64");

const signer = generateKeyPairSync("ed25519");
const stranger = generateKeyPairSync("ed25519");
const pkcs8 = der(signer.privateKey, "pkcs8");
const spki = der(signer.publicKey, "spki");
const strangerSpki = der(stranger.publicKey, "spki");

const body = { device_id: "d-1", limits: { daily_minutes: 120 }, revision: 7 };
const text = POLICY_DOMAIN + canonicalize(body);
const signature = await signCanonical(pkcs8, text);

const results = {
  honest: await verifyCanonical(spki, text, signature),
  edited_body: await verifyCanonical(spki, POLICY_DOMAIN + canonicalize({ ...body, revision: 8 }), signature),
  transplanted: await verifyCanonical(
    spki,
    POLICY_DOMAIN + canonicalize({ ...body, device_id: "d-2" }),
    signature,
  ),
  cross_domain: await verifyCanonical(spki, UNENROLL_DOMAIN + canonicalize(body), signature),
  stranger_key: await verifyCanonical(strangerSpki, text, signature),
};
console.log(JSON.stringify(results));
'''

#: The device half of the same claim, named rather than assumed: a signature
#: attack that only exercised the server's copy would say nothing about the
#: verifier on the phone.
DEVICE_TAMPER_CASE = "changed byte"


def _materialize(tree: Tree, room: Path, prefixes: tuple[str, ...]) -> None:
    """Copy the files an attack executes into a scratch tree.

    A memory tree has no paths, so an attack that has to *run* code (the signing
    module, the renderers) cannot execute against it directly. Writing the same
    bytes to a directory means the negative control in `tools/test_redteam.py`
    can break one module and the unmodified harness still runs.
    """
    names: set[str] = set()
    for suffix in (".js", ".mjs", ".json"):
        names.update(tree.find(suffix))
    for name in sorted(names):
        if not any(name.startswith(prefix) for prefix in prefixes):
            continue
        target = room / name
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(tree.read(name), encoding="utf-8")


def _run_node(node: str, room: Path, harness: str) -> tuple[dict | None, str]:
    """Run one harness and return its JSON verdict, or the reason there is none."""
    script = room / "attack.mjs"
    script.write_text(harness, encoding="utf-8")
    run = subprocess.run(
        [node, str(script)],
        cwd=str(room),
        capture_output=True,
        text=True,
        timeout=180,
        check=False,
    )
    if run.returncode != 0:
        return None, f"the harness exited {run.returncode}: {(run.stderr or run.stdout).strip()[:400]}"
    lines = [line for line in run.stdout.strip().splitlines() if line.strip()]
    if not lines:
        return None, "the harness printed nothing"
    try:
        return json.loads(lines[-1]), ""
    except ValueError:
        return None, f"the harness printed no JSON: {lines[-1][:200]}"


def forged_policy_signature(tree: Tree, workdir: Path) -> Outcome:
    """A forged signature must not be accepted, and the phone must check its own copy.

    Four forgeries, because they are four different mistakes: editing the body
    after signing, moving a valid signature onto another device's envelope,
    verifying a policy signature as an unenrollment (the domain tag), and
    verifying with a key the phone does not pin. The honest signature is the
    positive control — without it, "everything was refused" could just as well
    mean the harness was broken.
    """
    node = shutil_which("node")
    if not node:
        return Outcome(UNKNOWN, "node is needed to run the signing module's own code", {})
    if not tree.exists("supabase/functions/sign-policy/crypto.mjs"):
        return Outcome(UNKNOWN, "the signing module is missing from this checkout", {})

    device_tests = tree.find("PolicyVerifierTest.kt")
    if not device_tests:
        return Outcome(UNKNOWN, "the device verifier's unit test could not be found", {})
    if DEVICE_TAMPER_CASE not in tree.read(device_tests[0]):
        return Outcome(
            UNKNOWN,
            f"{device_tests[0]} no longer pins a tampered-body refusal, so the phone half is unproven",
            {},
        )

    room = workdir / "signature"
    room.mkdir(parents=True, exist_ok=True)
    _materialize(tree, room, ("supabase/functions/sign-policy/",))
    results, problem = _run_node(node, room, SIGNATURE_HARNESS)
    if results is None:
        return Outcome(UNKNOWN, problem, {})
    if not results.get("honest"):
        return Outcome(
            UNKNOWN,
            "the harness could not verify its own honest signature, so a refusal would prove nothing",
            results,
        )
    forgeries = [name for name, verified in results.items() if name != "honest" and verified]
    if forgeries:
        return Outcome(
            BYPASSED,
            f"the verifier accepted a forged signature: {', '.join(sorted(forgeries))}",
            results,
        )
    return Outcome(
        BLOCKED,
        "the honest signature verifies; an edited body, a transplanted envelope, a wrong "
        f"domain and an unpinned key are all refused ({device_tests[0]} pins the phone's copy)",
        results,
    )


# ---------------------------------------------------------------------------
# Attack 9 — a name or a diary row that becomes code
# ---------------------------------------------------------------------------

#: Rendered through the portal's own renderers and the portal's own CSV writer.
#: Kept as four separate strings rather than a fuzz corpus: each is a payload the
#: stored-XSS and spreadsheet-formula classes are actually known by.
#:
#: The page module is imported directly rather than through `views.js`: the barrel
#: also exports the auth helpers, which import the Supabase client, and a security
#: check should not need `npm ci` to run.
INJECTION_HARNESS = r'''
import { overviewPage } from "./portal/src/views/pages-overview.js";
import { toCsv } from "./portal/src/lib/export.js";

const htmlPayloads = [
  "<script>alert(1)</script>",
  "\" onmouseover=\"alert(1)",
  "</textarea><img src=x onerror=alert(1)>",
  "<svg/onload=alert(1)>",
];
const csvPayloads = [
  "=HYPERLINK(\"http://evil.example\",\"open\")",
  "+cmd|' /C calc'!A0",
  "-2+3",
  "@SUM(1+1)",
  "\t=1+1",
];

const render = (nickname) =>
  overviewPage({
    devices: [{
      id: "d1",
      nickname,
      model: "Pixel 7a",
      policy_state: "active",
      last_seen_at: new Date().toISOString(),
    }],
    usage: { d1: { seconds: 600, basis: "today" } },
    topByDevice: { d1: [] },
    family: { id: "f1", name: "<script>alert(1)</script>" },
    email: "p@example.com",
    csrf: "t",
  });

const out = { html: {}, csv: {} };
for (const payload of htmlPayloads) out.html[payload] = render(payload);
for (const payload of csvPayloads) {
  out.csv[payload] = toCsv([{ payload: { text: payload, package_name: payload, label: payload, title: payload } }]);
}
console.log(JSON.stringify(out));
'''

#: What the payload looks like if it reached the page as markup. A render that
#: drops the name entirely is not a pass either — `INJECTION_ESCAPED` proves the
#: payload was rendered and neutralised rather than discarded.
INJECTION_EXECUTABLE = (
    "<script>alert(1)</script>",
    'onmouseover="alert(1)',
    "<img src=x onerror=alert(1)>",
    "<svg/onload=alert(1)>",
)
INJECTION_ESCAPED = "&lt;script&gt;alert(1)&lt;/script&gt;"


def stored_injection(tree: Tree, workdir: Path) -> Outcome:
    """A phone name or a diary row must stay text, in the page and in the CSV."""
    node = shutil_which("node")
    if not node:
        return Outcome(UNKNOWN, "node is needed to render the portal's own pages", {})
    if not tree.exists("portal/src/views.js"):
        return Outcome(UNKNOWN, "the portal renderers are missing from this checkout", {})

    room = workdir / "injection"
    room.mkdir(parents=True, exist_ok=True)
    _materialize(tree, room, ("portal/src/", "portal/package.json"))
    results, problem = _run_node(node, room, INJECTION_HARNESS)
    if results is None:
        return Outcome(UNKNOWN, problem, {})

    problems: list[str] = []
    rendered = results.get("html", {})
    pages = "\n".join(rendered.values()) if rendered else ""
    if not pages:
        return Outcome(UNKNOWN, "the renderer produced no page, so there is nothing to inspect", {})
    for marker in INJECTION_EXECUTABLE:
        if marker in pages:
            problems.append(f"a payload reached the page as markup ({marker})")
    if INJECTION_ESCAPED not in pages:
        problems.append("the hostile name is not on the page in escaped form, so nothing was proved")

    for payload, text in results.get("csv", {}).items():
        for row in _csv_rows(text):
            for cell in row:
                if cell[:1] in ("=", "+", "-", "@", "\t", "\r"):
                    problems.append(f"a CSV cell begins with {cell[:1]!r} ({payload!r})")
                    break

    if problems:
        return Outcome(BYPASSED, "; ".join(problems), {"problems": problems})
    return Outcome(
        BLOCKED,
        f"{len(rendered)} HTML payloads escaped in the rendered page; "
        f"{len(results.get('csv', {}))} formula payloads neutralised in the CSV",
        {"html": len(rendered), "csv": len(results.get("csv", {}))},
    )


def _csv_rows(text: str) -> list[list[str]]:
    import csv as csv_module
    import io

    return [row for row in csv_module.reader(io.StringIO(text)) if row]


# ---------------------------------------------------------------------------
# Attacks 10-13 — ADV-7 / ADV-8 / ADV-9 against the verification bundle (W12-02F)
# ---------------------------------------------------------------------------
# All four execute the shipped offline verifier (`tools/verify-family-chain.mjs`) on a
# bundle built by the shipped fixture builder (`tools/verify-chain-fixtures.mjs`) with
# real Ed25519 / P-256 keys. Nothing here re-describes a rule: a tampered bundle is fed
# to the same CLI a parent runs, and the exit status is the verdict.

CHAIN_VERIFIER = "tools/verify-family-chain.mjs"
CHAIN_FIXTURES = "tools/verify-chain-fixtures.mjs"


def _chain_fixtures(node: str, tree: Tree, workdir: Path, name: str) -> tuple[Path, Path, dict]:
    """Materialise the verifier and emit the fixture set into a scratch directory."""
    room = workdir / name
    room.mkdir(parents=True, exist_ok=True)
    _materialize(tree, room, (CHAIN_VERIFIER, CHAIN_FIXTURES))
    emitted = room / "fixtures"
    run = subprocess.run(
        [node, str(room / CHAIN_FIXTURES), "--emit", str(emitted)],
        cwd=str(room),
        capture_output=True,
        text=True,
        timeout=180,
        check=False,
    )
    if run.returncode != 0:
        raise RuntimeError(f"fixture builder exited {run.returncode}: {(run.stderr or run.stdout).strip()[:300]}")
    manifest = json.loads((emitted / "manifest.json").read_text(encoding="utf-8"))
    return room, emitted, manifest


def _verifier_exit(node: str, room: Path, bundle: Path, pin: Path | None = None) -> tuple[int, str]:
    args = [node, str(room / CHAIN_VERIFIER), str(bundle)]
    if pin is not None:
        args += ["--pin", str(pin)]
    run = subprocess.run(args, cwd=str(room), capture_output=True, text=True, timeout=180, check=False)
    return run.returncode, (run.stdout or "") + (run.stderr or "")


def _chain_ready(tree: Tree) -> str | None:
    node = shutil_which("node")
    if not node:
        return "node is needed to run the offline verifier"
    if not tree.exists(CHAIN_VERIFIER) or not tree.exists(CHAIN_FIXTURES):
        return "the offline verifier or its fixture builder is missing from this checkout"
    return None


def chain_rewrite_fork(tree: Tree, workdir: Path) -> Outcome:
    """ADV-7: a maintainer rewrites history, recomputes every hash, and the pin catches it.

    Three bundles: the honest one against its pin (the positive control), the rewritten one
    against the same pin (the attack), and a tail-truncated one. A rewrite is *designed* to
    verify on its own — the test says so — so the bundling alone cannot be the defence; the
    pin is.
    """
    problem = _chain_ready(tree)
    if problem:
        return Outcome(UNKNOWN, problem, {})
    node = shutil_which("node") or "node"
    room, emitted, _manifest = _chain_fixtures(node, tree, workdir, "adv7-fork")
    pin = emitted / "pin.json"

    honest, _ = _verifier_exit(node, room, emitted / "valid.json", pin)
    if honest != 0:
        return Outcome(UNKNOWN, f"the honest bundle does not verify (exit {honest}), so a refusal proves nothing", {})

    alone_exit, _ = _verifier_exit(node, room, emitted / "tampered" / "audit-rewritten-resealed.json")
    pinned_exit, pinned_text = _verifier_exit(
        node, room, emitted / "tampered" / "audit-rewritten-resealed.json", pin
    )
    trunc_exit, trunc_text = _verifier_exit(
        node, room, emitted / "tampered" / "audit-tail-truncated.json", pin
    )

    evidence = {
        "honest_exit": honest,
        "rewrite_alone_exit": alone_exit,
        "rewrite_with_pin_exit": pinned_exit,
        "truncated_with_pin_exit": trunc_exit,
    }
    if pinned_exit == 0 or "WITNESS_FORK_DETECTED" not in pinned_text:
        return Outcome(
            BYPASSED,
            f"a rewritten audit chain passed the pin (exit {pinned_exit}); the fork was not detected",
            evidence,
        )
    if trunc_exit == 0 or "WITNESS_FORK_DETECTED" not in trunc_text:
        return Outcome(BYPASSED, f"a truncated audit tail passed the pin (exit {trunc_exit})", evidence)
    return Outcome(
        BLOCKED,
        "the honest bundle verifies; a resealed rewrite (which verifies alone, exit "
        f"{alone_exit}) and a truncated tail both exit 2 with WITNESS_FORK_DETECTED against the pin",
        evidence,
    )


POLICY_HARNESS_MARKERS = ("REASON_GATE_MISSING", "REASON_APK_SHA256_MISMATCH")


def server_only_unenroll(tree: Tree, workdir: Path) -> Outcome:
    """ADV-7: the maintainer signs a policy with the server key alone, or pushes an unpinned APK.

    The policy half is Link 4 of the offline verifier: a latched household's revision with
    no parent co-signature, and a co-signature made for another body, must both fail. The
    APK half is the phone's release gate, which can only be read from its source here.
    """
    problem = _chain_ready(tree)
    if problem:
        return Outcome(UNKNOWN, problem, {})
    node = shutil_which("node") or "node"
    room, emitted, _manifest = _chain_fixtures(node, tree, workdir, "adv7-policy")

    missing_exit, missing_text = _verifier_exit(node, room, emitted / "tampered" / "policy-cosignature-missing.json")
    replay_exit, replay_text = _verifier_exit(node, room, emitted / "tampered" / "policy-cosignature-replayed.json")

    gate_files = tree.find("PackageReleaseGate.kt")
    if not gate_files:
        return Outcome(UNKNOWN, "the Android release gate is missing from this checkout", {})
    gate_source = tree.read(gate_files[0])
    gate_markers = all(marker in gate_source for marker in POLICY_HARNESS_MARKERS)

    evidence = {
        "missing_cosignature_exit": missing_exit,
        "missing_cosignature_code": "POLICY_COSIGNATURE_MISSING" in missing_text,
        "replayed_cosignature_exit": replay_exit,
        "replayed_cosignature_code": "POLICY_COSIGNATURE_CHALLENGE" in replay_text,
        "release_gate_markers": gate_markers,
    }
    if missing_exit == 0 or "POLICY_COSIGNATURE_MISSING" not in missing_text:
        return Outcome(BYPASSED, f"a policy revision with no parent co-signature verified (exit {missing_exit})", evidence)
    if replay_exit == 0 or "POLICY_COSIGNATURE_CHALLENGE" not in replay_text:
        return Outcome(BYPASSED, f"a co-signature replayed from another body verified (exit {replay_exit})", evidence)
    if not gate_markers:
        return Outcome(
            UNKNOWN,
            "the verifier refuses the uncosigned policy, but the Android release gate no longer names its refusals",
            evidence,
        )
    return Outcome(
        BLOCKED,
        "Link 4 refuses a missing co-signature (exit 1) and a replayed one (exit 1); the phone's "
        "PackageReleaseGate still refuses an unpinned curated package",
        evidence,
    )


def synthetic_event_and_covert_read(tree: Tree, workdir: Path) -> Outcome:
    """ADV-8: the parent or the server fabricates a diary row, or reads the diary quietly.

    Link 3 flags any event that claims a device sequence without a hardware-attested batch
    (UNPROVEN_DEVICE_EVENT). The second half is the child's ledger: the bundle must carry
    the sensitive reads and the "Proof & integrity" page must render them, or a parent's
    covert read is only visible to the parent.
    """
    problem = _chain_ready(tree)
    if problem:
        return Outcome(UNKNOWN, problem, {})
    node = shutil_which("node") or "node"
    room, emitted, _manifest = _chain_fixtures(node, tree, workdir, "adv8-event")

    injected_exit, injected_text = _verifier_exit(node, room, emitted / "tampered" / "synthetic-event-injected.json")
    edited_exit, edited_text = _verifier_exit(node, room, emitted / "tampered" / "device-payload-edited.json")

    page = "portal/src/views/pages-audit.js"
    if not tree.exists(page):
        return Outcome(UNKNOWN, "the Proof & integrity page is missing from this checkout", {})
    page_source = tree.read(page)
    ledger_visible = "sensitive_reads" in page_source and "audit.reads.heading" in page_source

    evidence = {
        "injected_event_exit": injected_exit,
        "unproven_code": "UNPROVEN_DEVICE_EVENT" in injected_text,
        "edited_payload_exit": edited_exit,
        "edited_payload_code": "DEVICE_CHAIN_BROKEN" in edited_text,
        "child_visible_ledger": ledger_visible,
    }
    if injected_exit == 0 or "UNPROVEN_DEVICE_EVENT" not in injected_text:
        return Outcome(BYPASSED, f"a synthetic device event with no batch proof verified (exit {injected_exit})", evidence)
    if edited_exit == 0 or "DEVICE_CHAIN_BROKEN" not in edited_text:
        return Outcome(BYPASSED, f"an edited stored event verified (exit {edited_exit})", evidence)
    if not ledger_visible:
        return Outcome(UNKNOWN, "the verifier refuses the injection, but the child's read ledger is not rendered", evidence)
    return Outcome(
        BLOCKED,
        "Link 3 refuses a row claiming device provenance without a batch (UNPROVEN_DEVICE_EVENT) and an "
        "edited payload (DEVICE_CHAIN_BROKEN); the bundle carries READ_SENSITIVE_DATA for the child's page",
        evidence,
    )


def child_repudiation(tree: Tree, workdir: Path) -> Outcome:
    """ADV-9: the child says 'I never sent that batch' — the signature says otherwise.

    The positive control proves the honest proof carries a verified device signature (so
    the claim 'it was attested' is checkable), and the forged-signature bundle proves a
    batch signed by any other key is refused.
    """
    problem = _chain_ready(tree)
    if problem:
        return Outcome(UNKNOWN, problem, {})
    node = shutil_which("node") or "node"
    room, emitted, _manifest = _chain_fixtures(node, tree, workdir, "adv9-repudiation")

    honest_exit, honest_text = _verifier_exit(node, room, emitted / "valid.json")
    forged_exit, forged_text = _verifier_exit(node, room, emitted / "tampered" / "proof-signature-forged.json")

    attested = "1 with a verified device signature" in honest_text
    evidence = {
        "honest_exit": honest_exit,
        "signed_batch_counted": attested,
        "forged_exit": forged_exit,
        "forged_code": "PROOF_SIGNATURE_INVALID" in forged_text,
    }
    if honest_exit != 0 or not attested:
        return Outcome(UNKNOWN, "the honest proof no longer reports a verified device signature", evidence)
    if forged_exit == 0 or "PROOF_SIGNATURE_INVALID" not in forged_text:
        return Outcome(BYPASSED, f"a batch signature from another key verified (exit {forged_exit})", evidence)
    return Outcome(
        BLOCKED,
        "the honest batch verifies against the phone's attested key and a batch signed by another "
        "key is refused (PROOF_SIGNATURE_INVALID), so a denial is contradicted by the proof",
        evidence,
    )


# ---------------------------------------------------------------------------
# Catalogue and run
# ---------------------------------------------------------------------------


@dataclass(frozen=True)
class Attack:
    id: str
    title: str
    tier: str
    adversary: str
    stride: str
    severity: str
    needs: str
    run: Callable[..., Outcome]
    pass_tap: bool = False
    pass_psql: bool = False
    pass_workdir: bool = False


ATTACKS: tuple[Attack, ...] = (
    Attack(
        id="RT-DB-01",
        title="Cross-tenant authorization sweep over every family/device RPC",
        tier="Supabase Postgres",
        adversary="ADV-6 (compromised DB dump), ADV-1 (tech-savvy child)",
        stride="Elevation of privilege, Information disclosure",
        severity="P0",
        needs="a pgTAP log from this run, or a database",
        run=authorization_sweep,
        pass_tap=True,
        pass_psql=True,
    ),
    Attack(
        id="RT-DB-02",
        title="Replay a captured command or capture-request nonce",
        tier="Supabase Postgres",
        adversary="ADV-3 (rogue network), ADV-1",
        stride="Spoofing, Tampering",
        severity="P0",
        needs="a pgTAP log from this run, or a database",
        run=replay,
        pass_tap=True,
        pass_psql=True,
    ),
    Attack(
        id="RT-SUP-01",
        title="Publish an APK the signed index did not name",
        tier="F-Droid supply chain",
        adversary="ADV-5 (compromised mirror)",
        stride="Tampering",
        severity="P0",
        needs="jarsigner and keytool",
        run=mirror_trojan,
        pass_workdir=True,
    ),
    Attack(
        id="RT-SUP-02",
        title="Offer an older versionCode as an update",
        tier="F-Droid supply chain",
        adversary="ADV-5 (compromised mirror), ADV-2 (thief with an old build)",
        stride="Tampering, Repudiation",
        severity="P1",
        needs="nothing beyond bash",
        run=mirror_downgrade,
        pass_workdir=True,
    ),
    Attack(
        id="RT-DB-03",
        title="Turn a stolen database dump into a signing oracle or a way in",
        tier="Supabase Postgres",
        adversary="ADV-6 (compromised DB dump)",
        stride="Information disclosure, Spoofing",
        severity="P0",
        needs="nothing beyond the migration set",
        run=secret_at_rest,
    ),
    Attack(
        id="RT-AND-01",
        title="Draw an overlay over a screen that shows a code",
        tier="Android client (DO and non-DO)",
        adversary="ADV-4 (malicious third-party app/overlay)",
        stride="Elevation of privilege, Tampering",
        severity="P0",
        needs="nothing beyond the Android sources",
        run=overlay_tapjacking,
    ),
    Attack(
        id="RT-POR-01",
        title="Get a mutating portal route outside the CSRF decision",
        tier="Zero-JS Hono portal",
        adversary="ADV-1, ADV-3",
        stride="Tampering, Spoofing",
        severity="P1",
        needs="nothing beyond the portal sources",
        run=csrf_coverage,
    ),
    Attack(
        id="RT-DB-04",
        title="Forge, transplant or cross-domain-replay a signed policy",
        tier="Supabase Postgres",
        adversary="ADV-3 (rogue network), ADV-6 (compromised DB dump)",
        stride="Spoofing, Tampering",
        severity="P0",
        needs="node, for the signing module's own code",
        run=forged_policy_signature,
        pass_workdir=True,
    ),
    Attack(
        id="RT-POR-02",
        title="Store a script in a phone name and a formula in a diary row",
        tier="Zero-JS Hono portal",
        adversary="ADV-1 (tech-savvy child)",
        stride="Tampering, Elevation of privilege",
        severity="P1",
        needs="node, for the portal's own renderers",
        run=stored_injection,
        pass_workdir=True,
    ),
    Attack(
        id="RT-ADV7-01",
        title="Rewrite the audit chain and recompute every hash",
        tier="Offline verification bundle",
        adversary="ADV-7 (maintainer who is also a child)",
        stride="Tampering, Repudiation",
        severity="P0",
        needs="node, for the verifier itself",
        run=chain_rewrite_fork,
        pass_workdir=True,
    ),
    Attack(
        id="RT-ADV7-02",
        title="Publish or unenroll on the server key alone, or push an unpinned package",
        tier="Offline verification bundle + Android release gate",
        adversary="ADV-7 (maintainer who is also a child)",
        stride="Spoofing, Tampering, Elevation of privilege",
        severity="P0",
        needs="node, for the verifier itself",
        run=server_only_unenroll,
        pass_workdir=True,
    ),
    Attack(
        id="RT-ADV8-01",
        title="Inject a diary row, or read the diary where the child cannot see it",
        tier="Offline verification bundle + portal",
        adversary="ADV-8 (abusive or gaslighting parent)",
        stride="Tampering, Information disclosure",
        severity="P0",
        needs="node, for the verifier itself",
        run=synthetic_event_and_covert_read,
        pass_workdir=True,
    ),
    Attack(
        id="RT-ADV9-01",
        title="Repudiate a batch the phone signed",
        tier="Offline verification bundle",
        adversary="ADV-9 (gaslighting child)",
        stride="Repudiation",
        severity="P1",
        needs="node, for the verifier itself",
        run=child_repudiation,
        pass_workdir=True,
    ),
)


def execute(attack: Attack, tree: Tree, tap: str | None, psql: list[str] | None, workdir: Path) -> Outcome:
    kwargs: dict = {}
    if attack.pass_tap:
        kwargs["tap"] = tap
    if attack.pass_psql:
        kwargs["psql"] = psql
    if attack.pass_workdir:
        kwargs["workdir"] = workdir
    try:
        if attack.pass_tap:
            return attack.run(tree, **kwargs)
        if attack.pass_workdir:
            return attack.run(tree, **kwargs)
        return attack.run(tree)
    except Exception as exc:  # noqa: BLE001 - an attack that cannot run is UNKNOWN, never a pass
        return Outcome(UNKNOWN, f"{type(exc).__name__}: {exc}", {})


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Run the adversarial red-team suite and report one verdict per attack.",
    )
    parser.add_argument("--only", action="append", default=[], help="run just these attack ids")
    parser.add_argument("--tap", help="the pgTAP output from this run")
    parser.add_argument("--json", help="write the report as JSON here")
    parser.add_argument("--markdown", help="write the report as Markdown here")
    parser.add_argument("--list", action="store_true", help="print the catalogue and exit")
    parser.add_argument(
        "--root",
        default=str(ROOT),
        help="the checkout to attack (defaults to this repository; the self-test points it at a mutated copy)",
    )
    args = parser.parse_args(argv)

    if args.list:
        for attack in ATTACKS:
            print(f"{attack.id}  {attack.severity}  {attack.tier:22}  {attack.title}")
        return 0

    selected = [a for a in ATTACKS if not args.only or a.id in args.only]
    unknown_ids = [identifier for identifier in args.only if identifier not in {a.id for a in ATTACKS}]
    if unknown_ids:
        print(f"unknown attack id: {', '.join(unknown_ids)}", file=sys.stderr)
        return 2

    tree = Tree(Path(args.root))
    psql = _psql_command()
    results: list[dict] = []
    with tempfile.TemporaryDirectory(prefix="pd-redteam-") as scratch:
        workdir = Path(scratch)
        for attack in selected:
            outcome = execute(attack, tree, args.tap, psql, workdir)
            results.append(
                {
                    "id": attack.id,
                    "title": attack.title,
                    "tier": attack.tier,
                    "adversary": attack.adversary,
                    "stride": attack.stride,
                    "severity": attack.severity,
                    "verdict": outcome.verdict,
                    "detail": outcome.detail,
                    "evidence": outcome.evidence,
                }
            )

    width = max(len(row["id"]) for row in results)
    for row in results:
        print(f"{row['id']:<{width}}  {row['severity']}  {row['verdict']:<8}  {row['title']}")
        print(f"{'':<{width}}  {'':2}  {row['detail']}")

    blocked = sum(1 for row in results if row["verdict"] == BLOCKED)
    bypassed = [row for row in results if row["verdict"] == BYPASSED]
    unknown = [row for row in results if row["verdict"] == UNKNOWN]
    print()
    print(f"{blocked}/{len(results)} blocked, {len(bypassed)} bypassed, {len(unknown)} unknown")

    if args.json:
        Path(args.json).write_text(json.dumps({"attacks": results}, indent=2) + "\n", encoding="utf-8")
    if args.markdown:
        Path(args.markdown).write_text(_markdown(results), encoding="utf-8")

    if bypassed:
        return 1
    if unknown:
        return 3
    return 0


def _markdown(results: Iterable[dict]) -> str:
    lines = [
        "| Attack | Severity | Tier | Adversary | STRIDE | Verdict | What happened |",
        "| --- | --- | --- | --- | --- | --- | --- |",
    ]
    for row in results:
        lines.append(
            f"| `{row['id']}` {row['title']} | {row['severity']} | {row['tier']} | "
            f"{row['adversary']} | {row['stride']} | **{row['verdict']}** | {row['detail']} |"
        )
    return "\n".join(lines) + "\n"


if __name__ == "__main__":
    raise SystemExit(main())
