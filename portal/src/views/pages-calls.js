// @ts-check
// The parent's audited, device-local call timeline.

import { t } from "../i18n/index.js";
import { pager, timeZoneBadge } from "../lib/diary-view.js";
import { emptyState } from "../lib/empty-state.js";
import { accessibleDuration, absoluteTime, deviceTimezone, escapeHtml, isoDateTime } from "../lib/format.js";
import { deviceNavigation } from "./frame.js";

const CALL_TYPES = Object.freeze({
  incoming: { icon: "↓", label: "Incoming" },
  outgoing: { icon: "↑", label: "Outgoing" },
  missed: { icon: "×", label: "Missed" },
  rejected: { icon: "!", label: "Rejected" },
});

/**
 * @param {{device: any, family: any, rows?: any[], total?: number, page?: number, pageSize?: number}}
 *   opts
 */
export function callsPage({ device, family, rows = [], total = 0, page = 1, pageSize = 25 }) {
  const zone = deviceTimezone(device);
  const action = `/f/${family.id}/devices/${device.id}/calls`;
  const current = Math.max(1, Number(page) || 1);
  const size = Math.max(1, Number(pageSize) || 25);
  const hasPrev = current !== 1;
  const hasNext = current * size + 1 <= Number(total || 0);
  /** @param {number} n */
  const href = (n) => `${action}?page=${encodeURIComponent(String(n))}`;
  const navigation = pager({
    label: "Call log pages",
    page: current,
    hasPrev,
    hasNext,
    prevHref: href(current - 1),
    nextHref: href(current + 1),
  });
  const body = rows.length
    ? `<div class="table-scroll"><table class="table-cards calls-table">
      <caption class="sr-only">Call records for ${escapeHtml(device.nickname)}</caption>
      <thead><tr><th scope="col">When</th><th scope="col">Type</th><th scope="col">Number</th><th scope="col">Duration</th></tr></thead>
      <tbody>${rows.map((row) => callRow(row, zone)).join("")}</tbody>
    </table></div>${navigation}`
    : current > 1
      ? `<div class="notice" role="status">${t("body.w11b.pages-calls.no-page")} <a href="${escapeHtml(action)}">${t("body.w11b.pages-calls.first-page")}</a>.</div>`
      : emptyState({ illustration: "quiet_day", html: `<div class="notice" role="status">${t("body.w11b.pages-calls.empty")}</div>` });

  return `<h1>Call log · ${escapeHtml(device.nickname)}</h1>
${deviceNavigation(family, device, "diary")}
<p class="lede">${t("body.w11b.pages-calls.lede")}</p>
${timeZoneBadge(zone)}
${body}`;
}

/** @param {any} row @param {string} zone */
function callRow(row, zone) {
  /** @type {{icon: string, label: string}} */
  const type = CALL_TYPES[String(row?.call_type)] ?? { icon: "?", label: "Unknown" };
  const when = isoDateTime(row?.observed_at);
  const shown = absoluteTime(row?.observed_at, zone) || "Unknown time";
  const duration = accessibleDuration(row?.duration_seconds);
  const peer = row?.number ? String(row.number) : "Redacted";
  return `<tr>
    <td data-label="When">${when ? `<time datetime="${escapeHtml(when)}">${escapeHtml(shown)}</time>` : escapeHtml(shown)}</td>
    <td data-label="Type"><span class="pill call-type call-${escapeHtml(String(row?.call_type ?? "unknown"))}"><span aria-hidden="true">${type.icon}</span> ${escapeHtml(type.label)}</span></td>
    <td data-label="Number">${escapeHtml(peer)}</td>
    <td data-label="Duration"><span aria-label="${escapeHtml(duration.label)}">${escapeHtml(duration.text)}</span></td>
  </tr>`;
}
