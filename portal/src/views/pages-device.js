// @ts-check
// The phone page.

import { t, tp } from "../i18n/index.js";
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
 * Native disclosure card with an inline summary hint or count on the right.
 * Works identically with zero JavaScript.
 *
 * @param {{id: string, title: string, meta?: string, open?: boolean, danger?: boolean, body: string}} opts
 */
function deviceCard({ id, title, meta = "", open = false, danger = false, body }) {
  return `<details class="panel device-card${danger ? " device-card-danger" : ""}" id="${escapeHtml(id)}"${open ? " open" : ""}>
  <summary class="device-card-summary"><span class="device-card-title">${escapeHtml(title)}</span>${meta ? `<span class="device-card-meta">${escapeHtml(meta)}</span>` : ""}</summary>
  <div class="device-card-body">
${body}
  </div>
</details>`;
}

/**
 * Computes which device disclosure cards should auto-open on initial render.
 *
 * @param {any} opts
 */
function cardOpenStates({
  errorCode = "",
  notice = "",
  timeRequests = [],
  reconcile = null,
  restoreCode = null,
  recoveryCode = null,
  recoveryState = null,
  breakglass = null,
  breakglassError = "",
}) {
  const errKey = String(errorCode ?? "");
  const noticeKey = String(notice ?? "");
  const recoveryActive = Boolean(
    restoreCode ||
    recoveryCode ||
    recoveryState?.status ||
    breakglassError ||
    breakglass?.active,
  );
  return {
    recoveryActive,
    quickControls:
      noticeKey === "command-sent" ||
      errKey === "lost-needs-managed" ||
      errKey === "override-invalid" ||
      errKey === "not-managed",
    locationTime:
      Boolean(timeRequests.length) ||
      noticeKey === "time-request-approved" ||
      noticeKey === "time-request-denied",
    recentCommands: noticeKey === "command-sent",
    phoneDetails:
      noticeKey === "capture-saved" ||
      noticeKey === "capture-reconciled" ||
      noticeKey === "capture-reconcile-failed" ||
      errKey === "capture-failed" ||
      Boolean(reconcile?.failed || reconcile?.ok),
    recoveryBreakglass:
      recoveryActive ||
      noticeKey === "recovery-superseded" ||
      noticeKey === "recovery-revoked" ||
      errKey.startsWith("restore-") ||
      errKey.startsWith("recovery-") ||
      errKey.startsWith("breakglass-"),
    sneakernet: noticeKey === "bundle-imported" || errKey.startsWith("bundle-"),
    dangerZone:
      noticeKey === "device-deleted" ||
      noticeKey === "device-merged" ||
      noticeKey === "device-already-tombstoned" ||
      errKey === "confirm-reset" ||
      errKey === "confirm-name" ||
      errKey === "confirm-cosign" ||
      errKey === "second-parent-required" ||
      errKey === "already" ||
      errKey === "missing" ||
      errKey === "failed" ||
      errKey === "merge-invalid" ||
      errKey === "Type UNENROLL to confirm",
  };
}

