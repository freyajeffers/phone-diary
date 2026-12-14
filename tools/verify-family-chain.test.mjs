// Tests for the offline verification bundle verifier (W12-02F).
//
//   node --test tools/verify-family-chain.test.mjs
//
// Every tampered fixture is built by tools/verify-chain-fixtures.mjs with real keys
// and real signatures, and the expected finding code is asserted — a verifier that
// failed everything for the wrong reason would pass a "did it exit non-zero" test and
// fail this one.

import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { mkdtempSync, readFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

import { EXIT, GENESIS, buildPin, verifyBundle } from "./verify-family-chain.mjs";
import { buildFixtureSet, emit, variants } from "./verify-chain-fixtures.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const cli = join(here, "verify-family-chain.mjs");

/** @param {any} bundle @param {any} [pin] */
function run(bundle, pin) {
  return verifyBundle(bundle, { pin });
}

test("the valid fixture verifies all six links and exits 0", () => {
  const { valid, pin } = buildFixtureSet();
  const result = run(valid, pin);
  assert.equal(result.exitCode, EXIT.OK, JSON.stringify(result.findings.filter((f) => f.severity !== "info"), null, 2));
  const codes = new Set(result.findings.map((f) => f.code));
  for (const expected of [
    "AUDIT_CHAIN_VERIFIED",
    "AUDIT_HEAD_MATCHES",
    "PROOF_SUMMARY",
    "POLICY_SUMMARY",
    "WITNESS_CHAIN_VERIFIED",
    "APK_HASH_VERIFIED",
    "PIN_AUDIT_EXTENDS",
    "PIN_DEVICE_EXTENDS",
    "PIN_WITNESS_EXTENDS",
  ]) {
    assert.ok(codes.has(expected), `missing ${expected}`);
  }
  assert.equal(result.summary.policies.verified, 2, "both server signatures verify");
  assert.equal(result.summary.policies.cosigned, 2, "both parent co-signatures verify (Ed25519 and WebAuthn)");
  assert.equal(result.summary.proofs.signed, 1, "one proof carries a device signature");
  assert.equal(result.summary.release.verified, 1, "the running APK digest matches its pinned gate");
  assert.equal(result.summary.release.missing, 0);
});

test("the valid fixture verifies without a pin as well (nothing is wrong by itself)", () => {
  const { valid } = buildFixtureSet();
  assert.equal(run(valid).exitCode, EXIT.OK);
});

test("every tampered fixture fails with its named finding and exit code", () => {
  for (const [name, variant] of Object.entries(variants())) {
    const result = verifyBundle(variant.bundle, { pin: variant.pin });
    const codes = result.findings.map((f) => f.code);
    assert.equal(result.exitCode, variant.exit, `${name}: expected exit ${variant.exit}, got ${result.exitCode} (${codes.join(",")})`);
    for (const code of variant.codes) {
      assert.ok(codes.includes(code), `${name}: expected finding ${code}, got ${codes.join(",")}`);
    }
  }
});

test("a rescaled audit rewrite only fails with a pin — the point of keeping one", () => {
  const rewritten = variants()["audit-rewritten-resealed"];
  assert.equal(verifyBundle(rewritten.bundle).exitCode, EXIT.OK, "self-consistent rewrite verifies against itself");
  const pinned = verifyBundle(rewritten.bundle, { pin: rewritten.pin });
  assert.equal(pinned.exitCode, EXIT.FORK);
  assert.ok(pinned.findings.some((f) => f.code === "WITNESS_FORK_DETECTED"));
});

test("a pin for another family is a fork, not a pass", () => {
  const { valid, pin } = buildFixtureSet();
  const result = verifyBundle(valid, { pin: { ...pin, family_id: "f0000000-0000-4000-8000-0000000000ff" } });
  assert.equal(result.exitCode, EXIT.FORK);
  assert.ok(result.findings.some((f) => f.code === "PIN_FAMILY_MISMATCH"));
});

test("an empty family chain (seq 0, genesis head) is valid, not fail-closed noise", () => {
  const { valid } = buildFixtureSet();
  const empty = JSON.parse(JSON.stringify(valid));
  empty.audit.entries = [];
  empty.audit.total_entries = 0;
  empty.audit.chain = { seq: 0, head_hash: GENESIS };
  empty.audit.sensitive_reads = [];
  empty.device_chains = [];
  empty.sync_proofs = [];
  const result = run(empty);
  assert.equal(result.exitCode, EXIT.OK, JSON.stringify(result.findings, null, 2));
});

test("a bundle with an unknown kind is unsupported (exit 3), not a failed chain", () => {
  const result = run({ v: 1, kind: "other" });
  assert.equal(result.exitCode, EXIT.UNSUPPORTED);
  assert.ok(result.findings.some((f) => f.code === "BUNDLE_UNSUPPORTED"));
});

test("v1-era rows with no local_seq or proof are not called unproven", () => {
  const { valid } = buildFixtureSet();
  const bundle = JSON.parse(JSON.stringify(valid));
  for (const row of bundle.device_chains[0].rows) {
    row.local_seq = null;
    row.sync_proof_id = null;
  }
  bundle.sync_proofs = [];
  // Re-seal the chain so the only question is the unproven rule.
  let prev = GENESIS;
  for (const row of bundle.device_chains[0].rows) {
    row.prev_hash = prev;
    row.entry_hash = createHash("sha256").update(`${prev}|${row.event_id}|${row.payload_text}`).digest("hex");
    prev = row.entry_hash;
  }
  bundle.device_chains[0].window.head_hash = prev;
  const result = run(bundle);
  assert.equal(result.exitCode, EXIT.OK, JSON.stringify(result.findings.filter((f) => f.severity !== "info"), null, 2));
  assert.ok(!result.findings.some((f) => f.code === "UNPROVEN_DEVICE_EVENT"));
});

test("a missing witness chain is reported loudly, not as a pass on link 5", () => {
  const { valid } = buildFixtureSet();
  const bundle = JSON.parse(JSON.stringify(valid));
  bundle.witness.checkpoints = [];
  const result = run(bundle);
  assert.ok(result.findings.some((f) => f.code === "WITNESS_ABSENT" && f.severity === "warn"));
});

test("the CLI exits with the code, writes a pin, and the pin verifies the next run", () => {
  const dir = mkdtempSync(join(tmpdir(), "pd-verify-"));
  try {
    emit(dir);
    const validPath = join(dir, "valid.json");
    const pinPath = join(dir, "run.pin.json");
    const reportPath = join(dir, "report.json");
    const out = execFileSync(process.execPath, [cli, validPath, "--write-pin", pinPath, "--json", reportPath], {
      encoding: "utf8",
    });
    assert.match(out, /VERIFIED \(exit 0\)/);
    const written = JSON.parse(readFileSync(pinPath, "utf8"));
    const expectedPin = buildPin(JSON.parse(readFileSync(validPath, "utf8")));
    const { pinned_at: _a, ...writtenRest } = written;
    const { pinned_at: _b, ...expectedRest } = expectedPin;
    assert.deepEqual(writtenRest, expectedRest);
    execFileSync(process.execPath, [cli, validPath, "--pin", pinPath], { encoding: "utf8" });

    const manifest = JSON.parse(readFileSync(join(dir, "manifest.json"), "utf8"));
    for (const [name, entry] of Object.entries(manifest)) {
      const args = [cli, join(dir, entry.file)];
      if (entry.pin) args.push("--pin", join(dir, entry.pin));
      let code = 0;
      try {
        execFileSync(process.execPath, args, { encoding: "utf8" });
      } catch (error) {
        code = /** @type {{status?: number}} */ (error).status ?? -1;
      }
      assert.equal(code, entry.exit, `${name}: CLI exit ${code}, expected ${entry.exit}`);
    }
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
