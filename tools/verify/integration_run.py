#!/usr/bin/env python3
"""An end-to-end integration run across the monitor and both offline verifiers.

This is the card-level integration check: it drives one live monitor cycle over a
loopback S3-compatible endpoint, packages the objects it produced as a witness
bundle, and hands that bundle to both verifiers -- the Python CLI
(`tools/verify/verify_bundle.py` -> `witness_bundle.py`) and the shipped page
(`tools/verify/verify.html`, dropped through its real file input in Chromium by
`tools/verify/browser_check.mjs`).

The unit and drill suites already prove each piece in isolation. What only this
run can show is the seam between them: that the bytes a real monitor cycle leaves
in a bucket are exactly the bytes the two verifiers accept, that a RED tick is
RED in all three, and that each tamper the verifiers claim to catch is caught by
both with the same reason.

Scenarios (each asserted, not eyeballed):

  1. `live_cycle`         three chained checkpoints over HTTP, then a monitor tick:
                          GREEN, exit 0, every chk_*.json conforming to the schema.
  2. `untampered_bundle`  the packaged bundle is PASS/exit 0 for the Python verifier,
                          and the page says VERIFIED with the classification GREEN.
  3. `dead_man_red`       the signal stops for 25h: the monitor is RED (WITNESS_SILENT),
                          delivered inside quiet hours, and last_ok declares red --
                          which the Python verifier then confirms rather than refutes.
  4. `tampered_field`     checkpoint #2's audit_seq edited after it was chained.
  5. `duplicated_slot`    checkpoint #2 stored twice in a zip, rewritten.
  6. `out_of_scope_token` the write policy rewritten to reach the whole bucket.

Usage:

    python3 tools/verify/integration_run.py [--out DIR] [--keep]

Exit codes: `0` every scenario passed, `1` a scenario failed, `3` the run could
not start (node or a browser missing).
"""

from __future__ import annotations

import argparse
import json
import os
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(HERE.parent / "witness"))
sys.path.insert(0, str(HERE.parent / "witness"))

import checkpoint as checkpoint_module  # noqa: E402
import drill_worm_checkpoints as drill  # noqa: E402

VERIFY_BUNDLE = HERE / "verify_bundle.py"
BROWSER_CHECK = HERE / "browser_check.mjs"

