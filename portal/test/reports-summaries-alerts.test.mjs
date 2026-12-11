// The reports page's three new claims, pinned where they are made.
//
// A summary is a claim about evidence ("complete", "partial", "no report"), an alert is a
// claim about a fact ("this many switch-offs, these rows"), and a context line is a claim
// about what the phone could read. Each one is a sentence a parent will act on, so each
// one is asserted here rather than only in a screenshot.

import assert from "node:assert/strict";
import test from "node:test";

import { formErrorTarget } from "../src/lib/csrf.js";
import {
  alertDetail,
  alertsSection,
  closedAlertsSection,
  completenessWord,
  contextSection,
  contextSentence,
  evidenceHref,
  evidenceList,
  summaryBadge,
  summariesTable,
} from "../src/views/reports-detail.js";
import {
  acknowledgeAlert,
  familyAlerts,
  familyDailySummaries,
  latestContext,
} from "../src/lib/queries.js";
import { totalsFromSummary } from "../src/routes/reports.js";
import { route } from "./source-bundle.mjs";

const family = { id: "fam1", name: "Household" };
const devices = [{ id: "dev1", nickname: "Freya's phone" }];

// ---------------------------------------------------------------------------
// Completeness: three words, and never a stronger claim than the data made
// ---------------------------------------------------------------------------

test("the three completeness words keep their own tone and label", () => {
  assert.deepEqual(completenessWord("complete"), { tone: "ok", label: "complete" });
  assert.deepEqual(completenessWord("partial"), { tone: "warn", label: "partial" });
  assert.deepEqual(completenessWord("degraded"), { tone: "bad", label: "no report" });
});

