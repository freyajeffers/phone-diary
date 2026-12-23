#!/usr/bin/env node
// @ts-check
// Offline verifier for a Phone Diary family's verification bundle (W12-02F).
//
//   node tools/verify-family-chain.mjs bundle.json [--pin pin.json] [--write-pin pin.json]
//                                                  [--origin https://portal.example] [--json out.json]
//
// The bundle comes from `rpc_verification_bundle_v1` (portal: /f/:familyId/audit/
// verify-bundle). This tool needs nothing but Node's standard library: no npm
// dependencies, no network, no database. It recomputes, from the exported bytes:
//
//   Link 1  the audit_log hash chain, genesis (or the declared window anchor) to
//           family_chain.head_hash and -seq;
//   Link 2  every per-device event chain (live + archived), full-column hashes
//           recomputed and linked, local_seq order checked;
//   Link 3  every event that names a device_sync_proofs batch, against that batch
//           (same device, local_seq inside the batch window, event count, and the
//           Ed25519 signature when the phone sent one) — a row claiming device
//           provenance with no batch is UNPROVEN_DEVICE_EVENT;
//   Link 4  every policy revision's server signature (Ed25519 by the signing key the
//           bundle names) and, once split custody is enforced, the other parent's
//           co-signature (Ed25519 card or WebAuthn P-256 assertion);
//   Link 5  the witness checkpoint chain: each checkpoint hash recomputed from its
//           previous hash, canonical catalogue digest and UTC stamp, and linked to
//           its predecessor;
//   Link 6  running-vs-pinned software parity: each phone's reported app digest against
//           the release-gate hashes the latest signed policy pinned for this package.
//           Missing either side is reported as unverified rather than passed.
//   Link 7  merged phone entities: every merge record's digest recomputed from its own
//           numbers, its devices present in the bundle, and the absorbed device a
//           tombstone that resolves to its survivor. A record whose numbers were edited
//           no longer hashes to record_sha256, and is refused.
//
// What a bundle alone cannot prove, and what --pin adds
// -----------------------------------------------------
// A server that rewrites the whole database and recomputes every hash produces a
// bundle that verifies against itself. That is the ADV-7 attacker. The defence is
// an *out-of-band* copy: pass `--pin` with a pin file written by an earlier run
// (`--write-pin`) — or kept by a parent on another device — and any rewrite, tail
// truncation, device-chain fork or witness rollback since that pin exits 2 with
// WITNESS_FORK_DETECTED. Keep the pin somewhere the server cannot write.
//
// Exit codes: 0 every link verified; 1 a link failed; 2 the bundle contradicts a
// pin (WITNESS_FORK_DETECTED); 3 the bundle could not be verified at all.

import { createHash, createPublicKey, verify as cryptoVerify } from "node:crypto";
import { readFileSync, writeFileSync } from "node:fs";
import { pathToFileURL } from "node:url";

export const GENESIS = "0".repeat(64);
export const POLICY_DOMAIN = "PD_POLICY_V1\u0000";
export const EXIT = Object.freeze({ OK: 0, FAIL: 1, FORK: 2, UNSUPPORTED: 3 });

/** @param {string|Uint8Array} input */
function sha256Hex(input) {
  return createHash("sha256").update(input).digest("hex");
}

/** @param {string} text */
function sha256Bytes(text) {
  return createHash("sha256").update(Buffer.from(text, "utf8")).digest();
}

