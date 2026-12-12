// @ts-check
/**
 * Turning a WebAuthn registration into a parent key.
 *
 * The browser will not hand a page the public key of a credential it just created: the key
 * lives inside the attestation object, CBOR-encoded, in the authenticator data. So this
 * module does the one thing that has to happen in the portal for a hardware key to become a
 * `family_parent_keys` row: decode the attestation, pull the credential id and the COSE
 * public key out of it, and re-export that key as SubjectPublicKeyInfo PEM.
 *
 * Two deliberate limits:
 *
 *   * Only ES256 (`alg: -7`) is accepted. Android prompt says "hardware WebAuthn/Ed25519";
 *     the WebAuthn half is ECDSA P-256 because that is what every platform authenticator
 *     makes, and the Ed25519 half is the offline recovery card, which a person generates
 *     with `tools/signing/cosign-offline.mjs`. Accepting RSA here would add a third
 *     verifier for no household's benefit.
 *   * The attestation statement is **not** verified. This portal is not an attestation
 *     authority, the credential is only ever used to co-sign inside this household, and
 *     `sign-policy` verifies the assertion mathematically against this key every time. What
 *     would a verified attestation chain add? A claim about the authenticator's make, which
 *     changes no rule here. Saying so is better than pretending the check exists.
 */

/**
 * A minimal CBOR reader: enough for a WebAuthn attestation object (maps, byte strings,
 * integers, text, arrays) and nothing more. Refuses anything it does not understand rather
 * than guessing, because a guess here becomes a public key.
 */
class Cbor {
  /**
   * @param {Uint8Array} bytes
   */
  constructor(bytes) {
    this.bytes = bytes;
    this.offset = 0;
  }

  /** @param {number} count */
  need(count) {
    if (this.offset + count > this.bytes.length) throw new Error("cbor_truncated");
  }

  /** @returns {any} */
  read() {
    this.need(1);
    const initial = this.bytes[this.offset];
    this.offset += 1;
    const major = initial >> 5;
    const additional = initial & 0x1f;

    /** @returns {number} */
    const length = () => {
      if (additional < 24) return additional;
      if (additional === 24) {
        this.need(1);
        const value = this.bytes[this.offset];
        this.offset += 1;
        return value;
      }
      if (additional === 25) {
        this.need(2);
        const value = (this.bytes[this.offset] << 8) | this.bytes[this.offset + 1];
        this.offset += 2;
        return value;
      }
      if (additional === 26) {
        this.need(4);
        const value = ((this.bytes[this.offset] << 24) >>> 0)
          | (this.bytes[this.offset + 1] << 16)
          | (this.bytes[this.offset + 2] << 8)
          | this.bytes[this.offset + 3];
        this.offset += 4;
        return value;
      }
      throw new Error("cbor_unsupported_length");
    };

    switch (major) {
      case 0:
        return length();
      case 1:
        return -1 - length();
      case 2: {
        const size = length();
        this.need(size);
        const value = this.bytes.subarray(this.offset, this.offset + size);
        this.offset += size;
        return value;
      }
      case 3: {
        const size = length();
        this.need(size);
        const value = new TextDecoder().decode(this.bytes.subarray(this.offset, this.offset + size));
        this.offset += size;
        return value;
      }
      case 4: {
        const size = length();
        const items = [];
        for (let index = 0; index < size; index += 1) items.push(this.read());
        return items;
      }
      case 5: {
        const size = length();
        /** @type {Map<unknown, unknown>} */
        const map = new Map();
        for (let index = 0; index < size; index += 1) {
          const key = this.read();
          map.set(key, this.read());
        }
        return map;
      }
      case 6: {
        length();
        return this.read();
      }
      case 7:
        if (additional === 20) return false;
        if (additional === 21) return true;
        if (additional === 22) return null;
        throw new Error("cbor_unsupported_simple");
      default:
        throw new Error("cbor_unsupported_major");
    }
  }
}

