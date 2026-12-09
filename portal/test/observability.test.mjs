// Zero-PII logging, request correlation, and the bounded metrics exporter (W09-04).
//
// These pin the properties a running process cannot demonstrate about itself: that a
// field which is not on the allow-list never reaches a log line, that a secret placed
// in a free-text value is redacted, that the request id reaches the backend call (so
// `append_audit()` can store it), and that the metric series count is bounded by the
// route table rather than by how many URLs a stranger requests.

import assert from "node:assert/strict";
import test from "node:test";

import {
  createLogger,
  logRecord,
  redactText,
  statusClass,
  uuidv7,
} from "../src/lib/logging.js";
import {
  Metrics,
  BUCKETS,
  parseBackupStatus,
  parseOpsStatus,
  routeClass,
  routeClasses,
} from "../src/lib/metrics.js";
import { currentRequestId, requestIdHeaders, runWithRequestId } from "../src/lib/request-context.js";

const JWT =
  "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U";
const COORDINATES = "39.5296329,-119.8138027";

test("uuidv7 is time-ordered and a valid v7 uuid", () => {
  const early = uuidv7(1_700_000_000_000);
  const late = uuidv7(1_700_000_001_000);
  const pattern = /^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;
  assert.match(early, pattern);
  assert.match(late, pattern);
  assert.ok(early < late, "a later timestamp must sort later");
  assert.notEqual(uuidv7(), uuidv7());
});

test("a record carries only allow-listed fields, coerced", () => {
  const record = logRecord(
    {
      event: "request",
      method: "get",
      route: "/f/:familyId/devices/:deviceId/diary",
      status: "200",
      duration_ms: "12.4",
      principal: "session",
      // Not on the list, and never will be: this is where notification text would go.
      notification_text: "She messaged Casey at 9pm",
      latitude: 39.5296329,
    },
    1_700_000_000_000,
  );
  assert.deepEqual(record, {
    ts: "2023-11-14T22:13:20.000Z",
    level: "info",
    event: "request",
    method: "GET",
    route: "device-diary",
    status: 200,
    duration_ms: 12,
    principal: "session",
  });
});

test("hostile values in every allow-listed field do not survive", () => {
  const secrets = [
    "She told Casey she was at the library",
    COORDINATES,
    JWT,
    "123456",
    "wifi-password-hunter2",
    "jane.doe@example.com",
  ];
  const line = JSON.stringify(
    logRecord(
      {
        event: `request ${secrets[0]}`,
        level: secrets[4],
        request_id: secrets[2],
        method: `GET ${secrets[3]}`,
        route: `/f/${secrets[5]}/devices/${secrets[3]}`,
        status: secrets[0],
        status_class: secrets[1],
        duration_ms: secrets[4],
        principal: secrets[5],
        error_class: secrets[0],
        code: secrets[5],
        severity: secrets[4],
        runbook: secrets[0],
        note: secrets[1],
      },
      1_700_000_000_000,
    ),
  );
  for (const secret of secrets) {
    assert.equal(line.includes(secret), false, `leaked: ${secret}`);
  }
  // Bounded values still came through, so the test is not passing because the record
  // is empty. An unrecognised event is dropped rather than guessed at.
  assert.equal(line.includes('"event"'), false);
  assert.match(line, /"principal":"anonymous"/);
  assert.match(line, /"level":"info"/);
});

test("redactText removes JWTs, tokens, addresses, coordinates and opaque blobs", () => {
  const input = [
    "Authorization: Bearer abc.def.ghi",
    `jwt ${JWT}`,
    "mail jane.doe@example.com",
    `at ${COORDINATES}`,
    `key ${"a".repeat(64)}`,
    "x".repeat(400),
  ].join(" | ");
  const out = redactText(input);
  for (const leaked of [JWT, "jane.doe@example.com", COORDINATES, "a".repeat(64)]) {
    assert.equal(out.includes(leaked), false, `leaked: ${leaked}`);
  }
  assert.match(out, /\[redacted:jwt\]/);
  assert.match(out, /\[redacted:email\]/);
  assert.match(out, /\[redacted:coordinate\]/);
  assert.match(out, /\[truncated\]/);
  assert.ok(out.length <= 160 + "[truncated]".length);
});

test("statusClass collapses 99 statuses into five labels", () => {
  assert.equal(statusClass(200), "2xx");
  assert.equal(statusClass(304), "3xx");
  assert.equal(statusClass(404), "4xx");
  assert.equal(statusClass(503), "5xx");
  assert.equal(statusClass(Number.NaN), "5xx");
});