test("a word nobody defined is rendered as the weakest claim, never 'complete'", () => {
  for (const unknown of ["estimated", "", null, undefined, "COMPLETE", "done", 42]) {
    const badge = summaryBadge(unknown);
    assert.match(badge, /no report/, `"${String(unknown)}" must not claim completeness`);
    assert.doesNotMatch(badge, /badge-label">complete/);
  }
});

test("a provisional day says so beside its completeness", () => {
  const badge = summaryBadge("partial", true);
  assert.match(badge, /partial/);
  assert.match(badge, /so far today/);
  // The pill's own words are hidden from the accessible tree, and the sentence behind
  // them is not — otherwise a screen reader reads "so far today" twice.
  assert.match(badge, /<span class="pill">so far today<\/span><span class="sr-only">/);
});

// ---------------------------------------------------------------------------
// The day table
// ---------------------------------------------------------------------------

test("a degraded day shows no number at all", () => {
  const html = summariesTable({
    family,
    devices,
    summaries: new Map([["dev1", { days: [{ local_date: "2026-12-06", total_foreground_seconds: 0, completeness: "degraded", top_apps: [] }] }]]),
    dates: ["2026-12-06"],
  });
  assert.match(html, /no report/);
  assert.doesNotMatch(html, /summary-minutes/, "a day with no report must not print 0m");
  assert.match(html, /id="summary-dev1-2026-12-06"/, "the cell is the anchor an alert points at");
});

test("a reported day shows its minutes and its completeness together", () => {
  const html = summariesTable({
    family,
    devices,
    summaries: new Map([["dev1", { days: [{ local_date: "2026-12-05", total_foreground_seconds: 5400, completeness: "complete", top_apps: [] }] }]]),
    dates: ["2026-12-05"],
  });
  assert.match(html, /1h 30m/);
  assert.match(html, /complete/);
});

test("a day with no row at all is an em dash, not a zero", () => {
  const html = summariesTable({ family, devices, summaries: new Map([["dev1", { days: [] }]]), dates: ["2026-12-05"] });
  assert.match(html, /—/);
  assert.doesNotMatch(html, /summary-minutes/);
});

test("the top apps behind a day are a disclosure, not a tooltip", () => {
  const html = summariesTable({
    family,
    devices,
    summaries: new Map([
      ["dev1", { days: [{ local_date: "2026-12-05", total_foreground_seconds: 5400, completeness: "complete", top_apps: [{ package: "com.android.chrome", seconds: 5400 }] }] }],
    ]),
    dates: ["2026-12-05"],
  });
  assert.match(html, /<details class="drill">/);
  assert.match(html, /2026-12-05<\/strong> — com\.android\.chrome 1h 30m/);
});

// ---------------------------------------------------------------------------
// Alerts
// ---------------------------------------------------------------------------

test("each explainable kind is said as a comparison, not a score", () => {
  assert.match(
    alertDetail({ kind: "USAGE_SPIKE", evidence: { local_date: "2026-12-05", day_seconds: 9000, baseline_seconds: 750, days_compared: 2 } }),
    /2h 30m on 2026-12-05, against 12m a day over the 2 days before it\./,
  );
  assert.match(
    alertDetail({ kind: "GUARD_DISABLED_BURST", evidence: { event_count: 3, threshold: 3, first_at: "2026-12-08T09:00:00Z", last_at: "2026-12-08T12:00:00Z" } }),
    /Switched off 3 times in 24 hours; the alert starts at 3/,
  );
  assert.match(
    alertDetail({ kind: "DEVICE_SILENT", evidence: { silent_seconds: 18000, threshold_seconds: 14400 } }),
    /Quiet for 5h 0m; the alert starts at 4h 0m/,
  );
});

test("missing evidence produces a sentence, never NaN or a bare identifier", () => {
  for (const kind of ["USAGE_SPIKE", "GUARD_DISABLED_BURST", "DEVICE_SILENT"]) {
    const detail = alertDetail({ kind, evidence: {} });
    assert.ok(detail.length > 10, `${kind} still says something`);
    assert.doesNotMatch(detail, /NaN|undefined|null/);
  }
  const unknown = alertDetail({ kind: "SOMETHING_NEW", evidence: {} });
  assert.match(unknown, /not one this page knows/);
  assert.doesNotMatch(unknown, /SOMETHING_NEW/);
});

test("an evidence reference links only where a page can actually show the row", () => {
  assert.equal(
    evidenceHref({ familyId: "fam1", deviceId: "dev1", ref: { type: "daily_summary", local_date: "2026-12-05" } }),
    "/f/fam1/reports?days=30#summary-dev1-2026-12-05",
  );
  assert.equal(
    evidenceHref({ familyId: "fam1", deviceId: "dev1", ref: { type: "device_event", id: "e1" } }),
    "/f/fam1/devices/dev1/diary",
  );
  assert.equal(evidenceHref({ familyId: "fam1", deviceId: "dev1", ref: { type: "unknown_row" } }), "");
});

test("evidence refs are listed by what they are, and an unknown type is named not linked", () => {
  const html = evidenceList({
    familyId: "fam1",
    deviceId: "dev1",
    refs: [
      { type: "daily_summary", local_date: "2026-12-05" },
      { type: "device_event", observed_at: "2026-12-05T10:00:00Z" },
      { type: "operator_note" },
    ],
  });
  assert.match(html, /The summarized day 2026-12-05/);
  assert.match(html, /A diary entry/);
  assert.match(html, /A operator_note this page cannot open/);
  assert.doesNotMatch(html, /href="[^"]*undefined/);
  assert.equal(evidenceList({ familyId: "fam1", deviceId: "dev1", refs: [] }), "");
});

