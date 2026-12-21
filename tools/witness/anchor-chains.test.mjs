import assert from "node:assert/strict";
import { createHash, generateKeyPairSync, verify as verifySignature } from "node:crypto";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";

import {
  buildCheckpointBody,
  checkpointKey,
  isDue,
  rfc3161Request,
  sha256Jcs,
  anchorDue,
} from "./anchor-chains.mjs";
import { canonicalJson } from "./jcs.mjs";
import { putObject, sigv4Headers } from "./worm_put.mjs";

const ROOT = new URL("../../", import.meta.url);

function vectors(name) {
  return JSON.parse(readFileSync(new URL(`tools/${name}`, ROOT), "utf8"));
}

const FAMILY_ID = "11111111-1111-4111-8111-111111111111";
const DEVICE_ID = "22222222-2222-4222-8222-222222222222";
const FAMILY_HASH = "9f2c1d0a4b6e8c31";
const DEVICE_HASH = "a1b2c3d4e5f60718";
const ZERO = "0".repeat(64);

function input(overrides = {}) {
  return {
    family_id: FAMILY_ID,
    family_id_sha256: FAMILY_HASH,
    checkpoint_seq: 1,
    prev_checkpoint_sha256: ZERO,
    last_anchored_at: null,
    audit_seq: 412,
    audit_head_hash: "1".repeat(64),
    device_chains_merkle_root: "2".repeat(64),
    device_batch_heads: [
      { device_id_sha256: DEVICE_HASH, last_sync_seq: 891, last_batch_sha256: "3".repeat(64) },
    ],
    latest_policy_sha256: "4".repeat(64),
    unembedded_event_count: 3,
    daily_counts: [{ day: "2026-12-12", events: 214 }],
    membership_set_sha256: "5".repeat(64),
    emergency_stop_devices: [],
    pending_actions: [],
    ...overrides,
  };
}

test("canonical JSON matches every RFC 8785 vector", () => {
  const fixture = vectors("verify/fixtures/jcs-vectors.json");
  for (const document of fixture.documents) {
    const parsed = JSON.parse(document.input);
    assert.equal(canonicalJson(parsed), document.canonical, document.name);
  }
});

test("checkpoint body carries only hashes and counts, and no raw identifiers", () => {
  const body = buildCheckpointBody(input(), "2026-12-14T12:00:00.000Z", "anchored");
  assert.equal(body.v, 2);
  assert.equal(body.checkpoint_seq, 1);
  assert.equal(body.prev_checkpoint_sha256, ZERO);
  assert.equal(body.rekor_status, "anchored");
  assert.deepEqual(Object.keys(body).sort(), [
    "anchored_at",
    "audit_head_hash",
    "audit_seq",
    "checkpoint_seq",
    "daily_counts",
    "device_batch_heads",
    "device_chains_merkle_root",
    "emergency_stop_devices",
    "family_id_sha256",
    "latest_policy_sha256",
    "membership_set_sha256",
    "prev_checkpoint_sha256",
    "rekor_status",
    "unembedded_event_count",
    "v",
  ]);
  assert.equal(body.unembedded_event_count, 3);
  assert.throws(
    () => buildCheckpointBody(input({ unembedded_event_count: -1 }), "2026-12-14T12:00:00.000Z"),
    /non-negative integer/,
  );
  const serialised = canonicalJson(body);
  assert.ok(!serialised.includes(FAMILY_ID), "raw family id must never leave the host");
  assert.ok(!serialised.includes(DEVICE_ID), "raw device id must never leave the host");
  // Extra input fields are dropped by the allow-list rather than copied.
  const extra = { ...input(), secret: "diary text", package_name: "com.example.chat" };
  assert.ok(!canonicalJson(buildCheckpointBody(extra, "2026-12-14T12:00:00.000Z")).includes("diary text"));
});

