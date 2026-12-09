// @ts-check
// The SLO rules, with hysteresis, quiet hours and one code per condition (§13.17).
//
// Three decisions shape this file:
//
//   1. **One alert is one condition.** Every alert has a stable code
//      (`PD-ALERT-BACKUP-STALE`), a runbook id (`RB-04`) and a dedupe key, so the
//      notification a phone-owner's operator receives at 03:00 tells them which page to
//      open. A message that says "backup problem" and nothing else is a page that starts
//      with ten minutes of reading.
//   2. **Hysteresis, not a threshold.** A series that crosses 200 ms for one scrape is a
//      busy minute, not an incident; a series that crosses it twice running, and stays
//      over for five checks before it is declared healthy again, is a fact. Warnings need
//      two consecutive breaches, criticals one (a 500 ms p95 for a minute is already an
//      incident), and a resolution needs five clean samples so a flapping series does not
//      send "resolved, open, resolved" all afternoon.
//   3. **No data is not a good number.** A metric the watchdog could not read leaves the
//      alert exactly as it was — it neither opens nor resolves. Silence during an outage
//      must not be reported as recovery.
//
// The rules are pure: samples and previous state in, events and next state out. The
// transport, the clock and the database live in `alerts.mjs`, so every rule below is
// testable without a socket (portal/test/slo-rules.test.mjs).

import { createHash } from "node:crypto";

/** Consecutive breaching checks required before an alert opens. */
export const CONFIRM = Object.freeze({ warning: 2, critical: 1 });

/** Consecutive clean checks required before an open alert resolves. */
export const CLEAR_STREAK = 5;

/** A still-open alert is re-notified at most this often. */
export const RENOTIFY_MS = 6 * 60 * 60 * 1000;

/** Quiet hours: local time, inclusive of the start hour and exclusive of the end. */
export const QUIET = Object.freeze({ startHour: 21, endHour: 7, timeZone: "America/Los_Angeles" });

/** Thresholds and the facts a page needs. `warnAt`/`critAt` are "at or above". */
export const SLOS = Object.freeze({
  portal_p95_ms: {
    code: "PD-ALERT-PORTAL-SLOW",
    runbook: "RB-02",
    warnAt: 200,
    critAt: 500,
    unit: "ms",
    what: "portal server-response p95",
  },
  push_p95_s: {
    code: "PD-ALERT-PUSH-SLOW",
    runbook: "RB-01",
    warnAt: 5,
    critAt: 15,
    unit: "s",
    what: "UnifiedPush wake delivery p95",
  },
  backup_age_h: {
    code: "PD-ALERT-BACKUP-STALE",
    runbook: "RB-04",
    warnAt: 26,
    critAt: 48,
    unit: "h",
    what: "age of the last finished backup",
  },
  db_percent: {
    code: "PD-ALERT-DB-PRESSURE",
    runbook: "RB-01",
    warnAt: 75,
    critAt: 85,
    unit: "%",
    what: "database share of the storage budget",
  },
  ingest_429_ratio: {
    code: "PD-ALERT-INGEST-429",
    runbook: "RB-01",
    warnAt: 0.01,
    critAt: 0.05,
    unit: "ratio",
    what: "share of ingest calls answered PT429",
  },
  sync_error_ratio: {
    code: "PD-ALERT-SYNC-ERRORS",
    runbook: "RB-01",
    warnAt: 0.02,
    critAt: 0.1,
    unit: "ratio",
    what: "share of sync attempts that failed",
  },
  jobs_late: {
    code: "PD-ALERT-JOB-STALE",
    runbook: "RB-01",
    warnAt: 1,
    critAt: 2,
    unit: "jobs",
    what: "scheduled jobs three cadences late",
  },
});

/** Conditions that are true/false rather than numeric. */
export const CONDITIONS = Object.freeze({
  supabase_up: {
    code: "PD-ALERT-SUPABASE-DOWN",
    runbook: "RB-01",
    what: "Supabase answers its health probe",
  },
  backup_success: {
    code: "PD-ALERT-BACKUP-FAILED",
    runbook: "RB-04",
    what: "the last backup run exited 0",
  },
});

