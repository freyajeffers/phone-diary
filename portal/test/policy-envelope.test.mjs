// The envelope-version decision on the portal side.
//
// Two routes publish a signature the server produced, and both used to assume a
// single shape. These cases pin what each version sends and — more importantly —
// that a v2 signature is published against the revision it named rather than the
// one the form carried.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";

import {
  envelopeVersionOf,
  publishRequest,
  queueDigest,
  unenrollAuthorization,
} from "../src/lib/policy-envelope.js";

const DEVICE = "11111111-1111-4111-8111-111111111111";
const BODY = { rules: { apps: [], exceptions: [{ kind: "emergency_calling" }] } };

const v1Signed = {
  key_id: "local-dev-1",
  canonical: JSON.stringify(BODY),
  signature: "s".repeat(64),
  sha256: "a".repeat(64),
};

const v2Signed = {
  ...v1Signed,
  envelope_version: 2,
  domain: "PD_POLICY_V1",
  expected_revision: 7,
  signed_payload: "UERfUE9MSUNZX1YxAA==",
};

test("a signature without a version is a v1 signature", () => {
  assert.equal(envelopeVersionOf(null), 1);
  assert.equal(envelopeVersionOf({}), 1);
  assert.equal(envelopeVersionOf({ envelope_version: 1 }), 1);
  assert.equal(envelopeVersionOf({ envelope_version: 2 }), 2);
  assert.equal(envelopeVersionOf({ envelope_version: "2" }), 1);
});

test("a v1 signature is refused now that the signing function is v2 only", () => {
  // The signature would otherwise be published as a v1 revision, which no phone applies
  // any more — a publish that looks successful and freezes the child's limits.
  assert.throws(
    () => publishRequest({ deviceId: DEVICE, expectedRevision: 3, body: BODY, signed: v1Signed }),
    /retired v1 envelope/,
  );
  assert.throws(
    () =>
      publishRequest({
        deviceId: DEVICE,
        expectedRevision: 3,
        body: BODY,
        signed: v1Signed,
        cosignature: { parent_key_id: "k", scheme: "ed25519", signature_b64: "sig" },
      }),
    /retired v1 envelope/,
  );
});

test("a v2 publish sends the form revision while retaining the envelope binding", () => {
  const request = publishRequest({ deviceId: DEVICE, expectedRevision: 3, body: BODY, signed: v2Signed });
  assert.equal(request.rpc, "rpc_publish_policy_v2");
  assert.equal(request.boundRevision, 7);
  assert.equal(request.args.p_expected_revision, 3);
  assert.equal(request.args.p_envelope_version, 2);
  assert.equal(request.args.p_signed_payload, v2Signed.signed_payload);
  assert.equal(request.args.p_signing_key_id, v2Signed.key_id);
});

test("a stale form reaches the optimistic lock instead of being silently rebased", () => {
  const request = publishRequest({ deviceId: DEVICE, expectedRevision: 3, body: BODY, signed: v2Signed });
  assert.notEqual(request.args.p_expected_revision, request.boundRevision);
});

test("a v2 signature that cannot say what it was bound to is refused", () => {
  for (const broken of [
    { ...v2Signed, expected_revision: undefined },
    { ...v2Signed, expected_revision: "7" },
    { ...v2Signed, expected_revision: -1 },
    { ...v2Signed, signed_payload: "" },
    { ...v2Signed, signed_payload: undefined },
  ]) {
    assert.throws(
      () => publishRequest({ deviceId: DEVICE, expectedRevision: 0, body: BODY, signed: broken }),
      /v2 envelope/,
    );
  }
});

test("publishing without a signature or key id is refused before any call", () => {
  assert.throws(
    () => publishRequest({ deviceId: DEVICE, expectedRevision: 0, body: BODY, signed: null }),
    /signed envelope/,
  );
  assert.throws(
    () => publishRequest({ deviceId: DEVICE, expectedRevision: 0, body: BODY, signed: { ...v1Signed, key_id: "" } }),
    /key id/,
  );
});

test("a v1 authorization is refused now that the signing function is v2 only", () => {
  assert.throws(() => unenrollAuthorization(v1Signed), /retired v1 authorization/);
});

test("a v2 authorization names its domain and carries the signed bytes", () => {
  const signed = {
    ...v2Signed,
    domain: "PD_UNENROLL_V1",
    signed_payload: "UERfVU5FTlJPTExfVjEA",
  };
  assert.deepEqual(unenrollAuthorization(signed), {
    key_id: signed.key_id,
    canonical: signed.canonical,
    signature: signed.signature,
    sha256: signed.sha256,
    envelope_version: 2,
    domain: "PD_UNENROLL_V1",
    signed_payload: signed.signed_payload,
  });
});

test("a v2 authorization carries the prepared canonical the parent signed when the function supplies it", () => {
  const prepared = '{"command_id":"c","expires_at":"2026-12-01T20:00:00.123456+00:00"}';
  const signed = {
    ...v2Signed,
    domain: "PD_UNENROLL_V1",
    signed_payload: "UERfVU5FTlJPTExfVjEA",
    prepared_canonical: prepared,
  };
  assert.equal(unenrollAuthorization(signed).prepared_canonical, prepared);
  assert.equal(
    "prepared_canonical" in unenrollAuthorization({ ...signed, prepared_canonical: "" }),
    false,
    "an absent or empty field is not carried as one",
  );
});

test("the queued digest is the prepared canonical's, which is what the parent signed", () => {
  const preparedDigest = "e".repeat(64);
  const signed = {
    authorization: { sha256: "f".repeat(64) },
    bodySha256: preparedDigest,
  };
  assert.equal(
    queueDigest(signed),
    preparedDigest,
    "the queue trigger compares this against base64url(sha256(prepared canonical))",
  );
  assert.equal(
    queueDigest({ authorization: { sha256: "f".repeat(64) } }),
    "f".repeat(64),
    "a response with no separate body digest falls back to the authorization's own hash",
  );
  assert.equal(queueDigest({ authorization: {} }), "", "and an absent digest is empty, never undefined");
  assert.equal(queueDigest(null), "", "a missing response does not throw");
});

test("a v2 authorization in the wrong domain, or without bytes, is refused", () => {
  assert.throws(
    () => unenrollAuthorization({ ...v2Signed, domain: "PD_POLICY_V1" }),
    /unenrollment domain/,
  );
  assert.throws(
    () => unenrollAuthorization({ ...v2Signed, domain: "PD_UNENROLL_V1", signed_payload: "" }),
    /v2 authorization/,
  );
  assert.throws(
    () => unenrollAuthorization({ ...v1Signed, signature: "" }),
    /incomplete authorization/,
  );
});

// --- the routes actually use this module --------------------------------
test("both routes go through the shared decision", () => {
  const policyRoute = readFileSync(new URL("../src/routes/policy.js", import.meta.url), "utf8");
  const commandsRoute = readFileSync(new URL("../src/routes/commands.js", import.meta.url), "utf8");

  assert.match(policyRoute, /publishRequest\(\{/, "the policy route builds its publish call here");
  assert.doesNotMatch(
    policyRoute,
    /db\.rpc\("rpc_publish_policy_v1"/,
    "and does not hardcode the v1 RPC",
  );
  assert.match(commandsRoute, /unenrollAuthorization\(/, "the commands route builds its authorization here");
});
