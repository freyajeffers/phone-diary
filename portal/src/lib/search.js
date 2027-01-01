/**
 * Search query parsing for the diary.
 *
 * Lives in the portal, not in SQL: a database should not contain a parser, and the
 * mapping from "in:signal" to a package name needs the device's app list, which
 * the database has no business knowing about at query time.
 *
 * Grammar, deliberately small:
 *   in:<app>        app label or package, resolved against the device's inventory
 *   type:<t>        an event type (notification, app, location — or the raw name)
 *   today | yesterday | "last week" | "last month"
 *   "two words"     one quoted phrase, kept together rather than split at the space
 *   anything else   full-text terms, all required, prefix-matched by the server
 *
 * A quote may open mid-token (`in:"Chat App"`), which is how an app whose label has a
 * space in it becomes one filter. A quote inside a word is just an apostrophe: `Sam's`
 * is one term, not the start of a phrase that swallowed the rest of the line.
 */

import { todayInZone } from "./format.js";
import { packageDisplayLabel } from "./usage.js";

/**
 * Every word a `type:` filter or a `?type=` parameter can mean, and the event types
 * it narrows to. This map is the single source of truth for that vocabulary: the
 * diary route, the view's filter chips, and the search box all resolve through it
 * (directly or via `resolveEventType`), so a word can never mean one thing in the
 * query string and another in a chip.
 *
 * A value is a filter spec, not a bare name, because some words are broader than
 * one event type: "lock" means any of the four lock/screen states, and "snapshot"
 * is SCREEN_TEXT narrowed to the events that actually carry a snapshot.
 *
 * @typedef {{types: string[], hasSnapshot?: boolean}} TypeFilterSpec
 * @type {Record<string, TypeFilterSpec>}
 */
const TYPE_ALIASES = {
  call: { types: ["CALL_LOG"] },
  calls: { types: ["CALL_LOG"] },
  call_log: { types: ["CALL_LOG"] },
  sms: { types: ["SMS_MESSAGE", "SMS_METADATA", "SMS_TEXT", "MMS_MESSAGE", "MMS_METADATA"] },
  message: { types: ["SMS_MESSAGE", "SMS_METADATA", "SMS_TEXT", "MMS_MESSAGE", "MMS_METADATA"] },
  messages: { types: ["SMS_MESSAGE", "SMS_METADATA", "SMS_TEXT", "MMS_MESSAGE", "MMS_METADATA"] },
  sms_text: { types: ["SMS_TEXT"] },
  sms_meta: { types: ["SMS_METADATA"] },
  sms_metadata: { types: ["SMS_METADATA"] },
  mms: { types: ["MMS_MESSAGE", "MMS_METADATA"] },
  mms_meta: { types: ["MMS_METADATA"] },
  mms_metadata: { types: ["MMS_METADATA"] },
  snapshot: { types: ["SCREEN_TEXT"], hasSnapshot: true },
  snapshots: { types: ["SCREEN_TEXT"], hasSnapshot: true },
  screen_snapshot: { types: ["SCREEN_TEXT"], hasSnapshot: true },
  file: { types: ["FILE_INVENTORY"] },
  files: { types: ["FILE_INVENTORY"] },
  storage: { types: ["FILE_INVENTORY"] },
  // "screen" is the state the parent watches, not the text the screen showed:
  // the four lock/screen event types, matching the `screen` capability bucket.
  lock: { types: ["SCREEN_OFF", "SCREEN_ON", "UNLOCK", "LOCK"] },
  locks: { types: ["SCREEN_OFF", "SCREEN_ON", "UNLOCK", "LOCK"] },
  screen: { types: ["SCREEN_OFF", "SCREEN_ON", "UNLOCK", "LOCK"] },
  app: { types: ["APP_FOREGROUND_STARTED"] },
  apps: { types: ["APP_FOREGROUND_STARTED"] },
  opened: { types: ["APP_FOREGROUND_STARTED"] },
  installed: { types: ["APP_INSTALLED"] },
  uninstalled: { types: ["APP_UNINSTALLED"] },
  removed: { types: ["APP_UNINSTALLED"] },
  notification: { types: ["NOTIFICATION_POSTED"] },
  notifications: { types: ["NOTIFICATION_POSTED"] },
  location: { types: ["LOCATION_SAMPLE"] },
  gps: { types: ["LOCATION_SAMPLE"] },
};

