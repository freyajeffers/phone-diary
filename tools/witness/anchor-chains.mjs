#!/usr/bin/env node
/**
 * Hourly and event-triggered external witness anchoring (KB-W12-02E).
 *
 * For each family whose next checkpoint is due, build a zero-PII witness checkpoint from
 * the server's hashes and counts, send its digest to an independent public sink (Sigstore
 * Rekor and/or an RFC 3161 TSA), append the checkpoint JSON to the parent-owned WORM bucket
 * as `checkpoints/<family_id_sha256>/chk_<012d>.json`, then record the receipts in
 * `witness_checkpoints`.
 *
 * What leaves the host
 * --------------------
 * The public sinks and the parent's bucket receive only the checkpoint body: salted
 * household and device digests, chain hashes, and event counts. The builder copies an
 * explicit allow-list of fields, so a new input field can never be accidentally published.
 * There is no family id, device id, package name, diary text or member name in the body.
 *
 * Ordering
 * --------
 * 1. Build the body and digest it with RFC 8785 (JCS).
 * 2. Anchor the digest publicly (Rekor and/or TSA). A public failure does not stop the WORM
 *    append: the checkpoint is written with `rekor_status: "pending_retry"`, recorded, and
 *    the process exits non-zero so the monitor's pending-retry streak and the unit's failed
 *    state both show it. Audit rows are never touched by this process.
 * 3. Append to the WORM bucket. If the bucket write fails, nothing is recorded in the
 *    database: the next run retries the same sequence instead of skipping one.
 * 4. Record the checkpoint and receipts through `job_record_witness_anchor_v1`.
 *
 * Credential: `PD_WITNESS_WORKER_TOKEN` (role `pd_witness_worker`). A service-role key is
 * refused before any request is made.
 *
 * CLI:
 *   node tools/witness/anchor-chains.mjs [--due-minutes 60] [--family-id <uuid>]
 *        [--force] [--dry-run] [--print] [--inputs-file <path>]
 */

import { createHash, createPrivateKey, createPublicKey, randomBytes, sign as signBytes } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';
import { resolve } from 'node:path';

import { canonicalJson } from './jcs.mjs';
import { putObject, sha256Hex } from './worm_put.mjs';
import { witnessToken } from '../ops/witness-credential.mjs';

export const CHECKPOINT_VERSION = 2;
export const ZERO_HASH = '0'.repeat(64);
export const DEFAULT_DUE_MINUTES = 60;

const SHA256_HEX = /^[0-9a-f]{64}$/;
const FAMILY_HASH = /^[0-9a-f]{16,64}$/;

/** The only fields a checkpoint body may carry. Everything here is a digest or a count. */
const ALLOWED_HEADS = ['device_id_sha256', 'last_sync_seq', 'last_batch_sha256'];

export function sha256Jcs(value) {
  return createHash('sha256').update(canonicalJson(value), 'utf8').digest('hex');
}

export function checkpointKey(familyIdSha256, seq) {
  if (!FAMILY_HASH.test(String(familyIdSha256))) {
    throw new Error('family_id_sha256 must be lower-case hex');
  }
  if (!Number.isInteger(seq) || seq < 1) throw new Error('checkpoint_seq must be a positive integer');
  return `checkpoints/${familyIdSha256}/chk_${String(seq).padStart(12, '0')}.json`;
}

/**
 * The next checkpoint body for one family. Built from an allow-list so nothing private can
 * ride along; refused, rather than silently coerced, when a required digest is malformed.
 */
