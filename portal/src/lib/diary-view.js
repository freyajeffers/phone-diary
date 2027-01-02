// @ts-check
// The diary's own renderers: the zone badge, the week's shape, the timeline, the search
// box with its chips and pager, and the entry list's small parts.
//
// They were a 550-line tail of views.js, which is a 5,000-line page catalog. Nothing here
// knows what a page frame or a device navigation is: every function takes the values it
// draws and returns markup, so the same pieces can be rendered into a page, into a
// fragment, or into a test's string. That separation is also what lets the diary carry its
// own chart — charts.js is page-agnostic, and this module is the only place that knows
// which chart a diary shows.
//
// Two rules survived the move, because they are the ones a rewrite would lose:
//
//   1. A snippet comes back from Postgres with <mark> around the hit and nothing else.
//      Everything else in it is device-supplied text, so it is escaped first and only the
//      marks are put back. A notification title is not allowed to inject markup into a
//      page that shows a child's messages.
//   2. A duration is floored, never rounded, and is drawn as the figure a parent scans
//      with its spoken twin beside it — see accessibleDuration().

import { accessibleDuration, absoluteTime, escapeHtml, relativeTime } from "./format.js";
import { resolveEventType } from "./search.js";
import { timeElement, trustDisclosure } from "../views/primitives.js";
import { t } from "../i18n/index.js";
import { renderScreenPreviewSvg } from "./screen-preview-svg.js";
import { emptyState } from "./empty-state.js";

/**
 * The snippet comes back from Postgres with <mark> around the hit. Everything else
 * in it is device-supplied text, so it is escaped first and only the marks are
 * put back — a notification title is not allowed to inject markup into a page
 * that shows a child's messages.
 *
 * @param {string|null|undefined} snippet
 */
export function highlight(snippet) {
  if (!snippet) return "";
  return escapeHtml(snippet).replaceAll("&lt;mark&gt;", "<mark>").replaceAll("&lt;/mark&gt;", "</mark>");
}

/**
 * A diary URL with the state that has to survive a page change.
 *
 * Only three things exist here: the query, the page and the event-type filter.
 * Rebuilding the URL from these rather than copying the request's query string
 * means a stale parameter cannot be carried into a link, and `URLSearchParams`
 * does the percent-encoding (a search for `in:Signal & "Parent"` has to survive
 * the round trip).
 *
 * @param {string} action the diary path, unescaped
 * @param {{q?: string, page?: number, type?: string}} [state]
 */
export function pageHref(action, { q = "", page = 1, type = "", day = "" } = {}) {
  const params = new URLSearchParams();
  if (q) params.set("q", q);
  if (page > 1) params.set("page", String(page));
  if (type) params.set("type", type);
  if (day) params.set("day", day);
  const query = params.toString();
  return query ? `${action}?${query}` : action;
}

/**
 * Local calendar day (`YYYY-MM-DD`) for an ISO timestamp in `timeZone`.
 * Falls back to UTC if the zone is invalid, or `"unknown"` for unparseable dates.
 *
 * @param {string|null|undefined} iso
 * @param {string} [timeZone]
 * @returns {string}
 */
export function localDayKey(iso, timeZone = "UTC") {
  if (!iso) return "unknown";
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) return "unknown";
  const zone = String(timeZone || "UTC").trim() || "UTC";
  const formatParts = (tz) => {
    const parts = new Intl.DateTimeFormat("en-US", {
      timeZone: tz,
      year: "numeric",
      month: "2-digit",
      day: "2-digit",
    }).formatToParts(date);
    const map = Object.fromEntries(parts.map((part) => [part.type, part.value]));
    return `${map.year}-${map.month}-${map.day}`;
  };
  try {
    return formatParts(zone);
  } catch {
    return formatParts("UTC");
  }
}

/**
 * Human-readable heading for a `YYYY-MM-DD` local calendar day.
 *
 * @param {string} dayKey
 * @param {string} [timeZone]
 * @returns {string}
 */
export function formatDayHeading(dayKey, _timeZone = "UTC") {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(dayKey)) return dayKey;
  const [y, m, d] = dayKey.split("-").map(Number);
  const utcNoon = new Date(Date.UTC(y, m - 1, d, 12, 0, 0));
  try {
    return new Intl.DateTimeFormat("en-US", {
      timeZone: "UTC",
      weekday: "long",
      month: "long",
      day: "numeric",
      year: "numeric",
    }).format(utcNoon);
  } catch {
    return dayKey;
  }
}

/**
 * Group an ordered array of records into consecutive local-day buckets, preserving
 * the caller's ordering inside each bucket.
 *
 * @template T
 * @param {T[]} items
 * @param {(item: T) => string|null|undefined} getTimestamp
 * @param {string} [timeZone]
 * @returns {{day: string, label: string, items: T[]}[]}
 */
export function groupByDay(items, getTimestamp, timeZone = "UTC") {
  /** @type {{day: string, label: string, items: T[]}[]} */
  const groups = [];
  for (const item of items) {
    const day = localDayKey(getTimestamp(item), timeZone);
    const prev = groups[groups.length - 1];
    if (prev && prev.day === day) {
      prev.items.push(item);
    } else {
      groups.push({ day, label: formatDayHeading(day, timeZone), items: [item] });
    }
  }
  return groups;
}

