// @ts-check
// A school district's .ics calendar, reduced to the few date ranges the phone needs.
//
// A school publishes next year's calendar as one RFC 5545 file: holidays, teacher work
// days, early dismissals, sometimes a whole summer break as a single event. The phone
// already has a signed policy; what it does not have is a notion of "today is not a
// school day". Embedding the answer in the signed policy keeps the phone offline — no
// calendar OAuth, no second network call, no Google or Microsoft account — and keeps the
// decision inside the document a parent can read.
//
// So this parser produces a deliberately small, closed document:
//
//   { v: 1, source, imported_at, early_release_end, exceptions: [...] }
//
// One range per exception, `YYYY-MM-DD` inclusive, at most [ICS_LIMITS.maxExceptions]
// of them. A calendar that cannot be understood is refused with a sentence naming the
// problem rather than half-imported: an import that silently drops a holiday is a
// child sitting in Focus Mode at home on Thanksgiving.

/** Bounds every consumer can rely on. */
export const ICS_LIMITS = Object.freeze({
  /** Uploaded text, in UTF-8 bytes. A district calendar is tens of kilobytes. */
  maxBytes: 128 * 1024,
  /** VEVENT components read before the calendar is refused as oversized. */
  maxEvents: 500,
  /** Exceptions kept in the signed policy. */
  maxExceptions: 400,
  /** How far a recurring event is expanded, in days. */
  maxExpansionDays: 400,
});

/**
 * A summary that closes the school (or shortens it).
 *
 * Deliberately narrow: an event called "Picture day" or "PTA meeting" is a school day,
 * and treating every calendar entry as a holiday would switch Focus Mode off for the
 * whole year. A summary that matches nothing here is ignored, and the page says how
 * many were ignored.
 */
const CLOSURE_WORDS =
  /(no school|school closed|\bclosed\b|holiday|break|vacation|recess|teacher|in-?service|professional development|\bpd day\b|conference|early release|early dismissal|half[- ]day|minimum day|shortened day|snow day)/i;

/** A closure that ends early rather than not happening. */
const EARLY_WORDS = /(early release|early dismissal|half[- ]day|minimum day|shortened day)/i;

const SUMMER_WORDS = /summer/i;

/** A range this long is a break in the school year, not a long weekend. */
const SUMMER_BREAK_DAYS = 21;

/** A single event longer than this is more likely a typo than a school closure. */
const MAX_RANGE_DAYS = 200;

/**
 * The kinds the phone understands, most specific first.
 *
 * The order is the resolver's precedence on a single day: an early release is a school
 * day that ends early, so it must win over a plain closure if a district publishes both.
 */
export const EXCEPTION_KINDS = Object.freeze(["early_release", "summer_break", "no_school"]);

/** One `HH:MM` clock time, the only shape a dismissal time is stored in. */
const CLOCK_TIME = /^([01]\d|2[0-3]):([0-5]\d)$/;

const DATE_VALUE = /^(\d{4})(\d{2})(\d{2})$/;
const DATE_TIME_VALUE = /^(\d{4})(\d{2})(\d{2})T(\d{2})(\d{2})(\d{2})(Z)?$/;
const DURATION_VALUE = /^P(?:(\d+)W)?(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?)?$/i;

/**
 * Parse an uploaded calendar.
 *
 * `ok: false` always carries at least one problem sentence fit for a parent; `ok: true`
 * carries the compact document plus how many VEVENTs were read and skipped.
 *
 * @param {unknown} text
 * @param {{timeZone?: string, now?: Date, limits?: {maxBytes?: number, maxEvents?: number, maxExceptions?: number, maxExpansionDays?: number}}} [options]
 * @returns {{ok: true, calendar: any, events: number, ignored: number} | {ok: false, problems: string[]}}
 */
