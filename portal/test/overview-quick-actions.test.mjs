import assert from "node:assert/strict";
import test from "node:test";

import { devicePage, familyPauseBar, overviewPage } from "../src/views.js";
import { postDeviceCommands } from "../src/routes/commands.js";
import { postEndFamilyPause, postFamilyPause } from "../src/routes/release03.js";

const family = { id: "f1", name: "Jeffers Household" };
const activeDevice = {
  id: "d1",
  family_id: "f1",
  nickname: "Freya phone",
  model: "Pixel 7a",
  policy_state: "active",
  enrollment_state: "active",
  last_seen_at: new Date().toISOString(),
};
const revokedDevice = {
  id: "d2",
  family_id: "f1",
  nickname: "Old tablet",
  model: "Pixel Tablet",
  policy_state: "active",
  enrollment_state: "revoked",
  last_seen_at: new Date().toISOString(),
};

/**
 * Minimal Hono-like context stub for route handler unit tests.
 * @param {{params?: Record<string, string>, form?: Record<string, string>, rpcResult?: any, deviceRow?: any}} opts
 */
function makeContext({ params = {}, form = {}, rpcResult = { data: {}, error: null }, deviceRow = activeDevice } = {}) {
  /** @type {Array<{name: string, args: any}>} */
  const rpcCalls = [];
  /** @type {Array<{url: string, status: number}>} */
  const redirects = [];

  const formBody = new URLSearchParams(form);
  const client = {
    from() {
      return {
        select() {
          return this;
        },
        eq() {
          return this;
        },
        maybeSingle: async () => ({ data: deviceRow, error: null }),
      };
    },
    async rpc(name, args) {
      rpcCalls.push({ name, args });
      return typeof rpcResult === "function" ? rpcResult(name, args) : rpcResult;
    },
  };

  const store = new Map([
    ["client", client],
    ["session", { email: "parent@example.com", user_id: "u1", access_token: "tok" }],
    ["family", family],
    ["formBody", formBody],
  ]);

  const c = {
    req: {
      param: (key) => params[key],
      header: () => "",
      query: () => "",
      raw: new Request("https://portal.example.test/"),
    },
    get: (key) => store.get(key),
    redirect: (url, status) => {
      redirects.push({ url, status });
      return { url, status };
    },
  };

  return { c, rpcCalls, redirects };
}

/* -------------------------------------------------------------------------- */
/* Overview quick-action bar                                                  */
/* -------------------------------------------------------------------------- */

test("owners and parents see Pause, Resume, +15m, and +30m quick actions on active device cards", () => {
  for (const roleOpts of [{ isOwner: true, isParent: true }, { isOwner: false, isParent: true }]) {
    const html = overviewPage({
      devices: [activeDevice],
      usage: { d1: { seconds: 1200, basis: "today" } },
      family,
      email: "parent@example.com",
      csrf: "csrf-123",
      ...roleOpts,
    });

    assert.match(html, /class="card-actions"/);
    assert.match(html, /action="\/f\/f1\/devices\/d1\/commands"/);
    assert.match(html, /name="return_to" value="\/f\/f1"/);
    assert.match(html, /name="csrf" value="csrf-123"/);
    assert.match(html, /name="kind" value="pause"/);
    assert.match(html, /name="kind" value="resume"/);
    assert.match(html, /name="kind" value="bonus_time"[\s\S]*?name="minutes" value="15"/);
    assert.match(html, /name="kind" value="bonus_time"[\s\S]*?name="minutes" value="30"/);
    assert.match(html, />Pause<span class="sr-only"> Freya phone<\/span><\/button>/);
    assert.match(html, />Resume<span class="sr-only"> Freya phone<\/span><\/button>/);
    assert.match(html, />\+15m<span class="sr-only"> bonus time for Freya phone<\/span><\/button>/);
    assert.match(html, />\+30m<span class="sr-only"> bonus time for Freya phone<\/span><\/button>/);

    // Every quick-action form carries CSRF and return_to.
    const actionBlock = html.match(/<div class="card-actions"[\s\S]*?<\/div>/)?.[0] ?? "";
    const forms = actionBlock.match(/<form[\s\S]*?<\/form>/g) ?? [];
    assert.equal(forms.length, 4);
    for (const form of forms) {
      assert.match(form, /method="post"/);
      assert.match(form, /name="csrf" value="csrf-123"/);
      assert.match(form, /name="return_to" value="\/f\/f1"/);
    }
  }
});

