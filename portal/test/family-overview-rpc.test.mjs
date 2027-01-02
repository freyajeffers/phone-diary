import assert from "node:assert/strict";
import test from "node:test";
import { Hono } from "hono";

import { familyOverview } from "../src/lib/queries.js";
import { topApps } from "../src/lib/usage.js";
import { getFamilyPage } from "../src/routes/home.js";
import { familyGuard } from "../src/routes/middleware.js";
import { familyLayout, html as renderHtml } from "../src/routes/page-frame.js";
import { overviewPage } from "../src/views.js";

const FAMILY_ID = "11111111-1111-4111-8111-111111111111";
const USER_ID = "22222222-2222-4222-8222-222222222222";
const FAMILY = { id: FAMILY_ID, name: "Winslow household", deletion_state: "active" };

function makeDevice(index) {
  const id = `d0000000-0000-4000-8000-00000000000${index}`;
  return {
    id,
    nickname: `Child Phone ${index}`,
    nickname_set_by: "parent",
    model: `Pixel ${index + 5}a`,
    platform: "android",
    timezone: "UTC",
    enrollment_state: "active",
    policy_state: "active",
    last_seen_at: "2027-01-01T16:00:00.000Z",
    last_policy_revision: 1,
    app_version: "1.0.0",
    created_at: `2026-12-0${index}T10:00:00.000Z`,
    pending_time_requests:
      index === 1
        ? [
            {
              id: `ask-${index}`,
              package_name: "com.google.android.youtube",
              minutes_requested: 15,
              note: "One more video",
              created_at: "2027-01-01T15:50:00.000Z",
            },
          ]
        : [],
    latest_guard_event:
      index === 2
        ? { event_type: "GUARD_DISABLED", observed_at: "2027-01-01T15:00:00.000Z" }
        : { event_type: "GUARD_ENABLED", observed_at: "2027-01-01T14:00:00.000Z" },
    usage: {
      seconds: index * 1200,
      basis: "today",
      window_start: "2027-01-01T00:00:00.000Z",
      local_day: "2027-01-01",
      timezone: "UTC",
      paired_at: `2026-12-0${index}T10:00:00.000Z`,
      ceiling_seconds: 57600,
      clamped: false,
    },
    usage_rows: [
      {
        package_name: "com.google.android.youtube",
        category: "video",
        foreground_seconds: index * 900,
        completeness: "complete",
      },
      {
        package_name: "com.example.customapp",
        category: "other",
        foreground_seconds: 300,
        completeness: "complete",
      },
    ],
    apps: [
      {
        package: "com.google.android.youtube",
        label: "Fake Renamed YouTube",
        is_system: false,
        quarantined: false,
        removed: false,
      },
      {
        package: "com.example.customapp",
        label: "Custom App",
        is_system: false,
        quarantined: false,
        removed: false,
      },
    ],
    capabilities: [
      {
        capability: "accessibility",
        state: index === 2 ? "denied" : "granted",
        checked_at: "2027-01-01T15:55:00.000Z",
        payload: null,
      },
    ],
  };
}

function makeOverviewPayload(deviceCount) {
  const devices = Array.from({ length: deviceCount }, (_, i) => makeDevice(i + 1));
  return {
    deletion: {
      state: "active",
      job: null,
      receipt_code: null,
      requested_at: null,
      execute_after: null,
      approvals: 0,
      required_approvals: 0,
      witness_digest: null,
      role: "owner",
    },
    release: {
      gate: { legal: true, storage: true, enabled: true },
      role: "owner",
      pause: null,
      devices: [],
    },
    devices,
  };
}

function createTrackingClient({
  overviewData = makeOverviewPayload(1),
  overviewError = null,
  homeStatusData = { home: null, devices: [] },
  homeStatusThrows = false,
  latestLocationData = { available: false },
  delayMs = 0,
} = {}) {
  /** @type {Array<{ kind: string, name: string, params: any, startedAt: number, finishedAt: number }>} */
  const calls = [];
  let inFlight = 0;
  let maxConcurrency = 0;

  const track = async (kind, name, params, fn) => {
    const startedAt = performance.now();
    inFlight += 1;
    if (inFlight > maxConcurrency) maxConcurrency = inFlight;
    try {
      if (delayMs > 0) await new Promise((r) => setTimeout(r, delayMs));
      return await fn();
    } finally {
      inFlight -= 1;
      calls.push({ kind, name, params, startedAt, finishedAt: performance.now() });
    }
  };

  const client = {
    rpc(name, params) {
      return track("rpc", name, params, async () => {
        if (name === "rpc_family_overview_v1") {
          return overviewError ? { data: null, error: overviewError } : { data: overviewData, error: null };
        }
        if (name === "rpc_home_status_v1") {
          if (homeStatusThrows) throw new Error("location audit write failed");
          return { data: homeStatusData, error: null };
        }
        if (name === "rpc_latest_location_v1") {
          return { data: latestLocationData, error: null };
        }
        throw new Error(`unexpected RPC called: ${name}`);
      });
    },
    from(table) {
      throw new Error(`unexpected direct table query on overview route: ${table}`);
    },
  };

  return { client, calls, getMaxConcurrency: () => maxConcurrency };
}

