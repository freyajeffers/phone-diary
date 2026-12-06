// @ts-check
// Server-rendered SVG charts.
//
// A chart is a claim about a child's week, so every one here is drawn on the server from
// the same rows the page's tables are, with no client script: the CSP is
// `default-src 'self'` with `style-src 'self'`, so nothing below carries an inline
// `style=""`, an `<img src>` or an external reference. That constraint has one
// consequence worth spelling out, because it looks like an oversight:
//
//   an SVG presentation attribute cannot read a CSS custom property. `fill="var(--accent)"`
//   is parsed with SVG's own grammar, not CSS's, and every browser drops it. Colour
//   therefore arrives through a class (`.chart-bar` and friends, defined beside the rest of
//   the stylesheet in views.js) which resolves to a theme token, and the only paint values
//   written as attributes are `currentColor` and `url(#pattern)`.
//
// Two rules run through the whole module:
//
//   1. WCAG 1.4.1 — nothing asks a reader to tell two hues apart. The two-series chart
//      draws one series solid and the other hatched, and a legend names both; a day with
//      no report is a dashed mark rather than a short bar, so "no report" can never be
//      read as "almost zero".
//   2. A chart is never the only place its numbers exist. Each chart here is returned
//      beside a semantic <table> with a <caption> and <th scope>, because a picture of a
//      week is not a record of one — and a parent may be reading this on paper, in a
//      screen reader, or at 200% zoom.

import { accessibleDuration, duration, escapeHtml } from "./format.js";

/**
 * @typedef {{date: string, seconds?: number|null, reported?: boolean}} ScreenDay
 * @typedef {{date: string, appOpens?: number|null, notifications?: number|null,
 *   locations?: number|null, screenTexts?: number|null, events?: number|null}} RhythmDay
 * @typedef {{package?: string, label?: string, seconds?: number|null}} TopApp
 */

/** The widest window a chart draws. The table beside it still lists every day. */
export const CHART_MAX_DAYS = 31;

// Wide enough for the longest y-axis label the ladder can produce ("12h 30m") at the
// stylesheet's 10px: an axis label is right-aligned to this edge, and 34 units clipped the
// leading "1" off "1h 30m" — a ruler that silently reads "30m".
const PLOT_LEFT = 48;
const PLOT_RIGHT = 8;
const PLOT_TOP = 14;
const PLOT_HEIGHT = 112;
const PLOT_BOTTOM = 22;
const HEIGHT = PLOT_TOP + PLOT_HEIGHT + PLOT_BOTTOM;
const BASELINE = PLOT_TOP + PLOT_HEIGHT;
const MIN_WIDTH = 320;
const SLOT = 26;

const WEEKDAYS = ["Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"];
const MONTHS = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];

// Axis tops from a ladder of readable durations, in minutes. A chart whose top is
// "1h 37m" tells a reader nothing the shape did not; one whose top is "2h" is a ruler.
const MINUTE_CEILINGS = [
  1, 2, 5, 10, 15, 20, 30, 45, 60, 90, 120, 180, 240, 300, 360, 420, 480, 540, 600, 720,
  840, 960, 1080, 1200, 1440,
];
const COUNT_CEILINGS = [
  4, 5, 10, 20, 25, 30, 40, 50, 60, 80, 100, 150, 200, 250, 300, 400, 500, 600, 800, 1000,
  1500, 2000, 2500, 3000, 4000, 5000, 10000,
];

/**
 * An id fragment. Two charts on one page cannot both own `#title`.
 *
 * @param {unknown} value
 */
function slug(value) {
  const text = String(value ?? "")
    .toLowerCase()
    .replace(/[^a-z0-9_-]+/g, "-")
    .replace(/^-+|-+$/g, "");
  return text || "chart";
}

/**
 * The calendar parts of a `YYYY-MM-DD` value.
 *
 * Parsed by hand rather than through `new Date("2026-11-16")`, which is UTC midnight and
 * then printed in the server's zone — a date west of UTC would come back as the day before
 * and label Tuesday's bar "Mon".
 *
 * @param {unknown} iso
 * @returns {{year: number, month: number, day: number}|null}
 */