test("viewers and revoked device cards never see quick-action buttons", () => {
  const viewerHtml = overviewPage({
    devices: [activeDevice],
    usage: {},
    family,
    email: "viewer@example.com",
    csrf: "csrf-123",
    isOwner: false,
    isParent: false,
    release: { gate: { legal: false, storage: false, enabled: false }, role: "viewer", pause: null, devices: [] },
  });
  assert.doesNotMatch(viewerHtml, /class="card-actions"/);
  assert.doesNotMatch(viewerHtml, /\/devices\/d1\/commands/);

  const revokedHtml = overviewPage({
    devices: [activeDevice, revokedDevice],
    usage: {},
    family,
    email: "parent@example.com",
    csrf: "csrf-123",
    isOwner: true,
    isParent: true,
  });
  assert.match(revokedHtml, /action="\/f\/f1\/devices\/d1\/commands"/);
  assert.doesNotMatch(revokedHtml, /action="\/f\/f1\/devices\/d2\/commands"/);
});

/* -------------------------------------------------------------------------- */
/* Overview Family Pause decoupled from Release 0.3 media sign-offs           */
/* -------------------------------------------------------------------------- */

test("overview familyPauseBar renders pause controls with return_to even when media gate is disabled", () => {
  const html = overviewPage({
    devices: [activeDevice],
    usage: {},
    family,
    email: "parent@example.com",
    csrf: "csrf-123",
    isOwner: true,
    isParent: true,
    release: {
      gate: { legal: false, storage: false, enabled: false },
      role: "owner",
      pause: null,
      devices: [],
    },
  });
  assert.match(html, /action="\/f\/f1\/pause"/);
  assert.match(html, /action="\/f\/f1\/pause"[\s\S]*?name="return_to" value="\/f\/f1"/);
});

test("live familyPauseBar includes return_to on the End pause form when supplied", () => {
  const future = new Date(Date.now() + 30 * 60 * 1000).toISOString();
  const html = familyPauseBar({
    family,
    csrf: "csrf-123",
    pause: { id: "p1", device_count: 2, reason: "Bedtime", expires_at: future },
    canControl: true,
    returnTo: "/f/f1",
  });
  assert.match(html, /action="\/f\/f1\/pause\/end"/);
  assert.match(html, /name="return_to" value="\/f\/f1"/);
});

/* -------------------------------------------------------------------------- */
/* Route return_to validation and bonus_preset handling                       */
/* -------------------------------------------------------------------------- */

test("postDeviceCommands redirects back to validated return_to with command-sent flash", async () => {
  const { c, rpcCalls, redirects } = makeContext({
    params: { deviceId: "d1" },
    form: { kind: "pause", pause_minutes: "60", return_to: "/f/f1" },
  });
  await postDeviceCommands(c);

  assert.equal(rpcCalls.length, 1);
  assert.equal(rpcCalls[0].name, "rpc_issue_command_v1");
  assert.equal(rpcCalls[0].args.p_kind, "pause");
  assert.equal(rpcCalls[0].args.p_ttl_seconds, 3600);
  assert.deepEqual(redirects, [{ url: "/f/f1?notice=command-sent", status: 303 }]);
});

test("postDeviceCommands rejects external return_to values and falls back to device page", async () => {
  for (const hostile of ["https://evil.example/f/f1", "//evil.example/f/f1", "javascript:alert(1)"]) {
    const { c, redirects } = makeContext({
      params: { deviceId: "d1" },
      form: { kind: "resume", return_to: hostile },
    });
    await postDeviceCommands(c);
    assert.deepEqual(redirects, [{ url: "/f/f1/devices/d1?notice=command-sent", status: 303 }]);
  }
});

