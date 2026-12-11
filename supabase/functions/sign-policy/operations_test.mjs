// Tests for the request vocabulary of sign-policy (R12-CR-08).
//
// The defect being closed was a fall-through: a request with an unrecognised
// `operation` was signed as a policy. These cases pin that the only two
// operations are accepted, that a typo refuses, and that each operation's own
// fields are required — a refusal the function reaches before it reads a key.
import assert from "node:assert/strict";
import test from "node:test";

import { OPERATIONS, parseSignRequest } from "./operations.js";

const DEVICE = "11111111-1111-4111-8111-111111111111";
const COMMAND = "33333333-3333-4333-8333-333333333333";

test("the vocabulary is exactly two operations", () => {
  assert.deepEqual([...OPERATIONS], ["publish_policy", "unenroll_device_owner"]);
});

test("a request that names no operation is a policy publish", () => {
  const parsed = parseSignRequest({ device_id: DEVICE, body: { revision: 1 } });
  assert.equal(parsed.ok, true);
  assert.equal(parsed.ok && parsed.value.operation, "publish_policy");
});

test("an unknown operation is refused, not signed as a policy", () => {
  for (const operation of ["publish", "unenroll", "delete_family", "", 7, {}]) {
    const parsed = parseSignRequest({ operation, device_id: DEVICE, body: { a: 1 } });
    assert.equal(parsed.ok, false, `${JSON.stringify(operation)} must refuse`);
    assert.equal(parsed.ok === false && parsed.error, "unknown_operation");
    assert.equal(parsed.ok === false && parsed.status, 400);
  }
});

test("a publish needs a device and an object body", () => {
  assert.deepEqual(parseSignRequest(null), { ok: false, status: 400, error: "invalid_request" });
  assert.deepEqual(parseSignRequest("x"), { ok: false, status: 400, error: "invalid_request" });
  assert.deepEqual(
    parseSignRequest({ operation: "publish_policy", body: {} }),
    { ok: false, status: 400, error: "device_id_required" },
  );
  assert.deepEqual(
    parseSignRequest({ operation: "publish_policy", device_id: "not-a-uuid", body: {} }),
    { ok: false, status: 400, error: "device_id_required" },
  );
  for (const body of [undefined, null, [], "policy"]) {
    assert.deepEqual(
      parseSignRequest({ operation: "publish_policy", device_id: DEVICE, body }),
      { ok: false, status: 400, error: "body_required" },
    );
  }
});

test("an unenrollment needs a command, a known kind and a bounded ttl", () => {
  const base = {
    operation: "unenroll_device_owner",
    device_id: DEVICE,
    command_id: COMMAND,
    kind: "unenroll_device_owner",
    ttl_seconds: 600,
  };
  const parsed = parseSignRequest(base);
  assert.equal(parsed.ok, true);
  assert.equal(parsed.ok && parsed.value.operation, "unenroll_device_owner");

  assert.equal(parseSignRequest({ ...base, command_id: "nope" }).ok, false);
  assert.equal(parseSignRequest({ ...base, kind: "pause" }).ok, false);
  assert.equal(parseSignRequest({ ...base, kind: "UNENROLL_DEVICE_OWNER" }).ok, true);
  assert.equal(parseSignRequest({ ...base, ttl_seconds: 59 }).ok, false);
  assert.equal(parseSignRequest({ ...base, ttl_seconds: 86_401 }).ok, false);
  assert.equal(parseSignRequest({ ...base, ttl_seconds: 600.5 }).ok, false);
  assert.equal(parseSignRequest({ ...base, ttl_seconds: "600" }).ok, false);
});

test("a requested envelope version is carried through as a number", () => {
  const parsed = parseSignRequest({
    operation: "publish_policy",
    device_id: DEVICE,
    body: {},
    envelope_version: 2,
  });
  assert.equal(parsed.ok && parsed.value.envelope_version, 2);
  const absent = parseSignRequest({ operation: "publish_policy", device_id: DEVICE, body: {} });
  assert.equal(absent.ok && absent.value.envelope_version, null);
});
