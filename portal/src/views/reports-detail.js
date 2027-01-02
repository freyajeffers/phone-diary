// @ts-check
// The reports page's three honest parts: the summarized days, the alerts, and what the
// phone said about itself.
//
// Nothing here computes anything. The completeness word, the evidence references and the
// alert kinds all arrive from the database; this module decides how each one is said, and
// it refuses to say "complete" about a word it does not recognise.

import { t } from "../i18n/index.js";
import { duration, escapeHtml, isoDateTime, relativeTime } from "../lib/format.js";
import { statusBadge } from "./badges.js";

/**
 * The three completeness words, and the badge each one becomes.
 *
 * The vocabulary is closed on purpose: a day is complete (every bucket the phone sent was
 * itself complete), partial (something in it was estimated or cut short), or degraded (no
 * bucket arrived at all). A degraded day is *unknown*, not zero use, which is why its
 * label is "no report" rather than a number with a warning beside it.
 */
export const COMPLETENESS = Object.freeze({
  complete: Object.freeze({ tone: "ok", label: "complete" }),
  partial: Object.freeze({ tone: "warn", label: "partial" }),
  degraded: Object.freeze({ tone: "bad", label: "no report" }),
});

/** The word a day's completeness becomes, for a caller that needs the text alone. */
export function completenessWord(word) {
  return Object.hasOwn(COMPLETENESS, String(word)) ? COMPLETENESS[String(word)] : COMPLETENESS.degraded;
}

/**
 * One day's badge.
 *
 * An unknown word (a future aggregation version, a truncated row) renders as the weakest
 * claim, never the strongest: a page that said "complete" because it did not understand
 * the row would be telling a parent something the database never said.
 *
 * @param {string} word @param {boolean} [provisional]
 */
export function summaryBadge(word, provisional = false) {
  const key = Object.hasOwn(COMPLETENESS, String(word)) ? String(word) : "degraded";
  const spec = COMPLETENESS[key];
  const label = t(`reports.completeness.${key}`);
  const today = provisional
    ? `<span class="pill">${t("reports.soFarToday")}</span><span class="sr-only">${t("body.w11b.reports-detail.1")}</span>`
    : "";
  return `${statusBadge({ tone: spec.tone, label })}${today}`;
}

/**
 * The day-by-day table: one row per phone, one column per date, every cell carrying the
 * duration *and* how much to trust it.
 *
 * The drill-down under each phone names the apps behind the days. It is a `<details>` and
 * not a tooltip because it is the evidence for the number above it, and evidence that only
 * a mouse can reach is not evidence for everyone.
 *
 * @param {{family: any, devices: any[], summaries: Map<string, any>, dates: string[]}} opts
 */
