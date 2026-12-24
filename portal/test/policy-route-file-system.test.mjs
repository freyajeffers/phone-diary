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
const { sha256Hex } = await import("../src/lib/policy-signing.js");
const { csrfGuard, parseFormBody } = await import("../src/routes/middleware.js");

const FAMILY = "family-1";
const DEVICE = "device-1";
// A token this instance signed: a made-up string would be refused by the guard for the
// wrong reason, and the test would pass on a lie.
const CSRF = newCsrfToken();

/**
 * The canonical form the fake database returns, and its digest.
 *
 * The route compares what sign-policy says it signed against this, so the stand-in has
 * to be a real function of the body and a real digest of its text -- a constant would
 * make the mismatch test pass without proving the comparison happened. The digest is
 * the signing module's own `sha256Hex`, imported below with the route, so the test and
 * the check cannot use two different hashes.
 */
const canonicalOf = (/** @type {any} */ body) => JSON.stringify(body);
const digestOf = sha256Hex;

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
        gte: () => chain,
        order: () => chain,
        limit: () => chain,
        // PostgREST's builder is a thenable: a query without `maybeSingle` is awaited
        // directly, and the policy route does exactly that for the usage list.
        then: (resolve) => Promise.resolve({ data: [], error: null }).then(resolve),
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
      if (name === "rpc_policy_canonical_v1") {
        return { data: { canonical: canonicalOf(args.p_body), sha256: digestOf(canonicalOf(args.p_body)) }, error: null };
      }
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
 * thing this test cannot make, and everything around it is real. The stand-in answers the
 * way the real function does -- with the canonical bytes of the body it was asked to sign
 * and their digest -- so the portal's own check of that answer is exercised rather than
 * bypassed. `signAnswer` overrides one field, for the tests that publish a signature over
 * something other than the policy.
 */
async function publish(client, fields, { signAnswer = (answer) => answer } = {}) {
  const previousFetch = globalThis.fetch;
  globalThis.fetch = async (_url, init) => {
    const sent = JSON.parse(String(init?.body ?? "{}"));
    const canonical = canonicalOf(sent.body);
    return new Response(
      JSON.stringify(
        signAnswer({
          signature: "sig",
          key_id: "key-1",
          sha256: digestOf(`PD_POLICY_V1\u0000${canonical}`),
          body_sha256: digestOf(canonical),
          canonical,
          envelope_version: 2,
          expected_revision: 2,
          signed_payload: Buffer.from(`PD_POLICY_V1\u0000${canonical}`).toString("base64"),
        }),
      ),
      { status: 200 },
    );
  };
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

// R9-PT-08: the answer names a key id, a digest and the bytes it covers. A signature
// over a different document must not be written, even though everything about it is
// well-formed -- the body digest is what ties the two together.
test("a signature whose digest is not the policy's is refused, not published", async () => {
  const client = fakeClient({ revisionBody: { rules: { collection: { required: ["usage"] } } } });
  const response = await publish(client, [["require_category", "collection_9"]], {
    signAnswer: (answer) => ({ ...answer, body_sha256: digestOf('{"some":"other document"}') }),
  });
  assert.equal(response.status, 400, "the form comes back with a sentence, not a redirect");
  const body = await response.text();
  assert.match(body, /Nothing was published/);
  assert.equal(
    client.rpcCalls.find((call) => call.name === "rpc_publish_policy_v2"),
    undefined,
    "nothing reached the publish RPC",
  );
});

test("an answer missing its key id is refused, not published", async () => {
  const client = fakeClient({ revisionBody: { rules: { collection: { required: ["usage"] } } } });
  const response = await publish(client, [["require_category", "collection_9"]], {
    signAnswer: ({ key_id: _keyId, ...rest }) => rest,
  });
  assert.equal(response.status, 400);
  assert.equal(
    client.rpcCalls.find((call) => call.name === "rpc_publish_policy_v2"),
    undefined,
    "nothing reached the publish RPC",
  );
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
