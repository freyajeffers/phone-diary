// @ts-check
// The phone page.

import { t } from "../i18n/index.js";
import { duration, escapeHtml, relativeTime } from "../lib/format.js";
import { packageDisplayLabel } from "../lib/usage.js";
import { PAUSE_PRESETS } from "../lib/portal-controls.js";
import { namedByPill, pillBadge } from "./badges.js";
import { capabilityWarnings, collectionSection } from "./capabilities.js";
import { ackNotice, noticeSentence } from "./copy.js";
import { breakGlassSection } from "./breakglass.js";
import { childEntitySection, dangerZone, recoverySection, restoreSection } from "./device-danger.js";
import { sneakernetSection } from "./sneakernet.js";
import { captureSection, deviceIdentitySection, locationSection } from "./device-sections.js";
import { deviceSummarySection, unenrollCommandStatus } from "./device-summary.js";
import { demoNavigation, deviceNavigation } from "./frame.js";
import { policyBody } from "./policy-fields.js";
import { dayLabel, humanPackage } from "./primitives.js";
import { timeRequestSection } from "./time-requests.js";

/**
 * What the page says about itself with scripts, and without.
 *
 * The server used to print "Live data refresh is active while this page is visible." into
 * the document, which was false in every browser with scripts switched off: nothing on the
 * page would ever refresh, so the one sentence describing the behaviour was the one thing
 * that could not be true. The sentence now belongs to the script that makes it true. What
 * the server sends is an empty paragraph, hidden, plus a `<noscript>` that names the way
 * that still works — and `data-enhance-only` marks that paragraph as the single region a
 * script is allowed to write, so the zero-JS parity gate can compare the rest of the page
 * on equal terms.
 */
function liveRefreshNotice() {
  return `<noscript>
  <p class="meta">${t("body.w11b.pages-device.1")}</p>
</noscript>
<p id="device-refresh-status" data-refresh-status data-enhance-only class="meta" role="status" aria-live="polite" hidden></p>`;
}

/**
 * Recent commands table, shared by Controls & Safety and the demo page.
 * @param {any[]} commands
 */
