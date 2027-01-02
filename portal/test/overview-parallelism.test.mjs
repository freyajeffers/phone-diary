// @ts-check
// Concurrency, wave-depth, role-reuse, and ordering guarantees for GET /f/:familyId.
//
// `GET /f/:familyId` previously executed `11 + 4 * D` serial Supabase round-trips per
// request (27 serial calls for a 4-device household). These tests pin the parallelized
// execution plan:
//   Wave 1 (familyGuard):   getFamily
//   Wave 2 (familyGuard):   familyRole || pendingAsksCount
//   Wave 3 (getFamilyPage): familyDeletionStatus || listDevices || releaseOverview
//   Wave 4 (getFamilyPage): per-device (pendingTimeRequests, latestGuardEvent, deviceApps,
//                           deviceCapabilities, deviceUsage) || homeStatus (owner/parent)
//   Wave 5 (getFamilyPage): per-device usageForDate || latestLocation (owner/parent)

import assert from "node:assert/strict";
import test from "node:test";
import { Hono } from "hono";

// Ensure Supabase client creation succeeds in unit tests when no local stack env is loaded.
process.env.SUPABASE_ANON_KEY ||= "test-anon-key";

const { config } = await import("../src/env.js");
const { getFamilyPage } = await import("../src/routes/home.js");
const { familyGuard } = await import("../src/routes/middleware.js");
const { encodeSession } = await import("../src/session.js");
const { readSource } = await import("./source-bundle.mjs");

const FAMILY_ID = "11111111-1111-1111-1111-111111111111";
const USER_ID = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";

const FOUR_DEVICES = [
  { id: "d1", nickname: "Alex phone", model: "Pixel 7a", policy_state: "active", last_seen_at: "2026-12-20T10:00:00Z" },
  { id: "d2", nickname: "Blair phone", model: "Pixel 8", policy_state: "active", last_seen_at: "2026-12-20T10:05:00Z" },
  { id: "d3", nickname: "Casey phone", model: "Pixel 8a", policy_state: "active", last_seen_at: "2026-12-20T10:10:00Z" },
  { id: "d4", nickname: "Devon phone", model: "Pixel 9", policy_state: "active", last_seen_at: "2026-12-20T10:15:00Z" },
];

const sleep = (/** @type {number} */ ms) => new Promise((resolve) => setTimeout(resolve, ms));

/**
 * Computes the serial wave depth from a list of `{ name, start, end }` intervals.
 * Two operations that overlap in time (`a.start < b.end && b.start < a.end`) belong to
 * parallel work; the longest chain of strictly sequential operations (`a.end <= b.start`)
 * is the serial round-trip depth.
 *
 * @param {Array<{ name: string, start: number, end: number }>} spans
 */
function serialWaveDepth(spans) {
  if (spans.length === 0) return 0;
  const sorted = [...spans].sort((a, b) => a.start - b.start || a.end - b.end);
  const dp = new Array(sorted.length).fill(1);
  for (let i = 0; i < sorted.length; i++) {
    for (let j = 0; j < i; j++) {
      if (sorted[j].end <= sorted[i].start) {
        dp[i] = Math.max(dp[i], dp[j] + 1);
      }
    }
  }
  return Math.max(...dp);
}

/**
 * Checks whether two named operations overlapped in flight at least once.
 *
 * @param {Array<{ name: string, start: number, end: number }>} spans
 * @param {string} nameA
 * @param {string} nameB
 */
function overlapped(spans, nameA, nameB) {
  const aList = spans.filter((s) => s.name === nameA);
  const bList = spans.filter((s) => s.name === nameB);
  return aList.some((a) => bList.some((b) => a.start < b.end && b.start < a.end));
}

/**
 * Builds an instrumented mock Supabase client for direct `getFamilyPage` tests.
 *
 * @param {{
 *   devices?: any[],
 *   delayMs?: number,
 *   delayFor?: (op: string, id?: string) => number,
 *   deviceUsageHandler?: (deviceId: string) => Promise<{ data: any, error: any }>,
 *   homeStatusThrows?: boolean,
 *   asksByDevice?: Record<string, any[]>,
 *   appsByDevice?: Record<string, Array<{ package_name: string, label: string }>>,
 *   capsByDevice?: Record<string, any[]>,
 *   guardByDevice?: Record<string, any>,
 *   bucketsByDevice?: Record<string, any[]>,
 * }} [opts]
 */
