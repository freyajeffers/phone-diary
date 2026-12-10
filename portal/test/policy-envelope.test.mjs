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

test("a v1 publish sends the body and the caller's expected revision", () => {
  const request = publishRequest({ deviceId: DEVICE, expectedRevision: 3, body: BODY, signed: v1Signed });
  assert.equal(request.rpc, "rpc_publish_policy_v1");
  assert.equal(request.boundRevision, null);
  assert.deepEqual(request.args, {
    p_device: DEVICE,
    p_expected_revision: 3,
    p_body: BODY,
    p_signature: v1Signed.signature,
    p_signing_key_id: v1Signed.key_id,
  });
});

test("a v2 publish uses the revision the envelope named, not the form's", () => {
  const request = publishRequest({ deviceId: DEVICE, expectedRevision: 3, body: BODY, signed: v2Signed });
  assert.equal(request.rpc, "rpc_publish_policy_v2");
  assert.equal(request.boundRevision, 7);
  assert.equal(request.args.p_expected_revision, 7);
  assert.equal(request.args.p_envelope_version, 2);
  assert.equal(request.args.p_signed_payload, v2Signed.signed_payload);
  assert.equal(request.args.p_signing_key_id, v2Signed.key_id);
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

test("a v1 authorization keeps its four fields", () => {
  assert.deepEqual(unenrollAuthorization(v1Signed), {
    key_id: v1Signed.key_id,
    canonical: v1Signed.canonical,
    signature: v1Signed.signature,
    sha256: v1Signed.sha256,
  });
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