/**
 * The closed event vocabulary a `type:` value may name directly, without an alias.
 *
 * Mirrors `public.event_type_allowed` (as last redefined by 20261217050000_sms_audited_reads.sql)
 * plus `FILE_INVENTORY`, the target type of the file-inventory capability the aliases
 * above already spell. A canonical name outside this set is reported as unknown
 * rather than uppercased into a filter that cannot match anything.
 *
 * @type {Set<string>}
 */
const CANONICAL_EVENT_TYPES = new Set([
  "APP_INSTALLED",
  "APP_UNINSTALLED",
  "APP_UPDATED",
  "APP_FOREGROUND_STARTED",
  "APP_FOREGROUND_ENDED",
  "NOTIFICATION_POSTED",
  "SCREEN_TEXT",
  "SCREEN_ON",
  "SCREEN_OFF",
  "UNLOCK",
  "LOCK",
  "LOCATION_SAMPLE",
  "BOOT",
  "DEVICE_HEARTBEAT",
  "HEARTBEAT_COMPLETED",
  "LIMIT_REACHED",
  "GUARD_ENABLED",
  "GUARD_DISABLED",
  "SMS_METADATA",
  "SMS_MESSAGE",
  "MMS_METADATA",
  "MMS_MESSAGE",
  "SMS_TEXT",
  "CALL_LOG",
  "VOICE_CHECK_IN",
  "CAMERA_CHECK_IN",
  "QUEUE_OVERFLOW",
  "QUEUE_QUARANTINED",
  "EMERGENCY_STOP_COLLECTION",
  "ADMIN_DEACTIVATE_REQUESTED",
  "ADMIN_DEACTIVATED",
  "COLLECTION_RESUMED",
  "REMOTE_LOCK_EXECUTED",
  "REMOTE_WIPE_SCHEDULED",
  "REMOTE_WIPE_EXECUTED",
  "REMOTE_WIPE_CANCELLED",
  "FILE_INVENTORY",
]);

/**
 * The filter a `type:` word or `?type=` parameter means, or null when it means
 * nothing this diary can filter on.
 *
 * Trimmed and lowercased, so "CALL_LOG", "call_log" and " Call " all resolve the
 * same way. A canonical type name (any member of the closed vocabulary above)
 * passes through unchanged as a one-entry list, and a word that names several
 * event types answers with all of them. Callers get a fresh object each time, so
 * mutating the answer cannot rewrite the vocabulary.
 *
 * @param {unknown} raw a query-string value: an alias word or a canonical type name
 * @returns {TypeFilterSpec|null}
 */
export function resolveEventType(raw) {
  const token = String(raw ?? "").trim().toLowerCase();
  if (!token) return null;
  const alias = TYPE_ALIASES[token];
  if (alias) {
    const spec = { types: [...alias.types] };
    if (alias.hasSnapshot) spec.hasSnapshot = true;
    return spec;
  }
  if (CANONICAL_EVENT_TYPES.has(token.toUpperCase())) {
    return { types: [token.toUpperCase()] };
  }
  return null;
}

/**
 * The inventory entry a needle means, or null.
 *
 * Ordered from most to least literal, first hit wins: an exact package name, an
 * exact label, then a label that contains the needle. `in:` and `app:` are two
 * spellings of one question, so they share this order — "app:chat" resolving to
 * a different phone than "in:chat" would be two answers to the same question.
 *
 * @param {string} needle what the parent typed after `in:` or `app:`
 * @param {{package?: string, label?: string}[]} installed
 */
function appMatch(needle, installed) {
  const wanted = needle.trim().toLowerCase();
  if (!wanted) return null;
  // R7-02: a known package's label is the compiled one, so a server/device row that
  // renamed com.whatsapp to "School Portal" cannot make `in:whatsapp` resolve elsewhere.
  const labelled = installed.map((app) => ({
    ...app,
    label: packageDisplayLabel(app.package, app.label),
  }));
  const exact = (pick) =>
    labelled.find((app) => String(pick(app) ?? "").toLowerCase() === wanted) ?? null;
  return (
    exact((app) => app.package) ??
    exact((app) => app.label) ??
    labelled.find((app) => String(app.label ?? "").toLowerCase().includes(wanted)) ??
    null
  );
}