/** The P0 condition: a phone that had Device Owner no longer does. */
export const DPC_TAMPER = Object.freeze({
  code: "PD-ALERT-DPC-TAMPER",
  runbook: "RB-04",
  severity: "critical",
  what: "Device Owner removed from a paired phone",
});

/** @param {number} value @param {{warnAt: number, critAt: number}} def */
export function classify(value, def) {
  if (!Number.isFinite(value)) return "no_data";
  if (value >= def.critAt) return "critical";
  if (value >= def.warnAt) return "warning";
  return "ok";
}

/**
 * Local hour for the quiet-hours window, without a date library. Intl is the only
 * time-zone database Node ships, and a hard-coded offset would be wrong twice a year.
 * @param {number} now
 * @param {string} [timeZone]
 * @returns {number}
 */
export function localHour(now, timeZone = QUIET.timeZone) {
  const parts = new Intl.DateTimeFormat("en-US", {
    timeZone,
    hour: "2-digit",
    hour12: false,
  }).formatToParts(new Date(now));
  const hour = parts.find((part) => part.type === "hour")?.value ?? "0";
  return Number(hour) % 24;
}

/**
 * @param {number} now
 * @param {{startHour: number, endHour: number, timeZone: string}} [window]
 * @returns {boolean}
 */
export function inQuietHours(now, window = QUIET) {
  const hour = localHour(now, window.timeZone);
  // A window that wraps midnight (21..7) is one condition, not two comparisons that
  // each look wrong half the time.
  if (window.startHour > window.endHour) {
    return hour >= window.startHour || hour < window.endHour;
  }
  return hour >= window.startHour && hour < window.endHour;
}

/**
 * A pseudonymous reference to one phone: stable for this deployment, useless anywhere
 * else, and short enough to read out loud. An alert must be able to say *which* phone
 * without naming the child, and a device id in a push notification is a name.
 *
 * @param {string} deviceId
 * @param {string} salt
 * @returns {string}
 */
export function deviceRef(deviceId, salt) {
  return createHash("sha256").update(`${salt}:${deviceId}`).digest("base64url").slice(0, 12);
}

/** @returns {Record<string, unknown>} an empty state document */
export function emptyState() {
  return { version: 1, slos: {}, devices: {} };
}

/** @param {unknown} value */
function asState(value) {
  if (!value || typeof value !== "object") return emptyState();
  const state = /** @type {Record<string, any>} */ (value);
  if (!state.slos || typeof state.slos !== "object") state.slos = {};
  if (!state.devices || typeof state.devices !== "object") state.devices = {};
  state.version = 1;
  return state;
}

/**
 * One evaluation.
 *
 * @param {Record<string, number|null|undefined>} samples numeric samples, keyed like SLOS
 * @param {{
 *   now: number,
 *   previous?: Record<string, unknown>|null,
 *   conditions?: Record<string, boolean|null|undefined>,
 *   tampered?: string[],
 *   quiet?: {startHour: number, endHour: number, timeZone: string},
 * }} options
 * @returns {{events: Array<Record<string, any>>, state: Record<string, any>}}
 */