function dateParts(iso) {
  const match = /^(\d{4})-(\d{2})-(\d{2})/.exec(String(iso ?? ""));
  if (!match) return null;
  return { year: Number(match[1]), month: Number(match[2]), day: Number(match[3]) };
}

/** @param {{year: number, month: number, day: number}} parts */
function weekdayIndex(parts) {
  return new Date(Date.UTC(parts.year, parts.month - 1, parts.day)).getUTCDay();
}

/**
 * "Mon 16 Nov" — one spelling for the chart label, the table cell and the spoken
 * description, so the three cannot name different days.
 *
 * @param {unknown} iso
 */
function dayText(iso) {
  const parts = dateParts(iso);
  if (!parts) return String(iso ?? "");
  return `${WEEKDAYS[weekdayIndex(parts)]} ${parts.day} ${MONTHS[parts.month - 1]}`;
}

/**
 * The table's day cell: a `<time datetime>` when the value is a date, the words alone
 * otherwise.
 *
 * @param {unknown} iso
 */
function dayCell(iso) {
  const text = escapeHtml(dayText(iso));
  return dateParts(iso) ? `<time datetime="${escapeHtml(String(iso))}">${text}</time>` : text;
}

/**
 * A duration as the figure a parent scans, with its spoken twin beside it — the same pair
 * the diary's timeline uses, so "1h 5m" is never read aloud as "one h five m".
 *
 * @param {number} seconds
 */
function durationPair(seconds) {
  const shown = accessibleDuration(seconds);
  return `<span aria-hidden="true">${escapeHtml(shown.text)}</span>` +
    `<span class="sr-only">${escapeHtml(shown.label)}</span>`;
}

/** @param {unknown} value */
function count(value) {
  const number = Number(value);
  return Number.isFinite(number) && number > 0 ? Math.round(number) : 0;
}

/** @param {unknown} value */
function has(value) {
  return value !== null && value !== undefined;
}

/**
 * Shorten a label for the drawing only. The table beside it always carries the full name.
 *
 * @param {unknown} text
 * @param {number} max
 */
function clip(text, max) {
  const value = String(text ?? "");
  if (value.length <= max) return value;
  return `${value.slice(0, max - 1).trimEnd()}…`;
}

/**
 * The axis top for screen time, in seconds, from the readable minute ladder.
 *
 * @param {unknown} seconds
 */
function minutesCeiling(seconds) {
  const minutes = Math.ceil(count(seconds) / 60);
  const step = MINUTE_CEILINGS.find((candidate) => candidate >= minutes);
  return (step ?? MINUTE_CEILINGS[MINUTE_CEILINGS.length - 1]) * 60;
}

/**
 * The axis top for a count.
 *
 * @param {unknown} max
 */
function eventsCeiling(max) {
  const step = COUNT_CEILINGS.find((candidate) => candidate >= count(max));
  return step ?? COUNT_CEILINGS[COUNT_CEILINGS.length - 1];
}

/**
 * How many pixels a window of `n` days gets.
 *
 * The width grows with the window rather than squeezing more bars into a fixed box: seven
 * days get 320 units (a phone shows it at roughly its natural size) and a month gets
 * wider, which the stylesheet scales down to the column it sits in.
 *
 * @param {number} n
 */
function dayLayout(n) {
  const width = Math.max(MIN_WIDTH, n * SLOT + PLOT_LEFT + PLOT_RIGHT);
  const plotWidth = width - PLOT_LEFT - PLOT_RIGHT;
  const slot = n > 0 ? plotWidth / n : plotWidth;
  return {
    width,
    plotWidth,
    slot,
    right: width - PLOT_RIGHT,
    barWidth: Math.max(3, Math.round(slot * 0.62)),
  };
}

/**
 * Three horizontal rules — none, half, top — each labelled with the value it stands for.
 *
 * @param {{labels: string[], right: number}} opts
 */