export function buildCheckpointBody(input, anchoredAt, rekorStatus = 'pending_retry') {
  if (!input || typeof input !== 'object') throw new Error('checkpoint input must be an object');
  if (!FAMILY_HASH.test(String(input.family_id_sha256))) {
    throw new Error('family_id_sha256 must be lower-case hex');
  }
  if (!Number.isInteger(input.checkpoint_seq) || input.checkpoint_seq < 1) {
    throw new Error('checkpoint_seq must be a positive integer');
  }
  for (const field of ['prev_checkpoint_sha256', 'audit_head_hash', 'device_chains_merkle_root', 'latest_policy_sha256']) {
    if (!SHA256_HEX.test(String(input[field]))) throw new Error(`${field} is not a sha256 hex digest`);
  }
  if (!Number.isInteger(input.audit_seq) || input.audit_seq < 0) {
    throw new Error('audit_seq must be a non-negative integer');
  }
  const heads = (input.device_batch_heads ?? []).map((raw) => {
    const head = {};
    for (const field of ALLOWED_HEADS) head[field] = raw[field];
    if (!FAMILY_HASH.test(String(head.device_id_sha256))) throw new Error('device_id_sha256 must be lower-case hex');
    if (!Number.isInteger(head.last_sync_seq) || head.last_sync_seq < 0) {
      throw new Error('last_sync_seq must be a non-negative integer');
    }
    if (!SHA256_HEX.test(String(head.last_batch_sha256))) throw new Error('last_batch_sha256 is not a sha256 hex digest');
    return head;
  });
  heads.sort((a, b) => (a.device_id_sha256 < b.device_id_sha256 ? -1 : 1));
  const dailyCounts = (input.daily_counts ?? []).map((entry) => ({
    day: String(entry.day),
    events: Number(entry.events),
  }));
  for (const entry of dailyCounts) {
    if (!/^\d{4}-\d{2}-\d{2}$/.test(entry.day) || !Number.isInteger(entry.events) || entry.events < 0) {
      throw new Error('daily_counts entries must be { day: YYYY-MM-DD, events: non-negative int }');
    }
  }
  const emergency = (input.emergency_stop_devices ?? []).map(String).sort();
  // R7-05: the derived vector index is regenerable, so a checkpoint reports how far behind
  // the embedder was. It is a count, never text, and defaults to 0 for older inputs.
  const unembedded = Number(input.unembedded_event_count ?? 0);
  if (!Number.isInteger(unembedded) || unembedded < 0) {
    throw new Error('unembedded_event_count must be a non-negative integer');
  }
  return {
    v: CHECKPOINT_VERSION,
    family_id_sha256: input.family_id_sha256,
    checkpoint_seq: input.checkpoint_seq,
    prev_checkpoint_sha256: input.prev_checkpoint_sha256,
    audit_seq: input.audit_seq,
    audit_head_hash: input.audit_head_hash,
    device_chains_merkle_root: input.device_chains_merkle_root,
    device_batch_heads: heads,
    latest_policy_sha256: input.latest_policy_sha256,
    unembedded_event_count: unembedded,
    rekor_status: rekorStatus,
    anchored_at: anchoredAt,
    daily_counts: dailyCounts,
    membership_set_sha256: String(input.membership_set_sha256 ?? ZERO_HASH),
    emergency_stop_devices: emergency,
  };
}

/** Whether this family should be anchored now: event-triggered at once, otherwise hourly. */
export function isDue(input, now, dueMinutes = DEFAULT_DUE_MINUTES) {
  if ((input.pending_actions ?? []).length > 0) return true;
  if (!input.last_anchored_at) return true;
  const ageMs = now.getTime() - new Date(input.last_anchored_at).getTime();
  return !Number.isFinite(ageMs) || ageMs >= dueMinutes * 60_000;
}

// --------------------------------------------------------------------------- RFC 3161

function der(tag, payload) {
  const body = Buffer.isBuffer(payload) ? payload : Buffer.from(payload);
  let length;
  if (body.length < 0x80) {
    length = Buffer.from([body.length]);
  } else {
    const octets = [];
    let n = body.length;
    while (n > 0) {
      octets.unshift(n & 0xff);
      n >>= 8;
    }
    length = Buffer.from([0x80 | octets.length, ...octets]);
  }
  return Buffer.concat([Buffer.from([tag]), length, body]);
}

const SHA256_OID = Buffer.from([0x06, 0x09, 0x60, 0x86, 0x48, 0x01, 0x65, 0x03, 0x04, 0x02, 0x01]);
const NULL_DER = Buffer.from([0x05, 0x00]);

/** A real RFC 3161 TimeStampReq (DER) for a SHA-256 digest. */
export function rfc3161Request(digestHex, nonce = randomBytes(8)) {
  if (!SHA256_HEX.test(digestHex)) throw new Error('digest must be a sha256 hex string');
  const digest = Buffer.from(digestHex, 'hex');
  const algorithm = der(0x30, Buffer.concat([SHA256_OID, NULL_DER]));
  const messageImprint = der(0x30, Buffer.concat([algorithm, der(0x04, digest)]));
  const version = der(0x02, Buffer.from([0x01]));
  const nonceBytes = Buffer.isBuffer(nonce) ? nonce : Buffer.from(nonce);
  // INTEGER is positive: prefix 0x00 when the high bit would make it negative.
  const nonceBody = nonceBytes[0] & 0x80 ? Buffer.concat([Buffer.from([0x00]), nonceBytes]) : nonceBytes;
  const nonceInteger = der(0x02, nonceBody);
  const certReq = der(0x01, Buffer.from([0xff]));
  return der(0x30, Buffer.concat([version, messageImprint, nonceInteger, certReq]));
}