function recentCommandsTable(commands) {
  return commands.length
    ? `<table class="table-cards">
  <thead><tr><th scope="col">Command</th><th scope="col">Status</th><th scope="col">Issued</th><th scope="col">Result</th></tr></thead>
  <tbody>${commands
    .map((/** @type {any} */ command) => {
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
    : `<p class="meta">${t("body.w11b.pages-device.7")}</p>`;
}

/** @param {any} opts */
export function devicePage({
  device,
  policy,
  revision,
  usageRows,
  usageDate = "",
  usageIsToday = true,
  commands = [],
  family,
  email,
  csrf,
  ack = null,
  collectionGaps = null,
  collectionGapsUnavailable = false,
  location = null,
  installedApps = [],
  capabilities = [],
  required = [],
  usage = null,
  flash = "",
  notice = "",
  error = "",
  readOnly = false,
  demo = false,
  liveRefreshUrl = "",
  otherDevices = [],
}) {
  // A revoked row remains readable for diary continuity, but it must render as a
  // historical record rather than a live phone with controls that can still target it.
  const revoked = String(device.enrollment_state ?? "") === "revoked";
  const viewReadOnly = readOnly || revoked;

  // What the parent asked to collect, so a silence can say which kind of silence it is.
  const locationRequired = required.includes("location") || required.includes("location_precise");

  // Limits are enforced by the accessibility service, and that dependency had no
  // sentence of its own: the collection warning only mentions a11y when a *capture*
  // category needs it, so a family that set app limits and no collection saw "policy
  // active", set a one-minute budget, and watched the browser open normally. The
  // device said accessibility=denied the whole time; nothing read it in this context.
  const limitedApps = (policyBody(revision)?.rules?.apps ?? []).filter(
    (a) => Number(a?.daily_budget_seconds) > 0,
  ).length;
  const enforcementWarning =
    limitedApps > 0 &&
    capabilities.some((/** @type {any} */ c) => c.capability === "accessibility" && c.state !== "granted")
      ? `<div class="notice bad" role="alert">
  <p><strong>${t("body.w11b.pages-device.2")}</strong></p>
  <p>The accessibility service is switched off on this phone, so nothing stops a limited
  app from opening. Turn it on in Settings → Accessibility → Phone Diary time limits.
  ${limitedApps === 1 ? "One app is" : `${limitedApps} apps are`} waiting on it.</p>
  <p class="meta">${t("body.w11b.pages-device.3")}<a href="/f/${family.id}/devices/${device.id}/managed">${t("body.w11b.pages-device.4")}</a>${t("body.w11b.pages-device.5")}</p>
</div>`
      : "";
  const total = usageRows.reduce((n, r) => n + Number(r.foreground_seconds), 0);

  // The same basis the family card uses. Without it the page said "Today" over
  // numbers seeded from a phone paired minutes ago — the exact complaint the card fixed.
  const usagePairedAt = usage?.paired_at ? new Date(usage.paired_at).getTime() : null;
  const usageAgeSeconds = usagePairedAt === null ? null
    : Math.max(0, Math.floor((Date.now() - usagePairedAt) / 1000));
  const usageAge = usageAgeSeconds === null ? ""
    : `Set up ${escapeHtml(duration(usageAgeSeconds))} ago. `;

  const hasCategory = usageRows.some((r) => r.category);
  const appLabels = new Map((installedApps ?? []).map((/** @type {any} */ a) => [
    a.package ?? a.package_name,
    packageDisplayLabel(a.package ?? a.package_name, a.label),
  ]));
  const prettyName = (pkg) => appLabels.get(pkg) || humanPackage(pkg);

  const usageTable = usageRows.length
    ? `<table class="table-cards">
  <thead><tr><th scope="col">App</th>${hasCategory ? "<th scope=\"col\">Category</th>" : ""}<th scope="col">Foreground</th><th scope="col">Reported</th></tr></thead>
  <tbody>${usageRows
    .sort((a, b) => Number(b.foreground_seconds) - Number(a.foreground_seconds))
    .map(
      (/** @type {any} */ r) => `<tr><td data-label="App">${escapeHtml(prettyName(r.package_name))}<br><span class="meta">${escapeHtml(r.package_name)}</span></td>${hasCategory ? `<td data-label="Category" class="meta">${escapeHtml(r.category ?? "—")}</td>` : ""}
      <td data-label="Foreground">${escapeHtml(duration(r.foreground_seconds))}</td><td data-label="Reported" class="meta">${escapeHtml(r.completeness)}</td></tr>`,
    )
    .join("")}</tbody>
</table>
<p class="meta">Total ${escapeHtml(duration(total))} ${usageIsToday ? "today" : `on ${escapeHtml(dayLabel(usageDate))}`}.</p>`
    : `<p class="meta">${t("body.w11b.pages-device.6")}</p>`;

  // A table of yesterday's numbers under a "Today" heading is the same lie the family
  // card used to tell, one level down. Name the day whenever it is not today.
  const usageDayNotice = !usageIsToday && usageRows.length
    ? `<p class="meta">This phone has not reported since ${escapeHtml(dayLabel(usageDate))}, so these are that day's numbers.</p>`
    : "";

  // The demo is a single self-contained page with no session-guarded sub-pages, so it
  // keeps its anchor-linked Limits, Location, and Recent commands sections inline.
  const demoExtras = demo
    ? `
<h2 id="limits">Limits</h2>
<p class="meta">Revision ${policy?.current_revision ?? 0}${revision ? ` · published ${escapeHtml(relativeTime(revision.published_at))} · signed with ${escapeHtml(revision.signing_key_id)}` : ""}</p>
<p class="meta">In a real family this is where you would change the limits, read the
diary, or make this phone managed. The last seven days are below.</p>
<h2>${t("body.w11b.pages-device.8")}</h2>
<p class="meta">In a real family this is where you would pause the phone, resume it, or grant bonus time.</p>
${locationSection(location, { locationRequired })}
<section id="device-live-commands" data-refresh-target="device-live-commands">
<h2>Recent commands</h2>
${recentCommandsTable(commands)}
</section>
${dangerZone({ device, family, csrf, commands, readOnly: true, otherDevices })}`
    : "";

  // The notices sit outside `#device-live-summary` on purpose. That element is replaced
  // wholesale every fifteen seconds by `/live`, and the fragment cannot rebuild a
  // capability warning or a collection gap without re-running the RPCs that produced
  // them: inside the section they vanished on the first refresh.
  return `
<h1>${escapeHtml(device.nickname)}</h1>${namedByPill(device)}
${demo ? demoNavigation() : deviceNavigation(family, device, "status")}
${liveRefreshUrl ? liveRefreshNotice() : ""}
${flash ? `<div class="notice">${escapeHtml(flash)}</div>` : ""}
${noticeSentence(notice)}
${error ? `<div class="notice bad" role="alert">${escapeHtml(error)}</div>` : ""}
${ackNotice(ack)}
${enforcementWarning}
${capabilityWarnings(required, capabilities, collectionGaps, collectionGapsUnavailable)}
${collectionSection(collectionGaps, collectionGapsUnavailable, capabilities)}
${deviceSummarySection({
    device,
    family,
    demo,
    refreshUrl: liveRefreshUrl,
    capabilities,
    body: `<h2>${usage?.basis === "since_pairing" ? "Since this phone was set up" : "Today"}</h2>
${usage?.basis === "since_pairing"
      ? `<p class="meta">${usageAge}Android keeps these totals itself, so some of them may be use from before this app was installed.</p>`
      : ""}
${usageDayNotice}
${usageTable}`,
  })}

${viewReadOnly ? "" : `<section class="panel" aria-labelledby="manual-sync-heading">
  <h2 id="manual-sync-heading">Check in now</h2>
  <p>Ask this phone to sync as soon as it can. The request contains no diary data; the phone fetches its data through its normal authenticated connection.</p>
  <form method="post" action="/f/${family.id}/devices/${device.id}/sync">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <button type="submit">Request a sync now</button>
  </form>
  <p class="meta">This is a request, not proof that the phone received or applied it. Periodic and foreground sync remain active.</p>
</section>`}${demoExtras}`;
}

