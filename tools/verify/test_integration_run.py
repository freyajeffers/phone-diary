#!/usr/bin/env python3
"""Tests for the Chromium DevTools startup retry loop in tools/verify/integration_run.py.

Run: `python3 tools/verify/test_integration_run.py`

Proves both halves of the startup-retry contract without needing a real browser:
  1. Transient `no DevTools port` failures on earlier launch attempts are retried
     with a fresh profile until a later attempt succeeds.
  2. When every launch attempt fails, the script fails closed after exhausting
     all attempts and surfaces the attempt count, exit status, and stderr tail.
"""

from __future__ import annotations

import json
import os
import stat
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import integration_run  # noqa: E402


FAKE_CHROME_JS = r"""#!/usr/bin/env node
import { createHash } from "node:crypto";
import { createServer } from "node:http";
import { existsSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";

const stateFile = process.env.PD_TEST_ATTEMPTS_FILE;
const failCount = Number(process.env.PD_TEST_FAIL_COUNT || "0");
const count = existsSync(stateFile) ? Number(readFileSync(stateFile, "utf8").trim()) + 1 : 1;
writeFileSync(stateFile, String(count), "utf8");

if (count <= failCount) {
  process.stderr.write(`simulated chromium startup flake #${count}\n`);
  process.exit(1);
}

const profileArg = process.argv.find((arg) => arg.startsWith("--user-data-dir="));
if (!profileArg) {
  process.stderr.write("missing --user-data-dir\n");
  process.exit(2);
}
const profileDir = profileArg.slice("--user-data-dir=".length);

function encodeTextFrame(text) {
  const payload = Buffer.from(text, "utf8");
  if (payload.length < 126) {
    return Buffer.concat([Buffer.from([0x81, payload.length]), payload]);
  }
  const header = Buffer.alloc(4);
  header[0] = 0x81;
  header[1] = 126;
  header.writeUInt16BE(payload.length, 2);
  return Buffer.concat([header, payload]);
}

function decodeFrames(buf) {
  const messages = [];
  let offset = 0;
  while (offset + 2 <= buf.length) {
    const masked = (buf[offset + 1] & 0x80) !== 0;
    let len = buf[offset + 1] & 0x7f;
    let pos = offset + 2;
    if (len === 126) {
      if (pos + 2 > buf.length) break;
      len = buf.readUInt16BE(pos);
      pos += 2;
    } else if (len === 127) {
      break;
    }
    const maskLen = masked ? 4 : 0;
    if (pos + maskLen + len > buf.length) break;
    const mask = masked ? buf.subarray(pos, pos + 4) : null;
    pos += maskLen;
    const payload = Buffer.from(buf.subarray(pos, pos + len));
    if (mask) {
      for (let i = 0; i < payload.length; i += 1) payload[i] ^= mask[i % 4];
    }
    const opcode = buf[offset] & 0x0f;
    if (opcode === 0x1) messages.push(payload.toString("utf8"));
    offset = pos + len;
  }
  return { messages, remaining: buf.subarray(offset) };
}

const server = createServer((req, res) => {
  if (req.url === "/json/list") {
    const { port } = server.address();
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify([{ type: "page", webSocketDebuggerUrl: `ws://127.0.0.1:${port}/devtools/page/1` }]));
    return;
  }
  res.writeHead(404);
  res.end();
});

server.on("upgrade", (req, socket) => {
  const key = req.headers["sec-websocket-key"];
  const accept = createHash("sha1")
    .update(key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
    .digest("base64");
  socket.write(
    "HTTP/1.1 101 Switching Protocols\r\n" +
      "Upgrade: websocket\r\n" +
      "Connection: Upgrade\r\n" +
      `Sec-WebSocket-Accept: ${accept}\r\n\r\n`,
  );
  let carry = Buffer.alloc(0);
  socket.on("data", (chunk) => {
    carry = Buffer.concat([carry, chunk]);
    const { messages, remaining } = decodeFrames(carry);
    carry = remaining;
    for (const raw of messages) {
      const msg = JSON.parse(raw);
      let result = {};
      if (msg.method === "DOM.getDocument") result = { root: { nodeId: 1 } };
      else if (msg.method === "DOM.querySelector") result = { nodeId: 2 };
      else if (msg.method === "Runtime.evaluate") {
        const expr = msg.params?.expression || "";
        if (expr.includes("innerText")) {
          result = { result: { value: "VERIFIED\nWitness monitor classification: GREEN" } };
        } else {
          result = { result: { value: true } };
        }
      }
      socket.write(encodeTextFrame(JSON.stringify({ id: msg.id, result })));
    }
  });
});

server.listen(0, "127.0.0.1", () => {
  const { port } = server.address();
  writeFileSync(join(profileDir, "DevToolsActivePort"), `${port}\n/devtools/browser/fake\n`, "utf8");
});
"""


