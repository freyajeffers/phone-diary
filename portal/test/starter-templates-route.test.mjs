// @ts-check
// Route-level tests for starter policy templates on /policy:
//   1. Selecting a starter template posts to /policy/preset, renders a pre-filled draft
//      preview with a change summary, and never publishes automatically.
//   2. Submitting the pre-filled Limits form posts to /policy, validates, signs, and
//      publishes a new revision while preserving collection, exceptions, and carried
//      device_owner blocks.

import assert from "node:assert/strict";
import test from "node:test";

process.env.PORTAL_SUPABASE_URL = process.env.PORTAL_SUPABASE_URL || "http://127.0.0.1:54321";
process.env.PORTAL_SUPABASE_ANON_KEY = process.env.PORTAL_SUPABASE_ANON_KEY || "test-anon-key";

const { Hono } = await import("hono");
const { postPolicy, postPolicyPreset } = await import("../src/routes/policy.js");
const { newCsrfToken } = await import("../src/lib/csrf.js");
const { sha256Hex } = await import("../src/lib/policy-signing.js");
const { csrfGuard, parseFormBody } = await import("../src/routes/middleware.js");

const FAMILY = "family-1";
const DEVICE = "device-1";
const CSRF = newCsrfToken();

const canonicalOf = (/** @type {any} */ body) => JSON.stringify(body);
const digestOf = sha256Hex;

function fakeClient({
  revisionNumber = 0,
  revisionBody = {},
  installedApps = [],
  managed = true,
} = {}) {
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
        then: (resolve) => {
          if (table === "device_apps") {
            return Promise.resolve({ data: installedApps, error: null }).then(resolve);
          }
          return Promise.resolve({ data: [], error: null }).then(resolve);
        },
        maybeSingle: async () => {
          if (table === "devices") {
            return {
              data: {
                id: DEVICE,
                family_id: FAMILY,
                nickname: "Scout's phone",
                info: managed ? { device_owner: "true" } : {},
              },
              error: null,
            };
          }
          if (table === "policies") {
            return { data: { id: "policy-1", current_revision: revisionNumber }, error: null };
          }
          if (table === "policy_revisions") {
            return {
              data: revisionNumber > 0
                ? { revision: revisionNumber, body: revisionBody, published_at: "2026-12-19T00:00:00Z", signing_key_id: "key-1" }
                : null,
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
      if (name === "rpc_list_parent_keys_v1") return { data: { keys: [] }, error: null };
      if (name === "rpc_publish_policy_v2") return { data: { revision: revisionNumber + 1 }, error: null };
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
    c.set("family", { id: FAMILY, name: "Winslow household" });
    c.set("session", { email: "parent@example.test", access_token: "session-token" });
    await next();
  });
  app.use("*", parseFormBody);
  app.use("*", csrfGuard);
  app.post("/f/:familyId/devices/:deviceId/policy/preset", postPolicyPreset);
  app.post("/f/:familyId/devices/:deviceId/policy", postPolicy);
  return app;
}

function formRequest(path, fields) {
  const body = new URLSearchParams();
  body.set("csrf", CSRF);
  for (const [key, value] of Object.entries(fields)) {
    body.set(key, String(value));
  }
  return new Request(`http://portal.test${path}`, {
    method: "POST",
    headers: {
      "Content-Type": "application/x-www-form-urlencoded",
      Cookie: `pd_csrf=${CSRF}`,
    },
    body: body.toString(),
  });
}

async function withMockSign(fn, expectedRevision = 2) {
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
        expected_revision: expectedRevision,
        signed_payload: Buffer.from(`PD_POLICY_V1\u0000${canonical}`).toString("base64"),
      }),
      { status: 200, headers: { "Content-Type": "application/json" } },
    );
  };
  try {
    return await fn();
  } finally {
    globalThis.fetch = previousFetch;
  }
}

