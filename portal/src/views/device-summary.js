// @ts-check
// The live device summary and the fragment that replaces it every 15 seconds.

import { t } from "../i18n/index.js";
import {
  absoluteTime,
  deviceTimezone,
  duration,
  escapeHtml,
  relativeTime,
  timeUntil,
} from "../lib/format.js";
import { guardStanding, pillBadge, policyLabel } from "./badges.js";
import { deviceAdminFact } from "./device-admin.js";
import { dayLabel, humanPackage } from "./primitives.js";

/**
 * Three background sync windows. Long enough that one dropped sync is not an alarm, short
 * enough that a phone which vanished after school is visible before bedtime.
 */
export const SILENT_AFTER_SECONDS = 3 * 15 * 60;

/**
 * Form field names and row anchors both derive from a package name. One definition, so a
 * link from the family card can always find the row it points at.
 */
export const fieldKey = (pkg) => String(pkg).replace(/[^A-Za-z0-9]/g, "_");

/** @param {any} command @param {number} now */
export function unenrollCommandStatus(command, now = Date.now()) {
  const state = String(command?.state ?? "");
  const expiresAt = Date.parse(command?.expires_at ?? "");
  if ((state === "queued" || state === "delivered") && Number.isFinite(expiresAt) && expiresAt <= now) {
    return {
      label: t("deviceSummary.unenroll.expired.label"),
      tone: "bad",
      detail: t("deviceSummary.unenroll.expired.detail"),
      retry: true,
    };
  }
  if (state === "queued") {
    return {
      label: t("deviceSummary.unenroll.queued.label"),
      tone: "warn",
      detail: t("deviceSummary.unenroll.queued.detail", { time: timeUntil(command.expires_at) }),
      retry: false,
    };
  }
  if (state === "delivered") {
    return {
      label: t("deviceSummary.unenroll.delivered.label"),
      tone: "warn",
      detail: t("deviceSummary.unenroll.delivered.detail"),
      retry: false,
    };
  }
  if (state === "applied") {
    return {
      label: t("deviceSummary.unenroll.applied.label"),
      tone: "active",
      detail: t("deviceSummary.unenroll.applied.detail"),
      retry: false,
    };
  }
  if (state === "rejected") {
    return {
      label: t("deviceSummary.unenroll.rejected.label"),
      tone: "bad",
      detail: t("deviceSummary.unenroll.rejected.detail"),
      retry: true,
    };
  }
  return {
    label: t("deviceSummary.unenroll.review.label"),
    tone: "warn",
    detail: t("deviceSummary.unenroll.review.detail"),
    retry: false,
  };
}

/**
 * What kind of device this is, in a parent's words — or null when the phone has not said.
 *
 * The silence this answers is a specific frustration: a tablet with no SIM shows no call or
 * SMS rows, and without this fact that silence is indistinguishable from a permission
 * somebody switched off. The same goes the other way: a shared tablet runs one user's policy,
 * and a parent reading a page that says "this phone" needs to know when the thing on the
 * table is not one person's.
 *
 * Only the reported vocabulary is rendered. An unrecognised word from a newer client is
 * treated as no report, because a parent reading "phablet" learns less than a parent
 * reading nothing.
 *
 * @param {any} device
 * @returns {{label: string, detail: string} | null}
 */
export function formFactorFact(device) {
  const info = device?.info ?? {};
  const form = String(info.form_factor ?? "").trim();
  /** @type {Record<string, string>} */
  const formLabelKeys = {
    phone: "deviceSummary.formFactor.phone",
    tablet: "deviceSummary.formFactor.tablet",
    desktop: "deviceSummary.formFactor.desktop",
  };
  const labelKey = formLabelKeys[form];
  if (!labelKey) return null;
  const label = t(labelKey);

  const telephony = String(info.telephony_capabilities ?? "").trim();
  const multiUser = String(info.multi_user_posture ?? "").trim();

  const sentences = [];
  if (form === "tablet" && telephony === "none") {
    sentences.push(t("deviceSummary.formFactor.tabletNoSim"));
  } else if (telephony === "voice_sms" || telephony === "voice_sms_data") {
    sentences.push(t("deviceSummary.formFactor.telephony"));
  } else if (form === "tablet") {
    sentences.push(t("deviceSummary.formFactor.tabletTwoColumns"));
  }

  if (multiUser === "primary_of_many") {
    sentences.push(t("deviceSummary.formFactor.primaryOfMany"));
  } else if (multiUser === "secondary_user") {
    sentences.push(t("deviceSummary.formFactor.secondaryUser"));
  } else if (multiUser === "managed_profile") {
    sentences.push(t("deviceSummary.formFactor.managedProfile"));
  }

  return { label, detail: sentences.join(" ") };
}

