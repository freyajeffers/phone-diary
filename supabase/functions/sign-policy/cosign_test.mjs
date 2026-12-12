// Tests for the 2-of-2 verification in `cosign.mjs`.
//
// Every acceptance case here is built with real cryptography — an Ed25519 keypair from
// `node:crypto`, and a genuine WebAuthn assertion (clientDataJSON, authenticatorData and a
// DER ECDSA signature over `authData || sha256(clientDataJSON)`) — because a test that
// stubs the maths would pass while the maths was wrong. Every refusal case is a way an
// assertion can be *about the wrong thing* while verifying perfectly, which is what an
// attacker produces and what a shape check cannot see.
import assert from "node:assert/strict";
import { createPrivateKey, generateKeyPairSync, sign as cryptoSign, createHash } from "node:crypto";
import test from "node:test";

import {
  b64UrlToBytes,
  bytesToB64Url,
  parentChallenge,
  parseParentCosignature,
  pemToDer,
  verifyParentCosignature,
} from "./cosign.mjs";

const CANONICAL = '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]}}';
const ORIGIN = "https://portal.example.test";
const RP_ID = "portal.example.test";
const NOW = Date.UTC(2026, 11, 11, 9, 0, 0);

/** @param {Buffer|Uint8Array} bytes */
const b64url = (bytes) => bytesToB64Url(bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes));
const sha256 = (data) => new Uint8Array(createHash("sha256").update(data).digest());

/** An ed25519 keypair in the exact PEM shape `cosign-offline keygen` writes. */
function ed25519Key() {
  const { privateKey, publicKey } = generateKeyPairSync("ed25519");
  const pem = publicKey.export({ type: "spki", format: "pem" }).toString();
  return { privateKey, pem, fingerprint: Buffer.from(sha256(pem)).toString("hex") };
}

/** A P-256 keypair, as a WebAuthn authenticator would hold it. */
function p256Key() {
  const { privateKey, publicKey } = generateKeyPairSync("ec", { namedCurve: "P-256" });
  const pem = publicKey.export({ type: "spki", format: "pem" }).toString();
  return { privateKey, pem, fingerprint: Buffer.from(sha256(pem)).toString("hex") };
}

/**
 * A WebAuthn assertion, built the way an authenticator builds one.
 *
 * @param {{privateKey: any, canonical?: string, type?: string, origin?: string,
 *          rpId?: string, flags?: number, mutateSignature?: (bytes: Uint8Array) => Uint8Array}} options
 */
function webauthnAssertion(options) {
  const canonical = options.canonical ?? CANONICAL;
  const clientDataJSON = Buffer.from(JSON.stringify({
    type: options.type ?? "webauthn.get",
    challenge: b64url(sha256(canonical)),
    origin: options.origin ?? ORIGIN,
    crossOrigin: false,
  }), "utf8");

  const authData = new Uint8Array(37);
  authData.set(sha256(options.rpId ?? RP_ID), 0);
  // UP (0x01) + UV (0x04) = 0x05: a human, verified.
  authData[32] = options.flags ?? 0x05;
  authData[33] = 0x00; authData[34] = 0x00; authData[35] = 0x00; authData[36] = 0x00;

  const signed = Buffer.concat([Buffer.from(authData), Buffer.from(sha256(clientDataJSON))]);
  let signature = cryptoSign("sha256", signed, options.privateKey);
  if (options.mutateSignature) signature = options.mutateSignature(new Uint8Array(signature));

  return {
    parent_key_id: options.parent_key_id ?? "unset",
    scheme: "webauthn_es256",
    signature_b64: b64url(signature),
    authenticator_data_b64url: b64url(authData),
    client_data_json_b64url: b64url(clientDataJSON),
  };
}

function webauthnKey(pem, fingerprint) {
  return {
    parent_key_id: fingerprint,
    scheme: "webauthn_es256",
    public_key_pem: pem,
    rp_id: RP_ID,
    credential_id_b64url: "credential-abc123",
  };
}

// ---------------------------------------------------------------------------
// the pieces
// ---------------------------------------------------------------------------
test("base64url round-trips, with and without padding, and refuses rubbish", () => {
  const bytes = sha256("hello");
  const encoded = bytesToB64Url(bytes);
  assert.equal(encoded.includes("="), false, "no padding, which is what WebAuthn sends");
  assert.deepEqual(b64UrlToBytes(encoded), bytes);
  // A copy padded the way a form or a terminal might leave it.
  const padded = encoded + "=".repeat((4 - (encoded.length % 4)) % 4);
  assert.deepEqual(b64UrlToBytes(padded), bytes);
  assert.deepEqual(b64UrlToBytes(encoded.replace(/-/g, "+").replace(/_/g, "/")), bytes);
  assert.equal(b64UrlToBytes("not base64!"), null);
  assert.equal(b64UrlToBytes(""), null);
  assert.equal(b64UrlToBytes(7), null);
});

