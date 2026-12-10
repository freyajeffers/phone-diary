// Tests for the vendored PostgREST client.
//
// The client replaced a CDN-imported library, so what it has to keep is the
// library's contract: `{data, error}`, never a throw, and no provider detail
// leaking to a caller that only switches on `error`.
import assert from "node:assert/strict";
import test from "node:test";

import { createRestClient } from "./postgrest.js";

const projectUrl = "https://project.supabase.co";

/** @param {number} status @param {unknown} body */
function jsonResponse(status, body) {
  return new Response(body === undefined ? "" : JSON.stringify(body), {
    status,
    headers: { "content-type": "application/json" },
  });
}

test("an RPC is a POST with the caller's token and a JSON body", async () => {
  /** @type {{url: string, init: RequestInit} | null} */
  let seen = null;
  const client = createRestClient({
    url: `${projectUrl}/`,
    apiKey: "anon-key",
    authorization: "Bearer user-token",
    fetchImpl: async (url, init) => {
      seen = { url: String(url), init: /** @type {RequestInit} */ (init) };
      return jsonResponse(200, { canonical: "{}", sha256: "abc" });
    },
  });

  const result = await client.rpc("rpc_policy_canonical_v1", { p_device: "d1" });

  assert.deepEqual(result, { data: { canonical: "{}", sha256: "abc" }, error: null });
  assert.ok(seen);
  assert.equal(seen.url, `${projectUrl}/rest/v1/rpc/rpc_policy_canonical_v1`);
  assert.equal(seen.init.method, "POST");
  const headers = new Headers(seen.init.headers);
  assert.equal(headers.get("apikey"), "anon-key");
  assert.equal(headers.get("authorization"), "Bearer user-token");
  assert.equal(headers.get("content-type"), "application/json");
  assert.deepEqual(JSON.parse(String(seen.init.body)), { p_device: "d1" });
});

test("a PostgREST refusal becomes {data: null, error} with its code", async () => {
  const client = createRestClient({
    url: projectUrl,
    apiKey: "anon-key",
    fetchImpl: async () =>
      jsonResponse(403, { code: "PT403", message: "FORBIDDEN", details: null, hint: null }),
  });

  const result = await client.rpc("rpc_policy_canonical_v1", {});
  assert.equal(result.data, null);
  assert.equal(result.error?.code, "PT403");
  assert.equal(result.error?.message, "FORBIDDEN");
});

test("a transport failure never throws and never repeats the reason", async () => {
  const client = createRestClient({
    url: projectUrl,
    fetchImpl: async () => {
      throw new TypeError("getaddrinfo ENOTFOUND project.supabase.co");
    },
  });

  const result = await client.rpc("job_push_due_v1");
  assert.equal(result.data, null);
  assert.equal(result.error?.code, "PGRST000");
  assert.equal(result.error?.message, "rpc transport failed");
  assert.equal(String(result.error?.message).includes("getaddrinfo"), false);
});

test("a timeout is named as one", async () => {
  const client = createRestClient({
    url: projectUrl,
    fetchImpl: async () => {
      const error = new Error("signal timed out");
      error.name = "TimeoutError";
      throw error;
    },
  });

  const result = await client.rpc("job_push_due_v1");
  assert.equal(result.error?.message, "rpc timeout");
});

test("a non-JSON error page is reduced to its status", async () => {
  const client = createRestClient({
    url: projectUrl,
    fetchImpl: async () => new Response("<html>502 Bad Gateway</html>", { status: 502 }),
  });

  const result = await client.rpc("job_push_due_v1");
  assert.equal(result.data, null);
  assert.equal(result.error?.code, "PGRST000");
  assert.equal(result.error?.message, "rpc returned HTTP 502");
});

test("a name that is not a function name is refused before the request", async () => {
  let called = false;
  const client = createRestClient({
    url: projectUrl,
    fetchImpl: async () => {
      called = true;
      return jsonResponse(200, {});
    },
  });

  const result = await client.rpc("../v1/health", {});
  assert.equal(result.error?.code, "PGRST000");
  assert.equal(called, false);
});

test("a client without a project URL is a programming error", () => {
  assert.throws(() => createRestClient({ url: "" }), /project url/);
});
