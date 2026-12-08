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

import { createCipheriv, createDecipheriv, pbkdf2Sync, randomBytes } from "node:crypto";

export const SNEAKERNET_MAGIC = Buffer.from("PDSN", "ascii");
export const SNEAKERNET_VERSION = 1;
export const SNEAKERNET_MODE_PASSPHRASE = 1;
export const SNEAKERNET_ITERATIONS = 200_000;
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
 * @returns {Buffer}
 */
export function sealBundle({ plaintext, passphrase, salt, iv, iterations = SNEAKERNET_ITERATIONS }) {
  if (typeof passphrase !== "string" || passphrase.length < MIN_PASSPHRASE_LENGTH) {
    throw new Error(`a bundle passphrase must be at least ${MIN_PASSPHRASE_LENGTH} characters`);
  }
  const saltBytes = salt ?? randomBytes(SALT_BYTES);
  const ivBytes = iv ?? randomBytes(IV_BYTES);
  if (saltBytes.length !== SALT_BYTES) throw new Error(`salt must be ${SALT_BYTES} bytes`);
  if (ivBytes.length !== IV_BYTES) throw new Error(`iv must be ${IV_BYTES} bytes`);

  const header = headerBytes(iterations, saltBytes, ivBytes);
  const cipher = createCipheriv("aes-256-gcm", deriveKey(passphrase, saltBytes, iterations), ivBytes, {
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
 * @returns {Buffer}
 */
export function openBundle({ container, passphrase }) {
  const header = inspectBundle(container);
  const cipher = createDecipheriv(
    "aes-256-gcm",
    deriveKey(passphrase, header.salt, header.iterations),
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

/** @param {string} passphrase @param {Buffer} salt @param {number} iterations */
function deriveKey(passphrase, salt, iterations) {
  return pbkdf2Sync(Buffer.from(passphrase, "utf8"), salt, iterations, 32, "sha256");
}

/**
 * The document inside a container.
 *
 * Two directions, one shape: `events` is the phone's unsent queue carried to a machine
 * with a connection, `policy` is the family's signed policy carried to a phone without
 * one. Both name the family and the device so the receiving side can refuse a bundle that
 * is not about the device in front of it.
 *
 * @param {{ policy: object, familyId: string, deviceId: string, createdAt: string }} options
 */
export function policyBundleBody({ policy, familyId, deviceId, createdAt }) {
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