export function evaluate(samples, { now, previous = null, conditions = {}, tampered = [], quiet = QUIET }) {
  const state = asState(previous);
  const events = [];
  const isQuiet = inQuietHours(now, quiet);

  /**
   * @param {Record<string, any>} alert
   * @param {"warning"|"critical"} severity
   */
  const notify = (alert, severity) => {
    // A P0 condition is the one thing that must not wait for morning: a phone that lost
    // Device Owner is a child who can uninstall the app.
    const alwaysNotify = Boolean(alert.alwaysNotify);
    if (isQuiet && !alwaysNotify) {
      alert.pendingNotify = true;
      return false;
    }
    alert.pendingNotify = false;
    alert.lastNotifiedAt = now;
    alert.notifiedSeverity = severity;
    return true;
  };

  /** @param {string} key @param {typeof SLOS[keyof typeof SLOS]} def */
  for (const [key, def] of Object.entries(SLOS)) {
    const raw = samples[key];
    const value = typeof raw === "number" && Number.isFinite(raw) ? raw : null;
    const severity = value === null ? "no_data" : classify(value, def);

    const alert = /** @type {Record<string, any>} */ (
      state.slos[key] ?? { breach: 0, okStreak: 0, severity: "ok", open: false }
    );
    state.slos[key] = alert;
    alert.value = value;

    if (severity === "no_data") {
      // Hold everything: an unreadable metric is not evidence of health or of failure.
      continue;
    }

    if (severity === "ok") {
      alert.breach = 0;
      alert.okStreak = (alert.okStreak ?? 0) + 1;
      if (alert.open && alert.okStreak >= CLEAR_STREAK) {
        alert.open = false;
        alert.severity = "ok";
        alert.pendingNotify = false;
        events.push({
          type: "resolve",
          code: def.code,
          runbook: def.runbook,
          slo: key,
          value,
          at: now,
          notify: true,
        });
      }
      continue;
    }

    alert.okStreak = 0;
    alert.breach = (alert.breach ?? 0) + 1;
    const rank = /** @type {Record<string, number>} */ ({ warning: 1, critical: 2 });
    const confirmed = alert.breach >= (CONFIRM[severity] ?? 1);

    if (!alert.open && confirmed) {
      alert.open = true;
      alert.openedAt = now;
      alert.severity = severity;
      const sent = notify(alert, severity);
      events.push({
        type: "open",
        code: def.code,
        runbook: def.runbook,
        slo: key,
        severity,
        value,
        at: now,
        notify: sent,
        deferred: alert.pendingNotify === true,
      });
      continue;
    }

    if (alert.open && rank[severity] > rank[alert.severity]) {
      alert.severity = severity;
      const sent = notify(alert, severity);
      events.push({
        type: "escalate",
        code: def.code,
        runbook: def.runbook,
        slo: key,
        severity,
        value,
        at: now,
        notify: sent,
        deferred: alert.pendingNotify === true,
      });
      continue;
    }

    if (alert.open) {
      // Still open, still bad. Re-notify only when the last page has aged out, so a
      // week-long condition is one message a day and not 1,440. A quiet-hours hold
      // waits for the window to end rather than sending halfway through it.
      if (alert.pendingNotify && isQuiet && !alert.alwaysNotify) continue;
      const last = Number(alert.lastNotifiedAt ?? 0);
      if (alert.pendingNotify || now - last >= RENOTIFY_MS) {
        if (notify(alert, alert.severity)) {
          events.push({
            type: "renotify",
            code: def.code,
            runbook: def.runbook,
            slo: key,
            severity: alert.severity,
            value,
            at: now,
            notify: true,
            deferred: false,
          });
        }
      }
    }
  }

  /** @param {string} key @param {{code: string, runbook: string, what: string}} def */
  for (const [key, def] of Object.entries(CONDITIONS)) {
    const raw = conditions[key];
    if (raw === null || raw === undefined) continue;
    const healthy = key === "supabase_up" ? raw === true : raw === true;
    const alert = /** @type {Record<string, any>} */ (
      state.slos[key] ?? { breach: 0, okStreak: 0, severity: "ok", open: false }
    );
    state.slos[key] = alert;

    if (healthy) {
      alert.breach = 0;
      alert.okStreak = (alert.okStreak ?? 0) + 1;
      if (alert.open && alert.okStreak >= CLEAR_STREAK) {
        alert.open = false;
        alert.severity = "ok";
        alert.pendingNotify = false;
        events.push({ type: "resolve", code: def.code, runbook: def.runbook, slo: key, at: now, notify: true });
      }
      continue;
    }

    alert.okStreak = 0;
    alert.breach = (alert.breach ?? 0) + 1;
    if (!alert.open && alert.breach >= CONFIRM.warning) {
      alert.open = true;
      alert.openedAt = now;
      alert.severity = "critical";
      const sent = notify(alert, "critical");
      events.push({
        type: "open",
        code: def.code,
        runbook: def.runbook,
        slo: key,
        severity: "critical",
        at: now,
        notify: sent,
        deferred: alert.pendingNotify === true,
      });
    } else if (alert.open) {
      if (alert.pendingNotify && isQuiet && !alert.alwaysNotify) continue;
      const last = Number(alert.lastNotifiedAt ?? 0);
      if (alert.pendingNotify || now - last >= RENOTIFY_MS) {
        if (notify(alert, alert.severity)) {
          events.push({
            type: "renotify",
            code: def.code,
            runbook: def.runbook,
            slo: key,
            severity: alert.severity,
            at: now,
            notify: true,
            deferred: false,
          });
        }
      }
    }
  }

  // P0: one alert per phone, deduplicated by its pseudonym.
  for (const ref of tampered) {
    const key = `dpc_tamper:${ref}`;
    const alert = /** @type {Record<string, any>} */ (
      state.slos[key] ?? { breach: 0, okStreak: 0, severity: "ok", open: false, alwaysNotify: true }
    );
    alert.alwaysNotify = true;
    state.slos[key] = alert;
    if (alert.open) continue;
    alert.open = true;
    alert.openedAt = now;
    alert.severity = DPC_TAMPER.severity;
    events.push({
      type: "open",
      code: DPC_TAMPER.code,
      runbook: DPC_TAMPER.runbook,
      slo: "dpc_tamper",
      device_ref: ref,
      severity: DPC_TAMPER.severity,
      at: now,
      notify: notify(alert, DPC_TAMPER.severity),
    });
  }

  state.updatedAt = now;
  return { events, state };
}