/**
 * Controls & Safety sub-page: limits summary, quick commands, location, time requests,
 * and recent commands.
 * @param {any} opts
 */
export function deviceControlsPage({
  device,
  policy,
  revision,
  commands = [],
  family,
  csrf,
  ack = null,
  timeRequests = [],
  location = null,
  required = [],
  flash = "",
  notice = "",
  error = "",
  readOnly = false,
  liveRefreshUrl = "",
}) {
  const revoked = String(device.enrollment_state ?? "") === "revoked";
  const viewReadOnly = readOnly || revoked;
  const locationRequired = required.includes("location") || required.includes("location_precise");
  const overridableApps = (policyBody(revision)?.rules?.apps ?? []).filter(
    (a) => a?.package && Number(a?.daily_budget_seconds) > 0,
  );
  const managed = !revoked && String(device.info?.device_owner ?? "") === "true";
  const base = `/f/${family.id}/devices/${device.id}`;
  const refreshAttr = liveRefreshUrl ? ` data-refresh-url="${escapeHtml(liveRefreshUrl)}"` : "";

  return `
<h1>${escapeHtml(device.nickname)}</h1>${namedByPill(device)}
${deviceNavigation(family, device, "controls")}
${liveRefreshUrl ? liveRefreshNotice() : ""}
${flash ? `<div class="notice">${escapeHtml(flash)}</div>` : ""}
${noticeSentence(notice)}
${error ? `<div class="notice bad" role="alert">${escapeHtml(error)}</div>` : ""}
${ackNotice(ack)}

<h2 id="limits">Limits</h2>
<p class="meta">Revision ${policy?.current_revision ?? 0}${revision ? ` · published ${escapeHtml(relativeTime(revision.published_at))} · signed with ${escapeHtml(revision.signing_key_id)}` : ""}</p>
<p><a href="${base}/policy">Change the limits</a> ·
<a href="${base}/policy/advanced">${t("shell.nav.advanced")}</a> ·
<a href="${base}/calendar">${t("shell.nav.calendar")}</a> ·
<a href="${base}/updates">${t("shell.nav.updates")}</a></p>

<h2>${t("body.w11b.pages-device.8")}</h2>
${viewReadOnly
    ? `<p class="meta">In a real family this is where you would pause the phone, resume it, or grant bonus time.</p>`
    : `<form class="row" method="post" action="${base}/commands">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="kind" value="pause">
  <fieldset class="chips" id="pause_minutes">
    <legend class="sr-only">Pause for</legend>
    <div class="chips-row">
      ${PAUSE_PRESETS.map(
        (preset) =>
          `<label class="chip"><input type="radio" name="pause_minutes" value="${preset.value}"${preset.value === "60" ? " checked" : ""}><span>${escapeHtml(preset.short)}</span><span class="sr-only"> — ${escapeHtml(preset.label)}</span></label>`,
      ).join("\n      ")}
    </div>
  </fieldset>
  <button type="submit">Pause the phone</button>
</form>
<form class="row" method="post" action="${base}/commands">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="kind" value="resume">
  <button type="submit" class="secondary">Resume now</button>
</form>
<form class="row" method="post" action="${base}/commands">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="kind" value="lost_mode">
  <button type="submit" name="lost" value="on" class="secondary">Mark as lost (locks now)</button>
  <button type="submit" name="lost" value="off" class="secondary">Clear lost mode</button>
</form>
<p class="meta">Lost mode locks the phone now and leaves a return instruction on its lock screen.
It does not erase anything; the phone still unlocks with its usual PIN.</p>
<form class="row" method="post" action="${base}/commands">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="kind" value="bonus_time">
  <label for="minutes">Bonus minutes</label>
  <input id="minutes" name="minutes" type="number" inputmode="numeric" min="5" max="240" step="5" value="15">
  <button type="submit" class="secondary">Grant bonus time</button>
</form>
${overridableApps.length > 0
      ? `<form class="row" method="post" action="${base}/commands">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="kind" value="override_allow">
  <label for="override_package">${t("body.w11b.pages-device.9")}</label>
  <select id="override_package" name="override_package">${overridableApps
    .map((app) => `<option value="${escapeHtml(app.package)}">${escapeHtml(humanPackage(app.package))}</option>`)
    .join("")}</select>
  <label for="override_minutes">Minutes</label>
  <input id="override_minutes" name="override_minutes" type="number" inputmode="numeric" min="5" max="1440" step="5" value="60">
  <button type="submit" class="secondary">Allow for now</button>
</form>`
      : ""}
${managed
      ? `<form class="row" method="post" action="${base}/commands">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="kind" value="check_update">
  <button type="submit" class="secondary">${t("body.w11b.pages-device.10")}</button>
</form>`
      : ""}`}
<p class="meta">${t("body.w11b.pages-device.11")}</p>
${managed ? `<p class="meta">The update check uses the signed F-Droid repository; the phone verifies the index, APK hash, size, and signer before installation.</p>` : ""}

${locationSection(location, { locationRequired })}
${timeRequestSection(timeRequests, device, family, csrf, viewReadOnly, `${base}/controls`)}

<section id="device-live-commands" data-refresh-target="device-live-commands"${refreshAttr}>
<h2>Recent commands</h2>
${recentCommandsTable(commands)}
</section>`;
}

