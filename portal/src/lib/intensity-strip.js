// @ts-check
// The diary's small, seven-day intensity strip.
//
// This is deliberately separate from charts.js. The stats surface has exactly three named
// chart renderers: daily screen time, by-day rhythm, and top apps. The diary's compact strip
// is a different page-specific summary and keeping it here makes that public contract clear.

import { escapeHtml } from "./format.js";

const WEEKDAYS = ["Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"];
const MONTHS = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];

/** @param {unknown} value */
function count(value) {
  const number = Number(value);
  return Number.isFinite(number) && number > 0 ? Math.round(number) : 0;
}

/** @param {unknown} iso */
function dateParts(iso) {
  const match = /^(\d{4})-(\d{2})-(\d{2})/.exec(String(iso ?? ""));
  if (!match) return null;
  return { year: Number(match[1]), month: Number(match[2]), day: Number(match[3]) };
}

/** @param {{year: number, month: number, day: number}} parts */
function weekdayIndex(parts) {
  return new Date(Date.UTC(parts.year, parts.month - 1, parts.day)).getUTCDay();
}

/** @param {unknown} iso */
function dayText(iso) {
  const parts = dateParts(iso);
  if (!parts) return String(iso ?? "");
  return `${WEEKDAYS[weekdayIndex(parts)]} ${parts.day} ${MONTHS[parts.month - 1]}`;
}

/** @param {unknown} iso */
function dayCell(iso) {
  const text = escapeHtml(dayText(iso));
  return dateParts(iso) ? `<time datetime="${escapeHtml(String(iso))}">${text}</time>` : text;
}

/** @param {string} sentence */
function emptyState(sentence) {
  return `<p class="meta">${escapeHtml(sentence)}</p>`;
}

/**
 * A semantic table paired with the strip. Labels are escaped here; row labels and cell
 * values are produced by this module and are already safe HTML fragments.
 *
 * @param {{caption: string, columns: string[], rows: Array<{label: string, cells: string[]}>}} opts
 */
function dataTable({ caption, columns, rows }) {
  const head = columns.map((column) => `<th scope="col">${escapeHtml(column)}</th>`).join("");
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

/** How many days the strip draws. A week is what a diary page is read against. */
export const INTENSITY_DAYS = 7;

/**
 * Seven days at a glance: one small bar per day, as tall as that day was busy.
 *
 * Height carries the count rather than a colour ramp: a four-step colour scale asks a reader
 * to tell four hues apart, while a tall bar and a short bar need no legend and survive a
 * black-and-white print. A day with nothing recorded is an outlined empty cell, so its
 * absence is not confused with a very small value.
 *
 * @param {{id?: string, days?: Array<{date: string, events?: number|null}>, caption?: string}} [opts]
 */
export function intensityStrip({ id = "intensity", days = [], caption = "How much was recorded" } = {}) {
  const chartId = String(id ?? "intensity")
    .toLowerCase()
    .replace(/[^a-z0-9_-]+/g, "-")
    .replace(/^-+|-+$/g, "") || "chart";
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