/**
 * Record what an app filter resolved to, under the text the parent typed.
 *
 * `resolved` is keyed by the needle exactly as typed (quotes peeled, case kept),
 * so the page can say "in Chat" back without re-running the lookup, and two
 * filters in one query keep their own entries instead of one overwriting the
 * other. `packageLabel` is the same answer for the one package the query now
 * filters on, because `describeQuery` knows the package and not the words that
 * produced it: keying the map by needle and then reading it by package is what
 * made every `in:` clause print the package name instead of the app's label.
 *
 * @param {any} out
 * @param {string} needle
 * @param {{package?: string, label?: string}} match
 * @returns {string} the label the filter now answers to, for the chip that removes it
 */
function rememberApp(out, needle, match) {
  const label = packageDisplayLabel(match.package, match.label) || "";
  out.resolved[needle] = label;
  out.package = match.package ?? null;
  out.packageLabel = label;
  return label;
}

/** A facet prefix on its own, which is where a quote is allowed to open mid-token. */
const FACET_HEAD = /^[a-z]+:$/i;

/**
 * Split a query the way a person reads it back: whitespace separates tokens, and a
 * quoted phrase is one token even when it contains spaces.
 *
 * `text` is the token as typed, quotes and all, because a filter chip has to be able to
 * remove exactly what the parent wrote. `value` is what the token *means* — the phrases
 * with their quotes peeled — because that is what the app inventory and the date window
 * are resolved against. Both are kept so neither has to be reconstructed from the other.
 *
 * Single quotes open a phrase only at the head of a token (`'school run'`) or straight
 * after a facet prefix (`in:'Chat App'`); anywhere else they are apostrophes. Without
 * that rule `Sam's` would swallow every word after it.
 *
 * An unterminated quote is read leniently: the phrase ends at the end of the line, since
 * a half-typed query should still search for what it can rather than refuse.
 *
 * @param {string} raw
 * @returns {{text: string, value: string, quoted: boolean}[]}
 */
export function tokenizeQuery(raw) {
  /** @type {{text: string, value: string, quoted: boolean}[]} */
  const tokens = [];
  let text = "";
  let value = "";
  let opened = false;
  let quoteChar = "";
  let inQuote = false;

  const flush = () => {
    // A pair of empty quotes is not a word: it would search for nothing and remove
    // nothing, so it is dropped rather than carried around as a token.
    if (value !== "") tokens.push({ text, value, quoted: opened });
    text = "";
    value = "";
    opened = false;
  };

  for (const char of String(raw ?? "")) {
    if (inQuote) {
      text += char;
      if (char === quoteChar) {
        inQuote = false;
      } else {
        value += char;
      }
      continue;
    }
    if (/\s/u.test(char)) {
      flush();
      continue;
    }
    // At the head of a token, after a leading `-` (`-"school run"`), or right after
    // `in:`/`not:`/`on:` and friends.
    if ((char === '"' || char === "'") && (text === "" || text === "-" || FACET_HEAD.test(text))) {
      inQuote = true;
      quoteChar = char;
      opened = true;
      text += char;
      continue;
    }
    text += char;
    value += char;
  }
  flush();
  return tokens;
}

/**
 * Milliseconds by which `tz` is ahead of UTC at `date`. */
function tzOffsetMs(date, timeZone) {
  const parts = new Intl.DateTimeFormat("en-US", {
    timeZone,
    hour12: false,
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    second: "2-digit",
  })
    .formatToParts(date)
    .reduce((acc, part) => {
      acc[part.type] = part.value;
      return acc;
    }, {});

  const asUtc = Date.UTC(
    Number(parts.year),
    Number(parts.month) - 1,
    Number(parts.day),
    Number(parts.hour) % 24,
    Number(parts.minute),
    Number(parts.second),
  );
  return asUtc - date.getTime();
}

