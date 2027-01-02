// @ts-check
// Route tests for the Limits half of the policy editor:
// - Filtered publishes preserve existing limits for hidden installed apps and off-phone apps.
// - Selecting any chip (preset, blocked, exact) applies directly without a `pick_` checkbox.
// - Selecting `unlimited` on a visible app removes its rule while keeping hidden app rules.
// - Refused publishes on a filtered list keep the `q` filter and show the field error.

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
const CSRF = newCsrfToken();

const canonicalOf = (/** @type {any} */ body) => JSON.stringify(body);
const digestOf = sha256Hex;

const INSTALLED_APPS = [
  { package: "com.android.chrome", label: "Chrome", is_system: false, removed: false },
  { package: "com.google.android.youtube", label: "YouTube", is_system: false, removed: false },
  { package: "com.zhiliaoapp.musically", label: "TikTok", is_system: false, removed: false },
];

/**
 * Fake Supabase client returning installed apps and a policy revision.
 *
 * @param {{ revisionBody?: any, installedApps?: any[] }} [opts]
 */
function fakeClient({ revisionBody = {}, installedApps = INSTALLED_APPS } = {}) {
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
              data: { revision: 2, body: revisionBody, published_at: "2026-12-19T00:00:00Z", signing_key_id: "key-1" },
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
      if (name === "rpc_device_apps_v1") return { data: installedApps, error: null };
      if (name === "rpc_publish_policy_v2") return { data: { revision: 3 }, error: null };
      if (name === "rpc_policy_canonical_v1") {
        return { data: { canonical: canonicalOf(args.p_body), sha256: digestOf(canonicalOf(args.p_body)) }, error: null };
      }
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
    await next();
  });
  app.use("*", parseFormBody);
  app.use("*", csrfGuard);
  app.post("/f/:familyId/devices/:deviceId/policy", postPolicy);
  return app;
}

/**
 * Post the limits form through the real route, CSRF guard, and signing verification.
 *
 * @param {any} client
 * @param {Array<[string, string]>} fields
 * @param {{ section?: string }} [opts]
 */