function createMockClient(opts = {}) {
  const {
    devices = FOUR_DEVICES,
    delayMs = 0,
    delayFor,
    deviceUsageHandler,
    homeStatusThrows = false,
    asksByDevice = {},
    appsByDevice = {},
    capsByDevice = {},
    guardByDevice = {},
    bucketsByDevice = {},
  } = opts;

  /** @type {Array<{ name: string, id?: string, start: number, end: number }>} */
  const spans = [];
  let inFlight = 0;
  let maxInFlight = 0;

  /**
   * @template T
   * @param {string} name
   * @param {string | undefined} id
   * @param {() => Promise<T>} fn
   */
  async function track(name, id, fn) {
    const start = performance.now();
    inFlight++;
    if (inFlight > maxInFlight) maxInFlight = inFlight;
    const wait = delayFor ? delayFor(name, id) : delayMs;
    try {
      if (wait > 0) await sleep(wait);
      return await fn();
    } finally {
      const end = performance.now();
      inFlight--;
      spans.push({ name, id, start, end });
    }
  }

  const client = {
    spans,
    get maxInFlight() {
      return maxInFlight;
    },
    from(/** @type {string} */ table) {
      /** @type {Record<string, any>} */
      const eqFilters = {};
      const builder = {
        select: () => builder,
        eq(/** @type {string} */ col, /** @type {any} */ val) {
          eqFilters[col] = val;
          return builder;
        },
        neq: () => builder,
        order: () => builder,
        limit: () => builder,
        maybeSingle: () =>
          track(`table:${table}`, eqFilters.id ?? eqFilters.family_id, async () => {
            if (table === "family_memberships") return { data: { role: "owner" }, error: null };
            return { data: null, error: null };
          }),
        then(/** @type {(v: any) => any} */ resolve, /** @type {(e: any) => any} */ reject) {
          return track(`table:${table}`, eqFilters.device_id ?? eqFilters.family_id, async () => {
            if (table === "devices") return { data: devices, error: null };
            if (table === "time_requests") {
              return { data: asksByDevice[eqFilters.device_id] ?? [], error: null };
            }
            if (table === "usage_buckets") {
              return { data: bucketsByDevice[eqFilters.device_id] ?? [], error: null };
            }
            if (table === "device_capabilities") {
              return { data: capsByDevice[eqFilters.device_id] ?? [], error: null };
            }
            return { data: [], error: null };
          }).then(resolve, reject);
        },
      };
      return builder;
    },
    rpc(/** @type {string} */ name, /** @type {any} */ args = {}) {
      const id = args.p_device ?? args.p_family;
      return track(`rpc:${name}`, id, async () => {
        if (name === "rpc_family_deletion_status_v1") return { data: null, error: null };
        if (name === "rpc_release03_overview_v1") {
          return { data: { gate: { legal: false, storage: false, enabled: false }, role: "owner", pause: null, devices: [] }, error: null };
        }
        if (name === "rpc_latest_guard_event_v1") {
          return { data: guardByDevice[args.p_device] ?? null, error: null };
        }
        if (name === "rpc_device_apps_v1") {
          return { data: appsByDevice[args.p_device] ?? [], error: null };
        }
        if (name === "rpc_device_usage_v1") {
          if (deviceUsageHandler) return await deviceUsageHandler(args.p_device);
          return { data: { seconds: 1200, basis: "today", local_day: "2026-12-20" }, error: null };
        }
        if (name === "rpc_home_status_v1") {
          if (homeStatusThrows) throw new Error("audit log unavailable");
          return {
            data: {
              home: { latitude: 39.5, longitude: -119.8, radius_m: 150, set_at: "2026-12-01T10:00:00Z" },
              devices: devices.map((d) => ({
                device_id: d.id,
                observed_at: "2026-12-20T10:00:00Z",
                distance_m: 30,
                accuracy_m: 10,
                precision: "exact",
              })),
            },
            error: null,
          };
        }
        if (name === "rpc_latest_location_v1") {
          return {
            data: { available: true, latitude: 39.5, longitude: -119.8, accuracy_m: 10, observed_at: "2026-12-20T10:00:00Z" },
            error: null,
          };
        }
        return { data: null, error: null };
      });
    },
  };
  return client;
}

