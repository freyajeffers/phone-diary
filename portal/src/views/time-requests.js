// @ts-check
// A child's ask, and the buttons that answer it.

import { t } from "../i18n/index.js";
import { accessibleDuration, escapeHtml } from "../lib/format.js";
import { humanPackage, timeElement } from "./primitives.js";

/** The one-click grants the queue offers, in bonus minutes: a quarter hour and half an hour. */
export const ASK_GRANTS = Object.freeze([15, 30]);

/**
 * One answer on an ask: a submit whose accessible name says what it does and which app it
 * affects.
 *
 * The visible words remain the accessible name's first words — WCAG 2.5.3, so a speech-input
 * user can say what she reads — while the explicit `aria-label` adds the action, app and
 * phone. The `sr-only` text mirrors that name for the non-ARIA fallback without changing the
 * compact preset visuals.
 *
 * `value` is what the route reads: a number of minutes, or `asked` for "the amount the
 * child asked for", which is a number only the database knows.
 *
 * @param {{value: string|number, label: string, spoken?: string, app: string, on: string, action?: string}} opts
 */
export function answerButton({ value, label, spoken = "", app, on, action = "Approve" }) {
  const middle = spoken ? `: ${action} ${spoken}` : "";
  const accessible = `${label}${middle} for ${app}${on}`;
  return `<button type="submit" name="grant" value="${escapeHtml(String(value))}" aria-label="${escapeHtml(accessible)}">${escapeHtml(label)}<span class="sr-only">${escapeHtml(middle)} for ${escapeHtml(app)}${escapeHtml(on)}</span></button>`;
}

/**
 * The asks a child is still waiting on, as one landmark both pages can show.
 *
 * A child's block screen tells them to ask a parent, so an unanswered ask is the one
 * thing on this portal that is a person waiting rather than a number to read. It can be
 * answered from the family overview and from Requests, and it used to be laid out in
 * both places by hand: buttons reading "Give time" and "No" that a screen reader hears
 * once per row with nothing to tell the rows apart, a duration written "15 min" that is
 * spoken as "fifteen min", and a timestamp that was a relative phrase with no machine-
 * readable value behind it.
 *
 * One renderer now, so the two pages cannot drift apart again. Each answer is its own
 * POST form carrying the CSRF token and the page it came from (validated by
 * `timeRequestReturnTarget`), so it works with scripting off and the redirect comes back
 * to the page the parent answered on with the sentence that says what happened. The
 * visible button words name the amount; the spoken name adds the app and the phone,
 * because five buttons called "Approve 15 minutes" are a list a screen-reader user
 * cannot navigate.
 *
 * The answers are one click each — the phone asks for a quarter of an hour
 * (`BLOCK_REQUEST_MINUTES`), so a quarter hour and half an hour are the two a parent
 * actually gives — and the ask's own size gets a button of its own whenever it is neither,
 * because a request for an hour has to be answerable at an hour. The rows are oldest
 * first: the child who has been waiting longest is the one to answer first.
 *
 * @param {{asks?: any[], devices: any[], appLabels?: Map<string, string>, family: any,
 *   csrf: string, returnTo: string}} opts
 */