test("a PEM is read as SubjectPublicKeyInfo, and anything else is refused", () => {
  const key = ed25519Key();
  const der = pemToDer(key.pem);
  assert.ok(der && der.length > 0);
  assert.equal(pemToDer("not a pem"), null);
  assert.equal(pemToDer("-----BEGIN PUBLIC KEY-----\n\n-----END PUBLIC KEY-----"), null);
  assert.equal(pemToDer(undefined), null);
});

test("the challenge is base64url(sha256(canonical)), the value WebAuthn echoes", async () => {
  assert.equal(await parentChallenge("abc"), "ungWv48Bz-pBQUDeXa4iI7ADYaOWF3qctBD_YfIAFa0");
});

// ---------------------------------------------------------------------------
// ed25519 — the printable recovery key
// ---------------------------------------------------------------------------
test("an offline Ed25519 signature over the canonical bytes verifies", async () => {
  const key = ed25519Key();
  const signature = cryptoSign(null, Buffer.from(CANONICAL, "utf8"), key.privateKey);

  const outcome = await verifyParentCosignature({
    cosignature: {
      parent_key_id: key.fingerprint,
      scheme: "ed25519",
      signature_b64: b64url(signature),
    },
    key: { parent_key_id: key.fingerprint, scheme: "ed25519", public_key_pem: key.pem },
    canonical: CANONICAL,
  });
  assert.equal(outcome.ok, true);
  assert.equal(outcome.ok && outcome.challenge, await parentChallenge(CANONICAL));
});

test("an Ed25519 signature over a different canonical is refused", async () => {
  const key = ed25519Key();
  const signature = cryptoSign(null, Buffer.from('{"rules":{}}', "utf8"), key.privateKey);
  const outcome = await verifyParentCosignature({
    cosignature: {
      parent_key_id: key.fingerprint, scheme: "ed25519", signature_b64: b64url(signature),
    },
    key: { parent_key_id: key.fingerprint, scheme: "ed25519", public_key_pem: key.pem },
    canonical: CANONICAL,
  });
  assert.deepEqual(outcome, { ok: false, error: "cosignature_invalid" });
});

test("an Ed25519 signature from another key is refused, even at the same length", async () => {
  const key = ed25519Key();
  const other = ed25519Key();
  const signature = cryptoSign(null, Buffer.from(CANONICAL, "utf8"), other.privateKey);
  const outcome = await verifyParentCosignature({
    cosignature: {
      parent_key_id: key.fingerprint, scheme: "ed25519", signature_b64: b64url(signature),
    },
    key: { parent_key_id: key.fingerprint, scheme: "ed25519", public_key_pem: key.pem },
    canonical: CANONICAL,
  });
  assert.deepEqual(outcome, { ok: false, error: "cosignature_invalid" });
});

test("an Ed25519 signature that is not 64 bytes is malformed, not merely wrong", async () => {
  const key = ed25519Key();
  const outcome = await verifyParentCosignature({
    cosignature: {
      parent_key_id: key.fingerprint, scheme: "ed25519", signature_b64: b64url(sha256("short")),
    },
    key: { parent_key_id: key.fingerprint, scheme: "ed25519", public_key_pem: key.pem },
    canonical: CANONICAL,
  });
  assert.deepEqual(outcome, { ok: false, error: "cosignature_malformed" });
});

// ---------------------------------------------------------------------------
// webauthn_es256 — the hardware key
// ---------------------------------------------------------------------------
test("a genuine WebAuthn assertion verifies, with user verification", async () => {
  const key = p256Key();
  const cosignature = webauthnAssertion({ privateKey: key.privateKey, parent_key_id: key.fingerprint });
  const outcome = await verifyParentCosignature({
    cosignature,
    key: webauthnKey(key.pem, key.fingerprint),
    canonical: CANONICAL,
    allowedOrigins: [ORIGIN],
  });
  assert.equal(outcome.ok, true);
});

test("a registration ceremony's attestation cannot be replayed as an assertion", async () => {
  const key = p256Key();
  const cosignature = webauthnAssertion({
    privateKey: key.privateKey, parent_key_id: key.fingerprint, type: "webauthn.create",
  });
  const outcome = await verifyParentCosignature({
    cosignature,
    key: webauthnKey(key.pem, key.fingerprint),
    canonical: CANONICAL,
    allowedOrigins: [ORIGIN],
  });
  assert.deepEqual(outcome, { ok: false, error: "cosignature_type" });
});

