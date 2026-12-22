/**
 * The sneakernet container, from the portal's side.
 *
 * A bundle is the one artefact in this product that leaves both parties who own the data:
 * it is written to a USB stick, a chat attachment, a printer's inbox. So the file itself
 * is the trust boundary — encrypted under a passphrase a parent types on both ends, and
 * authenticated, so a modified file fails to open instead of opening differently.
 *
 * The wire format is fixed and shared with the Android app:
 *
 *     "PDSN" | version(1) | mode(1) | iterations(4 BE) | salt(16) | iv(12) |
 *     AES-256-GCM ciphertext+tag
 *
 * The header is the AEAD's associated data, so the iteration count and salt a file
 * declares are the ones it was encrypted with. `android/.../SneakernetFormat.kt` is the
 * other half of this file; `sneakernet-parity-vectors.json` pins the bytes both must
 * produce for the same inputs, and both test suites read it.
 */

import { createCipheriv, createDecipheriv, pbkdf2, randomBytes } from "node:crypto";
import { promisify } from "node:util";

export const SNEAKERNET_MAGIC = Buffer.from("PDSN", "ascii");
export const SNEAKERNET_VERSION = 1;
export const SNEAKERNET_MODE_PASSPHRASE = 1;
/**
 * How much work a passphrase costs.
 *
 * The iteration count is *in the file*, and the header it sits in is the AEAD's associated
 * data, so a bundle states its own cost and cannot be opened by a reader that disagrees.
 * That is what makes the count both a knob and an attack surface: a file declaring four
 * billion iterations would keep a worker inside PBKDF2 for hours, and a file declaring one
 * would be guessed in milliseconds. So the value a file *claims* is checked against this
 * range before any key is derived, and the value this side *writes* is clamped into it.
 *
 * The floor is the point below which the cost stops being a cost; the ceiling is the most
 * work this portal will do on behalf of a file somebody else wrote. 600,000 is roughly
 * double the old default at a cost of about a third of a second on the reference phone,
 * which is invisible beside the manual copy the bundle exists for.
 */
export const SNEAKERNET_ITERATIONS = 600_000;
export const MIN_ITERATIONS = 200_000;
export const MAX_ITERATIONS = 2_000_000;
export const SALT_BYTES = 16;
export const IV_BYTES = 12;
export const HEADER_BYTES = 4 + 2 + 4 + SALT_BYTES + IV_BYTES;
export const MAX_BYTES = 4 * 1024 * 1024;
export const MIN_PASSPHRASE_LENGTH = 12;
export const BUNDLE_FORMAT = "phone-diary-sneakernet";
export const BUNDLE_VERSION = 1;
export const KIND_POLICY = "policy";
export const KIND_EVENTS = "events";

/** A file that is not a bundle this app wrote, or one whose header is damaged. */
export class NotBundleError extends Error {}

/** The file is a bundle, but not one this passphrase opens. */
export class WrongPassphraseError extends Error {}

/**
 * Writes `plaintext` into a container.
 *
 * `salt` and `iv` are injectable only so the parity fixture can pin exact bytes; every
 * production caller leaves them random.
 *
 * @param {{ plaintext: Buffer|string, passphrase: string, salt?: Buffer, iv?: Buffer, iterations?: number }} options
 * @returns {Promise<Buffer>}
 */
export async function sealBundle({ plaintext, passphrase, salt, iv, iterations = SNEAKERNET_ITERATIONS }) {
  if (typeof passphrase !== "string" || passphrase.length < MIN_PASSPHRASE_LENGTH) {
    throw new Error(`a bundle passphrase must be at least ${MIN_PASSPHRASE_LENGTH} characters`);
  }
  const saltBytes = salt ?? randomBytes(SALT_BYTES);
  const ivBytes = iv ?? randomBytes(IV_BYTES);
  if (saltBytes.length !== SALT_BYTES) throw new Error(`salt must be ${SALT_BYTES} bytes`);
  if (ivBytes.length !== IV_BYTES) throw new Error(`iv must be ${IV_BYTES} bytes`);

  // Clamped, not refused: a caller asking for 1,000 iterations wants a bundle, and the
  // header records what was actually used, so the file stays self-describing.
  const cost = clampWrittenIterations(iterations);
  const header = headerBytes(cost, saltBytes, ivBytes);
  const cipher = createCipheriv("aes-256-gcm", await deriveKey(passphrase, saltBytes, cost), ivBytes, {
    authTagLength: 16,
  });
  cipher.setAAD(header);
  const body = Buffer.isBuffer(plaintext) ? plaintext : Buffer.from(plaintext, "utf8");
  return Buffer.concat([header, cipher.update(body), cipher.final(), cipher.getAuthTag()]);
}