/**
 * Shift a `YYYY-MM-DD` calendar date by `deltaDays` days.
 *
 * @param {string} dayKey
 * @param {number} deltaDays
 * @returns {string}
 */
export function shiftDayKey(dayKey, deltaDays) {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(dayKey)) return "";
  const [y, m, d] = dayKey.split("-").map(Number);
  const shifted = new Date(Date.UTC(y, m - 1, d + deltaDays, 12, 0, 0));
  return shifted.toISOString().slice(0, 10);
}

/**
 * Day-by-day history selector for the diary. Pure GET form + links so every day
 * is a bookmarkable URL and works with zero JavaScript.
 *
 * @param {{action: string, day?: string, type?: string, q?: string, timeZone?: string}} opts
 */
export function dayNavigation({ action, day = "", type = "", q = "", timeZone = "UTC" }) {
  const validDay = /^\d{4}-\d{2}-\d{2}$/.test(day) ? day : "";
  const todayKey = localDayKey(new Date().toISOString(), timeZone);
  const anchor = validDay || todayKey;
  const prevDay = shiftDayKey(anchor, -1);
  const nextDay = validDay && validDay < todayKey ? shiftDayKey(validDay, 1) : "";
  const safeType = typeof type === "string" && type.trim() && resolveEventType(type) ? type.trim() : "";
  const hiddenType = safeType ? `<input type="hidden" name="type" value="${escapeHtml(safeType)}">` : "";
  const hiddenQ = q ? `<input type="hidden" name="q" value="${escapeHtml(q)}">` : "";
  const allDaysLink = validDay
    ? `<a class="button secondary" href="${escapeHtml(pageHref(action, { q, type: safeType }))}">All days</a>`
    : "";
  const prevLink = prevDay
    ? `<a class="button secondary" href="${escapeHtml(pageHref(action, { q, type: safeType, day: prevDay }))}">Previous day</a>`
    : "";
  const nextLink = nextDay
    ? `<a class="button secondary" href="${escapeHtml(pageHref(action, { q, type: safeType, day: nextDay }))}">Next day</a>`
    : "";
  return `<nav class="diary-day-nav" aria-label="Browse diary by day">
  <form method="get" action="${escapeHtml(action)}" class="row diary-day-form">
    ${hiddenType}${hiddenQ}
    <label>
      <span class="meta">Jump to day</span>
      <input type="date" name="day" value="${escapeHtml(validDay)}" max="${escapeHtml(todayKey)}">
    </label>
    <button type="submit" class="secondary">Show day</button>
  </form>
  <div class="row diary-day-links">
    ${prevLink}
    ${nextLink}
    ${allDaysLink}
  </div>
</nav>`;
}

/**
 * Two links and a page number. No script and no form: a page of a diary is a
 * URL, and every one of them can be bookmarked or opened in a new tab.
 *
 * @param {{label: string, page: number, hasPrev: boolean, hasNext: boolean,
 *   prevHref: string, nextHref: string, prevLabel?: string, nextLabel?: string}} opts
 */
export function pager({ label, page, hasPrev, hasNext, prevHref, nextHref, prevLabel = "Previous", nextLabel = "Next" }) {
  if (!hasPrev && !hasNext) return "";
  return `<nav class="pager" aria-label="${escapeHtml(label)}">
  ${hasPrev ? `<a class="button secondary" rel="prev" href="${escapeHtml(prevHref)}">${escapeHtml(prevLabel)}</a>` : ""}
  <span class="meta">Page ${escapeHtml(String(page))}</span>
  ${hasNext ? `<a class="button secondary" rel="next" href="${escapeHtml(nextHref)}">${escapeHtml(nextLabel)}</a>` : ""}
</nav>`;
}

/**
 * "a, b or c" — links read as one sentence rather than as a stack.
 *
 * @param {string[]} items already-escaped HTML
 */
function orList(items) {
  if (items.length <= 1) return items.join("");
  return `${items.slice(0, -1).join(", ")} or ${items[items.length - 1]}`;
}

/**
 * The filters a running search is narrowed by, each one a link that drops it.
 *
 * The chip is a URL, not a script: removing `in:chat` from `in:chat homework today`
 * links to the same page with the other two tokens untouched, which is why the parser
 * records the tokens each filter was spelled with (`q`) instead of asking the view to
 * rebuild a query. The verb lives in the accessible name — the visible text is the
 * filter itself, and the × alone would be announced as "multiplication sign".
 *
 * @param {{action: string, filters: {token: string, label: string, q: string}[]}} opts
 */
export function filterChips({ action, filters, type = "", day = "" }) {
  if (!filters.length) return "";
  const items = filters.map((filter) => {
    const href = pageHref(action, { q: filter.q, type, day });
    const remove = `Remove filter: ${filter.label}`;
    return `<li><a class="filter-chip" href="${escapeHtml(href)}" aria-label="${escapeHtml(remove)}">${escapeHtml(filter.label)}<span class="filter-chip-x" aria-hidden="true">×</span></a></li>`;
  });
  return `<ul class="filter-chips" aria-label="Filters narrowing this search">${items.join("")}</ul>`;
}