/**
 * Mounts `getFamilyPage` with pre-populated `familyGuard` context.
 *
 * @param {any} client
 * @param {{ role?: string, family?: any }} [opts]
 */
function routeApp(client, { role = "owner", family = { id: FAMILY_ID, name: "Winslow household", deletion_state: "active" } } = {}) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("client", client);
    c.set("family", { ...family, role });
    c.set("session", { email: "parent@example.test", user_id: USER_ID });
    c.set("pendingAsksCount", 0);
    await next();
  });
  app.get("/f/:familyId", getFamilyPage);
  return app;
}

/**
 * Runs a full `familyGuard` + `getFamilyPage` request by intercepting PostgREST calls
 * via `globalThis.fetch`, recording every Supabase round-trip with timestamps.
 *
 * @param {{
 *   role?: string,
 *   devices?: any[],
 *   delayMs?: number,
 *   failPendingAsksCount?: boolean,
 * }} [opts]
 */
async function runFullOverviewRequest({
  role = "owner",
  devices = FOUR_DEVICES,
  delayMs = 20,
  failPendingAsksCount = false,
} = {}) {
  /** @type {Array<{ name: string, start: number, end: number }>} */
  const spans = [];
  const origFetch = globalThis.fetch;

  const session = {
    access_token: "test-access-token",
    refresh_token: "test-refresh-token",
    expires_at: Math.floor(Date.now() / 1000) + 3600,
    email: "parent@example.test",
    user_id: USER_ID,
    sid: "sess-1",
  };
  const cookieHeader = `${config.cookieName}=${encodeSession(session)}`;

  globalThis.fetch = async (input, init) => {
    const url = new URL(typeof input === "string" ? input : input instanceof URL ? input.href : input.url);
    const method = (init?.method ?? "GET").toUpperCase();
    const path = url.pathname;

    // Session touch is part of loadSession, not a family/overview data query.
    if (path.endsWith("/rpc/rpc_portal_session_touch_v1")) {
      return new Response(JSON.stringify({ ok: true }), {
        status: 200,
        headers: { "content-type": "application/json" },
      });
    }

    const opName = path.includes("/rpc/")
      ? `rpc:${path.split("/rpc/")[1]}`
      : method === "HEAD"
        ? `head:${path.split("/rest/v1/")[1]}`
        : `table:${path.split("/rest/v1/")[1]}`;

    const start = performance.now();
    if (delayMs > 0) await sleep(delayMs);

    /** @type {Response} */
    let response;
    if (opName === "table:families") {
      response = new Response(JSON.stringify({ id: FAMILY_ID, name: "Winslow household", deletion_state: "active" }), {
        status: 200,
        headers: { "content-type": "application/vnd.pgrst.object+json" },
      });
    } else if (opName === "table:family_memberships") {
      response = new Response(JSON.stringify({ role }), {
        status: 200,
        headers: { "content-type": "application/vnd.pgrst.object+json" },
      });
    } else if (opName === "head:time_requests") {
      if (failPendingAsksCount) {
        response = new Response(JSON.stringify({ message: "db error" }), {
          status: 500,
          headers: { "content-type": "application/json" },
        });
      } else {
        response = new Response(null, {
          status: 200,
          headers: { "content-range": "*/2" },
        });
      }
    } else if (opName === "table:devices") {
      response = new Response(JSON.stringify(devices), {
        status: 200,
        headers: { "content-type": "application/json" },
      });
    } else if (opName === "rpc:rpc_family_deletion_status_v1") {
      response = new Response(JSON.stringify(null), {
        status: 200,
        headers: { "content-type": "application/json" },
      });
    } else if (opName === "rpc:rpc_release03_overview_v1") {
      response = new Response(
        JSON.stringify({ gate: { legal: false, storage: false, enabled: false }, role, pause: null, devices: [] }),
        { status: 200, headers: { "content-type": "application/json" } },
      );
    } else if (opName === "table:time_requests" || opName === "table:usage_buckets" || opName === "table:device_capabilities" || opName === "rpc:rpc_device_apps_v1") {
      response = new Response(JSON.stringify([]), {
        status: 200,
        headers: { "content-type": "application/json" },
      });
    } else if (opName === "rpc:rpc_latest_guard_event_v1") {
      response = new Response(JSON.stringify(null), {
        status: 200,
        headers: { "content-type": "application/json" },
      });
    } else if (opName === "rpc:rpc_device_usage_v1") {
      if (role === "viewer") {
        response = new Response(JSON.stringify({ code: "PT403", message: "FORBIDDEN" }), {
          status: 403,
          headers: { "content-type": "application/json" },
        });
      } else {
        response = new Response(JSON.stringify({ seconds: 900, basis: "today", local_day: "2026-12-20" }), {
          status: 200,
          headers: { "content-type": "application/json" },
        });
      }
    } else if (opName === "rpc:rpc_home_status_v1") {
      response = new Response(
        JSON.stringify({
          home: { latitude: 39.5, longitude: -119.8, radius_m: 150, set_at: "2026-12-01T10:00:00Z" },
          devices: devices.map((d) => ({
            device_id: d.id,
            observed_at: "2026-12-20T10:00:00Z",
            distance_m: 25,
            accuracy_m: 10,
            precision: "exact",
          })),
        }),
        { status: 200, headers: { "content-type": "application/json" } },
      );
    } else if (opName === "rpc:rpc_latest_location_v1") {
      response = new Response(
        JSON.stringify({ available: true, latitude: 39.5, longitude: -119.8, accuracy_m: 10, observed_at: "2026-12-20T10:00:00Z" }),
        { status: 200, headers: { "content-type": "application/json" } },
      );
    } else {
      response = new Response(JSON.stringify([]), {
        status: 200,
        headers: { "content-type": "application/json" },
      });
    }

    const end = performance.now();
    spans.push({ name: opName, start, end });
    return response;
  };

  try {
    const app = new Hono();
    app.use("/f/*", familyGuard);
    app.get("/f/:familyId", getFamilyPage);

    const reqStart = performance.now();
    const res = await app.request(`http://127.0.0.1/f/${FAMILY_ID}`, {
      headers: { cookie: cookieHeader },
    });
    const elapsedMs = performance.now() - reqStart;
    const html = await res.text();
    return { res, html, spans, elapsedMs };
  } finally {
    globalThis.fetch = origFetch;
  }
}