function yAxis({ labels, right }) {
  return labels
    .map((label, index) => {
      const y = BASELINE - Math.round((PLOT_HEIGHT * index) / (labels.length - 1));
      return `<line class="chart-grid" x1="${PLOT_LEFT}" y1="${y}" x2="${right}" y2="${y}"/>
  <text class="chart-label" x="${PLOT_LEFT - 4}" y="${y + 3}" text-anchor="end">${escapeHtml(label)}</text>`;
    })
    .join("\n  ");
}

/**
 * The dates under the bars, thinned so they never overlap.
 *
 * A short window names the weekday ("Mon"), because that is how a parent says it; a longer
 * one names the day of the month, and only every few bars, because thirty weekday initials
 * in a row is noise.
 *
 * @param {Array<{date: string}>} days
 * @param {{slot: number}} layout
 */
function dayLabels(days, layout) {
  const step = Math.max(1, Math.ceil(days.length / 7));
  return days
    .map((day, index) => {
      if (index % step !== 0 && index !== days.length - 1) return "";
      const parts = dateParts(day.date);
      if (!parts) return "";
      const text = days.length <= 10 ? WEEKDAYS[weekdayIndex(parts)] : String(parts.day);
      const x = Math.round(PLOT_LEFT + layout.slot * index + layout.slot / 2);
      return `<text class="chart-label" x="${x}" y="${BASELINE + 15}" text-anchor="middle">${escapeHtml(text)}</text>`;
    })
    .filter(Boolean)
    .join("\n  ");
}

/**
 * The opening of an accessible SVG: role, a name, a description, and the two ids that join
 * them to it.
 *
 * @param {{id: string, title: string, desc: string, width: number}} opts
 */
function svgOpen({ id, title, desc, width }) {
  return `<svg class="chart-svg" viewBox="0 0 ${width} ${HEIGHT}" role="img" aria-labelledby="${id}-title ${id}-desc">
  <title id="${id}-title">${escapeHtml(title)}</title>
  <desc id="${id}-desc">${escapeHtml(desc)}</desc>`;
}

/**
 * A semantic table: a caption that says what it is, column headers with scope, a row
 * header per day or app, and values that are already escaped HTML.
 *
 * @param {{caption: string, columns: string[], rows: Array<{label: string, cells: string[]}>}} opts
 */
function dataTable({ caption, columns, rows }) {
  const head = columns.map((column) => `<th scope="col">${escapeHtml(column)}</th>`).join("");
  const body = rows
    .map((row) => `<tr><th scope="row">${row.label}</th>${row.cells.map((cell) => `<td>${cell}</td>`).join("")}</tr>`)
    .join("\n    ");
  return `<table class="chart-data">
  <caption>${escapeHtml(caption)}</caption>
  <thead><tr>${head}</tr></thead>
  <tbody>
    ${body}
  </tbody>
</table>`;
}

/** @param {string} sentence */
function emptyState(sentence) {
  return `<p class="meta">${escapeHtml(sentence)}</p>`;
}

/**
 * Foreground time per day, as vertical bars.
 *
 * The one thing this chart is most careful about is the difference between "nothing was
 * reported" and "nothing was used". A day the phone never reported is a dashed mark on the
 * baseline and "No report" in the table; a day it reported zero minutes is "0m". Drawing
 * both as a short bar would turn "no phone data" into "hardly any screen time", which is
 * the opposite of what happened.
 *
 * @param {{id?: string, days?: ScreenDay[], caption?: string}} [opts]
 */
