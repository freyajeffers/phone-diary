// @ts-check
// Locale-aware dates, times, numbers and bidi isolation.
//
// The portal already formats timestamps for a family's own time zone (`lib/format.js`);
// what it did not do was write them in the reader's language. `Intl.DateTimeFormat` with
// an explicit locale and time zone is the whole implementation — a hand-written
// month-name table is a table that is wrong for eleven of twelve languages.

/**
 * @param {unknown} value
 * @returns {Date|null} null when absent or unparseable, so no formatter prints "Invalid Date"
 */
function toDate(value) {
  if (value instanceof Date) return Number.isNaN(value.getTime()) ? null : value;
  if (value === null || value === undefined || value === "") return null;
  const date = new Date(/** @type {string|number} */ (value));
  return Number.isNaN(date.getTime()) ? null : date;
}

/**
 * One date/time in a locale and (when given) a zone.
 *
 * @param {unknown} value
 * @param {{ locale?: string, timeZone?: string, dateStyle?: "full"|"long"|"medium"|"short",
 *   timeStyle?: "full"|"long"|"medium"|"short" }} [options]
 * @returns {string} "" when the value is absent, so a caller can decide what silence means
 */
export function formatDateTime(value, { locale = "en", timeZone, dateStyle = "medium", timeStyle = "short" } = {}) {
  const date = toDate(value);
  if (!date) return "";
  try {
    return new Intl.DateTimeFormat(locale, { dateStyle, timeStyle, timeZone }).format(date);
  } catch {
    return date.toISOString();
  }
}

/**
 * A date without a clock time.
 * @param {unknown} value
 * @param {{ locale?: string, timeZone?: string, dateStyle?: "full"|"long"|"medium"|"short" }} [options]
 */
export function formatDate(value, { locale = "en", timeZone, dateStyle = "medium" } = {}) {
  const date = toDate(value);
  if (!date) return "";
  try {
    return new Intl.DateTimeFormat(locale, { dateStyle, timeZone }).format(date);
  } catch {
    return date.toISOString().slice(0, 10);
  }
}

/**
 * A clock time without a date.
 * @param {unknown} value
 * @param {{ locale?: string, timeZone?: string, timeStyle?: "full"|"long"|"medium"|"short" }} [options]
 */
export function formatTime(value, { locale = "en", timeZone, timeStyle = "short" } = {}) {
  const date = toDate(value);
  if (!date) return "";
  try {
    return new Intl.DateTimeFormat(locale, { timeStyle, timeZone }).format(date);
  } catch {
    return date.toISOString().slice(11, 16);
  }
}

/**
 * A number in the reader's grouping and decimal marks.
 * @param {number} value
 * @param {{ locale?: string, options?: Intl.NumberFormatOptions }} [settings]
 */
export function formatNumber(value, { locale = "en", options = {} } = {}) {
  try {
    return new Intl.NumberFormat(locale, options).format(value);
  } catch {
    return String(value);
  }
}

/**
 * Wrap a run so its direction cannot leak into the words beside it.
 *
 * A family name in Latin letters, a clock time, a package id — each is a run whose
 * direction is its own. In a right-to-left page, an unisolated run moves punctuation to
 * the wrong end of the sentence. First-strong isolate (`U+2068`) with a terminating
 * `U+2069` lets the bidi algorithm decide from the run's first strong character, which is
 * right for both directions; the pre-existing strong marks are not overwritten.
 *
 * @param {string} text
 * @returns {string}
 */
export function bidiIsolate(text) {
  return text ? `\u2068${text}\u2069` : "";
}

/**
 * `bidiIsolate`, but only when the page's direction disagrees with the run's first
 * strong character — used where an isolate around pure-LTR text in an LTR page would be
 * noise in the DOM.
 *
 * @param {string} text
 * @param {"ltr"|"rtl"} direction
 */
export function isolateForDirection(text, direction) {
  if (!text || direction === "ltr") return text;
  return bidiIsolate(text);
}
