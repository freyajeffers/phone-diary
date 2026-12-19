// The watchdog end to end, against a fake backend (W09-04 acceptance gate).
//
// The plan asks for "simulated Supabase outage and backup-age chaos drills confirming
// ntfy alert delivery". This is that drill as a test: a PostgREST-shaped server, a portal
// that answers /metrics and /health/detail, an ntfy topic that records what arrives, and
// the real `tools/ops/alerts.mjs` run twice — once to breach, once to cross the
// hysteresis threshold — so the alert that lands is the one a deployment would receive.
//
// It also pins the collect-side helpers: the cadence parser (PostgREST renders a Postgres
// interval as ISO-8601), the p95 estimate over OpenMetrics buckets, and the
// Device-Owner-change detector.

import assert from "node:assert/strict";
import { execFile } from "node:child_process";
import { createServer } from "node:http";
import { closeSync, fstatSync, mkdtempSync, openSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { promisify } from "node:util";

import { detectTamper, histogramP95Ms, lateJobs, parseIntervalSeconds } from "../../tools/ops/alerts.mjs";

const execFileAsync = promisify(execFile);
const ROOT = new URL("../../", import.meta.url).pathname;

function readJsonAtDescriptor(path) {
  const fd = openSync(path, "r");
  try {
    return JSON.parse(readFileSync(fd, "utf8"));
  } finally {
    closeSync(fd);
  }
}

function modeAtDescriptor(path) {
  const fd = openSync(path, "r");
  try {
    return fstatSync(fd).mode & 0o777;
  } finally {
    closeSync(fd);
  }
}

test("a PostgREST interval is read as seconds, and an unreadable one is not a pass", () => {
  assert.equal(parseIntervalSeconds("PT30M"), 1800);
  assert.equal(parseIntervalSeconds("PT1H"), 3600);
  assert.equal(parseIntervalSeconds("PT5M"), 300);
  assert.equal(parseIntervalSeconds("P1D"), 86_400);
  assert.equal(parseIntervalSeconds("PT1H30M"), 5400);
  assert.equal(parseIntervalSeconds("nonsense"), null);
  assert.equal(parseIntervalSeconds(""), null);
});

test("late means three cadences, using the same rule as the database check", () => {
  const now = Date.parse("2026-12-09T12:00:00Z");
  const jobs = [
    { job: "fresh", cadence: "PT30M", last_success_at: "2026-12-09T11:45:00Z" },
    { job: "late", cadence: "PT30M", last_success_at: "2026-12-09T10:00:00Z" },
    { job: "never-run", cadence: "PT10M", since: "2026-12-09T10:00:00Z" },
    { job: "unreadable", cadence: "??", last_success_at: "2026-01-01T00:00:00Z" },
  ];
  assert.deepEqual(lateJobs(jobs, now), { late: 2, names: ["late", "never-run"] });
  assert.deepEqual(lateJobs(null, now), { late: 0, names: [] });
});

test("p95 comes from the histogram buckets, summed across routes", () => {
  const text = [
    'phone_diary_portal_request_duration_seconds_bucket{route="device",le="0.1"} 50',
    'phone_diary_portal_request_duration_seconds_bucket{route="device",le="0.2"} 90',
    'phone_diary_portal_request_duration_seconds_bucket{route="device",le="0.5"} 100',
    'phone_diary_portal_request_duration_seconds_bucket{route="device",le="+Inf"} 100',
    'phone_diary_portal_request_duration_seconds_bucket{route="home",le="0.1"} 80',
    'phone_diary_portal_request_duration_seconds_bucket{route="home",le="0.2"} 95',
    'phone_diary_portal_request_duration_seconds_bucket{route="home",le="0.5"} 100',
    'phone_diary_portal_request_duration_seconds_bucket{route="home",le="+Inf"} 100',
    "# EOF",
  ].join("\n");
  // 200 observations; 185 are at or below 200 ms, which is 92.5% — below the 95th
  // percentile, so the estimate lands in the next bucket (500 ms).
  assert.equal(histogramP95Ms(text), 500);
  assert.equal(histogramP95Ms("# EOF\n"), null);
});

test("a phone that stops being Device Owner is named by its pseudonym, not its id", () => {
  const devices = [
    { id: "aaaaaaaa-0000-4000-8000-000000000001", info: { device_owner: "true" } },
    { id: "bbbbbbbb-0000-4000-8000-000000000002", info: { device_owner: "false" } },
  ];
  const first = detectTamper(devices, {}, "salt");
  assert.deepEqual(first.tampered, [], "the first sighting has nothing to compare with");
  assert.equal(first.seen, 2);

  const flipped = [{ id: devices[0].id, info: { device_owner: "false" } }, devices[1]];
  const second = detectTamper(flipped, first.devices, "salt");
  assert.equal(second.tampered.length, 1);
  assert.equal(second.tampered[0].includes("aaaa"), false, "the alert must not carry the device id");
  assert.equal(second.devices[second.tampered[0]], "not_owner");

  // An unreachable device table leaves the previous knowledge alone rather than
  // inventing a tamper for every phone.
  assert.deepEqual(detectTamper(null, first.devices, "salt").tampered, []);
});

test("a drill: an outage and a stale backup page the ntfy topic, with hysteresis", async () => {
  const dir = mkdtempSync(join(tmpdir(), "pd-drill-"));
  const opsStatus = join(dir, "ops-status.json");
  const alertState = join(dir, "alert-state.json");
  const backupStatus = join(dir, "backup-status.json");

  // Noon Pacific: the drill must not depend on when the suite happens to run, and a
  // page suppressed by quiet hours is a different test.
  const NOW = "2026-12-09T20:00:00Z";

  /** @type {{title?: string, body?: string, priority?: string}[]} */
  const notifications = [];

  const server = createServer((request, response) => {
    let body = "";
    request.setEncoding("utf8");
    request.on("data", (chunk) => {
      body += chunk;
    });
    request.on("end", () => {
      const url = new URL(request.url ?? "/", "http://127.0.0.1");
      if (url.pathname === "/metrics") {
        response.writeHead(200, { "content-type": "application/openmetrics-text; version=1.0.0" });
        response.end(
          [
            'phone_diary_portal_request_duration_seconds_bucket{route="device",le="0.1"} 100',
            'phone_diary_portal_request_duration_seconds_bucket{route="device",le="0.2"} 100',
            'phone_diary_portal_request_duration_seconds_bucket{route="device",le="0.5"} 100',
            'phone_diary_portal_request_duration_seconds_bucket{route="device",le="+Inf"} 100',
            "# EOF",
          ].join("\n"),
        );
        return;
      }
      if (url.pathname === "/health/detail") {
        response.writeHead(200, { "content-type": "application/json" });
        response.end(JSON.stringify({ supabase: "up" }));
        return;
      }
      if (url.pathname === "/alert-topic") {
        notifications.push({
          title: request.headers.title,
          body,
          priority: request.headers.priority,
        });
        response.writeHead(200, { "content-type": "application/json" });
        response.end("{}");
        return;
      }
      if (url.pathname === "/rest/v1/job_runs") {
        response.writeHead(200, { "content-type": "application/json" });
        response.end(
          JSON.stringify([
            {
              job: "storage",
              cadence: "PT30M",
              last_success_at: NOW,
              last_result: { percent: 40, band: "ok" },
            },
            {
              job: "retention",
              cadence: "PT30M",
              last_success_at: NOW,
            },
          ]),
        );
        return;
      }
      if (url.pathname === "/rest/v1/ops_alerts" || url.pathname === "/rest/v1/devices") {
        response.writeHead(200, { "content-type": "application/json" });
        response.end("[]");
        return;
      }
      response.writeHead(404, { "content-type": "application/json" });
      response.end("{}");
    });
  });

  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const port = /** @type {any} */ (server.address()).port;

  // A backup finished 60 hours before the drill's clock: stale, not failed.
  const finished = new Date(Date.parse(NOW) - 60 * 3_600_000).toISOString();
  writeFileSync(
    backupStatus,
    JSON.stringify({
      status: "ok",
      started_at: finished,
      finished_at: finished,
      exit_code: 0,
      bytes: 100,
      sha256: "b".repeat(64),
      artifact: "pd-old.dump.age",
    }),
  );

  const base = `http://127.0.0.1:${port}`;
  // Asynchronous on purpose: the fake backend lives in this process, and a blocking
  // exec would hold the event loop the child is waiting on.
  const run = async () => {
    const { stdout } = await execFileAsync(
      "node",
      [join(ROOT, "tools/ops/alerts.mjs"), "--simulate", "supabase_up=false", "--now", NOW],
      {
        env: {
          PATH: process.env.PATH,
          PD_SUPABASE_URL: `${base}`,
          PD_SERVICE_ROLE_KEY: "service-role-for-the-drill",
          PD_PORTAL_BASE: `${base}`,
          PD_BACKUP_STATUS: backupStatus,
          PD_OPS_STATUS: opsStatus,
          PD_ALERT_STATE: alertState,
          PD_NTFY_URL: `${base}`,
          PD_NTFY_TOPIC: "alert-topic",
          PD_NTFY_TOKEN: "tk_drill",
          TZ: "UTC",
        },
        encoding: "utf8",
      },
    );
    return JSON.parse(stdout);
  };

  try {
    // Minute 1: both conditions breach. The backup is critical and opens; the outage is
    // a condition and needs a second sample.
    const first = await run();
    assert.equal(first.events.some((event) => event.code === "PD-ALERT-BACKUP-STALE"), true);
    assert.equal(first.events.some((event) => event.code === "PD-ALERT-SUPABASE-DOWN"), false);
    assert.equal(first.delivered.includes("PD-ALERT-BACKUP-STALE"), true);

    // Minute 2: the outage is confirmed and paged.
    const second = await run();
    assert.equal(second.events.some((event) => event.code === "PD-ALERT-SUPABASE-DOWN"), true);
    assert.equal(second.delivered.includes("PD-ALERT-SUPABASE-DOWN"), true);

    assert.deepEqual(
      notifications.map((note) => note.title),
      ["PD-ALERT-BACKUP-STALE open", "PD-ALERT-SUPABASE-DOWN open"],
    );
    const stale = notifications.find((note) => note.title.includes("BACKUP"));
    assert.match(String(stale?.body), /60 h/);
    assert.match(String(stale?.body), /Runbook: RB-04\./);
    assert.equal(String(stale?.body).includes("pd-old.dump.age"), false, "no artifact name in a page");
    assert.equal(String(stale?.priority), "urgent");
    assert.equal(String(notifications[1]?.body).includes("token"), false);

    // The snapshot /metrics serves, and the mode a state file is written with.
    // AUD-02: assert only the security-relevant bits. writeAtomic() creates the files
    // with { mode } and no chmod, so the host umask may clear the group-read bit the
    // 0o640 snapshot asks for — exact equality is umask-sensitive and breaks on a
    // fresh checkout with umask 077. What must hold under any umask: the owner can
    // read and write, nobody outside the group can touch either file, and the alert
    // state is the owner's alone (no group access at all, not even read).
    const snapshot = readJsonAtDescriptor(opsStatus);
    assert.equal(snapshot.database.percent, 40);
    assert.equal(snapshot.jobs.late, 0);
    const opsMode = modeAtDescriptor(opsStatus);
    assert.equal(opsMode & 0o600, 0o600, `ops-status owner read+write, got 0o${opsMode.toString(8)}`);
    assert.equal(opsMode & 0o027, 0, `ops-status no group write and no other access, got 0o${opsMode.toString(8)}`);
    const alertMode = modeAtDescriptor(alertState);
    assert.equal(alertMode & 0o600, 0o600, `alert-state owner read+write, got 0o${alertMode.toString(8)}`);
    assert.equal(alertMode & 0o077, 0, `alert-state no group/other access, got 0o${alertMode.toString(8)}`);

    const state = readJsonAtDescriptor(alertState);
    assert.equal(state.slos.portal_p95_ms.open, false, "200 ms is the boundary, not a breach");
    assert.equal(state.slos.backup_age_h.open, true);
    assert.equal(typeof state.salt, "string");
  } finally {
    await new Promise((resolve) => server.close(resolve));
  }
});
