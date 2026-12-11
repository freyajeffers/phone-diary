// The SLO rules (W09-04): hysteresis, quiet hours, P0, and the text a page carries.
//
// These are the parts of alerting that are wrong in most deployments and invisible when
// they are: a warning that fires on one sample, a resolve that never comes, a page at
// 03:00 for a phone that lost Device Owner two minutes ago (that one should page), and a
// notification that names the child it is about.
//
// Time is passed in, so "quiet hours" is tested at real Pacific instants rather than by
// changing the host clock.

import assert from "node:assert/strict";
import test from "node:test";

import {
  CLEAR_STREAK,
  QUIET,
  RENOTIFY_MS,
  classify,
  deviceRef,
  emptyState,
  evaluate,
  formatAlert,
  inQuietHours,
  localHour,
} from "../../tools/ops/slo.mjs";

/** 21:00 PST — the first quiet hour. */
const QUIET_EVENING = Date.parse("2026-12-09T05:00:00Z");
/** 06:30 PST — still quiet, the hour that catches an off-by-one. */
const QUIET_LATE = Date.parse("2026-12-09T14:30:00Z");
/** 07:30 PST — awake. */
const MORNING = Date.parse("2026-12-09T15:30:00Z");
/** 12:00 PST — awake. */
const NOON = Date.parse("2026-12-09T20:00:00Z");

/** @param {Record<string, any>} samples @param {Record<string, any>} [options] */
function run(samples, options = {}) {
  return evaluate(samples, { now: NOON, ...options });
}

/** Walks a series through `evaluate`, threading state the way the watchdog does. */
function series(samples, { times, conditions = {}, tampered = [], quiet = QUIET }) {
  /** @type {any[]} */
  const events = [];
  let state = emptyState();
  times.forEach((now, index) => {
    const result = evaluate(
      typeof samples === "function" ? samples(index) : samples,
      { now, previous: state, conditions, tampered, quiet },
    );
    state = result.state;
    events.push(...result.events);
  });
  return { events, state };
}

test("classification is at-or-above, and an unreadable value is not a pass", () => {
  const def = { warnAt: 200, critAt: 500 };
  assert.equal(classify(199.9, def), "ok");
  assert.equal(classify(200, def), "warning");
  assert.equal(classify(499, def), "warning");
  assert.equal(classify(500, def), "critical");
  assert.equal(classify(Number.NaN, def), "no_data");
});

test("quiet hours are Pacific wall time, including the year's offset changes", () => {
  assert.equal(localHour(QUIET_EVENING), 21);
  assert.equal(inQuietHours(QUIET_EVENING), true);
  assert.equal(inQuietHours(QUIET_LATE), true, "06:30 is inside 21:00–07:00");
  assert.equal(inQuietHours(MORNING), false);
  assert.equal(inQuietHours(NOON), false);
  // The same UTC hour in July is 22:00 PDT, not 21:00 — a hard-coded offset would put
  // this an hour out and open a page during dinner.
  assert.equal(localHour(Date.parse("2026-07-09T05:00:00Z")), 22);
});

test("a warning needs two consecutive breaches; a critical needs one", () => {
  const samples = { portal_p95_ms: 250, backup_age_h: 60 };

  const first = run(samples);
  assert.deepEqual(
    first.events.map((event) => event.code),
    ["PD-ALERT-BACKUP-STALE"],
    "one warning sample is not an incident; a 60 h backup is",
  );
  assert.equal(first.state.slos.portal_p95_ms.breach, 1);

  const second = run(samples, { previous: first.state });
  const opened = second.events.filter((event) => event.type === "open");
  assert.deepEqual(
    opened.map((event) => [event.code, event.severity]),
    [["PD-ALERT-PORTAL-SLOW", "warning"]],
    "the warning opens on its second consecutive breach",
  );
});

test("an open alert resolves only after five clean checks", () => {
  const { events, state } = series(
    (index) => ({ portal_p95_ms: index < 3 ? 250 : 100 }),
    { times: Array.from({ length: 3 + CLEAR_STREAK + 1 }, (_, i) => NOON + i * 60_000) },
  );
  const opened = events.filter((event) => event.type === "open");
  const resolved = events.filter((event) => event.type === "resolve");
  assert.equal(opened.length, 1);
  assert.equal(resolved.length, 1, "exactly one resolve, not one per clean sample");

  // Four clean samples is not enough: the fifth is.
  const fourClean = series(
    (index) => ({ portal_p95_ms: index < 2 ? 250 : 100 }),
    { times: Array.from({ length: 2 + CLEAR_STREAK - 1 }, (_, i) => NOON + i * 60_000) },
  );
  assert.equal(fourClean.events.filter((event) => event.type === "resolve").length, 0);
  assert.equal(state.slos.portal_p95_ms.open, false);
});

test("no data neither opens nor resolves", () => {
  const { state: opened } = series({ portal_p95_ms: 700 }, { times: [NOON] });
  assert.equal(opened.slos.portal_p95_ms.open, true);

  // Ten checks with no sample at all: the alert stays exactly as it was.
  let state = opened;
  for (let i = 1; i <= 10; i += 1) {
    const result = run({ portal_p95_ms: null }, { now: NOON + i * 60_000, previous: state });
    assert.deepEqual(result.events, []);
    state = result.state;
  }
  assert.equal(state.slos.portal_p95_ms.open, true, "silence is not recovery");
});