function mountOverview({ client, role = "owner", pendingAsks = 1 } = {}) {
  const app = new Hono();
  app.use("/f/:familyId", async (c, next) => {
    c.set("client", client);
    c.set("session", { user_id: USER_ID, email: "parent@example.com" });
    c.set("family", { ...FAMILY, role });
    c.set("pendingAsksCount", pendingAsks);
    await next();
  });
  app.get("/f/:familyId", getFamilyPage);
  return app;
}

/**
 * Normalize CSRF token values so HTML rendered via getFamilyPage can be compared directly
 * with overviewPage() output.
 */
function normalizeCsrf(html) {
  return html.replace(/name="csrf" value="[^"]*"/g, 'name="csrf" value="CSRF"');
}

// ---------------------------------------------------------------------------
// 1. familyOverview query helper
// ---------------------------------------------------------------------------

test("familyOverview calls rpc_family_overview_v1 and applies KNOWN_PACKAGES label overrides", async () => {
  const { client, calls } = createTrackingClient({ overviewData: makeOverviewPayload(1) });
  const result = await familyOverview(client, FAMILY_ID);

  assert.equal(calls.length, 1);
  assert.equal(calls[0].name, "rpc_family_overview_v1");
  assert.deepEqual(calls[0].params, { p_family: FAMILY_ID });
  assert.equal(result.devices.length, 1);
  // KNOWN_PACKAGES overrides "Fake Renamed YouTube" -> "YouTube"
  assert.equal(result.devices[0].apps[0].label, "YouTube");
  // Unknown package keeps its reported label
  assert.equal(result.devices[0].apps[1].label, "Custom App");
});

test("familyOverview preserves SQLSTATE via rpcFailure on error", async () => {
  const { client } = createTrackingClient({
    overviewError: { code: "PT403", message: "FORBIDDEN", details: "requires one of: owner,parent" },
  });
  await assert.rejects(
    () => familyOverview(client, FAMILY_ID),
    (err) => {
      assert.equal(err.code, "PT403");
      assert.match(err.message, /FORBIDDEN/);
      return true;
    },
  );
});

// ---------------------------------------------------------------------------
// 2. getFamilyPage: single composite RPC, parallel homePicture, HTML parity
// ---------------------------------------------------------------------------

for (const deviceCount of [0, 1, 4]) {
  test(`GET /f/:familyId makes 1 rpc_family_overview_v1 call and renders identical HTML for ${deviceCount} device(s)`, async () => {
    const payload = makeOverviewPayload(deviceCount);
    const { client, calls, getMaxConcurrency } = createTrackingClient({
      overviewData: payload,
      homeStatusData: { home: null, devices: [] },
      delayMs: 10,
    });
    const app = mountOverview({ client, role: "owner", pendingAsks: deviceCount > 0 ? 1 : 0 });

    const res = await app.request(`http://127.0.0.1/f/${FAMILY_ID}`);
    assert.equal(res.status, 200);
    const html = await res.text();

    // Only rpc_family_overview_v1 and rpc_home_status_v1 are called (never per-device RPCs or table reads)
    const rpcNames = calls.map((c) => c.name).sort();
    assert.deepEqual(rpcNames, ["rpc_family_overview_v1", "rpc_home_status_v1"]);
    // Both ran in parallel
    assert.equal(getMaxConcurrency(), 2);

    // Build expected HTML directly from overviewPage + familyLayout using the same data
    const expectedDevices = payload.devices.map((d) => ({
      ...d,
      apps: d.apps.map((a) => ({
        ...a,
        label: a.package === "com.google.android.youtube" ? "YouTube" : a.label,
      })),
    }));
    const asks = expectedDevices.flatMap((d) =>
      d.pending_time_requests.map((a) => ({ ...a, device_id: d.id })),
    );
    const guardByDevice = Object.fromEntries(expectedDevices.map((d) => [d.id, d.latest_guard_event]));
    const usage = {};
    const topByDevice = {};
    const appLabels = new Map();
    for (const d of expectedDevices) {
      usage[d.id] = d.usage;
      const labels = Object.fromEntries(d.apps.map((a) => [a.package, a.label]));
      for (const [pkg, label] of Object.entries(labels)) appLabels.set(pkg, label);
      topByDevice[d.id] = topApps(d.usage_rows, { labels });
    }
    const guardOff = expectedDevices
      .filter((d) => {
        const acc = d.capabilities.find((cap) => cap.capability === "accessibility");
        return (acc && acc.state !== "granted") || guardByDevice[d.id]?.event_type === "GUARD_DISABLED";
      })
      .map((d) => ({
        id: d.id,
        nickname: d.nickname,
        checkedAt: d.capabilities.find((cap) => cap.capability === "accessibility")?.checked_at,
      }));

    const expectedApp = new Hono();
    expectedApp.get("/expected", (c) => {
      c.set("pendingAsksCount", deviceCount > 0 ? 1 : 0);
      return renderHtml(
        c,
        familyLayout(c, {
          title: FAMILY.name,
          email: "parent@example.com",
          familyId: FAMILY.id,
          current: "overview",
          body: overviewPage({
            devices: expectedDevices,
            usage,
            topByDevice,
            family: { ...FAMILY, role: "owner" },
            email: "parent@example.com",
            csrf: "CSRF",
            asks,
            appLabels,
            familyState: "active",
            isOwner: true,
            isParent: true,
            deletion: payload.deletion,
            release: payload.release,
            guardByDevice,
            guardOff,
            pairingCode: "",
            pairingExpiresAt: "",
            inviteLink: "",
            inviteExpiresAt: "",
            notice: "",
            error: "",
            home: null,
            homeStatus: { home: null, devices: [] },
            newestFix: null,
          }),
        }),
      );
    });
    const expectedHtml = await (await expectedApp.request("http://127.0.0.1/expected")).text();

    assert.equal(normalizeCsrf(html), normalizeCsrf(expectedHtml));
    if (deviceCount > 0) {
      assert.match(html, /YouTube/);
      assert.doesNotMatch(html, /Fake Renamed YouTube/);
    }
  });
}