export function dailyScreenTimeChart({ id = "screen-time", days = [], caption = "Screen time by day" } = {}) {
  const chartId = slug(id);
  const series = (Array.isArray(days) ? days : [])
    .filter((day) => day && dateParts(day.date))
    .map((day) => ({
      date: String(day.date),
      seconds: count(day.seconds),
      reported: day.reported === undefined ? has(day.seconds) : Boolean(day.reported),
    }));

  const reported = series.filter((day) => day.reported);
  if (reported.length === 0) return emptyState("No screen time has been reported in this window yet.");

  // A phone that reported a day and was never picked up has a figure — zero — and the table
  // says so. A frame of axes with nothing in it would say less than the table already does,
  // so the drawing only happens when there is a bar to draw.
  const drawable = reported.some((day) => day.seconds > 0);

  // The chart draws the recent tail; the table lists every day it was given. Thirty-one
  // bars is the most a phone can show at a readable width, and a parent who asked for
  // ninety days still gets ninety rows of numbers underneath.
  const shown = series.slice(-CHART_MAX_DAYS);
  const truncated = series.length > shown.length;
  const ceiling = minutesCeiling(Math.max(...shown.filter((day) => day.reported).map((day) => day.seconds)));
  const layout = dayLayout(shown.length);

  const marks = shown
    .map((day, index) => {
      const x = Math.round(PLOT_LEFT + layout.slot * index + (layout.slot - layout.barWidth) / 2);
      if (!day.reported) {
        return `<line class="chart-gap" x1="${x}" y1="${BASELINE}" x2="${x + layout.barWidth}" y2="${BASELINE}"/>`;
      }
      const height = day.seconds > 0 ? Math.max(1, Math.round((day.seconds / ceiling) * PLOT_HEIGHT)) : 0;
      if (height === 0) return "";
      return `<rect class="chart-bar" x="${x}" y="${BASELINE - height}" width="${layout.barWidth}" height="${height}" rx="2"/>`;
    })
    .filter(Boolean)
    .join("\n  ");

  const busiest = reported.reduce((best, day) => (day.seconds > best.seconds ? day : best), reported[0]);
  const missing = shown.length - shown.filter((day) => day.reported).length;
  const spoken = [
    `Screen time on each of the last ${shown.length} ${shown.length === 1 ? "day" : "days"}, from 0 to ${duration(ceiling)}`,
    `the most was ${dayText(busiest.date)} at ${accessibleDuration(busiest.seconds).label}`,
  ];
  if (missing === 1) spoken.push(`one of the ${shown.length} days has no report`);
  if (missing > 1) spoken.push(`${missing} of the ${shown.length} days have no report`);

  const svg = `${svgOpen({ id: chartId, title: caption, desc: `${spoken.join("; ")}.`, width: layout.width })}
  ${yAxis({ labels: [duration(0), duration(ceiling / 2), duration(ceiling)], right: layout.right })}
  ${marks}
  ${dayLabels(shown, layout)}
</svg>`;

  const rows = series.map((day) => ({
    label: dayCell(day.date),
    cells: [day.reported ? durationPair(day.seconds) : `<span class="meta">No report</span>`],
  }));

  const note = truncated
    ? `<p class="meta">The chart shows the most recent ${CHART_MAX_DAYS} days; the table lists all ${series.length}.</p>`
    : "";

  return `${drawable ? `${svg}\n` : ""}${note}${dataTable({ caption, columns: ["Day", "Screen time"], rows })}`;
}

/**
 * Foreground time per app, as horizontal bars — the question "what is the phone being used
 * for" that a list of eight rows answers slowly and a row of bars answers at a glance.
 *
 * @param {{id?: string, apps?: TopApp[], caption?: string}} [opts]
 */