test("the WORM key is zero-padded decimal and orders lexicographically", () => {
  assert.equal(checkpointKey(FAMILY_HASH, 42), `checkpoints/${FAMILY_HASH}/chk_000000000042.json`);
  assert.ok(checkpointKey(FAMILY_HASH, 9) < checkpointKey(FAMILY_HASH, 10));
  assert.throws(() => checkpointKey(FAMILY_HASH, 0), /positive integer/);
  assert.throws(() => checkpointKey("not-hex", 1), /lower-case hex/);
});

test("event-triggered families are due immediately; others wait for the hour", () => {
  const now = new Date("2026-12-14T12:00:00Z");
  assert.equal(isDue(input({ pending_actions: ["PUBLISH_POLICY"], last_anchored_at: "2026-12-14T11:59:00Z" }), now), true);
  assert.equal(isDue(input({ last_anchored_at: "2026-12-14T11:30:00Z" }), now, 60), false);
  assert.equal(isDue(input({ last_anchored_at: "2026-12-14T11:00:00Z" }), now, 60), true);
  assert.equal(isDue(input({ last_anchored_at: null }), now, 60), true);
});

test("the RFC 3161 request is a DER TimeStampReq for the digest", () => {
  const digest = "ab".repeat(32);
  const request = rfc3161Request(digest, Buffer.from([0x7f, 0x01]));
  assert.equal(request[0], 0x30);
  // version 1, SHA-256 OID, octet string with the 32-byte digest, nonce, certReq true
  assert.ok(request.includes(Buffer.from([0x02, 0x01, 0x01])));
  assert.ok(request.includes(Buffer.from("608648016503040201", "hex")));
  assert.ok(request.includes(Buffer.from([0x04, 0x20, ...Buffer.from(digest, "hex")])));
  assert.ok(request.includes(Buffer.from([0x01, 0x01, 0xff])));
  assert.throws(() => rfc3161Request("short"), /sha256/);
});

test("SigV4 signing reproduces botocore's known answers byte for byte", () => {
  const fixture = vectors("witness/fixtures/sigv4-vectors.json");
  for (const item of fixture.cases) {
    const signed = sigv4Headers({
      method: item.method,
      url: item.url,
      region: item.region,
      accessKey: item.access_key,
      secretKey: fixture.secret_key,
      timestamp: item.timestamp,
      payloadSha256: item.payload_sha256,
      service: fixture.service,
    });
    const lower = Object.fromEntries(Object.entries(signed).map(([key, value]) => [key.toLowerCase(), value]));
    for (const [key, value] of Object.entries(item.headers)) {
      assert.equal(lower[key.toLowerCase()], value, `${item.name} ${key}`);
    }
  }
});