/**
 * The eight words a parent can narrow the whole diary to with one press.
 *
 * Every value is one of `TYPE_ALIASES`'s keys (see `resolveEventType` in
 * search.js): the chip row is a picture of that map's user-facing half, and
 * the words here are the only spellings it may offer. "Snapshots" and "Screen
 * Text" share a canonical type but not a filter — the snapshot chip asks for
 * `hasSnapshot` too — which is why the row links by the token, never by the
 * type it narrows to.
 *
 * @typedef {{label: string, token: string}} TypeChip
 * @type {TypeChip[]}
 */
const TYPE_CHIP_WORDS = [
  { label: "All", token: "" },
  { label: "Apps", token: "app" },
  { label: "Calls", token: "calls" },
  { label: "Messages", token: "sms" },
  { label: "Screen Text", token: "SCREEN_TEXT" },
  { label: "Location", token: "location" },
  { label: "Files", token: "file" },
  { label: "Snapshots", token: "snapshot" },
];

/**
 * The diary's one-click type filters: a row of plain links, no script, no
 * state beyond the URL the parent is already on.
 *
 * Each chip is the current URL with the `type` param set to its token (the
 * "All" chip drops the param), so an active search (`q`) survives the press
 * and only the type changes. Which chip is active is decided by meaning, not
 * spelling: the raw `?type=` value and each chip's token are both resolved
 * through `resolveEventType`, so `?type=CALL_LOG` marks the Calls chip just
 * as `?type=calls` does, and the row never claims a filter the route did not
 * apply. An unresolvable type marks nothing and draws no "Clear filter" —
 * the row still offers every word, and the diary below is unfiltered.
 *
 * @param {{action: string, q?: string, type?: string|null}} opts `type` is the
 *   raw `?type=` value the route accepted (an unknown token still renders,
 *   escaped, but marks no chip).
 */
export function typeChips({ action, q = "", type = null, day = "" }) {
  const activeSpec = typeof type === "string" && type.trim() ? resolveEventType(type) : null;
  const sameFilter = /** @param {string} token @return {boolean} */ (token) => {
    const spec = resolveEventType(token);
    return Boolean(
      activeSpec &&
        spec &&
        spec.types.length === activeSpec.types.length &&
        spec.types.every((/** @param {string} name @param {number} i */ name, i) => name === activeSpec.types[i]) &&
        Boolean(spec.hasSnapshot) === Boolean(activeSpec.hasSnapshot),
    );
  };
  const chip = /** @param {TypeChip} word */ ({ label, token }) => {
    const href = pageHref(action, { q, type: token, day });
    const current = token && sameFilter(token) ? ' aria-current="true"' : "";
    const cls = current ? ' class="type-chip active"' : ' class="type-chip"';
    return `<li><a${cls}${current} href="${escapeHtml(href)}">${escapeHtml(label)}</a></li>`;
  };
  const clear = activeSpec
    ? `<li class="type-chip-clear"><a class="type-chip" href="${escapeHtml(pageHref(action, { q, day }))}">Clear filter<span class="filter-chip-x" aria-hidden="true">×</span></a></li>`
    : "";
  return `<ul class="type-chips" aria-label="Filter by event type">${TYPE_CHIP_WORDS.map(chip).join("")}${clear}</ul>`;
}

/**
 * A safe snippet for a search result.
 *
 * The database returns a `ts_headline` fragment when it had text to mark, and nothing
 * when it did not — which is exactly the CALL_LOG and SMS case: those payloads carry a
 * call type, a peer and a duration, or a peer and a direction, and none of those keys is
 * in the search text, so there is no fragment to show. Rendering that as the raw event
 * type with an empty meta block is what a parent saw. So: use the headline when there is
 * one, and otherwise say what the event is in the diary's own words. Nothing here
 * reconstructs a snippet from fields the RPC did not return, and nothing here prints a
 * peer or a body the caller did not ask for.
 *
 * @param {any} row
 */
export function resultSnippet(row) {
  if (row?.snippet) return highlight(row.snippet);
  const type = String(row?.event_type ?? "");
  if (type === "CALL_LOG") return escapeHtml(t("diary.result.callRecorded"));
  if (type === "SMS_MESSAGE") return escapeHtml(t("diary.result.smsMessage"));
  if (type === "SMS_METADATA") return escapeHtml(t("diary.result.smsMetadata"));
  if (type === "SMS_TEXT") return escapeHtml(t("diary.result.smsText"));
  // Anything else: the row's own label, package or title, in that order. All three are
  // already strings the portal has chosen to show elsewhere; none is markup.
  return row?.title ? escapeHtml(String(row.title)) : row?.label ? escapeHtml(String(row.label)) : row?.package ? escapeHtml(String(row.package)) : "";
}

/**
 * Where a search result goes. Comms rows cannot open themselves — the diary feed does not
 * carry them — so they link to the page that holds them, and everything else opens the
 * diary. A row with no family or device (a unit test, a fragment) gets no link rather
 * than a link to the wrong phone.
 *
 * @param {any} row
 * @param {{familyId?: string, deviceId?: string}} [opts]
 */
