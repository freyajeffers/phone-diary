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
 * @typedef {{package?: string, label?: string, seconds?: number|null,
 *   budgetSeconds?: number|null}} TopApp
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
 * The diagonal hatch both over-limit drawings use, as `<defs>` for one chart.
 *
 * A pattern is the one paint an attribute may carry (`fill="url(#…)"`), because it is a
 * reference rather than a colour the SVG grammar has to understand. Two charts on a page
 * therefore cannot share the id, which is why the caller names it.
 *
 * @param {string} id
 */
function hatchDefs(id) {
  return `<defs>
    <pattern id="${id}" width="6" height="6" patternUnits="userSpaceOnUse" patternTransform="rotate(45)">
      <line class="chart-hatch-line" x1="0" y1="0" x2="0" y2="6"/>
    </pattern>
  </defs>`;
}

/**
 * A semantic table: a caption that says what it is, column headers with scope, a row
 * header per day or app, and values that are already escaped HTML.
 *
 * The table is a disclosure, `open` by default, because it is the chart's accessible
 * twin rather than an appendix: a reader who cannot use the drawing needs it, and a
 * reader who can may still want the numbers without a scroll. It is open in the markup
 * instead of being opened by script for the same reason everything else here is
 * server-rendered — `default-src 'self'` allows no script — and a closed `<details>`
 * is removed from the accessibility tree in every browser, which would leave the
 * drawing as the only copy of a number. `@media print` forces it open and hides the
 * summary, so a printed page carries the figures whether or not someone had collapsed
 * them.
 *
 * @param {{caption: string, columns: string[], rows: Array<{label: string, cells: string[]}>}} opts
 */