// --------------------------------------------------------------------------- Rekor

function rekorMaterial(digestHex, privateKeyPem) {
  const key = createPrivateKey(privateKeyPem);
  const publicDer = createPublicKey(key).export({ type: 'spki', format: 'der' });
  const signature = signBytes(null, Buffer.from(digestHex, 'hex'), key);
  return {
    apiVersion: '0.0.1',
    kind: 'hashedrekord',
    spec: {
      data: { hash: { algorithm: 'sha256', value: digestHex } },
      signature: {
        content: signature.toString('base64'),
        publicKey: { content: publicDer.toString('base64') },
      },
    },
  };
}

export function rekorEntry(digestHex, privateKeyPem) {
  return rekorMaterial(digestHex, privateKeyPem);
}

async function anchorRekor({ digestHex, url, keyPath, fetchImpl, now }) {
  if (!url) return { ok: false, skipped: true, reason: 'PD_REKOR_URL is not set' };
  if (!keyPath) return { ok: false, skipped: true, reason: 'PD_WITNESS_SIGNING_KEY is not set' };
  const pem = readFileSync(keyPath, 'utf8');
  const entry = rekorEntry(digestHex, pem);
  const response = await fetchImpl(`${url.replace(/\/$/, '')}/api/v1/log/entries`, {
    method: 'POST',
    headers: { 'content-type': 'application/json', accept: 'application/json' },
    body: JSON.stringify(entry),
  });
  const text = await response.text();
  if (!response.ok) return { ok: false, reason: `Rekor HTTP ${response.status}: ${text.slice(0, 200)}` };
  let parsed;
  try {
    parsed = JSON.parse(text);
  } catch {
    parsed = null;
  }
  const uuid = parsed && typeof parsed === 'object' ? Object.keys(parsed)[0] ?? null : null;
  const record = uuid && parsed[uuid] ? parsed[uuid] : null;
  return {
    ok: true,
    receipt: {
      sink: 'rekor',
      url,
      submitted: entry,
      response: parsed,
      uuid,
      log_index: record?.logIndex ?? null,
      integrated_time: record?.integratedTime ?? null,
      requested_at: now.toISOString(),
    },
  };
}

// --------------------------------------------------------------------------- TSA

async function anchorTsa({ digestHex, url, fetchImpl, now }) {
  if (!url) return { ok: false, skipped: true, reason: 'PD_TSA_URL is not set' };
  const request = rfc3161Request(digestHex);
  const response = await fetchImpl(url, {
    method: 'POST',
    headers: { 'content-type': 'application/timestamp-query', accept: 'application/timestamp-reply' },
    body: request,
  });
  const reply = Buffer.from(await response.arrayBuffer());
  if (!response.ok || reply.length === 0) {
    return { ok: false, reason: `TSA HTTP ${response.status}` };
  }
  return {
    ok: true,
    receipt: {
      sink: 'rfc3161',
      url,
      request_sha256: sha256Hex(request),
      response_base64: reply.toString('base64'),
      received_at: now.toISOString(),
    },
  };
}

// --------------------------------------------------------------------------- RPC

function rpcClient({ supabaseUrl, token, fetchImpl }) {
  return async function rpc(name, body) {
    const response = await fetchImpl(`${supabaseUrl.replace(/\/$/, '')}/rest/v1/rpc/${name}`, {
      method: 'POST',
      headers: {
        'content-type': 'application/json',
        apikey: token,
        authorization: `Bearer ${token}`,
      },
      body: JSON.stringify(body),
    });
    const text = await response.text();
    if (!response.ok) throw new Error(`${name}: HTTP ${response.status} ${text.slice(0, 200)}`);
    return text.length ? JSON.parse(text) : null;
  };
}

/**
 * Anchor every due family. Returns a report; never throws for a sink failure a caller needs
 * to record (those become alerts + a non-zero `exitCode`).
 */
