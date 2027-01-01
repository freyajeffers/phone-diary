import assert from "node:assert/strict";
import test from "node:test";

process.env.PORTAL_SUPABASE_URL = process.env.PORTAL_SUPABASE_URL || "http://127.0.0.1:54321";
process.env.PORTAL_SUPABASE_ANON_KEY = process.env.PORTAL_SUPABASE_ANON_KEY || "test-anon-key";

const { Hono } = await import("hono");
const { config } = await import("../src/env.js");
const {
  formatFallbackPausePartial,
  formatFallbackPauseStarted,
  parsePauseCounts,
} = await import("../src/lib/release03.js");
const { postDeviceCommands } = await import("../src/routes/commands.js");
const { postFamilyPause } = await import("../src/routes/release03.js");
const views = await import("../src/views.js");

const FAMILY = { id: "fam-1", name: "Winslow household" };
const ACTIVE_DEVICE = {
  id: "dev-1",
  family_id: FAMILY.id,
  nickname: "Freya's phone",
  model: "Pixel 7a",
  enrollment_state: "active",
  policy_state: "active",
  last_seen_at: "2026-12-06T17:00:00Z",
};
const REVOKED_DEVICE = {
  ...ACTIVE_DEVICE,
  id: "dev-2",
  nickname: "Old tablet",
  enrollment_state: "revoked",
};

function makeDevicePageOpts(overrides = {}) {
  return {
    device: ACTIVE_DEVICE,
    policy: { id: "pol-1", current_revision: 1, status: "active" },
    revision: {
      revision: 1,
      body: {
        rules: {
          apps: [
            { package: "com.android.chrome", daily_budget_seconds: 1800 },
            { package: "com.example.games", daily_budget_seconds: 0 },
            { package: "com.example.unlimited", daily_budget_seconds: null },
            { package: "com.example.unset" },
          ],
        },
      },
      published_at: "2026-12-06T16:00:00Z",
      signing_key_id: "local-dev-1",
    },
    usageRows: [],
    commands: [],
    family: FAMILY,
    email: "parent@example.test",
    csrf: "csrf-token",
    capabilities: [],
    required: [],
    ...overrides,
  };
}

/* -------------------------------------------------------------------------- */
/* Overview quick-action row                                                   */
/* -------------------------------------------------------------------------- */

test("owners and parents see Pause, Resume, +15m, and +30m quick actions on active device cards", () => {
  for (const roleFlags of [{ isOwner: true, isParent: true }, { isOwner: false, isParent: true }]) {
    const html = views.overviewPage({
      devices: [ACTIVE_DEVICE],
      usage: { [ACTIVE_DEVICE.id]: { seconds: 600, basis: "today" } },
      family: FAMILY,
      email: "parent@example.test",
      csrf: "csrf-token",
      ...roleFlags,
    });

    assert.match(html, /action="\/f\/fam-1\/devices\/dev-1\/commands"/);
    assert.match(html, /name="return_to" value="\/f\/fam-1"/);
    assert.match(html, /name="csrf" value="csrf-token"/);
    assert.match(html, /name="kind" value="pause"/);
    assert.match(html, /name="kind" value="resume"/);
    assert.match(html, /name="kind" value="bonus_time"/);
    assert.match(html, /name="minutes" value="15"/);
    assert.match(html, /name="minutes" value="30"/);
    assert.match(html, /aria-label="Pause: Pause Freya&#39;s phone for 1 hour"/);
    assert.match(html, /aria-label="Resume: Resume Freya&#39;s phone"/);
    assert.match(html, /aria-label="\+15m: Grant 15 bonus minutes to Freya&#39;s phone"/);
    assert.match(html, /aria-label="\+30m: Grant 30 bonus minutes to Freya&#39;s phone"/);
  }
});

