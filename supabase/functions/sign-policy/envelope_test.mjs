// Tests for the signed envelope: canonicalisation, domain separation, and the
// v1/v2 decision.
//
// The replay cases matter more than the happy path. A signature is a claim
// about a message, and the whole point of the domain tag is that a signature
// made for one kind of message cannot be presented as another — so each test
// below signs one thing and tries to verify it as something else.
import assert from "node:assert/strict";
import test from "node:test";
import { webcrypto } from "node:crypto";

import { signCanonical, verifyCanonical } from "./crypto.mjs";
import {
  COSIGN_DOMAIN_PREFIX,
  POLICY_DOMAIN,
  UNENROLL_DOMAIN,
  canonicalize,
  commandDomain,
  cosignChallenge,
  envelopeBytes,
  envelopeText,
  normalizeUtcTimestamp,
  policyEnvelope,
  selectEnvelopeVersion,
  splitEnvelope,
  strictUtcTimestamp,
  unenrollEnvelope,
} from "./envelope.mjs";

const DEVICE = "11111111-1111-4111-8111-111111111111";
const FAMILY = "22222222-2222-4222-8222-222222222222";
const COMMAND = "33333333-3333-4333-8333-333333333333";
const BODY_SHA = "a".repeat(64);

const toBase64 = (bytes) => Buffer.from(bytes).toString("base64");

// ---------------------------------------------------------------------------
// RFC 8785
// ---------------------------------------------------------------------------

test("keys are sorted by code unit and no whitespace is emitted", () => {
  assert.equal(canonicalize({ b: 1, a: 2, A: 3 }), '{"A":3,"a":2,"b":1}');
  assert.equal(
    canonicalize({ z: { y: [3, 2, 1], x: null }, a: true }),
    '{"a":true,"z":{"x":null,"y":[3,2,1]}}',
  );
});

test("numbers follow ECMAScript serialization, including negative zero", () => {
  assert.equal(canonicalize(-0), "0");
  assert.equal(canonicalize(1e30), "1e+30");
  assert.equal(canonicalize(0.002), "0.002");
  assert.equal(canonicalize(17), "17");
  assert.throws(() => canonicalize(Number.NaN), /finite/);
  assert.throws(() => canonicalize(Number.POSITIVE_INFINITY), /finite/);
});

test("strings and control characters serialize the way JSON.stringify does", () => {
  assert.equal(canonicalize("plain"), '"plain"');
  assert.equal(canonicalize("quote\"back\\slash"), '"quote\\"back\\\\slash"');
  assert.equal(canonicalize("\u0000\u001f"), '"\\u0000\\u001f"');
  // Non-ASCII is emitted, not escaped: RFC 8785 signs UTF-8, and escaping would
  // make the same text two different messages.
  assert.equal(canonicalize("café"), '"café"');
});

test("undefined members are dropped and unsupported values are refused", () => {
  assert.equal(canonicalize({ keep: 1, drop: undefined }), '{"keep":1}');
  assert.throws(() => canonicalize([1, undefined]), /undefined/);
  assert.throws(() => canonicalize(new Date()), /plain object/);
  assert.throws(() => canonicalize({ when: new Date() }), /plain object/);
});

// ---------------------------------------------------------------------------
// Domain separation
// ---------------------------------------------------------------------------

test("no domain tag is a prefix of another", () => {
  const tags = [POLICY_DOMAIN, UNENROLL_DOMAIN, commandDomain("pause"), commandDomain("reset_device")];
  for (const tag of tags) {
    assert.ok(tag.endsWith("\u0000"), `${JSON.stringify(tag)} ends with NUL`);
  }
  for (const left of tags) {
    for (const right of tags) {
      if (left === right) continue;
      assert.equal(right.startsWith(left), false, `${JSON.stringify(left)} prefixes ${JSON.stringify(right)}`);
    }
  }
});

test("a command tag carries the kind before the NUL, and only known kinds", () => {
  assert.equal(commandDomain("pause"), "PD_CMD_V1|pause\u0000");
  assert.equal(commandDomain("PAUSE"), "PD_CMD_V1|pause\u0000");
  assert.throws(() => commandDomain("anything_else"), /unknown command kind/);
  assert.throws(() => commandDomain("pause\u0000"), /unknown command kind/);
});

test("the co-sign challenge is the documented string", () => {
  assert.equal(
    cosignChallenge("unenroll_device_owner", BODY_SHA),
    `${COSIGN_DOMAIN_PREFIX}unenroll_device_owner|${BODY_SHA}`,
  );
  assert.throws(() => cosignChallenge("bad op", BODY_SHA), /operation/);
  assert.throws(() => cosignChallenge("ok", "nothex"), /sha256/);
});

