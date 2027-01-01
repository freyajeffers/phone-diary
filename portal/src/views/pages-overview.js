// @ts-check
// The family overview.

import { t } from "../i18n/index.js";
import { duration, escapeHtml, relativeTime } from "../lib/format.js";
import { timeElement } from "./primitives.js";
import { namedByPill, pillBadge, policyLabel, statusBadge } from "./badges.js";
import { badNotice, familyStateNotice, noticeSentence } from "./copy.js";
import { SILENT_AFTER_SECONDS, fieldKey } from "./device-summary.js";
import { deletionScheduleBanner, familyDeletionPanel } from "./pages-deletion.js";
import { familyPauseBar } from "./pages-release03.js";
import { homeLine, homePanel, invitePanel, pairingPanel } from "./pairing.js";
import { timeRequestTriage } from "./time-requests.js";

/** @param {{devices: any[], usage: Record<string, any>, family: any, email: string, csrf: string, topByDevice?: Record<string, any[]>, pairingCode?: string, pairingExpiresAt?: string, pairingError?: string, notice?: string, error?: string, familyState?: string, inviteLink?: string, inviteExpiresAt?: string, inviteError?: string, home?: any, homeStatus?: any, newestFix?: any, homeNotice?: string, guardOff?: any[], guardByDevice?: Record<string, any>, asks?: any[], appLabels?: Map<string, string>, isOwner?: boolean, isParent?: boolean, deletion?: any, release?: any}} opts */
export function overviewPage({
  devices, usage, family, email, csrf, topByDevice = {},
  pairingCode = "", pairingExpiresAt = "", pairingError = "", notice = "", error = "",
  familyState = "active",
  inviteLink = "", inviteExpiresAt = "", inviteError = "",
  home = null, homeStatus: homes = { devices: [] }, newestFix = null, homeNotice = "",
  guardOff = [],
  guardByDevice = {},
  asks = [],
  appLabels = new Map(),
  isOwner = false,
  isParent = false,
  deletion = null,
  release = null,
}) {
  const guardBanner = guardOff.length
    ? `<div class="notice bad" role="alert">
  <p><strong>${guardOff.length === 1 ? "Time limits are not being enforced" : "Time limits are not being enforced on " + guardOff.length + " phones"}.</strong></p>
  <p class="meta">${guardOff
    .map((d) => {
      const since = guardByDevice[d.id]?.event_type === "GUARD_DISABLED"
        ? ` It was switched off ${timeElement(guardByDevice[d.id].observed_at)}.`
        : "";
      return `${escapeHtml(d.nickname)} — the accessibility service is switched off, so nothing stops a limited app from opening.${since} <a href="/f/${family.id}/devices/${d.id}">Fix on this phone</a>`;
    })
    .join("<br>")}</p>
</div>`
    : "";

  const canControlDevices = Boolean(
    isOwner || isParent || release?.role === "owner" || release?.role === "parent",
  );
  const overviewPath = `/f/${family.id}`;

  const cards = devices
    .map((d) => {
      const [label, tone] = policyLabel[d.policy_state] ?? ["unknown", ""];
      const u = usage[d.id] ?? { seconds: 0, basis: "today" };
      const seconds = Number(u.seconds ?? 0);

      // The number always arrives with the window it came from. "20h 7m today" on a
      // phone paired a minute ago was two defensible columns and one false sentence.
      // If the reported time is longer than the phone has existed here, the figure
      // includes use from before the app was installed — that is what the platform's
      // counters return, and saying so is the only honest reading of it.
      const ageSeconds = Number.isFinite(Date.parse(u.paired_at))
        ? (Date.now() - Date.parse(u.paired_at)) / 1000
        : null;
      const includesBeforeSetUp = ageSeconds !== null && seconds > ageSeconds + 120;

      // The server caps the total at the time the window has contained and says when it
      // did (overlapping device counters can sum to more than a day). Printing "1d 0h"
      // for a phone set up 39 minutes ago is a number a parent can disprove with a
      // clock, so the sentence has to carry the cap rather than the arithmetic.
      const clampedNote = u.clamped
        ? " — the phone's own counts overlap, so this is the most the period could hold"
        : "";

      // Minutes, not "an hour ago": relativeTime rounds to the nearest coarse unit, so a
      // phone set up 1h25m ago read "set up an hour ago" beside "1h 21m" of use — true,
      // and arithmetic a parent can disprove by looking at a clock. The age and the usage
      // are compared directly, so they are stated at the same precision.
      const ageWords = ageSeconds !== null && ageSeconds < 172800
        ? `${duration(ageSeconds)} ago`
        : relativeTime(u.paired_at);
      const ageText = timeElement(u.paired_at, ageWords);

      const usageLine = u.basis === "since_pairing"
        ? (seconds === 0
            ? `Nothing reported yet — set up ${ageText}`
            : includesBeforeSetUp
              ? `${escapeHtml(duration(seconds))} reported — set up ${ageText}, so some of that is use from before set-up`
              : `${escapeHtml(duration(seconds))} since set-up (${ageText})`) + clampedNote
        : (seconds > 0
            ? `Today: ${escapeHtml(duration(seconds))}${clampedNote}`
            : "No usage reported today");

      // Never both "never synced" and "checked in 2 minutes ago": one column, one line.
      // The question behind "how long has she been on that TikTok thing", one line up
      // from the device page instead of two.
      const tops = topByDevice[d.id] ?? [];
      // Each app is a link to its own row on the limits page. The review's remaining
      // complaint was that "how long on TikTok" and "make it stop" were two pages apart;
      // the number a parent reacts to is now the control that answers it.
      const topsLine = tops.length
        ? `<p class="meta">Most used ${u.basis === "since_pairing" ? "since set-up" : "today"}: ${tops
            .map((t) => {
              const href = `/f/${escapeHtml(family.id)}/devices/${escapeHtml(d.id)}/policy#app-${escapeHtml(fieldKey(t.package))}`;
              return `<a href="${href}" title="Set a limit for ${escapeHtml(t.label)}">${escapeHtml(t.label)} ${escapeHtml(duration(t.seconds))}</a>`;
            })
            .join(" · ")}</p>`
        : "";

      const checkIn = d.last_seen_at
        ? `Last check-in: ${timeElement(d.last_seen_at)}`
        : "This phone has not checked in yet";

      // An app cannot report its own uninstall: the package is being deleted, so nothing in
      // it runs. The honest proxy is silence — a phone that has not spoken in hours is off,
      // offline, or missing the app, and the portal should say all three rather than let a
      // parent assume the diary is simply quiet.
      // The only evidence an uninstall leaves: nothing. Android runs no code in an app being
      // removed, so silence is the proxy — and "switched off", "out of signal" and "app
      // removed" are indistinguishable from here, which is why the sentence names all three
      // instead of accusing the child of anything.
      const silentSeconds = d.last_seen_at ? (Date.now() - Date.parse(d.last_seen_at)) / 1000 : null;
      const silence = silentSeconds !== null && silentSeconds >= SILENT_AFTER_SECONDS
        ? `<p class="meta">${statusBadge({ tone: "warn", label: `quiet for ${duration(silentSeconds)}`, icon: "hourglass" })}
       Nothing has arrived since. The phone may be off, out of signal, or the app may have
       been removed — the portal cannot tell these apart.</p>`
        : "";

      // The persona's first question, answered on the card rather than one page down.
      const whereLine = homeLine(
        (homes.devices ?? []).find((s) => s.device_id === d.id),
        home,
      );

      const isActiveDevice =
        d.enrollment_state === undefined ||
        d.enrollment_state === null ||
        String(d.enrollment_state) === "active";
      const quickActions =
        canControlDevices && isActiveDevice
          ? `<div class="card-actions" role="group" aria-label="Quick actions for ${escapeHtml(d.nickname)}">
    <form method="post" action="/f/${escapeHtml(family.id)}/devices/${escapeHtml(d.id)}/commands">
      <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
      <input type="hidden" name="return_to" value="${escapeHtml(overviewPath)}">
      <input type="hidden" name="kind" value="pause">
      <input type="hidden" name="pause_minutes" value="60">
      <button type="submit">Pause<span class="sr-only"> ${escapeHtml(d.nickname)}</span></button>
    </form>
    <form method="post" action="/f/${escapeHtml(family.id)}/devices/${escapeHtml(d.id)}/commands">
      <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
      <input type="hidden" name="return_to" value="${escapeHtml(overviewPath)}">
      <input type="hidden" name="kind" value="resume">
      <button type="submit" class="secondary">Resume<span class="sr-only"> ${escapeHtml(d.nickname)}</span></button>
    </form>
    <form method="post" action="/f/${escapeHtml(family.id)}/devices/${escapeHtml(d.id)}/commands">
      <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
      <input type="hidden" name="return_to" value="${escapeHtml(overviewPath)}">
      <input type="hidden" name="kind" value="bonus_time">
      <input type="hidden" name="minutes" value="15">
      <button type="submit" class="secondary">+15m<span class="sr-only"> bonus time for ${escapeHtml(d.nickname)}</span></button>
    </form>
    <form method="post" action="/f/${escapeHtml(family.id)}/devices/${escapeHtml(d.id)}/commands">
      <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
      <input type="hidden" name="return_to" value="${escapeHtml(overviewPath)}">
      <input type="hidden" name="kind" value="bonus_time">
      <input type="hidden" name="minutes" value="30">
      <button type="submit" class="secondary">+30m<span class="sr-only"> bonus time for ${escapeHtml(d.nickname)}</span></button>
    </form>
  </div>`
          : "";

      // The title and the badge that qualifies it are one row when the card has room for
      // both and two when it has not. The measurement is the card's own width, in the
      // stylesheet: a card is a third of the dashboard on a laptop and the whole page on a
      // phone, and a viewport query cannot know which one it is looking at.
      return `<article class="card">
  <div class="card-head"><h2><a href="/f/${family.id}/devices/${d.id}">${escapeHtml(d.nickname)}</a></h2>${namedByPill(d)}</div>
  <p class="meta">${d.model && d.model !== d.nickname ? `${escapeHtml(d.model)} · ` : ""}${pillBadge(label, tone)}</p>
  <p class="meta">${checkIn}</p>
  ${silence}
  ${whereLine}
  <p class="meta">${usageLine}</p>
  ${topsLine}
  ${d.policy_state === "rejected" ? `<p class="meta">${statusBadge({ tone: "bad", label: "limits not in force" })} this phone refused the last policy</p>` : ""}
  ${quickActions}
