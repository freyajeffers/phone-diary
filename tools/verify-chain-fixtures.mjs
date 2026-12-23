#!/usr/bin/env node
// @ts-check
// Deterministic verification-bundle fixtures (W12-02F).
//
//   node tools/verify-chain-fixtures.mjs [--emit DIR]
//
// When `--emit` is omitted, fixtures are written to `$TMPDIR/phone-diary-chain-fixtures`.
// run would have written for it), and one tampered bundle per attack class under
// `tampered/`. Each tampered bundle is paired in `manifest.json` with the finding
// code and exit status the real verifier must answer with, so a red-team step can
// execute `tools/verify-family-chain.mjs` rather than re-describe it.
//
// The bundles are built the way `rpc_verification_bundle_v1` builds them: hashes are
// computed over Postgres's own text renderings, and the signatures are real Ed25519
// and P-256 signatures over the exact strings the server and a parent sign. Nothing
// here is a stub that the verifier treats specially.

import { createHash, generateKeyPairSync, sign } from "node:crypto";
import { mkdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { canonicalize, mergeRecordSha256 } from "./verify-family-chain.mjs";

export const GENESIS = "0".repeat(64);
const POLICY_DOMAIN = "PD_POLICY_V1\u0000";

/** @param {string|Buffer} input */
function sha256Hex(input) {
  return createHash("sha256").update(input).digest("hex");
}

/** @param {string} text */
function sha256(text) {
  return createHash("sha256").update(Buffer.from(text, "utf8")).digest();
}

/** @param {Buffer|string} value */
function b64url(value) {
  return Buffer.from(value).toString("base64").replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

/**
 * The audit chain, exactly as `append_audit` writes it.
 * @param {string} prev @param {Record<string, any>} row
 */
function auditHash(prev, row) {
  // Two formulas, chosen by the row's own tag (R6-06). The fixture set carries both so a
  // verifier that hard-codes either one fails here rather than in a parent's inbox.
  if (Number(row.hash_version ?? 1) >= 2) {
    return sha256Hex(
      `v2|${prev}|${row.actor_type ?? ""}|${row.actor_id ?? ""}|${row.action}|${row.target_type ?? ""}|${row.target_id ?? ""}|${row.detail_text}|${row.created_text}`,
    );
  }
  return sha256Hex(`${prev}|${row.action}|${row.actor_id ?? ""}|${row.target_id ?? ""}|${row.detail_text}|${row.created_text}`);
}

/**
 * The device chain, exactly as `chain_device_events` writes it.
 * @param {string} prev @param {Record<string, any>} row
 */
function eventHash(prev, row) {
  return sha256Hex(`${prev}|${row.event_id}|${row.payload_text}`);
}

/**
 * The witness checkpoint, exactly as `job_witness_checkpoint_v1` writes it.
 * @param {string} prev @param {string} canonical @param {string} stamp
 */
function checkpointHash(prev, canonical, stamp) {
  return sha256Hex(`${prev}|${canonical}|${stamp}`);
}

/**
 * Build the family fixture: one household, one phone, three events, two policies
 * (one Ed25519 co-signature, one WebAuthn assertion), two witness checkpoints.
 * @param {{now?: Date}} [options]
 */
export function buildFixtureSet(options = {}) {
  const base = (options.now ?? new Date("2026-12-14T18:04:22Z")).getTime();
  const iso = (/** @type {number} */ offsetMs) =>
    new Date(base + offsetMs).toISOString().replace("T", " ").replace("Z", "+00");

  const familyId = "f0000000-0000-4000-8000-0000000000f1";
  const deviceId = "d0000000-0000-4000-8000-0000000000d1";
  const userId = "a0000000-0000-4000-8000-000000000001";

  // Real keys: the server signing key, the parent's printable card, and a P-256
  // credential with its relying party.
  const serverKey = generateKeyPairSync("ed25519");
  const parentKey = generateKeyPairSync("ed25519");
  const credential = generateKeyPairSync("ec", { namedCurve: "P-256" });
  const deviceKey = generateKeyPairSync("ed25519");
  const pem = (/** @type {import("node:crypto").KeyObject} */ key) =>
    key.export({ type: "spki", format: "pem" }).toString();
  const signEd = (/** @type {import("node:crypto").KeyObject} */ key, /** @type {string} */ text) =>
    sign(null, Buffer.from(text, "utf8"), key).toString("base64");

  const serverPem = pem(serverKey.publicKey);
  const parentPem = pem(parentKey.publicKey);
  const credentialPem = pem(credential.publicKey);
  const devicePem = pem(deviceKey.publicKey);
  const parentFingerprint = `sha256:${sha256Hex(parentPem).slice(0, 16)}`;
  const credentialFingerprint = `sha256:${sha256Hex(credentialPem).slice(0, 16)}`;
  const deviceFingerprint = `sha256:${sha256Hex(devicePem).slice(0, 16)}`;
  // The running APK digest a phone reports and the release gate its policy pins (
  // new link 6, W12-02G). One real hash on both sides for the valid fixture.
  const apkSha = sha256Hex("release-apk-v1");

  // --- audit chain ---------------------------------------------------------
  /** @type {Array<Record<string, any>>} */
  const auditRows = [
    { action: "POLICY_PUBLISHED", actor_id: userId, target_id: deviceId, detail_text: '{"revision": 1}', created_text: iso(0) },
    { action: "READ_SENSITIVE_DATA", actor_id: userId, target_id: deviceId, detail_text: '{"category": "diary", "rows": 3}', created_text: iso(1000) },
    { action: "DEVICE_ENROLLED", actor_id: null, target_id: deviceId, detail_text: "{}", created_text: iso(2000) },
  ];
  let prev = GENESIS;
  const auditEntries = auditRows.map((row, index) => {
    /** @type {Record<string, any>} */
    const entry = {
      id: `e0000000-0000-4000-8000-00000000000${index}`,
      action: row.action,
      actor_type: "user",
      actor_id: row.actor_id,
      target_type: "device",
      target_id: row.target_id,
      detail_text: row.detail_text,
      created_text: row.created_text,
      created_at: row.created_text.replace(" ", "T").replace("+00", "Z"),
      request_id_present: false,
      prev_hash: prev,
      // The current server writes version 2; the fixture set proves both are verifiable.
      hash_version: 2,
    };
    // Hashed from the finished row, not from the input: a formula that disagrees with the
    // fields the verifier will read is a fixture that proves nothing.
    entry.entry_hash = auditHash(prev, entry);
    prev = entry.entry_hash;
    return entry;
  });

  // --- device chain --------------------------------------------------------
  /** @type {string[]} */
  const payloads = [
    '{"package_name": "com.example.chat", "title": "hello"}',
    '{"package_name": "com.example.chat", "title": "again"}',
    '{"event": "QUEUE_OVERFLOW", "evicted": 4}',
  ];
  const proofOne = "b0000000-0000-4000-8000-00000000000 1".replace(" ", "");
  const proofTwo = "b0000000-0000-4000-8000-000000000002";
  let eventPrev = GENESIS;
  const events = payloads.map((payloadText, index) => {
    const row = { event_id: `c0000000-0000-4000-8000-00000000000${index}`, payload_text: payloadText };
    const entry_hash = eventHash(eventPrev, row);
    const event = {
      id: `c1000000-0000-4000-8000-00000000000${index}`,
      event_id: row.event_id,
      event_type: index === 2 ? "QUEUE_OVERFLOW" : "NOTIFICATION_POSTED",
      payload_text: payloadText,
      prev_hash: eventPrev,
      entry_hash,
      local_seq: index + 1,
      sync_proof_id: index < 2 ? proofOne : proofTwo,
      hash_version: 2,
      received_text: iso(3000 + index * 1000),
    };
    eventPrev = entry_hash;
    return event;
  });

  /** @type {Array<Record<string, any>>} */
  const proofs = [
    {
      id: proofOne,
      device_id: deviceId,
      batch_sha256: sha256Hex("batch-one"),
      // A signed inventory report: the signature is over the canonical inventory
      // digest, not over the batch hash the server received.
      signed_payload_sha256: sha256Hex("canonical-inventory-one"),
      algorithm: "Ed25519",
      envelope_version: 2,
      local_seq_from: 1,
      local_seq_to: 2,
      event_count: 2,
      key_fingerprint: deviceFingerprint,
      proof_signature: signEd(deviceKey.privateKey, sha256Hex("canonical-inventory-one")),
      proof_kind: "sync",
      received_text: iso(4000),
    },
    {
      id: proofTwo,
      device_id: deviceId,
      batch_sha256: sha256Hex("batch-two"),
      envelope_version: 2,
      local_seq_from: 3,
      local_seq_to: 3,
      event_count: 1,
      key_fingerprint: deviceFingerprint,
      // No signature: a v1-era batch. The verifier must count it as unsigned, not
      // as proof.
      proof_signature: null,
      proof_kind: "sync",
      received_text: iso(5000),
    },
  ];

  // --- policies ------------------------------------------------------------
  const policyBody = {
    rules: { apps: [{ package: "com.example.chat", daily_budget_seconds: 1800 }] },
    revision: 1,
    device_id: deviceId,
  };
  const bodyText = JSON.stringify(policyBody);
  const bodySha = sha256Hex(Buffer.from(bodyText, "utf8"));
  const envelope = {
    body_sha256: bodySha,
    device_id: deviceId,
    envelope_version: 2,
    family_id: familyId,
    issued_at: "2026-12-14T18:00:00.000Z",
    policy_version: 1,
    signing_key_id: "local-dev-1",
  };
  const signedText = POLICY_DOMAIN + canonicalize(envelope);
  const challenge = b64url(sha256(bodyText));

  const replayBody = JSON.stringify({ ...policyBody, revision: 2 });
  const replayChallenge = b64url(sha256(replayBody));

  // A WebAuthn assertion, shaped like a real one: rpIdHash || flags || counter,
  // over authData || sha256(clientDataJSON), signed by the credential's P-256 key.
  const rpId = "portal.freyajeffers.rocks";
  const origin = `https://${rpId}`;
  const clientDataJSON = JSON.stringify({ type: "webauthn.get", challenge, origin, crossOrigin: false });
  const flags = Buffer.from([0x01 | 0x04]);
  const counter = Buffer.alloc(4);
  const authData = Buffer.concat([sha256(rpId), flags, counter]);
  const assertionSignature = sign("sha256", Buffer.concat([authData, createHash("sha256").update(clientDataJSON).digest()]), credential.privateKey);

  /** @type {Array<Record<string, any>>} */
  const policies = [
    {
      device_id: deviceId,
      revision: 1,
      body_text: bodyText,
      body_sha256: bodySha,
      envelope_version: 2,
      signed_payload: Buffer.from(signedText, "utf8").toString("base64"),
      signature: signEd(serverKey.privateKey, signedText),
      signing_key_id: "local-dev-1",
      signing_key_pem: serverPem,
      signing_key_status: "active",
      parent_cosignature: {
        parent_key_id: parentFingerprint,
        scheme: "ed25519",
        signature_b64: signEd(parentKey.privateKey, bodyText),
        challenge_b64url: challenge,
        authenticator_data_b64url: null,
        client_data_json_b64url: null,
      },
      published_at: "2026-12-14T18:00:00.000Z",
    },
    {
      device_id: deviceId,
      revision: 2,
      body_text: bodyText,
      body_sha256: bodySha,
      envelope_version: 2,
      signed_payload: Buffer.from(POLICY_DOMAIN + canonicalize({ ...envelope, policy_version: 2 }), "utf8").toString("base64"),
      signature: signEd(serverKey.privateKey, POLICY_DOMAIN + canonicalize({ ...envelope, policy_version: 2 })),
      signing_key_id: "local-dev-1",
      signing_key_pem: serverPem,
      signing_key_status: "active",
      parent_cosignature: {
        parent_key_id: credentialFingerprint,
        scheme: "webauthn_es256",
        signature_b64: b64url(assertionSignature),
        challenge_b64url: challenge,
        authenticator_data_b64url: b64url(authData),
        client_data_json_b64url: b64url(Buffer.from(clientDataJSON, "utf8")),
      },
      published_at: "2026-12-14T18:02:00.000Z",
    },
  ];

  // --- witness checkpoints -------------------------------------------------
  const catalogDigestOne = {
    triggers: sha256Hex("triggers-one"),
    functions: sha256Hex("functions-one"),
    event_triggers: sha256Hex("event-triggers"),
    cron_jobs: sha256Hex("cron"),
    schema_audit_log: { entries: 3, head: "7" },
  };
  const catalogDigestTwo = { ...catalogDigestOne, functions: sha256Hex("functions-two") };
  const canonical = (/** @type {Record<string, any>} */ digest) =>
    Object.keys(digest)
      .sort()
      .map((key) => `${key}=${typeof digest[key] === "object" ? JSON.stringify(digest[key]) : String(digest[key])}`)
      .join("|");
  const checkpoints = [];
  let checkpointPrev = GENESIS;
  for (const [index, digest] of [catalogDigestOne, catalogDigestTwo].entries()) {
    const stamp = `2026-12-14T1${index + 7}:00:00.000000Z`;
    const canonicalText = canonical(digest);
    const sha = checkpointHash(checkpointPrev, canonicalText, stamp);
    checkpoints.push({
      seq: index + 1,
      checkpoint_sha256: sha,
      previous_sha256: checkpointPrev,
      catalog_digest: digest,
      catalog_canonical: canonicalText,
      stamp,
      created_text: stamp.replace("T", " ").replace("Z", "+00"),
      usage_merkle_root: null,
      usage_merkle_date: null,
    });
    checkpointPrev = sha;
  }

  const valid = {
    v: 1,
    kind: "phone-diary-verification-bundle",
    generated_at: "2026-12-14T18:04:22.000000Z",
    timezone: "UTC",
    family: { id: familyId, name: "Winslow household", deletion_state: "active" },
    role: "viewer",
    limits: { max_audit_entries: 20000, max_events_per_device: 5000, max_checkpoints: 10000 },
    audit: {
      chain: { seq: auditEntries.length, head_hash: auditEntries[auditEntries.length - 1].entry_hash },
      total_entries: auditEntries.length,
      truncated: false,
      entries: auditEntries,
      sensitive_reads: [
        {
          id: auditEntries[1].id,
          action: "READ_SENSITIVE_DATA",
          actor_id: userId,
          target_id: deviceId,
          detail: { category: "diary", rows: 3 },
          created_at: "2026-12-14T18:04:23.000000Z",
        },
      ],
    },
    devices: [
      {
        id: deviceId,
        nickname: "Freya's phone",
        key_fingerprint: deviceFingerprint,
        public_key_pem: devicePem,
        attestation_level: "strongbox",
        enrollment_state: "active",
        app_version: "1.0.0",
        apk_sha256: apkSha,
        created_at: "2026-12-01T09:00:00.000000Z",
      },
    ],
    device_chains: [
      {
        device_id: deviceId,
        total_rows: events.length,
        window: {
          entries: events.length,
          truncated: false,
          anchor_prev_hash: events[0].prev_hash,
          head_hash: events[events.length - 1].entry_hash,
        },
        rows: events,
      },
    ],
    sync_proofs: proofs,
    policies,
    parent_keys: [
      {
        key_fingerprint: parentFingerprint,
        public_key_pem: parentPem,
        scheme: "ed25519",
        status: "active",
        rp_id: null,
        credential_id_b64url: null,
        user_id: userId,
        label: "Recovery card",
      },
      {
        key_fingerprint: credentialFingerprint,
        public_key_pem: credentialPem,
        scheme: "webauthn_es256",
        status: "active",
        rp_id: rpId,
        credential_id_b64url: b64url(Buffer.from("credential-id")),
        user_id: userId,
        label: "YubiKey",
      },
    ],
    release: {
      app_package: "com.jeffers.phonediary",
      devices: [
        {
          device_id: deviceId,
          app_version: "1.0.0",
          apk_sha256: apkSha,
          policy_revision: 2,
          pinned_apk_sha256: [apkSha],
        },
      ],
    },
    custody: { enforced: true },
    witness: { total_checkpoints: checkpoints.length, truncated: false, checkpoints },
  };

  // A phone that was re-enrolled: its old row was merged into `deviceId`. The absorbed
  // row is a tombstone that names its survivor, and the record's digest is the server's
  // own formula (pd_merge_record_sha256), recomputed by the verifier.
  const absorbedId = "d0000000-0000-4000-8000-0000000000d2";
  /** @type {Record<string, any>} */
  const absorbedDevice = {
    id: absorbedId,
    nickname: "Freya's phone (old row)",
    key_fingerprint: `sha256:${sha256Hex("absorbed-pem").slice(0, 16)}`,
    public_key_pem: "-----BEGIN PUBLIC KEY-----absorbed-----END PUBLIC KEY-----",
    attestation_level: "strongbox",
    enrollment_state: "revoked",
    tombstone_kind: "merged",
    merged_into_device_id: deviceId,
    app_version: "1.0.0",
    apk_sha256: apkSha,
    created_at: "2026-11-20T09:00:00.000000Z",
  };
  const mergeRecord = {
    id: "f0000000-0000-4000-8000-0000000000m1".replace("m1", "01"),
    survivor_device_id: deviceId,
    absorbed_device_id: absorbedId,
    survivor_seq_min: 1,
    survivor_seq_max: 6,
    absorbed_seq_min: 1,
    absorbed_seq_max: 4,
    seq_offset: 6,
    overlapping: true,
    absorbed_events: 3,
    duplicate_events: 1,
    duplicate_event_ids: [events[0].event_id],
    checkpoint_seq: checkpoints.length,
    merged_at: "2026-12-14T17:00:00.000000Z",
    record_sha256: "",
  };
  mergeRecord.record_sha256 = mergeRecordSha256(mergeRecord);
  valid.devices.push(absorbedDevice);
  valid.merge_records = [mergeRecord];

  const pin = {
    v: 1,
    family_id: familyId,
    audit: {
      seq: valid.audit.chain.seq,
      head_hash: valid.audit.chain.head_hash,
      entries: valid.audit.entries.length,
    },
    devices: { [deviceId]: { head_hash: valid.device_chains[0].window.head_hash } },
    witness: { seq: checkpoints[checkpoints.length - 1].seq, head_sha256: checkpoints[checkpoints.length - 1].checkpoint_sha256 },
    pinned_at: "2026-12-14T18:05:00.000Z",
  };

  return { valid, pin, replayBody, replayChallenge };
}

/** @param {any} value */
function clone(value) {
  return JSON.parse(JSON.stringify(value));
}

/** @param {any} bundle */
function resealAudit(bundle) {
  let prev = GENESIS;
  for (const entry of bundle.audit.entries) {
    entry.prev_hash = prev;
    entry.entry_hash = auditHash(prev, entry);
    prev = entry.entry_hash;
  }
  bundle.audit.chain.seq = bundle.audit.entries.length;
  bundle.audit.chain.head_hash = prev;
  bundle.audit.total_entries = bundle.audit.entries.length;
  return bundle;
}

/** @param {any} bundle */
function resealDevice(bundle) {
  for (const chain of bundle.device_chains) {
    let prev = chain.rows.length > 0 ? chain.rows[0].prev_hash : GENESIS;
    for (const row of chain.rows) {
      row.prev_hash = prev;
      row.entry_hash = eventHash(prev, row);
      prev = row.entry_hash;
    }
    chain.window.head_hash = prev;
    chain.window.entries = chain.rows.length;
  }
  return bundle;
}

/**
 * Every tampered bundle, with the verdict it must produce.
 * @returns {Record<string, {bundle: any, pin?: any, codes: string[], exit: number, why: string}>}
 */
export function variants() {
  const { valid, pin, replayBody, replayChallenge } = buildFixtureSet();
  /** @type {Record<string, {bundle: any, pin?: any, codes: string[], exit: number, why: string}>} */
  const out = {};

  // Link 6 / tamper: a phone reports an APK the parent's release gate did not pin.
  {
    const bundle = clone(valid);
    bundle.release.devices[0].apk_sha256 = sha256Hex("trojan-apk");
    out["apk-hash-mismatch"] = {
      bundle,
      codes: ["APK_HASH_MISMATCH"],
      exit: 1,
      why: "the running APK digest is not any pinned release hash",
    };
  }

  // A merge record whose numbers were edited after the fact: the digest no longer
  // recomputes, which is what an offline reader of the export can check.
  {
    const bundle = clone(valid);
    bundle.merge_records[0].seq_offset += 1;
    out["merge-record-edited"] = {
      bundle,
      codes: ["MERGE_RECORD_TAMPERED"],
      exit: 1,
      why: "a merge record's offset was edited after it was recorded",
    };
  }

  // A merge record whose absorbed device is not a tombstone of its survivor: the
  // alias was cleared (or the row re-pointed), so the merge names nothing.
  {
    const bundle = clone(valid);
    bundle.devices[1].merged_into_device_id = null;
    out["merge-alias-dangling"] = {
      bundle,
      codes: ["MERGE_ALIAS_DANGLING"],
      exit: 1,
      why: "the absorbed device no longer names its survivor",
    };
  }

  // R6-06: a household whose entries predate the version tag must still verify. Its entries
  // carry `hash_version: 1` and the historical payload, which omitted actor_type/target_type.
  {
    const bundle = clone(valid);
    for (const entry of bundle.audit.entries) entry.hash_version = 1;
    resealAudit(bundle);
    out["audit-legacy-v1"] = {
      bundle,
      codes: [],
      exit: 0,
      why: "version-1 entries verify with the formula they were written with",
    };
  }

  // R6-06 / tamper: a version-2 entry retargeted from one device to another. Under the old
  // formula this is invisible; under v2 it is a broken link.
  {
    const bundle = clone(valid);
    bundle.audit.entries[1].target_id = "d0000000-0000-4000-8000-0000000000ff";
    out["audit-v2-retargeted"] = {
      bundle,
      codes: ["AUDIT_HASH_MISMATCH"],
      exit: 1,
      why: "a v2 entry whose target was rewritten no longer recomputes",
    };
  }

  // ADV-9 / tamper: edit one audit row's hash.
  {
    const bundle = clone(valid);
    bundle.audit.entries[1].entry_hash = sha256Hex("edited");
    out["audit-hash-edited"] = { bundle, codes: ["AUDIT_HASH_MISMATCH"], exit: 1, why: "one entry hash was edited" };
  }

  // ADV-7: rewrite history *and* recompute every hash. Self-consistent, so only the
  // pin catches it.
  {
    const bundle = clone(valid);
    bundle.audit.entries[0].action = "POLICY_PUBLISHED_SILENTLY";
    resealAudit(bundle);
    out["audit-rewritten-resealed"] = {
      bundle,
      pin,
      codes: ["WITNESS_FORK_DETECTED"],
      exit: 2,
      why: "a superuser rewrote the first audit row and recomputed the whole chain",
    };
  }

  // ADV-7: drop the newest audit rows (tail truncation).
  {
    const bundle = clone(valid);
    bundle.audit.entries = bundle.audit.entries.slice(0, 2);
    out["audit-tail-truncated"] = {
      bundle,
      pin,
      codes: ["AUDIT_TAIL_TRUNCATED", "WITNESS_FORK_DETECTED"],
      exit: 2,
      why: "the newest audit rows are gone while family_chain still counts them; the pin also sees the rollback",
    };
  }

  // Fail closed on an empty chain that claims entries.
  {
    const bundle = clone(valid);
    bundle.audit.entries = [];
    out["audit-emptied"] = {
      bundle,
      codes: ["AUDIT_EMPTY_BUT_HEAD_CLAIMS_ENTRIES"],
      exit: 1,
      why: "an export that carries no entries must not read as a clean chain",
    };
  }

  // ADV-8: edit a stored diary row.
  {
    const bundle = clone(valid);
    bundle.device_chains[0].rows[0].payload_text = '{"package_name": "com.example.chat", "title": "edited"}';
    out["device-payload-edited"] = { bundle, codes: ["DEVICE_CHAIN_BROKEN"], exit: 1, why: "a stored event payload was edited" };
  }

  // ADV-8: inject a synthetic event that claims device provenance with no batch.
  {
    const bundle = clone(valid);
    const row = clone(bundle.device_chains[0].rows[2]);
    row.id = "c1000000-0000-4000-8000-000000000099";
    row.event_id = "c0000000-0000-4000-8000-000000000099";
    row.event_type = "APP_OPENED";
    row.payload_text = '{"package_name": "com.example.secret"}';
    row.local_seq = 4;
    row.sync_proof_id = null;
    bundle.device_chains[0].rows.push(row);
    resealDevice(bundle);
    out["synthetic-event-injected"] = {
      bundle,
      codes: ["UNPROVEN_DEVICE_EVENT"],
      exit: 1,
      why: "a parent or the server injected a row without a hardware-attested batch",
    };
  }

  // ADV-9: the child denies a batch; the batch signature still names it.
  {
    const bundle = clone(valid);
    const stranger = generateKeyPairSync("ed25519");
    bundle.sync_proofs[0].proof_signature = sign(
      null,
      Buffer.from(bundle.sync_proofs[0].signed_payload_sha256, "utf8"),
      stranger.privateKey,
    ).toString("base64");
    out["proof-signature-forged"] = {
      bundle,
      codes: ["PROOF_SIGNATURE_INVALID"],
      exit: 1,
      why: "a batch proof signed by a key that is not the phone's",
    };
  }

  // A batch the bundle does not carry.
  {
    const bundle = clone(valid);
    bundle.device_chains[0].rows[0].sync_proof_id = "b0000000-0000-4000-8000-0000000000ff";
    out["proof-missing"] = { bundle, codes: ["PROOF_MISSING"], exit: 1, why: "an event names a batch that is not in the bundle" };
  }

  // ADV-7: the maintainer signs a permissive policy with the server key only.
  {
    const bundle = clone(valid);
    bundle.policies[0].parent_cosignature = null;
    out["policy-cosignature-missing"] = {
      bundle,
      codes: ["POLICY_COSIGNATURE_MISSING"],
      exit: 1,
      why: "split custody is enforced but the revision has no second parent's signature",
    };
  }

  // A co-signature moved from another revision.
  {
    const bundle = clone(valid);
    bundle.policies[0].parent_cosignature.challenge_b64url = replayChallenge;
    out["policy-cosignature-replayed"] = {
      bundle,
      codes: ["POLICY_COSIGNATURE_CHALLENGE"],
      exit: 1,
      why: "a co-signature made for a different body was moved onto this revision",
    };
  }

  // A signature over a different policy, moved onto this revision.
  {
    const bundle = clone(valid);
    const stranger = generateKeyPairSync("ed25519");
    bundle.policies[0].signature = sign(
      null,
      Buffer.from(POLICY_DOMAIN + canonicalize({ ...bundle.policies[1].envelope ?? {}, revision: 99 }), "utf8"),
      stranger.privateKey,
    ).toString("base64");
    out["policy-signature-invalid"] = {
      bundle,
      codes: ["POLICY_SIGNATURE_INVALID"],
      exit: 1,
      why: "the server signature does not verify with the key the bundle names",
    };
  }

  // A signed envelope that no longer names this revision's body.
  {
    const bundle = clone(valid);
    const decoded = Buffer.from(bundle.policies[0].signed_payload, "base64").toString("utf8");
    const envelope = JSON.parse(decoded.slice(POLICY_DOMAIN.length));
    envelope.body_sha256 = sha256Hex("other-body");
    bundle.policies[0].signed_payload = Buffer.from(POLICY_DOMAIN + canonicalize(envelope), "utf8").toString("base64");
    out["policy-envelope-binding"] = {
      bundle,
      codes: ["POLICY_ENVELOPE_BINDING"],
      exit: 1,
      why: "the signed envelope names another body's hash",
    };
  }

  // A signed payload that is not canonical.
  {
    const bundle = clone(valid);
    const decoded = Buffer.from(bundle.policies[0].signed_payload, "base64").toString("utf8");
    const envelope = JSON.parse(decoded.slice(POLICY_DOMAIN.length));
    const keys = Object.keys(envelope).reverse();
    const nonCanonical = `{${keys.map((k) => `${JSON.stringify(k)}:${JSON.stringify(envelope[k])}`).join(",")}}`;
    bundle.policies[0].signed_payload = Buffer.from(POLICY_DOMAIN + nonCanonical, "utf8").toString("base64");
    out["policy-envelope-noncanonical"] = {
      bundle,
      codes: ["POLICY_ENVELOPE_INVALID"],
      exit: 1,
      why: "a malleable encoding of the signed envelope",
    };
  }

  // Link 5: a witness checkpoint whose hash was edited.
  {
    const bundle = clone(valid);
    bundle.witness.checkpoints[0].checkpoint_sha256 = sha256Hex("not-the-checkpoint");
    out["witness-hash-edited"] = { bundle, codes: ["WITNESS_CHAIN_BROKEN"], exit: 1, why: "a checkpoint hash was edited" };
  }

  // ADV-7: checkpoints deleted from the tail.
  {
    const bundle = clone(valid);
    bundle.witness.checkpoints = bundle.witness.checkpoints.slice(0, 1);
    out["witness-rolled-back"] = {
      bundle,
      pin,
      codes: ["WITNESS_FORK_DETECTED"],
      exit: 2,
      why: "the newest witness checkpoint is gone; the chain still verifies on its own",
    };
  }

  // A file that is not a bundle at all.
  {
    const bundle = clone(valid);
    bundle.kind = "something-else";
    out["not-a-bundle"] = { bundle, codes: ["BUNDLE_UNSUPPORTED"], exit: 3, why: "the exit code separates 'cannot verify' from 'verified'" };
  }

  void replayBody;
  return out;
}

/**
 * @param {string} directory
 */
export function emit(directory) {
  const { valid, pin } = buildFixtureSet();
  mkdirSync(join(directory, "tampered"), { recursive: true });
  writeFileSync(join(directory, "valid.json"), `${JSON.stringify(valid, null, 2)}\n`, "utf8");
  writeFileSync(join(directory, "pin.json"), `${JSON.stringify(pin, null, 2)}\n`, "utf8");
  /** @type {Record<string, any>} */
  const manifest = {};
  for (const [name, variant] of Object.entries(variants())) {
    const file = join("tampered", `${name}.json`);
    writeFileSync(join(directory, file), `${JSON.stringify(variant.bundle, null, 2)}\n`, "utf8");
    if (variant.pin) {
      writeFileSync(join(directory, "tampered", `${name}.pin.json`), `${JSON.stringify(variant.pin, null, 2)}\n`, "utf8");
    }
    manifest[name] = { file, pin: variant.pin ? join("tampered", `${name}.pin.json`) : null, codes: variant.codes, exit: variant.exit, why: variant.why };
  }
  writeFileSync(join(directory, "manifest.json"), `${JSON.stringify(manifest, null, 2)}\n`, "utf8");
  return manifest;
}

const invokedDirectly = process.argv[1] && process.argv[1].endsWith("verify-chain-fixtures.mjs");
if (invokedDirectly) {
  const index = process.argv.indexOf("--emit");
  const directory = index === -1 ? join(process.env.TMPDIR ?? "/tmp", "phone-diary-chain-fixtures") : process.argv[index + 1];
  if (!directory) {
    console.error("usage: node tools/verify-chain-fixtures.mjs [--emit DIR]");
    process.exitCode = 2;
  } else {
    emit(directory);
  }
}
