// @ts-check
// Requests waiting for an answer, and the usage reports.

import { emptyState } from "../lib/empty-state.js";
import { duration, escapeHtml } from "../lib/format.js";
import { badNotice, noticeSentence } from "./copy.js";
import { timeElement } from "./primitives.js";
import { timeRequestTriage } from "./time-requests.js";

/** @param {{family: any, commands: any[], devices: any[], email: string, csrf: string, asks?: any[], appLabels?: Map<string, string>, error?: string, notice?: string}} opts */
export function requestsPage({ family, commands, devices, email, csrf, asks = [], appLabels = new Map(), error = "", notice = "" }) {
  const name = new Map(devices.map((d) => [d.id, d.nickname]));
  const rows = commands.length
    ? `<table class="table-cards">
  <thead><tr><th scope="col">Device</th><th scope="col">Command</th><th scope="col">State</th><th scope="col">Issued</th></tr></thead>
  <tbody>${commands
    .map(
      (c) => `<tr><td data-label="Device">${escapeHtml(name.get(c.device_id) ?? c.device_id)}</td><td data-label="Command">${escapeHtml(c.kind)}</td>
      <td data-label="State"><span class="pill">${escapeHtml(c.state)}</span></td><td data-label="Issued" class="meta">${timeElement(c.issued_at)}</td></tr>`,
    )
    .join("")}</tbody></table>`
    : emptyState({
        illustration: "no_requests",
        html: `<p class="meta">Nothing waiting.</p>`,
      });

  // The child's "ask for 15 more minutes" landed under Pause and bonus time on one
  // device page, so this page — the one called Requests, and the one the child's own
  // screen points at — answered "Nothing waiting" while a child was waiting. An ask is
  // a request; it belongs here, above the commands, in the same landmark the overview
  // uses so the two pages cannot drift.
  const askSection = timeRequestTriage({
    asks,
    devices,
    appLabels,
    family,
    csrf,
    returnTo: `/f/${family.id}/requests`,
  });

  return `
<h1>Requests</h1>
${noticeSentence(notice)}
${error ? badNotice(error) : ""}
${askSection}
<h2>Commands</h2>
<p class="lede">Commands the family has sent that the device has not yet acknowledged.</p>
${rows}`;
}

/** The windows the reports page is laid out for, in columns. */
export const REPORT_WINDOWS = [7, 14, 30, 90];

/**
 * The reporting window switcher.
 *
 * Anchors with a query parameter, not a form or a script: the window is a URL a
 * parent can bookmark or send, it works with scripting off, and it leaves the
 * page's own state (there is none besides this) alone. `aria-current` is what
 * says which column count is on screen, because the visual difference between
 * four muted links is not something a screen reader can see.
 *
 * @param {string} familyId
 * @param {number} active
 */
export function windowTabs(familyId, active) {
  const tabs = REPORT_WINDOWS.map((days) => {
    const current = days === active ? ' aria-current="page"' : "";
    return `<a href="/f/${escapeHtml(familyId)}/reports?days=${days}"${current}>${days} days</a>`;
  }).join("");
  return `<nav class="subnav" aria-label="Reporting window">${tabs}</nav>`;
}

/** @param {{family: any, devices: any[], totals: Map<string, Record<string, number>>, dates: string[], days?: number, email: string, csrf: string}} opts */
export function reportsPage({ family, devices, totals, dates, days = 7, email, csrf }) {
  // Validated again here rather than trusted: this function is called from a
  // route, from tests, and from a demo page, and a window it was not designed
  // for would render a table with no selected tab at all.
  const active = REPORT_WINDOWS.includes(Number(days)) ? Number(days) : 7;

  const rows = devices
    .map((d) => {
      const per = totals.get(d.id) ?? {};
      // Each date is its own column, so each date is its own label on a phone: the
      // card reads "2026-12-01 · 2h 10m" rather than a row of numbers under a heading
      // the reader has scrolled past.
      const cells = dates
        .map((date) => `<td data-label="${escapeHtml(date)}">${per[date] ? escapeHtml(duration(per[date])) : "—"}</td>`)
        .join("");
      return `<tr><td data-label="Device">${escapeHtml(d.nickname)}</td>${cells}</tr>`;
    })
    .join("");

  return `
<h1>Usage reports</h1>
<p class="lede">Foreground time per device, as reported by the phone. Missing days mean no report, not zero use.</p>
${windowTabs(family.id, active)}
${
    devices.length === 0
      ? emptyState({
          illustration: "no_devices",
          html: `<div class="notice" role="status"><strong>No phones are connected yet.</strong> Go to <a href="/f/${family.id}">Home</a> to pair a phone and start receiving reports.</div>`,
        })
      : ""
  }
<table class="table-cards">
  <thead><tr><th scope="col">Device</th>${dates.map((d) => `<th scope="col">${escapeHtml(d.slice(5))}</th>`).join("")}</tr></thead>
  <tbody>${rows || `<tr><td colspan="${dates.length + 1}" class="meta">No devices yet.</td></tr>`}</tbody>
</table>`;
}
