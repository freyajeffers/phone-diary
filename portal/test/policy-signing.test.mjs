import assert from "node:assert/strict";
import test from "node:test";

import { digestMatches, requestPolicySignature, sha256Hex } from "../src/lib/policy-signing.js";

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
  const signed = { signature: "sig", key_id: "key-1", sha256: "hash", canonical: "{}" };
  const result = await requestPolicySignature({
    url: "https://example.test/sign-policy",
    request,
    fetchImpl: async () => response(200, signed),
  });
  assert.equal(result.ok, true);
  assert.deepEqual(result.signed, signed);
  assert.deepEqual(result.fields, { keyId: "key-1", sha256: "hash", canonical: "{}", bodySha256: "" });
});

test("an answer without key_id, sha256 or signature is refused", async () => {
  for (const incomplete of [
    { signature: "sig", sha256: "hash" },
    { signature: "sig", key_id: "key-1" },
    { key_id: "key-1", sha256: "hash" },
  ]) {
    const result = await requestPolicySignature({
      url: "https://example.test/sign-policy",
      request,
      fetchImpl: async () => response(200, incomplete),
    });
    assert.deepEqual(result, { ok: false, reason: "rejected" }, JSON.stringify(incomplete));
  }
});

test("the digest is checked against the bytes it names and the bytes submitted", async () => {
  const canonical = '{"rules":{}}';
  const bodySha256 = sha256Hex(canonical);
  const fields = (/** @type {any} */ over) => ({ sha256: "envelope-digest", canonical, bodySha256, ...over });

  assert.equal(digestMatches(fields({}), canonical), true);
  // The answer pairs one document's body digest with another's text.
  assert.equal(digestMatches(fields({ bodySha256: sha256Hex('{"rules":{"apps":[]}}') }), ""), false);
  // The body digest is not the submitted document's.
  assert.equal(digestMatches(fields({ bodySha256: "0".repeat(64) }), canonical), false);
  // A v2 answer signs the envelope canonical and the submitted body; the digest covers
  // the body, so the two need not be equal strings.
  assert.equal(
    digestMatches(
      fields({ canonical: '{"rules":{"apps":[]}}', bodySha256: sha256Hex('{"rules":{"apps":[]}}') }),
      '{"rules":{"apps":[]}}',
    ),
    true,
  );
  // The answer pairs an envelope canonical with a body digest it does not carry.
  assert.equal(digestMatches(fields({ canonical: '{"rules":{"apps":[]}}' }), '{"rules":{"apps":[]}}'), false);
  // A v1 shape: no canonical text and no body digest, so there is nothing to compare.
  assert.equal(digestMatches({ sha256: "envelope-digest", canonical: "", bodySha256: "" }, canonical), true);
});

// A publish that waits is worse than one that fails: the parent cannot tell a spinning
// form from a saved policy, and the phone keeps the limits she believes she replaced.
test("a signing call that never answers is abandoned, not waited on", async () => {
  const started = Date.now();
  const result = await requestPolicySignature({
    url: "https://example.test/sign-policy",
    request,
    timeoutMs: 25,
    fetchImpl: (_url, init) =>
      new Promise((_resolve, reject) => {
        // `AbortSignal.timeout`'s own timer does not hold the event loop open, so the
        // test holds it instead — otherwise the process exits before the deadline does.
        const keepAlive = setInterval(() => {}, 5);
        init.signal.addEventListener("abort", () => {
          clearInterval(keepAlive);
          reject(init.signal.reason);
        });
      }),
  });
  assert.deepEqual(result, { ok: false, reason: "timeout" });
  assert.ok(Date.now() - started < 2000, "the bound is the timeout's, not the transport's");
});

test("a transport that reports its own timeout is a timeout, not an outage", async () => {
  const result = await requestPolicySignature({
    url: "https://example.test/sign-policy",
    request,
    fetchImpl: async () => {
      throw new DOMException("The operation was aborted due to timeout", "TimeoutError");
    },
  });
  assert.deepEqual(result, { ok: false, reason: "timeout" });
});

test("every signing call carries a deadline", async () => {
  let seen = null;
  await requestPolicySignature({
    url: "https://example.test/sign-policy",
    request,
    fetchImpl: async (_url, init) => {
      seen = init;
      return response(200, { signature: "sig" });
    },
  });
  assert.ok(seen?.signal instanceof AbortSignal, "the request must be cancelable");
});