export async function anchorDue({
  supabaseUrl = process.env.PD_SUPABASE_URL ?? 'http://127.0.0.1:54321',
  token,
  fetchImpl = globalThis.fetch,
  dueMinutes = DEFAULT_DUE_MINUTES,
  familyId = null,
  force = false,
  dryRun = false,
  now = new Date(),
  rekorUrl = process.env.PD_REKOR_URL ?? null,
  rekorKey = process.env.PD_WITNESS_SIGNING_KEY ?? null,
  tsaUrl = process.env.PD_TSA_URL ?? null,
  wormLocalDir = process.env.PD_WORM_LOCAL_DIR ?? null,
  wormConfig = {},
  inputs = null,
  log = (line) => process.stdout.write(`${line}\n`),
  error = (line) => process.stderr.write(`${line}\n`),
}) {
  const rpc = rpcClient({ supabaseUrl, token, fetchImpl });
  const payload = inputs ?? (await rpc('job_witness_checkpoint_inputs_v1', {}));
  const families = Array.isArray(payload?.families) ? payload.families : [];
  const report = { checked_at: now.toISOString(), anchored: [], skipped: [], alerts: [], exitCode: 0 };

  for (const family of families) {
    if (familyId && family.family_id !== familyId) continue;
    if (!force && !isDue(family, now, dueMinutes)) {
      report.skipped.push({ family_id_sha256: family.family_id_sha256, reason: 'not_due' });
      continue;
    }
    const anchoredAt = now.toISOString();
    // The body includes rekor_status, so its final spelling depends on whether Rekor
    // accepted it. Anchor the "anchored" spelling first; if Rekor refuses, anchor the
    // "pending_retry" spelling with TSA instead so every receipt names the exact bytes
    // that end up in the WORM object and the database.
    let body = buildCheckpointBody(family, anchoredAt, 'anchored');
    let bodyDigest = sha256Jcs(body);

    if (dryRun) {
      report.anchored.push({ family_id_sha256: family.family_id_sha256, checkpoint_seq: family.checkpoint_seq, digest: bodyDigest, dry_run: true });
      continue;
    }

    // 1. Rekor and the TSA both sign the digest of the "anchored" spelling. If neither
    // accepts it, the stored body is rebuilt with `pending_retry` and has no public receipt,
    // so every receipt still names the exact bytes that end up in the WORM object.
    const witnesses = { worm: null, rekor: null, tsa: null };
    let rekorOk = false;
    try {
      const rekor = await anchorRekor({ digestHex: bodyDigest, url: rekorUrl, keyPath: rekorKey, fetchImpl, now });
      if (rekor.ok) {
        witnesses.rekor = rekor.receipt;
        rekorOk = true;
      } else if (!rekor.skipped) {
        report.alerts.push({ code: 'REKOR_ANCHOR_FAILED', detail: rekor.reason });
        error(JSON.stringify({ event: 'witness.anchor.alert', severity: 'AMBER', code: 'REKOR_ANCHOR_FAILED', family_id_sha256: family.family_id_sha256, detail: rekor.reason }));
      }
    } catch (failure) {
      report.alerts.push({ code: 'PUBLIC_ANCHOR_FAILED', detail: String(failure.message ?? failure) });
    }

    let tsaOk = false;
    try {
      const tsa = await anchorTsa({ digestHex: bodyDigest, url: tsaUrl, fetchImpl, now });
      if (tsa.ok) {
        witnesses.tsa = tsa.receipt;
        tsaOk = true;
      } else if (!tsa.skipped) {
        report.alerts.push({ code: 'TSA_ANCHOR_FAILED', detail: tsa.reason });
        error(JSON.stringify({ event: 'witness.anchor.alert', severity: 'AMBER', code: 'TSA_ANCHOR_FAILED', family_id_sha256: family.family_id_sha256, detail: tsa.reason }));
      }
    } catch (failure) {
      report.alerts.push({ code: 'PUBLIC_ANCHOR_FAILED', detail: String(failure.message ?? failure) });
    }

    const publicOk = rekorOk || tsaOk;
    if (!publicOk) {
      body = buildCheckpointBody(family, anchoredAt, 'pending_retry');
      bodyDigest = sha256Jcs(body);
      report.alerts.push({ code: 'NO_PUBLIC_ANCHOR', detail: 'no public anchor sink succeeded' });
    }

    // 3. WORM append of the exact canonical bytes.
    const key = checkpointKey(body.family_id_sha256, body.checkpoint_seq);
    let worm;
    try {
      worm = await putObject({
        key,
        body: Buffer.from(canonicalJson(body), 'utf8'),
        localDir: wormLocalDir,
        fetchImpl,
        now,
        ...wormConfig,
      });
      witnesses.worm = { key, sha256: bodyDigest, status: worm.status, local: Boolean(worm.local), endpoint: worm.url ?? null };
    } catch (failure) {
      report.alerts.push({ code: 'WORM_APPEND_FAILED', detail: String(failure.message ?? failure) });
      error(JSON.stringify({ event: 'witness.anchor.alert', severity: 'RED', code: 'WORM_APPEND_FAILED', family_id_sha256: body.family_id_sha256, detail: String(failure.message ?? failure) }));
      report.exitCode = 1;
      continue;
    }

    if (!publicOk) {
      report.exitCode = 1;
      error(JSON.stringify({ event: 'witness.anchor.alert', severity: 'RED', code: 'NO_PUBLIC_ANCHOR', family_id_sha256: body.family_id_sha256, detail: 'no public anchor sink succeeded' }));
    }

    // 3. Record the anchor. The WORM object exists, so a database refusal here must be
    // loud: the next run's sequence still comes from the database, so retrying reuses the
    // same object key (WORM refuses the overwrite) unless an operator resolves it.
    try {
      await rpc('job_record_witness_anchor_v1', {
        p_family: family.family_id,
        p_checkpoint_seq: body.checkpoint_seq,
        p_prev_sha256: body.prev_checkpoint_sha256,
        p_object: body,
        p_checkpoint_sha256: bodyDigest,
        p_witnesses: witnesses,
      });
    } catch (failure) {
      report.alerts.push({ code: 'WITNESS_RECORD_FAILED', detail: String(failure.message ?? failure) });
      error(JSON.stringify({ event: 'witness.anchor.alert', severity: 'RED', code: 'WITNESS_RECORD_FAILED', family_id_sha256: body.family_id_sha256, detail: String(failure.message ?? failure) }));
      report.exitCode = 1;
      continue;
    }

    report.anchored.push({
      family_id_sha256: body.family_id_sha256,
      checkpoint_seq: body.checkpoint_seq,
      checkpoint_sha256: bodyDigest,
      rekor_status: body.rekor_status,
      worm_key: key,
    });
    log(JSON.stringify({ event: 'witness.anchored', family_id_sha256: body.family_id_sha256, checkpoint_seq: body.checkpoint_seq, rekor_status: body.rekor_status }));
  }

  if (report.alerts.length > 0) report.exitCode = 1;
  return report;
}