/**
 * The three facts a parent checks on arriving, as a description list.
 *
 * Each of these used to live somewhere else. Last check-in was one clause in a lede
 * made of the model, the policy pill and the clock; the phone's own time zone was
 * inside the collapsed "Phone details" drawer, though it decides which calendar day
 * every figure on the page is filed under; and whether a limit can actually hold was
 * five sections further down, under the pause controls.
 *
 * A `<dl>` with a `<div>` per fact is the shape for this: the label is a label, not a
 * bold paragraph (a screen reader reads "Last check-in, 2 minutes ago"), and the CSS
 * can lay the facts out as cards without faking a table.
 *
 * The time zone is only claimed when the phone reported one. `deviceTimezone()` falls
 * back to UTC so the day arithmetic has a zone to use, but printing "UTC" where the
 * phone said nothing would be the page inventing a fact.
 *
 * @param {any} device
 * @param {any} family
 * @param {boolean} [demo]
 * @param {any[]} [capabilities] the phone's reported capabilities, including any device_admin row
 */
export function deviceSummaryFacts(device, family, demo = false, capabilities = []) {
  const zone = deviceTimezone(device);
  const zoneReported = typeof device.timezone === "string" && device.timezone.trim() !== "";
  const lastSeen = device.last_seen_at
    ? `<time datetime="${escapeHtml(device.last_seen_at)}">${escapeHtml(relativeTime(device.last_seen_at))}</time><br>
   <span class="meta">${escapeHtml(absoluteTime(device.last_seen_at, zone))}</span>`
    : t("deviceSummary.notCheckedInYet");
  const adminFact = deviceAdminFact(capabilities);
  // Omitted entirely when the phone has not reported a form factor: an older client, a
  // phone that has never synced, and the demo page all render the facts they always did
  // rather than a row saying nothing. The device-admin fact follows the same rule — the
  // phone either reported it or the page says nothing about it.
  const kind = formFactorFact(device);
  const kindFact = kind
    ? `<div>
    <dt>${t("deviceSummary.whatItRunsOn")}</dt>
    <dd>${escapeHtml(kind.label)}<br>
   <span class="meta">${escapeHtml(kind.detail)}</span></dd>
  </div>`
    : "";

  return `<dl class="facts">
  <div>
    <dt>${t("deviceSummary.lastCheckIn")}</dt>
    <dd>${lastSeen}</dd>
  </div>
  <div>
    <dt>${t("deviceSummary.itsOwnTimeZone")}</dt>
    <dd>${zoneReported
      ? `${escapeHtml(zone)}<br>
   <span class="meta">${t("deviceSummary.zoneReportedHint")}</span>`
      : `${t("deviceSummary.zoneNotReported")}<br>
   <span class="meta">${t("deviceSummary.zoneNotReportedHint")}</span>`}</dd>
  </div>
  <div>
    <dt>${t("deviceSummary.willLimitHold")}</dt>
    <dd>${guardStanding(device, family, demo)}</dd>
  </div>
  ${adminFact}
  ${kindFact}
</dl>`;
}

/**
 * The summary block the live refresh replaces, rendered once for both callers.
 *
 * `data-refresh-target` means the 15-second fragment swaps this element wholesale, so
 * the page and the fragment have to agree on what is in it. They did not: the page's
 * summary carried the enforcement and collection warnings and the fragment's did not,
 * so a page left open quietly lost them on the first refresh. The facts and the wrapper
 * are now one function and the caller supplies only what it owns (the usage table, or
 * the empty/unavailable sentences for it).
 *
 * @param {{device: any, family: any, refreshUrl?: string, body?: string, demo?: boolean, capabilities?: any[]}} opts
 */
export function deviceSummarySection({ device, family, refreshUrl = "", body = "", demo = false, capabilities = [] }) {
  const [label, tone] = policyLabel[device.policy_state] ?? [t("deviceSummary.policyUnknown"), ""];
  const refresh = refreshUrl ? ` data-refresh-url="${escapeHtml(refreshUrl)}"` : "";
  return `<section id="device-live-summary" data-refresh-target="device-live-summary" aria-label="${escapeHtml(t("deviceSummary.atAGlanceAria"))}"${refresh}>
<p class="lede">${escapeHtml(device.model ?? t("deviceSummary.androidDevice"))} · ${pillBadge(label, tone)}</p>
${deviceSummaryFacts(device, family, demo, capabilities)}
${body}
</section>`;
}