export function topAppsChart({ id = "top-apps", apps = [], caption = "Most used apps" } = {}) {
  const chartId = slug(id);
  const ROW = 26;
  const WIDTH = 372;
  const rows = (Array.isArray(apps) ? apps : [])
    .map((app) => ({
      label: String(app?.label || app?.package || "Unknown app"),
      package: String(app?.package ?? ""),
      seconds: count(app?.seconds),
    }))
    .filter((app) => app.seconds > 0)
    .sort((a, b) => b.seconds - a.seconds || a.label.localeCompare(b.label))
    .slice(0, 8);

  if (rows.length === 0) return emptyState("No app usage has been reported in this window yet.");

  const longest = rows[0].seconds;
  const height = rows.length * ROW + 6;
  const marks = rows
    .map((app, index) => {
      const y = index * ROW + 7;
      const width = Math.max(2, Math.round((app.seconds / longest) * 184));
      return `<text class="chart-label" x="0" y="${y + 10}">${escapeHtml(clip(app.label, 15))}</text>
  <rect class="chart-bar" x="104" y="${y}" width="${width}" height="12" rx="2"/>
  <text class="chart-value" x="292" y="${y + 10}">${escapeHtml(duration(app.seconds))}</text>`;
    })
    .join("\n  ");

  const spoken = rows.map((app) => `${app.label} ${accessibleDuration(app.seconds).label}`).join(", ");
  const svg = `<svg class="chart-svg" viewBox="0 0 ${WIDTH} ${height}" role="img" aria-labelledby="${chartId}-title ${chartId}-desc">
  <title id="${chartId}-title">${escapeHtml(caption)}</title>
  <desc id="${chartId}-desc">${escapeHtml(`Foreground time per app: ${spoken}.`)}</desc>
  ${marks}
</svg>`;

  const table = dataTable({
    caption,
    columns: ["App", "Foreground", "Package"],
    rows: rows.map((app) => ({
      label: escapeHtml(app.label),
      cells: [durationPair(app.seconds), `<span class="meta">${escapeHtml(app.package)}</span>`],
    })),
  });

  return `${svg}\n${table}`;
}

/**
 * The week's shape: how many times apps were opened and how many notifications arrived,
 * day by day, as one stacked column per day.
 *
 * Two series in one column is exactly the case WCAG 1.4.1 is about, so the second series
 * is hatched rather than merely a different colour, and the legend says which is which in
 * words. The pattern lives in `<defs>` and is referenced by `url(#…)`, which is the one
 * paint value an attribute may carry.
 *
 * @param {{id?: string, days?: RhythmDay[], caption?: string}} [opts]
 */
