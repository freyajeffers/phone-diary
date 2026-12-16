#!/usr/bin/env node
// @ts-check
// The SLO watchdog: collect, evaluate, publish, notify (§13.17).
//
// Runs from `phone-diary-alerts.timer` every 60 s. Three outputs, each with one job:
//
//   /var/lib/phone-diary/ops-status.json   what was measured, for /metrics to serve
//   /var/lib/phone-diary/alert-state.json  hysteresis state, so a flapping series is
//                                          one alert and not sixty a minute
//   ntfy → SMTP                             the page itself, non-PII, code + number +
//                                          runbook id, with a per-deployment pseudonym
//                                          for the phone instead of its id
//
// The credential split is deliberate. This process holds the service-role key because
// it reads `job_runs`, `ops_alerts` and `devices.info`; the portal does not, and serves
// the snapshot file instead. Nothing here writes to the database.
//
// Exit status: 0 once the check has run, whatever it found — a monitoring timer that
// fails is a second outage. 2 only when the check could not start (no URL or key).
//
// Usage:
//   PD_SUPABASE_URL=… PD_SERVICE_ROLE_KEY=… node tools/ops/alerts.mjs
//   node tools/ops/alerts.mjs --dry-run            # evaluate and print, send nothing
//   node tools/ops/alerts.mjs --simulate supabase_up=false   # chaos drill

import { mkdirSync, readFileSync, renameSync, writeFileSync } from "node:fs";
import { dirname } from "node:path";

import {
  DPC_TAMPER,
  SLOS,
  deviceRef,
  emptyState,
  evaluate,
  formatAlert,
  shouldSend,
} from "./slo.mjs";
import { ntfyRequest, sendNtfy, sendSmtp } from "./transport.mjs";

const KEY_HEADER = "apikey";

/** @returns {Record<string, string|undefined>} */
function env() {
  return process.env;
}

/** @param {string[]} argv */
function parseArgs(argv) {
  /** @type {{dryRun: boolean, simulate: Record<string, string>, now: number|null, help: boolean}} */
  const out = { dryRun: false, simulate: {}, now: null, help: false };
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    if (arg === "--dry-run") out.dryRun = true;
    else if (arg === "--help" || arg === "-h") out.help = true;
    else if (arg === "--now") out.now = Date.parse(argv[++i] ?? "");
    else if (arg.startsWith("--now=")) out.now = Date.parse(arg.slice(6));
    else if (arg === "--simulate") {
      const pair = argv[++i] ?? "";
      const at = pair.indexOf("=");
      if (at > 0) out.simulate[pair.slice(0, at)] = pair.slice(at + 1);
    } else if (arg.startsWith("--simulate=")) {
      const pair = arg.slice(11);
      const at = pair.indexOf("=");
      if (at > 0) out.simulate[pair.slice(0, at)] = pair.slice(at + 1);
    }
  }
  return out;
}

const HELP = `usage: alerts.mjs [--dry-run] [--now <iso>] [--simulate <key>=<value>]

Environment (all optional except the first two):
  PD_SUPABASE_URL / SUPABASE_URL          PostgREST base, e.g. http://127.0.0.1:54321
  PD_SERVICE_ROLE_KEY / SUPABASE_SERVICE_ROLE_KEY
  PD_PORTAL_BASE                          default http://127.0.0.1:8090
  PD_HEALTH_TOKEN                         bearer for a non-loopback scrape
  PD_BACKUP_STATUS                        default /var/lib/phone-diary/backup-status.json
  PD_OPS_STATUS                           default /var/lib/phone-diary/ops-status.json
  PD_ALERT_STATE                          default /var/lib/phone-diary/alert-state.json
  PD_CLIENT_SLO                           optional ingest/sync counters (see docs)
  PD_NTFY_URL PD_NTFY_TOPIC PD_NTFY_TOKEN
  PD_SMTP_HOST PD_SMTP_PORT PD_SMTP_USER PD_SMTP_PASS PD_SMTP_FROM PD_ALERT_EMAIL

--simulate keys: portal_p95_ms, backup_age_h, backup_success, db_percent, jobs_late,
                 ingest_429_ratio, sync_error_ratio, supabase_up, tamper_refs (comma list)
`;

/** @param {string} url @param {Record<string, string>} headers */
async function getJson(url, headers) {
  const response = await fetch(url, { headers, signal: AbortSignal.timeout(5000) });
  if (!response.ok) throw new Error(`${new URL(url).pathname}: HTTP ${response.status}`);
  return await response.json();
}

