// @ts-check
// Locale identity: which tags this portal ships, how one is chosen for a request, and
// which way the page reads.
//
// BCP-47 is case-insensitive but not case-free: a tag kept as the caller wrote it
// (`ES-mx`, `ar_xb`) would fail an equality test against the catalog's own key, so every
// tag that enters the system passes through `normaliseTag()` first. `Intl.Locale` is the
// authority on what is well formed; a tag it refuses is not a tag this portal matches.

/** The cookie a parent's own choice is kept in. */
export const LOCALE_COOKIE = "pd_locale";

/**
 * The locales this portal ships. `en` is the source; `es` is translated; `en-XA` and
 * `ar-XB` are pseudo-locales, generated from English at read time and never written to
 * the cookie by the switcher. They exist so a layout can be judged against 35% longer
 * strings and a mirrored direction without waiting for a translation.
 */
export const SUPPORTED_LOCALES = Object.freeze(["en", "es", "en-XA", "ar-XB"]);

/** The locales a person may choose. Pseudo-locales are for verification only. */
export const USER_LOCALES = Object.freeze(["en", "es"]);

/** Languages written right to left, for engines without `Intl.Locale().textInfo`. */
const RTL_LANGUAGES = new Set(["ar", "fa", "he", "iw", "ps", "sd", "ug", "ur", "yi"]);

/**
 * A tag in the form the catalog and `Intl` both accept: `language`, optional `Script`,
 * optional `REGION`. Underscores are accepted on input because HTML and old links use
 * them; they are never emitted.
 *
 * @param {unknown} value
 * @returns {string} the normalised tag, or "" when it is not a language tag
 */
export function normaliseTag(value) {
  const raw = String(value ?? "").trim().replace(/_/g, "-");
  if (!raw || raw.length > 35 || !/^[A-Za-z0-9-]+$/.test(raw)) return "";
  const parts = raw.split("-");
  // An empty subtag (`en--US`) is not a subtag this parser can repair: `filter` would
  // quietly turn it into `en-US`, which is a language the caller did not ask for.
  if (parts.some((part) => part === "")) return "";
  if (!/^[A-Za-z]{2,8}$/.test(parts[0])) return "";
  const [language, ...rest] = parts;
  /** @type {string[]} */
  const out = [language.toLowerCase()];
  for (const part of rest) {
    if (/^[A-Za-z]{4}$/.test(part)) out.push(part[0].toUpperCase() + part.slice(1).toLowerCase());
    else if (/^([A-Za-z]{2}|\d{3})$/.test(part)) out.push(part.toUpperCase());
    else if (/^[A-Za-z0-9]{4,8}$/.test(part)) out.push(part.toLowerCase());
    else return "";
  }
  const tag = out.join("-");
  try {
    // Throws on shapes the regex cannot see (`en--US`, a script where a region belongs).
    return new Intl.Locale(tag).toString();
  } catch {
    return "";
  }
}

/**
 * The shipped locale a tag means, or null.
 *
 * An exact match wins. Then a regional form falls back to its language (`es-MX` → `es`,
 * `en-GB` → `en`). `ar` deliberately does not become `ar-XB`: a parent who asks for
 * Arabic gets the English page, because serving English words inside an RTL frame to
 * someone who reads Arabic is a worse answer than the one language this build actually
 * speaks. `ar-XB` is matched only when it is asked for by name.
 *
 * @param {unknown} value
 * @returns {string|null}
 */
export function matchLocale(value) {
  const tag = normaliseTag(value);
  if (!tag) return null;
  const exact = SUPPORTED_LOCALES.find((locale) => locale.toLowerCase() === tag.toLowerCase());
  if (exact) return exact;
  const base = tag.split("-")[0].toLowerCase();
  if (base === "ar") return null;
  return SUPPORTED_LOCALES.find((locale) => locale === base) ?? null;
}

/**
 * Parse an `Accept-Language` header into tags, highest preference first.
 *
 * The header is attacker-controlled text; it is parsed, never executed. `q=0` means "not
 * acceptable" and is dropped, a malformed entry is skipped rather than poisoning the
 * whole header, and ties keep the order the client wrote (a stable sort, because
 * `Array.prototype.sort` is stable in every engine this ships on).
 *
 * @param {unknown} header
 * @returns {string[]}
 */
export function parseAcceptLanguage(header) {
  /** @type {{tag: string, q: number, index: number}[]} */
  const parsed = [];
  String(header ?? "")
    .split(",")
    .forEach((entry, index) => {
      const [rawTag, ...params] = entry.split(";");
      const tag = rawTag.trim();
      if (!tag || tag === "*") return;
      let q = 1;
      for (const param of params) {
        const match = /^\s*q\s*=\s*([0-9.]+)\s*$/i.exec(param);
        if (!match) continue;
        const value = Number(match[1]);
        if (!Number.isFinite(value) || value < 0 || value > 1) return;
        q = value;
      }
      if (q === 0) return;
      parsed.push({ tag, q, index });
    });
  return parsed
    .sort((a, b) => (b.q === a.q ? a.index - b.index : b.q - a.q))
    .map((entry) => entry.tag);
}

/**
 * The locale for one request.
 *
 * Precedence is explicit choice first: `?lang=` (used by the switcher and by a test that
 * must pin a locale without a cookie), then the portable choice in the cookie, then the
 * browser's own preference. Only a tag this portal ships can win; anything else falls
 * through to the next source rather than being remembered as a preference that does
 * nothing.
 *
 * @param {{ query?: unknown, cookie?: unknown, header?: unknown, fallback?: string }} sources
 * @returns {string}
 */
export function negotiateLocale({ query = "", cookie = "", header = "", fallback = "en" }) {
  const chosen = matchLocale(query) ?? matchLocale(cookie);
  if (chosen) return chosen;
  for (const tag of parseAcceptLanguage(header)) {
    const match = matchLocale(tag);
    if (match) return match;
  }
  return matchLocale(fallback) ?? "en";
}

/**
 * The writing direction of a locale.
 *
 * `Intl.Locale().textInfo` is the CLDR answer; the explicit list is the fallback for a
 * runtime without it. Pseudo-locale `ar-XB` is Arabic, so it reads right to left — that
 * is the whole reason it is the mirroring probe.
 *
 * @param {unknown} locale
 * @returns {"ltr"|"rtl"}
 */
export function directionOf(locale) {
  const tag = normaliseTag(locale);
  if (!tag) return "ltr";
  try {
    const info = /** @type {{ textInfo?: { direction?: string } }} */ (new Intl.Locale(tag)).textInfo;
    if (info?.direction === "rtl") return "rtl";
    if (info?.direction === "ltr") return "ltr";
  } catch {
    // Fall through to the list.
  }
  return RTL_LANGUAGES.has(tag.split("-")[0].toLowerCase()) ? "rtl" : "ltr";
}

/**
 * Whether a locale reads right to left.
 * @param {unknown} locale
 */
export function isRtl(locale) {
  return directionOf(locale) === "rtl";
}
