// @ts-check
// Guided post-pairing policy setup wizard: unit, view, and route tests.

import assert from "node:assert/strict";
import test from "node:test";

process.env.PORTAL_SUPABASE_URL = process.env.PORTAL_SUPABASE_URL || "http://127.0.0.1:54321";
process.env.PORTAL_SUPABASE_ANON_KEY = process.env.PORTAL_SUPABASE_ANON_KEY || "test-anon-key";

const { Hono } = await import("hono");
const { config } = await import("../src/env.js");
const { newCsrfToken } = await import("../src/lib/csrf.js");
const { sha256Hex } = await import("../src/lib/policy-signing.js");
const {
  buildSetupPolicyBody,
  describeSetupChanges,
  needsPolicySetup,
  starterDraftForPosture,
} = await import("../src/lib/setup-wizard.js");
const { csrfGuard, parseFormBody } = await import("../src/routes/middleware.js");
const { getDeviceSetup, postDeviceSetup } = await import("../src/routes/setup.js");
const { devicePage, overviewPage, setupWizardPage } = await import("../src/views.js");

const FAMILY = "family-1";
const DEVICE = "device-1";
const CSRF = newCsrfToken();

const canonicalOf = (/** @type {any} */ body) => JSON.stringify(body);
const digestOf = sha256Hex;

function fakeClient({
  managed = true,
  revision = null,
  installedApps = [],
  splitCustody = false,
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
                nickname: "Alex's phone",
                info: managed ? { device_owner: "true" } : {},
              },
              error: null,
            };
          }
          if (table === "policies") {
            return {
              data: revision ? { id: "policy-1", current_revision: revision.revision } : { id: "policy-1", current_revision: 0 },
              error: null,
            };
          }
          if (table === "policy_revisions") {
            return { data: revision, error: null };
          }
          return { data: null, error: null };
        },
      };
      return chain;
    },
    async rpc(name, args) {
      rpcCalls.push({ name, args });
      if (name === "rpc_device_apps_v1") {
        return { data: installedApps, error: null };
      }
      if (name === "rpc_list_parent_keys_v1") {
        return {
          data: {
            split_custody_latched: splitCustody,
            keys: splitCustody
              ? [
                  { id: "key-a", user_id: "u1", status: "active", mine: true, label: "Parent A" },
                  { id: "key-b", user_id: "u2", status: "active", mine: false, label: "Parent B" },
                ]
              : [],
          },
          error: null,
        };
      }
      if (name === "rpc_policy_canonical_v1") {
        const canonical = canonicalOf(args.p_body);
        return {
          data: { canonical, sha256: digestOf(canonical), challenge_b64url: "Y2hhbGxlbmdl" },
          error: null,
        };
      }
      if (name === "rpc_publish_policy_v2") {
        return { data: { revision: (args.p_expected_revision ?? 0) + 1, sha256: args.p_body_sha256 }, error: null };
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
    c.set("session", { email: "parent@example.test", access_token: "session-token", user_id: "u1" });
    await next();
  });
  app.use("*", parseFormBody);
  app.use("*", csrfGuard);
  app.get("/f/:familyId/devices/:deviceId/setup", getDeviceSetup);
  app.post("/f/:familyId/devices/:deviceId/setup", postDeviceSetup);
  return app;
}

/** @param {any} app @param {Record<string, string>} fields */
async function postSetup(app, fields) {
  const body = new URLSearchParams({ csrf: CSRF, ...fields });
  return app.request(`/f/${FAMILY}/devices/${DEVICE}/setup`, {
    method: "POST",
    headers: {
      "content-type": "application/x-www-form-urlencoded",
      cookie: `${config.csrfCookie}=${CSRF}`,
    },
    body: body.toString(),
  });
}