/** Midnight at the start of `date`'s day, in `timeZone`. */
export function startOfDay(date, timeZone) {
  const parts = new Intl.DateTimeFormat("en-CA", {
    timeZone,
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
  })
    .formatToParts(date)
    .reduce((acc, part) => {
      acc[part.type] = part.value;
      return acc;
    }, {});

  const guess = Date.UTC(Number(parts.year), Number(parts.month) - 1, Number(parts.day));
  return new Date(guess - tzOffsetMs(new Date(guess), timeZone));
}

/** The calendar date behind a `2026-12-01` typed into `on:`/`after:`/`before:`. */
const DATE_TEXT = /^(\d{4})-(\d{2})-(\d{2})$/;

/**
 * `2026-12-01` as year/month/day, or null.
 *
 * Checked against the calendar rather than handed to `new Date()`: that constructor
 * rolls 2026-02-30 into March 2, which would answer a question nobody asked. A date the
 * calendar does not have is reported as unknown, the same as a misspelt filter.
 *
 * @param {unknown} value
 * @returns {{year: number, month: number, day: number}|null}
 */
function dateParts(value) {
  const match = DATE_TEXT.exec(String(value ?? "").trim());
  if (!match) return null;
  const [year, month, day] = match.slice(1).map(Number);
  const check = new Date(Date.UTC(year, month - 1, day));
  if (
    check.getUTCFullYear() !== year ||
    check.getUTCMonth() !== month - 1 ||
    check.getUTCDate() !== day
  ) {
    return null;
  }
  return { year, month, day };
}

/** The same calendar date, `days` days later (or earlier). */
function shiftDate(parts, days) {
  const shifted = new Date(Date.UTC(parts.year, parts.month - 1, parts.day + days));
  return {
    year: shifted.getUTCFullYear(),
    month: shifted.getUTCMonth() + 1,
    day: shifted.getUTCDate(),
  };
}

/**
 * The instant at which the wall clock in `timeZone` reads midnight on that date.
 *
 * The old `after:`/`before:`/`on:` branches used `new Date("2026-12-01T00:00:00")`,
 * which is midnight in whatever zone the server happens to run in — an accident of
 * deployment deciding which day a parent meant. Two corrections are applied because one
 * is not enough on a day the clocks change: the first lands within an hour of the
 * answer (an offset is at most fourteen), and the second re-reads the offset at the
 * instant the first produced.
 *
 * @param {{year: number, month: number, day: number}} parts
 * @param {string} timeZone
 */
function zonedMidnight(parts, timeZone) {
  const target = Date.UTC(parts.year, parts.month - 1, parts.day);
  const first = target - tzOffsetMs(new Date(target), timeZone);
  return new Date(target - tzOffsetMs(new Date(first), timeZone));
}

/**
 * The local midnight `days` calendar dates away from `midnight`.
 *
 * Adding `days * 24h` is not the same thing: a local day is 23 or 25 hours long on the
 * days the clocks change, so "yesterday" computed that way starts an hour into the day
 * before, and the window quietly includes — or loses — an hour of a child's evening.
 * The jump is made to the middle of the target day instead, then floored back to its
 * midnight, which stays on the calendar in any zone.
 *
 * @param {Date} midnight a local midnight from `startOfDay()`
 * @param {number} days
 * @param {string} timeZone
 */
function shiftLocalDays(midnight, days, timeZone) {
  if (days === 0) return new Date(midnight.getTime());
  const DAY = 24 * 60 * 60 * 1000;
  return startOfDay(new Date(midnight.getTime() + days * DAY + DAY / 2), timeZone);
}

/**
 * @param {string} raw the text the parent typed
 * @param {{package?: string, label?: string}[]} installed the device's app list
 * @param {string} timeZone the device's zone, because "yesterday" is theirs
 * @param {Date} [now] the instant "today" is measured from; a test passes one instead
 */