test("envelope text is the tag followed by the canonical object", () => {
  const envelope = { b: 2, a: "x" };
  assert.equal(envelopeText(POLICY_DOMAIN, envelope), `${POLICY_DOMAIN}{"a":"x","b":2}`);
  assert.throws(() => envelopeText("PD_POLICY_V1", envelope), /NUL/);
  assert.deepEqual(
    new TextDecoder().decode(envelopeBytes(POLICY_DOMAIN, envelope)),
    envelopeText(POLICY_DOMAIN, envelope),
  );
});

test("splitEnvelope reverses envelopeText", () => {
  const envelope = policyEnvelope({
    deviceId: DEVICE,
    familyId: FAMILY,
    policyVersion: 7,
    bodySha256: BODY_SHA,
    issuedAt: "2026-12-10T03:04:05.123Z",
    signingKeyId: "local-dev-1",
  });
  const text = envelopeText(POLICY_DOMAIN, envelope);
  const split = splitEnvelope(text);
  assert.equal(split.domain, POLICY_DOMAIN);
  assert.deepEqual(split.envelope, envelope);
  assert.throws(() => splitEnvelope('{"no":1}'), /domain tag/);
});

// ---------------------------------------------------------------------------
// Cross-context replay: the point of the tag
// ---------------------------------------------------------------------------

test("a policy signature does not verify as an unenrollment, a command or a co-sign", async () => {
  const pair = await webcrypto.subtle.generateKey({ name: "Ed25519" }, true, ["sign", "verify"]);
  const pkcs8 = toBase64(await webcrypto.subtle.exportKey("pkcs8", pair.privateKey));
  const spki = toBase64(await webcrypto.subtle.exportKey("spki", pair.publicKey));

  const envelope = policyEnvelope({
    deviceId: DEVICE,
    familyId: FAMILY,
    policyVersion: 3,
    bodySha256: BODY_SHA,
    issuedAt: "2026-12-10T03:04:05.123Z",
    signingKeyId: "local-dev-1",
  });
  const signature = await signCanonical(pkcs8, envelopeText(POLICY_DOMAIN, envelope));

  const sameEnvelope = canonicalize(envelope);
  assert.equal(
    await verifyCanonical(spki, `${POLICY_DOMAIN}${sameEnvelope}`, signature),
    true,
    "the genuine domain verifies",
  );
  for (const domain of [UNENROLL_DOMAIN, commandDomain("reset_device"), commandDomain("pause")]) {
    assert.equal(
      await verifyCanonical(spki, `${domain}${sameEnvelope}`, signature),
      false,
      `a policy signature must not verify under ${JSON.stringify(domain)}`,
    );
  }
  assert.equal(
    await verifyCanonical(spki, cosignChallenge("unenroll_device_owner", BODY_SHA), signature),
    false,
    "a policy signature must not verify as a co-sign challenge",
  );
  // And untagged bytes must not verify either: v1 is a different message, which
  // is exactly why a v1 verifier cannot be handed v2 bytes.
  assert.equal(await verifyCanonical(spki, sameEnvelope, signature), false);
});

test("an unenrollment signature does not verify as a policy", async () => {
  const pair = await webcrypto.subtle.generateKey({ name: "Ed25519" }, true, ["sign", "verify"]);
  const pkcs8 = toBase64(await webcrypto.subtle.exportKey("pkcs8", pair.privateKey));
  const spki = toBase64(await webcrypto.subtle.exportKey("spki", pair.publicKey));

  const envelope = unenrollEnvelope({
    commandId: COMMAND,
    deviceId: DEVICE,
    deviceKeyFingerprint: "fp-1",
    expiresAt: "2026-12-10T04:04:05.123456+00:00",
    familyId: FAMILY,
    kind: "unenroll_device_owner",
    policyKeyId: "local-dev-1",
    policyRevision: 3,
  });
  const signature = await signCanonical(pkcs8, envelopeText(UNENROLL_DOMAIN, envelope));
  assert.equal(await verifyCanonical(spki, envelopeText(UNENROLL_DOMAIN, envelope), signature), true);
  assert.equal(await verifyCanonical(spki, envelopeText(POLICY_DOMAIN, envelope), signature), false);
});

// ---------------------------------------------------------------------------
// Envelope contents
// ---------------------------------------------------------------------------