/** @param {Uint8Array | null | undefined} bytes */
function toBase64Url(bytes) {
  if (!bytes) return "";
  let binary = "";
  for (let index = 0; index < bytes.length; index += 1) binary += String.fromCharCode(bytes[index]);
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

/**
 * @param {unknown} value
 * @returns {Uint8Array | null}
 */
export function base64UrlToBytes(value) {
  if (typeof value !== "string" || value.length === 0) return null;
  const normal = value.replace(/-/g, "+").replace(/_/g, "/").replace(/\s+/g, "");
  if (!/^[A-Za-z0-9+/]+=*$/.test(normal)) return null;
  try {
    const binary = atob(normal + "=".repeat((4 - (normal.length % 4)) % 4));
    const bytes = new Uint8Array(binary.length);
    for (let index = 0; index < binary.length; index += 1) bytes[index] = binary.charCodeAt(index);
    return bytes;
  } catch {
    return null;
  }
}

/**
 * A P-256 COSE key as SubjectPublicKeyInfo DER.
 *
 * The two structures are the same key written twice. The DER is fixed-length for P-256
 * (91 bytes), which is why it can be assembled instead of encoded: getting a variable-length
 * DER writer wrong would produce a PEM that fails to import, and the failure would look like
 * a broken key rather than a broken encoder.
 *
 * @param {any} cose
 * @returns {Uint8Array | null}
 */
function coseToSpki(cose) {
  if (!(cose instanceof Map)) return null;
  if (cose.get(1) !== 2) return null; // kty: EC2
  if (cose.get(3) !== -7) return null; // alg: ES256
  if (cose.get(-1) !== 1) return null; // crv: P-256
  const x = cose.get(-2);
  const y = cose.get(-3);
  if (!(x instanceof Uint8Array) || !(y instanceof Uint8Array)) return null;
  if (x.length !== 32 || y.length !== 32) return null;

  // 30 59 | 30 13 | 06 07 2a8648ce3d0201 | 06 08 2a8648ce3d030107 | 03 42 00 04 x y
  const der = new Uint8Array(91);
  der.set([0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2a, 0x86, 0x48, 0xce, 0x3d, 0x02, 0x01], 0);
  der.set([0x06, 0x08, 0x2a, 0x86, 0x48, 0xce, 0x3d, 0x03, 0x01, 0x07], 13);
  der.set([0x03, 0x42, 0x00, 0x04], 23);
  der.set(x, 27);
  der.set(y, 59);
  return der;
}

/**
 * @param {Uint8Array} der
 * @returns {string}
 */
function derToPem(der) {
  let binary = "";
  for (let index = 0; index < der.length; index += 1) binary += String.fromCharCode(der[index]);
  const body = btoa(binary).replace(/.{1,64}/g, "$&\n").trimEnd();
  return `-----BEGIN PUBLIC KEY-----\n${body}\n-----END PUBLIC KEY-----\n`;
}

/**
 * @param {string} text
 * @returns {Promise<string>}
 */
async function sha256Base64Url(text) {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  const bytes = new Uint8Array(digest);
  return toBase64Url(bytes);
}

/**
 * Read a registration response into the row it would register.
 *
 * `challenge` is the base64url challenge the server handed out; it is compared with the
 * one inside `clientDataJSON` so an attestation cannot be moved between ceremonies. `rpId`
 * is this deployment's own name, and the rpIdHash inside the authenticator data has to
 * match it — a credential created for another site is not a key for this household.
 *
 * @param {{credential: unknown, challenge: string, rpId: string, origin: string}} input
 * @returns {Promise<{ok: true, scheme: "webauthn_es256", publicKeyPem: string,
 *                    credentialIdB64url: string, rpId: string}
 *                   | {ok: false, error: string}>}
 */
export async function readWebauthnRegistration({ credential, challenge, rpId, origin }) {
  if (!credential || typeof credential !== "object") return { ok: false, error: "credential_required" };
  const response = /** @type {any} */ (credential).response;
  if (!response || typeof response !== "object") return { ok: false, error: "credential_required" };

  const rawId = base64UrlToBytes(/** @type {any} */ (credential).rawId);
  const attestationObject = base64UrlToBytes(response.attestationObject);
  const clientDataJSON = base64UrlToBytes(response.clientDataJSON);
  if (!rawId || !attestationObject || !clientDataJSON) return { ok: false, error: "credential_malformed" };

  /** @type {any} */
  let clientData;
  try {
    clientData = JSON.parse(new TextDecoder().decode(clientDataJSON));
  } catch {
    return { ok: false, error: "credential_malformed" };
  }
  if (clientData?.type !== "webauthn.create") return { ok: false, error: "credential_type" };
  if (typeof clientData.challenge !== "string" || clientData.challenge !== challenge) {
    return { ok: false, error: "credential_challenge_mismatch" };
  }
  if (typeof clientData.origin !== "string" || clientData.origin !== origin) {
    return { ok: false, error: "credential_origin" };
  }

  /** @type {any} */
  let attestation;
  try {
    attestation = new Cbor(attestationObject).read();
  } catch {
    return { ok: false, error: "credential_malformed" };
  }
  const authData = attestation instanceof Map ? attestation.get("authData") : null;
  if (!(authData instanceof Uint8Array) || authData.length < 55) {
    return { ok: false, error: "credential_malformed" };
  }

  const expectedRpIdHash = await sha256Base64Url(rpId);
  const actualRpIdHash = toBase64Url(authData.subarray(0, 32));
  if (expectedRpIdHash !== actualRpIdHash) return { ok: false, error: "credential_rp_id" };

  // flags(1) | counter(4) | credentialIdLength(2) | credentialId | credentialPublicKey
  const flags = authData[32];
  if ((flags & 0x40) === 0) return { ok: false, error: "credential_attested_data" };
  if ((flags & 0x04) === 0) return { ok: false, error: "credential_user_verification" };

  const idLength = (authData[53] << 8) | authData[54];
  if (idLength < 16 || 55 + idLength > authData.length) return { ok: false, error: "credential_malformed" };
  const credentialId = authData.subarray(55, 55 + idLength);
  if (toBase64Url(credentialId) !== toBase64Url(rawId)) return { ok: false, error: "credential_id_mismatch" };

  /** @type {any} */
  let cose;
  try {
    cose = new Cbor(authData.subarray(55 + idLength)).read();
  } catch {
    return { ok: false, error: "credential_malformed" };
  }
  const spki = coseToSpki(cose);
  if (!spki) return { ok: false, error: "credential_unsupported_algorithm" };

  // No fingerprint is computed here. The database derives `key_fingerprint` from the PEM it
  // stores, and a second derivation in the portal is a second opinion that can disagree —
  // so the row's identity comes back from the RPC instead.
  return {
    ok: true,
    scheme: "webauthn_es256",
    publicKeyPem: derToPem(spki),
    credentialIdB64url: toBase64Url(credentialId),
    rpId,
  };
}

