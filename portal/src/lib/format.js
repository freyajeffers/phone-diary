// @ts-check

/**
 * Absent, not "epoch zero". `""` is what a nullable timestamp comes back as from the
 * portal's Supabase projections, and `new Date("")` is an Invalid Date while `new Date(0)`
 * is 1970 — so a blank column must be caught before the Date constructor sees it.
 *
 * @param {unknown} value
 */
function isBlank(value) {
  return value === null || value === undefined || value === "";
}

/**
 * One place that turns whatever the database or a caller handed us into a Date, so every
 * formatter below fails the same way instead of rendering "NaN".
 *
 * @param {unknown} value
 * @returns {Date|null} null when the value is absent or unparseable
 */
function parseWhen(value) {
  if (value instanceof Date) return Number.isNaN(value.getTime()) ? null : value;
  const date = new Date(/** @type {string|number} */ (value));
  return Number.isNaN(date.getTime()) ? null : date;
}

/**
 * An injectable clock is only injectable if a caller that passes nothing (or a Date, or a
 * blank) still gets a usable epoch rather than NaN threaded through every comparison.
 *
 * @param {number|Date|undefined|null} now
 */
function epochOf(now) {
  const value = now instanceof Date ? now.getTime() : Number(now);
  return Number.isFinite(value) ? value : Date.now();
}

/**
 * "1 minute" / "2 minutes" — the singular is the whole reason this exists. The previous
 * strings said "in 1 seconds" whenever a code was seconds from expiry, which reads as a
 * bug to anyone, and sounds like one to a screen reader.
 *
 * @param {number} count
 * @param {string} unit
 */
function plural(count, unit) {
  return `${count} ${unit}${count === 1 ? "" : "s"}`;
}

/**
 * "in 15 minutes" — for a deadline that has not arrived. Deliberately not
 * relativeTime(): that answers "how long ago", and a code that expires in a quarter of
 * an hour is not a thing that happened.
 *
 * `now` is a parameter, not a call to Date.now() inside the body, so a test can pin a
 * deadline and its clock together instead of racing the wall.
 *
 * @param {string|number|Date|null|undefined} value
 * @param {number|Date} [now]
 */
export function timeUntil(value, now = Date.now()) {
  if (isBlank(value)) return "unknown";
  const deadline = parseWhen(value);
  if (!deadline) return "unknown";
  const seconds = Math.round((deadline.getTime() - epochOf(now)) / 1000);
  if (seconds <= 0) return "already expired";
  if (seconds < 60) return `in ${plural(seconds, "second")}`;
  // Floored, never rounded: this number is a promise about how much time is left, and
  // rounding 90 seconds up to "in 2 minutes" hands a parent a deadline the code does not
  // actually have.
  const minutes = Math.floor(seconds / 60);
  if (minutes < 60) return `in ${plural(minutes, "minute")}`;
  const hours = Math.floor(minutes / 60);
  if (hours < 24) return `in ${plural(hours, "hour")}`;
  return `in ${plural(Math.floor(hours / 24), "day")}`;
}

/**
 * "3 days ago" — how long since something happened.
 *
 * `now` is injectable for the same reason as timeUntil(): "does this sentence say 1
 * minute or 2" is not testable against a wall clock.
 *
 * @param {string|number|Date|null|undefined} value
 * @param {number|Date} [now]
 */
export function relativeTime(value, now = Date.now()) {
  if (isBlank(value)) return "never";
  const then = parseWhen(value);
  if (!then) return "unknown";
  const nowMs = epochOf(now);
  const seconds = Math.round((nowMs - then.getTime()) / 1000);
  // A future timestamp is not "just now": pairing and invite codes expire in the
  // future, and telling a parent a fresh code has expired is worse than saying nothing.
  // The clock is passed straight through — recomputing Date.now() here would make the
  // two halves of one sentence disagree under an injected clock.
  if (seconds < 0) return timeUntil(value, nowMs);
  if (seconds < 45) return "just now";
  if (seconds < 90) return "1 minute ago";
  const minutes = Math.round(seconds / 60);
  if (minutes < 60) return `${plural(minutes, "minute")} ago`;
  const hours = Math.round(minutes / 60);
  if (hours < 24) return `${plural(hours, "hour")} ago`;
  const days = Math.round(hours / 24);
  return `${plural(days, "day")} ago`;
}

/**
 * A timezone name the platform actually recognises, or null.
 *
 * @param {unknown} value
 * @returns {string|null}
 */
function validTimeZone(value) {
  if (typeof value !== "string") return null;
  const zone = value.trim();
  if (!zone) return null;
  try {
    new Intl.DateTimeFormat("en-US", { timeZone: zone });
    return zone;
  } catch {
    return null;
  }
}

/**
 * A formatter for a zone string that may be wrong.
 *
 * @param {Intl.DateTimeFormatOptions} options
 * @param {string|undefined|null} timeZone
 */
function formatterFor(options, timeZone) {
  if (!timeZone) return new Intl.DateTimeFormat("en-US", options);
  return new Intl.DateTimeFormat("en-US", { ...options, timeZone: validTimeZone(timeZone) ?? "UTC" });
}

/**
 * Format a timestamp into named Intl parts using an explicit, deterministic timezone.
 *
 * The string overload accepts `(value, timeZone)`; the object form accepts
 * `(value, options, timeZone)` and also honors `options.timeZone`.
 *
 * @param {string|number|Date|null|undefined} value
 * @param {Intl.DateTimeFormatOptions|string} [options]
 * @param {string} [timeZone]
 * @returns {Record<string, string>}
 */
