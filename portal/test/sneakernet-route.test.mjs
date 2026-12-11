import assert from "node:assert/strict";
import test from "node:test";

import { sealBundle } from "../src/lib/sneakernet.js";

// The route reads the CSRF cookie name from configuration, so the value is pinned before
// the module is imported (the same shape as the attestation route test).
process.env.PORTAL_SUPABASE_URL = process.env.PORTAL_SUPABASE_URL || "http://127.0.0.1:54321";
process.env.PORTAL_SUPABASE_ANON_KEY = process.env.PORTAL_SUPABASE_ANON_KEY || "test-anon-key";

const { Hono } = await import("hono");
const { postSneakernetEvents, postSneakernetPolicy } = await import("../src/routes/sneakernet.js");
const { config } = await import("../src/env.js");
const { newCsrfToken } = await import("../src/lib/csrf.js");
const { csrfGuard, parseFormBody } = await import("../src/routes/middleware.js");

const FAMILY = "family-1";
const DEVICE = "device-1";
// A token this instance signed: the guard is the same one the server runs, so a made-up
// string would be refused for the wrong reason and the test would pass on a lie.
const CSRF = newCsrfToken();

/**
 * A Supabase client with just the shapes these routes use.
 *
 * `rpcCalls` is what the tests assert on: an import that never reached the RPC is a form
 * that said it worked, which is the failure this file exists to catch.
 */
function fakeClient({ policy = null, rpcError = null } = {}) {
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
          data: table === "devices" ? { id: DEVICE, family_id: FAMILY, nickname: "Phone" } : policy,
          error: null,
        }),
        then: undefined,
      };
      return chain;
    },
    async rpc(name, args) {
      rpcCalls.push({ name, args });
      if (rpcError) return { data: null, error: rpcError };
      if (name === "rpc_sneakernet_policy_v1") return { data: policy, error: null };
      return { data: { accepted: 1 }, error: null };
    },
  };
  return client;
}

/** The app the routes are mounted in, with the real body parser and CSRF guard. */
function appFor(client) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("client", client);
    c.set("family", { id: FAMILY, name: "Family" });
    await next();
  });
  // The two middlewares the portal runs before any route. Mounting them here is the point:
  // the token check is no longer inside the handlers, so a test that stubbed it out would
  // be testing a portal that does not exist.
  app.use("*", parseFormBody);
  app.use("*", csrfGuard);
  app.post("/f/:familyId/devices/:deviceId/sneakernet/policy", postSneakernetPolicy);
  app.post("/f/:familyId/devices/:deviceId/sneakernet/events", postSneakernetEvents);
  return app;
}

function postForm(app, path, fields) {
  return app.request(path, {
    method: "POST",
    headers: {
      "Content-Type": "application/x-www-form-urlencoded",
      Cookie: `${config.csrfCookie}=${CSRF}`,
    },
    body: new URLSearchParams(fields).toString(),
  });
}

function postBundle(app, path, { passphrase, bundle, csrf = CSRF }) {
  const form = new FormData();
  form.set("csrf", csrf);
  form.set("passphrase", passphrase);
  form.set("bundle", new File([bundle], "bundle.pdsn", { type: "application/octet-stream" }));
  return app.request(path, { method: "POST", headers: { Cookie: `${config.csrfCookie}=${csrf}` }, body: form });
}

async function eventsBundle({ deviceId = DEVICE, familyId = FAMILY, passphrase }) {
  const plaintext = JSON.stringify({
    format: "phone-diary-sneakernet",
    version: 1,
    kind: "events",
    created_at: "2026-12-07T18:00:00Z",
    family_id: familyId,
    device_id: deviceId,
    events: [
      {
        event_id: "00000000-0000-0000-0000-000000000001",
        event_type: "SCREEN_ON",
        observed_at: "2026-12-06T10:00:00Z",
        payload: {},
      },
    ],
  });
  return sealBundle({ plaintext, passphrase });
}

const PASSPHRASE = "correct horse battery";

test("a policy bundle is downloaded as a file, not as a page", async () => {
  const client = fakeClient({
    policy: {
      revision: 3,
      canonical: '{"rules": {"apps": []}}',
      sha256: "abc",
      key_id: "key-1",
      signing_key: "-----BEGIN PUBLIC KEY-----\nAAAA\n-----END PUBLIC KEY-----\n",
      signature: "c2ln",
    },
  });
  const response = await postForm(appFor(client), `/f/${FAMILY}/devices/${DEVICE}/sneakernet/policy`, {
    csrf: CSRF,
    passphrase: PASSPHRASE,
  });

  assert.equal(response.status, 200);
  assert.match(response.headers.get("content-disposition"), /attachment; filename="phone-diary-policy-3\.pdsn"/);
  const bytes = Buffer.from(await response.arrayBuffer());
  assert.equal(bytes.subarray(0, 4).toString("ascii"), "PDSN");
});

