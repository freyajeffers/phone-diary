function bytes(value) {
  const s = String(value ?? "").replace(/-----BEGIN [^-]+-----|-----END [^-]+-----/g, "").replace(/\s+/g, "").replace(/-/g, "+").replace(/_/g, "/");
  const padded = s + "=".repeat((4 - s.length % 4) % 4);
  const decoded = atob(padded);
  return Uint8Array.from(decoded, (c) => c.charCodeAt(0));
}

export function derToP1363(input, n = 32) {
  const d = input instanceof Uint8Array ? input : bytes(input);
  if (d[0] !== 0x30) throw Error("invalid_ecdsa_der");
  let offset = 1;
  const readLength = () => {
    let value = d[offset++];
    if (value < 0x80) return value;
    const count = value & 0x7f;
    if (!count || count > 2) throw Error("invalid_ecdsa_der");
    value = 0;
    for (let i = 0; i < count; i++) value = value * 256 + d[offset++];
    return value;
  };
  const total = readLength();
  if (offset + total !== d.length) throw Error("invalid_ecdsa_der");
  const readInteger = () => {
    if (d[offset++] !== 0x02) throw Error("invalid_ecdsa_der");
    const length = readLength();
    let value = d.slice(offset, offset + length);
    offset += length;
    while (value.length > n && value[0] === 0) value = value.slice(1);
    if (value.length > n) throw Error("invalid_ecdsa_der");
    const output = new Uint8Array(n);
    output.set(value, n - value.length);
    return output;
  };
  const r = readInteger();
  const s = readInteger();
  if (offset !== d.length) throw Error("invalid_ecdsa_der");
  return new Uint8Array([...r, ...s]);
}

export async function verifyDeviceSignature({
  publicKeySpki,
  canonical,
  signature,
  scheme,
  subtle = globalThis.crypto.subtle,
}) {
  try {
    const algorithm = scheme === "ECDSA-P256" ? "ECDSA" : scheme === "Ed25519" ? "Ed25519" : null;
    if (!algorithm || typeof canonical !== "string") return false;
    const key = await subtle.importKey(
      "spki",
      bytes(publicKeySpki),
      algorithm === "ECDSA" ? { name: "ECDSA", namedCurve: "P-256" } : { name: "Ed25519" },
      false,
      ["verify"],
    );
    const encodedSignature = algorithm === "ECDSA" ? derToP1363(bytes(signature)) : bytes(signature);
    return await subtle.verify(
      algorithm === "ECDSA" ? { name: "ECDSA", hash: "SHA-256" } : "Ed25519",
      key,
      encodedSignature,
      new TextEncoder().encode(canonical),
    );
  } catch {
    return false;
  }
}

export { bytes as decodeBase64 };