/**
 * Reads the tables the watchdog needs with the service-role key. Each call is separate
 * so one unreadable table degrades one SLO rather than the whole check.
 * @param {{supabaseUrl: string, serviceKey: string}} cfg
 */
async function readBackend({ supabaseUrl, serviceKey }) {
  const base = supabaseUrl.replace(/\/+$/, "");
  const headers = { [KEY_HEADER]: serviceKey, Authorization: `Bearer ${serviceKey}` };
  const rest = `${base}/rest/v1`;

  /** @param {string} path */
  const table = async (path) => {
    try {
      const value = await getJson(`${rest}/${path}`, headers);
      return Array.isArray(value) ? value : [];
    } catch {
      return null;
    }
  };

  return {
    jobs: await table("job_runs?select=job,cadence,last_success_at,last_failure_at,since,last_result"),
    alerts: await table("ops_alerts?select=kind,severity,dedupe_key,evidence,last_seen_at&state=neq.resolved"),
    devices: await table("devices?select=id,info"),
  };
}

/**
 * `cadence` is a Postgres interval rendered as ISO-8601 by PostgREST (PT30M, PT1H).
 * A parse failure is null, and a null cadence means that job cannot be judged late —
 * never that it is fine.
 * @param {unknown} value
 * @returns {number|null} seconds
 */
export function parseIntervalSeconds(value) {
  const match = /^P(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?)?$/.exec(String(value ?? ""));
  if (!match) return null;
  const [, days, hours, minutes, seconds] = match;
  if (!days && !hours && !minutes && !seconds) return null;
  return (
    Number(days ?? 0) * 86_400 +
    Number(hours ?? 0) * 3600 +
    Number(minutes ?? 0) * 60 +
    Number(seconds ?? 0)
  );
}

/**
 * Jobs three cadences late, using the same rule as `job_check_job_liveness_v1` so the
 * page and the alert row never disagree about what "late" means.
 * @param {any[]|null} jobs
 * @param {number} now
 * @returns {{late: number, names: string[]}}
 */
export function lateJobs(jobs, now) {
  if (!jobs) return { late: 0, names: [] };
  const names = [];
  for (const job of jobs) {
    const cadence = parseIntervalSeconds(job.cadence);
    if (cadence === null) continue;
    const lastOk = Date.parse(job.last_success_at ?? job.since ?? "");
    if (!Number.isFinite(lastOk)) continue;
    if (lastOk < now - cadence * 3000) names.push(String(job.job));
  }
  return { late: names.length, names };
}

/**
 * Approximates p95 from an OpenMetrics histogram: sum every route's bucket counts, then
 * take the smallest bucket whose cumulative count covers 95% of observations. An
 * approximation is the honest shape here — the alternative is keeping every sample in
 * memory to compute an exact quantile, which is how a monitoring process becomes the
 * thing that falls over.
 * @param {string} text
 * @returns {number|null} milliseconds
 */