export function parseIcs(text, options = {}) {
  const limits = { ...ICS_LIMITS, ...(options.limits ?? {}) };
  const zone = isTimeZone(options.timeZone) ? options.timeZone : "UTC";
  const now = options.now instanceof Date ? options.now : new Date();
  /** @type {string[]} */
  const problems = [];

  if (typeof text !== "string" || text.trim() === "") {
    return { ok: false, problems: ["That file is empty, or it is not a calendar."] };
  }
  const bytes = utf8Length(text);
  if (bytes > limits.maxBytes) {
    return {
      ok: false,
      problems: [`That calendar is ${kilobytes(bytes)} — larger than the ${kilobytes(limits.maxBytes)} limit. Import only the school calendar file.`],
    };
  }

  const lines = unfold(text);
  if (!lines.some((line) => line.trim().toUpperCase() === "BEGIN:VCALENDAR")) {
    return { ok: false, problems: ["That is not an iCalendar file: it has no BEGIN:VCALENDAR line."] };
  }
  if (!lines.some((line) => line.trim().toUpperCase() === "END:VCALENDAR")) {
    return { ok: false, problems: ["That calendar is incomplete: it has no END:VCALENDAR line. Download it again."] };
  }

  /** @type {Array<Record<string, {params: Record<string, string>, value: string}>>} */
  const events = [];
  /** @type {Record<string, {params: Record<string, string>, value: string}> | null} */
  let current = null;
  /** Innermost components, so a VALARM's SUMMARY is never read as its event's. */
  const stack = [];
  let unreadable = 0;

  for (const raw of lines) {
    const line = raw.trim();
    if (line === "") continue;
    const property = readProperty(line);
    if (!property) {
      unreadable += 1;
      continue;
    }
    if (property.name === "BEGIN") {
      stack.push(property.value.toUpperCase());
      if (property.value.toUpperCase() === "VEVENT") {
        if (events.length >= limits.maxEvents) {
          return {
            ok: false,
            problems: [`That calendar has more than ${limits.maxEvents} events, which is more than a school year needs.`],
          };
        }
        current = {};
      }
      continue;
    }
    if (property.name === "END") {
      if (property.value.toUpperCase() === "VEVENT" && current) {
        events.push(current);
        current = null;
      }
      stack.pop();
      continue;
    }
    // Properties inside a nested component (VALARM) describe the alarm, not the event.
    if (!current || stack[stack.length - 1] !== "VEVENT") continue;
    current[property.name] = { params: property.params, value: property.value };
  }

  if (unreadable > 0) {
    return { ok: false, problems: [`That calendar has ${unreadable} line${unreadable === 1 ? "" : "s"} that cannot be read. Download it again, unedited.`] };
  }
  if (problems.length > 0) return { ok: false, problems };

  const exceptions = [];
  let ignored = 0;
  for (const event of events) {
    const expanded = expandEvent(event, { zone, now, limits, problems });
    if (expanded === null) {
      ignored += 1;
      continue;
    }
    if (expanded.length === 0) ignored += 1;
    for (const item of expanded) {
      if (exceptions.length >= limits.maxExceptions) {
        return {
          ok: false,
          problems: [`That calendar produces more than ${limits.maxExceptions} exceptions. Split it by school year.`],
        };
      }
      exceptions.push(item);
    }
  }

  if (problems.length > 0) return { ok: false, problems };

  const normalised = normaliseExceptions(exceptions);
  return {
    ok: true,
    events: events.length,
    ignored,
    calendar: {
      v: 1,
      source: "school_district",
      imported_at: now.toISOString(),
      early_release_end: null,
      exceptions: normalised,
    },
  };
}

/**
 * Read a stored `device_owner.calendar` block back into its closed shape.
 *
 * The policy may have been written by an older portal, edited by hand through the raw
 * JSON box, or signed before this parser existed. Everything the page and the phone
 * rely on is re-derived here, and anything unrecognised is dropped rather than trusted.
 *
 * @param {unknown} value
 * @returns {{v: number, source: string, imported_at: string, early_release_end: string | null,
 *   exceptions: Array<{kind: string, start: string, end: string, start_time: string | null,
 *   end_time: string | null, summary: string}>} | null}
 */
