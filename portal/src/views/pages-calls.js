// @ts-check
// The parent's audited, device-local call timeline.

import { t } from "../i18n/index.js";
import { pager, timeZoneBadge } from "../lib/diary-view.js";
import { emptyState } from "../lib/empty-state.js";
import { accessibleDuration, absoluteTime, deviceTimezone, escapeHtml, isoDateTime, relativeTime } from "../lib/format.js";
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
${deviceNavigation(family, device, "calls")}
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

// ---------------------------------------------------------------------------
// SMS: the conversations on a phone, and one conversation's messages.
//
// KB-SMS-01 collects SMS_MESSAGE/SMS_METADATA and ships audited RPCs for them, but the
// diary feed only groups notifications — so a phone that collected texts had them and no
// page to show them on. These two renderers are that page: threads first, then the
// messages behind a thread. Every string is catalogued, because this file is on the
// untranslated-prose ratchet at zero.
// ---------------------------------------------------------------------------

/** @type {Record<string, { icon: string, key: string }>} */
const SMS_DIRECTIONS = Object.freeze({
  incoming: { icon: "↓", key: "body.w11b.pages-sms.incoming" },
  outgoing: { icon: "↑", key: "body.w11b.pages-sms.outgoing" },
  other: { icon: "•", key: "body.w11b.pages-sms.other" },
  unknown: { icon: "?", key: "body.w11b.pages-sms.unknown" },
});

/**
 * The direction of a row: a message carries `direction`, a thread carries its last
 * message's direction as `last_direction`. Reading only one of them rendered every thread
 * as "Unknown direction" even when the RPC had said "outgoing".
 *
 * @param {any} row
 */
function smsDirection(row) {
  const raw = row?.last_direction ?? row?.direction ?? "";
  return SMS_DIRECTIONS[String(raw).toLowerCase()] ?? SMS_DIRECTIONS.unknown;
}

/**
 * The conversation list: one row per peer, newest thread first.
 *
 * @param {{device: any, family: any, rows?: any[], page?: number, hasNext?: boolean, nextHref?: string}} opts
 */
export function smsThreadsPage({ device, family, rows = [], page = 1, hasNext = false, nextHref = "" }) {
  const action = `/f/${family.id}/devices/${device.id}/sms`;
  const body = rows.length
    ? `<ul class="timeline sms-threads" aria-label="${escapeHtml(t("body.w11b.pages-sms.threadsLabel"))}">
        ${rows
          .map((row) => {
            const peer = String(row?.peer_address ?? "");
            const count = Number(row?.message_count ?? 0);
            const direction = smsDirection(row);
            const snippet = row?.last_snippet ? escapeHtml(row.last_snippet) : escapeHtml(t("body.w11b.pages-sms.noText"));
            const countLabel = count === 1
              ? t("body.w11b.pages-sms.messageOne", { count: "1" })
              : t("body.w11b.pages-sms.messageCount", { count: String(count) });
            return `<li>
              <a class="sms-thread" href="${escapeHtml(`${action}?peer=${encodeURIComponent(peer)}`)}">
                <span class="sms-peer">${escapeHtml(peer)}</span>
                <span class="meta">${countLabel} · ${escapeHtml(t(direction.key))}</span>
                <span class="sms-snippet">${snippet}</span>
                <time datetime="${escapeHtml(String(row?.last_observed_at ?? ""))}">${escapeHtml(relativeTime(row?.last_observed_at))}</time>
              </a>
            </li>`;
          })
          .join("")}
      </ul>${hasNext ? `<p class="row"><a class="button secondary" href="${escapeHtml(nextHref)}">${t("body.w11b.pages-sms.older")}</a></p>` : ""}`
    : emptyState({ illustration: "quiet_day", html: `<div class="notice" role="status">${t("body.w11b.pages-sms.empty")}</div>` });

  return `<h1>${t("body.w11b.pages-sms.threadsTitle", { device: escapeHtml(device.nickname) })}</h1>
${deviceNavigation(family, device, "sms")}
<p class="lede">${t("body.w11b.pages-sms.threadsLede")}</p>
${timeZoneBadge(deviceTimezone(device))}
${body}
<p class="meta">${t("body.w11b.pages-sms.pageNote", { page: String(page) })}</p>`;
}

/**
 * One conversation, oldest first, with the newer page offered at the end.
 *
 * @param {{device: any, family: any, peer: string, rows?: any[], page?: number, hasNext?: boolean, nextHref?: string, backHref?: string}} opts
 */
export function smsMessagesPage({ device, family, peer, rows = [], page = 1, hasNext = false, nextHref = "", backHref = "" }) {
  const body = rows.length
    ? `<ol class="sms-thread" aria-label="${escapeHtml(t("body.w11b.pages-sms.messagesLabel"))}">
        ${rows
          .map((row) => {
            const direction = smsDirection(row);
            const when = String(row?.observed_at ?? "");
            const body = row?.body ? escapeHtml(String(row.body)) : `<span class="meta">${t("body.w11b.pages-sms.noTextMessage")}</span>`;
            return `<li class="sms-message sms-${escapeHtml(String(row?.direction ?? "unknown").toLowerCase())}">
              <span class="pill"><span aria-hidden="true">${direction.icon}</span> ${escapeHtml(t(direction.key))}</span>
              <time datetime="${escapeHtml(when)}">${escapeHtml(absoluteTime(when, deviceTimezone(device)) || relativeTime(when))}</time>
              <span class="sms-text">${body}</span>
            </li>`;
          })
          .join("")}
      </ol>${hasNext ? `<p class="row"><a class="button secondary" href="${escapeHtml(nextHref)}">${t("body.w11b.pages-sms.newer")}</a></p>` : ""}`
    : emptyState({ illustration: "quiet_day", html: `<div class="notice" role="status">${t("body.w11b.pages-sms.emptyThread")}</div>` });

  return `<h1>${t("body.w11b.pages-sms.messagesTitle", { peer: escapeHtml(peer) })}</h1>
<p class="back-link"><a href="${escapeHtml(backHref)}">← ${t("body.w11b.pages-sms.backToThreads")}</a></p>
${deviceNavigation(family, device, "sms")}
${body}`;
}
