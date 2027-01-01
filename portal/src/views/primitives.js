// @ts-check
// Small pieces every page shares: JSON blocks, times, labels, distances.

import { currentLocale, translateFor } from "../i18n/index.js";
import { absoluteTime, escapeHtml, isoDateTime, relativeTime } from "../lib/format.js";
import { getTrustDisclosure } from "../lib/trust-disclosures.js";

/**
 * JSON for a <script type="application/json"> block.
 *
 * Escapes the five characters that can end a script block or split a JavaScript string
 * literal early (R4-06): `<` (closing tag), `>` (comment delimiters in legacy parsers),
 * `&` (HTML entity decoding before the JSON is read), U+2028 and U+2029 (line
 * terminators in pre-ES2019 JavaScript). Each becomes a `\uXXXX` escape that JSON.parse
 * restores, so the bytes the script reads are the original value and the HTML parser
 * never sees a tag boundary. Escaping quotes instead would make JSON.parse throw in the
 * browser, which fails silently: the page renders and the script never runs. Kept in one
 * place so that mistake cannot come back.
 */
const JSON_ESCAPES = {
  "<": "\\u003c",
  ">": "\\u003e",
  "&": "\\u0026",
  "\u2028": "\\u2028",
  "\u2029": "\\u2029",
};

export function jsonBlock(value) {
  return JSON.stringify(value).replace(/[<>&\u2028\u2029]/g, (ch) => JSON_ESCAPES[ch]);
}

/**
 * `<time datetime="…" title="…">words</time>`, or the words alone when the value is not a
 * time.
 *
 * The attribute is a machine-readable format, so it is written from `isoDateTime()` and
 * never from the stored column: a Postgres timestamp printed with a space is not a
 * datetime, and the browser drops the whole attribute rather than guessing. A blank or
 * unreadable value renders as plain text instead of an element with no value, which is
 * invalid HTML and reads as "the portal knows when, but will not say".
 *
 * `title` is the moment itself, because the visible words are relative and a relative
 * time is the one fact a reader cannot turn back into a date: "Signed in 3 days ago" says
 * nothing a parent can compare with a bank statement, and a session list is exactly where
 * someone checks a machine against a date they remember. It is UTC rather than the
 * reader's zone — the server renders this page and does not know where the reader is, and
 * a title that claimed to be local while printing UTC would be worse than naming it.
 *
 * @param {string|number|Date|null|undefined} value
 * @param {string} [words] what the reader sees; relative by default, because "3 hours
 *   ago" is the question a session list answers
 */
export function timeElement(value, words = relativeTime(value)) {
  const iso = isoDateTime(value);
  if (!iso) return escapeHtml(words);
  const exact = absoluteTime(value, "UTC");
  const title = exact ? ` title="${escapeHtml(`${exact} UTC`)}"` : "";
  return `<time datetime="${escapeHtml(iso)}"${title}>${escapeHtml(words)}</time>`;
}

/** "2026-11-23" → "Sun 23 Nov", for a heading a parent has to trust. */
export function dayLabel(isoDate) {
  if (!isoDate) return "";
  const d = new Date(`${isoDate}T12:00:00Z`);
  if (Number.isNaN(d.getTime())) return isoDate;
  return d.toLocaleDateString("en-GB", { weekday: "short", day: "numeric", month: "short", timeZone: "UTC" });
}

/**
 * Last resort when the phone never listed an app it reported usage for: ``org.lineageos.jelly``
 * becomes "Jelly". This is a readable form of the id, not a name invented for it — the full
 * package is always printed alongside, so the parent can tell the difference.
 */
export function humanPackage(pkg) {
  const tail = String(pkg ?? "").split(".").filter(Boolean).pop() ?? "";
  const tidy = tail.replace(/[_-]+/g, " ").trim();
  return tidy ? tidy.charAt(0).toUpperCase() + tidy.slice(1) : String(pkg ?? "");
}

/** "1.2 km" or "340 m": a distance a parent can picture, not a coordinate pair. */
export function distanceWords(metres) {
  const m = Number(metres);
  if (!Number.isFinite(m)) return "";
  if (m < 1000) return `${Math.round(m / 10) * 10} m`;
  return `${(m / 1000).toFixed(1)} km`;
}

/**
 * Renders a collapsed-by-default accessible `<details>` trust disclosure for a registered
 * topic. Purely synchronous, zero client JavaScript, zero database queries.
 *
 * Uses the request's `AsyncLocalStorage` locale when `locale` is omitted, and accepts an
 * explicit `locale` argument for callers and unit tests.
 *
 * @param {string} topic
 * @param {string} [locale]
 * @returns {string}
 */
export function securityBoundaryNote(topic, locale) {
  const entry = getTrustDisclosure(topic);
  const resolvedLocale = locale ?? currentLocale();
  const params = entry.params();
  const summary = translateFor(resolvedLocale, entry.summaryKey, params);
  const items = entry.itemKeys
    .map((key) => `<li>${escapeHtml(translateFor(resolvedLocale, key, params))}</li>`)
    .join("");
  return `<details class="trust-disclosure" data-trust-topic="${escapeHtml(entry.topic)}"><summary>${escapeHtml(summary)}</summary><ul>${items}</ul></details>`;
}