test("the policy envelope binds the six fields and nothing else", () => {
  const envelope = policyEnvelope({
    deviceId: DEVICE,
    familyId: FAMILY,
    policyVersion: 2,
    bodySha256: BODY_SHA,
    issuedAt: "2026-12-10T03:04:05.123Z",
    signingKeyId: "local-dev-1",
  });
  assert.deepEqual(Object.keys(envelope).sort(), [
    "body_sha256",
    "device_id",
    "envelope_version",
    "family_id",
    "issued_at",
    "policy_version",
    "signing_key_id",
  ]);
  assert.equal(envelope.envelope_version, 2);
  assert.equal(envelope.issued_at, "2026-12-10T03:04:05.123Z");
});

test("an envelope refuses to be built from malformed identifiers", () => {
  assert.throws(
    () => policyEnvelope({
      deviceId: "not-a-uuid",
      familyId: FAMILY,
      policyVersion: 2,
      bodySha256: BODY_SHA,
      issuedAt: "2026-12-10T03:04:05.123Z",
      signingKeyId: "local-dev-1",
    }),
    /device id/,
  );
  assert.throws(
    () => policyEnvelope({
      deviceId: DEVICE,
      familyId: FAMILY,
      policyVersion: 0,
      bodySha256: BODY_SHA,
      issuedAt: "2026-12-10T03:04:05.123Z",
      signingKeyId: "local-dev-1",
    }),
    /policy version/,
  );
});

test("issued_at is normalised to strict UTC", () => {
  assert.equal(strictUtcTimestamp("2026-12-10T03:04:05.1Z"), "2026-12-10T03:04:05.100Z");
  assert.throws(() => strictUtcTimestamp("yesterday"), /RFC 3339/);
});

test("a database timestamp keeps its instant", () => {
  assert.equal(normalizeUtcTimestamp("2026-12-10T03:04:05.123456+00:00"), "2026-12-10T03:04:05.123Z");
  assert.equal(normalizeUtcTimestamp("2026-12-10T03:04:05Z"), "2026-12-10T03:04:05.000Z");
  assert.equal(normalizeUtcTimestamp("2026-12-10T03:04:05.5+00:00"), "2026-12-10T03:04:05.500Z");
  // A non-UTC offset is shifted, not relabelled.
  assert.equal(normalizeUtcTimestamp("2026-12-10T03:04:05.000+02:00"), "2026-12-10T01:04:05.000Z");
  assert.throws(() => normalizeUtcTimestamp("2026-12-10 03:04:05"), /timestamp/);
});

// ---------------------------------------------------------------------------
// The version decision
// ---------------------------------------------------------------------------
// Before the fleet cutover, legacy phones receive v1 and capable phones receive
// v2. The explicit request is only a preference within the safe capability
// boundary; it cannot downgrade a capable phone or upgrade an incapable one.

test("an incapable phone receives the legacy v1 envelope", () => {
  assert.deepEqual(selectEnvelopeVersion({}), { version: 1 });
  assert.deepEqual(selectEnvelopeVersion({ enforceV2Only: false }), { version: 1 });
  assert.deepEqual(selectEnvelopeVersion({ requested: 1 }), { version: 1 });
});

test("a capable or latched device is always v2", () => {
  assert.deepEqual(selectEnvelopeVersion({ advertisedV2: true }), { version: 2 });
  assert.deepEqual(selectEnvelopeVersion({ custodyLatched: true }), { version: 2 });
  assert.deepEqual(selectEnvelopeVersion({ advertisedV2: true, requested: 2 }), { version: 2 });
  assert.deepEqual(selectEnvelopeVersion({ custodyLatched: true, requested: 2 }), { version: 2 });
});

test("explicit requests cannot cross the capability boundary", () => {
  assert.deepEqual(
    selectEnvelopeVersion({ requested: 2 }),
    { error: "envelope_v2_not_advertised", status: 409 },
  );
  assert.deepEqual(
    selectEnvelopeVersion({ requested: 1, advertisedV2: true }),
    { error: "envelope_downgrade_rejected", status: 409 },
  );
});

test("the cutover flag retires v1 fail-closed", () => {
  assert.deepEqual(selectEnvelopeVersion({ enforceV2Only: true, advertisedV2: true }), { version: 2 });
  assert.deepEqual(
    selectEnvelopeVersion({ enforceV2Only: true, requested: 1 }),
    { error: "envelope_v1_retired", status: 409 },
  );
});

test("anything that is not a version number is refused", () => {
  assert.deepEqual(
    selectEnvelopeVersion({ requested: 3 }),
    { error: "invalid_envelope_version", status: 400 },
  );
  assert.deepEqual(
    selectEnvelopeVersion({ requested: Number.NaN }),
    { error: "invalid_envelope_version", status: 400 },
  );
});