test("a WORM key outside the family's prefixes is refused before anything is written", async () => {
  const dir = mkdtempSync(join(tmpdir(), "pd-worm-put-"));
  try {
    const allowed = [`checkpoints/${FAMILY_HASH}/`, `backups/${FAMILY_HASH}/`];
    await assert.rejects(
      putObject({
        key: "checkpoints/aa11bb22cc33dd44/chk_000000000001.json",
        body: "{}",
        localDir: dir,
        allowedPrefixes: allowed,
      }),
      /refusing WORM key outside/,
    );
    await assert.rejects(
      putObject({ key: "elsewhere/notes.json", body: "{}", localDir: dir, allowedPrefixes: allowed }),
      /refusing WORM key outside/,
    );
    const inside = await putObject({
      key: `checkpoints/${FAMILY_HASH}/chk_000000000001.json`,
      body: "{}",
      localDir: dir,
      allowedPrefixes: allowed,
    });
    assert.equal(inside.local, true);
    // And the mirror is write-once: the same slot again is an error, not an overwrite.
    await assert.rejects(
      putObject({
        key: `checkpoints/${FAMILY_HASH}/chk_000000000001.json`,
        body: '{"changed":true}',
        localDir: dir,
        allowedPrefixes: allowed,
      }),
      /EEXIST/,
    );
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

function stubWorld({ rekorStatus = 200, tsaStatus = 200 } = {}) {
  const calls = [];
  const responses = [];
  const fetcher = async (url, init = {}) => {
    calls.push({ url: String(url), method: init.method ?? "GET", body: init.body });
    if (String(url).includes("/api/v1/log/entries")) {
      if (rekorStatus !== 200) return new Response("rekor down", { status: rekorStatus });
      const entry = JSON.parse(init.body);
      const digest = entry.spec.data.hash.value;
      const response = {
        "0f0000000000000000000000000000000000000000000000000000000000000000": {
          logIndex: 148291044,
          integratedTime: 1797000000,
          body: Buffer.from(JSON.stringify({ digest })).toString("base64"),
        },
      };
      return new Response(JSON.stringify(response), { status: 200, headers: { "content-type": "application/json" } });
    }
    if (String(url).includes("tsa.example")) {
      if (tsaStatus !== 200) return new Response("tsa down", { status: tsaStatus });
      return new Response(new Uint8Array([0x30, 0x03, 0x02, 0x01, 0x01]), { status: 200 });
    }
    if (String(url).includes("/rest/v1/rpc/")) {
      responses.push({ url: String(url), body: JSON.parse(init.body) });
      return new Response("{}", { status: 200, headers: { "content-type": "application/json" } });
    }
    throw new Error(`unexpected URL ${url}`);
  };
  return { fetcher, calls, responses };
}

function rekorKeyFile(dir) {
  const { privateKey } = generateKeyPairSync("ed25519");
  const path = join(dir, "anchor-key.pem");
  writeFileSync(path, privateKey.export({ type: "pkcs8", format: "pem" }));
  return { path, privateKey };
}

test("anchoring records one checkpoint, appends it to WORM, and signs the exact body digest", async () => {
  const dir = mkdtempSync(join(tmpdir(), "pd-anchor-"));
  try {
    const { path: keyPath, privateKey } = rekorKeyFile(dir);
    const { fetcher, responses } = stubWorld();
    const wormDir = join(dir, "worm");
    const now = new Date("2026-12-14T12:00:00Z");
    const logs = [];
    const report = await anchorDue({
      inputs: { families: [input()] },
      token: "unused",
      fetchImpl: fetcher,
      now,
      rekorUrl: "https://rekor.example",
      rekorKey: keyPath,
      tsaUrl: "https://tsa.example",
      wormLocalDir: wormDir,
      log: (l) => logs.push(l),
    });
    assert.equal(report.exitCode, 0, JSON.stringify(report.alerts));
    assert.equal(report.anchored.length, 1);
    assert.equal(report.anchored[0].rekor_status, "anchored");

    const object = JSON.parse(
      readFileSync(join(wormDir, `checkpoints/${FAMILY_HASH}/chk_000000000001.json`), "utf8"),
    );
    const digest = sha256Jcs(object);
    assert.equal(report.anchored[0].checkpoint_sha256, digest);
    assert.equal(object.daily_counts[0].day, "2026-12-12");
    assert.ok(!JSON.stringify(object).includes(FAMILY_ID));

    const record = responses.find((item) => item.url.endsWith("job_record_witness_anchor_v1"));
    assert.ok(record, "the checkpoint must be recorded");
    assert.equal(record.body.p_checkpoint_sha256, digest);
    assert.equal(record.body.p_object.rekor_status, "anchored");
    assert.equal(record.body.p_witnesses.worm.key, `checkpoints/${FAMILY_HASH}/chk_000000000001.json`);
    assert.equal(record.body.p_witnesses.rekor.log_index, 148291044);
    assert.ok(record.body.p_witnesses.tsa.response_base64.length > 0);

    // The Rekor submission is a hashedrekord over this digest and its signature verifies.
    const submitted = record.body.p_witnesses.rekor.submitted;
    assert.equal(submitted.kind, "hashedrekord");
    assert.equal(submitted.spec.data.hash.value, digest);
    const signature = Buffer.from(submitted.spec.signature.content, "base64");
    assert.equal(verifySignature(null, Buffer.from(digest, "hex"), privateKey, signature), true);
    const spki = Buffer.from(submitted.spec.signature.publicKey.content, "base64");
    assert.equal(createHash("sha256").update(spki).digest("hex").length, 64);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("a failed public anchor still writes and records the checkpoint as pending_retry, loudly", async () => {
  const dir = mkdtempSync(join(tmpdir(), "pd-anchor-"));
  try {
    const { path: keyPath } = rekorKeyFile(dir);
    const { fetcher, responses } = stubWorld({ rekorStatus: 500, tsaStatus: 503 });
    const errors = [];
    const report = await anchorDue({
      inputs: { families: [input()] },
      token: "unused",
      fetchImpl: fetcher,
      now: new Date("2026-12-14T12:00:00Z"),
      rekorUrl: "https://rekor.example",
      rekorKey: keyPath,
      tsaUrl: "https://tsa.example",
      wormLocalDir: join(dir, "worm"),
      error: (line) => errors.push(line),
    });
    assert.equal(report.exitCode, 1);
    assert.ok(report.alerts.some((alert) => alert.code === "NO_PUBLIC_ANCHOR"));
    assert.ok(errors.some((line) => JSON.parse(line).severity === "RED"));
    const record = responses.find((item) => item.url.endsWith("job_record_witness_anchor_v1"));
    assert.equal(record.body.p_object.rekor_status, "pending_retry");
    const written = JSON.parse(
      readFileSync(join(dir, "worm", `checkpoints/${FAMILY_HASH}/chk_000000000001.json`), "utf8"),
    );
    assert.equal(written.rekor_status, "pending_retry");
    assert.equal(record.body.p_checkpoint_sha256, sha256Jcs(written));
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("a failed WORM append records nothing, so the next run retries the same sequence", async () => {
  const dir = mkdtempSync(join(tmpdir(), "pd-anchor-"));
  try {
    const { path: keyPath } = rekorKeyFile(dir);
    const { fetcher, responses } = stubWorld();
    // An already-existing object at the key makes the local mirror refuse (WORM semantics).
    const wormDir = join(dir, "worm");
    const keyPathOnDisk = join(wormDir, `checkpoints/${FAMILY_HASH}/chk_000000000001.json`);
    writeFileSync(join(dir, "blocker"), "x");
    const errors = [];
    // Create the directory and file first.
    const { mkdirSync } = await import("node:fs");
    mkdirSync(join(wormDir, `checkpoints/${FAMILY_HASH}`), { recursive: true });
    writeFileSync(keyPathOnDisk, "{}");
    const report = await anchorDue({
      inputs: { families: [input()] },
      token: "unused",
      fetchImpl: fetcher,
      now: new Date("2026-12-14T12:00:00Z"),
      rekorUrl: "https://rekor.example",
      rekorKey: keyPath,
      tsaUrl: "https://tsa.example",
      wormLocalDir: wormDir,
      error: (line) => errors.push(line),
    });
    assert.equal(report.exitCode, 1);
    assert.ok(report.alerts.some((alert) => alert.code === "WORM_APPEND_FAILED"));
    assert.equal(responses.filter((item) => item.url.endsWith("job_record_witness_anchor_v1")).length, 0);
    assert.ok(errors.some((line) => JSON.parse(line).code === "WORM_APPEND_FAILED"));
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("dry-run never calls a sink", async () => {
  const report = await anchorDue({
    inputs: { families: [input()] },
    token: "unused",
    dryRun: true,
    now: new Date("2026-12-14T12:00:00Z"),
    fetchImpl: async () => {
      throw new Error("dry run must not make requests");
    },
  });
  assert.equal(report.exitCode, 0);
  assert.equal(report.anchored[0].dry_run, true);
});

test("not-due families are skipped without touching a sink", async () => {
  const report = await anchorDue({
    inputs: { families: [input({ last_anchored_at: "2026-12-14T11:50:00Z" })] },
    token: "unused",
    now: new Date("2026-12-14T12:00:00Z"),
    rekorUrl: "https://rekor.example",
    fetchImpl: async () => {
      throw new Error("not due: no request expected");
    },
  });
  assert.equal(report.exitCode, 0);
  assert.equal(report.anchored.length, 0);
  assert.equal(report.skipped[0].reason, "not_due");
});