export function parseQuery(raw, installed = [], timeZone = "America/Los_Angeles", now = new Date()) {
  const tokens = tokenizeQuery(raw);

  /** @type {{terms: string[], package: string|null, packageLabel: string|null, type: string|null, from: Date|null, to: Date|null, unknown: string[], resolved: Record<string,string>, filters: {token: string, label: string, q: string}[], timeZone: string}} */
  const out = {
    terms: [],
    negate: [],
    package: null,
    packageLabel: null,
    type: null,
    types: null,
    hasSnapshot: false,
    channel: null,
    hasText: null,
    mode: "all",
    from: null,
    to: null,
    unknown: [],
    resolved: {},
    filters: [],
    timeZone,
  };

  /**
   * Facets as they are read, with the tokens they were spelled with. They become
   * removable chips at the end, because a chip's query is the whole line minus its own
   * tokens, and that is only knowable once the line has been read.
   */
  const chips = [];

  const MODES = ["all", "any", "fuzzy", "semantic", "hybrid"];

  const today = startOfDay(now, timeZone);
  /** The local midnight `days` calendar dates away from today. */
  const dayFrom = (days) => shiftLocalDays(today, days, timeZone);

  for (let i = 0; i < tokens.length; i += 1) {
    const token = tokens[i];
    const word = token.value;
    const lower = word.toLowerCase();

    if (lower.startsWith("in:") || lower.startsWith("app:")) {
      // `in:` and `app:` are two spellings of one question, so they share a branch and
      // the same resolution order (see appMatch): two answers to one filter would let
      // the same query name two different phones.
      const prefix = lower.startsWith("in:") ? "in:" : "app:";
      const needle = word.slice(prefix.length);
      const match = appMatch(needle, installed);
      if (match) {
        const label = rememberApp(out, needle, match);
        chips.push({ used: [token], label: `in ${label}` });
      } else {
        out.unknown.push(`${prefix}${needle}`);
      }
      continue;
    }

    if (lower.startsWith("mode:")) {
      const wanted = lower.slice(5);
      if (MODES.includes(wanted)) {
        out.mode = wanted;
        // `mode:all` narrows nothing, so it earns no chip: a control that removes
        // nothing teaches the wrong thing about what the row is for.
        if (wanted !== "all") chips.push({ used: [token], label: `mode ${wanted}` });
      } else {
        out.unknown.push(`mode:${wanted}`);
      }
      continue;
    }

    if (lower.startsWith("channel:")) {
      const typed = word.slice(8);
      if (typed) {
        out.channel = typed;
        chips.push({ used: [token], label: `channel ${typed}` });
      }
      continue;
    }

    if (lower === "has:text") {
      out.hasText = true;
      chips.push({ used: [token], label: "with text" });
      continue;
    }
    if (lower === "has:notext") {
      out.hasText = false;
      chips.push({ used: [token], label: "without text" });
      continue;
    }

    // "-word" and "not:word" are the same thing; whichever a parent reaches for.
    if (lower.startsWith("not:") || (word.startsWith("-") && word.length > 1)) {
      const term = lower.startsWith("not:") ? word.slice(4) : word.slice(1);
      if (term) {
        out.negate.push(term);
        chips.push({ used: [token], label: `not ${term}` });
      }
      continue;
    }

    if (lower.startsWith("type:")) {
      const typed = word.slice(5);
      if (typed) {
        // One map answers every spelling (see resolveEventType). The search RPC
        // narrows by a single event name (`p_type` is a scalar equality), so a
        // word that means several types — or a snapshot-bearing SCREEN_TEXT —
        // keeps the literal behaviour it has always had: the typed word,
        // uppercased. The `?type=` parameter on the diary route resolves the
        // same map where the filter can be applied to the whole read.
        const spec = resolveEventType(typed);
        if (spec && spec.types.length === 1 && !spec.hasSnapshot) {
          out.type = spec.types[0];
          out.types = null;
          out.hasSnapshot = false;
        } else if (spec && spec.types.length > 0) {
          out.type = null;
          out.types = spec.types;
          out.hasSnapshot = Boolean(spec.hasSnapshot);
        } else {
          out.type = typed.toUpperCase();
          out.types = null;
          out.hasSnapshot = false;
        }
        // The word the parent typed, not the event name it expanded to: "type
        // notification" is a filter they can recognise, "type
        // notification_posted" is a database constant.
        chips.push({ used: [token], label: `type ${typed}` });
      }
      continue;
    }

    // "last week" and "last month" are two words; consuming them here is what makes the
    // phrase work without quotes. A *quoted* "last week" stays a search for those words,
    // because quoting is how a parent says "these words, literally".
    if (!token.quoted && lower === "last" && i + 1 < tokens.length && !tokens[i + 1].quoted) {
      const next = tokens[i + 1].value.toLowerCase();
      if (next === "week" || next === "7" || next.startsWith("week")) {
        out.from = dayFrom(-7);
        out.to = dayFrom(1);
        chips.push({ used: [token, tokens[i + 1]], label: "last week" });
        i += 1;
        continue;
      }
      if (next === "month" || next === "30") {
        out.from = dayFrom(-30);
        out.to = dayFrom(1);
        chips.push({ used: [token, tokens[i + 1]], label: "last month" });
        i += 1;
        continue;
      }
    }

    if (lower.startsWith("after:") || lower.startsWith("since:")) {
      const prefix = lower.slice(0, 6);
      const value = word.slice(6);
      const parts = dateParts(value);
      if (parts) {
        out.from = zonedMidnight(parts, timeZone);
        chips.push({ used: [token], label: `after ${value}` });
      } else {
        out.unknown.push(`${prefix}${value}`);
      }
      continue;
    }

    if (lower.startsWith("before:") || lower.startsWith("until:")) {
      const prefix = lower.slice(0, 7);
      const value = word.slice(7);
      const parts = dateParts(value);
      if (parts) {
        out.to = zonedMidnight(parts, timeZone);
        chips.push({ used: [token], label: `before ${value}` });
      } else {
        out.unknown.push(`${prefix}${value}`);
      }
      continue;
    }

    if (lower.startsWith("on:")) {
      const value = word.slice(3);
      const parts = dateParts(value);
      if (parts) {
        // One calendar day, bounded by two local midnights: adding 24 hours would make
        // "on" a 23- or 25-hour day twice a year.
        out.from = zonedMidnight(parts, timeZone);
        out.to = zonedMidnight(shiftDate(parts, 1), timeZone);
        chips.push({ used: [token], label: `on ${value}` });
      } else {
        out.unknown.push(`on:${value}`);
      }
      continue;
    }

    if (!token.quoted && lower === "today") {
      out.from = today;
      out.to = dayFrom(1);
      chips.push({ used: [token], label: "today" });
      continue;
    }

    if (!token.quoted && lower === "yesterday") {
      out.from = dayFrom(-1);
      out.to = today;
      chips.push({ used: [token], label: "yesterday" });
      continue;
    }

    out.terms.push(word);
  }

  // A chip removes exactly the token(s) it was spelled with and leaves the rest of the
  // line as typed, so removing one filter cannot lose another or re-quote a phrase.
  out.filters = chips.map(({ used, label }) => ({
    token: used.map((t) => t.text).join(" "),
    label,
    q: tokens
      .filter((t) => !used.includes(t))
      .map((t) => t.text)
      .join(" "),
  }));

  return out;
}