/**
 * Opens a container.
 *
 * @param {{ container: Buffer, passphrase: string }} options
 * @returns {Promise<Buffer>}
 */
export async function openBundle({ container, passphrase }) {
  const header = inspectBundle(container);
  const cipher = createDecipheriv(
    "aes-256-gcm",
    await deriveKey(passphrase, header.salt, header.iterations),
    header.iv,
    { authTagLength: 16 },
  );
  cipher.setAAD(headerBytes(header.iterations, header.salt, header.iv));
  const sealed = container.subarray(HEADER_BYTES);
  const tag = sealed.subarray(sealed.length - 16);
  const body = sealed.subarray(0, sealed.length - 16);
  cipher.setAuthTag(tag);
  try {
    return Buffer.concat([cipher.update(body), cipher.final()]);
  } catch {
    // A wrong passphrase and a tampered file are the same failure by design: the tag is
    // the only thing that can tell, and both must read as "this file will not open".
    throw new WrongPassphraseError("That passphrase does not open this bundle.");
  }
}

/** Reads the header only, so a wrong file costs nothing to reject. */
export function inspectBundle(container) {
  if (!Buffer.isBuffer(container) || container.length <= HEADER_BYTES) {
    throw new NotBundleError("That file is not a Phone Diary bundle.");
  }
  if (!container.subarray(0, 4).equals(SNEAKERNET_MAGIC)) {
    throw new NotBundleError("That file is not a Phone Diary bundle.");
  }
  const version = container[4];
  if (version !== SNEAKERNET_VERSION) {
    throw new NotBundleError("That bundle was written by a newer version of the app.");
  }
  const mode = container[5];
  if (mode !== SNEAKERNET_MODE_PASSPHRASE) {
    throw new NotBundleError("That bundle uses a kind of key this app cannot open.");
  }
  const iterations = container.readUInt32BE(6);
  if (iterations < 1) throw new NotBundleError("That bundle declares no key derivation.");
  if (iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS) {
    // Refused, not clamped: clamping would derive a different key and report "wrong
    // passphrase" for a file whose real problem is the work it is asking for.
    throw new NotBundleError(
      "That bundle declares a key-derivation cost this portal will not pay.",
    );
  }
  return {
    version,
    mode,
    iterations,
    salt: container.subarray(10, 10 + SALT_BYTES),
    iv: container.subarray(10 + SALT_BYTES, HEADER_BYTES),
  };
}

/** The exact header both sides authenticate. */
export function headerBytes(iterations, salt, iv) {
  const header = Buffer.alloc(HEADER_BYTES);
  SNEAKERNET_MAGIC.copy(header, 0);
  header[4] = SNEAKERNET_VERSION;
  header[5] = SNEAKERNET_MODE_PASSPHRASE;
  header.writeUInt32BE(iterations >>> 0, 6);
  salt.copy(header, 10);
  iv.copy(header, 10 + SALT_BYTES);
  return header;
}

const pbkdf2Async = promisify(pbkdf2);

/**
 * The key a passphrase and a salt derive, computed off the event loop.
 *
 * `pbkdf2Sync` blocked the loop for the whole derivation: with 600,000 iterations that is
 * a third of a second during which this process answers no request at all — every other
 * parent's page wait, and the health check the watchdog reads times out. The async form
 * runs in the thread pool, so one upload costs one thread and not the whole portal.
 *
 * @param {string} passphrase @param {Buffer} salt @param {number} iterations
 * @returns {Promise<Buffer>}
 */
async function deriveKey(passphrase, salt, iterations) {
  return pbkdf2Async(Buffer.from(passphrase, "utf8"), salt, iterations, 32, "sha256");
}