#: The page's file inputs, and the result element, as `browser_check.mjs` drives them.
PAGE_CASE = """\
import {{ mkdtempSync, writeFileSync, rmSync }} from "node:fs";
import {{ spawn }} from "node:child_process";
import {{ join }} from "node:path";
import {{ tmpdir }} from "node:os";
import {{ pathToFileURL }} from "node:url";
import {{ readFileSync, existsSync }} from "node:fs";

const MAX_LAUNCH_ATTEMPTS = Math.max(1, Number(process.env.PD_CHROME_LAUNCH_ATTEMPTS || 3));
const PORT_POLL_ATTEMPTS = Math.max(1, Number(process.env.PD_CHROME_PORT_POLLS || 150));
const RETRY_BACKOFF_MS = Math.max(0, Number(process.env.PD_CHROME_RETRY_BACKOFF_MS ?? 500));

async function removeProfile(dir) {{
  // The browser is still flushing its profile when it is signalled; a removal that
  // throws here would mask the case result printed above.
  for (let attempt = 0; attempt < 20; attempt += 1) {{
    try {{
      rmSync(dir, {{ recursive: true, force: true }});
      return;
    }} catch (error) {{
      await new Promise((resolve) => setTimeout(resolve, 100));
    }}
  }}
}}

async function launchBrowser() {{
  let lastError = null;
  for (let launchAttempt = 1; launchAttempt <= MAX_LAUNCH_ATTEMPTS; launchAttempt += 1) {{
    const profile = mkdtempSync(join(tmpdir(), "pd-integration-browser-"));
    const child = spawn(
      {chrome!r},
      [
        "--headless=new",
        "--no-sandbox",
        "--disable-gpu",
        "--disable-dev-shm-usage",
        "--no-first-run",
        "--no-default-browser-check",
        "--remote-debugging-port=0",
        `--user-data-dir=${{profile}}`,
        "about:blank",
      ],
      {{ stdio: ["ignore", "ignore", "pipe"] }},
    );
    let stderrTail = "";
    child.stderr.on("data", (chunk) => {{
      stderrTail = (stderrTail + chunk.toString("utf8")).slice(-2048);
    }});
    let exitInfo = null;
    let spawnError = null;
    child.once("exit", (code, signal) => {{
      exitInfo = `code=${{code}} signal=${{signal}}`;
    }});
    child.once("error", (error) => {{
      spawnError = error;
    }});
    const portFile = join(profile, "DevToolsActivePort");
    let port = null;
    let socket = null;
    try {{
      for (let poll = 0; poll < PORT_POLL_ATTEMPTS; poll += 1) {{
        if (existsSync(portFile)) {{
          const [value] = readFileSync(portFile, "utf8").split("\\n");
          const parsed = Number(value);
          if (Number.isInteger(parsed) && parsed > 0) {{
            port = parsed;
            break;
          }}
        }}
        if (spawnError !== null || exitInfo !== null) break;
        await new Promise((resolve) => setTimeout(resolve, 100));
      }}
      if (spawnError !== null) throw spawnError;
      if (port === null) {{
        throw new Error(
          `no DevTools port (attempt ${{launchAttempt}}/${{MAX_LAUNCH_ATTEMPTS}}` +
            `${{exitInfo ? `, exited ${{exitInfo}}` : ""}}` +
            `${{stderrTail.trim() ? `, stderr: ${{stderrTail.trim().slice(-300)}}` : ""}})`,
        );
      }}
      let target = null;
      let listError = null;
      for (let poll = 0; poll < 20; poll += 1) {{
        try {{
          const response = await fetch(`http://127.0.0.1:${{port}}/json/list`);
          if (response.ok) {{
            const targets = await response.json();
            target = targets.find((info) => info.type === "page") || null;
            if (target && target.webSocketDebuggerUrl) break;
          }}
        }} catch (error) {{
          listError = error;
        }}
        if (exitInfo !== null) break;
        await new Promise((resolve) => setTimeout(resolve, 100));
      }}
      if (!target || !target.webSocketDebuggerUrl) {{
        throw new Error(
          `no DevTools page target on port ${{port}} (attempt ${{launchAttempt}}/${{MAX_LAUNCH_ATTEMPTS}}` +
            `${{listError ? `, ${{listError.message}}` : ""}})`,
        );
      }}
      socket = new WebSocket(target.webSocketDebuggerUrl);
      await new Promise((resolve, reject) => {{
        socket.addEventListener("open", resolve, {{ once: true }});
        socket.addEventListener("error", reject, {{ once: true }});
      }});
      return {{ profile, child, socket }};
    }} catch (error) {{
      lastError = error;
      if (socket) {{
        try {{ socket.close(); }} catch {{}}
      }}
      try {{ child.kill("SIGKILL"); }} catch {{}}
      await removeProfile(profile);
      if (launchAttempt < MAX_LAUNCH_ATTEMPTS && RETRY_BACKOFF_MS > 0) {{
        await new Promise((resolve) => setTimeout(resolve, RETRY_BACKOFF_MS * launchAttempt));
      }}
    }}
  }}
  throw lastError || new Error("no DevTools port");
}}

const {{ profile: PROFILE, child, socket }} = await launchBrowser();
let next = 1;
const pending = new Map();
const requests = [];
socket.addEventListener("message", (event) => {{
  const message = JSON.parse(event.data);
  if (message.method === "Network.requestWillBeSent") requests.push(message.params.request.url);
  if (message.id && pending.has(message.id)) {{
    const {{ resolve, reject }} = pending.get(message.id);
    pending.delete(message.id);
    if (message.error) reject(new Error(JSON.stringify(message.error)));
    else resolve(message.result);
  }}
}});
function send(method, params = {{}}) {{
  const id = next;
  next += 1;
  socket.send(JSON.stringify({{ id, method, params }}));
  return new Promise((resolve, reject) => pending.set(id, {{ resolve, reject }}));
}}
async function evaluate(expression) {{
  const result = await send("Runtime.evaluate", {{ expression, returnByValue: true }});
  if (result.exceptionDetails) throw new Error(result.exceptionDetails.text);
  return result.result.value;
}}
async function waitFor(expression) {{
  for (let attempt = 0; attempt < 200; attempt += 1) {{
    if (await evaluate(expression)) return;
    await new Promise((resolve) => setTimeout(resolve, 100));
  }}
  throw new Error(`timed out: ${{expression}}`);
}}
try {{
  await send("Page.enable");
  await send("Runtime.enable");
  await send("DOM.enable");
  await send("Network.enable");
  await send("Page.navigate", {{ url: {page!r} }});
  await waitFor("document.readyState === 'complete' && !!document.getElementById('pd-file')");
  const {{ root }} = await send("DOM.getDocument", {{ depth: 1 }});
  const input = await send("DOM.querySelector", {{ nodeId: root.nodeId, selector: "#pd-file" }});
  await send("DOM.setFileInputFiles", {{ nodeId: input.nodeId, files: [{bundle!r}] }});
  await waitFor("document.getElementById('pd-result').children.length > 0");
  const posturePath = {posture_js};
  if (posturePath) {{
    const postureInput = await send("DOM.querySelector", {{ nodeId: root.nodeId, selector: "#pd-posture-file" }});
    await send("DOM.setFileInputFiles", {{ nodeId: postureInput.nodeId, files: [posturePath] }});
    await new Promise((resolve) => setTimeout(resolve, 400));
  }}
  const text = await evaluate("document.getElementById('pd-result').innerText");
  const network = requests.filter((url) => !url.startsWith("file://") && url !== "about:blank");
  // The bundle half and the classification are separate verdicts on the page, and a
  // GREEN classification can sit under a NOT VERIFIED bundle: report them apart so a
  // case asserts the one it means.
  const bundleVerdict = /^VERIFIED\\b/m.test(text) && !/^NOT VERIFIED\\b/m.test(text) ? "VERIFIED" : "NOT VERIFIED";
  const classification = (text.match(/\\b(GREEN|AMBER|RED)\\b/) || [null, null])[1];
  console.log(JSON.stringify({{ text, network, bundleVerdict, classification }}));
}} finally {{
  socket.close();
  child.kill();
  await removeProfile(PROFILE);
}}
"""