export function resultHref(row, { familyId = "", deviceId = "" } = {}) {
  if (!familyId || !deviceId) return "";
  const type = String(row?.event_type ?? "");
  const base = `/f/${familyId}/devices/${deviceId}`;
  if (type === "CALL_LOG") return `${base}/calls`;
  if (type === "SMS_MESSAGE" || type === "SMS_METADATA" || type === "SMS_TEXT" || type === "MMS_MESSAGE" || type === "MMS_METADATA") return `${base}/sms`;
  return `${base}/diary`;
}

/**
 * The accessible name for that link: the visible text is the place, and "Open" alone
 * would not say where the parent is going.
 *
 * @param {string} eventType
 */
export function resultLinkLabel(eventType) {
  const type = String(eventType ?? "");
  if (type === "CALL_LOG") return t("diary.result.openCallLog");
  if (type === "SMS_MESSAGE" || type === "SMS_METADATA" || type === "SMS_TEXT" || type === "MMS_MESSAGE" || type === "MMS_METADATA") return t("diary.result.openSms");
  return t("diary.result.openDiary");
}

/**
 * The diary's search box and its results.
 *
 * The box is rendered whether or not anything was searched for. It used to
 * appear only once a result set existed, which meant a parent opening an empty
 * diary saw no way to search at all — and on a diary with nothing in it the
 * search box is the only control that can help. It is a GET form, so a search is
 * a URL and the back button works.
 *
 * @param {{
 *   action: string, q?: string, results?: any[], total?: number, described?: string,
 *   unknown?: string[], mode?: string, degraded?: boolean, page?: number, pageSize?: number,
 *   recovery?: {label: string, q: string}[], filters?: {token: string, label: string, q: string}[],
 *   type?: string, familyId?: string, deviceId?: string,
 * }} opts
 */
export function searchSection({
  action,
  q = "",
  results = [],
  total = 0,
  described = "",
  unknown = [],
  mode = "all",
  degraded = false,
  page = 1,
  pageSize = 25,
  recovery = [],
  filters = [],
  type = "",
  day = "",
  familyId = "",
  deviceId = "",
}) {
  const safeResults = Number(total) > 0 && Array.isArray(results)
    ? results.filter((result) => result && typeof result === "object")
    : [];
  const safeUnknown = Array.isArray(unknown) ? unknown : [];
  const safeRecovery = Array.isArray(recovery) ? recovery : [];
  const safeFilters = Array.isArray(filters) ? filters : [];

  const rows = safeResults
    .map((r) => {
      const when = `<time datetime="${escapeHtml(r.observed_at ?? "")}">${escapeHtml(relativeTime(r.observed_at))}</time>`;
      // The name is the diary's word for the event, never the event type: a parent
      // searching for a text should not have to learn the collector's constants. The
      // label wins when the row carries one (a notification title is not the app name),
      // then the package, then the type.
      const who = escapeHtml(r.label || r.package || eventLabels[r.event_type] || r.event_type || "");
      const body = resultSnippet(r);
      const href = resultHref(r, { familyId, deviceId });
      const link = href ? ` <a class="meta" href="${escapeHtml(href)}">${escapeHtml(resultLinkLabel(r.event_type))}</a>` : "";
      return `<li>${when} · <strong>${who}</strong>${link}<div class="meta">${body}</div></li>`;
    })
    .join("");

  const degradedNote = degraded
    ? `<div class="notice warn">Semantic search is unavailable right now — the local embedding model did not answer, so these are keyword results.</div>`
    : "";
  const modeNote = mode === "semantic"
    ? `<p class="meta">Ranked by meaning, using the local model on this server. Text never leaves the host.</p>`
    : mode === "hybrid"
      ? `<p class="meta">Ranked by meaning and words together.</p>`
      : "";

  // "Showing 26–50 of 212" rather than "showing the first 50": on page three the
  // first version is a lie about which rows are on screen.
  const shown = safeResults.length;
  const firstRow = shown === 0 ? 0 : (page - 1) * pageSize + 1;
  const lastRow = (page - 1) * pageSize + shown;
  const range = shown === 0 ? "" : `, showing ${firstRow}–${lastRow}`;
  const lastPage = Math.max(1, Math.ceil(total / pageSize));
  // A result set can be shorter than the page number a bookmark asks for. Saying
  // "212 matches" above an empty list is true and useless; say where the rows end.
  const pastEnd = q && total > 0 && shown === 0 && page > 1;
  const summary = q
    ? `<p class="meta">${total === 0
        ? `No matches.${described ? ` Searched ${escapeHtml(described)}.` : ""}`
        : pastEnd
          ? `${total} match${total === 1 ? "" : "es"} · this page is past the end`
          : `${total} match${total === 1 ? "" : "es"}${range}${described ? ` · ${escapeHtml(described)}` : ""}`}</p>`
    : "";
  const pastEndNote = pastEnd
    ? `<div class="notice" role="status"><strong>No results on page ${page}.</strong> <a href="${escapeHtml(pageHref(action, { q, page: lastPage, type, day }))}">Go to the last page</a>.</div>`
    : "";

  // "No matches" is a dead end unless it offers the next question. The offers come from
  // zeroResultRecovery(), which knows which filters were narrowing the query; the view
  // only turns its {label, q} pairs into links built by the same pageHref() the pager
  // uses, so a recovery link and a page link cannot encode a query two different ways.
  const recoveryLinks = q && total === 0 && !pastEnd
    ? safeRecovery.map((offer) => `<a href="${escapeHtml(pageHref(action, { q: offer.q, type, day }))}">${escapeHtml(offer.label)}</a>`)
    : [];
  const recoveryNote = recoveryLinks.length
    ? `<div class="notice"><strong>Try a smaller search.</strong> ${orList(recoveryLinks)}.</div>`
    : "";

  // An empty result is a place, not an error: the same calm drawing the other empty
  // states use, with the sentence and the recovery offers inside it. Only the true
  // zero is wrapped — a page past the end keeps its own notice, because "this link is
  // out of date" is not "your child's phone recorded nothing".
  const zeroResult =
    q && total === 0 && !pastEnd
      ? emptyState({ illustration: "no_matches", role: "status", html: `${summary}${recoveryNote}` })
      : `${summary}${recoveryNote}`;

  const unknownNote = safeUnknown.length
    ? `<div class="notice warn">Not an app on this phone: ${escapeHtml(safeUnknown.join(", "))}. Try a label from the policy page.</div>`
    : "";

  const searchPager = q && total > 0
    ? pager({
        label: "Search results pages",
        page,
        hasPrev: page > 1,
        hasNext: page * pageSize < total,
        prevHref: pageHref(action, { q, page: page - 1, type, day }),
        nextHref: pageHref(action, { q, page: page + 1, type, day }),
      })
    : "";

  // A named search landmark, so a screen reader user can jump straight to the box from
  // anywhere on a page that is mostly a long timeline. The heading stays inside it:
  // the label names the landmark, the heading names the section a sighted reader scans.
  return `<section class="diary-search" role="search" aria-label="Search this diary">
<h2>Search</h2>
<form method="get" action="${escapeHtml(action)}" class="row row-search">
  ${/^\d{4}-\d{2}-\d{2}$/.test(day) ? `<input type="hidden" name="day" value="${escapeHtml(day)}">` : ""}
  <label class="grow">
    <span class="meta">Words, or <code>in:signal</code>, <code>type:notification</code>, <code>yesterday</code>, <code>-word</code>, <code>channel:messages</code>, <code>mode:semantic</code>, <code>"two words"</code></span>
    <input name="q" value="${escapeHtml(q)}" placeholder="tracking number yesterday" class="wide">
  </label>
  <button type="submit">Search</button>
</form>
${safeFilters.length ? filterChips({ action, filters: safeFilters, type, day }) : ""}
${unknownNote}
${degradedNote}
${modeNote}
${pastEndNote}
${zeroResult}
${rows ? `<ul class="timeline">${rows}</ul>` : ""}
${searchPager}
</section>`;
}