test("the queue offers acknowledgement with the page's own token, and stops once answered", () => {
  const open = alertsSection({
    family,
    devices,
    csrf: "csrf-token",
    alerts: [
      {
        id: "a1",
        device_id: "dev1",
        kind: "USAGE_SPIKE",
        severity: "warning",
        state: "open",
        created_at: "2026-12-09T09:00:00Z",
        evidence: { local_date: "2026-12-08", day_seconds: 9000, baseline_seconds: 750, days_compared: 2 },
        evidence_refs: [{ type: "daily_summary", local_date: "2026-12-08" }],
      },
    ],
  });
  assert.match(open, /action="\/f\/fam1\/alerts\/a1\/ack"/);
  assert.match(open, /name="csrf" value="csrf-token"/);
  assert.match(open, /Acknowledge/);
  assert.match(open, /It changes nothing on the phone/);
  assert.match(open, /What this alert was computed from/);

  const answered = alertsSection({
    family,
    devices,
    csrf: "csrf-token",
    alerts: [{ id: "a2", device_id: "dev1", kind: "DEVICE_SILENT", severity: "warning", state: "acknowledged", created_at: "2026-12-09T09:00:00Z", acknowledged_at: "2026-12-09T10:00:00Z", evidence: {}, evidence_refs: [] }],
  });
  assert.doesNotMatch(answered, /\/ack"/, "an answered alert offers no second acknowledgement");
  assert.match(answered, /acknowledged/);
});

test("an empty queue says so instead of rendering nothing", () => {
  const html = alertsSection({ family, devices, csrf: "t", alerts: [] });
  assert.match(html, /Nothing is waiting for an answer\./);
  assert.doesNotMatch(html, /alert-list/);
});

test("closed alerts are separated from the queue and counted", () => {
  assert.equal(closedAlertsSection({ devices, alerts: [] }), "");
  const html = closedAlertsSection({
    devices,
    alerts: [{ device_id: "dev1", kind: "DEVICE_SILENT", resolved_at: "2026-12-08T09:00:00Z" }],
  });
  assert.match(html, /Alerts that closed in the last two weeks \(1\)/);
  assert.match(html, /This phone stopped checking in/);
});

// ---------------------------------------------------------------------------
// Context
// ---------------------------------------------------------------------------

test("context names the gaps instead of dropping them", () => {
  const sentence = contextSentence({
    available: true,
    fields: {
      battery_pct: { state: "ok", value: 72 },
      is_charging: { state: "ok", value: true },
      battery_saver: { state: "ok", value: false },
      network_type: { state: "ok", value: "wifi" },
      dnd_mode: { state: "permission_denied" },
      sensors: { state: "unavailable" },
    },
  });
  assert.match(sentence, /72% battery/);
  assert.match(sentence, /charging/);
  assert.match(sentence, /on Wi-Fi/);
  assert.match(sentence, /Do Not Disturb not permitted/);
  assert.match(sentence, /sensors not available/);
  // A false boolean that means nothing is said is not printed as "false".
  assert.doesNotMatch(sentence, /false|undefined/);
});

test("a phone with no snapshot says so rather than showing an empty sentence", () => {
  const html = contextSection({ devices, contexts: new Map([["dev1", { available: false }]]) });
  assert.match(html, /no context snapshot in the last seven days/);
});

// ---------------------------------------------------------------------------
// The queries and the route
// ---------------------------------------------------------------------------

/** A fake supabase client that records the RPC it was asked for. */
function rpcClient(result = {}) {
  const calls = [];
  return {
    calls,
    client: {
      /** @param {string} name @param {any} args */
      async rpc(name, args) {
        calls.push({ name, args });
        return result;
      },
    },
  };
}

/** A fake query builder that records its chain and resolves to fixed rows. */
function tableClient(rows) {
  const calls = [];
  const builder = {
    select(columns) {
      calls.push({ columns });
      return builder;
    },
    eq(column, value) {
      calls.push({ eq: [column, value] });
      return builder;
    },
    neq(column, value) {
      calls.push({ neq: [column, value] });
      return builder;
    },
    gte(column, value) {
      calls.push({ gte: [column, value] });
      return builder;
    },
    order(column, opts) {
      calls.push({ order: [column, opts] });
      return builder;
    },
    limit(n) {
      calls.push({ limit: n });
      return Promise.resolve({ data: rows, error: null });
    },
  };
  return {
    calls,
    client: {
      /** @param {string} table */
      from(table) {
        calls.push({ from: table });
        return builder;
      },
    },
  };
}

test("the summaries read names the RPC and the family window", async () => {
  const { client, calls } = rpcClient({ data: { days: 30, devices: [] } });
  await familyDailySummaries(client, "fam1", 30);
  assert.deepEqual(calls[0], { name: "rpc_family_daily_summaries_v1", args: { p_family: "fam1", p_days: 30 } });
});

test("a summary read that fails is an error, because the page must know", async () => {
  const client = { async rpc() { return { data: null, error: { code: "PT500", message: "boom" } }; } };
  await assert.rejects(() => familyDailySummaries(client, "fam1", 7), /PT500/);
});

test("context degrades to 'not available' rather than breaking the page", async () => {
  const failing = { async rpc() { return { data: null, error: { message: "no function" } }; } };
  assert.deepEqual(await latestContext(failing, "dev1"), { available: false });
  const { client, calls } = rpcClient({ data: { available: true, fields: {} } });
  await latestContext(client, "dev1");
  assert.equal(calls[0].name, "rpc_latest_context_snapshot_v1");
});

test("alerts are read as two questions: still open, and closed recently", async () => {
  const { client, calls } = tableClient([]);
  await familyAlerts(client, "fam1");
  assert.ok(calls.some((c) => c.from === "alerts"));
  assert.ok(calls.some((c) => c.neq?.[0] === "state" && c.neq[1] === "resolved"));
  assert.ok(calls.some((c) => c.eq?.[0] === "state" && c.eq[1] === "resolved"));
  assert.ok(calls.some((c) => c.gte?.[0] === "resolved_at"), "the closed list is a window, not everything ever");
});

test("acknowledging calls the one RPC and reports its failure", async () => {
  const { client, calls } = rpcClient({ data: { id: "a1", state: "acknowledged" } });
  await acknowledgeAlert(client, "a1");
  assert.deepEqual(calls[0], { name: "rpc_ack_alert_v1", args: { p_alert: "a1" } });

  const failing = { async rpc() { return { data: null, error: { code: "PT404", message: "NOT_FOUND" } }; } };
  await assert.rejects(() => acknowledgeAlert(failing, "a1"), /PT404/);
});

test("totals derived from summaries leave a degraded day out rather than zeroing it", () => {
  const totals = totalsFromSummary({
    days: [
      { local_date: "2026-12-05", total_foreground_seconds: 900, completeness: "complete" },
      { local_date: "2026-12-06", total_foreground_seconds: 0, completeness: "degraded" },
    ],
  });
  assert.deepEqual(totals, { "2026-12-05": 900 });
});

test("the acknowledgement route writes only after the central guard has passed", () => {
  const handler = route("/f/:familyId/alerts/:alertId/ack", "post");
  // The token comparison is one middleware (routes/middleware.js), which runs before any
  // handler — so "the check precedes the write" is structural rather than something this
  // route arranges. What the route owns is the sentence for the two ways the write fails.
  assert.doesNotMatch(handler, /formValue\(c, "csrf"\)/);
  assert.match(handler, /acknowledgeAlert\(/);
  // An expired form on this route is answered with `?error=alert-expired`, which is the
  // central destination table's decision (lib/csrf.js) — the route owns only the failure
  // sentence for a write that was attempted and failed.
  assert.equal(formErrorTarget({ path: "/f/f1/alerts/a1/ack" }).code, "alert-expired");
  assert.match(handler, /alert-failed/);
  assert.match(handler, /FLASH_KEYS\.alertAcknowledged/);
  assert.match(handler, /303/);
});

test("the reports page is handed the summaries, the queue and the context", () => {
  const handler = route("/f/:familyId/reports", "get");
  for (const needle of ["familyDailySummaries(", "familyAlerts(", "latestContext(", "summaries,", "alerts:", "closedAlerts:", "contexts:"]) {
    assert.ok(handler.includes(needle), `the reports handler passes ${needle}`);
  }
  // A failing summary read must not take the page down with it.
  assert.match(handler, /catch \(error\)/);
  assert.match(handler, /totalsFromSummary\(/);
});