test("an assertion made for another challenge is refused", async () => {
  const key = p256Key();
  const cosignature = webauthnAssertion({
    privateKey: key.privateKey,
    parent_key_id: key.fingerprint,
    canonical: '{"rules":{"apps":[{"package":"com.other"}]}}',
  });
  const outcome = await verifyParentCosignature({
    cosignature,
    key: webauthnKey(key.pem, key.fingerprint),
    canonical: CANONICAL,
    allowedOrigins: [ORIGIN],
  });
  assert.deepEqual(outcome, { ok: false, error: "cosignature_challenge_mismatch" });
});

test("an assertion from another origin is refused, and an unconfigured list refuses everything", async () => {
  const key = p256Key();
  const foreign = webauthnAssertion({
    privateKey: key.privateKey, parent_key_id: key.fingerprint, origin: "https://evil.example.test",
  });
  assert.deepEqual(
    await verifyParentCosignature({
      cosignature: foreign,
      key: webauthnKey(key.pem, key.fingerprint),
      canonical: CANONICAL,
      allowedOrigins: [ORIGIN],
    }),
    { ok: false, error: "cosignature_origin" },
  );

  const genuine = webauthnAssertion({ privateKey: key.privateKey, parent_key_id: key.fingerprint });
  assert.deepEqual(
    await verifyParentCosignature({
      cosignature: genuine,
      key: webauthnKey(key.pem, key.fingerprint),
      canonical: CANONICAL,
      allowedOrigins: [],
    }),
    { ok: false, error: "cosignature_origin_unconfigured" },
  );
});

test("an assertion for another relying party is refused", async () => {
  const key = p256Key();
  const cosignature = webauthnAssertion({
    privateKey: key.privateKey, parent_key_id: key.fingerprint, rpId: "other.example.test",
  });
  assert.deepEqual(
    await verifyParentCosignature({
      cosignature,
      key: webauthnKey(key.pem, key.fingerprint),
      canonical: CANONICAL,
      allowedOrigins: [ORIGIN],
    }),
    { ok: false, error: "cosignature_rp_id" },
  );
});

test("a tap without user verification is refused: possession is not a person", async () => {
  const key = p256Key();
  const cosignature = webauthnAssertion({
    privateKey: key.privateKey, parent_key_id: key.fingerprint, flags: 0x01,
  });
  assert.deepEqual(
    await verifyParentCosignature({
      cosignature,
      key: webauthnKey(key.pem, key.fingerprint),
      canonical: CANONICAL,
      allowedOrigins: [ORIGIN],
    }),
    { ok: false, error: "cosignature_user_verification" },
  );
});

test("a tampered signature is refused", async () => {
  const key = p256Key();
  const cosignature = webauthnAssertion({
    privateKey: key.privateKey,
    parent_key_id: key.fingerprint,
    mutateSignature: (bytes) => {
      const copy = new Uint8Array(bytes);
      copy[copy.length - 1] ^= 0xff;
      return copy;
    },
  });
  assert.deepEqual(
    await verifyParentCosignature({
      cosignature,
      key: webauthnKey(key.pem, key.fingerprint),
      canonical: CANONICAL,
      allowedOrigins: [ORIGIN],
    }),
    { ok: false, error: "cosignature_invalid" },
  );
});

test("a short authenticatorData is malformed rather than a valid empty assertion", async () => {
  const key = p256Key();
  const cosignature = webauthnAssertion({ privateKey: key.privateKey, parent_key_id: key.fingerprint });
  cosignature.authenticator_data_b64url = b64url(new Uint8Array(16));
  assert.deepEqual(
    await verifyParentCosignature({
      cosignature,
      key: webauthnKey(key.pem, key.fingerprint),
      canonical: CANONICAL,
      allowedOrigins: [ORIGIN],
    }),
    { ok: false, error: "cosignature_malformed" },
  );
});

// ---------------------------------------------------------------------------
// the key a signature names is the key the database holds
// ---------------------------------------------------------------------------
test("a signature naming another key than the one looked up is refused", async () => {
  const key = p256Key();
  const other = p256Key();
  const cosignature = webauthnAssertion({ privateKey: key.privateKey, parent_key_id: other.fingerprint });
  assert.deepEqual(
    await verifyParentCosignature({
      cosignature,
      key: webauthnKey(key.pem, key.fingerprint),
      canonical: CANONICAL,
      allowedOrigins: [ORIGIN],
      expectedRpId: RP_ID,
    }),
    { ok: false, error: "cosignature_key_mismatch" },
  );
});