export function storedCalendar(value) {
  if (!value || typeof value !== "object" || Array.isArray(value)) return null;
  const raw = /** @type {any} */ (value);
  if (!Array.isArray(raw.exceptions)) return null;
  const early = normaliseClock(raw.early_release_end);
  const exceptions = [];
  for (const item of raw.exceptions) {
    if (!item || typeof item !== "object") continue;
    const kind = EXCEPTION_KINDS.includes(item.kind) ? item.kind : "";
    const start = isoDate(item.start);
    const end = isoDate(item.end) ?? start;
    if (!kind || !start || !end || end < start) continue;
    exceptions.push({
      kind,
      start,
      end,
      start_time: normaliseClock(item.start_time),
      end_time: normaliseClock(item.end_time),
      summary: cleanText(item.summary, 80),
    });
  }
  return {
    v: 1,
    source: cleanText(raw.source, 40) || "school_district",
    imported_at: typeof raw.imported_at === "string" ? raw.imported_at : "",
    early_release_end: early,
    exceptions: normaliseExceptions(exceptions),
  };
}

/**
 * The exception that governs one date, by [EXCEPTION_KINDS] precedence.
 *
 * @param {{exceptions?: any[]} | null | undefined} calendar
 * @param {string} date `YYYY-MM-DD`
 */
export function exceptionOn(calendar, date) {
  const items = Array.isArray(calendar?.exceptions) ? calendar.exceptions : [];
  for (const kind of EXCEPTION_KINDS) {
    const found = items.find((item) => item?.kind === kind && item.start <= date && date <= (item.end ?? item.start));
    if (found) return found;
  }
  return null;
}

/**
 * The dismissal time an early-release day ends at.
 *
 * The exception's own time wins; the calendar's family-level default is next; `null`
 * means "end of the normal school day", which the phone reads as no shortening rather
 * than inventing a time a district never published.
 *
 * @param {{early_release_end?: string | null} | null | undefined} calendar
 * @param {{end_time?: string | null} | null | undefined} exception
 * @returns {string | null}
 */
export function earlyReleaseEnd(calendar, exception) {
  return normaliseClock(exception?.end_time) ?? normaliseClock(calendar?.early_release_end);
}

/** A parent-facing sentence for one exception. */
export function describeException(exception) {
  const range = exception.start === exception.end ? shortDate(exception.start) : `${shortDate(exception.start)} – ${shortDate(exception.end)}`;
  if (exception.kind === "early_release") {
    return exception.end_time ? `${range}, school ends at ${exception.end_time}` : `${range}, school ends early`;
  }
  if (exception.kind === "summer_break") return `${range}, summer break`;
  return range;
}

/**
 * How many school days an exception removes, for the page's own count.
 * @param {{exceptions?: any[]} | null | undefined} calendar
 */
export function schoolDaysRemoved(calendar) {
  const items = Array.isArray(calendar?.exceptions) ? calendar.exceptions : [];
  return items
    .filter((item) => item?.kind !== "early_release")
    .reduce((total, item) => total + daysBetween(item.start, item.end ?? item.start) + 1, 0);
}

// ---------------------------------------------------------------------------
// Parsing helpers
// ---------------------------------------------------------------------------

/** RFC 5545 line folding: a break followed by one space or tab continues the line. */
function unfold(text) {
  return text
    .replace(/\r\n/g, "\n")
    .replace(/\r/g, "\n")
    .replace(/\n[ \t]/g, "")
    .split("\n");
}

/**
 * `NAME;PARAM=VALUE:value`, with the colon that separates the value found outside any
 * quoted parameter (a TZID may be quoted and may itself contain a colon).
 *
 * @param {string} line
 * @returns {{name: string, params: Record<string, string>, value: string} | null}
 */