test("a phone with no policy gets a sentence, not an empty file", async () => {
  const response = await postForm(appFor(fakeClient({ policy: { revision: 0 } })), `/f/${FAMILY}/devices/${DEVICE}/sneakernet/policy`, {
    csrf: CSRF,
    passphrase: PASSPHRASE,
  });
  assert.equal(response.status, 303);
  assert.match(response.headers.get("location"), /error=bundle-no-policy/);
});

test("a short passphrase is refused before anything is encrypted", async () => {
  const response = await postForm(appFor(fakeClient()), `/f/${FAMILY}/devices/${DEVICE}/sneakernet/policy`, {
    csrf: CSRF,
    passphrase: "short",
  });
  assert.equal(response.status, 303);
  assert.match(response.headers.get("location"), /error=bundle-passphrase/);
});

test("a form without the session's csrf token changes nothing", async () => {
  const client = fakeClient();
  const response = await postForm(appFor(client), `/f/${FAMILY}/devices/${DEVICE}/sneakernet/policy`, {
    csrf: "not-the-token",
    passphrase: PASSPHRASE,
  });
  assert.equal(response.status, 303);
  assert.match(response.headers.get("location"), /error=session/);
  assert.equal(client.rpcCalls.length, 0);
});

test("an events bundle is imported through the same RPC a refused one never reaches", async () => {
  const client = fakeClient();
  const response = await postBundle(appFor(client), `/f/${FAMILY}/devices/${DEVICE}/sneakernet/events`, {
    passphrase: PASSPHRASE,
    bundle: await eventsBundle({ passphrase: PASSPHRASE }),
  });

  assert.equal(response.status, 303);
  assert.match(response.headers.get("location"), /notice=bundle-imported/);
  assert.equal(client.rpcCalls.length, 1);
  assert.equal(client.rpcCalls[0].name, "rpc_import_sneakernet_events_v1");
  assert.equal(client.rpcCalls[0].args.p_device, DEVICE);
  assert.equal(client.rpcCalls[0].args.p_batch.length, 1);
});

test("a bundle for another phone is refused by name and never imported", async () => {
  const client = fakeClient();
  const response = await postBundle(appFor(client), `/f/${FAMILY}/devices/${DEVICE}/sneakernet/events`, {
    passphrase: PASSPHRASE,
    bundle: await eventsBundle({ passphrase: PASSPHRASE, deviceId: "another-device" }),
  });

  assert.equal(response.status, 303);
  assert.match(response.headers.get("location"), /error=bundle-wrong-device/);
  assert.equal(client.rpcCalls.length, 0);
});

test("the wrong passphrase is a refusal, not a partial import", async () => {
  const client = fakeClient();
  const response = await postBundle(appFor(client), `/f/${FAMILY}/devices/${DEVICE}/sneakernet/events`, {
    passphrase: "a different sentence",
    bundle: await eventsBundle({ passphrase: PASSPHRASE }),
  });

  assert.equal(response.status, 303);
  assert.match(response.headers.get("location"), /error=bundle-not-bundle/);
  assert.equal(client.rpcCalls.length, 0);
});

test("a file that is not a bundle is refused without being parsed as one", async () => {
  const client = fakeClient();
  const response = await postBundle(appFor(client), `/f/${FAMILY}/devices/${DEVICE}/sneakernet/events`, {
    passphrase: PASSPHRASE,
    bundle: Buffer.from("just some bytes"),
  });

  assert.equal(response.status, 303);
  assert.match(response.headers.get("location"), /error=bundle-not-bundle/);
  assert.equal(client.rpcCalls.length, 0);
});

test("a refusal from the database is not reported as an import", async () => {
  const client = fakeClient({ rpcError: { message: "PT429 RATE_LIMITED", code: "PT429" } });
  const response = await postBundle(appFor(client), `/f/${FAMILY}/devices/${DEVICE}/sneakernet/events`, {
    passphrase: PASSPHRASE,
    bundle: await eventsBundle({ passphrase: PASSPHRASE }),
  });

  assert.equal(response.status, 303);
  assert.match(response.headers.get("location"), /error=bundle-import-failed/);
});
