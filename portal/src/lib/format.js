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
 * The phone reports its own IANA zone, and an OEM build can report "" or "Pacific
 * Time". Both are strings; only the Intl constructor can tell them apart from
 * "America/Los_Angeles", so validation and formatting ask the same question instead
 * of keeping a list of zones that goes stale with tzdata.
 *
 * @param {unknown} value
 * @returns {string|null} the trimmed zone name, or null when it is absent or unusable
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
 * `new Intl.DateTimeFormat` throws RangeError on an unrecognised zone, and an OEM
 * report must not take a page down. Falling back to UTC rather than to the host zone
 * is deliberate: the server's zone is an accident of deployment, and a value that
 * depends on it is a bug that only shows up in production. UTC is wrong by hours but
 * wrong the same way everywhere, so a test can pin it.
 *
 * @param {Intl.DateTimeFormatOptions} options
 * @param {string|undefined|null} timeZone
 */
function formatterFor(options, timeZone) {
  if (!timeZone) return new Intl.DateTimeFormat("en-US", options);
  return new Intl.DateTimeFormat("en-US", { ...options, timeZone: validTimeZone(timeZone) ?? "UTC" });
}

/**
 * formatToParts() rather than format(): the pieces are named, so a date is assembled from
 * `year`/`month`/`day` instead of sliced out of a locale's punctuation. That is what makes
 * a cross-midnight conversion legible — the number that changes is the one labelled `day`,
 * not the 9th character of a string.
 *
 * The public helper always supplies a time zone, defaulting to UTC when one is omitted or
 * invalid. That makes the result independent of the server's host time zone. The string
 * overload is intentional: callers that only need a zone can use
 * `formatToParts(value, "America/Los_Angeles")`, while callers needing a custom locale
 * shape can pass `formatToParts(value, options, timeZone)`.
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
    zone = typeof options.timeZone === "string" ? options.timeZone : timeZone;
  }

  const formatter = formatterFor({ ...formatOptions, timeZone: validTimeZone(zone) ?? "UTC" }, zone);
  return partsOf(formatter, date);
}

/**
 * Format an already-constructed date with a formatter. Kept private so every existing
 * formatter can share the same named-part conversion without exposing formatter instances.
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

/**
 * A timestamp as the `datetime` attribute HTML actually defines, or `""` when the value
 * is not a time.
 *
 * `<time datetime>` is a machine-readable value with a grammar of its own, and a
 * Postgres `timestamptz` printed with a space (`2026-11-30 10:00:00+00`) is not one: the
 * browser drops the attribute, and the element says nothing a reader, a search engine or
 * a test can compare. Normalising through `Date` gives the one spelling every consumer
 * agrees on, and `""` keeps a blank or unreadable column from becoming an empty
 * attribute, which is invalid too.
 *
 * @param {unknown} value
 * @returns {string} ISO 8601, or `""` when there is no time here
 */
export function isoDateTime(value) {
  // `new Date(null)` is 1970 — a real instant the page would then present as fact — so a
  // blank column is caught before the constructor sees it, the same rule relativeTime() uses.
  if (isBlank(value)) return "";
  const date = parseWhen(value);
  return date ? date.toISOString() : "";
}

/** @param {string|number|Date|null|undefined} value @param {string} [timeZone] */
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

/**
 * The zone to read a phone's days in.
 *
 * `devices.timezone` is written from the phone's own report, so it is absent until the
 * first check-in and can hold a value an OEM built rather than an IANA name. Both cases
 * end at UTC — the same deterministic answer the formatters above give — because the
 * server's zone is an accident of deployment and must not decide what "today" means.
 *
 * The answer is always a zone a caller can hand straight to Intl: callers include
 * `parseQuery()`, whose date windows construct a formatter directly and throw on an
 * unrecognised name rather than falling back.
 *
 * @param {{timezone?: unknown}|null|undefined} device
 * @returns {string} an IANA zone, or "UTC"
 */
export function deviceTimezone(device) {
  return validTimeZone(device?.timezone) ?? "UTC";
}

/**
 * The zone a family's reports are bucketed in.
 *
 * `usage_buckets.local_date` is already the phone's own calendar day, so a date axis has
 * to agree with the phone that wrote those rows. The household's most recently seen
 * device wins: two phones in one home share a zone anyway, and the one that checked in
 * last is the one whose "today" the columns are most likely to contain. A device with no
 * usable zone is skipped rather than winning by recency, and a family with no zones yet
 * falls back to UTC.
 *
 * @param {Array<{timezone?: unknown, last_seen_at?: unknown}>|null|undefined} devices
 * @returns {string} an IANA zone, or "UTC"
 */
export function familyTimezone(devices) {
  const list = Array.isArray(devices) ? devices : [];
  /** @type {{zone: string, seen: number}|null} */
  let best = null;
  for (const device of list) {
    const zone = validTimeZone(device?.timezone);
    if (!zone) continue;
    const seenAt = parseWhen(device?.last_seen_at);
    const seen = seenAt ? seenAt.getTime() : 0;
    if (!best || seen > best.seen) best = { zone, seen };
  }
  return best?.zone ?? "UTC";
}