function readProperty(line) {
  let inQuotes = false;
  let colon = -1;
  for (let index = 0; index < line.length; index += 1) {
    const character = line[index];
    if (character === '"') inQuotes = !inQuotes;
    else if (character === ":" && !inQuotes) {
      colon = index;
      break;
    }
  }
  if (colon < 0) return null;
  const head = line.slice(0, colon);
  const value = line.slice(colon + 1);
  const [name, ...rest] = splitUnquoted(head, ";");
  if (!name) return null;
  const params = {};
  for (const part of rest) {
    const equals = part.indexOf("=");
    if (equals < 0) continue;
    const key = part.slice(0, equals).trim().toUpperCase();
    params[key] = part.slice(equals + 1).replace(/^"|"$/g, "");
  }
  return { name: name.trim().toUpperCase(), params, value };
}

/** @param {string} text @param {string} separator */
function splitUnquoted(text, separator) {
  const parts = [];
  let current = "";
  let inQuotes = false;
  for (const character of text) {
    if (character === '"') inQuotes = !inQuotes;
    if (character === separator && !inQuotes) {
      parts.push(current);
      current = "";
      continue;
    }
    current += character;
  }
  parts.push(current);
  return parts;
}

/**
 * One VEVENT, expanded (for a bounded recurrence) into exception ranges.
 *
 * Returns `null` when the event is not a school closure at all, and `[]` when it is one
 * whose dates could not be read — the caller counts both as ignored, but only the second
 * is worth a problem sentence, which [expandEvent] pushes instead.
 *
 * @param {Record<string, {params: Record<string, string>, value: string}>} event
 * @param {{zone: string, now: Date, limits: {maxExceptions: number, maxExpansionDays: number}, problems: string[]}} context
 */
function expandEvent(event, context) {
  const summary = cleanText(unescapeText(event.SUMMARY?.value ?? ""), 80);
  if (!CLOSURE_WORDS.test(summary)) return null;

  const start = readDate(event.DTSTART, context.zone);
  if (!start) {
    context.problems.push(`The event "${summary || "untitled"}" has a start date that cannot be read.`);
    return [];
  }
  const end = readEnd(event, start, context.zone);
  if (!end) {
    context.problems.push(`The event "${summary}" ends before it starts.`);
    return [];
  }

  const spanDays = daysBetween(start.date, end.date);
  if (spanDays > MAX_RANGE_DAYS) {
    context.problems.push(`The event "${summary}" covers ${spanDays} days, which is too long for a school calendar.`);
    return [];
  }

  const starts = expandStartDates(event, start, context);
  if (starts === null) return [];

  const excluded = new Set(readExDates(event, context.zone));
  const kind = classify(summary, spanDays);
  if (!kind) return null;

  const items = [];
  for (const date of starts) {
    if (excluded.has(date)) continue;
    const rangeStart = date;
    const rangeEnd = addDays(date, spanDays);
    items.push({
      kind,
      start: rangeStart,
      end: rangeEnd,
      start_time: kind === "early_release" ? start.time : null,
      end_time: kind === "early_release" ? earlyEndTime(start, end, summary) : null,
      summary,
    });
  }
  return items;
}

/**
 * The dismissal time of an early-release event.
 *
 * A district usually publishes it as a timed event (`DTSTART:20261125T123000`), which is
 * the time itself. An all-day "Early Release" has no time at all, and none is invented —
 * the page offers the family-level default instead.
 */
function earlyEndTime(start, end, summary) {
  if (end.time) return end.time;
  if (EARLY_WORDS.test(summary) && start.time) return start.time;
  return null;
}

function classify(summary, spanDays) {
  if (EARLY_WORDS.test(summary)) return "early_release";
  if (spanDays >= SUMMER_BREAK_DAYS || (SUMMER_WORDS.test(summary) && spanDays >= 7)) return "summer_break";
  if (CLOSURE_WORDS.test(summary)) return "no_school";
  return null;
}

