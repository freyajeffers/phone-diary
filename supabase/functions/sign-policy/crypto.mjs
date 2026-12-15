function b64ToArrayBuffer(b64) {
  const bin = atob(b64.replace(/\s+/g, ""));
  const buffer = new ArrayBuffer(bin.length);
  const bytes = new Uint8Array(buffer);
  for (let i = 0; i < bin.length; i += 1) bytes[i] = bin.charCodeAt(i);
  return buffer;
}

function arrayBufferToB64(buffer) {
  const bytes = new Uint8Array(buffer);
  let output = "";
  for (const byte of bytes) output += String.fromCharCode(byte);
  return btoa(output);
}

/** Encode the exact UTF-8 bytes signed by the edge function for a text column/RPC. */
export function textToB64(text) {
  return arrayBufferToB64(new TextEncoder().encode(text));
}

// The signing key is imported once per isolate, not once per request (R5-04). The
// material is the deployment's one Ed25519 private key, so the cache is keyed by both the
// subtle implementation and the PKCS#8 text: a test that passes its own subtle never sees a
// key imported with another one.
const SIGNING_KEYS = new WeakMap();

async function importSigningKey(pkcs8Base64, subtle) {
  let byMaterial = SIGNING_KEYS.get(subtle);
  if (!byMaterial) {
    byMaterial = new Map();
    SIGNING_KEYS.set(subtle, byMaterial);
  }
  let pending = byMaterial.get(pkcs8Base64);
  if (!pending) {
    pending = subtle.importKey(
      "pkcs8",
      b64ToArrayBuffer(pkcs8Base64),
      { name: "Ed25519" },
      false,
      ["sign"],
    );
    byMaterial.set(pkcs8Base64, pending);
    // A failed import must not poison the cache forever.
    pending.catch(() => byMaterial.delete(pkcs8Base64));
  }
  return pending;
}

export async function signCanonical(pkcs8Base64, canonicalText, subtle = globalThis.crypto.subtle) {
  const key = await importSigningKey(pkcs8Base64, subtle);
  const signature = await subtle.sign(
    { name: "Ed25519" },
    key,
    new TextEncoder().encode(canonicalText),
  );
  return arrayBufferToB64(signature);
}

export async function verifyCanonical(
  spkiBase64,
  canonicalText,
  signatureBase64,
  subtle = globalThis.crypto.subtle,
) {
  const key = await subtle.importKey(
    "spki",
    b64ToArrayBuffer(spkiBase64),
    { name: "Ed25519" },
    false,
    ["verify"],
  );
  return subtle.verify(
    { name: "Ed25519" },
    key,
    b64ToArrayBuffer(signatureBase64),
    new TextEncoder().encode(canonicalText),
  );
}