test("a quiet-hours warning is recorded, not sent, and delivered when the window ends", () => {
  const quiet = { startHour: 21, endHour: 7, timeZone: QUIET.timeZone };

  const first = evaluate(
    { portal_p95_ms: 250 },
    { now: QUIET_EVENING, quiet },
  );
  const second = evaluate(
    { portal_p95_ms: 250 },
    { now: QUIET_EVENING + 60_000, previous: first.state, quiet },
  );
  const opened = second.events.find((event) => event.type === "open");
  assert.ok(opened, "the alert still opens");
  assert.equal(opened.notify, false, "but it does not leave the host at 21:00");
  assert.equal(opened.deferred, true);
  assert.equal(second.state.slos.portal_p95_ms.pendingNotify, true);

  const held = evaluate(
    { portal_p95_ms: 250 },
    { now: QUIET_LATE, previous: second.state, quiet },
  );
  assert.equal(held.events.some((event) => event.notify === true), false, "still quiet at 06:30");

  const morning = evaluate(
    { portal_p95_ms: 250 },
    { now: MORNING, previous: held.state, quiet },
  );
  const delivered = morning.events.find((event) => event.notify === true);
  assert.equal(delivered?.type, "renotify");
  assert.equal(delivered?.code, "PD-ALERT-PORTAL-SLOW");
  assert.equal(morning.state.slos.portal_p95_ms.pendingNotify, false);
});

test("P0 Device Owner loss pages through quiet hours, once per phone", () => {
  const ref = deviceRef("6a1e0c1a-0000-4000-8000-000000000001", "salt");
  const first = evaluate({}, { now: QUIET_EVENING, tampered: [ref] });
  assert.equal(first.events.length, 1);
  assert.equal(first.events[0].code, "PD-ALERT-DPC-TAMPER");
  assert.equal(first.events[0].severity, "critical");
  assert.equal(first.events[0].notify, true, "a child who can uninstall the app is a 03:00 page");

  const again = evaluate({}, { now: QUIET_EVENING + 60_000, previous: first.state, tampered: [ref] });
  assert.deepEqual(again.events, [], "one phone is one open alert, not one a minute");
});

test("a continuing condition is re-notified on a schedule, not on every check", () => {
  const { state } = series({ portal_p95_ms: 700 }, { times: [NOON] });
  const fiveMinutes = evaluate({ portal_p95_ms: 700 }, { now: NOON + 5 * 60_000, previous: state });
  assert.equal(fiveMinutes.events.length, 0);

  const sevenHours = evaluate(
    { portal_p95_ms: 700 },
    { now: NOON + RENOTIFY_MS + 60_000, previous: state },
  );
  assert.equal(sevenHours.events[0]?.type, "renotify");
});

test("the notification carries a code, a number and a runbook — never an identity", () => {
  const event = {
    type: "open",
    code: "PD-ALERT-BACKUP-STALE",
    runbook: "RB-04",
    slo: "backup_age_h",
    severity: "critical",
    value: 51.4,
    at: NOON,
  };
  const text = formatAlert(event, NOON);
  assert.equal(text.title, "PD-ALERT-BACKUP-STALE open");
  assert.match(text.body, /51\.4 h/);
  assert.match(text.body, /Runbook: RB-04\./);
  assert.equal(text.priority, "urgent");
  assert.equal(/jane|doe|example\.com|39\.5/.test(text.body), false);

  const tamper = formatAlert(
    { type: "open", code: "PD-ALERT-DPC-TAMPER", runbook: "RB-04", slo: "dpc_tamper", severity: "critical", device_ref: "abc123def456" },
    NOON,
  );
  assert.match(tamper.body, /abc123def456/);
  assert.match(tamper.body, /no longer Device Owner/);
});

test("device references are stable per deployment and different across deployments", () => {
  const id = "6a1e0c1a-0000-4000-8000-000000000001";
  assert.equal(deviceRef(id, "salt-a"), deviceRef(id, "salt-a"));
  assert.notEqual(deviceRef(id, "salt-a"), deviceRef(id, "salt-b"));
  assert.notEqual(deviceRef(id, "salt-a"), id.slice(0, 12));
  assert.match(deviceRef(id, "salt-a"), /^[A-Za-z0-9_-]{12}$/);
});

test("state survives a JSON round trip, which is how the timer persists it", () => {
  const { state } = series({ db_percent: 88, jobs_late: 1 }, { times: [NOON, NOON + 60_000] });
  const parsed = JSON.parse(JSON.stringify(state));
  const next = evaluate(
    { db_percent: 88, jobs_late: 1 },
    { now: NOON + 120_000, previous: parsed },
  );
  assert.equal(next.state.slos.db_percent.open, true);
  assert.equal(next.state.slos.db_percent.severity, "critical", "88% is the high band");
  assert.deepEqual(next.events, [], "an alert already open does not re-open on reload");
});