/**
 * Every date the event starts on: one, or the bounded recurrence.
 *
 * Returns `null` when the rule is one this parser does not implement; refusing is safer
 * than importing an approximation of a rule the district meant precisely.
 *
 * @param {Record<string, {params: Record<string, string>, value: string}>} event
 * @param {{date: string, time: string | null}} start
 * @param {{now: Date, limits: {maxExceptions: number, maxExpansionDays: number}, problems: string[]}} context
 */
function expandStartDates(event, start, context) {
  const rule = event.RRULE?.value?.trim();
  if (!rule) return [start.date];

  const parts = Object.fromEntries(
    rule.split(";").map((part) => {
      const [key, value = ""] = part.split("=");
      return [key.trim().toUpperCase(), value.trim().toUpperCase()];
    }),
  );
  const frequency = parts.FREQ;
  if (frequency !== "DAILY" && frequency !== "WEEKLY") {
    context.problems.push(`This calendar repeats events "${frequency ?? "with no frequency"}", which this importer does not support. Export a plain calendar without recurrence.`);
    return null;
  }
  const interval = Number(parts.INTERVAL ?? "1");
  if (!Number.isInteger(interval) || interval < 1 || interval > 52) {
    context.problems.push("A repeating event has an interval this importer cannot read.");
    return null;
  }
  const count = parts.COUNT ? Number(parts.COUNT) : null;
  if (count !== null && (!Number.isInteger(count) || count < 1)) {
    context.problems.push("A repeating event has a count this importer cannot read.");
    return null;
  }
  const until = parts.UNTIL ? readDateValue(parts.UNTIL, context.zone) : null;
  const byDays = frequency === "WEEKLY" && parts.BYDAY
    ? parts.BYDAY.split(",").map((day) => WEEKDAY[day]).filter((index) => index !== undefined)
    : [];

  const dates = [];
  const first = start.date;
  // Walk day by day from the first occurrence; weekly rules step on INTERVAL weeks, so a
  // BYDAY list is resolved against the week of each occurrence.
  for (let offset = 0; offset <= context.limits.maxExpansionDays; offset += 1) {
    const date = addDays(first, offset);
    if (until && date > until) break;
    let matches;
    if (frequency === "DAILY") {
      matches = offset % interval === 0;
    } else {
      const weeks = Math.floor(offset / 7);
      const weekday = weekdayIndex(date);
      const dayMatches = byDays.length === 0 ? weekday === weekdayIndex(first) : byDays.includes(weekday);
      matches = weeks % interval === 0 && dayMatches;
    }
    if (!matches) continue;
    dates.push(date);
    if (count !== null && dates.length >= count) break;
    if (dates.length >= context.limits.maxExceptions) {
      context.problems.push("A repeating event expands to more exceptions than a school year needs.");
      return null;
    }
  }
  if (dates.length === 0) {
    context.problems.push("A repeating event produced no dates.");
    return null;
  }
  return dates;
}

const WEEKDAY = Object.freeze({ SU: 0, MO: 1, TU: 2, WE: 3, TH: 4, FR: 5, SA: 6 });

function weekdayIndex(date) {
  return new Date(`${date}T00:00:00Z`).getUTCDay();
}

/**
 * The dates an EXDATE list removes.
 *
 * @param {Record<string, {params: Record<string, string>, value: string}>} event
 * @param {string} zone
 * @returns {string[]}
 */
function readExDates(event, zone) {
  if (!event.EXDATE) return [];
  return event.EXDATE.value
    .split(",")
    .map((/** @type {string} */ value) => readDateValue(value.trim(), zone)?.date)
    .filter((/** @type {string | undefined} */ date) => typeof date === "string");
}

/**
 * `DTSTART` as a date and, when the event is timed, a clock time.
 * @param {{params: Record<string, string>, value: string} | undefined} property
 */
function readDate(property, zone) {
  if (!property) return null;
  return readDateValue(property.value, property.params?.TZID || zone);
}

