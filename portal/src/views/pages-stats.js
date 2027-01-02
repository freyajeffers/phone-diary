// @ts-check
// Statistics and the diary.

import { t, tp } from "../i18n/index.js";
import { dailyScreenTimeChart, rhythmChart, topAppsChart } from "../lib/charts.js";
import { intensityStrip } from "../lib/intensity-strip.js";
import {
  activityTimeline,
  dayNavigation,
  groupByDay,
  pageHref,
  pager,
  searchSection,
  snapshotModal,
  timeZoneBadge,
  typeChips,
} from "../lib/diary-view.js";
import { emptyState } from "../lib/empty-state.js";
import { escapeHtml, relativeTime } from "../lib/format.js";
import { packageDisplayLabel } from "../lib/usage.js";
import { demoNavigation, deviceNavigation } from "./frame.js";
import { appBudgets } from "./policy-fields.js";

/**
 * One phone's figures, in the order a parent asks the questions: is it working, how much
 * was it used, what was it doing, and what kind of thing was recorded.
 *
 * Two sources, because they answer different questions and neither can stand in for the
 * other: `rpc_device_stats_v1` counts recorded events, and a day's foreground minutes are
 * `usage_buckets` summed per local date. The route walks the calendar once (in the phone's
 * own zone) and hands that series in as `screenTime`, so the charts share one axis — and so
 * "the phone reported nothing that day" is a different mark from "the phone reported zero".
 *
 * @param {{device: any, stats: any, family: any, email?: string, days?: number, demo?: boolean,
 *   screenTime?: Array<{date: string, seconds?: number|null, reported?: boolean}>,
 *   revision?: any}} opts
 */
export function statsPage({ device, stats, family, email, days = 7, demo = false, screenTime = [], revision = null }) {
  const daily = Array.isArray(stats?.daily) ? stats.daily : [];
  // What the policy allows, in the only shape it has: one daily budget per app. Added
  // together that is the most foreground time the limited apps can account for, which is
  // the one reference line a chart of *total* screen time can draw without lying — time in
  // an app with no limit sits above it, and the note under the chart says so.
  const budgets = appBudgets(revision);
  const dailyAllowance = [...budgets.values()].reduce((total, seconds) => total + seconds, 0);
  const mix = stats?.mix ?? {};
  // A phone that has not reported its app inventory (or a package visibility rule that hid
  // it) leaves `label` null, and the old table printed "com.android.chrome" at a parent.
  // prettifyPackage() is what every other surface uses to turn a bundle id into a name;
  // the drawing then has something short enough to fit beside its bar.
  const top = (Array.isArray(stats?.top_apps) ? stats.top_apps : []).map((/** @type {any} */ app) => ({
    ...app,
    label: packageDisplayLabel(app?.package, app?.label),
  }));
  const health = stats?.health ?? {};

  // One day axis for the whole page. The screen-time series has already walked every day in
  // the window, so it is the axis when the route supplied one; a caller that did not (a
  // test, the demo) gets the days the stats RPC itself returned.
  /** @type {Array<{date: string, seconds?: number|null, reported?: boolean}>} */
  const screen = Array.isArray(screenTime) ? screenTime : [];
  /** @type {string[]} */
  const axis = screen.length > 0
    ? screen.map((day) => String(day.date))
    : daily.map((row) => String(row.local_date)).sort();
  const byDate = new Map(daily.map((row) => [String(row.local_date), row]));
  const rhythm = axis.map((/** @type {string} */ date) => {
    const row = byDate.get(date) ?? {};
    return {
      date,
      appOpens: row.app_opens,
      notifications: row.notifications,
      locations: row.locations,
      screenTexts: row.screen_texts,
      events: row.events,
    };
  });

  const lastEvent = health.last_event_at
    ? `${escapeHtml(relativeTime(health.last_event_at))} (${escapeHtml(String(health.last_event_at).slice(0, 16).replace("T", " "))})`
    : t("stats.never");

  return `
<h1 id="stats">${t("stats.heading", { device: escapeHtml(device.nickname), days: String(days) })}</h1>
${demo ? demoNavigation() : deviceNavigation(family, device, "stats")}
<p class="lede">${t("body.w11b.pages-stats.1")}</p>

<h2>${t("stats.health.heading")}</h2>
<table><tbody>
  <tr><th>${t("stats.health.lastEvent")}</th><td>${lastEvent}</td></tr>
  <tr><th>${t("stats.health.lastSync")}</th><td>${health.last_sync_at ? escapeHtml(relativeTime(health.last_sync_at)) : t("stats.never")}</td></tr>
  <tr><th>${t("stats.health.screenTextCaptured")}</th><td>${escapeHtml(String(health.screen_texts ?? 0))}</td></tr>
  <tr><th>${t("body.w11b.pages-stats.2")}</th><td>${escapeHtml(String(health.blocked_apps ?? 0))}</td></tr>
  <tr><th>${t("body.w11b.pages-stats.3")}</th><td>${escapeHtml(String(health.unembedded ?? 0))}</td></tr>
</tbody></table>
<p class="meta">${t("stats.health.timezoneLine", { tz: escapeHtml(stats?.timezone ?? t("stats.unknown")) })}</p>

<h2>${t("stats.screenTime.heading")}</h2>
<p class="lede">${t("body.w11b.pages-stats.4")}</p>
${dailyScreenTimeChart({
    id: "screen-time",
    days: screen,
    caption: t("stats.screenTime.caption", { days: String(days) }),
    budgetSeconds: dailyAllowance,
  })}

<h2>${t("stats.byDay.heading")}</h2>
<p class="lede">${t("body.w11b.pages-stats.5")}</p>
${rhythmChart({ id: "rhythm", days: rhythm, caption: t("stats.byDay.caption") })}

<h2>${t("stats.whatKind.heading")}</h2>
<table><tbody>
  ${Object.entries({
    notifications: t("stats.kind.notifications"),
    app_opens: t("stats.kind.appOpens"),
    app_changes: t("stats.kind.appChanges"),
    locations: t("stats.kind.locations"),
    screen_texts: t("stats.kind.screenTexts"),
    other: t("stats.kind.other"),
  })
    .map(([key, label]) => `<tr><th>${escapeHtml(label)}</th><td>${escapeHtml(String(mix[key] ?? 0))}</td></tr>`)
    .join("")}
</tbody></table>

<h2>${t("stats.mostUsed.heading")}</h2>
<p class="lede">${t("body.w11b.pages-stats.6")}</p>
${topAppsChart({
    id: "top-apps",
    apps: top.map((app) => ({ ...app, budgetSeconds: budgets.get(String(app.package ?? "")) ?? 0 })),
    caption: t("stats.mostUsed.caption"),
    // A budget is daily and this chart sums the window: multiplying is the difference
    // between "this app broke its limit" and "this app exists for seven days".
    windowDays: days,
  })}

<h2>${t("stats.export.heading")}</h2>
<p class="meta">${t("body.w11b.pages-stats.7")}</p>
${demo
      // A download of invented data would be a file a parent could mistake for a record of
      // a real child, and both links were a redirect to sign-in anyway.
      ? `<p class="meta">${t("stats.export.demoNote")}</p>`
      : `<div class="take-copy">
  <ul class="export-notes">
    <li>${t("stats.export.noteUnredacted", { lead: `<strong>${t("stats.export.noteUnredactedLead")}</strong>` })}</li>
    <li>${t("stats.export.noteBlocked", { lead: `<strong>${t("stats.export.noteBlockedLead")}</strong>` })}</li>
    <li>${t("stats.export.noteConsent", { lead: `<strong>${t("stats.export.noteConsentLead")}</strong>` })}</li>
  </ul>
  <p class="row export-actions">
    <a class="button secondary" href="/f/${family.id}/devices/${device.id}/export?format=json" download>${t("stats.export.jsonButton")}</a>
    <a class="button secondary" href="/f/${family.id}/devices/${device.id}/export?format=csv" download>${t("stats.export.csvButton")}</a>
  </p>
</div>`}`;
}

