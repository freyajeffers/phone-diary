// @ts-check
// Bounded-cardinality metrics for the loopback listener (§13.17, W09-04).
//
// Two rules decide the shape of this module:
//
//   1. A label may not carry anything that varies per user, family, device or URL.
//      The unit is a *route class* — a name from a closed table — and a *status class*
//      (`2xx`), so the series count is a constant no matter how many families the
//      deployment serves. A raw path is never a label.
//   2. The exporter parses to OpenMetrics and ends with `# EOF`, so a scraper can tell
//      a truncated response from a complete one.

import { readFileSync } from "node:fs";

/** Millisecond histogram buckets; the SLO boundaries are 200 ms and 500 ms. */
export const BUCKETS = Object.freeze([0.025, 0.05, 0.1, 0.2, 0.5, 1, 2, 5]);

/** Status classes are a closed set of five. */
const STATUS_CLASSES = Object.freeze(["1xx", "2xx", "3xx", "4xx", "5xx"]);

/**
 * Hono's matched route template → the name used in a metric label and a log line.
 * Exact templates from portal/src/index.js. A template that is not here is "other",
 * which is the property that makes the cardinality bound true for a URL a caller
 * invented.
 */
const ROUTE_TEMPLATES = new Map([
  ["/account", "account"],
  ["/health", "health"],
  ["/health/detail", "health-detail"],
  ["/metrics", "metrics"],
  ["/", "home"],
  ["/demo", "demo"],
  ["/preferences", "preferences"],
  ["/theme", "theme"],
  ["/language", "language"],
  ["/start", "start"],
  ["/start/family", "start"],
  ["/start/join", "start"],
  ["/join/:token", "join"],
  ["/sign-in", "sign-in"],
  ["/sign-out", "sign-out"],
  ["/auth/magic-link", "auth"],
  ["/auth/google", "auth"],
  ["/auth/callback", "auth"],
  ["/auth/session", "auth"],
  ["/account", "account"],
  ["/account/passkeys", "account"],
  ["/account/passkeys/registration", "account"],
  ["/account/passkeys/registration/verify", "account"],
  ["/account/passkeys/step-up", "account"],
  ["/account/sessions", "account"],
  ["/account/sessions/end-all", "account"],
  ["/account/sessions/end-others", "account"],
  ["/account/sessions/:id/end", "account"],
  ["/attest/challenge", "attest"],
  ["/attest", "attest"],
  ["/deletion-receipt/:code", "receipt"],
  ["/f/:familyId", "family"],
  ["/f/:familyId/requests", "requests"],
  ["/f/:familyId/reports", "reports"],
  ["/f/:familyId/delete", "family-action"],
  ["/f/:familyId/home", "family-action"],
  ["/f/:familyId/home/clear", "family-action"],
  ["/f/:familyId/invite", "family-action"],
  ["/f/:familyId/pairing-code", "family-action"],
  ["/f/:familyId/time-requests/:requestId", "family-action"],
  ["/f/:familyId/devices/:deviceId", "device"],
  ["/f/:familyId/devices/:deviceId/managed", "device-detail"],
  ["/f/:familyId/devices/:deviceId/live", "device-detail"],
  ["/f/:familyId/devices/:deviceId/owner", "device-detail"],
  ["/f/:familyId/devices/:deviceId/diary", "device-diary"],
  ["/f/:familyId/devices/:deviceId/stats", "device-stats"],
  ["/f/:familyId/devices/:deviceId/export", "device-export"],
  ["/f/:familyId/devices/:deviceId/policy", "policy"],
  ["/f/:familyId/devices/:deviceId/policy/advanced", "policy"],
  ["/f/:familyId/devices/:deviceId/capture", "device-command"],
  ["/f/:familyId/devices/:deviceId/remove", "device-command"],
  ["/f/:familyId/devices/:deviceId/commands", "device-command"],
  ["/f/:familyId/devices/:deviceId/sync", "device-command"],
  ["/f/:familyId/devices/:deviceId/breakglass", "device-command"],
  ["/f/:familyId/devices/:deviceId/restore-code", "device-command"],
  ["/f/:familyId/devices/:deviceId/sneakernet/policy", "sneakernet"],
  ["/f/:familyId/devices/:deviceId/sneakernet/events", "sneakernet"],
]);