test("selecting a starter template on /policy previews the draft and never publishes", async () => {
  const client = fakeClient({
    revisionNumber: 0,
    installedApps: [
      { package: "com.example.chat", label: "Chat", is_system: false, removed: false },
      { package: "com.android.settings", label: "Settings", is_system: true, removed: false },
    ],
    managed: true,
  });
  const app = appFor(client);

  const response = await app.fetch(
    formRequest(`/f/${FAMILY}/devices/${DEVICE}/policy/preset`, {
      section: "limits",
      template: "guided",
    }),
  );

  assert.equal(response.status, 200);
  const html = await response.text();
  assert.match(html, /Nothing has been published yet/);
  assert.match(html, /name="trust_level" value="guided"/);
  assert.match(html, /name="starter_template" value="guided"/);
  assert.match(html, /name="pick_com_example_chat" checked/);
  assert.match(html, /name="minutes_com_example_chat" value="30" checked/);
  assert.match(html, /name="device_owner_bedtime_start" type="time" value="20:00"/);
  assert.match(html, /name="device_owner_bedtime_end" type="time" value="07:00"/);
  // Previewing must never publish or sign a policy revision.
  assert.equal(client.rpcCalls.some((call) => call.name === "rpc_publish_policy_v2"), false);
});

test("publishing a previewed starter policy saves limits, trust_level, bedtime, and preserves carried blocks", async () => {
  const existingBody = {
    rules: {
      apps: [{ package: "com.example.chat", daily_budget_seconds: 900 }],
      exceptions: [{ kind: "emergency_calling" }],
      collection: { required: ["usage", "location"] },
      capture: { screen_text_seconds: 20, sync_minutes: 15 },
    },
    device_owner: {
      calendar: { v: 1, source: "school_district", exceptions: [] },
      location_profiles: { home: { radius_m: 150 } },
      study_presets: [{ name: "Math" }],
      quarantine: { enabled: true, approved: ["com.example.reader"] },
    },
  };
  const client = fakeClient({
    revisionNumber: 2,
    revisionBody: existingBody,
    installedApps: [
      { package: "com.example.chat", label: "Chat", is_system: false, removed: false },
    ],
    managed: true,
  });
  const app = appFor(client);

  const response = await withMockSign(() =>
    app.fetch(
      formRequest(`/f/${FAMILY}/devices/${DEVICE}/policy`, {
        mode: "editor",
        section: "limits",
        expected_revision: "2",
        trust_level: "autonomous",
        starter_template: "autonomous",
        pick_com_example_chat: "on",
        minutes_com_example_chat: "exact",
        minutes_exact_com_example_chat: "120",
        starter_bedtime_enabled: "on",
        device_owner_bedtime_start: "22:30",
        device_owner_bedtime_end: "07:00",
      }),
    ),
  );

  assert.equal(response.status, 303);
  assert.equal(response.headers.get("location"), `/f/${FAMILY}/devices/${DEVICE}/policy?ok=published`);

  const publishCall = client.rpcCalls.find((call) => call.name === "rpc_publish_policy_v2");
  assert.ok(publishCall, "expected rpc_publish_policy_v2 to be called");
  assert.equal(publishCall.args.p_expected_revision, 2);
  const published = publishCall.args.p_body;
  assert.equal(published.rules.trust_level, "autonomous");
  assert.deepEqual(published.rules.apps, [{ package: "com.example.chat", daily_budget_seconds: 7200 }]);
  assert.deepEqual(published.rules.collection, { required: ["usage", "location"] });
  assert.deepEqual(published.rules.exceptions, [{ kind: "emergency_calling" }]);
  assert.deepEqual(published.device_owner.bedtime, { start: "22:30", end: "07:00" });
  assert.equal(published.device_owner.quarantine.enabled, false);
  assert.deepEqual(published.device_owner.quarantine.approved, ["com.example.reader"]);
  assert.deepEqual(published.device_owner.calendar, existingBody.device_owner.calendar);
  assert.deepEqual(published.device_owner.location_profiles, existingBody.device_owner.location_profiles);
  assert.deepEqual(published.device_owner.study_presets, existingBody.device_owner.study_presets);
});

test("an invalid starter bedtime window is refused with 400 and never published", async () => {
  const client = fakeClient({
    revisionNumber: 0,
    installedApps: [],
    managed: true,
  });
  const app = appFor(client);

  const response = await withMockSign(() =>
    app.fetch(
      formRequest(`/f/${FAMILY}/devices/${DEVICE}/policy`, {
        mode: "editor",
        section: "limits",
        expected_revision: "0",
        trust_level: "guided",
        starter_template: "guided",
        starter_bedtime_enabled: "on",
        device_owner_bedtime_start: "21:00",
        device_owner_bedtime_end: "21:00",
      }),
    ),
  );

  assert.equal(response.status, 400);
  const html = await response.text();
  assert.match(html, /Bedtime must end at a different time than it starts/);
  assert.equal(client.rpcCalls.some((call) => call.name === "rpc_publish_policy_v2"), false);
});