test("postDeviceCommands honors bonus_preset chips over the numeric minutes input", async () => {
  const { c, rpcCalls, redirects } = makeContext({
    params: { deviceId: "d1" },
    form: { kind: "bonus_time", minutes: "45", bonus_preset: "30" },
  });
  await postDeviceCommands(c);

  assert.equal(rpcCalls.length, 1);
  assert.deepEqual(rpcCalls[0].args.p_payload, { minutes: 30 });
  assert.deepEqual(redirects, [{ url: "/f/f1/devices/d1?notice=command-sent", status: 303 }]);
});

test("postFamilyPause and postEndFamilyPause honor validated return_to and block open redirects", async () => {
  const start = makeContext({ form: { minutes: "30", reason: "Dinner", return_to: "/f/f1" } });
  await postFamilyPause(start.c);
  assert.equal(start.rpcCalls[0].name, "rpc_issue_family_pause_v1");
  assert.deepEqual(start.redirects, [{ url: "/f/f1?notice=pause-started", status: 303 }]);

  const end = makeContext({ form: { return_to: "/f/f1" } });
  await postEndFamilyPause(end.c);
  assert.equal(end.rpcCalls[0].name, "rpc_end_family_pause_v1");
  assert.deepEqual(end.redirects, [{ url: "/f/f1?notice=pause-ended", status: 303 }]);

  const hostile = makeContext({ form: { minutes: "30", return_to: "//evil.example/steal" } });
  await postFamilyPause(hostile.c);
  assert.deepEqual(hostile.redirects, [{ url: "/f/f1/autonomy?notice=pause-started", status: 303 }]);
});

/* -------------------------------------------------------------------------- */
/* Device page: bonus-time chips and blocked (0m) app overrides               */
/* -------------------------------------------------------------------------- */

test("devicePage shows +15m and +30m bonus chips alongside numeric input and lists 0m blocked apps in override_allow", () => {
  const html = devicePage({
    device: activeDevice,
    policy: { id: "p1", current_revision: 1, status: "active" },
    revision: {
      revision: 1,
      body: {
        rules: {
          apps: [
            { package: "com.example.youtube", daily_budget_seconds: 1800 },
            { package: "com.example.games", daily_budget_seconds: 0 },
          ],
        },
      },
      published_at: new Date().toISOString(),
      signing_key_id: "k1",
    },
    usageRows: [],
    commands: [],
    family,
    email: "parent@example.com",
    csrf: "csrf-123",
  });

  // Bonus time quick chips beside custom numeric input
  assert.match(html, /name="bonus_preset" value="15"/);
  assert.match(html, /name="bonus_preset" value="30"/);
  assert.match(html, /id="minutes" name="minutes" type="number"/);

  // Blocked (0m) app appears in override_allow dropdown with (blocked) label
  assert.match(html, /<option value="com\.example\.youtube">Youtube<\/option>/);
  assert.match(html, /<option value="com\.example\.games">Games \(blocked\)<\/option>/);
});

test("postDeviceCommands issues a valid override_allow command for a blocked app", async () => {
  const { c, rpcCalls, redirects } = makeContext({
    params: { deviceId: "d1" },
    form: { kind: "override_allow", override_package: "com.example.games", override_minutes: "30" },
  });
  await postDeviceCommands(c);

  assert.equal(rpcCalls.length, 1);
  assert.equal(rpcCalls[0].name, "rpc_issue_command_v1");
  assert.equal(rpcCalls[0].args.p_kind, "override_allow");
  assert.deepEqual(rpcCalls[0].args.p_payload, { package: "com.example.games", minutes: 30 });
  assert.equal(rpcCalls[0].args.p_ttl_seconds, 1800);
  assert.deepEqual(redirects, [{ url: "/f/f1/devices/d1?notice=command-sent", status: 303 }]);
});
