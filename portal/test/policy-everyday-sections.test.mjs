// @ts-check
// Everyday Policy sections (`section="everyday"`) and Advanced Policy preservation (`section="advanced"`).
//
// Exercises both the rendered views (`policyPage` and `advancedPolicyPage`) and the real
// `postPolicy` route with CSRF guard, form parser, canonicalization, and signing checks.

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
const { policyPage, advancedPolicyPage } = await import("../src/views/pages-policy.js");

const FAMILY = "family-1";
const DEVICE = "device-1";
const CSRF = newCsrfToken();

const canonicalOf = (/** @type {any} */ body) => JSON.stringify(body);
const digestOf = sha256Hex;

function fakeClient({ revisionBody: body = {}, deviceInfo = {}, installedApps = [{ package: "com.example.video", label: "Video" }] } = {}) {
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
        then: (resolve) =>
          Promise.resolve({ data: table === "device_apps" ? installedApps : [], error: null }).then(resolve),
        maybeSingle: async () => {
          if (table === "devices") {
            return { data: { id: DEVICE, family_id: FAMILY, nickname: "Child phone", info: deviceInfo }, error: null };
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

async function publish(client, fields) {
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
      { status: 200, headers: { "content-type": "application/json" } },
    );
  };
  try {
    const form = new URLSearchParams({
      csrf: CSRF,
      mode: "editor",
      expected_revision: "2",
      ...fields,
    });
    const res = await appFor(client).request(`/f/${FAMILY}/devices/${DEVICE}/policy`, {
      method: "POST",
      headers: {
        "content-type": "application/x-www-form-urlencoded",
        cookie: `${config.csrfCookie}=${CSRF}`,
      },
      body: form.toString(),
    });
    return { res, text: await res.text() };
  } finally {
    globalThis.fetch = previousFetch;
  }
}

const fullPolicyBody = {
  rules: {
    apps: [{ package: "com.example.video", daily_budget_seconds: 1800 }],
    capture: { location_seconds: 900, location_providers: ["network"] },
    collection: { required: ["screen_text", "location_coarse"] },
  },
  device_owner: {
    hardening_profile: "strict",
    lock_tethering: true,
    private_dns_host: "dns.example.test",
    always_on_vpn: { package: "com.example.vpn", lockdown: true, allowlist: ["com.jeffers.phonediary"] },
    browser_policy: { enabled: true, packages: ["com.android.chrome"], safe_search: true, youtube_restricted: false },
    network_guardrails: { wifi_min_security: "wpa2", lock_wifi_config: true },
    os_update: { mode: "windowed", window: { start: "02:00", end: "04:00" }, stale_after_days: 14 },
    system_apps: { hide: ["com.example.bloat"], allow_enable: [] },
    bedtime: { start: "21:00", end: "07:00" },
    camera: { disabled_during_bedtime: true },
    focus_lock_task: { enabled: true, packages: ["com.example.study"], schedule: { start: "15:00", end: "17:00" } },
    quarantine: { enabled: true, approved: ["com.example.reader"] },
    ice_contact: "Parent, 555-0100",
    calendar: { timezone: "America/Los_Angeles", blocks: [] },
  },
};

test("policyPage renders three everyday sections in one POST form, summary strip, non-managed notice, and inline Approve", () => {
  const html = policyPage({
    device: { id: DEVICE, nickname: "Child phone", info: {} },
    policy: { current_revision: 2 },
    revision: { revision: 2, body: fullPolicyBody },
    family: { id: FAMILY, name: "Family" },
    email: "parent@example.test",
    csrf: CSRF,
    installedApps: [
      { package: "com.example.video", label: "Video" },
      { package: "com.example.newgame", label: "New Game", quarantined: true },
    ],
  });

  // One everyday POST form containing all three sections
  assert.match(html, /<input type="hidden" name="section" value="everyday">/);
  assert.match(html, /<legend>App limits<\/legend>/);
  assert.match(html, /<legend>Bedtime &amp; focus schedules<\/legend>/);
  assert.match(html, /<legend>Safety &amp; new apps<\/legend>/);

  // Active-rules summary strip
  assert.match(html, /id="limits-count"/);
  assert.match(html, /1 app limit \(30m\/day\)/);
  assert.match(html, /Bedtime 21:00–07:00/);
  assert.match(html, /Focus 15:00–17:00/);
  assert.match(html, /New apps held for approval/);

  // Non-managed phone inline notice is visible
  assert.match(html, /Android accessibility guard/);

  // Inline Approve button for quarantined apps stays in App limits
  assert.match(html, /<button type="submit" name="approve" value="com\.example\.newgame"/);

  // Managed phone hides the non-managed notice
  const managedHtml = policyPage({
    device: { id: DEVICE, nickname: "Child phone", info: { device_owner: "true" } },
    policy: { current_revision: 2 },
    revision: { revision: 2, body: fullPolicyBody },
    family: { id: FAMILY, name: "Family" },
    email: "parent@example.test",
    csrf: CSRF,
  });
  assert.doesNotMatch(managedHtml, /Android accessibility guard/);
});

test("advancedPolicyPage omits moved everyday fields and links back to Policy", () => {
  const html = advancedPolicyPage({
    device: { id: DEVICE, nickname: "Child phone", info: { device_owner: "true" } },
    policy: { current_revision: 2 },
    revision: { revision: 2, body: fullPolicyBody },
    family: { id: FAMILY, name: "Family" },
    email: "parent@example.test",
    csrf: CSRF,
  });

  assert.match(html, /href="\/f\/family-1\/devices\/device-1\/policy">Back to policy<\/a>/);
  assert.doesNotMatch(html, /name="device_owner_bedtime_start"/);
  assert.doesNotMatch(html, /name="device_owner_focus_enabled"/);
  assert.doesNotMatch(html, /name="device_owner_quarantine_enabled"/);
  assert.doesNotMatch(html, /name="device_owner_ice_contact"/);
  assert.match(html, /name="device_owner_hardening_profile"/);
  assert.match(html, /name="device_owner_private_dns_host"/);
});

test("POST section=everyday updates everyday rules without managed_device_owner and preserves advanced/engineering blocks", async () => {
  const client = fakeClient({ revisionBody: fullPolicyBody });
  const { res } = await publish(client, {
    section: "everyday",
    pick_com_example_video: "on",
    minutes_com_example_video: "45",
    device_owner_bedtime_start: "20:30",
    device_owner_bedtime_end: "06:30",
    device_owner_camera_bedtime: "on",
    device_owner_focus_enabled: "on",
    device_owner_focus_start: "16:00",
    device_owner_focus_end: "18:00",
    device_owner_focus_packages: "com.example.math\ncom.example.notes",
    device_owner_quarantine_enabled: "on",
    device_owner_quarantine_approved: "com.example.reader\ncom.example.chess",
    device_owner_ice_contact: "Guardian, 555-0199",
  });

  assert.equal(res.status, 303);
  const pub = client.rpcCalls.find((c) => c.name === "rpc_publish_policy_v2");
  assert.ok(pub, "expected rpc_publish_policy_v2 call");
  const published = pub.args.p_body;

  // Everyday fields updated
  assert.deepEqual(published.rules.apps, [{ package: "com.example.video", daily_budget_seconds: 2700 }]);
  assert.deepEqual(published.device_owner.bedtime, { start: "20:30", end: "06:30" });
  assert.deepEqual(published.device_owner.camera, { disabled_during_bedtime: true });
  assert.deepEqual(published.device_owner.focus_lock_task, {
    enabled: true,
    packages: ["com.example.math", "com.example.notes"],
    schedule: { start: "16:00", end: "18:00" },
  });
  assert.deepEqual(published.device_owner.quarantine, {
    enabled: true,
    approved: ["com.example.reader", "com.example.chess"],
  });
  assert.equal(published.device_owner.ice_contact, "Guardian, 555-0199");

  // Untouched advanced collection, capture, and Device Owner hardening/VPN/DNS/OS/calendar blocks preserved
  assert.deepEqual(published.rules.capture, fullPolicyBody.rules.capture);
  assert.deepEqual(published.rules.collection, fullPolicyBody.rules.collection);
  assert.equal(published.device_owner.hardening_profile, "strict");
  assert.equal(published.device_owner.lock_tethering, true);
  assert.equal(published.device_owner.private_dns_host, "dns.example.test");
  assert.deepEqual(published.device_owner.always_on_vpn, fullPolicyBody.device_owner.always_on_vpn);
  assert.deepEqual(published.device_owner.browser_policy, fullPolicyBody.device_owner.browser_policy);
  assert.deepEqual(published.device_owner.network_guardrails, fullPolicyBody.device_owner.network_guardrails);
  assert.deepEqual(published.device_owner.os_update, fullPolicyBody.device_owner.os_update);
  assert.deepEqual(published.device_owner.system_apps, fullPolicyBody.device_owner.system_apps);
  assert.deepEqual(published.device_owner.calendar, fullPolicyBody.device_owner.calendar);
});

test("POST section=advanced updates engineering fields and preserves untouched everyday fields", async () => {
  const client = fakeClient({ revisionBody: fullPolicyBody });
  const { res } = await publish(client, {
    section: "advanced",
    capture_location_minutes: "30",
    location_provider: "gps",
    require_category: "collection_6",
    managed_device_owner: "on",
    device_owner_hardening_profile: "standard",
    device_owner_private_dns_host: "family.dns.test",
  });

  assert.equal(res.status, 303);
  const pub = client.rpcCalls.find((c) => c.name === "rpc_publish_policy_v2");
  assert.ok(pub, "expected rpc_publish_policy_v2 call");
  const published = pub.args.p_body;

  // Advanced fields updated
  assert.equal(published.rules.capture.location_seconds, 1800);
  assert.deepEqual(published.rules.capture.location_providers, ["gps"]);
  assert.deepEqual(published.rules.collection.required, ["screen_text"]);
  assert.equal(published.device_owner.hardening_profile, "standard");
  assert.equal(published.device_owner.private_dns_host, "family.dns.test");

  // Everyday fields carried forward untouched
  assert.deepEqual(published.rules.apps, fullPolicyBody.rules.apps);
  assert.deepEqual(published.device_owner.bedtime, fullPolicyBody.device_owner.bedtime);
  assert.deepEqual(published.device_owner.camera, fullPolicyBody.device_owner.camera);
  assert.deepEqual(published.device_owner.focus_lock_task, fullPolicyBody.device_owner.focus_lock_task);
  assert.deepEqual(published.device_owner.quarantine, fullPolicyBody.device_owner.quarantine);
  assert.equal(published.device_owner.ice_contact, fullPolicyBody.device_owner.ice_contact);
});

test("POST section=everyday refuses identical focus start/end with HTTP 400 and preserves typed draft", async () => {
  const client = fakeClient({ revisionBody: fullPolicyBody });
  const { res, text } = await publish(client, {
    section: "everyday",
    device_owner_bedtime_start: "21:30",
    device_owner_bedtime_end: "06:30",
    device_owner_focus_enabled: "on",
    device_owner_focus_start: "15:00",
    device_owner_focus_end: "15:00",
    device_owner_ice_contact: "Draft Contact, 555-0123",
  });

  assert.equal(res.status, 400);
  assert.equal(client.rpcCalls.filter((c) => c.name === "rpc_publish_policy_v2").length, 0);
  assert.match(text, /id="device_owner_focus_end-error"/);
  assert.match(text, /Focus time must end at a different time than it starts/);
  // Other typed fields on the same form survived the refusal
  assert.match(text, /name="device_owner_bedtime_start" type="time" value="21:30"/);
  assert.match(text, /value="Draft Contact, 555-0123"/);
});

test("legacy combined POST with no section field remains backward compatible", async () => {
  const client = fakeClient({ revisionBody: fullPolicyBody });
  const { res } = await publish(client, {
    pick_com_example_video: "on",
    minutes_com_example_video: "60",
    capture_location_minutes: "20",
    managed_device_owner: "on",
    device_owner_hardening_profile: "strict",
    device_owner_bedtime_start: "22:00",
    device_owner_bedtime_end: "07:00",
  });

  assert.equal(res.status, 303);
  const pub = client.rpcCalls.find((c) => c.name === "rpc_publish_policy_v2");
  assert.ok(pub);
  assert.deepEqual(pub.args.p_body.rules.apps, [{ package: "com.example.video", daily_budget_seconds: 3600 }]);
  assert.equal(pub.args.p_body.rules.capture.location_seconds, 1200);
  assert.deepEqual(pub.args.p_body.device_owner.bedtime, { start: "22:00", end: "07:00" });
});