export function histogramP95Ms(text) {
  /** @type {Map<number, number>} */
  const buckets = new Map();
  let total = 0;
  let infinite = 0;
  const line = /^phone_diary_portal_request_duration_seconds_bucket\{route="[^"]*",le="([^"]+)"\}\s+(\d+)$/;
  for (const raw of String(text).split("\n")) {
    const match = line.exec(raw);
    if (!match) continue;
    const count = Number(match[2]);
    if (!Number.isFinite(count)) continue;
    if (match[1] === "+Inf") {
      infinite += count;
      total = Math.max(total, count);
      continue;
    }
    const bound = Number(match[1]);
    if (!Number.isFinite(bound)) continue;
    buckets.set(bound, (buckets.get(bound) ?? 0) + count);
    total = Math.max(total, buckets.get(bound) ?? 0);
  }
  // Every route's +Inf is its own observation count, so the deployment total is their
  // sum; the per-bucket maximum is only a floor for an exposition without +Inf.
  if (infinite > 0) total = infinite;
  if (total <= 0) return null;
  const target = total * 0.95;
  for (const bound of [...buckets.keys()].sort((a, b) => a - b)) {
    if ((buckets.get(bound) ?? 0) >= target) return Math.round(bound * 1000);
  }
  return null;
}

/** @param {unknown} info @returns {"owner"|"not_owner"|null} */
function ownerFlag(info) {
  if (!info || typeof info !== "object") return null;
  const raw = /** @type {Record<string, unknown>} */ (info).device_owner;
  if (raw === true || raw === "true") return "owner";
  if (raw === false || raw === "false") return "not_owner";
  return null;
}

/**
 * Compares each phone's Device Owner flag with the last check. A phone that was Device
 * Owner and is not now lost the role — the one condition that is a P0 whether or not
 * the series looks calm, because it means the app can be uninstalled.
 *
 * @param {any[]|null} devices
 * @param {Record<string, any>} previous of state
 * @param {string} salt
 * @returns {{tampered: string[], devices: Record<string, string>, seen: number}}
 */
export function detectTamper(devices, previous, salt) {
  /** @type {Record<string, string>} */
  const next = {};
  /** @type {string[]} */
  const tampered = [];
  if (!devices) return { tampered, devices: { ...previous }, seen: 0 };

  for (const device of devices) {
    const flag = ownerFlag(device.info);
    if (!flag) continue;
    const ref = deviceRef(String(device.id), salt);
    next[ref] = flag;
    if (previous[ref] === "owner" && flag === "not_owner") tampered.push(ref);
  }
  return { tampered, devices: next, seen: Object.keys(next).length };
}

/**
 * @param {string} path
 * @param {Record<string, unknown>} doc
 * @param {number} mode
 */
function writeAtomic(path, doc, mode) {
  mkdirSync(dirname(path), { recursive: true, mode: 0o750 });
  const tmp = `${path}.tmp.${process.pid}`;
  writeFileSync(tmp, `${JSON.stringify(doc, null, 2)}\n`, { mode });
  renameSync(tmp, path);
}

/** @param {string} path @returns {any|null} */
function readJson(path) {
  try {
    return JSON.parse(readFileSync(path, "utf8"));
  } catch {
    return null;
  }
}

/** @param {Record<string, string|undefined>} envIn */
function configuration(envIn) {
  const supabaseUrl = envIn.PD_SUPABASE_URL ?? envIn.SUPABASE_URL ?? "";
  const serviceKey = envIn.PD_SERVICE_ROLE_KEY ?? envIn.SUPABASE_SERVICE_ROLE_KEY ?? "";
  return {
    supabaseUrl: supabaseUrl.replace(/\/+$/, ""),
    serviceKey,
    portalBase: (envIn.PD_PORTAL_BASE ?? "http://127.0.0.1:8090").replace(/\/+$/, ""),
    healthToken: envIn.PD_HEALTH_TOKEN ?? "",
    backupStatus: envIn.PD_BACKUP_STATUS ?? "/var/lib/phone-diary/backup-status.json",
    opsStatus: envIn.PD_OPS_STATUS ?? "/var/lib/phone-diary/ops-status.json",
    alertState: envIn.PD_ALERT_STATE ?? "/var/lib/phone-diary/alert-state.json",
    clientSlo: envIn.PD_CLIENT_SLO ?? "",
    ntfy: {
      baseUrl: envIn.PD_NTFY_URL ?? "",
      topic: envIn.PD_NTFY_TOPIC ?? "",
      token: envIn.PD_NTFY_TOKEN ?? "",
    },
    smtp: {
      host: envIn.PD_SMTP_HOST ?? "",
      port: Number(envIn.PD_SMTP_PORT ?? 465),
      user: envIn.PD_SMTP_USER ?? "",
      pass: envIn.PD_SMTP_PASS ?? "",
      from: envIn.PD_SMTP_FROM ?? "",
      to: envIn.PD_ALERT_EMAIL ?? "",
    },
  };
}

/** @param {string} base @param {string} token */
async function scrapeMetrics(base, token) {
  try {
    /** @type {Record<string, string>} */
    const headers = token ? { Authorization: `Bearer ${token}` } : {};
    const response = await fetch(`${base}/metrics`, { headers, signal: AbortSignal.timeout(5000) });
    if (!response.ok) return null;
    return await response.text();
  } catch {
    return null;
  }
}

/**
 * @param {string} base
 * @param {string} token
 * @param {string} supabaseUrl
 */
async function probeSupabase(base, token, supabaseUrl) {
  /** @type {Record<string, string>} */
  const headers = token ? { Authorization: `Bearer ${token}` } : {};
  try {
    const response = await fetch(`${base}/health/detail`, { headers, signal: AbortSignal.timeout(5000) });
    if (response.ok) {
      const body = await response.json();
      return body.supabase === "up" || body.supabase === true;
    }
  } catch {
    // fall through to the direct probe
  }
  try {
    const response = await fetch(`${supabaseUrl}/auth/v1/health`, { signal: AbortSignal.timeout(5000) });
    return response.ok;
  } catch {
    return false;
  }
}

/** @param {Record<string, string>} simulate @param {string} key */
function simulatedNumber(simulate, key) {
  if (!Object.hasOwn(simulate, key)) return undefined;
  const value = Number(simulate[key]);
  return Number.isFinite(value) ? value : null;
}

/**
 * @param {any[]|null} alerts
 * @param {string} kind
 * @returns {any|undefined}
 */
function findAlert(alerts, kind) {
  return (alerts ?? []).find((row) => row.kind === kind || row.dedupe_key === kind);
}

async function main() {
  const args = parseArgs(process.argv.slice(2));
  if (args.help) {
    process.stdout.write(HELP);
    return 0;
  }

  const cfg = configuration(env());
  const now = args.now ?? Date.now();

  if (!cfg.supabaseUrl || !cfg.serviceKey) {
    process.stderr.write("alerts: PD_SUPABASE_URL and PD_SERVICE_ROLE_KEY are required\n");
    return 2;
  }

  const previous = readJson(cfg.alertState) ?? emptyState();
  const salt = previous.salt ?? deviceRef(String(now), String(Math.random()));
  previous.salt = salt;

  const backend = await readBackend(cfg);
  const metricsText = await scrapeMetrics(cfg.portalBase, cfg.healthToken);
  const backup = readJson(cfg.backupStatus);
  const clientSlo = cfg.clientSlo ? readJson(cfg.clientSlo) : null;

  const storageAlert = findAlert(backend.alerts, "STORAGE_PRESSURE");
  // The breaker's own last run is the better source: the alert row exists only while the
  // database is above 75%, so reading the percentage from it would make the dashboard go
  // blank exactly when storage is healthy. The alert's evidence is the fallback for a
  // deployment whose storage job has not recorded a result yet.
  const storageJob = (backend.jobs ?? []).find((job) => job.job === "storage");
  const storage = storageJob?.last_result?.percent !== undefined
    ? storageJob.last_result
    : storageAlert?.evidence ?? null;
  const storagePercent =
    storage && Number.isFinite(Number(storage.percent)) ? Number(storage.percent) : null;
  const { late } = lateJobs(backend.jobs, now);
  const { tampered, devices } = detectTamper(backend.devices, previous.devices ?? {}, salt);

  const backupFinished = backup ? Date.parse(String(backup.finished_at ?? "")) : Number.NaN;
  const backupAgeHours = Number.isFinite(backupFinished)
    ? Math.max(0, (now - backupFinished) / 3_600_000)
    : null;

  const supabaseUp = await probeSupabase(cfg.portalBase, cfg.healthToken, cfg.supabaseUrl);

  /** @type {Record<string, number|null>} */
  const samples = {
    portal_p95_ms: histogramP95Ms(metricsText ?? ""),
    // UnifiedPush delivery has no server-side receipt: the wake is sent and the device's
    // next sync proves it, minutes later. Defined in the SLO table, reported as no_data.
    push_p95_s: null,
    backup_age_h: backupAgeHours,
    db_percent: storagePercent,
    ingest_429_ratio:
      clientSlo?.ingest && Number(clientSlo.ingest.requests) > 0
        ? Number(clientSlo.ingest.limited) / Number(clientSlo.ingest.requests)
        : null,
    sync_error_ratio:
      clientSlo?.sync && Number(clientSlo.sync.requests) > 0
        ? Number(clientSlo.sync.errors) / Number(clientSlo.sync.requests)
        : null,
    jobs_late: late,
  };

  for (const key of Object.keys(samples)) {
    const forced = simulatedNumber(args.simulate, key);
    if (forced !== undefined) samples[key] = forced;
  }

  /** @type {Record<string, boolean|null>} */
  const conditions = {
    supabase_up: Object.hasOwn(args.simulate, "supabase_up")
      ? args.simulate.supabase_up === "true"
      : supabaseUp,
    backup_success: backup
      ? Object.hasOwn(args.simulate, "backup_success")
        ? args.simulate.backup_success === "true"
        : backup.status === "ok"
      : null,
  };

  const tamperedRefs = Object.hasOwn(args.simulate, "tamper_refs")
    ? args.simulate.tamper_refs.split(",").map((ref) => ref.trim()).filter(Boolean)
    : tampered;

  const { events, state } = evaluate(samples, {
    now,
    previous,
    conditions,
    tampered: tamperedRefs,
  });
  state.salt = salt;
  state.devices = devices;
  state.checkedAt = now;

  const snapshot = {
    checked_at: new Date(now).toISOString(),
    database:
      storagePercent === null
        ? null
        : {
            bytes: Number(storage?.bytes ?? 0) || null,
            budget_bytes: Number(storage?.budget_bytes ?? 0) || null,
            percent: storagePercent,
            band: typeof storage?.band === "string" ? storage.band : null,
          },
    shedding:
      storage && (storage.shed_archived !== undefined || storage.dropped_vectors !== undefined)
        ? Number(storage.shed_archived ?? 0) > 0 || Number(storage.dropped_vectors ?? 0) > 0
        : storage
          ? ["high", "critical"].includes(String(storage.band))
          : null,
    jobs: { late },
    ingest: clientSlo?.ingest ?? null,
    sync: clientSlo?.sync ?? null,
    open_alerts: (backend.alerts ?? []).map((row) => row.dedupe_key).slice(0, 50),
  };

  const delivered = [];
  const failed = [];
  for (const event of events) {
    if (!shouldSend(event) || args.dryRun) continue;
    const text = formatAlert(event, now);
    try {
      if (cfg.ntfy.baseUrl && cfg.ntfy.topic) {
        const request = ntfyRequest({
          baseUrl: cfg.ntfy.baseUrl,
          topic: cfg.ntfy.topic,
          token: cfg.ntfy.token,
          title: text.title,
          message: text.body,
          priority: text.priority,
          tags: text.tags,
        });
        await sendNtfy(request);
      } else if (cfg.smtp.host && cfg.smtp.to) {
        await sendSmtp({
          host: cfg.smtp.host,
          port: cfg.smtp.port,
          user: cfg.smtp.user,
          pass: cfg.smtp.pass,
          from: cfg.smtp.from || cfg.smtp.user,
          to: cfg.smtp.to,
          subject: text.title,
          body: text.body,
        });
      } else {
        throw new Error("no transport configured");
      }
      delivered.push(event.code);
    } catch (error) {
      // ntfy is preferred and SMTP is the fallback: a failed push that is never retried
      // over mail is a page that never arrives, and quiet hours are when nobody looks.
      if (cfg.smtp.host && cfg.smtp.to) {
        try {
          const text = formatAlert(event, now);
          await sendSmtp({
            host: cfg.smtp.host,
            port: cfg.smtp.port,
            user: cfg.smtp.user,
            pass: cfg.smtp.pass,
            from: cfg.smtp.from || cfg.smtp.user,
            to: cfg.smtp.to,
            subject: text.title,
            body: text.body,
          });
          delivered.push(event.code);
          continue;
        } catch {
          // fall through to the failure record
        }
      }
      failed.push({ code: event.code, error: error instanceof Error ? error.name : "Error" });
    }
  }

  if (!args.dryRun) {
    // lgtm[js/http-to-file-access] -- this is the bounded, allow-listed monitoring snapshot;
    // it is intentionally persisted for the loopback /metrics reader and never executable.
    writeAtomic(cfg.opsStatus, snapshot, 0o640);
    writeAtomic(cfg.alertState, state, 0o600);
  }

  process.stdout.write(
    `${JSON.stringify({
      checked_at: snapshot.checked_at,
      samples,
      events: events.map((event) => ({
        type: event.type,
        code: event.code,
        severity: event.severity,
        notify: event.notify,
      })),
      delivered,
      failed,
      dry_run: args.dryRun,
    })}\n`,
  );
  return 0;
}

// Only run when executed, so the pure helpers above can be imported by tests.
if (process.argv[1] && import.meta.url === `file://${process.argv[1]}`) {
  main()
    .then((code) => process.exit(code))
    .catch((error) => {
      process.stderr.write(`alerts: ${error instanceof Error ? error.message : String(error)}\n`);
      process.exit(2);
    });
}

export { SLOS, DPC_TAMPER, formatAlert, deviceRef };
