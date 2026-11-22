// @ts-check
// WebPush message encryption — RFC 8291 (aes128gcm), RFC 8188 framing.
//
// Plain ESM with JSDoc types on purpose: the sign-policy/notify-push functions
// run under Deno, and this module has to be executable by plain Node too, so
// the encryption can be checked against the RFC's published intermediate
// values. Types would have meant a second copy that could drift.
//
// Only WebCrypto is used — no Deno globals, no imports.

const te = new TextEncoder();

/** @param {string} s */
export function b64urlToBytes(s) {
  const b64 = s.replace(/-/g, "+").replace(/_/g, "/");
  const pad = b64.length % 4 === 0 ? "" : "=".repeat(4 - (b64.length % 4));
  const bin = atob(b64 + pad);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

/** @param {Uint8Array} bytes */
export function bytesToB64url(bytes) {
  let s = "";
  for (let i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i]);
  return btoa(s).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

/** @param {...Uint8Array} parts */
function concat(...parts) {
  const total = parts.reduce((n, p) => n + p.length, 0);
  const out = new Uint8Array(total);
  let off = 0;
  for (const p of parts) {
    out.set(p, off);
    off += p.length;
  }
  return out;
}

/**
 * @param {Uint8Array} keyBytes
 * @param {Uint8Array} data
 */
async function hmacSha256(keyBytes, data) {
  const key = await crypto.subtle.importKey(
    "raw",
    keyBytes,
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"],
  );
  return new Uint8Array(await crypto.subtle.sign("HMAC", key, data));
}

/** @param {number} n */
function be32(n) {
  return new Uint8Array([(n >>> 24) & 255, (n >>> 16) & 255, (n >>> 8) & 255, n & 255]);
}

/**
 * RFC 8291 §3.4 encryption for a single record.
 *
 * @param {object} opts
 * @param {Uint8Array} opts.plaintext
 * @param {string} opts.p256dh     user agent public key, base64url, 65 bytes
 * @param {string} opts.auth       auth secret, base64url, 16 bytes
 * @param {JsonWebKey} [opts.asPrivateJwk] fixed application-server key (tests)
 * @param {Uint8Array} [opts.salt] fixed salt (tests)
 * @param {number} [opts.recordSize]
 */
export async function encryptWebPush({ plaintext, p256dh, auth, asPrivateJwk, salt, recordSize = 4096 }) {
  const uaPublic = b64urlToBytes(p256dh);
  const authSecret = b64urlToBytes(auth);

  let privateJwk;
  let asPublic;
  if (asPrivateJwk) {
    privateJwk = asPrivateJwk;
    asPublic = concat(
      new Uint8Array([4]),
      b64urlToBytes(String(asPrivateJwk.x)),
      b64urlToBytes(String(asPrivateJwk.y)),
    );
  } else {
    const kp = await crypto.subtle.generateKey(
      { name: "ECDH", namedCurve: "P-256" },
      true,
      ["deriveBits"],
    );
    privateJwk = await crypto.subtle.exportKey("jwk", kp.privateKey);
    asPublic = new Uint8Array(await crypto.subtle.exportKey("raw", kp.publicKey));
  }

  const saltBytes = salt ?? crypto.getRandomValues(new Uint8Array(16));

  const privKey = await crypto.subtle.importKey(
    "jwk",
    privateJwk,
    { name: "ECDH", namedCurve: "P-256" },
    false,
    ["deriveBits"],
  );
  const uaKey = await crypto.subtle.importKey(
    "raw",
    uaPublic,
    { name: "ECDH", namedCurve: "P-256" },
    false,
    [],
  );
  const ecdhSecret = new Uint8Array(
    await crypto.subtle.deriveBits({ name: "ECDH", public: uaKey }, privKey, 256),
  );

  // RFC 8291 §3.3: PRK_key = HMAC(auth_secret, ecdh_secret)
  //                   IKM     = HMAC(PRK_key, key_info || 0x01)
  const prkKey = await hmacSha256(authSecret, ecdhSecret);
  const keyInfo = concat(te.encode("WebPush: info"), new Uint8Array([0]), uaPublic, asPublic);
  const ikm = await hmacSha256(prkKey, concat(keyInfo, new Uint8Array([1])));

  // RFC 8188: PRK = HMAC(salt, IKM); CEK and NONCE are single-block expands.
  const prk = await hmacSha256(saltBytes, ikm);
  const cek = (await hmacSha256(
    prk,
    concat(te.encode("Content-Encoding: aes128gcm"), new Uint8Array([0]), new Uint8Array([1])),
  )).slice(0, 16);
  const nonce = (await hmacSha256(
    prk,
    concat(te.encode("Content-Encoding: nonce"), new Uint8Array([0]), new Uint8Array([1])),
  )).slice(0, 12);

  // 0x02 marks the final record's padding delimiter (RFC 8188 §2).
  const record = concat(plaintext, new Uint8Array([2]));
  const aesKey = await crypto.subtle.importKey("raw", cek, "AES-GCM", false, ["encrypt"]);
  const ciphertext = new Uint8Array(
    await crypto.subtle.encrypt({ name: "AES-GCM", iv: nonce, tagLength: 128 }, aesKey, record),
  );

  const header = concat(saltBytes, be32(recordSize), new Uint8Array([asPublic.length]), asPublic);
  return {
    body: concat(header, ciphertext),
    header,
    ciphertext,
    cek,
    nonce,
    asPublic,
    salt: saltBytes,
  };
}