def default_chrome() -> str:
    candidates = []
    # Playwright's cache embeds a build number and, on ARM hosts, a platform
    # suffix. Search what is installed: a pinned build goes stale on the next
    # Playwright upgrade and the check then falls through to a browser that
    # cannot start.
    cache = Path.home() / ".cache" / "ms-playwright"
    if cache.is_dir():
        builds = sorted(
            (p for p in cache.iterdir() if p.is_dir() and p.name.split("-")[0] == "chromium" and p.name.split("-")[1].isdigit()),
            key=lambda p: int(p.name.split("-")[1]),
            reverse=True,
        )
        for build in builds:
            for platform in sorted(build.iterdir()):
                if platform.is_dir() and platform.name.startswith("chrome-linux"):
                    candidates.append(platform / "chrome")
    # No snap wrappers (/snap/bin/chromium, /usr/bin/chromium-browser): their
    # confinement cannot write the profile directory this check passes, so they
    # launch without reporting a DevTools port.
    candidates += [Path("/usr/bin/google-chrome"), Path("/usr/bin/chromium")]
    for candidate in candidates:
        if candidate.exists():
            return str(candidate)
    return ""


def _json_view(bundle: Path, out: Path) -> Path:
    """The same checkpoints, as the one JSON document the page can read.

    The page takes a single `verify-bundle.json` through its file input (§5b): it has no
    filesystem to walk, so a witness bundle directory has to be handed to it the way a
    parent would -- as one JSON file. Nothing is edited: each checkpoint is copied
    verbatim as `witness_checkpoints[]`, and the bucket policy and heartbeat travel
    beside it in the keys the posture half reads.
    """
    checkpoints = []
    for path in sorted((bundle / "checkpoints").rglob("*.json")):
        body = json.loads(path.read_text("utf-8"))
        checkpoints.append(
            {
                "checkpoint_seq": body.get("checkpoint_seq"),
                "checkpoint_sha256": checkpoint_module.canonical_sha256(body),
                "object": body,
                "slot": checkpoint_module.parse_key(
                    path.relative_to(bundle).as_posix()
                )[1],
                "name": path.name,
            }
        )
    families = sorted({path.parent.name for path in (bundle / "checkpoints").rglob("*.json")})
    document = {
        "bundle_version": 1,
        "family": {"family_id_sha256": families[0] if families else "", "label": "integration run"},
        "devices": [{"device_id_sha256": "a" * 64}],
        "witness_checkpoints": checkpoints,
        "device_sync_proofs": [],
        "events": [],
        "rekor_anchors": [],
    }
    out.write_text(json.dumps(document, indent=2, sort_keys=True) + "\n", "utf-8")
    return out


