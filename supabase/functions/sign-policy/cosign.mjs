// @ts-check
// The 2-of-2 half of `sign-policy`: verify the *other parent's* signature before the
// server's own key touches anything.
//
// Why here and not in Postgres: PostgreSQL has no Ed25519 and no ECDSA-P256 verifier, and
// this repository has said so since 20261201130000. WebCrypto exists in Deno and in Node,
// so a small module over `crypto.subtle` is the one implementation both the function and
// its tests can run. The database's job is the binding (see
// `20261211083000_w12_02b_parent_keys_cosign.sql`); this file's job is the mathematics.
//
// Two schemes, and they are not interchangeable:
//
//   * `webauthn_es256` — a hardware credential asserted by `navigator.credentials.get()`.
//     The signed message is `authenticatorData || sha256(clientDataJSON)`, the challenge
//     inside `clientDataJSON` is the base64url of `sha256(canonical)`, and the assertion
//     has to come from *our* relying party with the user verified (a fingerprint, a face,
//     a PIN) — not merely "present".
//   * `ed25519` — the printable recovery key, signing the canonical bytes directly. No
//     challenge envelope, because there is no browser: `tools/signing/cosign-offline.mjs`
//     signs the exact text and a parent types the result into a form.
//
// Both are checked against the key the *database* says is active for this household, never
// against a key the request supplied. That is the difference between "a parent signed this"
// and "somebody signed this with a key that says it is a parent's".

const SCHEMES = Object.freeze(["webauthn_es256", "ed25519"]);

/** @typedef {{parent_key_id: string, scheme: string, signature_b64: string,
 *             authenticator_data_b64url?: string|null,
 *             client_data_json_b64url?: string|null,
 *             challenge_b64url?: string|null}} ParentCosignature */

/** @typedef {{parent_key_id: string, scheme: string, public_key_pem: string,
 *             rp_id?: string|null, credential_id_b64url?: string|null}} ParentKey */