/**
 * One `DTSTART`/`DTEND` value.
 *
 * A UTC value (`…Z`) is converted into the district's zone so `20261126T040000Z` is the
 * 26th where the school is, not where the server is. A local value is already a wall
 * clock reading in its own zone, so its date and time are taken as written.
 *
 * @param {string} value
 * @param {string} zone
 * @returns {{date: string, time: string | null} | null}
 */
function readDateValue(value, zone) {
  const text = value.trim();
  const dateOnly = DATE_VALUE.exec(text);
  if (dateOnly) {
    const date = isoDate(`${dateOnly[1]}-${dateOnly[2]}-${dateOnly[3]}`);
    return date ? { date, time: null } : null;
  }
  const dateTime = DATE_TIME_VALUE.exec(text);
  if (!dateTime) return null;
  const [, year, month, day, hour, minute, second, utc] = dateTime;
  const wallDate = isoDate(`${year}-${month}-${day}`);
  if (!wallDate || Number(hour) > 23 || Number(minute) > 59 || Number(second) > 60) return null;
  if (!utc) return { date: wallDate, time: `${hour}:${minute}` };
  const instant = Date.UTC(Number(year), Number(month) - 1, Number(day), Number(hour), Number(minute), Number(second));
  const shifted = zonedParts(new Date(instant), zone);
  return shifted ? { date: shifted.date, time: `${pad(shifted.hour)}:${pad(shifted.minute)}` } : null;
}

function readEnd(event, start, zone) {
  const end = readDate(event.DTEND, zone);
  if (end) {
    if (event.DTEND?.value?.length === 8) {
      // A DATE END is exclusive: the event ends the day before.
      const inclusive = addDays(end.date, -1);
      return inclusive < start.date ? null : { date: inclusive, time: null };
    }
    if (end.date < start.date) return null;
    if (!end.time && end.date === start.date) return null;
    return { date: end.date, time: end.time };
  }
  const duration = event.DURATION?.value?.trim();
  if (!duration) return { date: start.date, time: start.time };
  const match = DURATION_VALUE.exec(duration);
  if (!match) return null;
  const [, weeks = "0", days = "0", hours = "0", minutes = "0"] = match;
  if (Number(weeks) === 0 && Number(days) === 0 && Number(hours) === 0 && Number(minutes) === 0) {
    return { date: start.date, time: start.time };
  }
  const wholeDays = Number(weeks) * 7 + Number(days);
  if (wholeDays > 0 && Number(hours) === 0 && Number(minutes) === 0) {
    return { date: addDays(start.date, wholeDays - 1), time: null };
  }
  if (wholeDays > 0) return null;
  const endMinutes = startMinutes(start.time) + Number(hours) * 60 + Number(minutes);
  if (endMinutes <= startMinutes(start.time)) {
    // A timed event running past midnight is not a school-day exception.
    return null;
  }
  return { date: start.date, time: clockFromMinutes(endMinutes) };
}

function startMinutes(time) {
  const match = time ? CLOCK_TIME.exec(time) : null;
  return match ? Number(match[1]) * 60 + Number(match[2]) : 0;
}

function clockFromMinutes(minutes) {
  const bounded = ((minutes % 1440) + 1440) % 1440;
  return `${pad(Math.floor(bounded / 60))}:${pad(bounded % 60)}`;
}

// ---------------------------------------------------------------------------
// Small date helpers, all on `YYYY-MM-DD` strings
// ---------------------------------------------------------------------------

export function isoDate(value) {
  const text = typeof value === "string" ? value.trim() : "";
  const match = /^(\d{4})-(\d{2})-(\d{2})$/.exec(text);
  if (!match) return null;
  const year = Number(match[1]);
  const month = Number(match[2]);
  const day = Number(match[3]);
  if (year < 1990 || year > 2100 || month < 1 || month > 12 || day < 1) return null;
  const probe = new Date(Date.UTC(year, month - 1, day));
  if (probe.getUTCFullYear() !== year || probe.getUTCMonth() !== month - 1 || probe.getUTCDate() !== day) return null;
  return `${match[1]}-${match[2]}-${match[3]}`;
}

