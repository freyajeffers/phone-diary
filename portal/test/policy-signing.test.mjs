import assert from "node:assert/strict";
import test from "node:test";

import { requestPolicySignature } from "../src/lib/policy-signing.js";

const request = { device_id: "device-1", body: { rules: {} } };

const response = (status, body, json = true) => ({
  ok: status >= 200 && status < 300,
  status,
  async json() {
    if (!json) throw new Error("invalid JSON from test transport");
    return body;
  },
});

test("network failure becomes a stable retryable result", async () => {
  const result = await requestPolicySignature({
    url: "https://example.test/sign-policy",
    request,
    fetchImpl: async () => { throw new Error("socket details must not escape"); },
  });
  assert.deepEqual(result, { ok: false, reason: "unavailable" });
});

test("invalid JSON becomes a stable retryable result", async () => {
  const result = await requestPolicySignature({
    url: "https://example.test/sign-policy",
    request,
    fetchImpl: async () => response(502, null, false),
  });
  assert.deepEqual(result, { ok: false, reason: "unavailable" });
});

test("HTTP signing failures do not return backend text", async () => {
  const result = await requestPolicySignature({
    url: "https://example.test/sign-policy",
    request,
    fetchImpl: async () => response(400, { error: "SQL detail that must not reach the parent" }),
  });
  assert.deepEqual(result, { ok: false, reason: "rejected" });
});

test("a signed response is returned only when it contains a signature", async () => {
  const signed = { signature: "sig", key_id: "key-1", sha256: "hash" };
  const result = await requestPolicySignature({
    url: "https://example.test/sign-policy",
    request,
    fetchImpl: async () => response(200, signed),
  });
  assert.deepEqual(result, { ok: true, signed });
});