export function summariesTable({ family, devices, summaries, dates }) {
  const rows = devices
    .map((device) => {
      const byDate = new Map(
        ((summaries.get(device.id)?.days) ?? []).map((/** @type {any} */ day) => [String(day.local_date), day]),
      );
      const cells = dates
        .map((date) => {
          const day = byDate.get(date);
          const label = escapeHtml(date);
          if (!day) {
            // No row at all: the phone had not been paired, or the rollup has not reached
            // this day yet. An em dash says "nothing here" without claiming zero.
            return `<td data-label="${label}"><span class="meta">—</span></td>`;
          }
          const seconds = Number(day.total_foreground_seconds ?? 0);
          // A degraded day has no number to show: printing "0m" beside "no report" is the
          // one combination this page exists to avoid.
          const figure =
            day.completeness === "degraded"
              ? ""
              : `<span class="summary-minutes">${escapeHtml(duration(seconds))}</span> `;
          // The anchor an alert's evidence reference points at: this day, on this phone.
          const anchor = `summary-${escapeHtml(device.id)}-${label}`;
          return `<td id="${anchor}" data-label="${label}">${figure}${summaryBadge(day.completeness, Boolean(day.provisional))}</td>`;
        })
        .join("");

      const reported = ((summaries.get(device.id)?.days) ?? []).filter(
        (/** @type {any} */ day) => Array.isArray(day.top_apps) && day.top_apps.length > 0,
      );
      const drill = reported.length
        ? `<details class="drill">
  <summary>${t("body.w11b.reports-detail.2")}</summary>
  <ul class="drill-list">${reported
    .map(
      (/** @type {any} */ day) =>
        `<li><strong>${escapeHtml(String(day.local_date))}</strong> — ${day.top_apps
          .map((/** @type {any} */ app) => `${escapeHtml(String(app.package))} ${escapeHtml(duration(Number(app.seconds ?? 0)))}`)
          .join(", ")}</li>`,
    )
    .join("")}</ul>
</details>`
        : "";

      return `<tr>
  <td data-label="${escapeHtml(t("reports.colDevice"))}">${escapeHtml(device.nickname)}${drill}</td>${cells}</tr>`;
    })
    .join("");

  return `<section class="card" aria-labelledby="summaries-heading">
  <h2 id="summaries-heading">${t("reports.dayByDayHeading")}</h2>
  <p class="lede">${t("body.w11b.reports-detail.3")}</p>
  <table class="table-cards">
    <thead><tr><th scope="col">${t("reports.colDevice")}</th>${dates
      .map((date) => `<th scope="col">${escapeHtml(date.slice(5))}</th>`)
      .join("")}</tr></thead>
    <tbody>${rows || `<tr><td colspan="${dates.length + 1}" class="meta">${t("reports.noDevicesYet")}</td></tr>`}</tbody>
  </table>
  <p class="meta">${t("reports.hourlyNote", { link: `<a href="/f/${escapeHtml(family.id)}/reports?days=90">${t("body.w11b.reports-detail.5")}</a>` })}</p>
</section>`;
}

// ---------------------------------------------------------------------------
// Alerts
// ---------------------------------------------------------------------------

/**
 * What each alert kind is, in one sentence a parent can act on.
 *
 * A closed list, like the database's own: a kind nobody wrote a sentence for is said as
 * "an alert this page does not know yet" rather than by printing its identifier at a
 * parent as though it were an explanation.
 */
export const ALERT_SENTENCES = Object.freeze({
  DEVICE_SILENT: "This phone stopped checking in",
  DEVICE_REVOKED: "This phone was removed from the family",
  GUARD_DISABLED_BURST: "The time-limit switch was turned off more than once",
  USAGE_SPIKE: "A day far above this phone's usual",
});

/** @type {Record<string, "bad" | "warn" | "neutral">} */
const SEVERITY_TONE = { critical: "bad", warning: "warn", info: "neutral" };

/** A finite number, or `null` — evidence is jsonb and a missing key must not become NaN. */
function num(value) {
  const n = Number(value);
  return Number.isFinite(n) ? n : null;
}

/**
 * The sentence under an alert's headline: the numbers it was computed from.
 *
 * Every branch is a comparison, not a score. "Nine hours against one hour a day" is
 * something a parent can check; "risk 73" is not.
 *
 * @param {any} alert
 */