async function publishLimits(client, fields, { section = "limits" } = {}) {
  const previousFetch = globalThis.fetch;
  globalThis.fetch = async (_url, init) => {
    const sent = JSON.parse(String(init?.body ?? "{}"));
    const canonical = canonicalOf(sent.body);
    return new Response(
      JSON.stringify({
        signature: "sig",
        key_id: "key-1",
        sha256: digestOf(`PD_POLICY_V1\u0000${canonical}`),
        body_sha256: digestOf(canonical),
        canonical,
        envelope_version: 2,
        expected_revision: 2,
        signed_payload: Buffer.from(`PD_POLICY_V1\u0000${canonical}`).toString("base64"),
      }),
      { status: 200 },
    );
  };
  try {
    const form = new URLSearchParams(fields);
    form.set("csrf", CSRF);
    form.set("mode", "editor");
    form.set("section", section);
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

test("a filtered publish preserves limits on hidden installed apps and off-phone apps", async () => {
  const client = fakeClient({
    revisionBody: {
      rules: {
        apps: [
          { package: "com.google.android.youtube", daily_budget_seconds: 1800 },
          { package: "com.zhiliaoapp.musically", daily_budget_seconds: 900 },
          { package: "com.example.uninstalled", daily_budget_seconds: 600 },
        ],
        exceptions: [{ kind: "emergency_calling" }],
        collection: { required: ["usage"] },
      },
    },
  });

  // Only Chrome is visible under ?q=chrome; YouTube and TikTok are hidden installed apps.
  const response = await publishLimits(client, [
    ["q", "chrome"],
    ["minutes_com_android_chrome", "30"],
  ]);

  assert.equal(response.status, 303);
  assert.match(response.headers.get("location") ?? "", /ok=published/);
  const publishCall = client.rpcCalls.find((call) => call.name === "rpc_publish_policy_v2");
  assert.ok(publishCall, "the signed revision reached the publish RPC");
  assert.deepEqual(publishCall.args.p_body.rules.apps, [
    { package: "com.android.chrome", daily_budget_seconds: 1800 },
    { package: "com.google.android.youtube", daily_budget_seconds: 1800 },
    { package: "com.zhiliaoapp.musically", daily_budget_seconds: 900 },
    { package: "com.example.uninstalled", daily_budget_seconds: 600 },
  ]);
});

test("selecting chips directly publishes presets, blocked, and exact without pick_ fields", async () => {
  const client = fakeClient({
    revisionBody: {
      rules: {
        apps: [],
        exceptions: [{ kind: "emergency_calling" }],
        collection: { required: ["usage"] },
      },
    },
  });

  const response = await publishLimits(client, [
    ["minutes_com_android_chrome", "60"],
    ["minutes_com_google_android_youtube", "blocked"],
    ["minutes_com_zhiliaoapp_musically", "exact"],
    ["minutes_exact_com_zhiliaoapp_musically", "45"],
  ]);

  assert.equal(response.status, 303);
  const publishCall = client.rpcCalls.find((call) => call.name === "rpc_publish_policy_v2");
  assert.ok(publishCall, "direct chip publish succeeded");
  assert.deepEqual(publishCall.args.p_body.rules.apps, [
    { package: "com.android.chrome", daily_budget_seconds: 3600 },
    { package: "com.google.android.youtube", daily_budget_seconds: 0 },
    { package: "com.zhiliaoapp.musically", daily_budget_seconds: 2700 },
  ]);
});

test("selecting Unlimited on a visible app removes only that app while keeping hidden limits", async () => {
  const client = fakeClient({
    revisionBody: {
      rules: {
        apps: [
          { package: "com.android.chrome", daily_budget_seconds: 1800 },
          { package: "com.google.android.youtube", daily_budget_seconds: 900 },
        ],
        exceptions: [{ kind: "emergency_calling" }],
        collection: { required: ["usage"] },
      },
    },
  });

  // Filtered to Chrome and set to Unlimited; YouTube is omitted and must remain.
  const response = await publishLimits(client, [
    ["q", "chrome"],
    ["minutes_com_android_chrome", "unlimited"],
  ]);

  assert.equal(response.status, 303);
  const publishCall = client.rpcCalls.find((call) => call.name === "rpc_publish_policy_v2");
  assert.ok(publishCall, "clearing a single app published a new revision");
  assert.deepEqual(publishCall.args.p_body.rules.apps, [
    { package: "com.google.android.youtube", daily_budget_seconds: 900 },
  ]);
});

test("a refused publish on a filtered list keeps the search filter and shows the field error", async () => {
  const client = fakeClient({
    revisionBody: {
      rules: {
        apps: [{ package: "com.google.android.youtube", daily_budget_seconds: 1800 }],
        exceptions: [{ kind: "emergency_calling" }],
        collection: { required: ["usage"] },
      },
    },
  });

  const response = await publishLimits(client, [
    ["q", "chrome"],
    ["minutes_com_android_chrome", "exact"],
    ["minutes_exact_com_android_chrome", "9999"],
  ]);

  assert.equal(response.status, 400);
  const body = await response.text();
  assert.match(body, /id="q" name="q" value="chrome"/);
  assert.match(body, /<input type="hidden" name="q" value="chrome">/);
  assert.match(body, /id="app-com_android_chrome"/);
  assert.doesNotMatch(body, /id="app-com_google_android_youtube"/);
  assert.match(body, /id="minutes_com_android_chrome-error"/);
  assert.match(body, /minutes for com\.android\.chrome must be between 0 and 1440/);
  assert.equal(
    client.rpcCalls.find((call) => call.name === "rpc_publish_policy_v2"),
    undefined,
    "invalid exact value was not published",
  );
});

test("legacy callers posting both pick_ and numeric minutes_ still publish", async () => {
  const client = fakeClient({
    revisionBody: {
      rules: {
        apps: [{ package: "com.google.android.youtube", daily_budget_seconds: 1800 }],
        exceptions: [{ kind: "emergency_calling" }],
        collection: { required: ["usage"] },
      },
    },
  });

  const response = await publishLimits(client, [
    ["pick_com_android_chrome", "on"],
    ["minutes_com_android_chrome", "45"],
  ]);

  assert.equal(response.status, 303);
  const publishCall = client.rpcCalls.find((call) => call.name === "rpc_publish_policy_v2");
  assert.ok(publishCall, "legacy pick_ + minutes_ caller still publishes");
  assert.deepEqual(publishCall.args.p_body.rules.apps, [
    { package: "com.android.chrome", daily_budget_seconds: 2700 },
    { package: "com.google.android.youtube", daily_budget_seconds: 1800 },
  ]);
});
