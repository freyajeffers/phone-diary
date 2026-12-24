// Cryptographic verification for hardware-key device session recovery.
//
// Plain ESM using WebCrypto only so `crypto_test.mjs` runs directly under Node
// with zero external dependencies (R10-SC-04).

export const DEVICE_SESSION_DOMAIN = "pd.device-session.v1";

/**
 * Canonical domain-separated bytes signed by the Android device key.
 *
 * @param {string} deviceId
 * @param {string} installId
 * @param {number} ts
 * @param {string} nonce
 * @returns {Uint8Array}
 */
export function canonicalMessage(deviceId, installId, ts, nonce) {
  return new TextEncoder().encode(
    `${DEVICE_SESSION_DOMAIN}\n${deviceId}\n${installId}\n${ts}\n${nonce}`,
  );
}

/** @param {string} b64 */
export function b64ToBytes(b64) {
  const bin = atob(b64);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i += 1) {
    out[i] = bin.charCodeAt(i);
  }
  return out;
}

/** @param {string} pem */
export function pemToSpkiDer(pem) {
  const b64 = pem
    .replace(/-----BEGIN PUBLIC KEY-----/g, "")
    .replace(/-----END PUBLIC KEY-----/g, "")
    .replace(/\s+/g, "");
  return b64ToBytes(b64);
}

/**
 * Convert an ASN.1 DER ECDSA signature (Java/Android `SHA256withECDSA`)
 * into fixed-width IEEE P1363 `r || s` bytes required by WebCrypto.
 *
 * @param {Uint8Array} der
 * @param {number} [coordLen=32]
 * @returns {Uint8Array}
 */
export function derEcdsaToP1363(der, coordLen = 32) {
  if (!(der instanceof Uint8Array) || der.length < 8) {
    throw new Error("invalid DER ECDSA signature");
  }
  let offset = 0;
  if (der[offset++] !== 0x30) throw new Error("invalid DER sequence");

  let seqLen = der[offset++];
  if (seqLen & 0x80) {
    const lenBytes = seqLen & 0x7f;
    if (lenBytes === 0 || lenBytes > 2 || offset + lenBytes > der.length) {
      throw new Error("invalid DER length");
    }
    seqLen = 0;
    for (let i = 0; i < lenBytes; i += 1) {
      seqLen = (seqLen << 8) | der[offset++];
    }
  }
  if (offset + seqLen !== der.length) {
    throw new Error("trailing bytes in DER sequence");
  }

  const readInt = () => {
    if (offset >= der.length || der[offset++] !== 0x02) {
      throw new Error("invalid DER integer");
    }
    const len = der[offset++];
    if (len <= 0 || offset + len > der.length) {
      throw new Error("invalid DER integer length");
    }
    let bytes = der.subarray(offset, offset + len);
    offset += len;
    while (bytes.length > coordLen && bytes[0] === 0x00) {
      bytes = bytes.subarray(1);
    }
    if (bytes.length > coordLen) {
      throw new Error("ECDSA coordinate exceeds curve width");
    }
    const padded = new Uint8Array(coordLen);
    padded.set(bytes, coordLen - bytes.length);
    return padded;
  };

  const r = readInt();
  const s = readInt();
  if (offset !== der.length) throw new Error("unexpected trailing DER data");

  const out = new Uint8Array(coordLen * 2);
  out.set(r, 0);
  out.set(s, coordLen);
  return out;
}

/**
 * Verify a device signature against the stored SPKI PEM public key.
 *
 * @param {{ publicKeyPem: string, algorithm: string, messageBytes: Uint8Array, signatureB64: string }} params
 * @returns {Promise<boolean>}
 */
export async function verifyDeviceSignature({
  publicKeyPem,
  algorithm,
  messageBytes,
  signatureB64,
  subtle = globalThis.crypto?.subtle,
}) {
  if (!subtle) throw new Error("WebCrypto subtle is unavailable");
  const spki = pemToSpkiDer(publicKeyPem);
  const sigRaw = b64ToBytes(signatureB64);

  if (algorithm === "ECDSA-P256") {
    const key = await subtle.importKey(
      "spki",
      spki,
      { name: "ECDSA", namedCurve: "P-256" },
      false,
      ["verify"],
    );
    const p1363 = derEcdsaToP1363(sigRaw, 32);
    return await subtle.verify(
      { name: "ECDSA", hash: "SHA-256" },
      key,
      p1363,
      messageBytes,
    );
  }

  if (algorithm === "Ed25519") {
    const key = await subtle.importKey("spki", spki, "Ed25519", false, ["verify"]);
    return await subtle.verify("Ed25519", key, sigRaw, messageBytes);
  }

  return false;
}