/** @param {unknown} value @returns {value is Record<string, any>} */
function isObject(value) {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

/**
 * base64url → bytes. Accepts standard base64 too, because a copy out of a terminal is
 * sometimes `+/` and being strict about the alphabet only ever refuses a correct signature.
 *
 * @param {unknown} value
 * @returns {Uint8Array | null}
 */
export function b64UrlToBytes(value) {
  if (typeof value !== "string" || value.length === 0) return null;
  const normal = value.replace(/-/g, "+").replace(/_/g, "/").replace(/\s+/g, "");
  if (!/^[A-Za-z0-9+/]+=*$/.test(normal)) return null;
  const padded = normal + "=".repeat((4 - (normal.length % 4)) % 4);
  try {
    const binary = atob(padded);
    const bytes = new Uint8Array(binary.length);
    for (let index = 0; index < binary.length; index += 1) bytes[index] = binary.charCodeAt(index);
    return bytes;
  } catch {
    return null;
  }
}

/**
 * @param {Uint8Array | ArrayBuffer} bytes
 * @returns {string}
 */
export function bytesToB64Url(bytes) {
  const view = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  let binary = "";
  for (let index = 0; index < view.length; index += 1) binary += String.fromCharCode(view[index]);
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

/**
 * A PEM `PUBLIC KEY` block as DER. Only SubjectPublicKeyInfo, which is what both a browser
 * export and `cosign-offline keygen` produce — anything else is refused rather than
 * guessed at.
 *
 * @param {unknown} pem
 * @returns {Uint8Array | null}
 */
export function pemToDer(pem) {
  if (typeof pem !== "string") return null;
  const match = pem.match(
    /-----BEGIN PUBLIC KEY-----([\s\S]*?)-----END PUBLIC KEY-----/,
  );
  if (!match) return null;
  const body = match[1].replace(/\s+/g, "");
  if (body === "" || !/^[A-Za-z0-9+/]+=*$/.test(body)) return null;
  return b64UrlToBytes(body.replace(/\+/g, "-").replace(/\//g, "_"));
}

/**
 * A WebAuthn signature as the 64-byte `r || s` pair WebCrypto verifies.
 *
 * WebAuthn carries the signature DER-encoded (RFC 3279 `SEQUENCE { INTEGER r, INTEGER s }`),
 * while the WebCrypto ECDSA `verify` takes IEEE P1363 `r||s`. Both runtimes this function
 * executes in follow the spec, so the conversion has to happen here — and it is not
 * decorative: handing DER to `verify` fails closed, which would read as "the parent's
 * signature is wrong" for every correct parent.
 *
 * A 64-byte input is taken as already-raw (DER for a P-256 signature is never 64 bytes, so
 * the two cannot be confused).
 *
 * @param {Uint8Array} signature
 * @returns {Uint8Array | null}
 */
export function ecdsaSignatureToRaw(signature) {
  if (signature.length === 64) return signature;
  if (signature.length < 8 || signature[0] !== 0x30) return null;

  let offset = 2;
  // A long-form length (0x81/0x82) is what a P-256 signature uses when both integers are
  // large; short form appears when they are not.
  if ((signature[1] & 0x80) !== 0) {
    const count = signature[1] & 0x7f;
    if (count === 0 || count > 2) return null;
    let length = 0;
    for (let index = 0; index < count; index += 1) length = (length << 8) | signature[2 + index];
    offset = 2 + count;
    if (offset + length !== signature.length) return null;
  } else if (2 + signature[1] !== signature.length) {
    return null;
  }

  /** @param {number} start @returns {{value: Uint8Array, next: number} | null} */
  const readInteger = (start) => {
    if (start + 2 > signature.length || signature[start] !== 0x02) return null;
    const length = signature[start + 1];
    const from = start + 2;
    const to = from + length;
    if (length === 0 || to > signature.length) return null;
    let begin = from;
    while (begin < to - 1 && signature[begin] === 0x00) begin += 1;
    const value = signature.slice(begin, to);
    if (value.length > 32) return null;
    return { value, next: to };
  };

  const r = readInteger(offset);
  if (!r) return null;
  const s = readInteger(r.next);
  if (!s) return null;
  if (s.next !== signature.length) return null;

  const raw = new Uint8Array(64);
  raw.set(r.value, 32 - r.value.length);
  raw.set(s.value, 64 - s.value.length);
  return raw;
}

/**
 * @param {string} text
 * @returns {Promise<Uint8Array>}
 */
async function sha256(text) {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  return new Uint8Array(digest);
}

/**
 * @param {Uint8Array} bytes
 * @returns {Promise<Uint8Array>}
 */
async function sha256Bytes(bytes) {
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return new Uint8Array(digest);
}

/**
 * The challenge a WebAuthn assertion has to echo: `base64url(sha256(canonical))`.
 *
 * Exported because the tests, the portal and the offline tool all need to agree with it,
 * and an agreement that is not written down once is an agreement that drifts.
 *
 * @param {string} canonical
 * @returns {Promise<string>}
 */
export async function parentChallenge(canonical) {
  return bytesToB64Url(await sha256(canonical));
}

/**
 * Shape check, before any crypto: what is missing is reported as missing rather than as a
 * signature that failed.
 *
 * @param {unknown} value
 * @returns {{ok: true, value: ParentCosignature} | {ok: false, error: string}}
 */
export function parseParentCosignature(value) {
  if (!isObject(value)) return { ok: false, error: "cosignature_missing" };
  const keyId = value.parent_key_id;
  const scheme = value.scheme;
  const signature = value.signature_b64;

  if (typeof keyId !== "string" || keyId.length < 8 || keyId.length > 128) {
    return { ok: false, error: "cosignature_malformed" };
  }
  if (typeof scheme !== "string" || !SCHEMES.includes(scheme)) {
    return { ok: false, error: "cosignature_scheme" };
  }
  if (typeof signature !== "string" || signature.length < 16 || signature.length > 4096) {
    return { ok: false, error: "cosignature_malformed" };
  }
  if (scheme === "webauthn_es256") {
    if (typeof value.authenticator_data_b64url !== "string"
      || typeof value.client_data_json_b64url !== "string") {
      return { ok: false, error: "cosignature_malformed" };
    }
  }

  return {
    ok: true,
    value: {
      parent_key_id: keyId,
      scheme,
      signature_b64: signature,
      authenticator_data_b64url: value.authenticator_data_b64url ?? null,
      client_data_json_b64url: value.client_data_json_b64url ?? null,
      challenge_b64url: typeof value.challenge_b64url === "string" ? value.challenge_b64url : null,
    },
  };
}

/**
 * Verify a WebAuthn assertion.
 *
 * Every rule below is a way an assertion can be *about the wrong thing* while verifying
 * perfectly: another ceremony's challenge, another site's origin, another relying party,
 * a user who was present but not verified (a tap on a security key proves possession, not
 * a person). They are checked before the signature, so the failure names the reason.
 *
 * @param {ParentCosignature} cosignature
 * @param {ParentKey} key
 * @param {{canonical: string, allowedOrigins: string[], expectedRpId?: string,
 *          nowMs?: number}} context
 * @returns {Promise<{ok: true, challenge: string} | {ok: false, error: string}>}
 */
async function verifyWebAuthn(cosignature, key, context) {
  const clientData = b64UrlToBytes(cosignature.client_data_json_b64url);
  const authData = b64UrlToBytes(cosignature.authenticator_data_b64url);
  const signature = b64UrlToBytes(cosignature.signature_b64);
  if (!clientData || !authData || !signature) return { ok: false, error: "cosignature_malformed" };

  /** @type {any} */
  let data;
  try {
    data = JSON.parse(new TextDecoder().decode(clientData));
  } catch {
    return { ok: false, error: "cosignature_malformed" };
  }
  if (!isObject(data)) return { ok: false, error: "cosignature_malformed" };

  // A registration ceremony's `webauthn.create` is not an assertion. Without this the
  // attestation a parent produced when enrolling could be replayed as a signature.
  if (data.type !== "webauthn.get") return { ok: false, error: "cosignature_type" };

  const expected = await parentChallenge(context.canonical);
  if (typeof data.challenge !== "string" || data.challenge !== expected) {
    return { ok: false, error: "cosignature_challenge_mismatch" };
  }

  const allowed = (context.allowedOrigins ?? []).filter((origin) => typeof origin === "string" && origin !== "");
  if (allowed.length === 0) return { ok: false, error: "cosignature_origin_unconfigured" };
  if (typeof data.origin !== "string" || !allowed.includes(data.origin)) {
    return { ok: false, error: "cosignature_origin" };
  }

  if (authData.length < 37) return { ok: false, error: "cosignature_malformed" };

  const expectedRpId = context.expectedRpId || key.rp_id || "";
  if (!expectedRpId) return { ok: false, error: "cosignature_rp_id" };
  const rpIdHash = await sha256(expectedRpId);
  for (let index = 0; index < 32; index += 1) {
    if (authData[index] !== rpIdHash[index]) return { ok: false, error: "cosignature_rp_id" };
  }

  // UP (0x01) says a human was there; UV (0x04) says the authenticator verified that human.
  // 2-of-2 custody is about people, so both are required: a security key that only asks for
  // a touch would let whoever holds it act as the parent.
  const flags = authData[32];
  if ((flags & 0x01) === 0) return { ok: false, error: "cosignature_user_presence" };
  if ((flags & 0x04) === 0) return { ok: false, error: "cosignature_user_verification" };

  const der = pemToDer(key.public_key_pem);
  if (!der) return { ok: false, error: "cosignature_key_unusable" };

  // DER (what WebAuthn sends) to the `r || s` pair WebCrypto verifies.
  const raw = ecdsaSignatureToRaw(signature);
  if (!raw) return { ok: false, error: "cosignature_malformed" };

  // `authenticatorData || sha256(clientDataJSON)` — the message WebAuthn signs.
  const signed = new Uint8Array(authData.length + 32);
  signed.set(authData, 0);
  signed.set(await sha256(new TextDecoder().decode(clientData)), authData.length);

  let cryptoKey;
  try {
    cryptoKey = await crypto.subtle.importKey(
      "spki",
      der,
      { name: "ECDSA", namedCurve: "P-256" },
      false,
      ["verify"],
    );
  } catch {
    return { ok: false, error: "cosignature_key_unusable" };
  }

  // No Low-S normalisation here: that rule (R9-CR-07) is about ECDSA on the wire, and a
  // WebAuthn assertion is the authenticator's own output.
  let valid = false;
  try {
    valid = await crypto.subtle.verify({ name: "ECDSA", hash: "SHA-256" }, cryptoKey, raw, signed);
  } catch {
    return { ok: false, error: "cosignature_invalid" };
  }
  if (!valid) return { ok: false, error: "cosignature_invalid" };

  return { ok: true, challenge: expected };
}

/**
 * Verify an offline Ed25519 signature over the canonical bytes.
 *
 * @param {ParentCosignature} cosignature
 * @param {ParentKey} key
 * @param {{canonical: string}} context
 * @returns {Promise<{ok: true, challenge: string} | {ok: false, error: string}>}
 */
async function verifyEd25519(cosignature, key, context) {
  const bytes = b64UrlToBytes(cosignature.signature_b64);
  // Ed25519 signatures are exactly 64 bytes and have one unique encoding, so a length check
  // is a real check and not a hint.
  if (!bytes || bytes.length !== 64) return { ok: false, error: "cosignature_malformed" };

  const der = pemToDer(key.public_key_pem);
  if (!der) return { ok: false, error: "cosignature_key_unusable" };

  let cryptoKey;
  try {
    cryptoKey = await crypto.subtle.importKey("spki", der, { name: "Ed25519" }, false, ["verify"]);
  } catch {
    return { ok: false, error: "cosignature_key_unusable" };
  }

  let valid = false;
  try {
    valid = await crypto.subtle.verify(
      "Ed25519",
      cryptoKey,
      bytes,
      new TextEncoder().encode(context.canonical),
    );
  } catch {
    return { ok: false, error: "cosignature_invalid" };
  }
  if (!valid) return { ok: false, error: "cosignature_invalid" };

  return { ok: true, challenge: await parentChallenge(context.canonical) };
}

/**
 * The whole check, in the order that makes the failures legible.
 *
 * @param {{
 *   cosignature: unknown,
 *   key: ParentKey | null,
 *   canonical: string,
 *   allowedOrigins?: string[],
 *   expectedRpId?: string,
 * }} input
 * @returns {Promise<{ok: true, cosignature: ParentCosignature, challenge: string}
 *                   | {ok: false, error: string}>}
 */
export async function verifyParentCosignature({
  cosignature,
  key,
  canonical,
  allowedOrigins = [],
  expectedRpId = "",
}) {
  const parsed = parseParentCosignature(cosignature);
  if (!parsed.ok) return parsed;

  // The key comes from the database, and it has to be the key the signature names. A
  // request that names one key and signs with another is not a mistake anyone makes.
  if (!key || typeof key.public_key_pem !== "string" || key.public_key_pem.length === 0) {
    return { ok: false, error: "cosignature_key_unknown" };
  }
  if (key.parent_key_id !== parsed.value.parent_key_id) {
    return { ok: false, error: "cosignature_key_mismatch" };
  }
  if (key.scheme !== parsed.value.scheme) {
    return { ok: false, error: "cosignature_scheme" };
  }
  if (typeof canonical !== "string" || canonical.length === 0) {
    return { ok: false, error: "canonical_form_unavailable" };
  }

  const outcome = parsed.value.scheme === "webauthn_es256"
    ? await verifyWebAuthn(parsed.value, key, { canonical, allowedOrigins, expectedRpId })
    : await verifyEd25519(parsed.value, key, { canonical });

  if (!outcome.ok) return outcome;
  return { ok: true, cosignature: parsed.value, challenge: outcome.challenge };
}

/** The object `rpc_publish_policy_v3` / the command payload stores.
 *
 * @param {ParentCosignature} cosignature
 * @param {string} challenge
 */
export function cosignatureForStorage(cosignature, challenge) {
  return {
    parent_key_id: cosignature.parent_key_id,
    scheme: cosignature.scheme,
    signature_b64: cosignature.signature_b64,
    authenticator_data_b64url: cosignature.authenticator_data_b64url ?? null,
    client_data_json_b64url: cosignature.client_data_json_b64url ?? null,
    challenge_b64url: challenge,
  };
}
