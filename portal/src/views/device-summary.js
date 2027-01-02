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
      label: "Request expired",
      tone: "bad",
      detail: "The phone did not check in before the one-use authorization expired. Submit a new request while the phone is online.",
      retry: true,
    };
  }
  if (state === "queued") {
    return {
      label: "Waiting for this phone to check in",
      tone: "warn",
      detail: `Management is still active. The phone must connect before this authorization expires ${timeUntil(command.expires_at)}.`,
      retry: false,
    };
  }
  if (state === "delivered") {
    return {
      label: "Request received by the phone",
      tone: "warn",
      detail: "Management is still active. The phone is restoring its recorded settings and will report whether removal was safe.",
      retry: false,
    };
  }
  if (state === "applied") {
    return {
      label: "Management removed",
      tone: "active",
      detail: "The phone reported that its recorded settings were restored before Device Owner management was removed.",
      retry: false,
    };
  }
  if (state === "rejected") {
    return {
      label: "Management kept in place",
      tone: "bad",
      detail: "The phone could not verify a safe restoration, so it stayed managed. Review the phone and submit a new request.",
      retry: true,
    };
  }
  return {
    label: "Offboarding needs review",
    tone: "warn",
    detail: "The phone has not confirmed a safe change to management. Wait for its next check-in or submit a new request.",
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
  const formLabels = { phone: "Phone", tablet: "Tablet", desktop: "Desktop" };
  const label = formLabels[form];
  if (!label) return null;

  const telephony = String(info.telephony_capabilities ?? "").trim();
  const multiUser = String(info.multi_user_posture ?? "").trim();

  const sentences = [];
  if (form === "tablet" && telephony === "none") {
    sentences.push(
      "It has no SIM, so there are no calls or texts to record — that gap is the hardware, not a setting.",
    );
  } else if (telephony === "voice_sms" || telephony === "voice_sms_data") {
    sentences.push("It can place calls and send texts, so those rows can appear.");
  } else if (form === "tablet") {
    sentences.push("It is a tablet; its size is why the pages here are laid out in two columns.");
  }

  if (multiUser === "primary_of_many") {
    sentences.push(
      "More than one person can sign in on this device. Limits apply to the profile Phone Diary runs in, not to the others.",
    );
  } else if (multiUser === "secondary_user") {
    sentences.push(
      "Phone Diary is running in a secondary profile, so limits do not follow the device's main user.",
    );
  } else if (multiUser === "managed_profile") {
    sentences.push("Phone Diary is running in a work profile, and limits stay inside it.");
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
    : `Not yet — this phone has not checked in since it was paired.`;
  const adminFact = deviceAdminFact(capabilities);
  // Omitted entirely when the phone has not reported a form factor: an older client, a
  // phone that has never synced, and the demo page all render the facts they always did
  // rather than a row saying nothing. The device-admin fact follows the same rule — the
  // phone either reported it or the page says nothing about it.
  const kind = formFactorFact(device);
  const kindFact = kind
    ? `<div>
    <dt>What it runs on</dt>
    <dd>${escapeHtml(kind.label)}<br>
   <span class="meta">${escapeHtml(kind.detail)}</span></dd>
  </div>`
    : "";

  return `<dl class="facts">
  <div>
    <dt>Last check-in</dt>
    <dd>${lastSeen}</dd>
  </div>
  <div>
    <dt>Its own time zone</dt>
    <dd>${zoneReported
      ? `${escapeHtml(zone)}<br>
   <span class="meta">The day below is this phone's own, not the server's.</span>`
      : `Not reported yet<br>
   <span class="meta">Until the phone says, days are counted in UTC and can be a day out.</span>`}</dd>
  </div>
  <div>
    <dt>Will a limit hold?</dt>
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
  const [label, tone] = policyLabel[device.policy_state] ?? ["unknown", ""];
  const refresh = refreshUrl ? ` data-refresh-url="${escapeHtml(refreshUrl)}"` : "";
  return `<section id="device-live-summary" data-refresh-target="device-live-summary" aria-label="This phone at a glance"${refresh}>
<p class="lede">${escapeHtml(device.model ?? "Android device")} · ${pillBadge(label, tone)}</p>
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
  const usageTable = rows.length
    ? `<table class="table-cards">
  <thead><tr><th scope="col">App</th>${hasCategory ? "<th scope=\"col\">Category</th>" : ""}<th scope="col">Foreground</th><th scope="col">Reported</th></tr></thead>
  <tbody>${rows
    .map(
      (r) => `<tr><td data-label="App">${escapeHtml(prettyName(r.package_name))}<br><span class="meta">${escapeHtml(r.package_name)}</span></td>${hasCategory ? `<td data-label="Category" class="meta">${escapeHtml(r.category ?? "—")}</td>` : ""}
      <td data-label="Foreground">${escapeHtml(duration(r.foreground_seconds))}</td><td data-label="Reported" class="meta">${escapeHtml(r.completeness ?? "—")}</td></tr>`,
    )
    .join("")}</tbody>
</table>
<p class="meta">Total ${escapeHtml(duration(total))} ${usageIsToday ? "today" : `on ${escapeHtml(dayLabel(usageDate))}`}.</p>`
    : "";

  let usageState;
  if (usageStatus === "unavailable") {
    usageState = `<div class="notice bad" role="alert"><strong>${t("body.w11b.device-summary.1")}</strong>${t("body.w11b.device-summary.2")}</div>`;
  } else if (usageStatus === "failed") {
    usageState = `<div class="notice bad" role="alert"><strong>${t("body.w11b.device-summary.3")}</strong>${t("body.w11b.device-summary.4")}</div>`;
  } else if (usageStatus === "empty") {
    usageState = `<p class="meta">${t("body.w11b.device-summary.5")}</p>`;
  } else {
    usageState = `${!usageIsToday ? `<p class="meta">This phone has not reported since ${escapeHtml(dayLabel(usageDate))}, so these are that day's numbers.</p>` : ""}${usageTable}`;
  }

  const usageHeading = usage?.basis === "since_pairing" ? "Since this phone was set up" : "Today";
  const usageAge = usage?.paired_at ? `Set up ${escapeHtml(duration(Math.max(0, (Date.now() - Date.parse(usage.paired_at)) / 1000)))} ago. ` : "";
  const usageBasis = usage?.basis === "since_pairing"
    ? `<p class="meta">${usageAge}Android keeps these totals itself, so some of them may be use from before this app was installed.</p>`
    : "";

  const commandRows = (commands ?? []).length
    ? `<table class="table-cards">
  <thead><tr><th scope="col">Command</th><th scope="col">Status</th><th scope="col">Issued</th><th scope="col">Result</th></tr></thead>
  <tbody>${commands
    .map((command) => {
      const offboarding = command.kind === "unenroll_device_owner" || command.kind === "UNENROLL_DEVICE_OWNER";
      const status = offboarding ? unenrollCommandStatus(command) : {
        label: command.state,
        tone: command.state === "applied" ? "active" : "",
        detail: command.applied_at ? `Applied ${relativeTime(command.applied_at)}.` : "The device will report back after its next check-in.",
        retry: false,
      };
      return `<tr><td data-label="Command">${escapeHtml(offboarding ? "Stop managing this phone" : command.kind)}</td>
      <td data-label="Status">${pillBadge(status.label, status.tone)}<br><span class="meta">${escapeHtml(status.detail)}</span></td>
      <td data-label="Issued" class="meta">${escapeHtml(relativeTime(command.issued_at))}</td>
      <td data-label="Result" class="meta">${offboarding && status.retry ? "Submit a new request from Stop managing this phone." : escapeHtml(command.applied_at ? `Applied ${relativeTime(command.applied_at)}` : "—")}</td></tr>`;
    })
    .join("")}</tbody>
</table>`
    : `<p class="meta">${t("body.w11b.device-summary.6")}</p>`;

  const refreshAttr = refreshUrl ? ` data-refresh-url="${escapeHtml(refreshUrl)}"` : "";
  return `${deviceSummarySection({
    device,
    family,
    refreshUrl,
    capabilities,
    body: `<h2>${usageHeading}</h2>
  ${usageBasis}
  ${usageState}`,
  })}
<section${target("device-live-commands")}${refreshAttr}>
  <h2>Recent commands</h2>
  ${commandRows}
</section>`;
}