export function rhythmChart({ id = "rhythm", days = [], caption = "Recorded events by day" } = {}) {
  const chartId = slug(id);
  const series = (Array.isArray(days) ? days : [])
    .filter((day) => day && dateParts(day.date))
    .map((day) => ({
      date: String(day.date),
      appOpens: count(day.appOpens),
      notifications: count(day.notifications),
      locations: count(day.locations),
      screenTexts: count(day.screenTexts),
      events: count(day.events),
    }));

  const activity = series.some((day) => day.events > 0 || day.appOpens > 0 || day.notifications > 0);
  if (!activity) return emptyState("Nothing has been recorded in this window yet.");

  const shown = series.slice(-CHART_MAX_DAYS);
  const truncated = series.length > shown.length;
  // A week where nothing was opened and no notification arrived still has events in it
  // (screens switching on, a location sample), and a stack of zero-height columns would
  // say the opposite. The table below is the record; the drawing is drawn only when there
  // is a shape to draw.
  const drawable = series.some((day) => day.appOpens + day.notifications > 0);
  const ceiling = eventsCeiling(Math.max(...shown.map((day) => day.appOpens + day.notifications)));
  const layout = dayLayout(shown.length);
  const hatch = `${chartId}-hatch`;

  const marks = shown
    .map((day, index) => {
      const x = Math.round(PLOT_LEFT + layout.slot * index + (layout.slot - layout.barWidth) / 2);
      const opens = Math.round((day.appOpens / ceiling) * PLOT_HEIGHT);
      const notices = Math.round((day.notifications / ceiling) * PLOT_HEIGHT);
      const parts = [];
      if (opens > 0) {
        parts.push(
          `<rect class="chart-bar" x="${x}" y="${BASELINE - opens}" width="${layout.barWidth}" height="${opens}"/>`,
        );
      }
      if (notices > 0) {
        parts.push(
          `<rect class="chart-bar-pattern" fill="url(#${hatch})" x="${x}" y="${BASELINE - opens - notices}" ` +
            `width="${layout.barWidth}" height="${notices}"/>`,
        );
      }
      if (parts.length === 0) {
        return `<line class="chart-gap" x1="${x}" y1="${BASELINE}" x2="${x + layout.barWidth}" y2="${BASELINE}"/>`;
      }
      return parts.join("\n  ");
    })
    .join("\n  ");

  const busiest = shown.reduce(
    (best, day) => (day.appOpens + day.notifications > best.appOpens + best.notifications ? day : best),
    shown[0],
  );
  const spoken = [
    `Each column is one day, from 0 to ${ceiling} app opens and notifications together: opens in solid colour, notifications in diagonal hatching`,
    `the busiest was ${dayText(busiest.date)} with ${busiest.appOpens} opens and ${busiest.notifications} notifications`,
  ];

  const svg = `${svgOpen({ id: chartId, title: caption, desc: `${spoken.join("; ")}.`, width: layout.width })}
  <defs>
    <pattern id="${hatch}" width="6" height="6" patternUnits="userSpaceOnUse" patternTransform="rotate(45)">
      <line class="chart-hatch-line" x1="0" y1="0" x2="0" y2="6"/>
    </pattern>
  </defs>
  ${yAxis({ labels: ["0", String(Math.round(ceiling / 2)), String(ceiling)], right: layout.right })}
  ${marks}
  ${dayLabels(shown, layout)}
</svg>`;

  // The key is HTML, not part of the drawing: a screen reader hears it as text instead of
  // as three unnamed images.
  const legend = `<p class="chart-legend">
  <span class="chart-key"><svg class="chart-key-svg" viewBox="0 0 12 12" aria-hidden="true" focusable="false"><rect class="chart-bar" width="12" height="12"/></svg> App opens</span>
  <span class="chart-key"><svg class="chart-key-svg" viewBox="0 0 12 12" aria-hidden="true" focusable="false"><rect class="chart-bar-pattern" fill="url(#${hatch})" width="12" height="12"/></svg> Notifications</span>
</p>`;

  const busiestEvents = Math.max(...series.map((day) => day.events), 1);
  // Days with nothing recorded are left out of the table the way the server leaves them
  // out of its rows: the chart's axis keeps them so a gap is visible, and a table of
  // ninety zero rows would bury the days that have something in them.
  const table = dataTable({
    caption,
    columns: ["Day", "App opens", "Notifications", "Locations and screen text", "Events"],
    rows: series
      .filter((day) => day.events > 0 || day.appOpens > 0 || day.notifications > 0)
      .map((day) => {
        const extras = [];
        if (day.locations > 0) extras.push(`${day.locations} ${day.locations === 1 ? "location" : "locations"}`);
        if (day.screenTexts > 0) {
          extras.push(`${day.screenTexts} screen ${day.screenTexts === 1 ? "text" : "texts"}`);
        }
        return {
          label: dayCell(day.date),
          cells: [
            escapeHtml(String(day.appOpens)),
            escapeHtml(String(day.notifications)),
            extras.length ? `<span class="meta">${escapeHtml(extras.join(" · "))}</span>` : `<span class="meta">—</span>`,
            `${escapeHtml(String(day.events))}${eventBar(day.events, busiestEvents)}`,
          ],
        };
      }),
  });

  const note = truncated
    ? `<p class="meta">The chart shows the most recent ${CHART_MAX_DAYS} days; the table lists every day that recorded something.</p>`
    : "";

  return `${drawable ? `${svg}\n${legend}\n` : ""}${note}${table}`;
}

/**
 * The inline bar inside the by-day table.
 *
 * A CSP of `style-src 'self'` refuses an inline width, so the width is a class from the
 * fixed five-percent ladder the stylesheet already carries. The bar repeats the number in
 * the same cell and is therefore decoration, not information: a screen reader gets the
 * figure and skips the rectangle.
 *
 * @param {number} value
 * @param {number} max
 */
function eventBar(value, max) {
  const percent = max > 0 ? Math.min(100, Math.round((value / max) * 100)) : 0;
  const step = Math.round(percent / 5) * 5;
  return `<div class="meter w${step}" aria-hidden="true"></div>`;
}