function mockSignFetch(fn) {
  const original = globalThis.fetch;
  globalThis.fetch = async (url, init) => {
    if (String(url).endsWith("/sign-policy")) {
      const payload = JSON.parse(String(init?.body ?? "{}"));
      const canonical = canonicalOf(payload.body);
      const sha = digestOf(`PD_POLICY_V1\u0000${canonical}`);
      return new Response(
        JSON.stringify({
          key_id: "test-key-1",
          signature: "c2lnbmF0dXJl",
          sha256: sha,
          body_sha256: digestOf(canonical),
          canonical,
          envelope_version: 2,
          expected_revision: 0,
          signed_payload: Buffer.from(`PD_POLICY_V1\u0000${canonical}`).toString("base64"),
          ...(payload.parent_cosignature ? { parent_cosignature: payload.parent_cosignature } : {}),
        }),
        { status: 200, headers: { "content-type": "application/json" } },
      );
    }
    return original(url, init);
  };
  return async () => {
    try {
      await fn();
    } finally {
      globalThis.fetch = original;
    }
  };
}

test("needsPolicySetup detects unconfigured phones and clears once rules or trust_level exist", () => {
  assert.equal(needsPolicySetup(null), true);
  assert.equal(needsPolicySetup({ body: {} }), true);
  assert.equal(needsPolicySetup({ body: { rules: { apps: [], trust_level: "" } } }), true);
  assert.equal(needsPolicySetup({ body: { rules: { apps: [], trust_level: "balanced" } } }), false);
  assert.equal(
    needsPolicySetup({ body: { rules: { apps: [{ package: "com.example.app", daily_budget_seconds: 1800 }] } } }),
    false,
  );
});