/** What the search box should say back, so filters are visible, not implied. */
export function describeQuery(parsed) {
  const bits = [];
  if (parsed.terms.length) {
    // A quoted phrase keeps its own quotes inside the sentence, so "“school run”
    // homework" reads as one phrase and one word rather than one long phrase. A query
    // with no phrase stays in the single pair of quotes it has always used.
    const hasPhrase = parsed.terms.some((term) => /\s/u.test(term));
    bits.push(
      hasPhrase
        ? parsed.terms.map((term) => (/\s/u.test(term) ? `“${term}”` : term)).join(" ")
        : `“${parsed.terms.join(" ")}”`,
    );
  }
  if (parsed.package) {
    // The label the needle resolved to, never the package the query filters on:
    // "in com.example.chat" is what this printed before, and it is not a name
    // any parent typed or could recognise.
    bits.push(`in ${parsed.packageLabel ?? parsed.package}`);
  }
  if (parsed.type) bits.push(`type ${parsed.type.toLowerCase()}`);
  if (parsed.channel) bits.push(`channel ${parsed.channel}`);
  if (parsed.negate.length) bits.push(`not ${parsed.negate.join(", ")}`);
  if (parsed.hasText === true) bits.push("with text");
  if (parsed.hasText === false) bits.push("without text");
  if (parsed.mode !== "all") bits.push(`mode ${parsed.mode}`);
  // The window was built out of local midnights, so it is read back in the same zone.
  // `toISOString()` printed the UTC date of that midnight, which is the day before for
  // every zone east of Greenwich: a Tokyo parent who typed `on:2026-12-01` was told
  // their search ran "from 2026-11-30".
  const zone = parsed.timeZone ?? "UTC";
  if (parsed.from) bits.push(`from ${todayInZone(zone, parsed.from)}`);
  if (parsed.to) {
    // The end is exclusive, so the last day in the window is the one a millisecond
    // before it: subtracting 24 hours would land inside the wrong day at a DST change.
    bits.push(`to ${todayInZone(zone, new Date(parsed.to.getTime() - 1))}`);
  }
  return bits.join(" · ");
}

