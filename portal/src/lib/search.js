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
 *   anything else   full-text terms, all required, prefix-matched by the server
 */

const TYPE_ALIASES = {
  notification: "NOTIFICATION_POSTED",
  notifications: "NOTIFICATION_POSTED",
  app: "APP_FOREGROUND_STARTED",
  opened: "APP_FOREGROUND_STARTED",
  installed: "APP_INSTALLED",
  uninstalled: "APP_UNINSTALLED",
  removed: "APP_UNINSTALLED",
  location: "LOCATION_SAMPLE",
};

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
  const exact = (pick) =>
    installed.find((app) => String(pick(app) ?? "").toLowerCase() === wanted) ?? null;
  return (
    exact((app) => app.package) ??
    exact((app) => app.label) ??
    installed.find((app) => String(app.label ?? "").toLowerCase().includes(wanted)) ??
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
 */
function rememberApp(out, needle, match) {
  const label = match.label || match.package || "";
  out.resolved[needle] = label;
  out.package = match.package ?? null;
  out.packageLabel = label;
}

/** Milliseconds by which `tz` is ahead of UTC at `date`. */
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

/**
 * @param {string} raw the text the parent typed
 * @param {{package?: string, label?: string}[]} installed the device's app list
 * @param {string} timeZone the device's zone, because "yesterday" is theirs
 */
export function parseQuery(raw, installed = [], timeZone = "America/Los_Angeles") {
  const words = String(raw ?? "").trim().split(/\s+/).filter(Boolean);

  /** @type {{terms: string[], package: string|null, packageLabel: string|null, type: string|null, from: Date|null, to: Date|null, unknown: string[], resolved: Record<string,string>}} */
  const out = {
    terms: [],
    negate: [],
    package: null,
    packageLabel: null,
    type: null,
    channel: null,
    hasText: null,
    mode: "all",
    from: null,
    to: null,
    unknown: [],
    resolved: {},
  };

  const MODES = ["all", "any", "fuzzy", "semantic", "hybrid"];

  const now = new Date();
  const today = startOfDay(now, timeZone);
  const DAY = 24 * 60 * 60 * 1000;

  for (let i = 0; i < words.length; i += 1) {
    const word = words[i];
    const lower = word.toLowerCase();

    if (lower.startsWith("in:")) {
      const needle = word.slice(3).replace(/^["']|["']$/g, "");
      const match = appMatch(needle, installed);
      if (match) rememberApp(out, needle, match);
      else out.unknown.push(`in:${needle}`);
      continue;
    }

    if (lower.startsWith("mode:")) {
      const wanted = lower.slice(5);
      if (MODES.includes(wanted)) out.mode = wanted;
      else out.unknown.push(`mode:${wanted}`);
      continue;
    }

    if (lower.startsWith("channel:")) {
      out.channel = word.slice(8).replace(/^["']|["']$/g, "");
      continue;
    }

    if (lower === "has:text") {
      out.hasText = true;
      continue;
    }
    if (lower === "has:notext") {
      out.hasText = false;
      continue;
    }

    // "-word" and "not:word" are the same thing; whichever a parent reaches for.
    if (lower.startsWith("not:") || (word.startsWith("-") && word.length > 1)) {
      const term = lower.startsWith("not:") ? word.slice(4) : word.slice(1);
      if (term) out.negate.push(term);
      continue;
    }

    if (lower.startsWith("app:")) {
      // Alias for in:, because "app" is the word people reach for.
      const needle = word.slice(4).replace(/^["']|["']$/g, "");
      const match = appMatch(needle, installed);
      if (match) rememberApp(out, needle, match);
      else out.unknown.push(`app:${needle}`);
      continue;
    }

    if (lower.startsWith("type:")) {
      const raw_type = word.slice(5);
      out.type = TYPE_ALIASES[raw_type.toLowerCase()] ?? raw_type.toUpperCase();
      continue;
    }

    // "last week" and "last month" are two words; consuming them here is what
    // makes the phrase work without quotes.
    if (lower === "last" && i + 1 < words.length) {
      const next = words[i + 1].toLowerCase();
      if (next === "week" || next === "7" || next.startsWith("week")) {
        out.from = new Date(today.getTime() - 7 * DAY);
        out.to = new Date(today.getTime() + DAY);
        i += 1;
        continue;
      }
      if (next === "month" || next === "30") {
        out.from = new Date(today.getTime() - 30 * DAY);
        out.to = new Date(today.getTime() + DAY);
        i += 1;
        continue;
      }
    }

    if (lower.startsWith("after:") || lower.startsWith("since:")) {
      const value = word.slice(word.indexOf(":") + 1);
      const parsedDate = new Date(`${value}T00:00:00`);
      if (!Number.isNaN(parsedDate.getTime())) out.from = parsedDate;
      else out.unknown.push(`${lower.split(":")[0]}:${value}`);
      continue;
    }

    if (lower.startsWith("before:") || lower.startsWith("until:")) {
      const value = word.slice(word.indexOf(":") + 1);
      const parsedDate = new Date(`${value}T00:00:00`);
      if (!Number.isNaN(parsedDate.getTime())) out.to = parsedDate;
      else out.unknown.push(`${lower.split(":")[0]}:${value}`);
      continue;
    }

    if (lower.startsWith("on:")) {
      const value = word.slice(3);
      const start = new Date(`${value}T00:00:00`);
      if (!Number.isNaN(start.getTime())) {
        out.from = start;
        out.to = new Date(start.getTime() + DAY);
      } else {
        out.unknown.push(`on:${value}`);
      }
      continue;
    }

    if (lower === "today") {
      out.from = today;
      out.to = new Date(today.getTime() + DAY);
      continue;
    }

    if (lower === "yesterday") {
      out.from = new Date(today.getTime() - DAY);
      out.to = today;
      continue;
    }

    out.terms.push(word);
  }

  return out;
}

/** What the search box should say back, so filters are visible, not implied. */
export function describeQuery(parsed) {
  const bits = [];
  if (parsed.terms.length) bits.push(`“${parsed.terms.join(" ")}”`);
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
  if (parsed.from) {
    bits.push(`from ${parsed.from.toISOString().slice(0, 10)}`);
  }
  if (parsed.to) {
    bits.push(`to ${new Date(parsed.to.getTime() - 86400000).toISOString().slice(0, 10)}`);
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

/** Is this word a filter (`in:chat`, `-mum`, `yesterday`) rather than a term? */
function isFacet(word) {
  const lower = word.toLowerCase();
  return FACET_PREFIXES.some((prefix) => lower.startsWith(prefix)) ||
    DAY_WORDS.has(lower) ||
    (word.startsWith("-") && word.length > 1);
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
  const words = String(rawQuery ?? "").trim().split(/\s+/).filter(Boolean);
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
  const narrowing = words.some((word) => isFacet(word) && !word.toLowerCase().startsWith("mode:"));
  if (narrowing && terms.length) {
    offer(`Search for “${terms.join(" ")}” without the filters`, terms.join(" "));
  }
  // Two words are both required; one of them is usually why nothing matched.
  if (terms.length === 2) {
    for (const term of terms) offer(`Search for “${term}” on its own`, term);
  }
  // Meaning ranking that found nothing may still be beaten by words.
  if (parsed.mode !== "all" && !degraded) {
    const withoutMode = words.filter((word) => !word.toLowerCase().startsWith("mode:"));
    offer("Search by words instead of meaning", withoutMode.join(" "));
  }
  // Always somewhere to stand: the diary with no search at all.
  offers.push({ label: "Show every diary entry", q: "" });
  return offers;
}