export function alertDetail(alert) {
  const evidence = alert?.evidence ?? {};
  switch (alert?.kind) {
    case "DEVICE_SILENT": {
      const silent = num(evidence.silent_seconds);
      const threshold = num(evidence.threshold_seconds);
      const parts = [];
      if (silent !== null) parts.push(`Quiet for ${duration(silent)}`);
      if (threshold !== null) parts.push(`the alert starts at ${duration(threshold)}`);
      if (evidence.last_seen_at) parts.push(`last heard ${relativeTime(evidence.last_seen_at)}`);
      return parts.length ? `${parts.join("; ")}.` : "The phone has not checked in.";
    }
    case "DEVICE_REVOKED": {
      const when = evidence.revoked_at ? relativeTime(evidence.revoked_at) : null;
      const name = evidence.nickname ? ` ${String(evidence.nickname)}` : "";
      if (when) return `The phone${name} was removed ${when}; it no longer reports, and its row is kept for the diary.`;
      return `The phone${name} was removed from the family; it no longer reports, and its row is kept for the diary.`;
    }
    case "GUARD_DISABLED_BURST": {
      const count = num(evidence.event_count);
      const threshold = num(evidence.threshold);
      const parts = [];
      if (count !== null) parts.push(`Switched off ${count} times in 24 hours`);
      if (threshold !== null) parts.push(`the alert starts at ${threshold}`);
      if (evidence.first_at && evidence.last_at) {
        parts.push(`first ${relativeTime(evidence.first_at)}, last ${relativeTime(evidence.last_at)}`);
      }
      return parts.length ? `${parts.join("; ")}.` : "The switch was turned off more than once.";
    }
    case "USAGE_SPIKE": {
      const day = num(evidence.day_seconds);
      const baseline = num(evidence.baseline_seconds);
      const compared = num(evidence.days_compared);
      const on = String(evidence.local_date ?? "");
      const parts = [];
      if (day !== null && baseline !== null) {
        parts.push(`${duration(day)} on ${on}, against ${duration(baseline)} a day`);
      }
      if (compared !== null) parts.push(`over the ${compared} days before it`);
      return parts.length ? `${parts.join(" ")}.` : "A day was far above the run of days before it.";
    }
    default:
      return "This alert's kind is not one this page knows how to explain. Its evidence is listed below.";
  }
}

/**
 * Where one evidence reference leads.
 *
 * Only two kinds of row exist behind an alert today, and each has a page that shows it:
 * a diary entry on the phone's page, and the summarized day on this page. Anything else
 * is named by type and not linked, because a link to a page that does not show the row
 * would be worse than no link.
 *
 * @param {{familyId: string, deviceId: string, ref: any}} opts
 */
export function evidenceHref({ familyId, deviceId, ref }) {
  const type = String(ref?.type ?? "");
  if (type === "daily_summary" && ref?.local_date) {
    return `/f/${escapeHtml(familyId)}/reports?days=30#summary-${escapeHtml(deviceId)}-${escapeHtml(String(ref.local_date))}`;
  }
  if (type === "device_event") {
    return `/f/${escapeHtml(familyId)}/devices/${escapeHtml(deviceId)}/diary`;
  }
  return "";
}

/**
 * The evidence list: one line per row the alert was computed from.
 *
 * `evidence_refs` is capped at twenty by the database, so there is no truncation rule
 * here — the list is short because the row is short, not because this renderer hid
 * anything.
 *
 * @param {{familyId: string, deviceId: string, refs: any[]}} opts
 */
export function evidenceList({ familyId, deviceId, refs }) {
  const items = (Array.isArray(refs) ? refs : []).map((ref) => {
    const type = String(ref?.type ?? "");
    const href = evidenceHref({ familyId, deviceId, ref });
    const words =
      type === "daily_summary"
        ? t("reports.evidence.dailySummary", { date: escapeHtml(String(ref?.local_date ?? t("reports.unknown"))) })
        : type === "device_event"
          ? ref?.observed_at
            ? t("reports.evidence.diaryEntryFrom", { when: escapeHtml(relativeTime(ref.observed_at)) })
            : t("reports.evidence.diaryEntry")
          : t("reports.evidence.unopenable", { type: escapeHtml(type || t("reports.evidence.recordFallback")) });
    return `<li>${href ? `<a href="${href}">${words}</a>` : `<span class="meta">${words}</span>`}</li>`;
  });
  if (items.length === 0) return "";
  return `<ul class="evidence" aria-label="${escapeHtml(t("reports.evidence.ariaLabel"))}">${items.join("")}</ul>`;
}

/**
 * The alert queue.
 *
 * Acknowledging is a POST with the page's own token, and it only records that a parent
 * has seen the alert — it changes nothing on the phone. The button says so, because a
 * parent who thinks "acknowledge" means "fix" would stop looking.
 *
 * @param {{family: any, devices: any[], alerts: any[], csrf: string}} opts
 */