/**
 * What each event type is called in the timeline and in search results. Private to the
 * diary's voice, but exported because the search row has to name a CALL_LOG or an
 * SMS_MESSAGE the same way the timeline does — a raw constant there is the defect this
 * map exists to prevent.
 * @type {Record<string, string>}
 */
export const eventLabels = {
  SCREEN_TEXT: "screen text",
  APP_FOREGROUND_STARTED: "opened",
  // Enforcement is part of the diary: the child was stopped, and the parent should see it.
  LIMIT_REACHED: "hit today's limit",
  APP_INSTALLED: "installed",
  APP_UNINSTALLED: "removed",
  APP_UPDATED: "updated",
  NOTIFICATION_POSTED: "notification",
  APP_FOREGROUND_ENDED: "closed",
  SCREEN_ON: "screen on",
  SCREEN_OFF: "screen off",
  UNLOCK: "unlocked",
  LOCK: "locked",
  BOOT: "restarted",
  GUARD_DISABLED: "time limits switched off",
  GUARD_ENABLED: "time limits switched back on",
  // Comms events. The diary feed only groups notifications, so these reach a parent
  // through search (and the activity feed) rather than through the notification cards;
  // they still need a name and a place to go.
  CALL_LOG: "call",
  SMS_MESSAGE: "SMS message",
  SMS_METADATA: "SMS metadata",
  SMS_TEXT: "SMS text",
};

/**
 * A duration as the figure a parent scans, with its spoken twin beside it.
 *
 * Floored, never rounded (see `accessibleDuration`): this number is a claim about a
 * child's session, and overstating it is worse than understating it. Nothing is
 * drawn when there is no duration to state, which is different from drawing "0m".
 *
 * @param {number|string|null|undefined} seconds
 */
export function durationSpan(seconds) {
  const value = Number(seconds);
  if (!Number.isFinite(value) || value <= 0) return "";
  const shown = accessibleDuration(value);
  return ` · <span class="meta"><span aria-hidden="true">${escapeHtml(shown.text)}</span><span class="sr-only">${escapeHtml(shown.label)}</span></span>`;
}

/**
 * What the phone recorded, newest first, as one line per event.
 *
 * A screen capture is drawn as a quotation rather than as the diary's own voice, and a
 * session length is floored: the row used to say "· 2 min" for anything between 90 and
 * 149 seconds, which overstates a session and turns a full hour into "60 min".
 *
 * @param {any[]|null|undefined} activity
 * @param {{familyId?: string, deviceId?: string}} [opts]
 */
