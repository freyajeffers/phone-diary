import assert from "node:assert/strict";
import test from "node:test";

process.env.PORTAL_SUPABASE_URL = process.env.PORTAL_SUPABASE_URL || "http://127.0.0.1:54321";
process.env.PORTAL_SUPABASE_ANON_KEY = process.env.PORTAL_SUPABASE_ANON_KEY || "test-anon-key";

const { Hono } = await import("hono");
const { config } = await import("../src/env.js");
const { postDeviceCapture } = await import("../src/routes/device-data.js");

const FAMILY = "family-1";
const DEVICE = "device-1";
const CSRF = "csrf-value";

// The signing function emits v2 only (Wave S0-2B): the revision it binds is the one the
// publish must be made against, and the signed bytes travel with the signature.
const signedV2 = {
  signature: "sig",
  key_id: "key-1",
  sha256: "hash",
  envelope_version: 2,
  expected_revision: 2,
  signed_payload: Buffer.from("PD_POLICY_V1\u0000{}").toString("base64"),
};

function fakeClient({ revision = null } = {}) {
  const rpcCalls = [];
  const client = {
    rpcCalls,
    from(table) {
      const chain = {
        select: () => chain,
        eq: () => chain,
        order: () => chain,
        limit: () => chain,
        maybeSingle: async () => ({
          data: table === "devices"
            ? { id: DEVICE, family_id: FAMILY, nickname: "Phone" }
            : table === "policies"
              ? { current_revision: revision?.revision ?? 0 }
              : revision,
          error: null,
        }),
      };
      return chain;
    },
    async rpc(name, args) {
      rpcCalls.push({ name, args });
      return { data: {}, error: null };
    },
  };
  return client;
}

function appFor(client) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("client", client);
    c.set("family", { id: FAMILY, name: "Family" });
    c.set("session", { email: "parent@example.test", access_token: "session-token" });
    c.set("formBody", new URLSearchParams(await c.req.text()));
    await next();
  });
  app.post("/f/:familyId/devices/:deviceId/capture", postDeviceCapture);
  return app;
}

async function postForm(app, fields) {
  return app.request(`/f/${FAMILY}/devices/${DEVICE}/capture`, {
    method: "POST",
    headers: {
      "Content-Type": "application/x-www-form-urlencoded",
      Cookie: `${config.csrfCookie}=${CSRF}`,
    },
    body: new URLSearchParams(fields).toString(),
  });
}

test("a signed-policy block publishes and applies instead of writing the projection row", async () => {
  const previousFetch = globalThis.fetch;
  globalThis.fetch = async () => new Response(JSON.stringify(signedV2), { status: 200 });
  try {
    const client = fakeClient({
      revision: {
        revision: 2,
        body: { rules: { capture: { blocked_apps: [] } } },
      },
    });
    const response = await postForm(appFor(client), {
      csrf: CSRF, action: "block", package: "com.example.game", expected_revision: "2",
    });
    assert.equal(response.status, 303);
    assert.match(response.headers.get("location"), /notice=capture-saved/);
    assert.deepEqual(client.rpcCalls.map((call) => call.name), [
      "rpc_list_parent_keys_v1",
      "rpc_publish_policy_v2",
      "rpc_apply_capture_blocks_v1",
    ]);
    const publish = client.rpcCalls.find((call) => call.name === "rpc_publish_policy_v2");
    assert.equal(publish.args.p_body.rules.capture.blocked_apps[0], "com.example.game");
    // The revision the envelope named is the one it is published against.
    assert.equal(publish.args.p_expected_revision, 2);
    assert.equal(publish.args.p_envelope_version, 2);
  } finally {
    globalThis.fetch = previousFetch;
  }
});

test("without a signed policy the legacy direct projection write remains available", async () => {
  const client = fakeClient();
  const response = await postForm(appFor(client), {
    csrf: CSRF, action: "block", package: "com.example.game",
  });
  assert.equal(response.status, 303);
  assert.deepEqual(client.rpcCalls.map((call) => call.name), ["rpc_block_app_v1"]);
});

test("an already-applied block still reconciles the projection", async () => {
  const previousFetch = globalThis.fetch;
  globalThis.fetch = async () => new Response(JSON.stringify(signedV2), { status: 200 });
  try {
    const client = fakeClient({
      revision: {
        revision: 2,
        body: { rules: { capture: { blocked_apps: ["com.example.game"] } } },
      },
    });
    const response = await postForm(appFor(client), {
      csrf: CSRF, action: "block", package: "com.example.game", expected_revision: "2",
    });
    assert.equal(response.status, 303);
    assert.deepEqual(client.rpcCalls.map((call) => call.name), [
      "rpc_list_parent_keys_v1",
      "rpc_apply_capture_blocks_v1",
    ]);
  } finally {
    globalThis.fetch = previousFetch;
  }
});