// ---------------------------------------------------------------------------
// 1. Role reuse and familyGuard parallelism
// ---------------------------------------------------------------------------

test("GET /f/:familyId queries familyRole once in familyGuard and never in getFamilyPage", async () => {
  const { res, spans } = await runFullOverviewRequest({ role: "owner", delayMs: 25 });
  assert.equal(res.status, 200);

  const roleCalls = spans.filter((s) => s.name === "table:family_memberships");
  assert.equal(roleCalls.length, 1, "familyRole must be called exactly once per request");

  // And familyRole + pendingAsksCount run concurrently in familyGuard.
  assert.ok(
    overlapped(spans, "table:family_memberships", "head:time_requests"),
    "familyRole and pendingAsksCount must overlap in flight",
  );

  // Direct call to getFamilyPage must never query family_memberships at all.
  const client = createMockClient({ delayMs: 0 });
  const directRes = await routeApp(client, { role: "parent" }).request(`/f/${FAMILY_ID}`);
  assert.equal(directRes.status, 200);
  assert.equal(
    client.spans.filter((s) => s.name === "table:family_memberships").length,
    0,
    "getFamilyPage must reuse family.role without calling familyRole",
  );
});

test("familyGuard falls back to pendingAsksCount = 0 when the count query fails", async () => {
  const { res, html } = await runFullOverviewRequest({
    role: "owner",
    delayMs: 5,
    failPendingAsksCount: true,
  });
  assert.equal(res.status, 200);
  assert.doesNotMatch(html, /class="pill"/, "failed pendingAsksCount renders no badge");
});

// ---------------------------------------------------------------------------
// 2. Concurrency, wave depth (<= 5 waves), and 4x+ latency reduction
// ---------------------------------------------------------------------------

