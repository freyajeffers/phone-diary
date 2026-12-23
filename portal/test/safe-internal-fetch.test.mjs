import assert from "node:assert/strict";
import test from "node:test";

import { safeInternalFetch } from "../src/lib/safe-internal-fetch.js";

test("safeInternalFetch refuses redirects and supplies a deadline", async () => {
  let received;
  const response = await safeInternalFetch("https://internal.example.test/endpoint", {
    fetchImpl: async (_url, init) => {
      received = init;
      return new Response("ok");
    },
    timeoutMs: 2500,
  });
  assert.equal(response.status, 200);
  assert.equal(received.redirect, "error");
  assert.ok(received.signal instanceof AbortSignal);
  assert.equal(received.signal.aborted, false);
});

test("safeInternalFetch preserves caller cancellation alongside its deadline", async () => {
  const controller = new AbortController();
  let received;
  await safeInternalFetch("https://internal.example.test/endpoint", {
    fetchImpl: async (_url, init) => {
      received = init.signal;
      return new Response("ok");
    },
    signal: controller.signal,
    timeoutMs: 2500,
  });
  assert.notEqual(received, controller.signal);
  controller.abort();
  assert.equal(received.aborted, true);
});