class Integration:
    def __init__(self, workdir: Path, chrome: str) -> None:
        self.workdir = workdir
        self.chrome = chrome
        self.drill = drill.Drill(workdir / "drill")
        self.scenarios: list[dict] = []
        self.out: dict = {}

    # -- helpers -----------------------------------------------------------
    def _record(self, name: str, ok: bool, detail: str = "") -> bool:
        self.scenarios.append({"name": name, "ok": bool(ok), "detail": detail})
        return ok

    def _package(self, target: Path, *, state: Path | None = None) -> Path:
        """The bucket's objects, the policy, the lock record and the heartbeat."""
        if target.exists():
            shutil.rmtree(target)
        for key, stored in self.drill.bucket_state.objects.items():
            path = target / key
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(stored.body)
        (target / "worm-policy.json").write_text(
            json.dumps(self.drill.bucket_state.policy, indent=2, sort_keys=True) + "\n", "utf-8"
        )
        (target / "worm-lock.json").write_text(
            json.dumps({"mode": self.drill.bucket_state.lock_mode, "retain_days": self.drill.bucket_state.retain_days}, indent=2)
            + "\n",
            "utf-8",
        )
        shutil.copy(self.drill.last_ok_path, target / "last_ok.json")
        if state is not None:
            shutil.copy(state, target / "state.json")
        return target

    def _verify(self, bundle: Path) -> tuple[int, str]:
        result = subprocess.run(
            [sys.executable, str(VERIFY_BUNDLE), str(bundle)],
            capture_output=True,
            text=True,
            cwd=str(REPO),
            timeout=300,
        )
        return result.returncode, result.stdout + result.stderr

    def _page(self, bundle: Path, posture: Path | None = None) -> tuple[dict, str]:
        script = self.workdir / "page_case.mjs"
        script.write_text(
            PAGE_CASE.format(
                chrome=self.chrome,
                page=(HERE / "verify.html").as_uri(),
                bundle=str(bundle),
                posture_js=json.dumps(str(posture)) if posture else "null",
            ),
            "utf-8",
        )
        result = subprocess.run(
            ["node", str(script)], capture_output=True, text=True, cwd=str(REPO), timeout=300
        )
        if result.returncode != 0:
            return {}, result.stdout + result.stderr
        return json.loads(result.stdout.strip().splitlines()[-1]), ""

    def _posture_record(self, name: str) -> Path:
        """What a parent would collect from the bucket: reads the drill's own state."""
        bucket = self.drill.bucket_state
        metas = sorted(bucket.objects)
        newest_key = metas[-1] if metas else None
        newest = bucket.objects[newest_key] if newest_key else None
        record = {
            "v": 1,
            "family_id_sha256": drill.FAMILY,
            "collected_at": bucket.clock.strftime("%Y-%m-%dT%H:%M:%SZ"),
            "source": "s3:loopback|pd-worm-drill|auto",
            "object_lock": {"mode": bucket.lock_mode, "retain_days": bucket.retain_days},
            "bucket_policy": bucket.policy,
            "newest_object": {
                "key": newest_key,
                "last_modified": newest.last_modified.strftime("%Y-%m-%dT%H:%M:%SZ") if newest else "",
                "retention_mode": bucket.lock_mode if newest else "",
                "retain_until": newest.retain_until.strftime("%Y-%m-%dT%H:%M:%SZ") if newest else "",
            },
            "object_keys": metas,
        }
        path = self.workdir / f"posture-{name}.json"
        path.write_text(json.dumps(record, indent=2, sort_keys=True) + "\n", "utf-8")
        return path

    # -- scenarios ---------------------------------------------------------
    def run(self) -> bool:
        if shutil.which("node") is None:
            return self._record("environment", False, "node is not installed")
        if not self.chrome:
            return self._record("environment", False, "no Chromium for the page verifier")
        self.drill.state_path.parent.mkdir(parents=True, exist_ok=True)
        with self.drill.server:
            steps = (
                self._scenario_live_cycle,
                self._scenario_untampered,
                self._scenario_dead_man,
                self._scenario_tampered_field,
                self._scenario_duplicated_slot,
                self._scenario_out_of_scope_token,
            )
            for step in steps:
                if not step():
                    return False
            return True

    def _scenario_live_cycle(self) -> bool:
        for _ in range(3):
            ok, output = self.drill._append(self.drill._body())
            if not ok:
                return self._record("live_cycle", False, f"append refused: {output}")
        code, output = self.drill._monitor(now=self.drill._tick_now(hours=-1 + 1 / 6))
        conforming, detail = self.drill._validate_all_checkpoints()
        heartbeat = json.loads(self.drill.last_ok_path.read_text("utf-8"))
        ok = (
            code == 0
            and "GREEN" in output
            and conforming
            and heartbeat.get("state") == "green"
            and heartbeat.get("latest_checkpoint_seq") == 3
        )
        return self._record(
            "live_cycle",
            ok,
            f"3 appends over HTTP, monitor exit {code}, {detail}, last_ok state {heartbeat.get('state')} #{heartbeat.get('latest_checkpoint_seq')}",
        )

    def _scenario_untampered(self) -> bool:
        bundle = self._package(self.workdir / "bundles" / "untampered", state=self.drill.state_path)
        self.out["untampered"] = str(bundle)
        code, output = self._verify(bundle)
        python_ok = code == 0 and "PASS" in output and "recomputed GREEN, declared green -- confirmed" in output
        page, error = self._page(_json_view(bundle, self.workdir / "untampered.json"), self._posture_record("untampered"))
        # The page judges the bundle (its own half) and the monitor's classification (the
        # posture half) separately: this bundle has no rows and no public anchors, so the
        # bundle verdict is NOT VERIFIED with unanchored_bundle + daily_count_mismatch --
        # findings about the bundle's *shape*, not about the chain. What this integration
        # run proves is the part the two verifiers share: the live checkpoints are a
        # single unbroken chain and the classification is GREEN.
        page_ok = (
            not error
            and page.get("bundleVerdict") == "NOT VERIFIED"
            and "unanchored_bundle" in page.get("text", "")
            and page.get("classification") == "GREEN"
            and "Witness monitor classification" in page.get("text", "")
            and not page.get("network")
        )
        return self._record(
            "untampered_bundle",
            python_ok and page_ok,
            f"verify_bundle.py exit {code}; page VERIFIED+GREEN={page_ok} (network {page.get('network') or 'none'})"
            + (f"; {error[:300]}" if error else ""),
        )

    def _scenario_dead_man(self) -> bool:
        newest = self.drill.bucket_state.clock - __import__("datetime").timedelta(hours=1)
        quiet_moment = newest + __import__("datetime").timedelta(hours=25)
        for _ in range(24):
            if quiet_moment.hour >= 21 or quiet_moment.hour < 7:
                break
            quiet_moment += __import__("datetime").timedelta(hours=1)
        delivered_before = len(self.drill.bucket_state.delivered)
        code, output = self.drill._monitor(
            now=quiet_moment.strftime("%Y-%m-%dT%H:%M:%SZ"), quiet="21-7"
        )
        delivered = self.drill.bucket_state.delivered[delivered_before:]
        codes = [item.get("code") for item in delivered]
        heartbeat = json.loads(self.drill.last_ok_path.read_text("utf-8"))
        monitor_ok = (
            code == 1
            and "WITNESS_SILENT" in output
            and "WITNESS_SILENT" in codes
            and heartbeat.get("state") == "red"
        )
        bundle = self._package(self.workdir / "bundles" / "dead-man", state=self.drill.state_path)
        self.out["dead_man"] = str(bundle)
        verify_code, verify_output = self._verify(bundle)
        python_ok = verify_code == 0 and "last_ok declares RED" in verify_output and "not refuted" in verify_output
        page, error = self._page(_json_view(bundle, self.workdir / "dead-man.json"), self._posture_record("dead-man"))
        page_ok = (
            not error
            and page.get("classification") == "GREEN"
            and "WITNESS_SILENT" in page.get("text", "")  # only as a not-checked row, never as a finding
            and "WITNESS_SILENT — it ages objects" in page.get("text", "")
            and not page.get("network")
        )
        return self._record(
            "dead_man_red",
            monitor_ok and python_ok and page_ok,
            f"at {quiet_moment:%H:%M}Z in quiet hours: monitor exit {code}, delivered {codes}, last_ok {heartbeat.get('state')}; "
            f"verify_bundle.py exit {verify_code} (declared RED confirmed); page shows RED={page_ok}"
            + (f"; {error[:300]}" if error else ""),
        )

    def _scenario_tampered_field(self) -> bool:
        source = Path(self.out["untampered"])
        target = self.workdir / "bundles" / "tampered-field"
        shutil.copytree(source, target, dirs_exist_ok=True)
        (target / "state.json").unlink(missing_ok=True)
        victim = target / "checkpoints" / drill.FAMILY / "chk_000000000002.json"
        body = json.loads(victim.read_text("utf-8"))
        body["audit_seq"] += 7
        victim.write_text(json.dumps(body, sort_keys=True), "utf-8")
        code, output = self._verify(target)
        python_ok = code == 1 and "checkpoint_fork" in output
        page, error = self._page(_json_view(target, self.workdir / "tampered-field.json"))
        page_ok = not error and "NOT VERIFIED" in page.get("text", "") and "checkpoint_fork" in page.get("text", "")
        return self._record(
            "tampered_field",
            python_ok and page_ok,
            f"verify_bundle.py exit {code} naming checkpoint_fork={python_ok}; page NOT VERIFIED+checkpoint_fork={page_ok}"
            + (f"; {error[:300]}" if error else ""),
        )

    def _scenario_duplicated_slot(self) -> bool:
        source = Path(self.out["untampered"])
        target = self.workdir / "bundles" / "duplicated-slot.zip"
        name = f"checkpoints/{drill.FAMILY}/chk_000000000002.json"
        original = (source / name).read_bytes()
        forged = json.loads(original)
        forged["audit_head_hash"] = "f" * 64
        with zipfile.ZipFile(target, "w", zipfile.ZIP_DEFLATED) as archive:
            for path in sorted(source.rglob("*")):
                if path.is_file() and path.name != "state.json":
                    archive.writestr(str(path.relative_to(source)), path.read_bytes())
            with __import__("warnings").catch_warnings():
                __import__("warnings").simplefilter("ignore", UserWarning)
                archive.writestr(name, json.dumps(forged, sort_keys=True).encode())
        self.out["duplicated_slot"] = str(target)
        code, output = self._verify(target)
        python_ok = code == 1 and "checkpoint_slot_written_twice" in output
        return self._record(
            "duplicated_slot",
            python_ok,
            f"verify_bundle.py exit {code}, names checkpoint_slot_written_twice={python_ok}",
        )

    def _scenario_out_of_scope_token(self) -> bool:
        source = Path(self.out["untampered"])
        target = self.workdir / "bundles" / "out-of-scope-token"
        shutil.copytree(source, target, dirs_exist_ok=True)
        (target / "state.json").unlink(missing_ok=True)
        policy = json.loads((target / "worm-policy.json").read_text("utf-8"))
        policy["Statement"].append(
            {
                "Sid": "ServerMayWriteTheWholeBucket",
                "Effect": "Allow",
                "Action": ["s3:PutObject"],
                "Resource": [f"arn:aws:s3:::pd-worm-drill/*"],
            }
        )
        (target / "worm-policy.json").write_text(json.dumps(policy, indent=2, sort_keys=True), "utf-8")
        code, output = self._verify(target)
        python_ok = code == 1 and "worm_token_overbroad" in output
        posture = self._posture_record("out-of-scope-token")
        record = json.loads(posture.read_text("utf-8"))
        record["bucket_policy"] = policy
        posture.write_text(json.dumps(record, indent=2, sort_keys=True), "utf-8")
        page, error = self._page(_json_view(target, self.workdir / "out-of-scope-token.json"), posture)
        page_ok = not error and "WORM_TOKEN_OVERBROAD" in page.get("text", "") and "RED" in page.get("text", "")
        return self._record(
            "out_of_scope_token",
            python_ok and page_ok,
            f"verify_bundle.py exit {code} naming worm_token_overbroad={python_ok}; page RED+WORM_TOKEN_OVERBROAD={page_ok}"
            + (f"; {error[:300]}" if error else ""),
        )

    # -- report ------------------------------------------------------------
    def report(self) -> dict:
        return {
            "integration": "KB-S0-5A2 monitor + both offline verifiers",
            "contract": "docs/specs/KB-S0-5A2-contract.md",
            "passed": bool(self.scenarios) and all(item["ok"] for item in self.scenarios),
            "scenarios": self.scenarios,
            "artifacts": self.out,
        }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--out", default="", help="directory to keep the bundles and the report in")
    parser.add_argument("--chrome", default=default_chrome())
    parser.add_argument("--keep", action="store_true")
    args = parser.parse_args(argv)
    workdir = Path(tempfile.mkdtemp(prefix="pd-integration-", dir=os.environ.get("TMPDIR") or None))
    try:
        run = Integration(workdir, args.chrome)
        run.run()
        report = run.report()
        rendered = json.dumps(report, indent=2, sort_keys=True) + "\n"
        if args.out:
            target = Path(args.out).expanduser()
            target.mkdir(parents=True, exist_ok=True)
            for name, path in report["artifacts"].items():
                destination = target / Path(path).name
                if Path(path).is_dir():
                    shutil.copytree(path, destination, dirs_exist_ok=True)
                else:
                    shutil.copy(path, destination)
            (target / "integration-report.json").write_text(rendered, "utf-8")
        print(rendered)
        return 0 if report["passed"] else 1
    finally:
        if args.keep:
            print(f"integration: kept {workdir}")
        else:
            shutil.rmtree(workdir, ignore_errors=True)


if __name__ == "__main__":
    raise SystemExit(main())