</article>`;
    })
    .join("");

  // A child is waiting on the answer, so the ask comes before the family's own summary:
  // the overview is the page a parent opens first, and the ask used to live one click
  // away on Requests.
  return `
<h1>${escapeHtml(family.name)}</h1>
${guardBanner}
${familyStateNotice(familyState)}
${error ? badNotice(error) : ""}
${noticeSentence(notice)}
${timeRequestTriage({ asks, devices, appLabels, family, csrf, returnTo: `/f/${family.id}` })}
${release
    ? familyPauseBar({
        family,
        csrf,
        pause: release.pause ?? null,
        canControl: release.role === "owner" || release.role === "parent",
        moreHref: `/f/${family.id}/autonomy`,
        returnTo: overviewPath,
      })
    : ""}
<p class="lede">${devices.length === 1 ? "1 device" : `${devices.length} devices`} · everything here is visible to the child too.</p>
${devices.length === 0
    ? `<section class="panel" id="pairing">
  <h2>${t("body.pages-overview.1")}</h2>
  ${pairingPanel({ csrf, familyId: family.id, code: pairingCode, expiresAt: pairingExpiresAt, error: pairingError })}
</section>`
    : `<div class="cards dashboard-grid">${cards}</div>
<details class="panel" id="pairing"${pairingCode || pairingError ? " open" : ""}>
  <summary>Add another phone</summary>
  ${pairingPanel({ csrf, familyId: family.id, code: pairingCode, expiresAt: pairingExpiresAt, error: pairingError, firstPhone: false })}
</details>`}
${homePanel({ csrf, familyId: family.id, home, newestFix, notice: homeNotice })}
${invitePanel({ csrf, familyId: family.id, link: inviteLink, expiresAt: inviteExpiresAt, error: inviteError })}
${familyState === "pending_deletion" && !isParent ? deletionScheduleBanner({ status: deletion }) : ""}
${familyDeletionPanel({
    family,
    csrf,
    isOwner,
    isParent,
    status: deletion,
    deletionState: familyState,
    receiptCode: deletion?.receipt_code ?? "",
  })}`;
}