/**
 * Device & Danger Zone sub-page: management links, phone details & capture controls,
 * restore/recovery/break-glass codes, offline sneakernet bundles, and danger zone.
 * @param {any} opts
 */
export function deviceSettingsPage({
  device,
  family,
  csrf,
  restoreCode = null,
  recoveryCode = null,
  recoveryState = null,
  familyDevices = [],
  capture = null,
  reconcile = null,
  installedApps = [],
  flash = "",
  notice = "",
  error = "",
  readOnly = false,
  demo = false,
  breakglass = null,
  breakglassError = "",
}) {
  const revoked = String(device.enrollment_state ?? "") === "revoked";
  const viewReadOnly = readOnly || revoked;
  const managed = !revoked && String(device.info?.device_owner ?? "") === "true";
  const managementLinkLabel = managed ? "Management details" : "Make this phone managed";
  const base = `/f/${family.id}/devices/${device.id}`;

  return `
<h1>${escapeHtml(device.nickname)}</h1>${namedByPill(device)}
${deviceNavigation(family, device, "settings")}
${flash ? `<div class="notice">${escapeHtml(flash)}</div>` : ""}
${noticeSentence(notice)}
${error ? `<div class="notice bad" role="alert">${escapeHtml(error)}</div>` : ""}

<section class="panel" aria-labelledby="device-management-heading">
  <h2 id="device-management-heading">${t("shell.nav.managedPhone")}</h2>
  <p><a href="${base}/owner">${managementLinkLabel}</a> · <a href="${base}/managed">${t("shell.nav.managedGuide")}</a></p>
</section>

<details class="panel">
  <summary>Phone details</summary>
  ${deviceIdentitySection(device)}
  ${captureSection(device, family, csrf, capture, installedApps, viewReadOnly, reconcile)}
</details>

<details class="panel" id="device-restore"${restoreCode ? " open" : ""}>
  <summary>${t("body.w11b.pages-device.12")}</summary>
  ${viewReadOnly ? `<p class="meta">In a real family this is where a restore code would appear.</p>` : restoreSection(device, restoreCode, family.id, csrf)}
</details>
<details class="panel" id="device-recovery"${recoveryCode ? " open" : ""}>
  <summary>${t("body.w11b.device-danger.12")}</summary>
  ${viewReadOnly ? `<p class="meta">${t("body.w11b.pages-device.13")}</p>` : recoverySection(device, recoveryCode, family.id, csrf, { devices: familyDevices, state: recoveryState })}
</details>
${breakglass ? breakGlassSection({ device, family, csrf, status: breakglass, error: breakglassError, readOnly: viewReadOnly }) : ""}

${sneakernetSection({ device, family, csrf, readOnly: viewReadOnly, demo })}
${dangerZone({ device, family, csrf, managed, readOnly: viewReadOnly, familyDevices })}`;
}

// ---------------------------------------------------------------------------
// Policy, in two halves
//
// A parent sets a limit. An engineer tunes collection. Those were one page, so a time
// limit sat four scrolls from `usage_reseed_seconds`, and the app list — the thing the
// parent came for — was preceded by the phone's SDK and ABI. The halves are now
// separate pages over the same document.
// ---------------------------------------------------------------------------