test("viewers and revoked device cards display no quick-action controls on overview", () => {
  const viewerHtml = views.overviewPage({
    devices: [ACTIVE_DEVICE],
    usage: { [ACTIVE_DEVICE.id]: { seconds: 600, basis: "today" } },
    family: FAMILY,
    email: "viewer@example.test",
    csrf: "csrf-token",
    isOwner: false,
    isParent: false,
  });
  assert.doesNotMatch(viewerHtml, /\/commands"/);
  assert.doesNotMatch(viewerHtml, /name="kind" value="pause"/);

  const revokedHtml = views.overviewPage({
    devices: [REVOKED_DEVICE],
    usage: { [REVOKED_DEVICE.id]: { seconds: 600, basis: "today" } },
    family: FAMILY,
    email: "owner@example.test",
    csrf: "csrf-token",
    isOwner: true,
    isParent: true,
  });
  assert.doesNotMatch(revokedHtml, /\/devices\/dev-2\/commands"/);
  assert.doesNotMatch(revokedHtml, /Quick actions for Old tablet/);
});

/* -------------------------------------------------------------------------- */
/* postDeviceCommands return_to validation                                     */
/* -------------------------------------------------------------------------- */

function commandApp(rpcCalls) {
  const client = {
    from() {
      const chain = {
        select: () => chain,
        eq: () => chain,
        maybeSingle: async () => ({ data: ACTIVE_DEVICE, error: null }),
      };
      return chain;
    },
    async rpc(name, args) {
      rpcCalls.push({ name, args });
      return { data: { id: "cmd-1" }, error: null };
    },
  };
  const app = new Hono();
  app.use("*", async (c, next) => {
    const text = await c.req.text();
    c.set("formBody", new URLSearchParams(text));
    c.set("client", client);
    c.set("family", FAMILY);
    c.set("session", { email: "parent@example.test", user_id: "user-1" });
    await next();
  });
  app.post("/f/:familyId/devices/:deviceId/commands", postDeviceCommands);
  return app;
}

test("postDeviceCommands validates return_to and returns overview actions to /f/:familyId with a flash notice", async () => {
  const rpcCalls = [];
  const app = commandApp(rpcCalls);

  const res = await app.request(`/f/${FAMILY.id}/devices/${ACTIVE_DEVICE.id}/commands`, {
    method: "POST",
    body: new URLSearchParams({ kind: "bonus_time", minutes: "30", return_to: `/f/${FAMILY.id}` }).toString(),
  });
  assert.equal(res.status, 303);
  assert.equal(res.headers.get("location"), `/f/${FAMILY.id}?notice=command-sent`);
  assert.equal(rpcCalls.length, 1);
  assert.equal(rpcCalls[0].name, "rpc_issue_command_v1");
  assert.deepEqual(rpcCalls[0].args.p_payload, { minutes: 30 });
});

test("postDeviceCommands rejects cross-origin and cross-family return_to and falls back to the device page", async () => {
  for (const badReturn of ["https://evil.example/phish", "//evil.example/phish", "/f/other-family", ""]) {
    const rpcCalls = [];
    const app = commandApp(rpcCalls);
    const body = new URLSearchParams({ kind: "pause", pause_minutes: "60" });
    if (badReturn) body.set("return_to", badReturn);
    const res = await app.request(`/f/${FAMILY.id}/devices/${ACTIVE_DEVICE.id}/commands`, {
      method: "POST",
      body: body.toString(),
    });
    assert.equal(res.status, 303);
    assert.equal(
      res.headers.get("location"),
      `/f/${FAMILY.id}/devices/${ACTIVE_DEVICE.id}?notice=command-sent`,
      `return_to=${JSON.stringify(badReturn)} must fall back to the device page`,
    );
  }
});

/* -------------------------------------------------------------------------- */
/* Device page: +15m/+30m Bonus Time chips and 0m blocked apps in override     */
/* -------------------------------------------------------------------------- */

test("device page renders +15m and +30m bonus chips alongside the custom numeric input", () => {
  const html = views.devicePage(makeDevicePageOpts());
  assert.match(html, /name="minutes" value="15" class="chip"/);
  assert.match(html, /name="minutes" value="30" class="chip"/);
  assert.match(html, /<input id="minutes" name="minutes" type="number"/);
  assert.match(html, />Grant bonus time<\/button>/);
});

test("device page includes 0m blocked apps labeled (blocked) in override_allow and excludes unlimited apps", () => {
  const html = views.devicePage(makeDevicePageOpts());
  const selectMatch = html.match(/<select id="override_package" name="override_package">([\s\S]*?)<\/select>/);
  assert.ok(selectMatch, "override_package select should be rendered");
  const options = selectMatch[1];
  assert.match(options, /<option value="com\.android\.chrome">Chrome<\/option>/);
  assert.match(options, /<option value="com\.example\.games">Games \(blocked\)<\/option>/);
  assert.doesNotMatch(options, /com\.example\.unlimited/);
  assert.doesNotMatch(options, /com\.example\.unset/);
});

/* -------------------------------------------------------------------------- */
/* Configurable Release 0.3 Family Pause gate and opt-in fallback              */
/* -------------------------------------------------------------------------- */

test("config.familyPauseFallback defaults to false", () => {
  assert.equal(config.familyPauseFallback, false);
});

test("disabled Family Pause bar points parents to per-device Pause buttons when both gate and fallback are false", () => {
  const html = views.familyPauseBar({
    family: FAMILY,
    csrf: "csrf-token",
    pause: null,
    canControl: true,
    enabled: false,
    fallbackEnabled: false,
  });
  assert.doesNotMatch(html, /action="\/f\/fam-1\/pause"/);
  assert.match(html, /per-device Pause buttons/i);
});

test("fallbackEnabled exposes Family Pause form while keeping consented media capture strictly gated", () => {
  const html = views.release03Page({
    family: FAMILY,
    email: "owner@example.test",
    csrf: "csrf-token",
    role: "owner",
    gate: { legal: false, storage: false, enabled: false },
    pause: null,
    devices: [{ ...ACTIVE_DEVICE, trust_level: "balanced", graduated: false, requests: [], artifacts: [], history: [] }],
    fallbackEnabled: true,
  });
  assert.match(html, /action="\/f\/fam-1\/pause"/);
  assert.match(html, /separate pause command to each active phone/i);
  assert.doesNotMatch(html, /action="\/f\/fam-1\/devices\/dev-1\/media"/, "media capture must remain strictly gated");
});

test("parsePauseCounts and fallback pause message helpers validate and format exact counts", () => {
  assert.deepEqual(parsePauseCounts("2", "3"), { paused: 2, total: 3 });
  assert.equal(parsePauseCounts("4", "3"), null);
  assert.equal(parsePauseCounts("-1", "3"), null);
  assert.equal(parsePauseCounts("abc", "3"), null);
  assert.match(formatFallbackPauseStarted(2, 2), /2 of 2 active phones/);
  assert.match(formatFallbackPausePartial(1, 3), /1 of 3 active phones/);
});

function familyPauseApp({ role = "owner", devices = [ACTIVE_DEVICE], failingDeviceIds = new Set(), gateError = { code: "PT503", message: "FEATURE_DISABLED" } } = {}) {
  const rpcCalls = [];
  const client = {
    from(table) {
      if (table === "family_memberships") {
        const chain = {
          select: () => chain,
          eq: () => chain,
          maybeSingle: async () => ({ data: { role }, error: null }),
        };
        return chain;
      }
      if (table === "devices") {
        const chain = {
          select: () => chain,
          eq: () => chain,
          neq: () => chain,
          order: async () => ({
            data: devices.filter((d) => d.enrollment_state !== "revoked"),
            error: null,
          }),
        };
        return chain;
      }
      throw new Error(`unexpected table ${table}`);
    },
    async rpc(name, args) {
      rpcCalls.push({ name, args });
      if (name === "rpc_issue_family_pause_v1") {
        return { data: null, error: gateError };
      }
      if (name === "rpc_issue_command_v1") {
        if (failingDeviceIds.has(args.p_device)) {
          return { data: null, error: { code: "PT500", message: "device unreachable" } };
        }
        return { data: { id: `cmd-${args.p_device}` }, error: null };
      }
      throw new Error(`unexpected rpc ${name}`);
    },
  };
  const app = new Hono();
  app.use("*", async (c, next) => {
    const text = await c.req.text();
    c.set("formBody", new URLSearchParams(text));
    c.set("client", client);
    c.set("family", FAMILY);
    c.set("session", { email: "parent@example.test", user_id: "user-1" });
    await next();
  });
  app.post("/f/:familyId/pause", postFamilyPause);
  return { app, rpcCalls };
}

test("postFamilyPause stays gated by default when familyPauseFallback is false", async () => {
  const prev = config.familyPauseFallback;
  config.familyPauseFallback = false;
  try {
    const { app, rpcCalls } = familyPauseApp();
    const res = await app.request(`/f/${FAMILY.id}/pause`, {
      method: "POST",
      body: new URLSearchParams({ minutes: "30", return_to: `/f/${FAMILY.id}` }).toString(),
    });
    assert.equal(res.status, 303);
    assert.equal(res.headers.get("location"), `/f/${FAMILY.id}?error=release-gated`);
    assert.deepEqual(rpcCalls.map((c) => c.name), ["rpc_issue_family_pause_v1"]);
  } finally {
    config.familyPauseFallback = prev;
  }
});

test("postFamilyPause fallback fans out rpc_issue_command_v1 across active devices and reports partial failure accurately", async () => {
  const prev = config.familyPauseFallback;
  config.familyPauseFallback = true;
  try {
    const secondActive = { ...ACTIVE_DEVICE, id: "dev-3", nickname: "Milo's phone" };

    // Full success across 2 active devices (revoked device excluded)
    const okRun = familyPauseApp({ devices: [ACTIVE_DEVICE, secondActive, REVOKED_DEVICE] });
    const okRes = await okRun.app.request(`/f/${FAMILY.id}/pause`, {
      method: "POST",
      body: new URLSearchParams({ minutes: "30", return_to: `/f/${FAMILY.id}` }).toString(),
    });
    assert.equal(okRes.status, 303);
    assert.equal(okRes.headers.get("location"), `/f/${FAMILY.id}?notice=pause-fallback-started&paused=2&total=2`);
    const cmdCalls = okRun.rpcCalls.filter((c) => c.name === "rpc_issue_command_v1");
    assert.equal(cmdCalls.length, 2);
    assert.deepEqual(cmdCalls.map((c) => c.args), [
      { p_device: "dev-1", p_kind: "pause", p_payload: {}, p_ttl_seconds: 1800 },
      { p_device: "dev-3", p_kind: "pause", p_payload: {}, p_ttl_seconds: 1800 },
    ]);

    // Partial failure (1 of 2 fails)
    const partialRun = familyPauseApp({
      devices: [ACTIVE_DEVICE, secondActive],
      failingDeviceIds: new Set(["dev-3"]),
    });
    const partialRes = await partialRun.app.request(`/f/${FAMILY.id}/pause`, {
      method: "POST",
      body: new URLSearchParams({ minutes: "15", return_to: `/f/${FAMILY.id}` }).toString(),
    });
    assert.equal(partialRes.status, 303);
    assert.equal(partialRes.headers.get("location"), `/f/${FAMILY.id}?error=pause-fallback-partial&paused=1&total=2`);

    // Viewer is refused without issuing commands
    const viewerRun = familyPauseApp({ role: "viewer", devices: [ACTIVE_DEVICE] });
    const viewerRes = await viewerRun.app.request(`/f/${FAMILY.id}/pause`, {
      method: "POST",
      body: new URLSearchParams({ minutes: "15" }).toString(),
    });
    assert.equal(viewerRes.status, 303);
    assert.equal(viewerRes.headers.get("location"), `/f/${FAMILY.id}/autonomy?error=release-forbidden`);
    assert.equal(viewerRun.rpcCalls.filter((c) => c.name === "rpc_issue_command_v1").length, 0);
  } finally {
    config.familyPauseFallback = prev;
  }
});
