/*
 * Tests for the offline verifier page — run against the bytes that actually ship.
 *
 * `node --test tools/verify/test_verify_html.mjs`
 *
 * The page is one self-contained file, so the thing worth testing is the file: these tests
 * read `verify.html`, extract the three inline scripts it really contains, and run them in a
 * Node `vm` context. Nothing here imports `verify_core.js` directly, because a test that
 * imported the source could pass while the shipped page carried an older copy of it.
 *
 * Three kinds of assertion:
 *
 *   1. **The page can run at all.** The CSP is a hash of each inline block; if a block and its
 *      declared hash disagree the browser refuses the script silently, and the page looks
 *      broken for a reason nobody can see. Recomputed here, so that mismatch fails a test.
 *   2. **The rules agree with the Python verifier.** Both read the same fixture file, and each
 *      case names the findings it must produce. Neither implementation is the oracle for the
 *      other: the expected codes were written down in the generator, and the derived numbers
 *      come from the Python half.
 *   3. **The page cannot be talked into trusting its input.** No `innerHTML`, no inline
 *      handlers, no network, and a negative control that mutates a valid bundle in memory to
 *      prove this harness can see a failure at all.
 */
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import vm from "node:vm";

const HERE = dirname(fileURLToPath(import.meta.url));
const HTML = readFileSync(join(HERE, "verify.html"), "utf8");
const FIXTURES = JSON.parse(readFileSync(join(HERE, "fixtures", "bundles.json"), "utf8"));
const REAL_ENTRY = JSON.parse(readFileSync(join(HERE, "fixtures", "rekor-hashedrekord.json"), "utf8"));
const JCS = JSON.parse(readFileSync(join(HERE, "fixtures", "jcs-vectors.json"), "utf8"));
const POSTURE_CASES = JSON.parse(readFileSync(join(HERE, "fixtures", "posture-cases.json"), "utf8"));

/** Pull the inline blocks out of the shipped HTML, in document order. */
function inlineBlocks(tag) {
  const pattern = new RegExp(`<${tag}>([\\s\\S]*?)<\\/${tag}>`, "g");
  const blocks = [];
  let match = pattern.exec(HTML);
  while (match) {
    blocks.push(match[1]);
    match = pattern.exec(HTML);
  }
  return blocks;
}

const scripts = inlineBlocks("script");
const styles = inlineBlocks("style");

/** A minimal DOM: enough for `verify_ui.js` to render, and nothing that can execute markup. */
function makeDocument() {
  function makeNode(tag) {
    return {
      tagName: String(tag).toUpperCase(),
      className: "",
      children: [],
      textContent: "",
      attributes: {},
      appendChild(child) {
        this.children.push(child);
        return child;
      },
      replaceChildren(...nodes) {
        this.children = nodes;
      },
      setAttribute(name, value) {
        this.attributes[name] = value;
      },
      addEventListener() {},
      classList: { add() {}, remove() {} },
    };
  }
  return {
    readyState: "complete",
    createElement: makeNode,
    createElementNS: (_namespace, tag) => makeNode(tag),
    createTextNode: (text) => ({ textContent: text, children: [] }),
    getElementById: () => null,
    addEventListener() {},
  };
}

function loadPage() {
  const sandbox = {
    console,
    TextEncoder,
    TextDecoder,
    atob,
    btoa,
    document: makeDocument(),
    print() {},
  };
  sandbox.globalThis = sandbox;
  const context = vm.createContext(sandbox);
  scripts.forEach((source, index) => {
    vm.runInContext(source, context, { filename: `verify.html#script-${index + 1}` });
  });
  return context;
}

const page = loadPage();

function pythonDerived(caseName) {
  return FIXTURES.derived[caseName];
}