test("overviewPage and devicePage show Finish setup prompt only when unconfigured", () => {
  const family = { id: FAMILY, name: "Winslow household" };
  const device = { id: DEVICE, nickname: "Alex's phone", policy_state: "pending", info: { device_owner: "true" } };

  const overviewPrompted = overviewPage({
    devices: [device],
    usage: {},
    family,
    email: "parent@example.test",
    csrf: CSRF,
    setupNeededByDevice: { [DEVICE]: true },
  });
  assert.match(overviewPrompted, /Finish setup/);
  assert.match(overviewPrompted, new RegExp(`/f/${FAMILY}/devices/${DEVICE}/setup`));

  const overviewConfigured = overviewPage({
    devices: [device],
    usage: {},
    family,
    email: "parent@example.test",
    csrf: CSRF,
    setupNeededByDevice: { [DEVICE]: false },
  });
  assert.doesNotMatch(overviewConfigured, /\/setup"/);

  const devicePrompted = devicePage({
    device,
    policy: { current_revision: 0 },
    revision: null,
    usageRows: [],
    commands: [],
    family,
    email: "parent@example.test",
    csrf: CSRF,
  });
  assert.match(devicePrompted, /Finish setup/);
  assert.match(devicePrompted, new RegExp(`/f/${FAMILY}/devices/${DEVICE}/setup`));

  const deviceConfigured = devicePage({
    device,
    policy: { current_revision: 1 },
    revision: { revision: 1, body: { rules: { trust_level: "balanced", apps: [] } }, published_at: "2027-01-01T00:00:00Z", signing_key_id: "k1" },
    usageRows: [],
    commands: [],
    family,
    email: "parent@example.test",
    csrf: CSRF,
  });
  assert.doesNotMatch(deviceConfigured, /\/setup"/);
});

test("every wizard step includes a Skip for now link back to the Family Overview", () => {
  const family = { id: FAMILY, name: "Winslow household" };
  const device = { id: DEVICE, nickname: "Alex's phone" };
  for (const step of /** @type {const} */ ([1, 2, 3])) {
    const html = setupWizardPage({ device, family, csrf: CSRF, step, managed: true });
    assert.match(html, new RegExp(`href="/f/${FAMILY}"[^>]*>Skip for now<`));
  }
});

test("switching between balanced and autonomous produces distinct Step 3 preview items", () => {
  const balDraft = starterDraftForPosture("balanced", { managed: true });
  const autoDraft = starterDraftForPosture("autonomous", { managed: true });
  const balBody = buildSetupPolicyBody({}, balDraft, { managed: true });
  const autoBody = buildSetupPolicyBody({}, autoDraft, { managed: true });

  assert.equal(balBody.device_owner.quarantine?.enabled !== false, true);
  assert.equal(autoBody.device_owner.quarantine.enabled, false);

  const balPreview = describeSetupChanges({}, balBody, { levelId: "balanced", managed: true });
  const autoPreview = describeSetupChanges({}, autoBody, { levelId: "autonomous", managed: true });

  const balQ = balPreview.find((item) => item.path === "device_owner.quarantine_enabled");
  const autoQ = autoPreview.find((item) => item.path === "device_owner.quarantine_enabled");
  assert.ok(balQ && autoQ);
  assert.notEqual(balQ.sentence, autoQ.sentence);
});

test("completing Steps 1 through 3 publishes a signed starter policy and redirects to overview", async () => {
  const client = fakeClient({
    managed: true,
    installedApps: [
      { package: "com.android.chrome", label: "Chrome", is_system: false, removed: false },
      { package: "com.android.settings", label: "Settings", is_system: true, removed: false },
    ],
  });
  const app = appFor(client);

  // GET Step 1
  const getRes = await app.request(`/f/${FAMILY}/devices/${DEVICE}/setup`);
  assert.equal(getRes.status, 200);
  const step1Html = await getRes.text();
  assert.match(step1Html, /Step 1 of 3/);
  assert.match(step1Html, /Skip for now/);

  // POST Step 1 -> Step 2 (Guided)
  const step2Res = await postSetup(app, { step: "1", trust_level: "guided", expected_revision: "0" });
  assert.equal(step2Res.status, 200);
  const step2Html = await step2Res.text();
  assert.match(step2Html, /Step 2 of 3/);
  assert.match(step2Html, /Chrome/);
  assert.doesNotMatch(step2Html, /com\.android\.settings/);
  assert.match(step2Html, /value="20:30"/);

  // POST Step 2 -> Step 3
  const step3Res = await postSetup(app, {
    step: "2",
    trust_level: "guided",
    expected_revision: "0",
    device_owner_bedtime_start: "20:30",
    device_owner_bedtime_end: "07:00",
    minutes_com_android_chrome: "30",
  });
  assert.equal(step3Res.status, 200);
  const step3Html = await step3Res.text();
  assert.match(step3Html, /Step 3 of 3/);
  assert.match(step3Html, /Chrome \(com\.android\.chrome\): 30 minutes per day/);
  assert.match(step3Html, /Bedtime runs from 20:30 to 07:00/);

  // POST Step 3 -> Publish
  await mockSignFetch(async () => {
    const pubRes = await postSetup(app, {
      step: "publish",
      trust_level: "guided",
      expected_revision: "0",
      device_owner_bedtime_start: "20:30",
      device_owner_bedtime_end: "07:00",
      minutes_com_android_chrome: "30",
    });
    assert.equal(pubRes.status, 303);
    assert.equal(pubRes.headers.get("location"), `/f/${FAMILY}?notice=setup-published`);
  })();

  const publishCall = client.rpcCalls.find((call) => call.name === "rpc_publish_policy_v2");
  assert.ok(publishCall, "expected rpc_publish_policy_v2 to be called");
  assert.equal(publishCall.args.p_expected_revision, 0);
  assert.equal(publishCall.args.p_body.rules.trust_level, "guided");
  assert.deepEqual(publishCall.args.p_body.rules.apps, [
    { package: "com.android.chrome", daily_budget_seconds: 1800 },
  ]);
  assert.deepEqual(publishCall.args.p_body.device_owner.bedtime, { start: "20:30", end: "07:00" });
  assert.equal(publishCall.args.p_body.device_owner.lock_debugging, true);
  assert.ok(
    publishCall.args.p_body.rules.exceptions.some((e) => e.kind === "emergency_calling"),
    "emergency_calling exception must be present",
  );
});

test("completing the wizard with empty installedApps succeeds and explains when limits appear", async () => {
  const client = fakeClient({ managed: true, installedApps: [] });
  const app = appFor(client);

  const step2Res = await postSetup(app, { step: "1", trust_level: "autonomous", expected_revision: "0" });
  assert.equal(step2Res.status, 200);
  const step2Html = await step2Res.text();
  assert.match(step2Html, /No installed apps reported yet/);
  assert.match(step2Html, /first check-in/);

  const step3Res = await postSetup(app, {
    step: "2",
    trust_level: "autonomous",
    expected_revision: "0",
    device_owner_bedtime_start: "22:30",
    device_owner_bedtime_end: "07:00",
  });
  assert.equal(step3Res.status, 200);
  const step3Html = await step3Res.text();
  assert.match(step3Html, /open right away without waiting/);

  await mockSignFetch(async () => {
    const pubRes = await postSetup(app, {
      step: "publish",
      trust_level: "autonomous",
      expected_revision: "0",
      device_owner_bedtime_start: "22:30",
      device_owner_bedtime_end: "07:00",
    });
    assert.equal(pubRes.status, 303);
    assert.equal(pubRes.headers.get("location"), `/f/${FAMILY}?notice=setup-published`);
  })();

  const publishCall = client.rpcCalls.find((call) => call.name === "rpc_publish_policy_v2");
  assert.ok(publishCall);
  assert.equal(publishCall.args.p_body.rules.trust_level, "autonomous");
  assert.deepEqual(publishCall.args.p_body.rules.apps, []);
  assert.equal(publishCall.args.p_body.device_owner.quarantine.enabled, false);
});

test("split-custody households hand off Step 3 publish to the co-sign flow", async () => {
  const client = fakeClient({ managed: true, installedApps: [], splitCustody: true });
  const app = appFor(client);

  const cosignRes = await postSetup(app, {
    step: "publish",
    trust_level: "balanced",
    expected_revision: "0",
    device_owner_bedtime_start: "21:30",
    device_owner_bedtime_end: "07:00",
  });
  assert.equal(cosignRes.status, 200);
  const cosignHtml = await cosignRes.text();
  assert.match(cosignHtml, /Co-sign this policy/);
  assert.match(cosignHtml, new RegExp(`action="/f/${FAMILY}/devices/${DEVICE}/setup"`));
  assert.equal(
    client.rpcCalls.some((call) => call.name === "rpc_publish_policy_v2"),
    false,
    "must not publish without second parent's signature",
  );

  // Extract carried pd_body from co-sign form and post back with co-signature
  const pdBodyMatch = cosignHtml.match(/name="pd_body" value="([^"]+)"/);
  assert.ok(pdBodyMatch, "co-sign page must carry pd_body");
  const pdBody = pdBodyMatch[1].replaceAll("&quot;", '"').replaceAll("&amp;", "&");

  await mockSignFetch(async () => {
    const finishRes = await postSetup(app, {
      step: "publish",
      pd_body: pdBody,
      expected_revision: "0",
      cosign_key_id: "key-b",
      cosign_scheme: "ed25519",
      cosign_signature: "Y29zaWc=",
    });
    assert.equal(finishRes.status, 303);
    assert.equal(finishRes.headers.get("location"), `/f/${FAMILY}?notice=setup-published`);
  })();

  const publishCall = client.rpcCalls.find((call) => call.name === "rpc_publish_policy_v3");
  assert.ok(publishCall, "expected co-signed publish RPC (rpc_publish_policy_v3) after co-signature");
  assert.equal(publishCall.args.p_parent_cosignature.parent_key_id, "key-b");
});

test("invalid bedtime on Step 2 re-renders Step 2 with inline error", async () => {
  const client = fakeClient({ managed: true, installedApps: [] });
  const app = appFor(client);

  const res = await postSetup(app, {
    step: "2",
    trust_level: "balanced",
    expected_revision: "0",
    device_owner_bedtime_start: "21:00",
    device_owner_bedtime_end: "21:00",
  });
  assert.equal(res.status, 400);
  const html = await res.text();
  assert.match(html, /Step 2 of 3/);
  assert.match(html, /different time than it starts/);
});
