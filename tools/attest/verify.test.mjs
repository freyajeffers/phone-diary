import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { mkdtempSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";

import { buildAttestationChain, createCa, TEST_SIGNATURE_DIGEST } from "./synthetic-chain.mjs";

const CLI = new URL("./verify.mjs", import.meta.url);
const SIGNER = TEST_SIGNATURE_DIGEST.toString("hex");
const CHALLENGE = Buffer.from("0123456789abcdef0123456789abcdef", "hex");

/** @param {string[]} args */
function cli(args) {
  // The CLI refuses to run under the test runner's own environment (that is how it stays
  // inert while `node --test tools/attest/*.mjs` imports it as a file), so a subprocess
  // that is meant to run must say so by dropping the runner's marker.
  const env = { ...process.env };
  delete env.NODE_TEST_CONTEXT;
  try {
    const stdout = execFileSync(process.execPath, [CLI.pathname, ...args], {
      encoding: "utf8",
      env,
      stdio: ["ignore", "pipe", "pipe"],
    });
    return { status: 0, stdout, stderr: "" };
  } catch (error) {
    const failure = /** @type {{status: number, stdout: string, stderr: string}} */ (error);
    return { status: failure.status, stdout: failure.stdout, stderr: failure.stderr };
  }
}

/** The same accept/reject matrix the demo prints, as data. */
function demoLines() {
  const { status, stdout } = cli(["--demo"]);
  assert.equal(status, 0);
  return stdout
    .split("\n")
    .filter((line) => line.trim().startsWith("{"))
    .map((line) => line.replace(/,$/, ""));
}

/** A directory with a chain, its root and a revocation list. */
function fixture({ revoked = [], overrides = {} } = {}) {
  const dir = mkdtempSync(join(tmpdir(), "pd-attest-"));
  const ca = createCa({ commonName: "CLI Test Root" });
  const built = buildAttestationChain({ challenge: CHALLENGE, ca, ...overrides });

  const chainPath = join(dir, "chain.pem");
  const rootPath = join(dir, "root.pem");
  const crlPath = join(dir, "status.json");
  writeFileSync(chainPath, built.chain.join("\n"));
  writeFileSync(rootPath, ca.pem);
  writeFileSync(
    crlPath,
    JSON.stringify({ entries: Object.fromEntries(revoked.map((s) => [s, { status: "REVOKED" }])) }),
  );
  return { dir, chainPath, rootPath, crlPath, ca, built };
}

test("--demo accepts the trusted chain and refuses every forged one", () => {
  const { status, stdout } = cli(["--demo"]);
  assert.equal(status, 0);

  // Each case is a JSON object printed in order; the labels are the contract.
  const labels = [...stdout.matchAll(/"label": "([^"]+)"/g)].map((match) => match[1]);
  assert.deepEqual(labels, [
    "trusted chain",
    "challenge the key was not created with",
    "untrusted/rogue root",
    "no attestation extension",
    "another package",
    "unlocked bootloader",
    "software security level",
    "revoked certificate",
  ]);

  const accepted = [...stdout.matchAll(/"accepted": (true|false)/g)].map((m) => m[1] === "true");
  assert.deepEqual(accepted, [true, false, false, false, false, false, false, false]);
});

test("a chain, its challenge, the pinned signer and a saved CRL verify", () => {
  const { chainPath, rootPath, crlPath } = fixture();
  const result = cli([
    "--chain",
    chainPath,
    "--root",
    rootPath,
    "--crl",
    crlPath,
    "--challenge",
    CHALLENGE.toString("hex"),
    "--signer",
    SIGNER,
  ]);

  assert.equal(result.status, 0, result.stdout + result.stderr);
  const verdict = JSON.parse(result.stdout);
  assert.equal(verdict.accepted, true);
  assert.equal(verdict.security_level, "tee");
  assert.equal(verdict.package_name, "com.jeffers.phonediary");
  assert.match(verdict.key_fp, /^[0-9a-f]{64}$/);
  assert.equal(verdict.chain.anchored, true);
  assert.equal(verdict.chain.issued_by_cas, true);
});

test("the exit status is non-zero for every refusal", () => {
  const revoked = fixture({ revoked: ["3"] });
  const revokedRun = cli([
    "--chain",
    revoked.chainPath,
    "--root",
    revoked.rootPath,
    "--crl",
    revoked.crlPath,
    "--challenge",
    CHALLENGE.toString("hex"),
    "--signer",
    SIGNER,
  ]);
  assert.equal(revokedRun.status, 1);
  assert.deepEqual(JSON.parse(revokedRun.stdout).reasons, ["cert_revoked"]);

  const unlocked = fixture({ overrides: { deviceLocked: false, bootState: 2 } });
  const unlockedRun = cli([
    "--chain",
    unlocked.chainPath,
    "--root",
    unlocked.rootPath,
    "--crl",
    unlocked.crlPath,
    "--challenge",
    CHALLENGE.toString("hex"),
    "--signer",
    SIGNER,
  ]);
  assert.equal(unlockedRun.status, 1);
  assert.deepEqual(JSON.parse(unlockedRun.stdout).reasons, ["device_unlocked", "boot_not_verified"]);
});

test("a wrong challenge and a wrong signer are what the exit status reflects", () => {
  const { chainPath, rootPath, crlPath } = fixture();
  const wrongChallenge = cli([
    "--chain",
    chainPath,
    "--root",
    rootPath,
    "--crl",
    crlPath,
    "--challenge",
    "ff".repeat(32),
    "--signer",
    SIGNER,
  ]);
  assert.equal(wrongChallenge.status, 1);
  assert.deepEqual(JSON.parse(wrongChallenge.stdout).reasons, ["challenge_mismatch"]);

  const wrongSigner = cli([
    "--chain",
    chainPath,
    "--root",
    rootPath,
    "--crl",
    crlPath,
    "--challenge",
    CHALLENGE.toString("hex"),
    "--signer",
    "00".repeat(32),
  ]);
  assert.equal(wrongSigner.status, 1);
  assert.deepEqual(JSON.parse(wrongSigner.stdout).reasons, ["signer_not_pinned"]);
});

test("the tool refuses to run without the two values that make a verdict mean anything", () => {
  const { chainPath, rootPath } = fixture();

  const noChallenge = cli(["--chain", chainPath, "--root", rootPath, "--signer", SIGNER]);
  assert.equal(noChallenge.status, 2);
  assert.match(noChallenge.stderr, /--challenge is required/);

  const noSigner = cli(["--chain", chainPath, "--root", rootPath, "--challenge", "00"]);
  assert.equal(noSigner.status, 2);
  assert.match(noSigner.stderr, /--signer is required/);

  const nothing = cli([]);
  assert.equal(nothing.status, 2);
  assert.match(nothing.stderr, /usage: verify\.mjs/);
});

test("a saved CRL that is not a revocation list is reported, not ignored", () => {
  const { chainPath, rootPath, dir } = fixture();
  const bad = join(dir, "bad.json");
  writeFileSync(bad, JSON.stringify({ entries: { zz: { status: "REVOKED" } } }));

  const result = cli([
    "--chain",
    chainPath,
    "--root",
    rootPath,
    "--crl",
    bad,
    "--challenge",
    CHALLENGE.toString("hex"),
    "--signer",
    SIGNER,
  ]);
  assert.notEqual(result.status, 0);
  assert.match(result.stderr, /serial_malformed/);
});

// Keep the helper referenced so a future refactor does not leave it dead.
assert.equal(typeof demoLines, "function");