test("every inline block matches the hash its CSP declares", () => {
  const policy = HTML.match(/Content-Security-Policy" content="([^"]+)"/);
  assert.ok(policy, "the page must declare a Content-Security-Policy");
  assert.match(policy[1], /default-src 'none'/);
  assert.match(policy[1], /connect-src 'none'/);
  assert.match(policy[1], /script-src 'sha256-[A-Za-z0-9+/=]+'/, "every hash must be quoted");
  // Quoted, or Chromium drops the source and blocks the script it was meant to allow.
  const declared = new Set((policy[1].match(/'sha256-[A-Za-z0-9+/=]+'/g) || []).map((item) => item.slice(1, -1)));
  const blocks = [...scripts, ...styles];
  assert.equal(blocks.length, 5, "four scripts and one stylesheet are expected");
  for (const block of blocks) {
    const hash = "sha256-" + createHash("sha256").update(block, "utf8").digest("base64");
    assert.ok(declared.has(hash), `a ${block.length}-byte inline block has no matching CSP hash`);
  }
});

test("the canonical form the page uses is the one the fixtures pin", () => {
  for (const item of JCS.documents) {
    assert.equal(page.PDVerify.jcs(JSON.parse(item.input)), item.canonical, item.name);
  }
  for (const item of JCS.numbers) {
    assert.equal(page.PDVerify.jcs(JSON.parse(item.input)), item.canonical, `number ${item.input}`);
  }
  for (const item of JCS.strings) {
    assert.equal(page.PDVerify.jcs(item.input), item.canonical, `string ${JSON.stringify(item.input)}`);
  }
});

test("sha256 in the page agrees with the platform's own", () => {
  for (const text of ["", "abc", "a".repeat(1000), "héllo 😀", JSON.stringify(FIXTURES.bundles.valid).slice(0, 5000)]) {
    const expected = createHash("sha256").update(text, "utf8").digest("hex");
    assert.equal(page.PDVerify.sha256Hex(text), expected);
  }
});

test("a real Sigstore entry verifies offline, and a tampered one does not", () => {
  const entry = REAL_ENTRY.entry;
  assert.equal(page.PDVerify.verifyEntrySet(entry).ok, true);

  const tampered = JSON.parse(JSON.stringify(entry));
  tampered.integratedTime += 1;
  const verdict = page.PDVerify.verifyEntrySet(tampered);
  assert.equal(verdict.ok, false);
  assert.equal(verdict.reason, "rekor_set_invalid");

  const foreignLog = JSON.parse(JSON.stringify(entry));
  foreignLog.logID = "0".repeat(64);
  assert.equal(page.PDVerify.verifyEntrySet(foreignLog).reason, "rekor_log_not_pinned");

  assert.equal(
    page.PDVerify.artifactDigest(entry),
    "dab3d6d87aa8fac8a9fe63c3fb63c3d387192dc609e315db7b124591891b2b7d"
  );
});

test("the shipped inclusion-proof check recomputes the log's root", () => {
  const proof = REAL_ENTRY.entry.verification.inclusionProof;
  const leaf = page.PDVerify.b64ToBytes(REAL_ENTRY.entry.body);
  const root = page.PDVerify.inclusionRoot(leaf, proof.logIndex, proof.treeSize, proof.hashes);
  assert.equal(root, proof.rootHash);
  const wrong = page.PDVerify.inclusionRoot(leaf, proof.logIndex, proof.treeSize, proof.hashes.slice(1));
  assert.notEqual(wrong, proof.rootHash);
});

test("the pinned log id is the digest of the pinned key, not a pasted constant", () => {
  const [log] = page.PDVerify.pinnedLogs();
  assert.match(log.logId, /^[0-9a-f]{64}$/);
  assert.equal(log.logId, createHash("sha256").update(page.PDVerify.pemToBytes(log.pem)).digest("hex"));
  assert.equal(log.logId, "c0d23d6ad406973f9559f3ba2d1ca01f84147d8ffc5b8445c224f98b9591801d");
});

test("every fixture bundle produces exactly the findings its case declares", () => {
  const logs = [FIXTURES.log];
  const baseNow = Date.parse(FIXTURES.now);
  for (const [name, bundle] of Object.entries(FIXTURES.bundles)) {
    const options = FIXTURES.options[name] || {};
    const result = page.PDVerify.verifyBundle(bundle, {
      logs,
      now: baseNow + (options.now_offset_hours || 0) * 3600 * 1000,
      minCheckpointSeq: typeof options.min_checkpoint_seq === "number" ? options.min_checkpoint_seq : null
    });
    const codes = [...new Set(result.findings.map((finding) => finding.code))].sort();
    assert.deepEqual(codes, [...new Set(FIXTURES.expectations[name])].sort(), name);
    assert.equal(result.ok, codes.length === 0, `${name}: ok must follow the findings`);
  }
});

test("the numbers the page prints are the numbers the Python verifier derives", () => {
  const logs = [FIXTURES.log];
  const baseNow = Date.parse(FIXTURES.now);
  for (const [name, bundle] of Object.entries(FIXTURES.bundles)) {
    const options = FIXTURES.options[name] || {};
    const result = page.PDVerify.verifyBundle(bundle, {
      logs,
      now: baseNow + (options.now_offset_hours || 0) * 3600 * 1000,
      minCheckpointSeq: typeof options.min_checkpoint_seq === "number" ? options.min_checkpoint_seq : null
    });
    const expected = pythonDerived(name);
    for (const key of [
      "checkpoints",
      "devices",
      "proofs",
      "events",
      "anchored_checkpoints",
      "evicted_events",
      "unanchored_clock_events",
      "lowest_checkpoint_seq",
      "highest_checkpoint_seq"
    ]) {
      assert.equal(result.derived[key], expected[key], `${name}.${key}`);
    }
    assert.deepEqual({ ...result.derived.daily_event_counts }, expected.daily_event_counts, `${name}.daily`);
    // Spread into this realm's arrays first: objects built inside the `vm` context carry the
    // context's own Array prototype, and `deepStrictEqual` compares prototypes.
    assert.deepEqual([...result.derived.rekor_log_indexes], expected.rekor_log_indexes, `${name}.anchors`);
  }
});

test("a bundle whose summary lies still verifies, because the summary is not evidence", () => {
  const honest = FIXTURES.bundles.valid;
  const liar = JSON.parse(JSON.stringify(honest));
  liar.summary = { events: 999999, checkpoints: 42 };
  const options = { logs: [FIXTURES.log], now: Date.parse(FIXTURES.now) };
  const left = page.PDVerify.verifyBundle(honest, options);
  const right = page.PDVerify.verifyBundle(liar, options);
  assert.equal(right.ok, true);
  assert.deepEqual(right.derived, left.derived);
});

test("the harness can see a failure: dropping a row breaks the proof", () => {
  const bundle = JSON.parse(JSON.stringify(FIXTURES.bundles.valid));
  const rows = bundle.events.filter((row) => row.sync_proof_id === "proof-0-1");
  bundle.events.splice(bundle.events.indexOf(rows[1]), 1);
  const result = page.PDVerify.verifyBundle(bundle, { logs: [FIXTURES.log], now: Date.parse(FIXTURES.now) });
  assert.equal(result.ok, false);
  assert.ok(result.findings.some((finding) => finding.code === "proof_row_count_mismatch"));
});

test("the page builds no markup from the bundle and makes no network calls", () => {
  for (const source of scripts) {
    assert.ok(!/\.innerHTML\s*=/.test(source), "innerHTML assignment in the shipped page");
    assert.ok(!/insertAdjacentHTML|document\.write\(/.test(source), "HTML string insertion in the shipped page");
    assert.ok(!/fetch\(|XMLHttpRequest|WebSocket|navigator\.sendBeacon/.test(source), "network call in the shipped page");
    assert.ok(!/\son[a-z]+\s*=\s*"/i.test(source), "inline event handler in the shipped page");
  }
  assert.ok(!/<script[^>]*\bsrc=/.test(HTML), "the page must not load a remote script");
  assert.ok(!/<link[^>]*\bhref=/.test(HTML), "the page must not load a remote stylesheet");
});

test("rendering writes text, not markup, and reports the verdict", () => {
  const bundle = FIXTURES.bundles.valid;
  const result = page.PDVerify.verifyBundle(bundle, { logs: [FIXTURES.log], now: Date.parse(FIXTURES.now) });
  const root = makeDocument().createElement("div");
  page.PDVerifyPage.render(root, result, "verify-bundle.json");

  const collected = [];
  const walk = (node) => {
    if (node.textContent) collected.push(String(node.textContent));
    (node.children || []).forEach(walk);
  };
  walk(root);
  const text = collected.join(" | ");
  assert.ok(text.includes("VERIFIED"), "the verdict must be stated");
  assert.ok(text.includes("Event rows verified"), "the derived table must be rendered");
  assert.ok(text.includes("12"), "the row count must come from the derived numbers");
  assert.ok(!text.includes("<"), "rendered text must not contain markup");

  const broken = JSON.parse(JSON.stringify(bundle));
  broken.events.shift();
  const failing = page.PDVerify.verifyBundle(broken, { logs: [FIXTURES.log], now: Date.parse(FIXTURES.now) });
  const failingRoot = makeDocument().createElement("div");
  page.PDVerifyPage.render(failingRoot, failing, "broken.json");
  const failingText = [];
  (function walkFailing(node) {
    if (node.textContent) failingText.push(String(node.textContent));
    (node.children || []).forEach(walkFailing);
  })(failingRoot);
  assert.ok(failingText.join(" ").includes("NOT VERIFIED"));
});

test("every finding code a case can produce has a sentence, and both halves agree", () => {
  assert.deepEqual({ ...page.PDVerify.SENTENCES }, FIXTURES.sentences);
  const seen = new Set();
  for (const codes of Object.values(FIXTURES.expectations)) codes.forEach((code) => seen.add(code));
  for (const code of seen) {
    assert.equal(typeof page.PDVerify.SENTENCES[code], "string", `${code} has no sentence`);
    assert.ok(page.PDVerify.SENTENCES[code].length > 10, `${code} has an empty sentence`);
  }
  const produced = page.PDVerify.verifyBundle(FIXTURES.bundles.dropped_row, {
    logs: [FIXTURES.log],
    now: Date.parse(FIXTURES.now)
  });
  for (const finding of produced.findings) {
    assert.ok(finding.sentence && finding.sentence.length > 10, `${finding.code} rendered no sentence`);
  }
});

test("the page's posture classification agrees with the generated cases", () => {
  // Both halves read the same file and neither is the other's oracle: the expected
  // severities were written down by gen-posture-fixtures.py, which refuses to write a
  // case the Python half does not classify that way.
  for (const [name, entry] of Object.entries(POSTURE_CASES.cases)) {
    const result = page.PDPosture.classify(entry.bundle, { posture: entry.posture, now: POSTURE_CASES.now });
    const codes = [...new Set(result.alerts.map((alert) => alert.code))].sort();
    assert.equal(result.severity, entry.expected.severity, name);
    assert.deepEqual(codes, [...entry.expected.alerts].sort(), name);
  }
});

test("the page's checkpoint schema is the monitor's own table", () => {
  // The page cannot import checkpoint.CHECKPOINT_SCHEMA (standard-library Python in
  // another tree), so it embeds it; test_posture.py compares the two.
  const schema = page.PDPosture.CHECKPOINT_SCHEMA;
  assert.deepEqual([...schema.required], [
    "v",
    "family_id_sha256",
    "checkpoint_seq",
    "prev_checkpoint_sha256",
    "audit_seq",
    "audit_head_hash",
    "device_batch_heads",
    "anchored_at"
  ]);
  const good = {
    v: 2,
    family_id_sha256: "9f2c1d0a4b6e8c31",
    checkpoint_seq: 1,
    prev_checkpoint_sha256: "0".repeat(64),
    audit_seq: 0,
    audit_head_hash: "0".repeat(64),
    device_batch_heads: [],
    anchored_at: "2026-12-13T17:00:00Z"
  };
  assert.deepEqual([...page.PDPosture.checkpointSchemaErrors(good)], []);
  for (const field of schema.required) {
    const broken = JSON.parse(JSON.stringify(good));
    delete broken[field];
    assert.ok(page.PDPosture.checkpointSchemaErrors(broken).length, field + " must be required");
  }
  assert.ok(page.PDPosture.checkpointSchemaErrors({ ...good, v: 1 }).length);
  assert.ok(page.PDPosture.checkpointSchemaErrors({ ...good, anchored_at: "yesterday" }).length);
  assert.ok(page.PDPosture.checkpointSchemaErrors({ ...good, device_batch_heads: [{ device_id_sha256: "x" }] }).length);
});

test("a posture record is required before the WORM rows can pass", () => {
  const entry = POSTURE_CASES.cases.valid;
  const withPosture = page.PDPosture.classify(entry.bundle, { posture: entry.posture, now: POSTURE_CASES.now });
  const without = page.PDPosture.classify(entry.bundle, { now: POSTURE_CASES.now });
  const worm = (result) => result.checks.filter((row) => row.code.startsWith("WORM_"));
  assert.ok(worm(withPosture).every((row) => row.status === "pass"));
  assert.ok(worm(without).every((row) => row.status === "not_checked"), "absence of evidence is not a pass");
  assert.ok(without.not_checked.length, "what the page cannot decide must be listed");
  const missing = POSTURE_CASES.cases.missing_policy;
  const red = page.PDPosture.classify(missing.bundle, { posture: missing.posture, now: POSTURE_CASES.now });
  assert.equal(red.severity, "RED");
  assert.equal(red.exit_code, 1);
});

test("the shipped page is what the builder produces", () => {
  // The Python builder owns the assembly; this asserts the two halves have not diverged in a
  // checkout that ran `build_verify.py --check` only in one direction.
  const rendered = execFileSync(
    "python3",
    [join(HERE, "build_verify.py"), "--check"],
    { encoding: "utf8" }
  );
  assert.match(rendered, /matches its sources/);
});