const ROUTE_CLASSES = new Set(["asset", ...ROUTE_TEMPLATES.values(), "other"]);

/**
 * The stable class for a route template. Assets are matched by prefix because the
 * table is generated; everything else must be an exact template.
 * @param {string} template
 * @returns {string}
 */
export function routeClass(template) {
  const path = String(template ?? "");
  if (path.startsWith("/assets/")) return "asset";
  if (ROUTE_CLASSES.has(path)) return path;
  return ROUTE_TEMPLATES.get(path) ?? "other";
}

/**
 * Classify either a route template or a concrete request path. The public
 * routeClass() stays template-only so raw identifiers never become labels.
 * @param {string} path
 * @returns {string}
 */
export function routeClassForPath(path) {
  const value = String(path ?? "");
  if (/[.@]/.test(value)) return "other";
  const exact = routeClass(value);
  if (exact !== "other" || value === "other") return exact;
  for (const [candidate, label] of ROUTE_TEMPLATES) {
    const pattern = new RegExp(`^${candidate.replace(/:[^/]+/g, "[^/]+")}$`);
    if (pattern.test(value)) return label;
  }
  return "other";
}

/**
 * Classify a request when the framework did not expose its matched template.
 * @param {string} template
 * @param {string} concretePath
 * @returns {string}
 */
export function routeClassForRequest(template, concretePath) {
  const exact = routeClass(template);
  return exact !== "other" ? exact : routeClassForPath(concretePath);
}

/** Every class a metric series may use, sorted, for the cardinality test. */
export function routeClasses() {
  return [...new Set(["asset", ...ROUTE_TEMPLATES.values(), "other"])].sort();
}