test("4-device household overlaps independent queries and completes in at most 5 serial waves", async () => {
  const delayMs = 25;
  const { res, spans, elapsedMs } = await runFullOverviewRequest({
    role: "owner",
    devices: FOUR_DEVICES,
    delayMs,
  });
  assert.equal(res.status, 200);

  // Wave 2: familyRole || pendingAsksCount
  assert.ok(overlapped(spans, "table:family_memberships", "head:time_requests"));

  // Wave 3: familyDeletionStatus || listDevices || releaseOverview
  assert.ok(overlapped(spans, "rpc:rpc_family_deletion_status_v1", "table:devices"));
  assert.ok(overlapped(spans, "table:devices", "rpc:rpc_release03_overview_v1"));

  // Wave 4: per-device calls + homeStatus all overlap in flight
  for (const op of [
    "table:time_requests",
    "rpc:rpc_latest_guard_event_v1",
    "rpc:rpc_device_apps_v1",
    "table:device_capabilities",
    "rpc:rpc_home_status_v1",
  ]) {
    assert.ok(
      overlapped(spans, "rpc:rpc_device_usage_v1", op),
      `rpc_device_usage_v1 must overlap in flight with ${op}`,
    );
  }

  // Wave 5: usageForDate and latestLocation overlap in flight
  assert.ok(
    overlapped(spans, "table:usage_buckets", "rpc:rpc_latest_location_v1"),
    "usageForDate and latestLocation must overlap in flight",
  );

  // Total serial wave depth must be at most 5 hops.
  const depth = serialWaveDepth(spans);
  assert.ok(depth <= 5, `expected serial wave depth <= 5, got ${depth}`);

  // Latency simulation: 4 devices previously required 11 + 4 * 4 = 27 serial round-trips.
  const serialBaselineMs = (11 + 4 * FOUR_DEVICES.length) * delayMs;
  const speedup = serialBaselineMs / elapsedMs;
  assert.ok(
    speedup >= 4,
    `expected at least 4x reduction vs 27-hop serial baseline (${serialBaselineMs}ms), got ${elapsedMs.toFixed(1)}ms (${speedup.toFixed(2)}x)`,
  );
});

// ---------------------------------------------------------------------------
// 3. Role guardrails, error handling, and deterministic ordering
// ---------------------------------------------------------------------------