function parseArgs(argv) {
  const args = { dueMinutes: DEFAULT_DUE_MINUTES, force: false, dryRun: false, print: false, familyId: null, inputsFile: null };
  for (let index = 0; index < argv.length; index += 1) {
    const item = argv[index];
    if (item === '--due-minutes') args.dueMinutes = Number(argv[++index]);
    else if (item === '--family-id') args.familyId = argv[++index];
    else if (item === '--force') args.force = true;
    else if (item === '--dry-run') args.dryRun = true;
    else if (item === '--print') args.print = true;
    else if (item === '--inputs-file') args.inputsFile = argv[++index];
    else throw new Error(`unknown argument ${item}`);
  }
  if (!Number.isFinite(args.dueMinutes) || args.dueMinutes < 1) throw new Error('--due-minutes must be positive');
  return args;
}

async function main(argv) {
  const args = parseArgs(argv);
  const token = args.dryRun ? null : witnessToken();
  const inputs = args.inputsFile ? JSON.parse(readFileSync(args.inputsFile, 'utf8')) : null;
  const report = await anchorDue({
    token,
    dueMinutes: args.dueMinutes,
    familyId: args.familyId,
    force: args.force,
    dryRun: args.dryRun,
    inputs,
  });
  if (args.print || args.dryRun) {
    process.stdout.write(`${JSON.stringify(report, null, 2)}\n`);
  }
  return report.exitCode;
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  main(process.argv.slice(2))
    .then((code) => process.exit(code))
    .catch((failure) => {
      process.stderr.write(`${JSON.stringify({ event: 'witness.anchor.alert', severity: 'RED', code: 'ANCHOR_CANNOT_RUN', detail: String(failure.message ?? failure) })}\n`);
      process.exit(2);
    });
}
