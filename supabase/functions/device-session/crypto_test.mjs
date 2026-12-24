import assert from "node:assert/strict";
import { generateKeyPairSync, sign, webcrypto } from "node:crypto";

const { subtle } = webcrypto;
import test from "node:test";
import { canonicalMessage, derEcdsaToP1363, verifyDeviceSignature } from "./crypto.mjs";

test("ECDSA-P256 ASN.1 DER signature (Android SHA256withECDSA format) verifies", async () => {
  const { publicKey, privateKey } = generateKeyPairSync("ec", { namedCurve: "prime256v1" });
  const publicKeyPem = publicKey.export({ type: "spki", format: "pem" }).toString();
  const messageBytes = canonicalMessage(
    "11111111-1111-4111-8111-111111111111",
    "install-ecdsa-1",
    1766500000,
    "nonce-abcdef1234567890",
  );
  // Node's default ECDSA encoding is ASN.1 DER, matching Android's Signature.getInstance("SHA256withECDSA").
  const derSig = sign("sha256", Buffer.from(messageBytes), privateKey);
  assert.equal(derSig[0], 0x30);
  assert.equal(derEcdsaToP1363(new Uint8Array(derSig)).length, 64);

  const ok = await verifyDeviceSignature({
    publicKeyPem,
    algorithm: "ECDSA-P256",
    messageBytes,
    subtle,
    signatureB64: derSig.toString("base64"),
  });
  assert.equal(ok, true);

  const tampered = canonicalMessage(
    "11111111-1111-4111-8111-111111111111",
    "install-ecdsa-1",
    1766500001,
    "nonce-abcdef1234567890",
  );
  const bad = await verifyDeviceSignature({
    publicKeyPem,
    algorithm: "ECDSA-P256",
    messageBytes: tampered,
    subtle,
    signatureB64: derSig.toString("base64"),
  });
  assert.equal(bad, false);
});

test("Ed25519 raw 64-byte signature (legacy DeviceKeys format) verifies", async () => {
  const { publicKey, privateKey } = generateKeyPairSync("ed25519");
  const publicKeyPem = publicKey.export({ type: "spki", format: "pem" }).toString();
  const messageBytes = canonicalMessage(
    "22222222-2222-4222-8222-222222222222",
    "install-ed25519-1",
    1766500000,
    "nonce-0123456789abcdef",
  );
  const rawSig = sign(null, Buffer.from(messageBytes), privateKey);
  assert.equal(rawSig.length, 64);

  const ok = await verifyDeviceSignature({
    publicKeyPem,
    algorithm: "Ed25519",
    messageBytes,
    subtle,
    signatureB64: rawSig.toString("base64"),
  });
  assert.equal(ok, true);

  const wrongKey = generateKeyPairSync("ed25519").publicKey
    .export({ type: "spki", format: "pem" })
    .toString();
  const bad = await verifyDeviceSignature({
    publicKeyPem: wrongKey,
    algorithm: "Ed25519",
    messageBytes,
    subtle,
    signatureB64: rawSig.toString("base64"),
  });
  assert.equal(bad, false);
});

test("unknown algorithm is rejected", async () => {
  const { publicKey } = generateKeyPairSync("ed25519");
  const publicKeyPem = publicKey.export({ type: "spki", format: "pem" }).toString();
  const ok = await verifyDeviceSignature({
    publicKeyPem,
    algorithm: "RSA-2048",
    messageBytes: new Uint8Array([1, 2, 3]),
    subtle,
    signatureB64: Buffer.alloc(64).toString("base64"),
  });
  assert.equal(ok, false);
});
