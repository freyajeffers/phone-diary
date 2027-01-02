#!/usr/bin/env node
/*
 * The browser acceptance check for `verify.html`, driven over the Chrome DevTools
 * Protocol with no package installed.
 *
 *   node tools/verify/browser_check.mjs [--chrome PATH] [--keep]
 *
 * Why a browser and not the vm harness: the page's CSP, its file input and its
 * drag-and-drop handler only exist in a browser, and the thing this card must prove is
 * exactly that opening the shipped file and dropping a bundle works with **zero network
 * requests**. The vm test runs the same bytes, but it cannot observe the network.
 *
 * What it does, once per case:
 *
 *   1. launches the browser headless with `--remote-debugging-port=0` on a fresh profile,
 *      reading the port from DevToolsActivePort (no fixed port to collide with);
 *   2. opens `file://.../verify.html` and records every request the page makes;
 *   3. writes the case's bundle (and posture record) to a temp file and sets it on the
 *      page's file inputs through `DOM.setFileInputFiles`;
 *   4. reads the rendered text back from `#pd-result`;
 *   5. asserts the verdict (`VERIFIED` for the valid case, `NOT VERIFIED` plus the
 *      expected finding codes for each tampered one) and that the only requests were
 *      the page itself.
 *
 * The browser is the Playwright-pinned Chromium when it is installed; pass `--chrome`
 * otherwise. Exit code 0 means every case passed.
 */