/**
 * The document inside a container.
 *
 * Two directions, one shape: `events` is the phone's unsent queue carried to a machine
 * with a connection, `policy` is the family's signed policy carried to a phone without
 * one. Both name the family and the device so the receiving side can refuse a bundle that
 * is not about the device in front of it.
 *
 * A policy names the shape of its own signature too: `envelope_version` and, for v2,
 * `signed_payload` -- the exact tagged bytes the signature covers. The phone verifies the
 * same way it does over HTTPS, and a v2 signature over the envelope cannot be checked
 * against the body alone.
 *
 * @param {{ policy: object, familyId: string, deviceId: string, createdAt: string, envelopeVersion?: number, signedPayload?: string|null }} options
 */
export function policyBundleBody({
  policy,
  familyId,
  deviceId,
  createdAt,
  envelopeVersion = 1,
  signedPayload = null,
}) {
  const envelope = Number(envelopeVersion) === 2 ? 2 : 1;
  return JSON.stringify({
    format: BUNDLE_FORMAT,
    version: BUNDLE_VERSION,
    kind: KIND_POLICY,
    created_at: createdAt,
    family_id: familyId,
    device_id: deviceId,
    policy: {
      revision: policy.revision,
      canonical: policy.canonical,
      sha256: policy.sha256,
      key_id: policy.key_id,
      signing_key: policy.signing_key,
      signature: policy.signature,
      // Only written when it is a v2 envelope: a v1 bundle stays the six-field document
      // older phones read, and the phone's default is v1.
      ...(envelope === 2 ? { envelope_version: 2, signed_payload: signedPayload } : {}),
    },
  });
}

/** A file that decodes as JSON but is not a bundle this app can act on. */
export function readBundle(text) {
  let body;
  try {
    body = JSON.parse(typeof text === "string" ? text : text.toString("utf8"));
  } catch {
    throw new NotBundleError("That file is not a Phone Diary bundle.");
  }
  if (!body || body.format !== BUNDLE_FORMAT) {
    throw new NotBundleError("That file is not a Phone Diary bundle.");
  }
  if (Number(body.version) > BUNDLE_VERSION) {
    throw new NotBundleError("That bundle was written by a newer version of the app.");
  }
  if (body.kind === KIND_POLICY) {
    if (!body.policy || typeof body.policy !== "object") {
      throw new NotBundleError("That policy bundle carries no policy.");
    }
  } else if (body.kind === KIND_EVENTS) {
    if (!Array.isArray(body.events) || body.events.length === 0) {
      throw new NotBundleError("That bundle carries no events.");
    }
    if (body.events.length > 500) {
      throw new NotBundleError("That bundle carries more events than the server accepts at once.");
    }
  } else {
    throw new NotBundleError("That bundle is of a kind this app does not know.");
  }
  return body;
}

/**
 * The events in a bundle, shaped for `rpc_import_sneakernet_events_v1`.
 *
 * Only the columns the ingest function accepts are copied: a bundle is a file, and a file
 * can carry anything. Anything else in a row is dropped here rather than trusted
 * downstream.
 *
 * @param {any[]} events
 */
export function importableEvents(events) {
  return (events ?? []).map((event) => ({
    event_id: event.event_id,
    event_type: event.event_type,
    schema_version: event.schema_version ?? 1,
    observed_at: event.observed_at,
    recorded_at: event.recorded_at ?? null,
    timezone: event.timezone ?? null,
    status: event.status ?? "observed",
    source: event.source ?? "sneakernet",
    consent_category: event.consent_category ?? null,
    consent_version: event.consent_version ?? null,
    policy_revision: event.policy_revision ?? null,
    payload: event.payload ?? {},
  }));
}

/**
 * The iteration count this side writes, held inside the range it will accept back.
 * @param {number} value
 * @returns {number}
 */
function clampWrittenIterations(value) {
  const n = Math.trunc(Number(value));
  if (!Number.isFinite(n)) return SNEAKERNET_ITERATIONS;
  return Math.min(Math.max(n, MIN_ITERATIONS), MAX_ITERATIONS);
}
