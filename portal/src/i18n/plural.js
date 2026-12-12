// @ts-check
// CLDR plural selection, through the runtime's own `Intl.PluralRules`.
//
// A portal that writes `${count} ${unit}s` is a portal that says "1 minutes". The fix is
// not a second branch for one: CLDR defines six categories (zero, one, two, few, many,
// other) and which of them a language uses is data. `Intl.PluralRules` carries that data,
// including Arabic's dual and paucal forms, so the catalog stores one sentence per
// category and this module picks the one the locale actually needs.

/**
 * The CLDR cardinal category for a count in a locale.
 * @param {unknown} locale
 * @param {number} count
 * @returns {string}
 */
export function pluralCategory(locale, count) {
  try {
    return new Intl.PluralRules(String(locale || "en"), { type: "cardinal" }).select(count);
  } catch {
    return count === 1 ? "one" : "other";
  }
}

/**
 * The sentence for a counted thing.
 *
 * `other` is the required member — CLDR guarantees every language has it — so a catalog
 * entry missing a category the language uses falls back to `other` rather than rendering
 * nothing. An entry with no `other` is a catalog bug the caller cannot paper over, and
 * returns "" so the tests and the page both show it.
 *
 * @param {string | Record<string, string> | undefined} entry
 * @param {string} locale
 * @param {number} count
 * @returns {string}
 */
export function choosePlural(entry, locale, count) {
  if (typeof entry === "string") return entry;
  if (!entry || typeof entry !== "object") return "";
  const category = pluralCategory(locale, count);
  return entry[category] ?? entry.other ?? "";
}