export function formatToParts(value, options = {}, timeZone = undefined) {
  const date = parseWhen(value);
  if (!date) return {};

  /** @type {Intl.DateTimeFormatOptions} */
  let formatOptions = {};
  let zone = timeZone;
  if (typeof options === "string") {
    zone = options;
  } else if (options && typeof options === "object") {
    formatOptions = options;
    if (typeof options.timeZone === "string") zone = options.timeZone;
  }

  return partsOf(formatterFor(formatOptions, validTimeZone(zone) ?? "UTC"), date);
}

/**
 * formatToParts() rather than format(): the pieces are named, so a date is assembled from
 * `year`/`month`/`day` instead of sliced out of a locale's punctuation. That is what makes
 * a cross-midnight conversion legible — the number that changes is the one labelled `day`,
 * not the 9th character of a string.
 *
 * @param {Intl.DateTimeFormat} formatter
 * @param {Date} date
 * @returns {Record<string, string>}
 */
function partsOf(formatter, date) {
  /** @type {Record<string, string>} */
  const parts = {};
  for (const part of formatter.formatToParts(date)) parts[part.type] = part.value;
  return parts;
}

/** @param {string|number|Date} value @param {string} [timeZone] */
export function absoluteTime(value, timeZone = undefined) {
  const date = parseWhen(value);
  if (!date) return "";
  const parts = partsOf(
    formatterFor(
      {
        year: "numeric",
        month: "short",
        day: "numeric",
        hour: "numeric",
        minute: "2-digit",
        hour12: true,
      },
      timeZone,
    ),
    date,
  );
  const clock = parts.dayPeriod ? `${parts.hour}:${parts.minute} ${parts.dayPeriod}` : `${parts.hour}:${parts.minute}`;
  return `${parts.month} ${parts.day}, ${parts.year}, ${clock}`;
}

/**
 * Whole minutes, floored, never negative — the single conversion both duration() and
 * accessibleDuration() are built on. Converting twice is how "24h 60m" happened: the
 * remainder was rounded on its own while the hour stayed put.
 *
 * @param {number|string|undefined|null} seconds
 */
function wholeMinutes(seconds) {
  const value = Number(seconds);
  if (!Number.isFinite(value)) return 0;
  return Math.max(0, Math.floor(value / 60));
}

/**
 * Minutes rendered so they never read as nonsense.
 *
 * Convert once — and floor, never round up, because this number is a claim about a
 * child's usage and overstating it is worse than understating it. Past a day, say days:
 * "25h 0m" is a number nobody converts in their head.
 *
 * @param {number} seconds
 */
export function duration(seconds) {
  const minutes = wholeMinutes(seconds);
  const days = Math.floor(minutes / (60 * 24));
  const hours = Math.floor((minutes % (60 * 24)) / 60);
  const mins = minutes % 60;
  if (days > 0) return `${days}d ${hours}h`;
  if (hours > 0) return `${hours}h ${mins}m`;
  return `${mins}m`;
}

/**
 * The same duration, twice: `text` for the screen and `label` for a screen reader.
 *
 * "1h 5m" is compact enough to sit in a table cell, and it is what a sighted parent
 * scans. It is also, read aloud, "one h five m". Pair the two rather than choosing:
 *
 *   `<span aria-label="${a.label}">${a.text}</span>`
 *   `<span aria-hidden="true">${a.text}</span><span class="sr-only">${a.label}</span>`
 *
 * `text` is duration() itself, so the visible form cannot drift from the number the rest
 * of the page already shows. Zero components are dropped from `label` — "1 day 0 hours"
 * is worse speech than "1 day" — but `text` keeps them, because "1d 0h" is the shape the
 * daily table has always used. Under a minute is "0 minutes", matching the floored text.
 *
 * @param {number} seconds
 * @returns {{text: string, label: string}}
 */
export function accessibleDuration(seconds) {
  const minutes = wholeMinutes(seconds);
  const days = Math.floor(minutes / (60 * 24));
  const hours = Math.floor((minutes % (60 * 24)) / 60);
  const mins = minutes % 60;
  /** @type {string[]} */
  const spoken = [];
  if (days > 0) spoken.push(plural(days, "day"));
  if (hours > 0) spoken.push(plural(hours, "hour"));
  if (mins > 0 || spoken.length === 0) spoken.push(plural(mins, "minute"));
  return { text: duration(seconds), label: spoken.join(" ") };
}

/** @param {string} text */
export function escapeHtml(text) {
  return String(text ?? "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;");
}

/**
 * The calendar date in a named zone.
 *
 * The old version returned `toISOString().slice(0, 10)` — the UTC date — whatever the
 * name said. At 16:02 Pacific that is already tomorrow, so the device page asked for a
 * day the phone had not reported yet and showed "No usage reported" for a phone that had
 * reported 2h 15m that morning.
 *
 * Assembled from formatToParts(), not from a locale's string form: `en-CA` happens to
 * print `YYYY-MM-DD`, but that is a property of a locale data table, not a contract.
 *
 * @param {string|undefined|null} timeZone
 * @param {string|number|Date} [when]
 */
export function todayInZone(timeZone, when = new Date()) {
  const date = parseWhen(when);
  if (!date) return "";
  const parts = partsOf(formatterFor({ year: "numeric", month: "2-digit", day: "2-digit" }, timeZone), date);
  return `${parts.year}-${parts.month}-${parts.day}`;
}

/**
 * Today where the reader is, or where the phone is.
 *
 * `date` first, `timeZone` second, because every existing call site passes
 * `(undefined, deviceZone)` to mean "now, over there" and reordering arguments silently
 * would turn that into "1970, here".
 *
 * @param {string|number|Date} [date]
 * @param {string} [timeZone]
 */
export function todayInLocalZone(date = undefined, timeZone = undefined) {
  return todayInZone(timeZone, date === undefined || date === null ? new Date() : date);
}