export function activityTimeline(activity, { familyId = "", deviceId = "", timeZone = "UTC" } = {}) {
  if (!activity || activity.length === 0) {
    return emptyState({
      illustration: "waiting_sync",
      html: `<p class="meta">No app activity recorded yet. Installs, removals and opens appear here once the phone has synced.</p>`,
    });
  }

  const renderRow = (e) => {
    const what = eventLabels[e.event_type] ?? e.event_type;
    const app = e.label || e.package || e.title || (e.event_type?.startsWith("SCREEN") || e.event_type === "UNLOCK" || e.event_type === "LOCK" || e.event_type === "BOOT" ? "Phone" : "—");
    const length = durationSpan(e.duration_seconds);
    // Screen text is captured only with the child's consent, capped at 2 KB, and never
    // includes a password field. Showing it verbatim is the point: the parent sees
    // exactly what was recorded, not a summary of it.
    const quote =
      e.event_type === "SCREEN_TEXT" && e.text
        ? `<blockquote class="screen-text">${escapeHtml(e.text)}${e.truncated ? " …" : ""}</blockquote>`
        : "";
    const snapshot = (() => {
      if (e.event_type !== "SCREEN_TEXT" || !e.event_id) return "";
      const snapshotPath = `/f/${familyId}/devices/${deviceId}/diary/${e.event_id}/snapshot`;
      if (e.has_snapshot) {
        // An anchor, not a button: the full page is the no-JS target and the href works
        // before any script runs. The overlay intercepts the click and swaps the fragment
        // into its dialog, so the same control is a modal with scripts and a page without.
        return ` <a class="link-button" href="${escapeHtml(snapshotPath)}" data-snapshot-open data-snapshot-url="${escapeHtml(`${snapshotPath}?fragment=1`)}" aria-haspopup="dialog">${escapeHtml(t("diary.snapshot.viewPreview"))}</a><details class="snapshot-fallback"><summary>${escapeHtml(t("diary.snapshot.noScript"))}</summary><a href="${escapeHtml(snapshotPath)}">${escapeHtml(t("diary.snapshot.openPage"))}</a></details>`;
      }
      if (e.had_snapshot) return ` <span class="meta">${escapeHtml(t("diary.snapshot.expired"))}</span>`;
      return "";
    })();
    return `<li><time datetime="${escapeHtml(e.observed_at ?? "")}">${escapeHtml(relativeTime(e.observed_at))}</time>
        · <strong>${escapeHtml(app)}</strong> <span class="meta">${escapeHtml(what)}</span>${length}${quote}${snapshot}</li>`;
  };

  const groups = groupByDay(activity, (e) => e.observed_at, timeZone);
  return groups
    .map((group) => {
      const heading = group.day !== "unknown"
        ? `<h3 class="diary-day-heading">${escapeHtml(group.label)}</h3>`
        : "";
      return `${heading}<ul class="timeline">${group.items.map(renderRow).join("")}</ul>`;
    })
    .join("");
}

/**
 * The zone the diary's days are counted in, said out loud.
 *
 * A diary page is full of words that only mean something in a time zone — "yesterday",
 * "2 minutes ago", the date at the top of a row — and the phone that wrote them may be
 * in a different one from the parent reading. A family's zone *is* its phone's zone
 * (`devices.timezone`), so the badge names that zone and the sentence says whose clock
 * it is: a bare IANA string beside a heading is a puzzle, not a disclosure.
 *
 * @param {string} timeZone an IANA zone name
 */
export function timeZoneBadge(timeZone) {
  const zone = String(timeZone ?? "").trim() || "UTC";
  return `<p class="meta diary-zone"><span class="pill">${escapeHtml(zone)}</span> Times and days are the phone's own, not this server's.</p>`;
}

/**
 * The dialog shell for the same-origin snapshot enhancement.
 *
 * The shell owns what the fragment does not: the close control and the content area the
 * overlay fills. The fragment is content-only, so without this the modal would open with
 * a preview and no way to dismiss it except Escape or a click on the backdrop. The
 * placeholder heading gives the dialog its accessible name while the fragment loads and
 * is replaced by the fragment's own h1, which carries the same id for aria-labelledby.
 * @returns {string}
 */
export function snapshotModal() {
  const closeLabel = t("diary.snapshot.close");
  return `<dialog class="snapshot-modal" aria-modal="true" role="dialog" aria-labelledby="snapshot-modal-title" data-loading-label="${escapeHtml(t("diary.snapshot.loading"))}" data-error-label="${escapeHtml(t("diary.snapshot.unavailableMessage"))}" data-close-label="${escapeHtml(closeLabel)}">
  <div class="snapshot-modal-panel">
    <button type="button" class="secondary" data-snapshot-close>${escapeHtml(closeLabel)}</button>
    <h2 id="snapshot-modal-title" data-snapshot-title-placeholder class="sr-only">${escapeHtml(t("diary.snapshot.loading"))}</h2>
    <div class="snapshot-modal-body" data-snapshot-body></div>
  </div>
</dialog>`;
}