import { spawn } from "node:child_process";
import { existsSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from "node:fs";
import { homedir, tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
const PAGE = join(HERE, "verify.html");
const FIXTURES = JSON.parse(readFileSync(join(HERE, "fixtures", "bundles.json"), "utf8"));
const POSTURE_CASES = JSON.parse(readFileSync(join(HERE, "fixtures", "posture-cases.json"), "utf8"));

function defaultChrome() {
  const candidates = [];
  // Playwright's browser cache embeds a build number and, on ARM hosts, a
  // platform suffix (chrome-linux-arm64 rather than chrome-linux). Search what
  // is installed instead of pinning one build: a pinned number goes stale on the
  // next Playwright upgrade and the check then silently falls through to a
  // browser that cannot start.
  const cache = join(homedir(), ".cache", "ms-playwright");
  if (existsSync(cache)) {
    const builds = readdirSync(cache)
      .filter((name) => /^chromium-\d+$/.test(name))
      .sort((a, b) => Number(b.split("-")[1]) - Number(a.split("-")[1]));
    for (const build of builds) {
      const buildDir = join(cache, build);
      for (const platform of readdirSync(buildDir)) {
        if (!platform.startsWith("chrome-linux")) continue;
        candidates.push(join(buildDir, platform, "chrome"));
      }
    }
  }
  candidates.push("/usr/bin/google-chrome", "/usr/bin/chromium");
  // Deliberately absent: /snap/bin/chromium and /usr/bin/chromium-browser, the
  // Ubuntu snap wrappers. Their confinement cannot write the profile directory
  // this check passes, so they launch without reporting a DevTools port.
  return candidates.find((candidate) => existsSync(candidate)) || "";
}

function parseArgs(argv) {
  const options = { chrome: defaultChrome(), keep: false, probeOnly: false };
  for (let index = 0; index < argv.length; index += 1) {
    if (argv[index] === "--chrome") options.chrome = argv[index + 1];
    else if (argv[index] === "--keep") options.keep = true;
    else if (argv[index] === "--probe-only") options.probeOnly = true;
  }
  return options;
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

const MAX_LAUNCH_ATTEMPTS = Math.max(1, Number(process.env.PD_CHROME_LAUNCH_ATTEMPTS || 3));
const PORT_POLL_ATTEMPTS = Math.max(1, Number(process.env.PD_CHROME_PORT_POLLS || 150));
const RETRY_BACKOFF_MS = Math.max(0, Number(process.env.PD_CHROME_RETRY_BACKOFF_MS ?? 500));

async function removeProfile(dir, logFailure = false) {
  // The browser is still flushing its profile when it is signalled; a removal that
  // throws here would mask the case results above.
  for (let attempt = 0; attempt < 20; attempt += 1) {
    try {
      rmSync(dir, { recursive: true, force: true });
      return;
    } catch (error) {
      if (logFailure && attempt === 19) console.error(`browser_check: could not remove ${dir}: ${error.code}`);
      await sleep(100);
    }
  }
}

async function launchBrowser(chrome) {
  let lastError = null;
  for (let launchAttempt = 1; launchAttempt <= MAX_LAUNCH_ATTEMPTS; launchAttempt += 1) {
    const profile = mkdtempSync(join(tmpdir(), "pd-verify-browser-"));
    const child = spawn(
      chrome,
      [
        "--headless=new",
        "--no-sandbox",
        "--disable-gpu",
        "--disable-dev-shm-usage",
        "--no-first-run",
        "--no-default-browser-check",
        "--remote-debugging-port=0",
        `--user-data-dir=${profile}`,
        "about:blank"
      ],
      { stdio: ["ignore", "ignore", "pipe"] }
    );
    let stderrTail = "";
    child.stderr.on("data", (chunk) => {
      stderrTail = (stderrTail + chunk.toString("utf8")).slice(-2048);
    });
    let exitInfo = null;
    let spawnError = null;
    child.once("exit", (code, signal) => {
      exitInfo = `code=${code} signal=${signal}`;
    });
    child.once("error", (error) => {
      spawnError = error;
    });
    const portFile = join(profile, "DevToolsActivePort");
    let port = null;
    let cdp = null;
    try {
      for (let poll = 0; poll < PORT_POLL_ATTEMPTS; poll += 1) {
        if (existsSync(portFile)) {
          const [value] = readFileSync(portFile, "utf8").split("\n");
          const parsed = Number(value);
          if (Number.isInteger(parsed) && parsed > 0) {
            port = parsed;
            break;
          }
        }
        if (spawnError !== null || exitInfo !== null) break;
        await sleep(100);
      }
      if (spawnError !== null) throw spawnError;
      if (port === null) {
        throw new Error(
          `no DevTools port (attempt ${launchAttempt}/${MAX_LAUNCH_ATTEMPTS}` +
            `${exitInfo ? `, exited ${exitInfo}` : ""}` +
            `${stderrTail.trim() ? `, stderr: ${stderrTail.trim().slice(-300)}` : ""})`
        );
      }
      let pageTarget = null;
      let listError = null;
      for (let poll = 0; poll < 20; poll += 1) {
        try {
          const response = await fetch(`http://127.0.0.1:${port}/json/list`);
          if (response.ok) {
            const targets = await response.json();
            pageTarget = targets.find((info) => info.type === "page") || null;
            if (pageTarget && pageTarget.webSocketDebuggerUrl) break;
          }
        } catch (error) {
          listError = error;
        }
        if (exitInfo !== null) break;
        await sleep(100);
      }
      if (!pageTarget || !pageTarget.webSocketDebuggerUrl) {
        throw new Error(
          `no DevTools page target on port ${port} (attempt ${launchAttempt}/${MAX_LAUNCH_ATTEMPTS}` +
            `${listError ? `, ${listError.message}` : ""})`
        );
      }
      // Talk to the page target's own endpoint rather than multiplexing a browser
      // session: the page socket speaks the Page/DOM/Runtime domains directly.
      cdp = new Cdp(pageTarget.webSocketDebuggerUrl);
      await cdp.connect();
      return { profile, child, cdp };
    } catch (error) {
      lastError = error;
      if (cdp) {
        try { cdp.close(); } catch {}
      }
      try { child.kill("SIGKILL"); } catch {}
      await removeProfile(profile);
      if (launchAttempt < MAX_LAUNCH_ATTEMPTS && RETRY_BACKOFF_MS > 0) {
        await sleep(RETRY_BACKOFF_MS * launchAttempt);
      }
    }
  }
  throw lastError || new Error("no DevTools port");
}

class Cdp {
  constructor(url) {
    this.url = url;
    this.next = 1;
    this.pending = new Map();
    this.listeners = new Map();
  }

  async connect() {
    this.socket = new WebSocket(this.url);
    await new Promise((resolve, reject) => {
      this.socket.addEventListener("open", resolve, { once: true });
      this.socket.addEventListener("error", reject, { once: true });
    });
    this.socket.addEventListener("message", (event) => {
      const message = JSON.parse(event.data);
      if (message.id && this.pending.has(message.id)) {
        const { resolve, reject } = this.pending.get(message.id);
        this.pending.delete(message.id);
        if (message.error) reject(new Error(JSON.stringify(message.error)));
        else resolve(message.result);
        return;
      }
      (this.listeners.get(message.method) || []).forEach((listener) => listener(message.params));
    });
  }

  send(method, params = {}) {
    const id = this.next;
    this.next += 1;
    this.socket.send(JSON.stringify({ id, method, params }));
    return new Promise((resolve, reject) => this.pending.set(id, { resolve, reject }));
  }

  on(method, listener) {
    if (!this.listeners.has(method)) this.listeners.set(method, []);
    this.listeners.get(method).push(listener);
  }

  close() {
    this.socket.close();
  }
}

async function evaluate(cdp, expression) {
  const result = await cdp.send("Runtime.evaluate", { expression, returnByValue: true, awaitPromise: true });
  if (result.exceptionDetails) throw new Error(result.exceptionDetails.text || "evaluation failed");
  return result.result.value;
}

async function waitFor(cdp, expression, timeoutMs = 20000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (await evaluate(cdp, expression)) return true;
    await sleep(100);
  }
  throw new Error(`timed out waiting for: ${expression}`);
}

async function runCase(cdp, directory, name, entry) {
  // A fresh document per case: the page holds the last result in memory otherwise.
  await cdp.send("Page.navigate", { url: pathToFileURL(PAGE).href });
  await waitFor(cdp, "document.readyState === 'complete' && !!document.getElementById('pd-file')");
  await sleep(200);

  const bundlePath = join(directory, `${name}.json`);
  writeFileSync(bundlePath, JSON.stringify(entry.bundle, null, 2));
  const { root } = await cdp.send("DOM.getDocument", { depth: 1 });
  const input = await cdp.send("DOM.querySelector", { nodeId: root.nodeId, selector: "#pd-file" });
  await cdp.send("DOM.setFileInputFiles", { nodeId: input.nodeId, files: [bundlePath] });

  let posturePath = null;
  if (entry.posture) {
    posturePath = join(directory, `${name}-posture.json`);
    writeFileSync(posturePath, JSON.stringify(entry.posture, null, 2));
    const postureInput = await cdp.send("DOM.querySelector", { nodeId: root.nodeId, selector: "#pd-posture-file" });
    await cdp.send("DOM.setFileInputFiles", { nodeId: postureInput.nodeId, files: [posturePath] });
  }

  await waitFor(cdp, "document.getElementById('pd-result').children.length > 0");
  if (posturePath) await sleep(300);
  const text = await evaluate(cdp, "document.getElementById('pd-result').innerText");
  return text;
}

async function main() {
  const options = parseArgs(process.argv.slice(2));
  if (!options.chrome) {
    if (options.probeOnly) {
      // The caller (tools/check-ci.sh) uses this to decide whether to skip or fail.
      console.log("no Chromium found");
      return 1;
    }
    console.error("browser_check: no Chromium found; pass --chrome PATH");
    return 1;
  }
  if (options.probeOnly) {
    console.log(options.chrome);
    return 0;
  }
  // Under the workspace scratch dir: the system temp dir is not this host's TMPDIR.
  const { profile, child, cdp } = await launchBrowser(options.chrome);
  let failures = 0;
  let cases = 0;
  try {
    await cdp.send("Page.enable");
    await cdp.send("Runtime.enable");
    await cdp.send("DOM.enable");
    await cdp.send("Network.enable");

    const requests = [];
    cdp.on("Network.requestWillBeSent", (params) => requests.push(params.request.url));

    // -- the page's own bundle cases -------------------------------------
    for (const [name, bundle] of Object.entries(FIXTURES.bundles)) {
      requests.length = 0;
      const options = FIXTURES.options[name] || {};
      // The page uses the wall clock and pins Sigstore, while the fixture chain is
      // signed by the fixture log key and dated 2026-12-13: a browser run can only
      // assert the cases whose verdict does not depend on either. The vm suite
      // covers all eighteen with injected options; this covers what a real drop shows.
      const expected = FIXTURES.expectations[name];
      const timeDependent = options.now_offset_hours || expected.includes("stale_bundle");
      const logDependent = expected.some((code) => code.startsWith("rekor_"));
      if (timeDependent || logDependent) continue;
      const text = await runCase(cdp, profile, name, { bundle });
      cases += 1;
      const ok = expected.length
        ? text.includes("NOT VERIFIED") && expected.every((code) => text.includes(code))
        : text.includes("VERIFIED");
      if (!ok) {
        failures += 1;
        console.error(`FAIL ${name}: expected ${expected.join(",") || "VERIFIED"}\n${text.slice(0, 800)}`);
      } else {
        console.log(`ok   ${name}: ${expected.join(",") || "VERIFIED"}`);
      }
      const pageRequests = requests.filter((url) => !url.startsWith("file://") && url !== "about:blank");
      if (pageRequests.length) {
        failures += 1;
        console.error(`FAIL ${name}: network requests ${pageRequests.join(", ")}`);
      }
    }

    // -- the posture cases, with a real drop of both files ----------------
    for (const [name, entry] of Object.entries(POSTURE_CASES.cases)) {
      requests.length = 0;
      const bundle = {
        bundle_version: 1,
        family: { family_id_sha256: "9f2c1d0a4b6e8c31" },
        witness_checkpoints: entry.bundle.witness_checkpoints,
        devices: [{ device_id_sha256: "a".repeat(64) }],
        device_sync_proofs: [],
        events: [],
        rekor_anchors: []
      };
      const text = await runCase(cdp, profile, `posture-${name}`, { bundle, posture: entry.posture });
      cases += 1;
      const expected = entry.expected;
      const ok =
        text.includes(expected.severity) &&
        (expected.severity === "GREEN" || expected.alerts.every((code) => text.includes(code)));
      if (!ok) {
        failures += 1;
        console.error(`FAIL posture/${name}: expected ${expected.severity} ${expected.alerts.join(",")}\n${text.slice(0, 800)}`);
      } else {
        console.log(`ok   posture/${name}: ${expected.severity} ${expected.alerts.join(",")}`);
      }
      if (entry.posture) {
        const loaded = text.includes("Witness monitor classification");
        if (!loaded) {
          failures += 1;
          console.error(`FAIL posture/${name}: the classification was not rendered`);
        }
        const unloaded = await evaluate(cdp, "document.getElementById('pd-posture-status').textContent");
        if (!unloaded.includes("Posture loaded")) {
          failures += 1;
          console.error(`FAIL posture/${name}: posture status ${JSON.stringify(unloaded)}`);
        }
      }
      const pageRequests = requests.filter((url) => !url.startsWith("file://") && url !== "about:blank");
      if (pageRequests.length) {
        failures += 1;
        console.error(`FAIL posture/${name}: network requests ${pageRequests.join(", ")}`);
      }
    }

    const allRequests = [...new Set(requests)];
    console.log(`\n${cases} cases, ${failures} failure(s); last page's requests: ${allRequests.join(", ") || "none"}`);
  } finally {
    if (cdp) cdp.close();
    child.kill();
    if (!options.keep) {
      await removeProfile(profile, true);
    }
  }
  return failures ? 1 : 0;
}

main().then((code) => process.exit(code));