/** @param {string} code */
function codeFor(code) {
  const def = Object.values(SLOS).find((sl) => sl.code === code) ??
    Object.values(CONDITIONS).find((c) => c.code === code);
  return def;
}

/**
 * The text one notification carries: numbers, a code and a runbook id. Never a family
 * name, never a child's, never a diary line — the alerting path has no access to those
 * and nothing here would carry one if it did.
 *
 * @param {Record<string, any>} event
 * @param {number} [now]
 * @returns {{title: string, body: string, priority: string, tags: string[]}}
 */
export function formatAlert(event, now = Date.now()) {
  const severity = event.severity ?? "warning";
  const resolved = event.type === "resolve";
  const noun = resolved ? "resolved" : event.type === "escalate" ? "escalated" : "open";
  const title = `${event.code} ${noun}`;
  const lines = [];

  if (event.device_ref) {
    lines.push(`Phone ${event.device_ref} is no longer Device Owner.`);
    lines.push("A child can uninstall or disable the app on that handset.");
  } else if (event.value !== undefined && event.value !== null && event.slo) {
    const def = codeFor(event.code);
    const unit = /** @type {any} */ (def)?.unit ?? "";
    const what = /** @type {any} */ (def)?.what ?? event.slo;
    lines.push(
      `${what}: ${event.value}${unit === "ratio" ? "" : ` ${unit}`}${
        unit === "ratio" ? ` (${(Number(event.value) * 100).toFixed(2)}%)` : ""
      }.`,
    );
  } else {
    const what = /** @type {any} */ (codeFor(event.code))?.what ?? event.slo;
    lines.push(`${what}.`);
  }

  if (severity === "critical") lines.push("Severity: critical.");
  if (resolved) lines.push("The condition has cleared for five consecutive checks.");
  if (event.deferred === true) {
    lines.push("Quiet hours: this was recorded when it happened and is being delivered now.");
  }
  lines.push(`Runbook: ${event.runbook ?? "RB-01"}.`);
  lines.push(`Checked: ${new Date(now).toISOString()}.`);

  return {
    title,
    body: lines.join("\n"),
    priority: severity === "critical" ? "urgent" : "default",
    tags: resolved ? ["white_check_mark"] : severity === "critical" ? ["rotating_light"] : ["warning"],
  };
}

/**
 * True when the event should leave the host. A resolve always does — "it is fixed" is
 * the one message an operator wants immediately — and a suppressed event does not.
 * @param {Record<string, any>} event
 */
export function shouldSend(event) {
  return event.notify !== false;
}