/** The frame-level enhancement tag, kept out of the diary body for zero-JS parity. */
export function snapshotModalScript() {
  return '<script src="/assets/snapshot-modal.js" defer></script>';
}

/**
 * The parts of a retained snapshot that the full page and the dialog share: the heading
 * with its facts, the schematic/bounds switch, the structural preview and the recorded
 * details panel.
 *
 * This is the single source of the preview markup. The full page wraps it with a back
 * link and an `<article>`; the modal wraps it with a close control; the `?fragment=1`
 * route returns it alone so the overlay can inject it into the shell the diary page
 * already rendered. Extracting it here is what keeps the three from drifting: the
 * fragment the modal fetches and the page a no-JS reader opens must show the same
 * preview, the same dimensions and the same recorded text.
 *
 * @param {{device: any, snapshot: any, snapshotHref: string, mode?: string, titleId?: string, enhanced?: boolean}} opts
 *   `titleId` gives the heading an id for a dialog's aria-labelledby. The fragment and
 *   the page leave it empty; the overlay supplies the id when it injects the content.
 *   `enhanced` makes the schematic/bounds links open the modal in place, with the plain
 *   page as their href for readers without scripts.
 * @returns {string}
 */
export function screenSnapshotContent({ device, snapshot, snapshotHref, mode = "", titleId = "", enhanced = false }) {
  const copy = {
    title: t("diary.snapshot.title"),
    defaultDeviceName: t("diary.snapshot.defaultDeviceName"),
    captured: t("diary.snapshot.captured"),
    expires: t("diary.snapshot.expires"),
    screenshot: t("diary.snapshot.screenshot"),
    screenshotAlt: t("diary.snapshot.screenshotAlt"),
    schematic: t("diary.snapshot.schematic"),
    bounds: t("diary.snapshot.bounds"),
    preview: t("diary.snapshot.preview"),
    details: t("diary.snapshot.details"),
    text: t("diary.snapshot.text"),
    layout: t("diary.snapshot.layout"),
    unavailable: t("diary.snapshot.unavailable"),
    zone: t("diary.snapshot.zone"),
  };
  const observed = snapshot.observed_at ?? snapshot.captured_at ?? snapshot.timestamp;
  const expires = snapshot.expires_at ?? snapshot.expiry;
  const zone = String(device.timezone ?? "UTC").trim() || "UTC";
  const json = snapshot.snapshot ?? snapshot.layout ?? snapshot;
  const jsonObject = json && typeof json === "object" ? json : {};
  // The envelope may carry the capture dimensions separately from the layout tree.
  // Prefer those stored dimensions so a preview cannot silently resize itself from a
  // clipped app-window bound or a derived system/IME band.
  const dimensionObject = snapshot.dimensions ?? snapshot.payload?.dimensions ?? jsonObject.dimensions ?? {};
  const sourceWidth = snapshot.width ?? snapshot.screen_width_px ?? snapshot.payload?.screen_width_px
    ?? dimensionObject.width ?? dimensionObject.width_px ?? jsonObject.width ?? jsonObject.screen_width_px;
  const sourceHeight = snapshot.height ?? snapshot.screen_height_px ?? snapshot.payload?.screen_height_px
    ?? dimensionObject.height ?? dimensionObject.height_px ?? jsonObject.height ?? jsonObject.screen_height_px;
  const screenText = snapshot.screen_text ?? snapshot.payload?.screen_text ?? jsonObject.screen_text;
  const hasScreenshot = typeof snapshot.screenshot_path === "string"
    && snapshot.screenshot_path.endsWith(".webp");
  const safeMode = mode === "bounds"
    ? "bounds"
    : mode === "schematic"
      ? "schematic"
      : (mode === "screenshot" || (!mode && hasScreenshot)) && hasScreenshot
        ? "screenshot"
        : "schematic";
  const href = String(snapshotHref);
  const previewMarkup = safeMode === "screenshot"
    ? (() => {
        const w = Number.isInteger(snapshot.screenshot_width) && snapshot.screenshot_width > 0
          ? ` width="${snapshot.screenshot_width}"`
          : "";
        const h = Number.isInteger(snapshot.screenshot_height) && snapshot.screenshot_height > 0
          ? ` height="${snapshot.screenshot_height}"`
          : "";
        return `<figure class="screen-preview-figure"><img class="screen-preview-screenshot" src="${escapeHtml(`${href}/image`)}" alt="${escapeHtml(copy.screenshotAlt)}"${w}${h} loading="lazy" decoding="async" /></figure>`;
      })()
    : renderScreenPreviewSvg(json, {
        mode: safeMode === "bounds" ? "bounds" : "schematic",
        width: sourceWidth,
        height: sourceHeight,
        labels: { title: copy.preview, description: copy.preview },
      });
  /** @param {string|number|Date|null|undefined} value */
  const time = (value) => value
    ? timeElement(value, absoluteTime(value, zone) || relativeTime(value))
    : "<span>—</span>";
  const detailsJson = JSON.stringify(json, null, 2);
  const titleAttribute = titleId ? ` id="${escapeHtml(titleId)}"` : "";
  /**
   * @param {string} mode
   * @param {string} target
   * @param {string} label
   * @returns {string}
   */
  const modeLink = (mode, target, label) => {
    const currentAttr = mode === safeMode ? ' aria-current="page"' : "";
    const plain = `<a class="button secondary" href="${escapeHtml(target)}"${currentAttr}>${escapeHtml(label)}</a>`;
    if (!enhanced) return plain;
    const fragment = `${href}?fragment=1&mode=${mode}`;
    return `<a class="button secondary" href="${escapeHtml(target)}"${currentAttr} data-snapshot-open data-snapshot-url="${escapeHtml(fragment)}" aria-haspopup="dialog">${escapeHtml(label)}</a>`;
  };
  return `<header class="page-heading">
    <h1${titleAttribute}>${escapeHtml(copy.title)} · ${escapeHtml(device.nickname ?? copy.defaultDeviceName)}</h1>
    <p class="meta diary-zone"><span class="pill">${escapeHtml(zone)}</span> ${escapeHtml(copy.zone)}</p>
    <dl class="facts">
      <div><dt>${escapeHtml(copy.captured)}</dt><dd>${time(observed)}</dd></div>
      <div><dt>${escapeHtml(copy.expires)}</dt><dd>${time(expires)}</dd></div>
    </dl>
  </header>
  <nav class="row" aria-label="${escapeHtml(copy.preview)}">
    ${hasScreenshot ? modeLink("screenshot", `${href}?mode=screenshot`, copy.screenshot) : ""}
    ${modeLink("schematic", `${href}?mode=schematic`, copy.schematic)}
    ${modeLink("bounds", `${href}?mode=bounds`, copy.bounds)}
  </nav>
  <section class="card screen-preview" aria-labelledby="screen-preview-heading">
    <h2 id="screen-preview-heading">${escapeHtml(copy.preview)}</h2>
    ${previewMarkup}
  </section>
  <section class="card" aria-labelledby="screen-details-heading">
    <h2 id="screen-details-heading">${escapeHtml(copy.details)}</h2>
    <h3>${escapeHtml(copy.text)}</h3>
    ${screenText == null || screenText === "" ? `<p class="meta">${escapeHtml(copy.unavailable)}</p>` : `<blockquote class="screen-text">${escapeHtml(String(screenText))}</blockquote>`}
    <details open>
      <summary>${escapeHtml(copy.layout)}</summary>
      <pre class="pre"><code>${escapeHtml(detailsJson)}</code></pre>
    </details>
  </section>
  ${trustDisclosure({
    summary: t("trust.retention.summary"),
    items: [
      t("trust.sensitive.plaintext"),
      t("trust.retention.snapshotExpiry"),
      t("trust.sensitive.audit"),
    ],
  })}`;
}