/** @param {any} opts */
export function devicePage({
  device,
  policy,
  revision,
  usageRows,
  usageDate = "",
  usageIsToday = true,
  commands,
  family,
  email,
  csrf,
  ack = null,
  timeRequests = [],
  collectionGaps = null,
  collectionGapsUnavailable = false,
  location = null,
  restoreCode = null,
  recoveryCode = null,
  recoveryState = null,
  familyDevices = [],
  capture = null,
  reconcile = null,
  installedApps = [],
  capabilities = [],
  required = [],
  usage = null,
  flash = "",
  notice = "",
  error = "",
  errorCode = "",
  readOnly = false,
  demo = false,
  liveRefreshUrl = "",
  breakglass = null,
  breakglassError = "",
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
  // The apps a parent can hand out a window for: those with a limit, because an app with
  // no limit is already usable and an app with a zero budget is one the family closed.
  const overridableApps = (policyBody(revision)?.rules?.apps ?? []).filter(
    (a) => a?.package && Number(a?.daily_budget_seconds) > 0,
  );
  const managed = !revoked && String(device.info?.device_owner ?? "") === "true";
  const managementLinkLabel = managed ? "Management details" : "Make this phone managed";
  const total = usageRows.reduce((n, r) => n + Number(r.foreground_seconds), 0);

  // The same basis the family card uses. Without it the page said "Today" over
  // numbers seeded from a phone paired minutes ago — the exact complaint the card fixed.
  const usagePairedAt = usage?.paired_at ? new Date(usage.paired_at).getTime() : null;
  const usageAgeSeconds = usagePairedAt === null ? null
    : Math.max(0, Math.floor((Date.now() - usagePairedAt) / 1000));
  const usageAge = usageAgeSeconds === null ? ""
    : `Set up ${escapeHtml(duration(usageAgeSeconds))} ago. `;

  // The phone reports a label for every app it lists; the usage rows carry only package
  // ids. A parent reading "com.jeffers.notimindlite" learns nothing, and the child's own
  // screen already says "Browser", so the portal was the only place printing ids.
  // A column of em dashes is noise, but dropping the column would lose the data on the
  // day a phone starts reporting categories. Show it when there is something to show.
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

  const commandRows = commands.length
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

  const open = cardOpenStates({
    errorCode,
    notice,
    timeRequests,
    reconcile,
    restoreCode,
    recoveryCode,
    recoveryState,
    breakglass,
    breakglassError,
  });

  const quickControlsBody = `<h2 id="limits">Limits</h2>
<p class="meta">Revision ${policy?.current_revision ?? 0}${revision ? ` · published ${escapeHtml(relativeTime(revision.published_at))} · signed with ${escapeHtml(revision.signing_key_id)}` : ""}</p>
${demo
      // Every one of these is a real route in a real family, and every one of them is
      // behind the session guard: on `/demo` they were four links to a sign-in page, which
      // reads as "the demo is broken" rather than "the demo is a demo".
      ? `<p class="meta">In a real family this is where you would change the limits, read the
diary, or make this phone managed. The last seven days are below.</p>`
      : `<p><a href="/f/${family.id}/devices/${device.id}/policy">Change the limits</a> ·
<a href="/f/${family.id}/devices/${device.id}/diary">Diary</a> ·
<a href="/f/${family.id}/devices/${device.id}/owner">${managementLinkLabel}</a> ·
<a href="/f/${family.id}/devices/${device.id}/stats">Last 7 days</a></p>`}

<h2>${t("body.w11b.pages-device.8")}</h2>
${viewReadOnly
      ? `<p class="meta">In a real family this is where you would pause the phone, resume it, or grant bonus time.</p>`
      : `<form class="row" method="post" action="/f/${family.id}/devices/${device.id}/commands">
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
<form class="row" method="post" action="/f/${family.id}/devices/${device.id}/commands">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="kind" value="resume">
  <button type="submit" class="secondary">Resume now</button>
</form>
<form class="row" method="post" action="/f/${family.id}/devices/${device.id}/commands">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="kind" value="lost_mode">
  <button type="submit" name="lost" value="on" class="secondary">Mark as lost (locks now)</button>
  <button type="submit" name="lost" value="off" class="secondary">Clear lost mode</button>
</form>
<p class="meta">Lost mode locks the phone now and leaves a return instruction on its lock screen.
It does not erase anything; the phone still unlocks with its usual PIN.</p>
<form class="row" method="post" action="/f/${family.id}/devices/${device.id}/commands">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="kind" value="bonus_time">
  <label for="minutes">Bonus minutes</label>
  <input id="minutes" name="minutes" type="number" inputmode="numeric" min="5" max="240" step="5" value="15">
  <button type="submit" class="secondary">Grant bonus time</button>
</form>
${overridableApps.length > 0
        ? `<form class="row" method="post" action="/f/${family.id}/devices/${device.id}/commands">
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
        ? `<form class="row" method="post" action="/f/${family.id}/devices/${device.id}/commands">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="kind" value="check_update">
  <button type="submit" class="secondary">${t("body.w11b.pages-device.10")}</button>
</form>`
        : ""}`}
<p class="meta">${t("body.w11b.pages-device.11")}</p>
${managed ? `<p class="meta">The update check uses the signed F-Droid repository; the phone verifies the index, APK hash, size, and signer before installation.</p>` : ""}`;

  const locationTimeMeta = timeRequests.length > 0
    ? tp("device.cards.locationTimePending", timeRequests.length)
    : t("device.cards.locationTimeNone");
  const recentCommandsMeta = commands.length > 0
    ? tp("device.cards.recentCommandsCount", commands.length)
    : t("device.cards.recentCommandsNone");
  const phoneDetailsMeta = device.model ? String(device.model) : t("device.cards.phoneDetailsFallback");
  const recoveryMeta = open.recoveryActive
    ? t("device.cards.recoveryBreakglassActive")
    : t("device.cards.recoveryBreakglassHint");
  const dangerHtml = dangerZone({ device, family, csrf, managed, readOnly: viewReadOnly, familyDevices });

  // Ordered the way a parent asks: what happened, what is limited, then the knobs.
  // The hardware table used to be first — SDK, ABI, density — before anything they
  // came for, and "Start over" sat among ordinary controls.
  //
  // The notices sit outside `#device-live-summary` on purpose. That element is replaced
  // wholesale every fifteen seconds by `/live`, and the fragment cannot rebuild a
  // capability warning or a collection gap without re-running the RPCs that produced
  // them: inside the section they vanished on the first refresh. What the fragment does
  // own — the facts and the usage table — is rendered by deviceSummarySection() for both
  // callers, so the two cannot drift apart again.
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
</section>`}

${deviceCard({
    id: "device-quick-controls",
    title: t("device.cards.quickControls"),
    meta: t("device.cards.quickControlsHint"),
    open: open.quickControls,
    body: quickControlsBody,
  })}

${deviceCard({
    id: "device-location-requests",
    title: t("device.cards.locationTime"),
    meta: locationTimeMeta,
    open: open.locationTime,
    body: `${locationSection(location, { locationRequired })}
${timeRequestSection(timeRequests, device, family, csrf, viewReadOnly)}`,
  })}

${deviceCard({
    id: "device-recent-commands",
    title: t("device.cards.recentCommands"),
    meta: recentCommandsMeta,
    open: open.recentCommands,
    body: `<section id="device-live-commands" data-refresh-target="device-live-commands">
<h2>Recent commands</h2>
${commandRows}
</section>`,
  })}

${deviceCard({
    id: "device-phone-details",
    title: t("device.cards.phoneDetails"),
    meta: phoneDetailsMeta,
    open: open.phoneDetails,
    body: `${deviceIdentitySection(device)}
${captureSection(device, family, csrf, capture, installedApps, viewReadOnly, reconcile)}`,
  })}

${deviceCard({
    id: "device-recovery-codes",
    title: t("device.cards.recoveryBreakglass"),
    meta: recoveryMeta,
    open: open.recoveryBreakglass,
    body: `<details class="panel" id="device-restore"${restoreCode ? " open" : ""}>
  <summary>${t("body.w11b.pages-device.12")}</summary>
  ${viewReadOnly ? `<p class="meta">In a real family this is where a restore code would appear.</p>` : restoreSection(device, restoreCode, family.id, csrf)}
</details>
<details class="panel" id="device-recovery"${recoveryCode || recoveryState?.status ? " open" : ""}>
  <summary>${t("body.w11b.device-danger.12")}</summary>
  ${viewReadOnly ? `<p class="meta">${t("body.w11b.pages-device.13")}</p>` : recoverySection(device, recoveryCode, family.id, csrf, { devices: familyDevices, state: recoveryState })}
</details>
${breakglass ? breakGlassSection({ device, family, csrf, status: breakglass, error: breakglassError, readOnly: viewReadOnly }) : ""}`,
  })}

${deviceCard({
    id: "device-sneakernet",
    title: t("device.cards.sneakernet"),
    meta: t("device.cards.sneakernetHint"),
    open: open.sneakernet,
    body: sneakernetSection({ device, family, csrf, readOnly: viewReadOnly, demo }),
  })}

${dangerHtml
    ? deviceCard({
      id: "device-danger-zone",
      title: t("device.cards.dangerZone"),
      meta: t("device.cards.dangerZoneHint"),
      open: open.dangerZone,
      danger: true,
      body: dangerHtml,
    })
    : ""}`;
}

// ---------------------------------------------------------------------------
// Policy, in two halves
//
// A parent sets a limit. An engineer tunes collection. Those were one page, so a time
// limit sat four scrolls from `usage_reseed_seconds`, and the app list — the thing the
// parent came for — was preceded by the phone's SDK and ABI. The halves are now
// separate pages over the same document.
// ---------------------------------------------------------------------------