/** @param {string|Uint8Array} value */
function b64url(value) {
  return Buffer.from(value).toString("base64").replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

/** @param {unknown} value @returns {Buffer | null} */
function b64urlBytes(value) {
  if (typeof value !== "string" || value.length === 0) return null;
  const normal = value.replace(/-/g, "+").replace(/_/g, "/").replace(/\s+/g, "");
  if (!/^[A-Za-z0-9+/]+=*$/.test(normal)) return null;
  try {
    return Buffer.from(normal, "base64");
  } catch {
    return null;
  }
}

/** @param {unknown} value @returns {Record<string, any> | null} */
function asObject(value) {
  return value !== null && typeof value === "object" && !Array.isArray(value)
    ? /** @type {Record<string, any>} */ (value)
    : null;
}

// ---------------------------------------------------------------------------
// RFC 8785 JCS — the canonical form the signing function signs
// ---------------------------------------------------------------------------

/** @param {unknown} value @returns {string} */
export function canonicalize(value) {
  if (value === null) return "null";
  switch (typeof value) {
    case "boolean":
      return value ? "true" : "false";
    case "number":
      if (!Number.isFinite(value)) throw new TypeError("JCS: non-finite number");
      return JSON.stringify(value);
    case "string":
      return JSON.stringify(value);
    case "object":
      break;
    default:
      throw new TypeError(`JCS: unsupported type ${typeof value}`);
  }
  if (Array.isArray(value)) return `[${value.map((item) => canonicalize(item)).join(",")}]`;
  const record = /** @type {Record<string, unknown>} */ (value);
  const parts = [];
  for (const key of Object.keys(record).sort()) {
    const item = record[key];
    if (item === undefined) continue;
    parts.push(`${JSON.stringify(key)}:${canonicalize(item)}`);
  }
  return `{${parts.join(",")}}`;
}

// ---------------------------------------------------------------------------
// Crypto: Ed25519 and P-256 over PEM public keys (no dependencies)
// ---------------------------------------------------------------------------

/**
 * @param {unknown} pem
 * @returns {import("node:crypto").KeyObject | null}
 */
function publicKeyFromPem(pem) {
  if (typeof pem !== "string" || !/-----BEGIN PUBLIC KEY-----/.test(pem)) return null;
  try {
    return createPublicKey(pem);
  } catch {
    return null;
  }
}

/**
 * @param {unknown} pem
 * @param {string} text
 * @param {unknown} signature (base64 or base64url)
 */
function verifyEd25519(pem, text, signature) {
  const key = publicKeyFromPem(pem);
  const sig = b64urlBytes(signature);
  if (!key || !sig || sig.length !== 64) return false;
  try {
    return cryptoVerify(null, Buffer.from(text, "utf8"), key, sig);
  } catch {
    return false;
  }
}

/**
 * WebAuthn assertion signature: DER or raw r||s, over `authData || sha256(clientDataJSON)`.
 * @param {unknown} pem
 * @param {Uint8Array} data
 * @param {Uint8Array} signature
 */
function verifyP256(pem, data, signature) {
  const key = publicKeyFromPem(pem);
  if (!key) return false;
  const raw = derToRawEcdsa(signature);
  if (!raw) return false;
  try {
    return cryptoVerify("sha256", data, { key, dsaEncoding: "ieee-p1363" }, raw);
  } catch {
    return false;
  }
}

/** @param {Uint8Array} signature @returns {Uint8Array | null} */
function derToRawEcdsa(signature) {
  const sig = Buffer.from(signature);
  if (sig.length === 64) return sig;
  if (sig.length < 8 || sig[0] !== 0x30) return null;
  let offset = 2;
  if ((sig[1] & 0x80) !== 0) {
    const count = sig[1] & 0x7f;
    if (count === 0 || count > 2) return null;
    let length = 0;
    for (let index = 0; index < count; index += 1) length = (length << 8) | sig[2 + index];
    offset = 2 + count;
    if (offset + length !== sig.length) return null;
  } else if (2 + sig[1] !== sig.length) {
    return null;
  }
  /** @param {number} start */
  const readInteger = (start) => {
    if (start + 2 > sig.length || sig[start] !== 0x02) return null;
    const length = sig[start + 1];
    if (length === 0 || start + 2 + length > sig.length) return null;
    let begin = start + 2;
    const to = begin + length;
    while (begin < to - 1 && sig[begin] === 0x00) begin += 1;
    const value = sig.subarray(begin, to);
    if (value.length > 32) return null;
    return { value, next: to };
  };
  const r = readInteger(offset);
  if (!r) return null;
  const s = readInteger(r.next);
  if (!s || s.next !== sig.length) return null;
  const raw = Buffer.alloc(64);
  r.value.copy(raw, 32 - r.value.length);
  s.value.copy(raw, 64 - s.value.length);
  return raw;
}

// ---------------------------------------------------------------------------
// Findings
// ---------------------------------------------------------------------------

/**
 * @typedef {{link: number, code: string, severity: "fail"|"fork"|"warn"|"info", message: string}} Finding
 */

/** @param {Finding[]} findings */
function exitCodeFor(findings) {
  if (findings.some((f) => f.severity === "fork")) return EXIT.FORK;
  if (findings.some((f) => f.severity === "fail")) return EXIT.FAIL;
  return EXIT.OK;
}

/**
 * @param {Finding[]} findings
 * @param {number} link
 * @param {string} code
 * @param {"fail"|"fork"|"warn"|"info"} severity
 * @param {string} message
 */
function add(findings, link, code, severity, message) {
  findings.push({ link, code, severity, message });
}

// ---------------------------------------------------------------------------
// Link 1 — audit chain
// ---------------------------------------------------------------------------

/**
 * @param {Record<string, any>} bundle
 * @param {Finding[]} findings
 */
function verifyAudit(bundle, findings) {
  const audit = asObject(bundle.audit);
  if (!audit) {
    add(findings, 1, "BUNDLE_MALFORMED", "fail", "the bundle has no audit section");
    return { entries: 0, complete: false, head: null };
  }
  const entries = Array.isArray(audit.entries) ? audit.entries : null;
  if (!entries) {
    add(findings, 1, "BUNDLE_MALFORMED", "fail", "audit.entries is not an array");
    return { entries: 0, complete: false, head: null };
  }
  const chain = asObject(audit.chain) ?? { seq: 0, head_hash: GENESIS };
  const chainSeq = Number(chain.seq);
  const head = typeof chain.head_hash === "string" ? chain.head_hash : "";

  if (entries.length === 0) {
    if (chainSeq === 0 && head === GENESIS) {
      return { entries: 0, complete: true, head: GENESIS };
    }
    add(
      findings,
      1,
      "AUDIT_EMPTY_BUT_HEAD_CLAIMS_ENTRIES",
      "fail",
      `family_chain says seq=${chainSeq} head=${head.slice(0, 16)}… but the bundle carries no audit entries`,
    );
    return { entries: 0, complete: false, head };
  }

  let prev = String(entries[0]?.prev_hash ?? "");
  const firstPrev = prev;
  let broken = 0;
  let brokenExample = "";
  for (const entry of entries) {
    // The row says which formula wrote its hash (R6-06). Version 1 is the historical payload,
    // which omitted `actor_type` and `target_type`; version 2 covers them behind a tag. A
    // verifier that assumed one formula would report either its own history or every new entry
    // as broken — and "the chain is broken" is the worst possible false positive here.
    const version = Number(entry.hash_version ?? 1);
    const expect =
      version >= 2
        ? sha256Hex(
            `v2|${prev}|${entry.actor_type ?? ""}|${entry.actor_id ?? ""}|${entry.action}|${entry.target_type ?? ""}|${entry.target_id ?? ""}|${entry.detail_text}|${entry.created_text}`,
          )
        : sha256Hex(
            `${prev}|${entry.action}|${entry.actor_id ?? ""}|${entry.target_id ?? ""}|${entry.detail_text}|${entry.created_text}`,
          );
    if (entry.prev_hash !== prev || entry.entry_hash !== expect) {
      broken += 1;
      if (!brokenExample) {
        brokenExample = `entry ${entry.id ?? "?"} (${entry.action ?? "?"})`;
      }
    }
    prev = String(entry.entry_hash ?? "");
  }
  if (broken > 0) {
    add(
      findings,
      1,
      "AUDIT_HASH_MISMATCH",
      "fail",
      `${broken} of ${entries.length} audit entries do not recompute (first: ${brokenExample})`,
    );
  } else {
    add(findings, 1, "AUDIT_CHAIN_VERIFIED", "info", `${entries.length} audit entries recompute and link`);
  }

  const truncated = audit.truncated === true;
  const complete = !truncated && entries.length === chainSeq;
  if (!truncated) {
    if (entries.length !== chainSeq) {
      add(
        findings,
        1,
        entries.length < chainSeq ? "AUDIT_TAIL_TRUNCATED" : "AUDIT_SEQ_MISMATCH",
        "fail",
        `family_chain.seq is ${chainSeq} but the bundle carries ${entries.length} entries`,
      );
    }
    if (firstPrev !== GENESIS) {
      add(findings, 1, "AUDIT_GENESIS_BROKEN", "fail", `the first audit entry's prev_hash is not genesis: ${firstPrev}`);
    }
  } else {
    add(
      findings,
      1,
      "AUDIT_WINDOW_PARTIAL",
      "warn",
      `the bundle carries the newest ${entries.length} of ${audit.total_entries ?? "?"} audit entries; genesis is not covered`,
    );
  }

  if (prev !== head) {
    add(
      findings,
      1,
      "AUDIT_HEAD_MISMATCH",
      "fail",
      `the last entry hashes to ${prev.slice(0, 16)}… but family_chain.head_hash is ${head.slice(0, 16)}…`,
    );
  } else {
    add(findings, 1, "AUDIT_HEAD_MATCHES", "info", `head_hash ${head.slice(0, 16)}… matches family_chain`);
  }

  return { entries: entries.length, complete, head, firstPrev };
}

// ---------------------------------------------------------------------------
// Link 2 — device event chains
// ---------------------------------------------------------------------------

/** @param {Record<string, any>} bundle @param {Finding[]} findings */
function verifyDeviceChains(bundle, findings) {
  const chains = Array.isArray(bundle.device_chains) ? bundle.device_chains : null;
  if (!chains) {
    add(findings, 2, "BUNDLE_MALFORMED", "fail", "device_chains is not an array");
    return new Map();
  }
  /** @type {Map<string, {head: string|null, complete: boolean, rows: number}>} */
  const heads = new Map();
  for (const chain of chains) {
    const deviceId = String(chain.device_id ?? "?");
    const rows = Array.isArray(chain.rows) ? chain.rows : [];
    const window = asObject(chain.window) ?? {};
    if (rows.length === 0) {
      heads.set(deviceId, { head: null, complete: window.truncated !== true, rows: 0 });
      continue;
    }
    const anchor = String(window.anchor_prev_hash ?? rows[0].prev_hash ?? "");
    if (anchor !== rows[0].prev_hash) {
      add(
        findings,
        2,
        "DEVICE_WINDOW_ANCHOR_MISMATCH",
        "fail",
        `device ${deviceId}: the window declares anchor ${String(anchor).slice(0, 12)}… but the first row links to ${String(rows[0].prev_hash).slice(0, 12)}…`,
      );
    }
    let prev = String(rows[0].prev_hash ?? "");
    let broken = 0;
    /** @type {number | null} */
    let lastSeq = null;
    /** @type {Array<[number, number]>} */
    const gaps = [];
    const overflowSeqs = rows
      .filter((/** @type {Record<string, any>} */ r) => r.event_type === "QUEUE_OVERFLOW")
      .map((/** @type {Record<string, any>} */ r) => r.local_seq)
      .filter((/** @type {unknown} */ s) => s !== null && s !== undefined);
    for (const row of rows) {
      const expect = sha256Hex(`${prev}|${row.event_id}|${row.payload_text}`);
      if (row.prev_hash !== prev || row.entry_hash !== expect) broken += 1;
      prev = String(row.entry_hash ?? "");
      if (row.local_seq !== null && row.local_seq !== undefined) {
        const seq = Number(row.local_seq);
        if (lastSeq !== null && seq <= lastSeq) {
          add(
            findings,
            2,
            "LOCAL_SEQ_OUT_OF_ORDER",
            "fail",
            `device ${deviceId}: local_seq ${seq} follows ${lastSeq} in received order`,
          );
        } else if (lastSeq !== null && seq > lastSeq + 1) {
          const covered = overflowSeqs.some((/** @type {unknown} */ s) => Number(s) > Number(lastSeq) && Number(s) < seq);
          if (!covered) gaps.push([lastSeq, seq]);
        }
        lastSeq = seq;
        if (row.sync_proof_id === null || row.sync_proof_id === undefined) {
          add(
            findings,
            2,
            "UNPROVEN_DEVICE_EVENT",
            "fail",
            `device ${deviceId}: event ${row.event_id} claims local_seq ${row.local_seq} with no device_sync_proofs batch — a row with no hardware-attested proof`,
          );
        }
      }
    }
    if (broken > 0) {
      add(findings, 2, "DEVICE_CHAIN_BROKEN", "fail", `device ${deviceId}: ${broken} of ${rows.length} events do not recompute`);
    }
    for (const [from, to] of gaps) {
      add(
        findings,
        2,
        "LOCAL_SEQ_GAP",
        "fail",
        `device ${deviceId}: local_seq jumps from ${from} to ${to} with no QUEUE_OVERFLOW receipt in the window`,
      );
    }
    const lastHash = String(rows[rows.length - 1].entry_hash ?? "");
    if (window.head_hash && window.head_hash !== lastHash) {
      add(
        findings,
        2,
        "DEVICE_HEAD_MISMATCH",
        "fail",
        `device ${deviceId}: the window's head_hash does not match the last row`,
      );
    }
    const complete = window.truncated !== true;
    if (complete && window.entries !== undefined && Number(window.entries) !== rows.length) {
      add(
        findings,
        2,
        "DEVICE_WINDOW_COUNT_MISMATCH",
        "fail",
        `device ${deviceId}: window.entries is ${window.entries} but ${rows.length} rows were exported`,
      );
    }
    if (!complete) {
      add(
        findings,
        2,
        "DEVICE_WINDOW_PARTIAL",
        "warn",
        `device ${deviceId}: ${rows.length} of ${chain.total_rows ?? "?"} retained events; the tail after ${lastHash.slice(0, 12)}… is covered`,
      );
    }
    heads.set(deviceId, { head: lastHash, complete, rows: rows.length });
  }
  if (chains.length === 0) {
    add(findings, 2, "DEVICE_CHAINS_EMPTY", "info", "no device events were exported for this family");
  }
  return heads;
}

// ---------------------------------------------------------------------------
// Link 3 — batch proofs
// ---------------------------------------------------------------------------

/** @param {Record<string, any>} bundle @param {Finding[]} findings */
function verifyProofs(bundle, findings) {
  const proofs = Array.isArray(bundle.sync_proofs) ? bundle.sync_proofs : [];
  const devices = new Map((Array.isArray(bundle.devices) ? bundle.devices : []).map((d) => [d.id, d]));
  const proofsById = new Map(proofs.map((p) => [p.id, p]));
  const chains = Array.isArray(bundle.device_chains) ? bundle.device_chains : [];

  /** @type {Map<string, number>} */
  const counts = new Map();
  let signedBatches = 0;
  let signedFailures = 0;

  for (const chain of chains) {
    const deviceId = String(chain.device_id ?? "?");
    const complete = asObject(chain.window)?.truncated !== true;
    for (const row of Array.isArray(chain.rows) ? chain.rows : []) {
      if (row.sync_proof_id === null || row.sync_proof_id === undefined) continue;
      const proof = proofsById.get(row.sync_proof_id);
      if (!proof) {
        add(
          findings,
          3,
          "PROOF_MISSING",
          "fail",
          `device ${deviceId}: event ${row.event_id} names batch ${row.sync_proof_id}, which the bundle does not carry`,
        );
        continue;
      }
      if (proof.device_id !== deviceId) {
        add(findings, 3, "PROOF_DEVICE_MISMATCH", "fail", `device ${deviceId}: batch ${proof.id} belongs to device ${proof.device_id}`);
      }
      counts.set(proof.id, (counts.get(proof.id) ?? 0) + 1);
      if (row.local_seq !== null && row.local_seq !== undefined) {
        const from = proof.local_seq_from;
        const to = proof.local_seq_to;
        if (from !== null && from !== undefined && Number(row.local_seq) < Number(from)) {
          add(findings, 3, "PROOF_SEQ_OUT_OF_RANGE", "fail", `batch ${proof.id}: event local_seq ${row.local_seq} is before ${from}`);
        }
        if (to !== null && to !== undefined && Number(row.local_seq) > Number(to)) {
          add(findings, 3, "PROOF_SEQ_OUT_OF_RANGE", "fail", `batch ${proof.id}: event local_seq ${row.local_seq} is after ${to}`);
        }
      }
    }
  }

  // Whether this data carries the batch-to-row linkage at all. Until a build stamps
  // `device_events.sync_proof_id`, a proof exists for a batch and no exported row names
  // it: the counts then say nothing about missing rows, so they are reported rather than
  // judged. A proof that *is* named by rows is judged strictly, including the
  // "declared 3, exported 2" case that means a row was dropped.
  /** @type {Set<string>} */
  const devicesWithLinks = new Set();
  for (const chain of chains) {
    if ((Array.isArray(chain.rows) ? chain.rows : []).some((/** @type {any} */ row) => row.sync_proof_id)) {
      devicesWithLinks.add(String(chain.device_id));
    }
  }
  const unlinkedProofs = proofs.filter((proof) => !devicesWithLinks.has(String(proof.device_id)));
  if (unlinkedProofs.length > 0) {
    const affected = [...new Set(unlinkedProofs.map((proof) => String(proof.device_id)))];
    add(
      findings,
      3,
      "PROOF_UNLINKED",
      "warn",
      `${unlinkedProofs.length} batches on device(s) ${affected.join(", ")} declare events that no exported row names: ` +
        "this data does not carry batch-to-row linkage, so batch contents are reported, not judged",
    );
  }

  for (const proof of proofs) {
    const seen = counts.get(proof.id) ?? 0;
    const declared = Number(proof.event_count ?? 0);
    const linked = devicesWithLinks.has(String(proof.device_id));
    const complete = chains.find((c) => c.device_id === proof.device_id)?.window?.truncated !== true;
    if (seen > declared) {
      add(findings, 3, "PROOF_COUNT_MISMATCH", "fail", `batch ${proof.id} declares ${declared} events but ${seen} reference it`);
    } else if (linked && seen < declared && complete) {
      add(
        findings,
        3,
        "PROOF_COUNT_MISMATCH",
        "fail",
        `batch ${proof.id} declares ${declared} events but only ${seen} were exported (the chain is complete, so rows are missing)`,
      );
    }
    if (typeof proof.proof_signature === "string" && proof.proof_signature.length > 0) {
      const device = devices.get(proof.device_id);
      if (!device) {
        add(findings, 3, "PROOF_UNKNOWN_DEVICE", "fail", `batch ${proof.id} belongs to device ${proof.device_id}, which the bundle does not list`);
      } else {
        const keyOk =
          proof.key_fingerprint === undefined ||
          proof.key_fingerprint === null ||
          proof.key_fingerprint === device.key_fingerprint;
        if (!keyOk) {
          add(findings, 3, "PROOF_KEY_FINGERPRINT", "fail", `batch ${proof.id} was signed with key ${proof.key_fingerprint}, not this device's`);
        }
        const key = publicKeyFromPem(device.public_key_pem);
        const sig = b64urlBytes(proof.proof_signature);
        // A signed inventory proof signs the canonical inventory digest, which the
        // bundle carries as signed_payload_sha256; every other proof signs the batch
        // hash it received. Verifying the wrong one is how a legitimate report reads
        // as PROOF_SIGNATURE_INVALID.
        const message =
          typeof proof.signed_payload_sha256 === "string" && proof.signed_payload_sha256
            ? proof.signed_payload_sha256
            : String(proof.batch_sha256);
        const valid =
          (proof.algorithm === "ECDSA-P256" || key?.asymmetricKeyType === "ec") && sig
            ? verifyP256(device.public_key_pem, Buffer.from(message, "utf8"), sig)
            : verifyEd25519(device.public_key_pem, message, proof.proof_signature);
        if (valid) signedBatches += 1;
        else {
          signedFailures += 1;
          add(findings, 3, "PROOF_SIGNATURE_INVALID", "fail", `batch ${proof.id}: the device signature does not verify over ${message === proof.signed_payload_sha256 ? "signed_payload_sha256" : "batch_sha256"}`);
        }
      }
    }
  }

  add(
    findings,
    3,
    "PROOF_SUMMARY",
    "info",
    `${proofs.length} batches (${signedBatches} with a verified device signature, ${signedFailures} failing)`,
  );
  return { proofs: proofs.length, signed: signedBatches };
}

// ---------------------------------------------------------------------------
// Link 4 — signed policy revisions (server key + parent co-signature)
// ---------------------------------------------------------------------------

/** @param {Record<string, any>} bundle @param {Finding[]} findings @param {{origins?: string[]}} options */
function verifyPolicies(bundle, findings, options) {
  const policies = Array.isArray(bundle.policies) ? bundle.policies : [];
  const parentKeys = new Map((Array.isArray(bundle.parent_keys) ? bundle.parent_keys : []).map((k) => [k.key_fingerprint, k]));
  const enforced = asObject(bundle.custody)?.enforced === true;
  let verified = 0;
  let cosigned = 0;

  for (const policy of policies) {
    const label = `device ${policy.device_id} revision ${policy.revision}`;
    const bodyText = String(policy.body_text ?? "");
    if (policy.body_sha256 !== sha256Hex(Buffer.from(bodyText, "utf8"))) {
      add(findings, 4, "POLICY_BODY_HASH", "fail", `${label}: body_sha256 does not match the exported body text`);
    }

    // The server's own signature is over the *signed payload* the function stored:
    // `PD_POLICY_V1\0` + the canonical envelope (v2), or the canonical body (v1).
    // `policy_revisions.envelope` is a database-side record that embeds the signature
    // and its own timestamp, so it is deliberately not what gets verified here.
    const signedPayload =
      typeof policy.signed_payload === "string" && policy.signed_payload.length > 0
        ? decodeSignedPayload(policy.signed_payload)
        : null;
    if (!policy.signing_key_pem) {
      add(findings, 4, "POLICY_KEY_MISSING", "fail", `${label}: signing key ${policy.signing_key_id} is not known`);
    } else {
      let text = "";
      if (signedPayload) {
        text = checkSignedPayload(policy, signedPayload, findings, label) ? signedPayload : "";
      } else if (Number(policy.envelope_version) >= 2) {
        add(
          findings,
          4,
          "POLICY_ENVELOPE_MISSING",
          "fail",
          `${label}: this is an envelope-v2 revision but its signed payload was not exported`,
        );
      } else {
        // v1: the signature is over the canonical body text.
        text = bodyText;
      }
      if (text) {
        if (verifyEd25519(policy.signing_key_pem, text, policy.signature)) {
          verified += 1;
        } else {
          add(findings, 4, "POLICY_SIGNATURE_INVALID", "fail", `${label}: the server signature does not verify with key ${policy.signing_key_id}`);
        }
      }
    }

    const cosignature = asObject(policy.parent_cosignature);
    if (!cosignature) {
      if (enforced) {
        add(
          findings,
          4,
          "POLICY_COSIGNATURE_MISSING",
          "fail",
          `${label}: split custody is enforced but this revision carries no parent co-signature`,
        );
      }
      continue;
    }
    const outcome = verifyParentCosignature(cosignature, parentKeys, bodyText, options);
    if (outcome.ok) cosigned += 1;
    else add(findings, 4, outcome.code, "fail", `${label}: ${outcome.message}`);
  }

  add(
    findings,
    4,
    "POLICY_SUMMARY",
    "info",
    `${policies.length} revisions (${verified} server signatures verified, ${cosigned} parent co-signatures verified, custody ${enforced ? "enforced" : "not enforced"})`,
  );
  return { policies: policies.length, verified, cosigned, enforced };
}

/**
 * `policy_revisions.signed_payload` is stored base64-encoded: the signed text begins with a
 * NUL byte (`PD_POLICY_V1\0`) and a Postgres text/jsonb value cannot hold one. A bare
 * text payload is accepted too, so a future column that stores text directly still
 * verifies.
 *
 * @param {string} raw
 * @returns {string | null}
 */
function decodeSignedPayload(raw) {
  if (raw.startsWith(POLICY_DOMAIN)) return raw;
  const bytes = b64urlBytes(raw.replace(/\+/g, "-").replace(/\//g, "_"));
  if (!bytes) return null;
  const text = bytes.toString("utf8");
  return text.startsWith(POLICY_DOMAIN) ? text : null;
}

/**
 * A signed payload must be the domain tag, the canonical envelope, and an envelope that
 * names *this* revision. A signature over a perfectly canonical envelope for another
 * device or body is a signature for something else.
 *
 * @param {Record<string, any>} policy
 * @param {string} signedPayload
 * @param {Finding[]} findings
 * @param {string} label
 * @returns {boolean}
 */
function checkSignedPayload(policy, signedPayload, findings, label) {
  if (!signedPayload.startsWith(POLICY_DOMAIN)) {
    add(findings, 4, "POLICY_ENVELOPE_INVALID", "fail", `${label}: the signed payload does not start with the policy domain tag`);
    return false;
  }
  const rest = signedPayload.slice(POLICY_DOMAIN.length);
  let envelope;
  try {
    envelope = asObject(JSON.parse(rest));
  } catch {
    envelope = null;
  }
  if (!envelope) {
    add(findings, 4, "POLICY_ENVELOPE_INVALID", "fail", `${label}: the signed payload is not a JSON envelope`);
    return false;
  }
  let canonical = "";
  try {
    canonical = canonicalize(envelope);
  } catch {
    canonical = "";
  }
  if (canonical !== rest) {
    add(findings, 4, "POLICY_ENVELOPE_INVALID", "fail", `${label}: the signed envelope is not in canonical form`);
    return false;
  }
  /** @type {Array<[string, unknown, unknown]>} */
  const bindings = [
    ["body_sha256", envelope.body_sha256, policy.body_sha256],
    ["device_id", envelope.device_id, policy.device_id],
    ["signing_key_id", envelope.signing_key_id, policy.signing_key_id],
    ["policy_version", Number(envelope.policy_version ?? envelope.policy_revision), Number(policy.revision)],
  ];
  for (const [field, inEnvelope, inRow] of bindings) {
    if (inEnvelope !== inRow) {
      add(
        findings,
        4,
        "POLICY_ENVELOPE_BINDING",
        "fail",
        `${label}: the signed envelope's ${field} is ${JSON.stringify(inEnvelope)}, not ${JSON.stringify(inRow)}`,
      );
      return false;
    }
  }
  return true;
}

/**
 * @param {Record<string, any>} cosignature
 * @param {Map<string, any>} parentKeys
 * @param {string} bodyText
 * @param {{origins?: string[]}} options
 * @returns {{ok: true} | {ok: false, code: string, message: string}}
 */
function verifyParentCosignature(cosignature, parentKeys, bodyText, options) {
  const key = parentKeys.get(cosignature.parent_key_id);
  if (!key) {
    return {
      ok: false,
      code: "POLICY_COSIGNATURE_KEY",
      message: `co-signature names key ${cosignature.parent_key_id}, which is not one of this household's parent keys`,
    };
  }
  if (key.status !== "active") {
    return { ok: false, code: "POLICY_COSIGNATURE_KEY", message: `co-signing key ${key.key_fingerprint} is ${key.status}, not active` };
  }
  const expectedChallenge = b64url(sha256Bytes(bodyText));
  if (cosignature.challenge_b64url !== expectedChallenge) {
    return {
      ok: false,
      code: "POLICY_COSIGNATURE_CHALLENGE",
      message: "the co-signature's challenge is not sha256 of this revision's body (it was made for another policy)",
    };
  }
  if (cosignature.scheme === "ed25519") {
    return verifyEd25519(key.public_key_pem, bodyText, cosignature.signature_b64)
      ? { ok: true }
      : { ok: false, code: "POLICY_COSIGNATURE_INVALID", message: "the Ed25519 co-signature does not verify over the body text" };
  }
  if (cosignature.scheme === "webauthn_es256") {
    return verifyWebAuthnAssertion(cosignature, key, expectedChallenge, options);
  }
  return { ok: false, code: "POLICY_COSIGNATURE_SCHEME", message: `unknown co-signature scheme ${cosignature.scheme}` };
}

/**
 * @param {Record<string, any>} cosignature
 * @param {Record<string, any>} key
 * @param {string} expectedChallenge
 * @param {{origins?: string[]}} options
 * @returns {{ok: true} | {ok: false, code: string, message: string}}
 */
function verifyWebAuthnAssertion(cosignature, key, expectedChallenge, options) {
  const clientDataBytes = b64urlBytes(cosignature.client_data_json_b64url);
  const authData = b64urlBytes(cosignature.authenticator_data_b64url);
  const signature = b64urlBytes(cosignature.signature_b64);
  if (!clientDataBytes || !authData || !signature || authData.length < 37) {
    return { ok: false, code: "POLICY_COSIGNATURE_MALFORMED", message: "the WebAuthn co-signature is missing a field or truncated" };
  }
  let data;
  try {
    data = JSON.parse(clientDataBytes.toString("utf8"));
  } catch {
    return { ok: false, code: "POLICY_COSIGNATURE_MALFORMED", message: "clientDataJSON is not JSON" };
  }
  if (data?.type !== "webauthn.get") {
    return { ok: false, code: "POLICY_COSIGNATURE_TYPE", message: "a registration ceremony is not an assertion" };
  }
  if (data.challenge !== expectedChallenge) {
    return { ok: false, code: "POLICY_COSIGNATURE_CHALLENGE", message: "clientDataJSON.challenge does not match this policy body" };
  }
  const origins = (options.origins ?? []).filter((o) => typeof o === "string" && o.length > 0);
  const allowed = origins.length > 0 ? origins : key.rp_id ? [`https://${key.rp_id}`] : [];
  if (allowed.length === 0 || !allowed.includes(data.origin)) {
    return { ok: false, code: "POLICY_COSIGNATURE_ORIGIN", message: `origin ${JSON.stringify(data.origin)} is not allowed (${allowed.join(", ") || "none configured"})` };
  }
  const rpId = key.rp_id ?? "";
  if (!rpId || !authData.subarray(0, 32).equals(sha256Bytes(rpId))) {
    return { ok: false, code: "POLICY_COSIGNATURE_RP_ID", message: "authenticatorData.rpIdHash is not this household's relying party" };
  }
  const flags = authData[32];
  if ((flags & 0x01) === 0 || (flags & 0x04) === 0) {
    return { ok: false, code: "POLICY_COSIGNATURE_UV", message: "the assertion shows presence without user verification" };
  }
  const signed = Buffer.concat([authData, createHash("sha256").update(clientDataBytes).digest()]);
  if (!verifyP256(key.public_key_pem, signed, signature)) {
    return { ok: false, code: "POLICY_COSIGNATURE_INVALID", message: "the P-256 assertion does not verify" };
  }
  return { ok: true };
}

// ---------------------------------------------------------------------------
// Link 5 — witness checkpoint chain
// ---------------------------------------------------------------------------

/** @param {Record<string, any>} bundle @param {Finding[]} findings */
function verifyWitness(bundle, findings) {
  const witness = asObject(bundle.witness);
  const checkpoints = Array.isArray(witness?.checkpoints) ? witness.checkpoints : [];
  if (checkpoints.length === 0) {
    add(findings, 5, "WITNESS_ABSENT", "warn", "the bundle carries no witness checkpoints; nothing external to the database is covered");
    return { checkpoints: 0, head: null, seq: null };
  }
  let prev = String(checkpoints[0]?.previous_sha256 ?? "");
  const truncated = witness?.truncated === true;
  if (!truncated && prev !== GENESIS) {
    add(findings, 5, "WITNESS_GENESIS_BROKEN", "fail", `the first checkpoint's previous_sha256 is not genesis: ${prev.slice(0, 16)}…`);
  }
  let broken = 0;
  let linked = 0;
  for (const checkpoint of checkpoints) {
    if (checkpoint.previous_sha256 !== prev) {
      broken += 1;
    } else {
      linked += 1;
    }
    const expect = sha256Hex(`${checkpoint.previous_sha256}|${checkpoint.catalog_canonical}|${checkpoint.stamp}`);
    if (checkpoint.checkpoint_sha256 !== expect) broken += 1;
    prev = String(checkpoint.checkpoint_sha256 ?? "");
  }
  if (broken > 0) {
    add(findings, 5, "WITNESS_CHAIN_BROKEN", "fail", `${broken} witness checkpoint checks failed over ${checkpoints.length} checkpoints`);
  } else {
    add(findings, 5, "WITNESS_CHAIN_VERIFIED", "info", `${checkpoints.length} witness checkpoints recompute and link (${linked} linked)`);
  }
  if (checkpoints.some((c) => c.usage_merkle_root)) {
    add(
      findings,
      5,
      "WITNESS_USAGE_ROOT_UNBOUND",
      "warn",
      "usage_merkle_root is stored beside a checkpoint but is not part of the hash that covers it, so this verifier cannot prove it",
    );
  }
  const last = checkpoints[checkpoints.length - 1];
  return { checkpoints: checkpoints.length, head: String(last.checkpoint_sha256 ?? ""), seq: Number(last.seq) };
}


// ---------------------------------------------------------------------------
// Link 6 — running-vs-pinned APK digest parity
// ---------------------------------------------------------------------------

/**
 * @param {Record<string, any>} bundle
 * @param {Finding[]} findings
 */
function verifyRelease(bundle, findings) {
  const release = asObject(bundle.release);
  const entries = Array.isArray(release?.devices) ? release.devices : [];
  if (entries.length === 0) {
    add(
      findings,
      6,
      "RELEASE_UNREPORTED",
      "warn",
      "the bundle carries no running-APK digest or pinned release gate, so software parity was not checked",
    );
    return { devices: 0, verified: 0, missing: 0 };
  }
  let verified = 0;
  let missing = 0;
  for (const entry of entries) {
    const deviceId = String(entry?.device_id ?? "?");
    const running = typeof entry?.apk_sha256 === "string" ? entry.apk_sha256.toLowerCase() : "";
    const pinned = (Array.isArray(entry?.pinned_apk_sha256) ? entry.pinned_apk_sha256 : [])
      .map((/** @type {unknown} */ value) => String(value).toLowerCase())
      .filter((/** @type {string} */ value) => /^[0-9a-f]{64}$/.test(value));
    if (!/^[0-9a-f]{64}$/.test(running) || pinned.length === 0) {
      missing += 1;
      add(
        findings,
        6,
        "APK_HASH_UNVERIFIED",
        "warn",
        `device ${deviceId}: ${!/^[0-9a-f]{64}$/.test(running)
          ? "no running-APK digest was reported"
          : "the latest signed policy pins no release hash for this package"}; parity is not claimed`,
      );
      continue;
    }
    if (pinned.includes(running)) {
      verified += 1;
      add(
        findings,
        6,
        "APK_HASH_VERIFIED",
        "info",
        `device ${deviceId}: running APK ${running.slice(0, 12)}… matches a parent-pinned release hash`,
      );
    } else {
      add(
        findings,
        6,
        "APK_HASH_MISMATCH",
        "fail",
        `device ${deviceId}: running APK ${running.slice(0, 12)}… is not any of the ${pinned.length} pinned release hash(es)`,
      );
    }
  }
  add(
    findings,
    6,
    "RELEASE_SUMMARY",
    "info",
    `${entries.length} device(s): ${verified} running-APK digest(s) match their pinned release gate, ${missing} unverified`,
  );
  return { devices: entries.length, verified, missing };
}

// ---------------------------------------------------------------------------
// Link 7 — merged phone entities
// ---------------------------------------------------------------------------

/**
 * The server's digest of one merge record (`pd_merge_record_sha256`), recomputed from the
 * exported numbers. The shared event ids are joined sorted with commas because jsonb's own
 * text output is a Postgres rendering, not a portable one.
 *
 * @param {Record<string, any>} record
 * @returns {string}
 */
export function mergeRecordSha256(record) {
  const ids = (Array.isArray(record.duplicate_event_ids) ? record.duplicate_event_ids : [])
    .map((/** @type {unknown} */ value) => String(value))
    .sort()
    .join(",");
  const text =
    "pd_merge_record_v1|" +
    `${record.survivor_device_id}|${record.absorbed_device_id}|` +
    `${Number(record.seq_offset ?? 0)}|${Number(record.absorbed_events ?? 0)}|` +
    `${Number(record.duplicate_events ?? 0)}|${Number(record.checkpoint_seq ?? 0)}|` +
    ids;
  return sha256Hex(text);
}

/** @param {Record<string, any>} bundle @param {Finding[]} findings */
function verifyMerges(bundle, findings) {
  const records = Array.isArray(bundle.merge_records) ? bundle.merge_records : [];
  const devices = new Map(
    (Array.isArray(bundle.devices) ? bundle.devices : []).map((d) => [String(d.id), d]),
  );

  let verified = 0;
  for (const record of records) {
    if (record === null || typeof record !== "object" || Array.isArray(record)) {
      add(findings, 7, "MERGE_RECORD_UNREADABLE", "fail", "a merge record is not an object");
      continue;
    }
    const label = `merge ${record.id ?? "?"}`;
    const expected = mergeRecordSha256(record);
    if (record.record_sha256 !== expected) {
      add(
        findings,
        7,
        "MERGE_RECORD_TAMPERED",
        "fail",
        `${label}: record_sha256 ${String(record.record_sha256).slice(0, 16)}… does not recompute to ${expected.slice(0, 16)}…`,
      );
      continue;
    }
    const survivor = devices.get(String(record.survivor_device_id));
    const absorbed = devices.get(String(record.absorbed_device_id));
    if (!survivor || !absorbed) {
      add(
        findings,
        7,
        "MERGE_DEVICE_UNKNOWN",
        "fail",
        `${label}: names a device the bundle does not list`,
      );
      continue;
    }
    if (absorbed.tombstone_kind !== "merged" || String(absorbed.merged_into_device_id) !== String(record.survivor_device_id)) {
      add(
        findings,
        7,
        "MERGE_ALIAS_DANGLING",
        "fail",
        `${label}: the absorbed device is not a merged tombstone of its survivor (tombstone_kind=${JSON.stringify(absorbed.tombstone_kind)})`,
      );
      continue;
    }
    if (Number(record.duplicate_events ?? 0) !== (Array.isArray(record.duplicate_event_ids) ? record.duplicate_event_ids.length : 0)) {
      add(findings, 7, "MERGE_DUPLICATE_COUNT", "fail", `${label}: duplicate_events disagrees with the ids it lists`);
      continue;
    }
    verified += 1;
  }

  add(
    findings,
    7,
    "MERGE_SUMMARY",
    "info",
    records.length === 0
      ? "no phone rows were merged in this family"
      : `${records.length} merge record(s), ${verified} verified`,
  );
  return { records: records.length, verified };
}

// ---------------------------------------------------------------------------
// Pin — the out-of-band memory that defeats a full rewrite
// ---------------------------------------------------------------------------

/**
 * @param {Record<string, any>} bundle
 * @returns {{v: number, family_id: string, audit: {seq: number, head_hash: string, entries: number}, devices: Record<string, {head_hash: string|null}>, witness: {seq: number|null, head_sha256: string|null}, pinned_at: string}}
 */
export function buildPin(bundle) {
  /** @type {Record<string, {head_hash: string | null}>} */
  const devices = {};
  for (const chain of Array.isArray(bundle.device_chains) ? bundle.device_chains : []) {
    devices[String(chain.device_id)] = { head_hash: chain.window?.head_hash ?? null };
  }
  const checkpoints = Array.isArray(bundle.witness?.checkpoints) ? bundle.witness.checkpoints : [];
  const last = checkpoints[checkpoints.length - 1] ?? null;
  return {
    v: 1,
    family_id: String(bundle.family?.id ?? ""),
    audit: {
      seq: Number(bundle.audit?.chain?.seq ?? 0),
      head_hash: String(bundle.audit?.chain?.head_hash ?? GENESIS),
      entries: Number(bundle.audit?.chain?.seq ?? 0),
    },
    devices,
    witness: { seq: last ? Number(last.seq) : null, head_sha256: last ? String(last.checkpoint_sha256) : null },
    pinned_at: new Date().toISOString(),
  };
}

/**
 * @param {Record<string, any>} bundle
 * @param {Record<string, any>} pin
 * @param {Finding[]} findings
 */
function verifyPin(bundle, pin, findings) {
  const familyPinned = String(pin.family_id ?? "");
  const familyNow = String(bundle.family?.id ?? "");
  if (familyPinned !== familyNow) {
    add(findings, 0, "PIN_FAMILY_MISMATCH", "fork", `the pin is for family ${familyPinned}, the bundle is for ${familyNow}`);
    return;
  }

  const chainSeq = Number(bundle.audit?.chain?.seq ?? 0);
  const pinnedSeq = Number(pin.audit?.seq ?? 0);
  if (chainSeq < pinnedSeq) {
    add(findings, 0, "WITNESS_FORK_DETECTED", "fork", `audit seq went backwards: ${pinnedSeq} → ${chainSeq} (tail truncation or rollback)`);
  } else {
    const entries = Array.isArray(bundle.audit?.entries) ? bundle.audit.entries : [];
    const index = entries.findIndex((/** @type {Record<string, any>} */ e) => e.entry_hash === pin.audit?.head_hash);
    if (index >= 0 && chainSeq > 0) {
      const frontDropped = chainSeq - entries.length;
      const position = frontDropped + index + 1;
      if (position !== pinnedSeq) {
        add(
          findings,
          0,
          "WITNESS_FORK_DETECTED",
          "fork",
          `the pinned audit head sits at position ${position}, not ${pinnedSeq}: the chain before it was rewritten`,
        );
      } else if (index === entries.length - 1 && chainSeq !== pinnedSeq) {
        add(findings, 0, "WITNESS_FORK_DETECTED", "fork", `the chain did not grow past the pinned head at seq ${pinnedSeq}`);
      } else {
        add(findings, 0, "PIN_AUDIT_EXTENDS", "info", `audit chain extends the pinned head at seq ${pinnedSeq} by ${chainSeq - pinnedSeq} entries`);
      }
    } else if (chainSeq === pinnedSeq) {
      add(findings, 0, "WITNESS_FORK_DETECTED", "fork", `audit head changed at the same seq ${pinnedSeq}: the chain was rewritten in place`);
    } else {
      add(
        findings,
        0,
        "PIN_AUDIT_NOT_LOCATED",
        "warn",
        `the pinned audit head was not found in this bundle's exported window (seq ${pinnedSeq} vs ${chainSeq})`,
      );
    }
  }

  const deviceChains = new Map((Array.isArray(bundle.device_chains) ? bundle.device_chains : []).map((c) => [String(c.device_id), c]));
  for (const [deviceId, pinned] of Object.entries(asObject(pin.devices) ?? {})) {
    const chain = deviceChains.get(deviceId);
    if (!chain) {
      add(findings, 0, "WITNESS_FORK_DETECTED", "fork", `device ${deviceId} was in the pin and is absent from this bundle`);
      continue;
    }
    const rows = Array.isArray(chain.rows) ? chain.rows : [];
    const expected = pinned?.head_hash;
    if (!expected) continue;
    const found = rows.some((/** @type {Record<string, any>} */ r) => r.entry_hash === expected);
    if (!found) {
      add(
        findings,
        0,
        "WITNESS_FORK_DETECTED",
        "fork",
        `device ${deviceId}: the pinned chain head is not an ancestor of this chain's rows (fork or rewrite)`,
      );
    } else {
      add(findings, 0, "PIN_DEVICE_EXTENDS", "info", `device ${deviceId}: chain contains the pinned head`);
    }
  }

  const checkpoints = Array.isArray(bundle.witness?.checkpoints) ? bundle.witness.checkpoints : [];
  const pinnedWitness = asObject(pin.witness) ?? {};
  if (pinnedWitness.head_sha256) {
    const found = checkpoints.some((/** @type {Record<string, any>} */ c) => c.checkpoint_sha256 === pinnedWitness.head_sha256);
    if (!found) {
      add(findings, 0, "WITNESS_FORK_DETECTED", "fork", "the pinned witness checkpoint is not in this bundle: checkpoints were rolled back or forked");
    } else {
      add(findings, 0, "PIN_WITNESS_EXTENDS", "info", `witness chain contains the pinned checkpoint (seq ${pinnedWitness.seq})`);
    }
  }
}

// ---------------------------------------------------------------------------
// The whole thing
// ---------------------------------------------------------------------------

/**
 * @param {Record<string, any>} bundle
 * @param {{pin?: Record<string, any>, origins?: string[]}} [options]
 */
export function verifyBundle(bundle, options = {}) {
  /** @type {Finding[]} */
  const findings = [];
  const shape = asObject(bundle);
  if (!shape || shape.kind !== "phone-diary-verification-bundle" || shape.v !== 1) {
    add(findings, 0, "BUNDLE_UNSUPPORTED", "fail", `not a phone-diary verification bundle v1 (kind=${JSON.stringify(shape?.kind)}, v=${JSON.stringify(shape?.v)})`);
    return { ok: false, exitCode: EXIT.UNSUPPORTED, findings, summary: null };
  }
  if (!asObject(shape.audit) || !Array.isArray(shape.audit?.entries)) {
    add(findings, 0, "BUNDLE_MALFORMED", "fail", "the bundle has no audit entries array");
    return { ok: false, exitCode: EXIT.UNSUPPORTED, findings, summary: null };
  }

  const audit = verifyAudit(shape, findings);
  const devices = verifyDeviceChains(shape, findings);
  const proofs = verifyProofs(shape, findings);
  const policies = verifyPolicies(shape, findings, options);
  const witness = verifyWitness(shape, findings);
  const release = verifyRelease(shape, findings);
  const merges = verifyMerges(shape, findings);
  if (options.pin) verifyPin(shape, options.pin, findings);

  const exitCode = exitCodeFor(findings);
  return {
    ok: exitCode === EXIT.OK,
    exitCode,
    findings,
    summary: {
      family_id: shape.family?.id ?? null,
      audit,
      devices: Object.fromEntries(devices),
      proofs,
      policies,
      witness,
      release,
      merges,
      pin_checked: Boolean(options.pin),
    },
  };
}

// ---------------------------------------------------------------------------
// CLI
// ---------------------------------------------------------------------------

/** @param {string} path */
function readJson(path) {
  return JSON.parse(readFileSync(path, "utf8"));
}

/** @param {Finding[]} findings @param {boolean} color */
function printReport(findings, color) {
  const mark = (/** @type {string} */ severity) => {
    const label = severity === "fail" || severity === "fork" ? "FAIL" : severity === "warn" ? "WARN" : "ok";
    if (!color) return label.padEnd(4);
    const code = severity === "fail" || severity === "fork" ? 31 : severity === "warn" ? 33 : 32;
    return `\u001b[${code}m${label}\u001b[0m`;
  };
  for (const finding of findings) {
    if (finding.severity === "info") continue;
    if (finding.severity === "warn") continue;
    console.log(`  ${mark(finding.severity)}  link ${finding.link}  ${finding.code}: ${finding.message}`);
  }
  const warnings = findings.filter((f) => f.severity === "warn");
  for (const finding of warnings) {
    console.log(`  ${mark("warn")}  link ${finding.link}  ${finding.code}: ${finding.message}`);
  }
  const info = findings.filter((f) => f.severity === "info");
  for (const finding of info) {
    console.log(`  ok    link ${finding.link}  ${finding.code}: ${finding.message}`);
  }
}

/**
 * @param {string[]} argv
 * @returns {number}
 */
export function main(argv) {
  const args = [...argv];
  const flags = new Map();
  const positional = [];
  for (let i = 0; i < args.length; i += 1) {
    if (args[i].startsWith("--")) {
      const key = args[i];
      const value = args[i + 1] && !args[i + 1].startsWith("--") ? args[++i] : "true";
      flags.set(key, value);
    } else {
      positional.push(args[i]);
    }
  }
  if (flags.has("--help") || flags.has("-h") || positional.length === 0) {
    console.log("usage: node tools/verify-family-chain.mjs <bundle.json> [--pin pin.json] [--write-pin pin.json] [--origin URL] [--json report.json]");
    return positional.length === 0 ? EXIT.UNSUPPORTED : EXIT.OK;
  }
  const bundlePath = positional[0];
  let bundle;
  let pin = null;
  try {
    bundle = readJson(bundlePath);
  } catch (error) {
    console.error(`cannot read bundle ${bundlePath}: ${error instanceof Error ? error.message : String(error)}`);
    return EXIT.UNSUPPORTED;
  }
  const pinPath = flags.get("--pin");
  if (pinPath) {
    try {
      pin = readJson(pinPath);
    } catch (error) {
      console.error(`cannot read pin ${pinPath}: ${error instanceof Error ? error.message : String(error)}`);
      return EXIT.UNSUPPORTED;
    }
  }
  const origins = flags.has("--origin") ? [flags.get("--origin")] : [];
  const result = verifyBundle(bundle, { pin: pin ?? undefined, origins });
  console.log(`Phone Diary family chain verification — ${bundlePath}`);
  if (result.summary) {
    console.log(
      `  family ${result.summary.family_id} · audit seq ${result.summary.audit.entries} · ` +
        `devices ${Object.keys(result.summary.devices).length} · witness checkpoints ${result.summary.witness.checkpoints}`,
    );
  }
  printReport(result.findings, process.stdout.isTTY === true);
  const writePin = flags.get("--write-pin");
  if (writePin && result.exitCode === EXIT.OK) {
    writeFileSync(writePin, `${JSON.stringify(buildPin(bundle), null, 2)}\n`, "utf8");
    console.log(`  pin written to ${writePin} — keep it somewhere the server cannot write`);
  }
  const jsonOut = flags.get("--json");
  if (jsonOut) {
    writeFileSync(jsonOut, `${JSON.stringify({ bundle: bundlePath, exit_code: result.exitCode, ...result }, null, 2)}\n`, "utf8");
  }
  const verdict =
    result.exitCode === EXIT.OK
      ? "VERIFIED (exit 0)"
      : result.exitCode === EXIT.FORK
        ? "WITNESS_FORK_DETECTED (exit 2)"
        : result.exitCode === EXIT.FAIL
          ? "FAILED (exit 1)"
          : "UNSUPPORTED (exit 3)";
  console.log(`verdict: ${verdict}`);
  return result.exitCode;
}

const invokedDirectly = process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href;
if (invokedDirectly) {
  process.exitCode = main(process.argv.slice(2));
}