/**
 * The last `days` calendar dates in a zone, newest first.
 *
 * The reports page asks Supabase for `usage_buckets.local_date` values, and those are
 * already dates on the phone's calendar. The page used to build them with
 * `toISOString().slice(0, 10)`, which is the UTC date: at 16:02 Pacific that is already
 * tomorrow, so the newest column asked for a day the phone had not reported and the
 * device's whole day showed as missing.
 *
 * Today comes from todayInZone()/formatToParts(); the earlier days are counted back on a
 * calendar held in UTC. Subtracting 24 hours from an instant instead would skip or repeat
 * a date at a daylight-saving change, because a local day is not always 24 hours long.
 *
 * @param {number|string} days how many dates, including today
 * @param {string} [timeZone] an IANA zone; omitted or unusable means UTC
 * @param {string|number|Date} [now] the instant "today" is measured from
 * @returns {string[]} YYYY-MM-DD, newest first
 */
export function reportDates(days, timeZone = undefined, now = new Date()) {
  // A window is a column count, so it is bounded: `?days=100000` must not become a
  // hundred thousand local_date values in a PostgREST `in` filter. The page only offers
  // 7/14/30/90; the clamp exists for a caller that forgot to use parseWindowDays().
  const requested = Math.floor(Number(days));
  const count = Number.isFinite(requested) ? Math.min(Math.max(requested, 1), 366) : 7;
  // Validated here rather than trusted: an omitted or unreadable zone has to produce the
  // same dates on every host, exactly like the formatters above. todayInZone() itself
  // treats "no zone" as "the reader's zone", which is right for a page but not for an
  // axis a database query is built from.
  const today = todayInZone(validTimeZone(timeZone) ?? "UTC", now);
  if (!today) return [];
  const [year, month, day] = today.split("-").map(Number);
  /** @type {string[]} */
  const dates = [];
  for (let i = 0; i < count; i += 1) {
    const date = new Date(Date.UTC(year, month - 1, day - i));
    const y = date.getUTCFullYear();
    const m = String(date.getUTCMonth() + 1).padStart(2, "0");
    const d = String(date.getUTCDate()).padStart(2, "0");
    dates.push(`${y}-${m}-${d}`);
  }
  return dates;
}

/** The windows the reports page is laid out for. Anything else is the default. */
const WINDOW_DAYS = ["7", "14", "30", "90"];

/**
 * The reporting window a URL asked for, in days.
 *
 * Four values, not any number: each one is a column layout the page is designed for, and
 * the window is also how many `local_date` values the report query asks for. Anything
 * else — a typo, a negative, a float, a repeated query parameter arriving as an array —
 * is the default window rather than an error page, because a shared link should still
 * render. A leading zero ("07") is not one of the four either.
 *
 * @param {unknown} raw
 * @returns {number} one of 7, 14, 30, 90
 */
export function parseWindowDays(raw) {
  const value = Array.isArray(raw) ? raw[0] : raw;
  const wanted = String(value ?? "").trim();
  return WINDOW_DAYS.includes(wanted) ? Number(wanted) : 7;
}

/**
 * The diary page a URL asked for.
 *
 * Pagination is server-rendered, so the page number in `?page=` becomes a SQL offset: a
 * negative page would ask for a negative row range, a fractional one for half a row, and
 * `NaN` for a query the database rejects. Only a plain positive integer counts; everything
 * else is page one, which is also what a "previous page" link built by subtraction from
 * page one produces. The value stays a Number so the caller's arithmetic cannot turn
 * "3" + 1 into "31".
 *
 * @param {unknown} raw
 * @returns {number} a page number >= 1
 */
export function parsePageParam(raw) {
  const value = Array.isArray(raw) ? raw[0] : raw;
  const text = String(value ?? "").trim();
  if (!/^[0-9]+$/.test(text)) return 1;
  const page = Number(text);
  return Number.isSafeInteger(page) && page >= 1 ? page : 1;
}

/**
 * Plain-language labels for device command kinds shown in the parent portal.
 *
 * Unknown snake_case tokens are humanized rather than printed raw so a newly added
 * backend command never leaks internal identifiers into the parent's command table.
 *
 * @type {Readonly<Record<string, string>>}
 */
const COMMAND_KIND_LABELS = Object.freeze({
  pause: "Pause the phone",
  resume: "Resume now",
  lost_mode: "Lost mode",
  bonus_time: "Grant bonus time",
  override_allow: "Allow app temporarily",
  check_update: "Check for app update",
  unenroll_device_owner: "Stop managing this phone",
  sync_now: "Request sync",
  break_glass: "Emergency pause",
});

/**
 * Human-readable label for a command kind token.
 *
 * @param {unknown} kind
 * @returns {string}
 */
export function commandKindLabel(kind) {
  const normalized = String(kind ?? "").trim().toLowerCase();
  if (!normalized) return "Unknown command";
  if (Object.prototype.hasOwnProperty.call(COMMAND_KIND_LABELS, normalized)) {
    return COMMAND_KIND_LABELS[normalized];
  }
  const words = normalized.replace(/[_-]+/g, " ").trim();
  return words ? words.charAt(0).toUpperCase() + words.slice(1) : "Unknown command";
}