/** @param {string} value */
function escapeLabel(value) {
  return String(value).replace(/\\/g, "\\\\").replace(/"/g, '\\"').replace(/\n/g, "\\n");
}

/** @param {number} value */
function number(value) {
  return Number.isFinite(value) ? String(Math.round(value * 1000) / 1000) : "0";
}

/**
 * Parses the backup watchdog sentinel (written by tools/backup/run-backup.sh).
 * A malformed file is *absent*, not an exception: a monitoring endpoint that throws
 * because its own state is broken is worse than one that reports what it knows.
 *
 * @param {string} raw
 * @returns {{status: "ok"|"failed", finishedAt: number, bytes: number, sha256: string, exitCode: number}|null}
 */
export function parseBackupStatus(raw) {
  try {
    const doc = JSON.parse(raw);
    if (!doc || typeof doc !== "object") return null;
    const status = doc.status;
    if (status !== "ok" && status !== "failed") return null;
    const finishedAt = Date.parse(String(doc.finished_at ?? ""));
    if (!Number.isFinite(finishedAt)) return null;
    const bytes = Number(doc.bytes);
    const exitCode = Number(doc.exit_code);
    const sha256 = String(doc.sha256 ?? "");
    return {
      status,
      finishedAt,
      bytes: Number.isFinite(bytes) && bytes >= 0 ? bytes : 0,
      sha256: /^[0-9a-f]{64}$/.test(sha256) ? sha256 : "",
      exitCode: Number.isFinite(exitCode) ? exitCode : status === "ok" ? 0 : 1,
    };
  } catch {
    return null;
  }
}

/**
 * Reads and parses the sentinel, or returns null when it is unreadable.
 * @param {string} path
 * @returns {ReturnType<typeof parseBackupStatus>}
 */
export function readBackupStatus(path) {
  try {
    return parseBackupStatus(readFileSync(path, "utf8"));
  } catch {
    return null;
  }
}

/** The four storage bands, from the breaker's own vocabulary. */
export const STORAGE_BANDS = Object.freeze(["ok", "warn", "high", "critical"]);

/** @param {unknown} value */
function finiteOrNull(value) {
  const n = Number(value);
  return Number.isFinite(n) && n >= 0 ? n : null;
}

/**
 * A sample of everything the SLO watchdog measured, written by `tools/ops/alerts.mjs`
 * after each check.
 *
 * The portal does not hold the service-role key and must not: reading `job_runs` or
 * `ops_alerts` with the anon key is impossible by grant, and widening those grants so
 * a scrape endpoint could read them would put operator state behind the same
 * credential every phone uses. So the watchdog — which does hold the key — writes this
 * file and /metrics serves it. Two processes, one credential boundary.
 *
 * A field the watchdog could not measure is `null`, never 0: "no data" and "a good
 * number" are different facts, and a dashboard that cannot tell them apart reports
 * calm during an outage.
 *
 * @param {string} raw
 * @returns {{
 *   checkedAt: number,
 *   database: {bytes: number|null, budgetBytes: number|null, percent: number|null, band: string|null}|null,
 *   shedding: boolean|null,
 *   jobsLate: number|null,
 *   ingest: {measured: boolean, requests: number, limited: number}|null,
 *   sync: {measured: boolean, requests: number, errors: number}|null,
 * }|null}
 */
export function parseOpsStatus(raw) {
  try {
    const doc = JSON.parse(raw);
    if (!doc || typeof doc !== "object") return null;
    const checkedAt = Date.parse(String(doc.checked_at ?? ""));
    if (!Number.isFinite(checkedAt)) return null;

    /** @type {{bytes: number|null, budgetBytes: number|null, percent: number|null, band: string|null}|null} */
    let database = null;
    if (doc.database && typeof doc.database === "object") {
      const band = String(doc.database.band ?? "");
      const percent = finiteOrNull(doc.database.percent);
      database = {
        bytes: finiteOrNull(doc.database.bytes),
        budgetBytes: finiteOrNull(doc.database.budget_bytes),
        percent: percent !== null && percent <= 1000 ? percent : null,
        band: STORAGE_BANDS.includes(band) ? band : null,
      };
    }

    /** @param {unknown} section @param {string[]} names */
    const counter = (section, names) => {
      if (!section || typeof section !== "object") return null;
      const s = /** @type {Record<string, unknown>} */ (section);
      const requests = finiteOrNull(s[names[0]]);
      const bad = finiteOrNull(s[names[1]]);
      if (requests === null || bad === null || bad > requests) return null;
      return { measured: requests > 0, requests, [names[1]]: bad };
    };

    return {
      checkedAt,
      database,
      shedding: typeof doc.shedding === "boolean" ? doc.shedding : null,
      jobsLate: finiteOrNull(doc.jobs?.late),
      ingest: /** @type {any} */ (counter(doc.ingest, ["requests", "limited"])),
      sync: /** @type {any} */ (counter(doc.sync, ["requests", "errors"])),
    };
  } catch {
    return null;
  }
}

/**
 * @param {string} path
 * @returns {ReturnType<typeof parseOpsStatus>}
 */
export function readOpsStatus(path) {
  try {
    return parseOpsStatus(readFileSync(path, "utf8"));
  } catch {
    return null;
  }
}

export class Metrics {
  constructor() {
    /** @type {Map<string, Map<string, number>>} route class → status class → count */
    this.requests = new Map();
    /** @type {Map<string, {count: number, sumSeconds: number, buckets: number[]}>} */
    this.durations = new Map();
    this.supabaseUp = null;
    this.supabaseRttSeconds = null;
    this.backup = /** @type {ReturnType<typeof parseBackupStatus>} */ (null);
    this.ops = /** @type {ReturnType<typeof parseOpsStatus>} */ (null);
    this.startedAt = Date.now();
  }

  /**
   * @param {{route: string, status: number, durationMs: number}} sample
   */
  recordRequest({ route, status, durationMs }) {
    const cls = routeClassForPath(route);
    const statusCls = status >= 100 && status <= 599 ? `${Math.floor(status / 100)}xx` : "5xx";
    const byStatus = this.requests.get(cls) ?? new Map();
    byStatus.set(statusCls, (byStatus.get(statusCls) ?? 0) + 1);
    this.requests.set(cls, byStatus);

    const histogram = this.durations.get(cls) ?? {
      count: 0,
      sumSeconds: 0,
      buckets: BUCKETS.map(() => 0),
    };
    const seconds = Math.max(0, Number(durationMs) || 0) / 1000;
    histogram.count += 1;
    histogram.sumSeconds += seconds;
    BUCKETS.forEach((bound, index) => {
      if (seconds <= bound) histogram.buckets[index] += 1;
    });
    this.durations.set(cls, histogram);
  }

  /** @param {{up: boolean, rttSeconds: number}|null} sample */
  recordSupabase(sample) {
    if (!sample) {
      this.supabaseUp = null;
      this.supabaseRttSeconds = null;
      return;
    }
    this.supabaseUp = sample.up ? 1 : 0;
    this.supabaseRttSeconds = Math.max(0, Number(sample.rttSeconds) || 0);
  }

  /** @param {ReturnType<typeof parseBackupStatus>} status */
  recordBackup(status) {
    this.backup = status;
  }

  /** @param {ReturnType<typeof parseOpsStatus>} status */
  recordOps(status) {
    this.ops = status;
  }

  /** Test-only: drop every sample. */
  reset() {
    this.requests.clear();
    this.durations.clear();
    this.supabaseUp = null;
    this.supabaseRttSeconds = null;
    this.backup = null;
    this.ops = null;
    this.startedAt = Date.now();
  }

  /**
   * OpenMetrics exposition. Ends with `# EOF` so truncation is detectable.
   * @param {{now?: number}} [options]
   * @returns {string}
   */
  render({ now = Date.now() } = {}) {
    const lines = [];

    lines.push("# HELP phone_diary_portal_requests_total HTTP requests by route class and status class.");
    lines.push("# TYPE phone_diary_portal_requests_total counter");
    const classes = [...this.requests.keys()].sort();
    for (const cls of classes) {
      const byStatus = this.requests.get(cls) ?? new Map();
      for (const statusCls of STATUS_CLASSES) {
        const count = byStatus.get(statusCls);
        if (!count) continue;
        lines.push(
          `phone_diary_portal_requests_total{route="${escapeLabel(cls)}",status="${statusCls}"} ${count}`,
        );
      }
    }

    lines.push("# HELP phone_diary_portal_request_duration_seconds Portal request duration by route class.");
    lines.push("# TYPE phone_diary_portal_request_duration_seconds histogram");
    for (const cls of [...this.durations.keys()].sort()) {
      const histogram = /** @type {{count: number, sumSeconds: number, buckets: number[]}} */ (
        this.durations.get(cls)
      );
      BUCKETS.forEach((bound, index) => {
        lines.push(
          `phone_diary_portal_request_duration_seconds_bucket{route="${escapeLabel(cls)}",le="${bound}"} ${histogram.buckets[index]}`,
        );
      });
      lines.push(
        `phone_diary_portal_request_duration_seconds_bucket{route="${escapeLabel(cls)}",le="+Inf"} ${histogram.count}`,
      );
      lines.push(
        `phone_diary_portal_request_duration_seconds_sum{route="${escapeLabel(cls)}"} ${number(histogram.sumSeconds)}`,
      );
      lines.push(
        `phone_diary_portal_request_duration_seconds_count{route="${escapeLabel(cls)}"} ${histogram.count}`,
      );
    }

    lines.push("# HELP phone_diary_portal_up Always 1 while the portal can answer a scrape.");
    lines.push("# TYPE phone_diary_portal_up gauge");
    lines.push("phone_diary_portal_up 1");

    lines.push("# HELP phone_diary_portal_start_time_seconds Process start, in Unix seconds.");
    lines.push("# TYPE phone_diary_portal_start_time_seconds gauge");
    lines.push(`phone_diary_portal_start_time_seconds ${Math.floor(this.startedAt / 1000)}`);

    if (this.supabaseUp !== null) {
      lines.push("# HELP phone_diary_supabase_up 1 when Supabase Auth last answered a health probe.");
      lines.push("# TYPE phone_diary_supabase_up gauge");
      lines.push(`phone_diary_supabase_up ${this.supabaseUp}`);
    }
    if (this.supabaseRttSeconds !== null) {
      lines.push("# HELP phone_diary_supabase_rtt_seconds Supabase Auth health probe round-trip.");
      lines.push("# TYPE phone_diary_supabase_rtt_seconds gauge");
      lines.push(`phone_diary_supabase_rtt_seconds ${number(this.supabaseRttSeconds)}`);
    }

    if (this.backup) {
      const age = Math.max(0, (now - this.backup.finishedAt) / 1000);
      lines.push("# HELP phone_diary_backup_age_seconds Seconds since the last finished backup run.");
      lines.push("# TYPE phone_diary_backup_age_seconds gauge");
      lines.push(`phone_diary_backup_age_seconds ${Math.round(age)}`);
      lines.push("# HELP phone_diary_backup_last_success 1 when the last backup run exited 0.");
      lines.push("# TYPE phone_diary_backup_last_success gauge");
      lines.push(`phone_diary_backup_last_success ${this.backup.status === "ok" ? 1 : 0}`);
      lines.push("# HELP phone_diary_backup_bytes Size of the last published backup artifact.");
      lines.push("# TYPE phone_diary_backup_bytes gauge");
      lines.push(`phone_diary_backup_bytes ${this.backup.bytes}`);
    }

    if (this.ops) {
      const ops = this.ops;
      lines.push("# HELP phone_diary_ops_age_seconds Seconds since the SLO watchdog last completed a check.");
      lines.push("# TYPE phone_diary_ops_age_seconds gauge");
      lines.push(`phone_diary_ops_age_seconds ${Math.round(Math.max(0, (now - ops.checkedAt) / 1000))}`);

      const db = ops.database;
      if (db?.percent !== null && db?.percent !== undefined) {
        lines.push(
          "# HELP phone_diary_database_used_ratio Database size as a fraction of the 500 MB free-tier budget.",
        );
        lines.push("# TYPE phone_diary_database_used_ratio gauge");
        lines.push(`phone_diary_database_used_ratio ${number(db.percent / 100)}`);
      }
      if (db?.bytes !== null && db?.bytes !== undefined) {
        lines.push("# HELP phone_diary_database_size_bytes Measured database size.");
        lines.push("# TYPE phone_diary_database_size_bytes gauge");
        lines.push(`phone_diary_database_size_bytes ${db.bytes}`);
      }
      if (db?.budgetBytes !== null && db?.budgetBytes !== undefined) {
        lines.push("# HELP phone_diary_database_budget_bytes Configured storage budget.");
        lines.push("# TYPE phone_diary_database_budget_bytes gauge");
        lines.push(`phone_diary_database_budget_bytes ${db.budgetBytes}`);
      }
      if (db?.band) {
        // Four series, one per band, 1 for the active one: a dashboard can graph the
        // band as a state and the cardinality cannot grow with a measured number.
        lines.push("# HELP phone_diary_storage_band Current storage band from the circuit breaker.");
        lines.push("# TYPE phone_diary_storage_band gauge");
        for (const band of STORAGE_BANDS) {
          lines.push(`phone_diary_storage_band{band="${band}"} ${band === db.band ? 1 : 0}`);
        }
      }
      if (ops.shedding !== null) {
        lines.push(
          "# HELP phone_diary_storage_shedding 1 when the breaker is deleting archived rows or vectors.",
        );
        lines.push("# TYPE phone_diary_storage_shedding gauge");
        lines.push(`phone_diary_storage_shedding ${ops.shedding ? 1 : 0}`);
      }
      if (ops.jobsLate !== null) {
        lines.push("# HELP phone_diary_jobs_late Scheduled jobs that are three cadences late.");
        lines.push("# TYPE phone_diary_jobs_late gauge");
        lines.push(`phone_diary_jobs_late ${ops.jobsLate}`);
      }
      if (ops.ingest) {
        lines.push("# HELP phone_diary_ingest_measured 1 when ingest counters were supplied to the watchdog.");
        lines.push("# TYPE phone_diary_ingest_measured gauge");
        lines.push(`phone_diary_ingest_measured ${ops.ingest.measured ? 1 : 0}`);
        lines.push("# HELP phone_diary_ingest_rate_limited_ratio Share of ingest calls answered PT429.");
        lines.push("# TYPE phone_diary_ingest_rate_limited_ratio gauge");
        lines.push(`phone_diary_ingest_rate_limited_ratio ${number(ops.ingest.limited / ops.ingest.requests)}`);
      }
      if (ops.sync) {
        lines.push("# HELP phone_diary_sync_measured 1 when sync counters were supplied to the watchdog.");
        lines.push("# TYPE phone_diary_sync_measured gauge");
        lines.push(`phone_diary_sync_measured ${ops.sync.measured ? 1 : 0}`);
        lines.push("# HELP phone_diary_sync_error_ratio Share of sync attempts that failed.");
        lines.push("# TYPE phone_diary_sync_error_ratio gauge");
        lines.push(`phone_diary_sync_error_ratio ${number(ops.sync.errors / ops.sync.requests)}`);
      }
    }

    lines.push("# EOF");
    return `${lines.join("\n")}\n`;
  }
}

/** The process-wide registry the middleware and the /metrics route share. */
export const metrics = new Metrics();