export function timeRequestTriage({ asks = [], devices, appLabels = new Map(), family, csrf, returnTo }) {
  if (asks.length === 0) return "";

  const names = new Map(devices.map((d) => [d.id, d.nickname]));
  // Oldest first, across phones: the per-device query is already ordered, but the overview
  // flattens one list per phone, so the queue's own order is the only one a parent reads
  // top-down. A row whose timestamp cannot be read goes last rather than first.
  const when = (/** @type {any} */ ask) => {
    const at = Date.parse(ask.created_at);
    return Number.isNaN(at) ? Number.POSITIVE_INFINITY : at;
  };
  const rows = [...asks]
    .sort((a, b) => when(a) - when(b))
    .map((a) => {
      const isWebsite = a.request_kind === "website_unblock" || Boolean(a.target_domain);
      const targetDomain = String(a.target_domain ?? "").trim()
        || String(a.package_name ?? "").replace(/^web:/, "");
      const app = isWebsite
        ? targetDomain
        : (appLabels.get(a.package_name) || humanPackage(a.package_name));
      const phone = names.get(a.device_id) ?? "";
      // Only when the row can name the phone: "on null" is worse than saying less.
      const on = phone ? ` on ${phone}` : "";
      // Floored like every other duration here: this number is a promise about a child's
      // time, so it may be understated and never overstated.
      const minutes = Math.max(0, Math.floor(Number(a.minutes_requested) || 0));
      // `label`, not `text`: "15 minutes" is what the button says and what is spoken,
      // and it is the same string the amount column shows, so they cannot disagree.
      const spoken = isWebsite
        ? t("requests.websiteAccess")
        : accessibleDuration(minutes * 60).label;
      // The child's own words, as a chip rather than a paragraph in a cell: it is the
      // reason for the ask, so it sits beside the app and the amount it is about.
      const reason = a.note
        ? `<span class="pill reason">${escapeHtml(a.note)}</span>`
        : `<span class="meta">—</span>`;
      // The two presets are absolute bonus minutes, not steps on top of the ask: the phone
      // asks for fifteen (`BLOCK_REQUEST_MINUTES`), so "+30m" on that ask is double, and
      // "Approve 15 minutes" is the ask itself. An ask at another size keeps a button of
      // its own, because the one number a parent may want to give is the one asked for.
      const grants = isWebsite
        ? [
            answerButton({
              value: "allow_site",
              label: t("requests.allowSite"),
              spoken: t("requests.websiteAccess").toLowerCase(),
              app,
              on,
            }),
          ]
        : ASK_GRANTS.map((preset) =>
            answerButton({
              value: preset,
              label: `+${preset}m`,
              spoken: `${preset} more minutes`,
              app,
              on,
            }),
          );
      if (!isWebsite && !ASK_GRANTS.includes(minutes) && minutes >= 5 && minutes <= 120) {
        grants.push(answerButton({ value: "asked", label: `Approve ${spoken}`, app, on }));
      }
      return `<tr>
    <td data-label="Phone">${escapeHtml(phone || "This phone")}</td>
    <td data-label="App" title="${escapeHtml(isWebsite ? targetDomain : a.package_name)}">${escapeHtml(app)}</td>
    <td data-label="Asked for">${escapeHtml(spoken)}</td>
    <td data-label="They said" class="meta">${reason}</td>
    <td data-label="When" class="meta">${timeElement(a.created_at)}</td>
    <td data-label="Answer">
      <form method="post" action="/f/${escapeHtml(family.id)}/time-requests/${escapeHtml(a.id)}">
        <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
        <input type="hidden" name="return_to" value="${escapeHtml(returnTo)}">
        ${isWebsite ? "" : `<input type="hidden" name="minutes" value="${escapeHtml(String(minutes))}">`}
        ${grants.join("\n        ")}
        <button type="submit" name="decision" value="deny" class="secondary" aria-label="${escapeHtml(`Decline: Deny the request for ${app}${on}`)}">Decline<span class="sr-only">: Deny the request for ${escapeHtml(app)}${escapeHtml(on)}</span></button>
      </form>
    </td>
  </tr>`;
    })
    .join("");

  const heading = asks.length === 1 ? "1 ask waiting for an answer" : `${asks.length} asks waiting for an answer`;
  return `<section class="card asks" aria-labelledby="asks-waiting">
<h2 id="asks-waiting">${escapeHtml(heading)}</h2>
<p class="meta">${t("body.time-requests.1")}</p>
<table class="table-cards">
  <thead><tr><th scope="col">Phone</th><th scope="col">App</th><th scope="col">Asked for</th><th scope="col">They said</th><th scope="col">When</th><th scope="col">Answer</th></tr></thead>
  <tbody>${rows}</tbody>
</table>
</section>`;
}

/**
 * @param {any[]} requests
 * @param {any} device
 * @param {any} family
 * @param {string} csrf
 * @param {boolean} readOnly
 */
export function timeRequestSection(requests, device, family, csrf, readOnly = false) {
  if (!requests || requests.length === 0) return "";
  const rows = requests
    .map((r) => {
      const answer = readOnly
        ? `<span class="meta">${t("body.time-requests.2")}</span>`
        : `<form method="post" action="/f/${family.id}/time-requests/${r.id}" class="row">
          <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
          <input type="hidden" name="return_to" value="/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}">
          <input name="minutes" type="number" inputmode="numeric" min="5" max="120" step="5"
                 value="${escapeHtml(String(r.minutes_requested))}" aria-label="Minutes to grant">
          <button type="submit" name="decision" value="approve">Give time</button>
          <button type="submit" name="decision" value="deny" class="secondary">No</button>
        </form>`;
      return `<tr>
      <td data-label="App">${escapeHtml(r.package_name)}</td>
      <td data-label="Asked for">${escapeHtml(String(r.minutes_requested))} min</td>
      <td data-label="They said" class="meta">${escapeHtml(r.note ?? "")}</td>
      <td data-label="Answer">${answer}</td>
    </tr>`;
    })
    .join("");

  return `
<h2>${t("body.time-requests.3")}</h2>
<p class="meta">${t("body.time-requests.4")}</p>
<table class="table-cards">
  <thead><tr><th scope="col">App</th><th scope="col">Asked for</th><th scope="col">They said</th><th scope="col">Answer</th></tr></thead>
  <tbody>${rows}</tbody>
</table>`;
}
