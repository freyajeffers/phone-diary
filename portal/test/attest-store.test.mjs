import assert from "node:assert/strict";
import test from "node:test";

import {
  createAttestationStore,
  createMemoryAttestationStore,
} from "../src/lib/attest-store.js";

const ANON_KEY = "anon-key-for-tests";

/** Records the request so the contract with the RPC is pinned, not just its result. */
function recorder({ status = 200, body = true } = {}) {
  /** @type {{url?: string, init?: any}[]} */
  const calls = [];
  const fetchImpl = async (url, init) => {
    calls.push({ url: String(url), init });
    return {
      ok: status >= 200 && status < 300,
      status,
      json: async () => body,
    };
  };
  return { calls, fetchImpl };
}

test("a fresh identifier is burned exactly once", async () => {
  const { calls, fetchImpl } = recorder({ body: true });
  const store = createAttestationStore({
    supabaseUrl: "http://127.0.0.1:54321/",
    anonKey: ANON_KEY,
    fetchImpl,
  });

  assert.equal(await store.burnChallenge("jti-1", "2026-12-10T10:10:00.000Z"), "burned");
  assert.equal(calls.length, 1);
  assert.equal(calls[0].url, "http://127.0.0.1:54321/rest/v1/rpc/rpc_attestation_challenge_burn_v1");
  assert.equal(calls[0].init.method, "POST");
  assert.equal(calls[0].init.headers["apikey"], ANON_KEY);
  assert.equal(calls[0].init.headers["authorization"], `Bearer ${ANON_KEY}`);
  assert.deepEqual(JSON.parse(calls[0].init.body), {
    p_jti: "jti-1",
    p_expires_at: "2026-12-10T10:10:00.000Z",
  });
});

test("the database saying 'already there' is a replay, not a failure", async () => {
  const { fetchImpl } = recorder({ body: false });
  const store = createAttestationStore({ supabaseUrl: "http://x", anonKey: ANON_KEY, fetchImpl });
  assert.equal(await store.burnChallenge("jti-1", "2026-12-10T10:10:00.000Z"), "replay");
});

test("an unreachable or misbehaving store fails closed", async () => {
  const failing = createAttestationStore({
    supabaseUrl: "http://x",
    anonKey: ANON_KEY,
    fetchImpl: async () => ({ ok: false, status: 500, json: async () => null }),
  });
  assert.equal(await failing.burnChallenge("jti-1", "x"), "unavailable");

  const odd = createAttestationStore({
    supabaseUrl: "http://x",
    anonKey: ANON_KEY,
    fetchImpl: async () => ({ ok: true, status: 200, json: async () => ({ ok: true }) }),
  });
  assert.equal(await odd.burnChallenge("jti-1", "x"), "unavailable");

  const throws = createAttestationStore({
    supabaseUrl: "http://x",
    anonKey: ANON_KEY,
    fetchImpl: async () => {
      throw new Error("ECONNREFUSED");
    },
  });
  assert.equal(await throws.burnChallenge("jti-1", "x"), "unavailable");

  const unconfigured = createAttestationStore({ supabaseUrl: "http://x", anonKey: "" });
  assert.equal(await unconfigured.burnChallenge("jti-1", "x"), "unavailable");

  assert.equal(await unconfigured.burnChallenge("", "x"), "unavailable");
});

test("a hanging store is abandoned rather than holding the enrollment open", async () => {
  const store = createAttestationStore({
    supabaseUrl: "http://x",
    anonKey: ANON_KEY,
    timeoutMs: 5,
    fetchImpl: (_url, init) =>
      new Promise((_resolve, reject) => {
        init.signal.addEventListener("abort", () => {
          const error = new Error("aborted");
          error.name = "AbortError";
          reject(error);
        });
      }),
  });
  assert.equal(await store.burnChallenge("jti-1", "x"), "unavailable");
});

test("the in-process store behaves like the real one, for tests", async () => {
  const store = createMemoryAttestationStore();
  assert.equal(await store.burnChallenge("a"), "burned");
  assert.equal(await store.burnChallenge("a"), "replay");
  assert.equal(await store.burnChallenge("b"), "burned");
  store.forget("a");
  assert.equal(await store.burnChallenge("a"), "burned");
});
