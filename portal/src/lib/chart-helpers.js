// @ts-check
// Shared calendar, count, and accessible table helpers for server-rendered charts.
//
// Both `charts.js` (the stats page's three renderers) and `intensity-strip.js` (the
// diary's compact seven-day strip) format calendar dates, normalise counts, and pair
// every drawing with a semantic `<details>` table. Keeping these helpers in one sibling
// module avoids drift between the two chart modules while keeping their public exports
// separate.

import { escapeHtml } from "./format.js";

export const WEEKDAYS = ["Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"];
export const MONTHS = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];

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
export function dateParts(iso) {
  const match = /^(\d{4})-(\d{2})-(\d{2})/.exec(String(iso ?? ""));
  if (!match) return null;
  return { year: Number(match[1]), month: Number(match[2]), day: Number(match[3]) };
}

/** @param {{year: number, month: number, day: number}} parts */
export function weekdayIndex(parts) {
  return new Date(Date.UTC(parts.year, parts.month - 1, parts.day)).getUTCDay();
}

/**
 * "Mon 16 Nov" — one spelling for the chart label, the table cell and the spoken
 * description, so the three cannot name different days.
 *
 * @param {unknown} iso
 */
export function dayText(iso) {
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
export function dayCell(iso) {
  const text = escapeHtml(dayText(iso));
  return dateParts(iso) ? `<time datetime="${escapeHtml(String(iso))}">${text}</time>` : text;
}

/** @param {unknown} value */
export function count(value) {
  const number = Number(value);
  return Number.isFinite(number) && number > 0 ? Math.round(number) : 0;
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
export function dataTable({ caption, columns, rows }) {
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
export function emptyState(sentence) {
  return `<p class="meta">${escapeHtml(sentence)}</p>`;
}