/** @param {{device: any, family: any, usageRows?: any[], usageDate?: string, usageIsToday?: boolean, usageStatus?: string, usage?: any, commands?: any[], installedApps?: any[], refreshUrl?: string, capabilities?: any[]}} options */
export function deviceLiveFragment({
  device,
  family,
  usageRows = [],
  usageDate = "",
  usageIsToday = true,
  usageStatus = usageRows.length ? "available" : "empty",
  usage = null,
  commands = [],
  installedApps = [],
  refreshUrl = "",
  capabilities = [],
}) {
  const target = (id) => ` id="${id}" data-refresh-target="${id}"`;
  const appLabels = new Map((installedApps ?? []).map((/** @type {any} */ a) => [a.package_name, a.label]));
  const prettyName = (pkg) => appLabels.get(pkg) || humanPackage(pkg);
  const rows = [...(usageRows ?? [])].sort(
    (a, b) => Number(b.foreground_seconds) - Number(a.foreground_seconds),
  );
  const hasCategory = rows.some((r) => r.category);
  const total = rows.reduce((n, r) => n + Number(r.foreground_seconds), 0);
  const colApp = escapeHtml(t("deviceSummary.colApp"));
  const colCategory = escapeHtml(t("deviceSummary.colCategory"));
  const colForeground = escapeHtml(t("deviceSummary.colForeground"));
  const colReported = escapeHtml(t("deviceSummary.colReported"));
  const usageTable = rows.length
    ? `<table class="table-cards">
  <thead><tr><th scope="col">${colApp}</th>${hasCategory ? `<th scope="col">${colCategory}</th>` : ""}<th scope="col">${colForeground}</th><th scope="col">${colReported}</th></tr></thead>
  <tbody>${rows
    .map(
      (r) => `<tr><td data-label="${colApp}">${escapeHtml(prettyName(r.package_name))}<br><span class="meta">${escapeHtml(r.package_name)}</span></td>${hasCategory ? `<td data-label="${colCategory}" class="meta">${escapeHtml(r.category ?? "—")}</td>` : ""}
      <td data-label="${colForeground}">${escapeHtml(duration(r.foreground_seconds))}</td><td data-label="${colReported}" class="meta">${escapeHtml(r.completeness ?? "—")}</td></tr>`,
    )
    .join("")}</tbody>
</table>
<p class="meta">${usageIsToday ? t("deviceSummary.totalToday", { duration: escapeHtml(duration(total)) }) : t("deviceSummary.totalOnDay", { duration: escapeHtml(duration(total)), day: escapeHtml(dayLabel(usageDate)) })}</p>`
    : "";

  let usageState;
  if (usageStatus === "unavailable") {
    usageState = `<div class="notice bad" role="alert"><strong>${t("body.w11b.device-summary.1")}</strong>${t("body.w11b.device-summary.2")}</div>`;
  } else if (usageStatus === "failed") {
    usageState = `<div class="notice bad" role="alert"><strong>${t("body.w11b.device-summary.3")}</strong>${t("body.w11b.device-summary.4")}</div>`;
  } else if (usageStatus === "empty") {
    usageState = `<p class="meta">${t("body.w11b.device-summary.5")}</p>`;
  } else {
    usageState = `${!usageIsToday ? `<p class="meta">${t("deviceSummary.notReportedSince", { day: escapeHtml(dayLabel(usageDate)) })}</p>` : ""}${usageTable}`;
  }

  const usageHeading = usage?.basis === "since_pairing" ? t("deviceSummary.sinceSetup") : t("deviceSummary.today");
  const usageBasis = usage?.basis === "since_pairing"
    ? `<p class="meta">${usage?.paired_at ? t("deviceSummary.sincePairingWithAge", { age: escapeHtml(duration(Math.max(0, (Date.now() - Date.parse(usage.paired_at)) / 1000))) }) : t("deviceSummary.sincePairing")}</p>`
    : "";

  const colCommand = escapeHtml(t("deviceSummary.colCommand"));
  const colStatus = escapeHtml(t("deviceSummary.colStatus"));
  const colIssued = escapeHtml(t("deviceSummary.colIssued"));
  const colResult = escapeHtml(t("deviceSummary.colResult"));
  const commandRows = (commands ?? []).length
    ? `<table class="table-cards">
  <thead><tr><th scope="col">${colCommand}</th><th scope="col">${colStatus}</th><th scope="col">${colIssued}</th><th scope="col">${colResult}</th></tr></thead>
  <tbody>${commands
    .map((command) => {
      const offboarding = command.kind === "unenroll_device_owner" || command.kind === "UNENROLL_DEVICE_OWNER";
      const status = offboarding ? unenrollCommandStatus(command) : {
        label: command.state,
        tone: command.state === "applied" ? "active" : "",
        detail: command.applied_at ? t("deviceSummary.commandAppliedAt", { time: relativeTime(command.applied_at) }) : t("deviceSummary.commandPending"),
        retry: false,
      };
      return `<tr><td data-label="${colCommand}">${escapeHtml(offboarding ? t("deviceSummary.stopManaging") : command.kind)}</td>
      <td data-label="${colStatus}">${pillBadge(status.label, status.tone)}<br><span class="meta">${escapeHtml(status.detail)}</span></td>
      <td data-label="${colIssued}" class="meta">${escapeHtml(relativeTime(command.issued_at))}</td>
      <td data-label="${colResult}" class="meta">${offboarding && status.retry ? t("deviceSummary.commandRetry") : escapeHtml(command.applied_at ? t("deviceSummary.commandAppliedResult", { time: relativeTime(command.applied_at) }) : "—")}</td></tr>`;
    })
    .join("")}</tbody>
</table>`
    : `<p class="meta">${t("body.w11b.device-summary.6")}</p>`;

  return `${deviceSummarySection({
    device,
    family,
    refreshUrl,
    capabilities,
    body: `<h2>${usageHeading}</h2>
  ${usageBasis}
  ${usageState}`,
  })}
<section${target("device-live-commands")}>
  <h2>${t("deviceSummary.recentCommands")}</h2>
  ${commandRows}
</section>`;
}
