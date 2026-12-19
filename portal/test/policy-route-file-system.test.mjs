// @ts-check
// The policy editor's POST, for the collection toggles.
//
// The `file_system` switch is the ninth of the collection switches, and the one an
// earlier suite could not see end to end: the view tests assert the markup, and
// `policyFromEditorFields` is tested as a pure function, but nothing drove the real
// handler with the real CSRF guard and read what it would have published. This does:
// a saved policy requires `file_system`, the advanced form posts its token, and the
// body handed to the signing/publish path carries the exact category string.

import assert from "node:assert/strict";
import test from "node:test";

process.env.PORTAL_SUPABASE_URL = process.env.PORTAL_SUPABASE_URL || "http://127.0.0.1:54321";
process.env.PORTAL_SUPABASE_ANON_KEY = process.env.PORTAL_SUPABASE_ANON_KEY || "test-anon-key";

const { Hono } = await import("hono");
const { config } = await import("../src/env.js");
const { postPolicy } = await import("../src/routes/policy.js");
const { newCsrfToken } = await import("../src/lib/csrf.js");
const { csrfGuard, parseFormBody } = await import("../src/routes/middleware.js");

const FAMILY = "family-1";
const DEVICE = "device-1";
// A token this instance signed: a made-up string would be refused by the guard for the
// wrong reason, and the test would pass on a lie.
const CSRF = newCsrfToken();

/**
 * A Supabase client with the shapes the handler reads, and the signing service's answer.
 *
 * `rpcCalls` is what the test asserts on: a publish that never reached the RPC is a form
 * that said it saved.
 */
function fakeClient({ revisionBody: body = {} } = {}) {
  const rpcCalls = [];
  const client = {
    rpcCalls,
    from(table) {
      const chain = {
        select: () => chain,
        eq: () => chain,
        order: () => chain,
        limit: () => chain,
        maybeSingle: async () => {
          if (table === "devices") {
            return { data: { id: DEVICE, family_id: FAMILY, nickname: "Phone", info: {} }, error: null };
          }
          if (table === "policies") {
            return { data: { id: "policy-1", current_revision: 2 }, error: null };
          }
          if (table === "policy_revisions") {
            return {
              data: { revision: 2, body, published_at: "2026-12-19T00:00:00Z", signing_key_id: "key-1" },
              error: null,
            };
          }
          return { data: null, error: null };
        },
      };
      return chain;
    },
    async rpc(name, args) {
      rpcCalls.push({ name, args });
      if (name === "rpc_publish_policy_v2") return { data: { revision: 3 }, error: null };
      return { data: {}, error: null };
    },
  };
  return client;
}

/** The app the route is mounted in, with the real body parser and CSRF guard. */
function appFor(client) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("client", client);
    c.set("family", { id: FAMILY, name: "Family" });
    c.set("session", { email: "parent@example.test", access_token: "session-token" });
    await next();
  });
  app.use("*", parseFormBody);
  app.use("*", csrfGuard);
  app.post("/f/:familyId/devices/:deviceId/policy", postPolicy);
  return app;
}

/**
 * Post the advanced form and publish through the signing service.
 *
 * `globalThis.fetch` stands in for sign-policy: the portal's own signing call is the one
 * thing this test cannot make, and everything around it is real.
 */
async function publish(client, fields) {
  const previousFetch = globalThis.fetch;
  globalThis.fetch = async () =>
    new Response(
      JSON.stringify({
        signature: "sig",
        key_id: "key-1",
        sha256: "hash",
        envelope_version: 2,
        expected_revision: 2,
        signed_payload: Buffer.from("PD_POLICY_V1\u0000{}").toString("base64"),
      }),
      { status: 200 },
    );
  try {
    const form = new URLSearchParams(fields);
    form.set("csrf", CSRF);
    form.set("mode", "editor");
    form.set("section", "advanced");
    form.set("expected_revision", "2");
    return await appFor(client).request(`/f/${FAMILY}/devices/${DEVICE}/policy`, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded", Cookie: `${config.csrfCookie}=${CSRF}` },
      body: form.toString(),
    });
  } finally {
    globalThis.fetch = previousFetch;
  }
}

test("the file_system switch's token is published as the exact policy category", async () => {
  const client = fakeClient({ revisionBody: { rules: { collection: { required: ["usage"] } } } });
  const response = await publish(client, [
    ["require_category", "collection_1"],
    ["require_category", "collection_9"],
  ]);
  assert.equal(response.status, 303);
  assert.match(response.headers.get("location") ?? "", /ok=published/);
  const publishCall = client.rpcCalls.find((call) => call.name === "rpc_publish_policy_v2");
  assert.ok(publishCall, "the signed revision reached the publish RPC");
  assert.deepEqual(publishCall.args.p_body.rules.collection.required, ["usage", "file_system"]);
});

test("a form that does not carry the token drops file_system instead of keeping it", async () => {
  const client = fakeClient({ revisionBody: { rules: { collection: { required: ["usage", "file_system"] } } } });
  const response = await publish(client, [["require_category", "collection_1"]]);
  assert.equal(response.status, 303);
  const publishCall = client.rpcCalls.find((call) => call.name === "rpc_publish_policy_v2");
  assert.ok(publishCall, "the cleared selection still publishes");
  assert.deepEqual(publishCall.args.p_body.rules.collection.required, ["usage"]);
});

test("a form without the session's csrf token changes nothing", async () => {
  const client = fakeClient();
  const form = new URLSearchParams([
    ["require_category", "collection_9"],
    ["mode", "editor"],
    ["section", "advanced"],
    ["csrf", "not-the-token"],
  ]);
  const response = await appFor(client).request(`/f/${FAMILY}/devices/${DEVICE}/policy`, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded", Cookie: `${config.csrfCookie}=${CSRF}` },
    body: form.toString(),
  });
  // The guard answers with the page the parent was using and a sentence, not a publish:
  // nothing is signed, nothing reaches the database. A stale token on the advanced form
  // returns to the advanced editor, not to the limits page.
  assert.equal(response.status, 303);
  assert.match(response.headers.get("location") ?? "", /\/policy\/advanced\?error=session$/);
  assert.deepEqual(client.rpcCalls, []);
});