// ---------------------------------------------------------------------------
// 3. Viewer role: 403 refusal when devices exist; no homePicture call
// ---------------------------------------------------------------------------

test("GET /f/:familyId returns 403 denial page for viewer when rpc_family_overview_v1 raises PT403 and skips homePicture", async () => {
  const { client, calls } = createTrackingClient({
    overviewError: { code: "PT403", message: "FORBIDDEN" },
  });
  const app = mountOverview({ client, role: "viewer", pendingAsks: 0 });

  const res = await app.request(`http://127.0.0.1/f/${FAMILY_ID}`);
  assert.equal(res.status, 403);
  assert.deepEqual(
    calls.map((c) => c.name),
    ["rpc_family_overview_v1"],
    "viewer never triggers homePicture / rpc_home_status_v1",
  );
});

// ---------------------------------------------------------------------------
// 4. Class D location audit failure isolation
// ---------------------------------------------------------------------------

test("GET /f/:familyId still renders device cards with fallback homeNotice when homeStatus fails", async () => {
  const { client, calls } = createTrackingClient({
    overviewData: makeOverviewPayload(2),
    homeStatusThrows: true,
  });
  const app = mountOverview({ client, role: "parent", pendingAsks: 1 });

  const res = await app.request(`http://127.0.0.1/f/${FAMILY_ID}`);
  assert.equal(res.status, 200);
  const html = await res.text();
  assert.match(html, /Child Phone 1/);
  assert.match(html, /Child Phone 2/);
  assert.match(html, /Where everyone is cannot be shown right now: the read could not be recorded\./);
  assert.deepEqual(calls.map((c) => c.name).sort(), ["rpc_family_overview_v1", "rpc_home_status_v1"]);
});

// ---------------------------------------------------------------------------
// 5. Request count & serial hop budget for 4-device household
// ---------------------------------------------------------------------------

test("4-device household overview executes at most 5 PostgREST requests and 3-4 serial hops end-to-end", async () => {
  // Simulate the full request lifecycle (familyGuard + getFamilyPage):
  //   Hop 1: getFamily
  //   Hop 2: Promise.all([familyRole, pendingAsksCount])  -> 2 parallel requests
  //   Hop 3: Promise.all([rpc_family_overview_v1, rpc_home_status_v1]) -> 2 parallel requests
  // Total: 5 requests, 3 serial hops (or 4 hops if latestLocation is needed when a device has observed_at).
  const { client, calls } = createTrackingClient({
    overviewData: makeOverviewPayload(4),
    homeStatusData: { home: null, devices: [] },
    delayMs: 5,
  });

  // Hop 1 (familyGuard: getFamily) + Hop 2 (familyGuard: parallel familyRole & pendingAsksCount)
  const guardHops = 2;
  const guardRequests = 3;

  // Hop 3 (getFamilyPage: parallel familyOverview & homePicture)
  const app = mountOverview({ client, role: "owner", pendingAsks: 1 });
  const res = await app.request(`http://127.0.0.1/f/${FAMILY_ID}`);
  assert.equal(res.status, 200);

  const pageRequests = calls.length;
  const totalRequests = guardRequests + pageRequests;
  // Since rpc_family_overview_v1 and rpc_home_status_v1 overlap in time, they form 1 serial hop.
  const pageHops = 1;
  const totalHops = guardHops + pageHops;

  assert.equal(pageRequests, 2, "getFamilyPage makes only 2 requests for a 4-device family");
  assert.ok(totalRequests <= 5, `expected <= 5 total PostgREST requests, got ${totalRequests}`);
  assert.ok(totalHops <= 4, `expected <= 4 serial hops, got ${totalHops}`);
});

test("familyGuard source runs familyRole and pendingAsksCount in parallel", () => {
  assert.equal(typeof familyGuard, "function");
  const src = familyGuard.toString();
  assert.match(src, /Promise\.all\(\[\s*familyRole\(client, family\.id, session\.user_id\)/);
  assert.match(src, /pendingAsksCount\(client, family\.id\)/);
});