test("the request id is visible inside its request and nowhere else", async () => {
  assert.equal(currentRequestId(), "");
  assert.deepEqual(requestIdHeaders(), {});

  let seenInside = "";
  let headersInside = {};
  await runWithRequestId("0190f0aa-0000-7000-8000-000000000001", async () => {
    await Promise.resolve();
    seenInside = currentRequestId();
    headersInside = requestIdHeaders({ Authorization: "Bearer x" });
  });

  assert.equal(seenInside, "0190f0aa-0000-7000-8000-000000000001");
  assert.deepEqual(headersInside, {
    Authorization: "Bearer x",
    "x-request-id": "0190f0aa-0000-7000-8000-000000000001",
  });
  assert.equal(currentRequestId(), "", "the store must not leak past the request");
});

test("the logger writes one NDJSON line to its sink", () => {
  const lines = [];
  const log = createLogger({ write: (line) => lines.push(line), now: () => 1_700_000_000_000 });
  log.log({ event: "startup" });
  assert.equal(lines.length, 1);
  const parsed = JSON.parse(lines[0]);
  assert.equal(parsed.event, "startup");
  assert.equal(parsed.ts, "2023-11-14T22:13:20.000Z");
  assert.equal(lines[0].includes("\n"), false);
});

test("route classes are a closed table, so a raw path is never a label", () => {
  assert.equal(routeClass("/f/:familyId/devices/:deviceId/diary"), "device-diary");
  assert.equal(routeClass("/assets/portal.css"), "asset");
  assert.equal(routeClass("/f/9a1c/devices/44ab/diary"), "other");
  assert.equal(routeClass("/nope"), "other");
  assert.equal(routeClass("/*"), "other");
  const classes = routeClasses();
  assert.ok(classes.includes("other"));
  assert.ok(classes.length < 60, `route table grew to ${classes.length} classes`);
});