/** Words that narrow a search rather than being searched for. */
const FACET_PREFIXES = [
  "in:",
  "app:",
  "type:",
  "channel:",
  "after:",
  "since:",
  "before:",
  "until:",
  "on:",
  "not:",
  "has:",
  "mode:",
];
const DAY_WORDS = new Set(["today", "yesterday"]);

/** Is this word a filter (`in:chat`, `-parent`, `yesterday`) rather than a term? */
function isFacet(word) {
  const lower = word.toLowerCase();
  return FACET_PREFIXES.some((prefix) => lower.startsWith(prefix)) ||
    DAY_WORDS.has(lower) ||
    (word.startsWith("-") && word.length > 1);
}

/**
 * A term list as a query again. A phrase goes back inside the quotes it was typed in —
 * offering a phrase unquoted would turn one phrase into two independent words, which is
 * a different question from the one that was just asked.
 *
 * @param {string[]} terms
 */
function asQuery(terms) {
  return terms.map((term) => (/\s/u.test(term) ? `"${term}"` : term)).join(" ");
}

/**
 * The smaller questions to offer when a search matched nothing.
 *
 * "No matches" is true and is a dead end: the next move is to retype the query
 * with one word fewer, which is guessing. These links do the guessing out loud
 * — the same words without the filters narrowing them, one word of a two-word
 * query on its own, the words instead of the meaning model, and always the
 * whole diary. Nothing here is offered twice, and a query that is already empty
 * cannot be offered at all.
 *
 * Returns `{label, q}` pairs in the order they should be offered. `q` is the
 * query to run next; `q === ""` means the diary with no search. The view builds
 * the href, because the view owns `pageHref()`.
 *
 * @param {string} rawQuery the text in the box, exactly as typed
 * @param {ReturnType<typeof parseQuery>} parsed
 * @param {{degraded?: boolean}} [options] true when a semantic search already
 *   fell back to words, so offering "search by words" would repeat it
 * @returns {{label: string, q: string}[]}
 */
export function zeroResultRecovery(rawQuery, parsed, { degraded = false } = {}) {
  const tokens = tokenizeQuery(rawQuery);
  const offers = [];
  const taken = new Set([""]);
  const offer = (label, q) => {
    const query = String(q ?? "").trim();
    if (!query || taken.has(query) || offers.length >= 3) return;
    taken.add(query);
    offers.push({ label, q: query });
  };

  const terms = parsed.terms;
  // The words were probably right and a filter was wrong. `mode:` is not one of those
  // filters: dropping it changes nothing about which words are looked for, so it is
  // only ever offered by the line below, and only when it was not already degraded.
  const narrowing = tokens.some(
    (token) => isFacet(token.value) && !token.value.toLowerCase().startsWith("mode:"),
  );
  if (narrowing && terms.length) {
    offer(`Search for “${terms.join(" ")}” without the filters`, asQuery(terms));
  }
  // Two words are both required; one of them is usually why nothing matched.
  if (terms.length === 2) {
    for (const term of terms) offer(`Search for “${term}” on its own`, asQuery([term]));
  }
  // Meaning ranking that found nothing may still be beaten by words.
  if (parsed.mode !== "all" && !degraded) {
    const withoutMode = tokens.filter((token) => !token.value.toLowerCase().startsWith("mode:"));
    offer("Search by words instead of meaning", withoutMode.map((token) => token.text).join(" "));
  }
  // Always somewhere to stand: the diary with no search at all.
  offers.push({ label: "Show every diary entry", q: "" });
  return offers;
}