/**
 * One page of a diary.
 *
 * The search box is always on the page — including on an empty diary and on a
 * search that matched nothing — because a search box that only appears after a
 * result exists is a box nobody can use to produce one.
 *
 * Paging is server-rendered: `?page=` is a URL, the links are anchors, and only
 * one list is paged at a time. While a search is running the page number belongs
 * to the results, since those are what the parent is reading; the entries below
 * stay on their first page rather than answering a page number nobody aimed at
 * them.
 *
 * @param {{device: any, entries: any[], family: any, email?: string, csrf?: string,
 *   activity?: any[], page?: number, entriesHasNext?: boolean, timeZone?: string,
 *   week?: Array<{date: string, events?: number|null}>, type?: string,
 *   search?: null | {q: string, results?: any[], total?: number, described?: string,
 *     unknown?: string[], mode?: string, degraded?: boolean, page?: number,
 *     pageSize?: number, recovery?: {label: string, q: string}[],
 *     filters?: {token: string, label: string, q: string}[]}}} params
 */
export function diaryPage({
  device,
  entries,
  family,
  email,
  csrf,
  activity = [],
  search = null,
  page = 1,
  entriesHasNext = false,
  timeZone = "UTC",
  week = [],
  type = "",
  day = "",
}) {
  const currentPage = Number.isSafeInteger(Number(page)) && Number(page) >= 1 ? Number(page) : 1;
  const diaryPath = `/f/${family.id}/devices/${device.id}/diary`;
  const heading = `<h1>${t("diary.heading", { device: escapeHtml(device.nickname) })}</h1>
${deviceNavigation(family, device, "diary")}
${timeZoneBadge(timeZone)}
${dayNavigation({ action: diaryPath, day, type, q: search?.q ?? "", timeZone })}`;

  // The week above the list: seven bars, so the page a parent scrolls has a shape before
  // it has a first sentence. It is drawn only when the route could count the days — a
  // caller without counts (a test, a fragment) gets the page it always got, rather than an
  // empty frame claiming nothing was recorded.
  const weekStrip = Array.isArray(week) && week.length > 0
    ? `<h2>${t("diary.thisWeek.heading")}</h2>${intensityStrip({
        id: "diary-week",
        days: week,
        caption: t("diary.thisWeek.caption", { days: String(week.length) }),
      })}`
    : "";

  const timeline = `<h2>${t("diary.whatHappened.heading")}</h2>${activityTimeline(activity, { familyId: family.id, deviceId: device.id, timeZone })}`;
  const chips = typeChips({ action: diaryPath, q: search?.q ?? "", type, day });
  const searchHtml = searchSection({
    ...(search ?? {}),
    action: diaryPath,
    type,
    day,
    familyId: family.id,
    deviceId: device.id,
  });

  const entriesPager = search
    ? ""
    : pager({
        label: t("diary.pager.label"),
        page: currentPage,
        hasPrev: currentPage > 1,
        hasNext: Boolean(entriesHasNext),
        prevHref: pageHref(diaryPath, { page: currentPage - 1, type, day }),
        nextHref: pageHref(diaryPath, { page: currentPage + 1, type, day }),
        prevLabel: t("diary.pager.newer"),
        nextLabel: t("diary.pager.older"),
      });

  if (!entries || entries.length === 0) {
    // A page past the end is not an empty diary: saying "no entries yet" there
    // would tell a parent her child's phone had recorded nothing, which is a
    // different and alarming claim from "this link is out of date".
    const notice = currentPage > 1 && !search
      ? `<div class="notice" role="status">${t("diary.empty.pastEnd", {
          lead: `<strong>${t("body.w11b.pages-stats.8")}</strong>`,
          link: `<a href="${escapeHtml(pageHref(diaryPath, { type }))}">${t("body.w11b.pages-stats.9")}</a>`,
        })}</div>`
      : emptyState({
          illustration: "quiet_day",
          html: `<div class="notice" role="status">${t("diary.empty.noEntries", {
            lead: `<strong>${t("body.w11b.pages-stats.10")}</strong>`,
            link: `<a href="/f/${family.id}/devices/${device.id}/policy/advanced">${t("diary.empty.collectionSettingsLink")}</a>`,
          })}</div>`,
        });
    return `
${heading}
${weekStrip}
${timeline}
${searchHtml}
${chips}
${notice}
${entriesPager}
${snapshotModal()}`;
  }

  const renderEntryCard = (entry) => {
    const latest = entry.latest ?? {};
    const title = latest.title ? escapeHtml(latest.title) : escapeHtml(entry.package ?? "");
    const body = latest.text ?? latest.big_text ?? null;
    const meta = [
      entry.package,
      entry.group_key ? t("diary.entry.group", { key: String(entry.group_key) }) : null,
      entry.category,
      latest.channel_id,
      entry.updates > 1 ? tp("diary.entry.updates", entry.updates) : null,
    ]
      .filter(Boolean)
      .map((part) => escapeHtml(String(part)))
      .join(" · ");

    const details = Object.entries(latest)
      .filter(([key]) => !["title", "text", "big_text", "sub_text"].includes(key))
      .map(
        ([key, value]) =>
          `<tr><th>${escapeHtml(key)}</th><td>${escapeHtml(String(value ?? ""))}</td></tr>`,
      )
      .join("");

    return `<article class="card">
  <h2>${title}</h2>
  ${body ? `<p>${escapeHtml(body)}</p>` : `<p class="meta">${t("diary.entry.noTextConsent")}</p>`}
  ${latest.big_text && latest.big_text !== latest.text ? `<p class="meta">${escapeHtml(latest.big_text)}</p>` : ""}
  <p class="meta">${meta}</p>
  <p class="meta"><time datetime="${escapeHtml(entry.latest_at ?? "")}">${escapeHtml(relativeTime(entry.latest_at))}</time></p>
  <details><summary class="meta">${t("diary.entry.allFields")}</summary><table><tbody>${details}</tbody></table></details>
</article>`;
  };

  const rows = groupByDay(entries, (entry) => entry.latest_at, timeZone)
    .map((group) => {
      const dayHeader = group.day !== "unknown"
        ? `<h3 class="diary-day-heading">${escapeHtml(group.label)}</h3>`
        : "";
      return `${dayHeader}${group.items.map(renderEntryCard).join("")}`;
    })
    .join("");

  return `
${heading}
${weekStrip}
${timeline}
${searchHtml}
${chips}
<p class="lede">${t("body.w11b.pages-stats.13")}</p>
<div class="cards">${rows}</div>
${entriesPager}
${snapshotModal()}`;
}