test("metric series stay bounded however many paths are recorded", () => {
  const metrics = new Metrics();
  for (let i = 0; i < 500; i += 1) {
    metrics.recordRequest({
      route: `/f/family-${i}/devices/device-${i}/diary?email=parent${i}%40example.com`,
      status: 200 + (i % 5) * 100,
      durationMs: i,
    });
  }
  metrics.recordRequest({ route: "/health", status: 200, durationMs: 5 });

  const text = metrics.render({ now: Date.now() });
  const series = text
    .split("\n")
    .filter((line) => line && !line.startsWith("#"))
    .map((line) => line.slice(0, line.lastIndexOf(" ")));
  const unique = new Set(series);
  assert.equal(unique.size, series.length, "a series was emitted twice");
  // Two classes are present ("other" and "health"): at most 5 status counters plus
  // 8 buckets, +Inf, sum and count per class, plus the two process gauges.
  assert.ok(unique.size <= 2 * (5 + BUCKETS.length + 3) + 2, `series grew to ${unique.size}`);
  assert.match(text, /route="other"/);
  assert.match(text, /route="health"/);
  assert.equal(text.includes("family-1"), false, "a raw path reached a label");
  assert.equal(text.includes("example.com"), false, "a query string reached a label");
  assert.match(text, /# EOF\n$/);
});

test("an empty registry still parses and names what it exports", () => {
  const text = new Metrics().render({ now: Date.now() });
  assert.match(text, /^# HELP phone_diary_portal_requests_total/m);
  assert.match(text, /phone_diary_portal_up 1/);
  assert.match(text, /# EOF\n$/);
  assert.equal(text.includes("phone_diary_backup_age_seconds"), false);
});

test("the backup sentinel is parsed strictly and absent when malformed", () => {
  const good = {
    status: "ok",
    started_at: "2026-12-09T02:00:00Z",
    finished_at: "2026-12-09T02:04:00Z",
    exit_code: 0,
    bytes: 1234567,
    sha256: "a".repeat(64),
    artifact: "pd-20261209T020000Z.dump.age",
  };
  const parsed = parseBackupStatus(JSON.stringify(good));
  assert.equal(parsed?.status, "ok");
  assert.equal(parsed?.bytes, 1234567);
  assert.equal(parsed?.sha256, "a".repeat(64));

  assert.equal(parseBackupStatus("not json"), null);
  assert.equal(parseBackupStatus(JSON.stringify({ ...good, status: "weird" })), null);
  assert.equal(parseBackupStatus(JSON.stringify({ ...good, finished_at: "yesterday" })), null);

  const metrics = new Metrics();
  metrics.recordBackup(parseBackupStatus(JSON.stringify({ ...good, finished_at: "2026-12-08T02:04:00Z" })));
  const text = metrics.render({ now: Date.parse("2026-12-09T02:04:00Z") });
  assert.match(text, /phone_diary_backup_age_seconds 86400/);
  assert.match(text, /phone_diary_backup_last_success 1/);
  assert.match(text, /phone_diary_backup_bytes 1234567/);

  const failed = new Metrics();
  failed.recordBackup(parseBackupStatus(JSON.stringify({ ...good, status: "failed", exit_code: 3 })));
  assert.match(failed.render(), /phone_diary_backup_last_success 0/);
});

test("supabase gauges appear only once a probe has run", () => {
  const metrics = new Metrics();
  assert.equal(metrics.render().includes("phone_diary_supabase_up"), false);
  metrics.recordSupabase({ up: false, rttSeconds: 3.2 });
  const text = metrics.render();
  assert.match(text, /phone_diary_supabase_up 0/);
  assert.match(text, /phone_diary_supabase_rtt_seconds 3.2/);
});

test("the watchdog snapshot becomes gauges, and its bands stay four series", () => {
  const snapshot = {
    checked_at: "2026-12-09T12:00:00Z",
    database: { bytes: 470_000_000, budget_bytes: 524_288_000, percent: 89.6, band: "high" },
    shedding: true,
    jobs: { late: 1 },
    ingest: { requests: 1000, limited: 42 },
    sync: { requests: 500, errors: 3 },
  };
  const metrics = new Metrics();
  metrics.recordOps(parseOpsStatus(JSON.stringify(snapshot)));
  const text = metrics.render({ now: Date.parse("2026-12-09T12:01:00Z") });

  assert.match(text, /phone_diary_ops_age_seconds 60/);
  assert.match(text, /phone_diary_database_used_ratio 0\.896/);
  assert.match(text, /phone_diary_database_size_bytes 470000000/);
  assert.match(text, /phone_diary_database_budget_bytes 524288000/);
  assert.match(text, /phone_diary_storage_band\{band="high"\} 1/);
  assert.match(text, /phone_diary_storage_band\{band="ok"\} 0/);
  assert.match(text, /phone_diary_storage_shedding 1/);
  assert.match(text, /phone_diary_jobs_late 1/);
  assert.match(text, /phone_diary_ingest_measured 1/);
  assert.match(text, /phone_diary_ingest_rate_limited_ratio 0\.042/);
  assert.match(text, /phone_diary_sync_error_ratio 0\.006/);
  // Four bands exactly, however large the deployment is.
  assert.equal((text.match(/phone_diary_storage_band\{/g) ?? []).length, 4);
  assert.match(text, /# EOF\n$/);
});

test("a snapshot that could not measure a series says so instead of reporting zero", () => {
  const metrics = new Metrics();
  metrics.recordOps(
    parseOpsStatus(
      JSON.stringify({
        checked_at: "2026-12-09T12:00:00Z",
        database: null,
        shedding: null,
        jobs: { late: 0 },
        ingest: { requests: 0, limited: 0 },
        sync: null,
      }),
    ),
  );
  const text = metrics.render({ now: Date.parse("2026-12-09T12:00:00Z") });
  assert.equal(text.includes("phone_diary_database_used_ratio"), false);
  assert.equal(text.includes("phone_diary_storage_band"), false);
  assert.equal(text.includes("phone_diary_storage_shedding"), false);
  assert.match(text, /phone_diary_jobs_late 0/);
  assert.match(text, /phone_diary_ingest_measured 0/, "zero samples is not a measurement");
  assert.equal(text.includes("phone_diary_sync_error_ratio"), false);
});

test("a malformed or impossible snapshot is absent, not a zeroed dashboard", () => {
  assert.equal(parseOpsStatus("not json"), null);
  assert.equal(parseOpsStatus(JSON.stringify({ database: {} })), null, "no checked_at");
  assert.equal(
    parseOpsStatus(
      JSON.stringify({
        checked_at: "2026-12-09T12:00:00Z",
        database: { percent: 2000, band: "melted" },
      }),
    )?.database?.band,
    null,
    "a band outside the breaker's vocabulary is dropped",
  );
  assert.equal(
    parseOpsStatus(
      JSON.stringify({ checked_at: "2026-12-09T12:00:00Z", ingest: { requests: 10, limited: 20 } }),
    )?.ingest,
    null,
    "more refusals than requests is a corrupt counter, not a ratio",
  );
});