/**
 * Render one retained structural screen snapshot as a full page. The page is deliberately
 * ordinary HTML: the SVG is an enhancement to the recorded facts, never the only way to
 * read them, and there is no script to disable.
 *
 * @param {{device: any, snapshot: any, backHref: string, snapshotHref: string, mode?: string}} opts
 */
export function screenSnapshotPage({ device, snapshot, backHref, snapshotHref, mode = "" }) {
  return `<article class="screen-snapshot">
  <p class="back-link"><a href="${escapeHtml(backHref)}">← ${escapeHtml(t("diary.snapshot.back"))}</a></p>
${screenSnapshotContent({ device, snapshot, snapshotHref, mode })}
</article>`;
}

/**
 * Render a snapshot as a dialog fragment for the diary overlay: the shell, its close
 * control, and the shared content with a title id for aria-labelledby.
 * @param {{device: any, snapshot: any, snapshotHref: string, mode?: string}} opts
 */
export function screenSnapshotModal({ device, snapshot, snapshotHref, mode = "" }) {
  const closeLabel = t("diary.snapshot.close");
  return `<dialog class="snapshot-modal" aria-modal="true" role="dialog" aria-labelledby="snapshot-modal-title" data-loading-label="${escapeHtml(t("diary.snapshot.loading"))}" data-error-label="${escapeHtml(t("diary.snapshot.unavailableMessage"))}" data-close-label="${escapeHtml(closeLabel)}">
  <div class="snapshot-modal-panel">
    <button type="button" class="secondary" data-snapshot-close>${escapeHtml(closeLabel)}</button>
    ${screenSnapshotContent({ device, snapshot, snapshotHref, mode, titleId: "snapshot-modal-title", enhanced: true })}
  </div>
</dialog>`;
}

/**
 * Render just the snapshot content, for the `?fragment=1` route the diary overlay fetches.
 *
 * No document shell and no dialog: the diary page already owns the open dialog, its close
 * button and its focus handling, and a response that contained a second <dialog> would be
 * swapped in as the overlay's own children. The heading intentionally has no id here —
 * the overlay gives it the label id when it injects the content.
 *
 * @param {{device: any, snapshot: any, snapshotHref: string, mode?: string}} opts
 */
export function screenSnapshotFragment({ device, snapshot, snapshotHref, mode = "" }) {
  return `<article class="screen-snapshot">${screenSnapshotContent({ device, snapshot, snapshotHref, mode, enhanced: true })}</article>`;
}
