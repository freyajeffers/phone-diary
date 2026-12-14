// @ts-check
// The translation surface: one `t()`, one `tp()`, and the request's locale.
//
// The locale is carried in an `AsyncLocalStorage` rather than threaded through every
// renderer for the same reason the request id is (`lib/request-context.js`): a sentence is
// written forty functions below the middleware that chose the language, and a signature
// that grew a `locale` argument at every level would be a signature every new renderer
// forgets. Outside a request — a unit test, a CLI — the store is absent and the locale is
// `en`, which is also the catalog source.
//
// A missing key renders as `⟦key⟧` rather than English or an empty string: the marker is
// visible in a screenshot and greppable in a test, and silently serving the source language
// is the failure mode that lets a translation hole ship.

import { AsyncLocalStorage } from "node:async_hooks";

import { directionOf, matchLocale } from "./locale.js";
import { choosePlural } from "./plural.js";
import { pseudoCatalog } from "./pseudo.js";
import en from "./locales/en.js";
import es from "./locales/es.js";

/** The catalogs written by hand. Pseudo-locales are generated from `en` below.
 * @type {Readonly<Record<string, Record<string, string | Record<string, string>>>>} */
const MESSAGES = Object.freeze({ en, es });

/** @type {Map<string, Record<string, string | Record<string, string>>>} */
const pseudoCache = new Map();

/** The fallback locale, and the source every catalog is written against. */
export const SOURCE_LOCALE = "en";

/** @type {AsyncLocalStorage<{locale: string}>} */
const store = new AsyncLocalStorage();

/**
 * The catalog for a locale, falling back to English.
 *
 * @param {unknown} locale
 * @returns {Record<string, string | Record<string, string>>}
 */
export function catalogFor(locale) {
  const tag = matchLocale(locale) ?? SOURCE_LOCALE;
  if (Object.hasOwn(MESSAGES, tag)) {
    return /** @type {Record<string, string | Record<string, string>>} */ (MESSAGES[tag]);
  }
  const cached = pseudoCache.get(tag);
  if (cached) return cached;
  const generated = pseudoCatalog(tag, en);
  pseudoCache.set(tag, generated);
  return generated;
}

/**
 * Replace `{named}` placeholders.
 *
 * Only a key present in `params` is substituted: a template that names a value the caller
 * did not pass keeps its placeholder, so the gap is visible instead of reading as the word
 * "undefined". Values are stringified and never evaluated.
 *
 * @param {string} template
 * @param {Record<string, unknown>} params
 * @returns {string}
 */
export function fill(template, params) {
  return String(template).replace(/\{([a-zA-Z][a-zA-Z0-9_]*)\}/g, (whole, name) =>
    Object.hasOwn(params, name) ? String(params[name]) : whole,
  );
}

/**
 * A sentence in a locale.
 *
 * A counted entry (`{one, other, …}`) is selected by `params.count` through CLDR. A key
 * this build does not know is marked, not guessed.
 *
 * @param {string} locale
 * @param {string} key
 * @param {Record<string, unknown>} [params]
 * @returns {string}
 */
export function translateFor(locale, key, params = {}) {
  const catalog = catalogFor(locale);
  const entry = Object.hasOwn(catalog, key) ? catalog[key] : en[key];
  if (entry === undefined) return `⟦${key}⟧`;
  const template =
    typeof entry === "string"
      ? entry
      : choosePlural(entry, matchLocale(locale) ?? SOURCE_LOCALE, Number(params.count ?? 0));
  return fill(template, params);
}

/** @returns {string} the locale of the request being served, or "en" outside one */
export function currentLocale() {
  return store.getStore()?.locale ?? SOURCE_LOCALE;
}

/**
 * Run `fn` with a locale in scope for every `t()` below it.
 * @template T
 * @param {string} locale
 * @param {() => T} fn
 * @returns {T}
 */
export function runWithLocale(locale, fn) {
  return store.run({ locale: matchLocale(locale) ?? SOURCE_LOCALE }, fn);
}

/**
 * The sentence for a key in the request's locale.
 * @param {string} key
 * @param {Record<string, unknown>} [params]
 */
export function t(key, params = {}) {
  return translateFor(currentLocale(), key, params);
}

/**
 * The sentence for a counted thing in the request's locale.
 * @param {string} key
 * @param {number} count
 * @param {Record<string, unknown>} [params]
 */
export function tp(key, count, params = {}) {
  return translateFor(currentLocale(), key, { ...params, count });
}

/**
 * The current locale's writing direction.
 * @param {string} [locale]
 */
export function currentDirection(locale = currentLocale()) {
  return directionOf(locale);
}

/** Every key the English source defines, for the completeness and usage gates. */
export const ENGLISH_KEYS = Object.freeze(Object.keys(en));