export function alertsSection({ family, devices, alerts, csrf }) {
  const name = new Map(devices.map((d) => [d.id, d.nickname]));
  const items = alerts.map((alert) => {
    const tone = SEVERITY_TONE[alert.severity] ?? "neutral";
    const deviceId = String(alert.device_id ?? "");
    const whose = name.get(deviceId) ?? t("reports.alerts.leftFamilyPhone");
    const acknowledged = alert.state === "acknowledged"
      ? `<p class="meta">${t("reports.alerts.acknowledgedLine", {
          badge: statusBadge({ tone: "neutral", label: t("reports.alerts.acknowledgedBadge") }),
          when: alert.acknowledged_at ? escapeHtml(relativeTime(alert.acknowledged_at)) : t("reports.alerts.already"),
        })}</p>`
      : `<form method="post" action="/f/${escapeHtml(family.id)}/alerts/${escapeHtml(String(alert.id))}/ack">
      <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
      <button type="submit" class="secondary">${t("reports.alerts.acknowledgeButton")}</button>
      <span class="meta">${t("body.w11b.reports-detail.7")}</span>
    </form>`;

    const alertHeadline = Object.hasOwn(ALERT_SENTENCES, String(alert.kind))
      ? t(`reports.alert.${String(alert.kind)}`)
      : t("reports.alerts.unknownKind");
    return `<li class="alert-row">
  <p class="alert-head">${statusBadge({ tone, label: alert.severity })} <strong>${escapeHtml(alertHeadline)}</strong></p>
  <p class="meta">${t("reports.alerts.raisedMeta", {
    whose: escapeHtml(whose),
    time: `<time datetime="${escapeHtml(isoDateTime(alert.created_at))}">${escapeHtml(relativeTime(alert.created_at))}</time>`,
  })}</p>
  <p>${escapeHtml(alertDetail(alert))}</p>
  ${evidenceList({ familyId: family.id, deviceId, refs: alert.evidence_refs })}
  ${acknowledged}
</li>`;
  });

  return `<section class="card alerts" aria-labelledby="alerts-heading">
  <h2 id="alerts-heading">${t("reports.alerts.heading")}</h2>
  ${
    items.length
      ? `<p class="lede">${t("reports.alerts.lede")}</p>
  <ul class="alert-list">${items.join("")}</ul>`
      : `<p class="lede">${t("reports.alerts.empty")}</p>`
  }
</section>`;
}

/**
 * What closed while the parent was away.
 *
 * Separated from the queue and collapsed: an alert that resolved itself is history, and
 * putting it beside the ones that still need an answer would make the queue look longer
 * than it is.
 *
 * @param {{devices: any[], alerts: any[]}} opts
 */
export function closedAlertsSection({ devices, alerts }) {
  if (!alerts.length) return "";
  const name = new Map(devices.map((d) => [d.id, d.nickname]));
  return `<details class="drill">
  <summary>${t("reports.closedAlerts.summary", { count: String(alerts.length) })}</summary>
  <ul class="drill-list">${alerts
    .map((alert) => {
      const device = escapeHtml(name.get(String(alert.device_id ?? "")) ?? t("reports.closedAlerts.aPhone"));
      const kind = escapeHtml(
        Object.hasOwn(ALERT_SENTENCES, String(alert.kind))
          ? t(`reports.alert.${String(alert.kind)}`)
          : t("reports.closedAlerts.anAlert"),
      );
      return `<li>${
        alert.resolved_at
          ? t("reports.closedAlerts.itemWithTime", {
              device: `<strong>${device}</strong>`,
              kind,
              when: escapeHtml(relativeTime(alert.resolved_at)),
            })
          : t("reports.closedAlerts.item", { device: `<strong>${device}</strong>`, kind })
      }</li>`;
    })
    .join("")}</ul>
</details>`;
}