function dataTable({ caption, columns, rows }) {
  const head = columns.map((column) => `<th scope="col">${escapeHtml(column)}</th>`).join("");
  // `data-label` is what the narrow-screen rule prints beside each cell when the table
  // becomes a list of cards: a four-column chart table at 360px is otherwise a sideways
  // drag that loses three cells while the reader looks at one. The label is the column
  // header, so the two cannot disagree — and the row header is column one, which is why
  // the cells start at the second name.
  const cellLabels = columns.slice(1);
  const body = rows
    .map(
      (row) =>
        `<tr><th scope="row">${row.label}</th>${row.cells
          .map((cell, index) => `<td data-label="${escapeHtml(cellLabels[index] ?? "")}">${cell}</td>`)
          .join("")}</tr>`,
    )
    .join("\n    ");
  return `<details class="chart-table" open>
  <summary>The numbers behind this chart</summary>
  <table class="chart-data table-cards">
  <caption>${escapeHtml(caption)}</caption>
  <thead><tr>${head}</tr></thead>
  <tbody>
    ${body}
  </tbody>
</table>
</details>`;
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
 * `budgetSeconds` draws the daily allowance as a dashed rule across the plot and hatches
 * the part of a bar that stands above it. The caller decides what that number means,
 * because only the caller knows the policy: on the stats page it is every app limit added
 * together, which is the most foreground time the limited apps can account for. Time in an
 * app with no limit sits above the line legitimately, so the note under the chart says so
 * in words rather than leaving a hatched bar to be read as a rule broken.
 *
 * @param {{id?: string, days?: ScreenDay[], caption?: string, budgetSeconds?: number}} [opts]
 */
export function dailyScreenTimeChart({
  id = "screen-time",
  days = [],
  caption = "Screen time by day",
  budgetSeconds = 0,
} = {}) {
  const chartId = slug(id);
  const budget = count(budgetSeconds);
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
  const peak = Math.max(...shown.filter((day) => day.reported).map((day) => day.seconds));
  // The axis includes the allowance: a reference line above the tallest bar is one a
  // reader can compare against, and one clipped at the top of the plot is a line the
  // chart claims not to have.
  const ceiling = minutesCeiling(Math.max(peak, budget));
  const layout = dayLayout(shown.length);
  const hatch = `${chartId}-hatch`;
  // Where the allowance sits, in plot units, so the hatch always starts exactly on the rule.
  const budgetUnits = budget > 0 ? Math.round((budget / ceiling) * PLOT_HEIGHT) : 0;
  const overLimit = budget > 0 ? shown.filter((day) => day.reported && day.seconds > budget) : [];

  const marks = shown
    .map((day, index) => {
      const x = Math.round(PLOT_LEFT + layout.slot * index + (layout.slot - layout.barWidth) / 2);
      if (!day.reported) {
        return `<line class="chart-gap" x1="${x}" y1="${BASELINE}" x2="${x + layout.barWidth}" y2="${BASELINE}"/>`;
      }
      const height = day.seconds > 0 ? Math.max(1, Math.round((day.seconds / ceiling) * PLOT_HEIGHT)) : 0;
      if (height === 0) return "";
      if (budget > 0 && day.seconds > budget) {
        // Two rects, not one: the allowed part stays solid and the part above the rule is
        // hatched, which is the same diagonal the two-series chart uses for "second
        // series" — a pattern a reader can still separate on a black-and-white print.
        const solid = Math.min(height, budgetUnits);
        const banded = height - solid;
        return [
          solid > 0
            ? `<rect class="chart-bar" x="${x}" y="${BASELINE - solid}" width="${layout.barWidth}" height="${solid}" rx="2"/>`
            : "",
          banded > 0
            ? `<rect class="chart-bar-pattern" fill="url(#${hatch})" x="${x}" y="${BASELINE - height}" ` +
              `width="${layout.barWidth}" height="${banded}"/>`
            : "",
        ]
          .filter(Boolean)
          .join("\n  ");
      }
      return `<rect class="chart-bar" x="${x}" y="${BASELINE - height}" width="${layout.barWidth}" height="${height}" rx="2"/>`;
    })
    .filter(Boolean)
    .join("\n  ");

  const budgetLine = budget > 0
    ? `<line class="chart-budget" x1="${PLOT_LEFT}" y1="${BASELINE - budgetUnits}" x2="${layout.right}" y2="${BASELINE - budgetUnits}"/>`
    : "";

  const busiest = reported.reduce((best, day) => (day.seconds > best.seconds ? day : best), reported[0]);
  const missing = shown.length - shown.filter((day) => day.reported).length;
  const spoken = [
    `Screen time on each of the last ${shown.length} ${shown.length === 1 ? "day" : "days"}, from 0 to ${duration(ceiling)}`,
    `the most was ${dayText(busiest.date)} at ${accessibleDuration(busiest.seconds).label}`,
  ];
  if (missing === 1) spoken.push(`one of the ${shown.length} days has no report`);
  if (missing > 1) spoken.push(`${missing} of the ${shown.length} days have no report`);
  if (budget > 0) {
    spoken.push(
      `a dashed line marks the daily allowance of ${duration(budget)}`,
      overLimit.length === 1
        ? `one day stands above it, hatched`
        : overLimit.length > 1
          ? `${overLimit.length} days stand above it, hatched`
          : "no day stands above it",
    );
  }

  const svg = `${svgOpen({ id: chartId, title: caption, desc: `${spoken.join("; ")}.`, width: layout.width })}
  ${budget > 0 && overLimit.length > 0 ? `${hatchDefs(hatch)}\n  ` : ""}${yAxis({ labels: [duration(0), duration(ceiling / 2), duration(ceiling)], right: layout.right })}
  ${budgetLine ? `${budgetLine}\n  ` : ""}${marks}
  ${dayLabels(shown, layout)}
</svg>`;

  // What the dashed line is, said in the page rather than left to a legend: a rule with no
  // label in a chart of a child's week is a puzzle, and a hatched bar with no sentence is
  // an accusation. The allowance is the limits' own arithmetic and nothing more.
  const budgetNote = budget > 0
    ? `<p class="meta chart-note">The dashed line is the allowance your app limits add up to: ${escapeHtml(duration(budget))} a day.${
        overLimit.length
          ? " The hatched part of a bar is time beyond it — foreground time in apps you have not limited sits there too, so it is not by itself a limit broken."
          : ""
      }</p>`
    : "";

  const rows = series.map((day) => ({
    label: dayCell(day.date),
    cells: [day.reported ? durationPair(day.seconds) : `<span class="meta">No report</span>`],
  }));

  const note = truncated
    ? `<p class="meta">The chart shows the most recent ${CHART_MAX_DAYS} days; the table lists all ${series.length}.</p>`
    : "";

  return `${drawable ? `${svg}\n${budgetNote}` : ""}${note}${dataTable({
    caption,
    columns: ["Day", "Screen time"],
    rows,
  })}`;
}

/**
 * Foreground time per app, as horizontal bars — the question "what is the phone being used
 * for" that a list of eight rows answers slowly and a row of bars answers at a glance.
 *
 * `apps[].budgetSeconds` is a *daily* limit, and this chart counts a window: comparing a
 * seven-day foreground total against one day's allowance would hatch an app that never
 * broke a rule, so the allowance is multiplied by `windowDays` and the column is labelled
 * with the window it belongs to. An app with no rule has no allowance and is never
 * hatched — "Unlimited" is a decision, not a budget of zero.
 *
 * @param {{id?: string, apps?: TopApp[], caption?: string, windowDays?: number}} [opts]
 */
export function topAppsChart({ id = "top-apps", apps = [], caption = "Most used apps", windowDays = 1 } = {}) {
  const chartId = slug(id);
  const days = Math.max(1, Math.round(Number(windowDays) || 1));
  const ROW = 26;
  const WIDTH = 372;
  const TRACK = 104;
  const TRACK_WIDTH = 184;
  const hatch = `${chartId}-hatch`;
  const rows = (Array.isArray(apps) ? apps : [])
    .map((app) => {
      const budget = count(app?.budgetSeconds) * days;
      return {
        label: String(app?.label || app?.package || "Unknown app"),
        package: String(app?.package ?? ""),
        seconds: count(app?.seconds),
        allowance: budget > 0 ? budget : 0,
      };
    })
    .filter((app) => app.seconds > 0)
    .sort((a, b) => b.seconds - a.seconds || a.label.localeCompare(b.label))
    .slice(0, 8);

  if (rows.length === 0) return emptyState("No app usage has been reported in this window yet.");

  const longest = rows[0].seconds;
  // The axis reaches every allowance, for the reason the screen-time chart's ceiling does:
  // a rule drawn past the end of a track is a rule the chart claims not to have, and an
  // app that stayed inside its limit is exactly the week a parent needs to see was fine.
  // Bars share that axis, so a generous limit compresses them — the value labels and the
  // table still carry every number at full resolution.
  const axis = rows.reduce((widest, app) => Math.max(widest, app.allowance), longest);
  const height = rows.length * ROW + 6;
  const widthOf = (/** @type {number} */ seconds) =>
    Math.max(2, Math.round((seconds / axis) * TRACK_WIDTH));

  const marks = rows
    .map((app, index) => {
      const y = index * ROW + 7;
      const barWidth = widthOf(app.seconds);
      const solid = app.allowance > 0 ? Math.min(barWidth, widthOf(app.allowance)) : barWidth;
      const banded = barWidth - solid;
      // The allowance is drawn even when the app stayed under it: a rule a reader can only
      // see once it is broken teaches nothing about the week that was fine.
      const allowanceTick = app.allowance > 0
        ? `<line class="chart-budget" x1="${TRACK + widthOf(app.allowance)}" x2="${TRACK + widthOf(app.allowance)}" y1="${y - 3}" y2="${y + 15}"/>`
        : "";
      // The figure sits clear of the track's end: an allowance at the axis edge draws a
      // tick exactly where the longest bar stops, and four units of air between a dashed
      // rule and the number reads as one crowded glyph at a phone's width.
      return `<text class="chart-label" x="0" y="${y + 10}">${escapeHtml(clip(app.label, 15))}</text>
  ${allowanceTick}<rect class="chart-bar" x="${TRACK}" y="${y}" width="${solid}" height="12" rx="2"/>${
    banded > 0 ? `\n  <rect class="chart-bar-pattern" fill="url(#${hatch})" x="${TRACK + solid}" y="${y}" width="${banded}" height="12"/>` : ""
  }
  <text class="chart-value" x="300" y="${y + 10}">${escapeHtml(duration(app.seconds))}</text>`;
    })
    .join("\n  ");

  const limited = rows.filter((app) => app.allowance > 0);
  const over = limited.filter((app) => app.seconds > app.allowance);
  const spoken = rows.map((app) => `${app.label} ${accessibleDuration(app.seconds).label}`).join(", ");
  // The description names the vocabulary only when the drawing uses it: a chart with no
  // rule and no hatch must not describe either.
  const allowanceSpoken = limited.length
    ? ` The dashed mark in a row is that app's allowance for the same ${days} ${days === 1 ? "day" : "days"}.` +
      (over.length ? " The part of a bar beyond it is hatched." : "")
    : "";

  const svg = `<svg class="chart-svg" viewBox="0 0 ${WIDTH} ${height}" role="img" aria-labelledby="${chartId}-title ${chartId}-desc">
  <title id="${chartId}-title">${escapeHtml(caption)}</title>
  <desc id="${chartId}-desc">${escapeHtml(`Foreground time per app: ${spoken}.${allowanceSpoken}`)}</desc>
  ${over.length ? `${hatchDefs(hatch)}\n  ` : ""}${marks}
</svg>`;

  const columns = limited.length ? ["App", "Foreground", "Allowed, this window", "Package"] : ["App", "Foreground", "Package"];
  const table = dataTable({
    caption,
    columns,
    rows: rows.map((app) => ({
      label: escapeHtml(app.label),
      cells: limited.length
        ? [
            durationPair(app.seconds),
            app.allowance > 0
              ? durationPair(app.allowance)
              : `<span class="meta">No limit</span>`,
            `<span class="meta">${escapeHtml(app.package)}</span>`,
          ]
        : [durationPair(app.seconds), `<span class="meta">${escapeHtml(app.package)}</span>`],
    })),
  });

  const note = over.length
    ? `<p class="meta chart-note">${over.length === 1
        ? `${escapeHtml(over[0].label)} used more than its limit allowed for this window, and the spare is hatched.`
        : `${over.length} apps used more than their limits allowed for this window; the spare is hatched.`}</p>`
    : "";

  return `${svg}\n${note}${table}`;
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

/** How many days the strip draws. A week is what a diary page is read against. */
export const INTENSITY_DAYS = 7;

/**
 * Seven days at a glance: one small bar per day, as tall as that day was busy.
 *
 * This is the diary's chart, and it exists because the diary is a long list with no shape
 * above it. Height carries the count rather than a colour ramp: a four-step colour scale
 * asks a reader to tell four hues apart, and the two lowest steps of one cannot clear the
 * 3:1 WCAG 1.4.11 asks of a graphical object at the same time. A tall bar and a short bar
 * need no legend and survive a black-and-white print.
 *
 * A day with nothing recorded is an outlined empty cell, so "the diary has nothing for
 * Tuesday" reads as an absence rather than as a very small Tuesday. The screen-time chart
 * uses a dashed tick for the same fact; at a cell's width that tick is three dots, so the
 * strip draws the slot itself.
 *
 * @param {{id?: string, days?: Array<{date: string, events?: number|null}>, caption?: string}} [opts]
 */
export function intensityStrip({ id = "intensity", days = [], caption = "How much was recorded" } = {}) {
  const chartId = slug(id);
  const series = (Array.isArray(days) ? days : [])
    .filter((day) => day && dateParts(day.date))
    .map((day) => ({ date: String(day.date), events: count(day.events) }));

  if (series.length === 0) return emptyState("Nothing has been recorded in this window yet.");

  const shown = series.slice(-INTENSITY_DAYS);
  const truncated = series.length > shown.length;
  const busiest = shown.reduce((best, day) => (day.events > best.events ? day : best), shown[0]);
  const drawable = busiest.events > 0;

  const CELL = 24;
  const GAP = 6;
  const PAD = 3;
  const BAR = 38;
  const LABEL = 16;
  const width = shown.length * (CELL + GAP) - GAP + PAD * 2;
  const height = PAD + BAR + LABEL;
  const baseline = PAD + BAR;

  const marks = shown
    .map((day, index) => {
      const x = PAD + index * (CELL + GAP);
      const parts = dateParts(day.date);
      const letter = parts ? WEEKDAYS[weekdayIndex(parts)].slice(0, 2) : "";
      const label = `<text class="chart-label" x="${x + CELL / 2}" y="${height - 3}" text-anchor="middle">${escapeHtml(letter)}</text>`;
      if (day.events <= 0) {
        // An outlined empty cell rather than a dashed rule: at this width a dashed rule is
        // three dots that read as punctuation, and "there is a slot here and nothing in it"
        // is exactly what an empty cell says.
        return `<rect class="chart-gap-cell" x="${x}" y="${baseline - 9}" width="${CELL}" height="9" rx="2"/>\n  ${label}`;
      }
      const bar = Math.max(2, Math.round((day.events / busiest.events) * BAR));
      return `<rect class="chart-bar" x="${x}" y="${baseline - bar}" width="${CELL}" height="${bar}" rx="3"/>\n  ${label}`;
    })
    .join("\n  ");

  const quiet = shown.filter((day) => day.events === 0).length;
  const spoken = [
    `How much was recorded on each of the last ${shown.length} ${shown.length === 1 ? "day" : "days"}, tallest is ${busiest.events} on ${dayText(busiest.date)}`,
  ];
  if (quiet === 1) spoken.push("one day has nothing recorded");
  if (quiet > 1) spoken.push(`${quiet} days have nothing recorded`);

  const svg = `<svg class="chart-svg chart-strip" viewBox="0 0 ${width} ${height}" role="img" aria-labelledby="${chartId}-title ${chartId}-desc">
  <title id="${chartId}-title">${escapeHtml(caption)}</title>
  <desc id="${chartId}-desc">${escapeHtml(`${spoken.join("; ")}.`)}</desc>
  ${marks}
</svg>`;

  const rows = series.map((day) => ({
    label: dayCell(day.date),
    cells: [
      day.events > 0
        ? escapeHtml(String(day.events))
        : `<span class="meta">Nothing recorded</span>`,
    ],
  }));

  const note = truncated
    ? `<p class="meta">The strip shows the most recent ${INTENSITY_DAYS} days; the table lists all ${series.length}.</p>`
    : "";

  return `${drawable ? `${svg}\n` : ""}${note}${dataTable({ caption, columns: ["Day", "Events recorded"], rows })}`;
}
