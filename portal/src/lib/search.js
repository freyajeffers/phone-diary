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

  /** @type {{terms: string[], package: string|null, type: string|null, from: Date|null, to: Date|null, unknown: string[], resolved: Record<string,string>}} */
  const out = {
    terms: [],
    negate: [],
    package: null,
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
      const match =
        installed.find((a) => (a.package ?? "").toLowerCase() === needle.toLowerCase()) ??
        installed.find((a) => (a.label ?? "").toLowerCase() === needle.toLowerCase()) ??
        installed.find((a) => (a.label ?? "").toLowerCase().includes(needle.toLowerCase()));

      if (match) {
        out.package = match.package;
        out.resolved[needle] = match.label || match.package;
      } else {
        out.unknown.push(`in:${needle}`);
      }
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
      const needle = word.slice(4);
      const match =
        installed.find((a) => (a.package ?? "").toLowerCase() === needle.toLowerCase()) ??
        installed.find((a) => (a.label ?? "").toLowerCase().includes(needle.toLowerCase()));
      if (match) {
        out.package = match.package;
        out.resolved[needle] = match.label || match.package;
      } else {
        out.unknown.push(`app:${needle}`);
      }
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
  if (parsed.package) bits.push(`in ${parsed.resolved[parsed.package] ?? parsed.package}`);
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