/** Inclusive day span between two `YYYY-MM-DD` dates. */
export function daysBetween(start, end) {
  const a = utcDate(start);
  const b = utcDate(end);
  if (a === null || b === null) return 0;
  return Math.round((b - a) / 86_400_000);
}

function addDays(date, days) {
  const base = utcDate(date);
  if (base === null) return date;
  return new Date(base + days * 86_400_000).toISOString().slice(0, 10);
}

function utcDate(date) {
  const match = /^(\d{4})-(\d{2})-(\d{2})$/.exec(date ?? "");
  return match ? Date.UTC(Number(match[1]), Number(match[2]) - 1, Number(match[3])) : null;
}

function pad(value) {
  return String(value).padStart(2, "0");
}

function shortDate(date) {
  const match = /^(\d{4})-(\d{2})-(\d{2})$/.exec(date ?? "");
  if (!match) return date ?? "";
  return `${match[2]}/${match[3]}/${match[1].slice(2)}`;
}

function normaliseClock(value) {
  const text = typeof value === "string" ? value.trim() : "";
  return CLOCK_TIME.test(text) ? text : null;
}

/** Fold matching and duplicates into a stable order the phone can scan linearly. */
function normaliseExceptions(items) {
  const seen = new Set();
  const out = [];
  for (const item of items) {
    const key = `${item.kind}|${item.start}|${item.end}|${item.start_time ?? ""}|${item.end_time ?? ""}`;
    if (seen.has(key)) continue;
    seen.add(key);
    out.push({
      kind: item.kind,
      start: item.start,
      end: item.end,
      start_time: item.start_time ?? null,
      end_time: item.end_time ?? null,
      summary: cleanText(item.summary, 80),
    });
  }
  out.sort((a, b) => (a.start === b.start ? EXCEPTION_KINDS.indexOf(a.kind) - EXCEPTION_KINDS.indexOf(b.kind) : a.start < b.start ? -1 : 1));
  return out;
}

/** iCalendar TEXT escaping (`,` `;` `\` and `\n`) back to plain text. */
function unescapeText(value) {
  return String(value ?? "")
    .replace(/\\n/gi, " ")
    .replace(/\\,/g, ",")
    .replace(/\\;/g, ";")
    .replace(/\\\\/g, "\\");
}

function cleanText(value, limit) {
  return String(value ?? "")
    .replace(/[\u0000-\u001f\u007f]/g, " ")
    .replace(/\s+/g, " ")
    .trim()
    .slice(0, limit);
}

function isTimeZone(zone) {
  if (typeof zone !== "string" || zone.trim() === "") return false;
  try {
    new Intl.DateTimeFormat("en-US", { timeZone: zone });
    return true;
  } catch {
    return false;
  }
}

/** The wall-clock parts of an instant in a zone, via `Intl` rather than a date library. */
function zonedParts(date, zone) {
  try {
    const parts = new Intl.DateTimeFormat("en-US", {
      timeZone: zone,
      year: "numeric",
      month: "2-digit",
      day: "2-digit",
      hour: "2-digit",
      minute: "2-digit",
      hourCycle: "h23",
    }).formatToParts(date);
    const get = (type) => parts.find((part) => part.type === type)?.value ?? "";
    return { date: `${get("year")}-${get("month")}-${get("day")}`, hour: Number(get("hour")), minute: Number(get("minute")) };
  } catch {
    return null;
  }
}

function utf8Length(text) {
  return new TextEncoder().encode(text).length;
}

function kilobytes(bytes) {
  if (bytes < 1024) return `${bytes} bytes`;
  return `${(bytes / 1024).toFixed(bytes < 10_240 ? 1 : 0)} KB`;
}