// ---------------------------------------------------------------------------
// Context
// ---------------------------------------------------------------------------

/** How each context field is said when it has a value. */
const CONTEXT_WORDS = Object.freeze({
  battery_pct: (/** @type {any} */ v) => `${v}% battery`,
  is_charging: (/** @type {any} */ v) => (v === true ? "charging" : "on battery"),
  battery_saver: (/** @type {any} */ v) => (v === true ? "battery saver on" : ""),
  network_type: (/** @type {any} */ v) =>
    ({ wifi: "on Wi-Fi", cellular: "on mobile data", ethernet: "on ethernet", none: "with no network", vpn: "on a VPN", other: "on an unidentified network" })[
      String(v)
    ] ?? "",
  dnd_mode: (/** @type {any} */ v) =>
    String(v) === "off" ? "Do Not Disturb off" : `Do Not Disturb set to ${String(v).replace(/_/g, " ")}`,
  screen_rotation: (/** @type {any} */ v) => `held ${String(v).replace(/_/g, " ")}`,
  theme_mode: (/** @type {any} */ v) => `${String(v)} theme`,
  fold_state: (/** @type {any} */ v) => `folded: ${String(v).replace(/_/g, " ")}`,
  sensors: () => "",
});

/** The human name of a field, for a gap. */
const CONTEXT_LABELS = Object.freeze({
  battery_pct: "battery",
  is_charging: "power",
  battery_saver: "battery saver",
  network_type: "network",
  dnd_mode: "Do Not Disturb",
  screen_rotation: "rotation",
  theme_mode: "theme",
  fold_state: "fold",
  sensors: "sensors",
});

/**
 * One phone's context, in one sentence.
 *
 * A field with no reading is not omitted. "battery not available" and "network not
 * permitted" are the two facts that explain a page full of gaps, and silently dropping
 * them would leave a parent guessing why nothing is there.
 *
 * @param {any} snapshot
 */
export function contextSentence(snapshot) {
  if (!snapshot?.available) return "";
  const fields = snapshot.fields ?? {};
  const words = [];
  for (const [key, entry] of Object.entries(fields)) {
    const state = String((/** @type {any} */ entry)?.state ?? "");
    const label = CONTEXT_LABELS[key] ?? key;
    if (state === "ok") {
      const say = CONTEXT_WORDS[key];
      const value = (/** @type {any} */ entry).value;
      const phrase = say ? say(value) : "";
      if (phrase) words.push(phrase);
    } else if (state === "permission_denied") {
      words.push(`${label} not permitted`);
    } else {
      words.push(`${label} not available`);
    }
  }
  return words.join(", ");
}

/**
 * The context line for each phone.
 *
 * @param {{devices: any[], contexts: Map<string, any>}} opts
 */
export function contextSection({ devices, contexts }) {
  const items = devices.map((device) => {
    const snapshot = contexts.get(device.id);
    if (!snapshot?.available) {
      return `<li>${t("reports.context.noSnapshot", { device: `<strong>${escapeHtml(device.nickname)}</strong>` })}</li>`;
    }
    const sentence = contextSentence(snapshot);
    const when = snapshot.captured_at
      ? `<time datetime="${escapeHtml(isoDateTime(snapshot.captured_at))}">${escapeHtml(relativeTime(snapshot.captured_at))}</time>`
      : t("reports.context.recently");
    return `<li><strong>${escapeHtml(device.nickname)}</strong> — ${escapeHtml(sentence || t("reports.context.nothingReadable"))} <span class="meta">(${when})</span></li>`;
  });

  return `<section class="card" aria-labelledby="context-heading">
  <h2 id="context-heading">${t("body.w11b.reports-detail.9")}</h2>
  <p class="lede">${t("body.w11b.reports-detail.10")}</p>
  <ul class="drill-list">${items.join("") || `<li class="meta">${t("reports.noDevicesYet")}</li>`}</ul>
</section>`;
}
