import assert from "node:assert/strict";
import test from "node:test";
import { drainScreenshotDeletions } from "./screenshots.js";

const PATH_A = "11111111-1111-4111-8111-111111111111/22222222-2222-4222-8222-222222222222/33333333-3333-4333-8333-333333333333.webp";
const PATH_B = "11111111-1111-4111-8111-111111111111/22222222-2222-4222-8222-222222222222/44444444-4444-4444-8444-444444444444.webp";

test("drainScreenshotDeletions claims paths, deletes via Storage API, and marks completed", async () => {
  const rpcCalls = [];
  const fetchCalls = [];
  const db = {
    async rpc(name, args) {
      rpcCalls.push({ name, args });
      if (name === "job_claim_screenshot_deletions_v1") {
        return { data: [PATH_A, PATH_B, "../escape.webp"], error: null };
      }
      return { data: 2, error: null };
    },
  };
  const fetchImpl = async (url, init) => {
    fetchCalls.push({ url, init });
    return new Response("[]", { status: 200 });
  };

  const result = await drainScreenshotDeletions({
    db,
    storageBaseUrl: "http://127.0.0.1:54321/",
    serviceKey: "svc-key",
    fetchImpl,
  });

  assert.deepEqual(result, { claimed: 2, deleted: 2, failed: 0 });
  assert.equal(fetchCalls.length, 1);
  assert.equal(fetchCalls[0].url, "http://127.0.0.1:54321/storage/v1/object/screen-screenshots");
  assert.equal(fetchCalls[0].init.method, "DELETE");
  assert.deepEqual(JSON.parse(fetchCalls[0].init.body), { prefixes: [PATH_A, PATH_B] });
  assert.deepEqual(rpcCalls, [
    { name: "job_claim_screenshot_deletions_v1", args: { p_limit: 200 } },
    { name: "job_complete_screenshot_deletions_v1", args: { p_paths: [PATH_A, PATH_B] } },
  ]);
});

test("drainScreenshotDeletions leaves paths queued when Storage API returns 500", async () => {
  const rpcCalls = [];
  const db = {
    async rpc(name, args) {
      rpcCalls.push({ name, args });
      if (name === "job_claim_screenshot_deletions_v1") {
        return { data: [PATH_A], error: null };
      }
      return { data: 0, error: null };
    },
  };
  const fetchImpl = async () => new Response("err", { status: 500 });

  const result = await drainScreenshotDeletions({
    db,
    storageBaseUrl: "http://127.0.0.1:54321",
    serviceKey: "svc-key",
    fetchImpl,
  });

  assert.deepEqual(result, { claimed: 1, deleted: 0, failed: 1 });
  assert.equal(rpcCalls.length, 1);
});

test("drainScreenshotDeletions returns zero counts cleanly when queue is empty", async () => {
  const db = {
    async rpc() {
      return { data: [], error: null };
    },
  };
  const result = await drainScreenshotDeletions({
    db,
    storageBaseUrl: "http://127.0.0.1:54321",
    serviceKey: "svc-key",
    fetchImpl: async () => {
      throw new Error("should not call fetch");
    },
  });
  assert.deepEqual(result, { claimed: 0, deleted: 0, failed: 0 });
});