class IntegrationRetryTests(unittest.TestCase):
    def _run_page_case(self, fail_count: int, max_attempts: int = 3) -> tuple[subprocess.CompletedProcess, int]:
        with tempfile.TemporaryDirectory(prefix="pd-test-retry-") as tmp:
            root = Path(tmp)
            fake_chrome = root / "fake-chrome.mjs"
            fake_chrome.write_text(FAKE_CHROME_JS, encoding="utf-8")
            fake_chrome.chmod(fake_chrome.stat().st_mode | stat.S_IXUSR)

            attempts_file = root / "attempts.txt"
            script = root / "page_case.mjs"
            script.write_text(
                integration_run.PAGE_CASE.format(
                    chrome=str(fake_chrome),
                    page=(HERE / "verify.html").as_uri(),
                    bundle=str(root / "bundle.json"),
                    posture_js="null",
                ),
                encoding="utf-8",
            )
            env = os.environ.copy()
            env["PD_TEST_ATTEMPTS_FILE"] = str(attempts_file)
            env["PD_TEST_FAIL_COUNT"] = str(fail_count)
            env["PD_CHROME_LAUNCH_ATTEMPTS"] = str(max_attempts)
            env["PD_CHROME_PORT_POLLS"] = "15"
            env["PD_CHROME_RETRY_BACKOFF_MS"] = "10"

            result = subprocess.run(
                ["node", str(script)],
                capture_output=True,
                text=True,
                env=env,
                timeout=30,
            )
            attempts = int(attempts_file.read_text(encoding="utf-8").strip()) if attempts_file.exists() else 0
            return result, attempts

    def test_recovers_after_transient_devtools_port_failures(self) -> None:
        result, attempts = self._run_page_case(fail_count=2, max_attempts=3)
        self.assertEqual(result.returncode, 0, msg=result.stdout + result.stderr)
        self.assertEqual(attempts, 3)
        payload = json.loads(result.stdout.strip().splitlines()[-1])
        self.assertEqual(payload["bundleVerdict"], "VERIFIED")
        self.assertEqual(payload["classification"], "GREEN")
        self.assertEqual(payload["network"], [])

    def test_fails_closed_after_exhausting_launch_attempts(self) -> None:
        result, attempts = self._run_page_case(fail_count=5, max_attempts=3)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(attempts, 3)
        combined = result.stdout + result.stderr
        self.assertIn("no DevTools port (attempt 3/3", combined)
        self.assertIn("simulated chromium startup flake #3", combined)


    def test_browser_check_fails_closed_after_exhausting_launch_attempts(self) -> None:
        with tempfile.TemporaryDirectory(prefix="pd-test-bc-retry-") as tmp:
            root = Path(tmp)
            fake_chrome = root / "fake-chrome.mjs"
            fake_chrome.write_text(FAKE_CHROME_JS, encoding="utf-8")
            fake_chrome.chmod(fake_chrome.stat().st_mode | stat.S_IXUSR)

            attempts_file = root / "attempts.txt"
            env = os.environ.copy()
            env["PD_TEST_ATTEMPTS_FILE"] = str(attempts_file)
            env["PD_TEST_FAIL_COUNT"] = "5"
            env["PD_CHROME_LAUNCH_ATTEMPTS"] = "3"
            env["PD_CHROME_PORT_POLLS"] = "15"
            env["PD_CHROME_RETRY_BACKOFF_MS"] = "10"

            result = subprocess.run(
                ["node", str(HERE / "browser_check.mjs"), "--chrome", str(fake_chrome)],
                capture_output=True,
                text=True,
                env=env,
                timeout=30,
            )
            attempts = int(attempts_file.read_text(encoding="utf-8").strip()) if attempts_file.exists() else 0
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(attempts, 3)
            combined = result.stdout + result.stderr
            self.assertIn("no DevTools port (attempt 3/3", combined)
            self.assertIn("simulated chromium startup flake #3", combined)

if __name__ == "__main__":
    unittest.main()