test("viewer receives 403 denialPage, leaks no usage, and never triggers homePicture", async () => {
  const { res, html, spans } = await runFullOverviewRequest({
    role: "viewer",
    devices: FOUR_DEVICES,
    delayMs: 5,
  });
  assert.equal(res.status, 403);
  assert.match(html, /You can(?:&#39;|')t see this/);
  assert.doesNotMatch(html, /FORBIDDEN/);
  assert.equal(
    spans.filter((s) => s.name === "rpc:rpc_home_status_v1").length,
    0,
    "viewer request must never invoke rpc_home_status_v1",
  );
  assert.equal(
    spans.filter((s) => s.name === "rpc:rpc_latest_location_v1").length,
    0,
    "viewer request must never invoke rpc_latest_location_v1",
  );
});

test("deviceUsage 403/404 handling is deterministic in devices order even when later devices fail faster", async () => {
  // d1 fails slowly with FORBIDDEN (403); d2 fails immediately with NOT_FOUND (404).
  // Because d1 comes first in `devices`, the 403 denialPage must win.
  const client = createMockClient({
    devices: FOUR_DEVICES.slice(0, 2),
    delayFor: (op, id) => (op === "rpc:rpc_device_usage_v1" && id === "d1" ? 30 : 1),
    deviceUsageHandler: async (deviceId) => {
      if (deviceId === "d1") return { data: null, error: { code: "PT403", message: "FORBIDDEN" } };
      return { data: null, error: { code: "PT404", message: "NOT_FOUND" } };
    },
  });
  const res403 = await routeApp(client, { role: "parent" }).request(`/f/${FAMILY_ID}`);
  assert.equal(res403.status, 403);

  // Reverse: d1 fails slowly with NOT_FOUND (404); d2 fails immediately with FORBIDDEN (403).
  // Because d1 comes first in `devices`, the 404 errorPage must win.
  const client404 = createMockClient({
    devices: FOUR_DEVICES.slice(0, 2),
    delayFor: (op, id) => (op === "rpc:rpc_device_usage_v1" && id === "d1" ? 30 : 1),
    deviceUsageHandler: async (deviceId) => {
      if (deviceId === "d1") return { data: null, error: { code: "PT404", message: "NOT_FOUND" } };
      return { data: null, error: { code: "PT403", message: "FORBIDDEN" } };
    },
  });
  const res404 = await routeApp(client404, { role: "parent" }).request(`/f/${FAMILY_ID}`);
  assert.equal(res404.status, 404);
  const body404 = await res404.text();
  assert.match(body404, /That device is not part of this family\./);
});

test("homePicture audit failure still renders all device cards with the fallback notice", async () => {
  const client = createMockClient({
    devices: FOUR_DEVICES,
    homeStatusThrows: true,
  });
  const res = await routeApp(client, { role: "owner" }).request(`/f/${FAMILY_ID}`);
  assert.equal(res.status, 200);
  const html = await res.text();
  assert.match(html, /Where everyone is cannot be shown right now/);
  for (const device of FOUR_DEVICES) {
    assert.ok(html.includes(device.nickname), `device card for ${device.nickname} must still render`);
  }
});

test("asks, appLabels, and guardOff preserve deterministic devices order under out-of-order completion", async () => {
  const devices = FOUR_DEVICES.slice(0, 2);
  // Make d1 slower than d2 so d2 resolves first on every query.
  const client = createMockClient({
    devices,
    delayFor: (_op, id) => (id === "d1" ? 25 : 2),
    asksByDevice: {
      d1: [{ id: "ask-1", package_name: "com.example.first", minutes_requested: 15, note: "First ask", created_at: "2026-12-20T09:00:00Z" }],
      d2: [{ id: "ask-2", package_name: "com.example.second", minutes_requested: 30, note: "Second ask", created_at: "2026-12-20T09:05:00Z" }],
    },
    appsByDevice: {
      d1: [{ package_name: "com.example.first", label: "First App" }],
      d2: [{ package_name: "com.example.second", label: "Second App" }],
    },
    capsByDevice: {
      d1: [{ capability: "accessibility", state: "denied", checked_at: "2026-12-20T10:00:00Z" }],
      d2: [{ capability: "accessibility", state: "denied", checked_at: "2026-12-20T10:01:00Z" }],
    },
    bucketsByDevice: {
      d1: [{ package_name: "com.example.first", category: "game", foreground_seconds: 600, completeness: "full" }],
      d2: [{ package_name: "com.example.second", category: "game", foreground_seconds: 900, completeness: "full" }],
    },
  });

  const res = await routeApp(client, { role: "owner" }).request(`/f/${FAMILY_ID}`);
  assert.equal(res.status, 200);
  const html = await res.text();

  // Both app labels resolved and rendered.
  assert.ok(html.includes("First App"), "d1 app label should resolve");
  assert.ok(html.includes("Second App"), "d2 app label should resolve");

  // Asks appear in `devices` order (d1 before d2), not completion order.
  const firstAskIdx = html.indexOf("First ask");
  const secondAskIdx = html.indexOf("Second ask");
  assert.ok(firstAskIdx > -1 && secondAskIdx > -1, "both asks should render");
  assert.ok(firstAskIdx < secondAskIdx, "asks must preserve devices order");

  // Guard-off alert counts both devices.
  assert.match(html, /not being enforced on 2 phones/);
});

// ---------------------------------------------------------------------------
// 4. Regression guard against reverting to sequential per-device loops
// ---------------------------------------------------------------------------

test("getFamilyPage does not call familyRole or await per-device queries inside a for loop", () => {
  const source = readSource("src/routes/home.js");
  const routeStart = source.indexOf("export async function getFamilyPage");
  assert.ok(routeStart > 0, "getFamilyPage should exist in src/routes/home.js");
  const routeBody = source.slice(routeStart);

  assert.doesNotMatch(routeBody, /\bfamilyRole\s*\(/, "getFamilyPage must reuse family.role instead of calling familyRole");
  assert.doesNotMatch(
    source,
    /for\s*\([^)]*\)\s*\{[\s\S]*?await\s+(?:deviceUsage|deviceApps|usageForDate|deviceCapabilities)\s*\(/,
    "per-device queries must not be awaited sequentially inside a for loop",
  );
});