test("a scheme that disagrees with the registered key is refused", async () => {
  const key = ed25519Key();
  const signature = cryptoSign(null, Buffer.from(CANONICAL, "utf8"), key.privateKey);
  const outcome = await verifyParentCosignature({
    cosignature: {
      parent_key_id: key.fingerprint, scheme: "ed25519", signature_b64: b64url(signature),
    },
    key: { parent_key_id: key.fingerprint, scheme: "webauthn_es256", public_key_pem: key.pem },
    canonical: CANONICAL,
  });
  assert.deepEqual(outcome, { ok: false, error: "cosignature_scheme" });
});

test("an unknown key, a missing one and an unknown scheme are each their own refusal", async () => {
  const key = ed25519Key();
  const signature = cryptoSign(null, Buffer.from(CANONICAL, "utf8"), key.privateKey);
  const base = { parent_key_id: key.fingerprint, signature_b64: b64url(signature) };

  assert.deepEqual(
    await verifyParentCosignature({ cosignature: { ...base, scheme: "ed25519" }, key: null, canonical: CANONICAL }),
    { ok: false, error: "cosignature_key_unknown" },
  );
  assert.deepEqual(
    await verifyParentCosignature({
      cosignature: { ...base, scheme: "rsa_pkcs1" },
      key: { parent_key_id: key.fingerprint, scheme: "rsa_pkcs1", public_key_pem: key.pem },
      canonical: CANONICAL,
    }),
    { ok: false, error: "cosignature_scheme" },
  );
  assert.deepEqual(
    parseParentCosignature({ scheme: "ed25519", signature_b64: "AAAA" }),
    { ok: false, error: "cosignature_malformed" },
  );
  assert.deepEqual(parseParentCosignature(null), { ok: false, error: "cosignature_missing" });
  assert.deepEqual(
    parseParentCosignature({ parent_key_id: "pk", scheme: "ed25519", signature_b64: "short" }),
    { ok: false, error: "cosignature_malformed" },
  );
});

test("verification needs a canonical to verify against", async () => {
  const key = ed25519Key();
  const signature = cryptoSign(null, Buffer.from(CANONICAL, "utf8"), key.privateKey);
  assert.deepEqual(
    await verifyParentCosignature({
      cosignature: {
        parent_key_id: key.fingerprint, scheme: "ed25519", signature_b64: b64url(signature),
      },
      key: { parent_key_id: key.fingerprint, scheme: "ed25519", public_key_pem: key.pem },
      canonical: "",
    }),
    { ok: false, error: "canonical_form_unavailable" },
  );
});

test("a key whose PEM does not parse is unusable rather than invalid", async () => {
  const key = ed25519Key();
  const signature = cryptoSign(null, Buffer.from(CANONICAL, "utf8"), key.privateKey);
  // The right shape for the scheme, but the bytes are not a P-256 SPKI.
  const outcome = await verifyParentCosignature({
    cosignature: webauthnAssertion({ privateKey: p256Key().privateKey, parent_key_id: key.fingerprint }),
    key: { ...webauthnKey(key.pem, key.fingerprint) },
    canonical: CANONICAL,
    allowedOrigins: [ORIGIN],
  });
  assert.deepEqual(outcome, { ok: false, error: "cosignature_key_unusable" });
  assert.ok(signature.length > 0);
});

test("a private key imported as a public one is not accepted", async () => {
  const { privateKey } = generateKeyPairSync("ed25519");
  const privatePem = privateKey.export({ type: "pkcs8", format: "pem" }).toString();
  const signature = cryptoSign(null, Buffer.from(CANONICAL, "utf8"), privateKey);
  const outcome = await verifyParentCosignature({
    cosignature: {
      parent_key_id: "pk-private", scheme: "ed25519", signature_b64: b64url(signature),
    },
    key: { parent_key_id: "pk-private", scheme: "ed25519", public_key_pem: privatePem },
    canonical: CANONICAL,
  });
  assert.deepEqual(outcome, { ok: false, error: "cosignature_key_unusable" });
});

test("the timestamp the caller passes is not part of the signature", async () => {
  // A co-signature is bound by the challenge, not by a clock: an assertion that verifies is
  // valid until the challenge row expires, which the database owns. This case pins that a
  // future `nowMs` parameter cannot silently become a trust decision.
  const key = ed25519Key();
  const signature = cryptoSign(null, Buffer.from(CANONICAL, "utf8"), key.privateKey);
  const outcome = await verifyParentCosignature({
    cosignature: {
      parent_key_id: key.fingerprint, scheme: "ed25519", signature_b64: b64url(signature),
    },
    key: { parent_key_id: key.fingerprint, scheme: "ed25519", public_key_pem: key.pem },
    canonical: CANONICAL,
    nowMs: NOW + 86_400_000,
  });
  assert.equal(outcome.ok, true);
  assert.ok(createPrivateKey);
});
