import assert from "node:assert/strict";
import { readdirSync, readFileSync, statSync } from "node:fs";
import { join } from "node:path";
import test from "node:test";

import en from "../src/i18n/locales/en.js";
import es from "../src/i18n/locales/es.js";
import {
  ENGLISH_KEYS,
  catalogFor,
  currentLocale,
  fill,
  runWithLocale,
  t,
  tp,
  translateFor,
} from "../src/i18n/index.js";
import {
  SUPPORTED_LOCALES,
  USER_LOCALES,
  directionOf,
  isRtl,
  matchLocale,
  negotiateLocale,
  normaliseTag,
  parseAcceptLanguage,
} from "../src/i18n/locale.js";
import { choosePlural, pluralCategory } from "../src/i18n/plural.js";
import { expandEnglish, mirrorArabic } from "../src/i18n/pseudo.js";
import { bidiIsolate, formatDate, formatDateTime, formatNumber } from "../src/i18n/datetime.js";
import { FORM_ERROR_CODES, NOTICE_KEYS } from "../src/views/copy.js";
import { CSS } from "../src/styles/sheet.js";
import { layout } from "../src/views.js";

// The i18n gate: the catalog's own parity, the pseudo-locales' expansion and mirroring,
// CLDR plural selection, the locale-aware date and number formatters, and the stylesheet's
// promise to lay out in either direction. Each rule has a negative control at the bottom, because a
// check that cannot fail reads exactly like a passing one.

// ---------------------------------------------------------------------------
// Locale identity and negotiation
// ---------------------------------------------------------------------------

test("a tag is normalised into the form Intl accepts", () => {
  assert.equal(normaliseTag("ES_mx"), "es-MX");
  assert.equal(normaliseTag("en-xa"), "en-XA");
  assert.equal(normaliseTag("not a tag"), "");
  assert.equal(normaliseTag("en--US"), "");
  assert.equal(normaliseTag(""), "");
});

test("only shipped locales match; a region falls back to its language", () => {
  assert.equal(matchLocale("en-GB"), "en");
  assert.equal(matchLocale("es-MX"), "es");
  assert.equal(matchLocale("fr"), null);
  assert.equal(matchLocale("ar"), null, "we do not ship Arabic text, so an Arabic request gets English");
  assert.equal(matchLocale("ar-xb"), "ar-XB", "the mirroring probe is matched by name");
  assert.equal(matchLocale("en-XA"), "en-XA");
});

test("Accept-Language is parsed by q, ties keep order, zero and junk are dropped", () => {
  assert.deepEqual(parseAcceptLanguage("fr;q=0.4, es;q=0.9, en;q=0.1"), ["es", "fr", "en"]);
  assert.deepEqual(parseAcceptLanguage("fr;q=0, es;q=0.5"), ["es"]);
  assert.deepEqual(parseAcceptLanguage("de;q=1.0, es;q=1.0"), ["de", "es"]);
  assert.deepEqual(parseAcceptLanguage("*;q=1, fr;q=2, es;q=0.7"), ["es"]);
});

test("explicit choice beats cookie, cookie beats browser", () => {
  assert.equal(negotiateLocale({ query: "es", cookie: "en", header: "en" }), "es");
  assert.equal(negotiateLocale({ query: "fr", cookie: "es", header: "en" }), "es");
  assert.equal(negotiateLocale({ cookie: "fr", header: "es-MX,en;q=0.5" }), "es");
  assert.equal(negotiateLocale({ header: "fr" }), "en");
});

test("direction is read from CLDR, with a list as the fallback", () => {
  assert.equal(directionOf("en"), "ltr");
  assert.equal(directionOf("es"), "ltr");
  assert.equal(directionOf("ar-XB"), "rtl");
  assert.equal(directionOf("ar"), "rtl");
  assert.equal(isRtl("he"), true);
});

test("the switcher offers only real languages", () => {
  for (const locale of USER_LOCALES) assert.ok(SUPPORTED_LOCALES.includes(locale));
  assert.ok(!USER_LOCALES.includes("en-XA"));
  assert.ok(!USER_LOCALES.includes("ar-XB"));
});

// ---------------------------------------------------------------------------
// Catalog parity
// ---------------------------------------------------------------------------

/** @param {Record<string, unknown>} source @param {Record<string, unknown>} target */
function catalogProblems(source, target) {
  const problems = [];
  for (const key of Object.keys(source)) {
    if (!Object.hasOwn(target, key)) {
      problems.push(`missing key: ${key}`);
      continue;
    }
    const sourceValue = source[key];
    const targetValue = target[key];
    if (typeof sourceValue !== typeof targetValue) {
      problems.push(`shape changed at ${key}`);
      continue;
    }
    if (typeof sourceValue === "string" && String(targetValue).trim() === "") {
      problems.push(`empty sentence at ${key}`);
    }
    if (typeof sourceValue === "string") {
      const placeholders = (text) => new Set([...String(text).matchAll(/\{([a-zA-Z][a-zA-Z0-9_]*)\}/g)].map((m) => m[1]));
      const a = placeholders(sourceValue);
      const b = placeholders(targetValue);
      if (a.size !== b.size || [...a].some((name) => !b.has(name))) {
        problems.push(`placeholders differ at ${key}: ${[...a].join(",")} vs ${[...b].join(",")}`);
      }
    } else {
      const categories = Object.keys(/** @type {Record<string, string>} */ (targetValue));
      if (!categories.includes("other")) problems.push(`no 'other' plural at ${key}`);
    }
  }
  for (const key of Object.keys(target)) {
    if (!Object.hasOwn(source, key)) problems.push(`extra key: ${key}`);
  }
  return problems;
}

test("every shipped catalog has the source's keys, placeholders and plural categories", () => {
  assert.deepEqual(catalogProblems(en, es), []);
  assert.equal(Object.keys(es).length, Object.keys(en).length);
});

test("the parity check can fail (negative control)", () => {
  const broken = { ...es, "shell.skip": "Ir al {nowhere}", extra: "x" };
  delete /** @type {Record<string, unknown>} */ (broken)["shell.footer"];
  const problems = catalogProblems(en, broken);
  assert.ok(problems.some((problem) => problem.includes("missing key: shell.footer")));
  assert.ok(problems.some((problem) => problem.includes("extra key: extra")));
  assert.ok(problems.some((problem) => problem.includes("placeholders differ at shell.skip")));
});

test("every notice and form-error code has a sentence", () => {
  for (const key of NOTICE_KEYS) assert.ok(Object.hasOwn(en, `notice.${key}`), `notice.${key}`);
  for (const code of FORM_ERROR_CODES) assert.ok(Object.hasOwn(en, `error.${code}`), `error.${code}`);
});

test("every key is used and no used key is missing", () => {
  /** @type {string[]} */
  const files = [];
  const walk = (dir) => {
    for (const name of readdirSync(dir)) {
      const path = join(dir, name);
      if (statSync(path).isDirectory()) walk(path);
      else if (name.endsWith(".js")) files.push(path);
    }
  };
  walk(new URL("../src", import.meta.url).pathname);
  const source = files.map((path) => readFileSync(path, "utf8")).join("\n");

  // Families whose member is chosen at run time from a stable code (`?notice=`,
  // `?error=`, a phone's `reason_code`, a locale option). The prefix is the
  // literal that must exist; the member cannot be, because it is data.
  const dynamic = ["notice.", "error.", "rejection.", "shell.language."];
  const orphans = ENGLISH_KEYS.filter((key) => {
    if (source.includes(`"${key}"`)) return false;
    return !dynamic.some((prefix) => key.startsWith(prefix) && source.includes(`${prefix}\${`));
  });
  assert.deepEqual(orphans, [], "a catalog key nothing renders is a sentence waiting to rot");
});

// ---------------------------------------------------------------------------
// Translation, pluralisation, pseudo-locales
// ---------------------------------------------------------------------------

test("translation interpolates named values and marks a missing key", () => {
  assert.equal(translateFor("en", "shell.signOutEmail", { email: "a@b.test" }),
    "This ends the sign-in for a@b.test in this browser only.");
  assert.equal(translateFor("es", "shell.signOutEmail", { email: "a@b.test" }),
    "Esto cierra la sesión de a@b.test solo en este navegador.");
  assert.equal(translateFor("en", "no.such.key"), "⟦no.such.key⟧");
  assert.equal(fill("{one} {two}", { one: "a" }), "a {two}", "an absent value stays visible");
});

test("the request's locale is what t() reads, and is en outside one", () => {
  assert.equal(currentLocale(), "en");
  assert.equal(t("shell.skip"), "Skip to main content");
  assert.equal(runWithLocale("es", () => t("shell.skip")), "Ir al contenido principal");
  assert.equal(currentLocale(), "en");
});

test("counted sentences use the language's own CLDR categories", () => {
  assert.equal(tp("shell.pending", 1), "1 pending");
  assert.equal(runWithLocale("es", () => tp("shell.pending", 1)), "1 pendiente");
  assert.equal(runWithLocale("es", () => tp("shell.pending", 3)), "3 pendientes");
  assert.equal(pluralCategory("en", 1), "one");
  assert.equal(pluralCategory("en", 2), "other");
  assert.equal(pluralCategory("ar", 0), "zero");
  assert.equal(pluralCategory("ar", 2), "two");
  assert.equal(pluralCategory("ar", 3), "few");
  assert.equal(pluralCategory("ar", 11), "many");
  const entry = { zero: "z", one: "o", two: "t", few: "f", many: "m", other: "x" };
  assert.deepEqual(
    [0, 1, 2, 3, 11, 100].map((count) => choosePlural(entry, "ar", count)),
    ["z", "o", "t", "f", "m", "x"],
  );
});

test("en-XA expands and accents; placeholders survive the transform", () => {
  const source = "Sign out {count}";
  const expanded = expandEnglish(source);
  assert.ok(expanded.length >= Math.ceil(source.length * 1.35));
  assert.match(expanded, /\{count\}/);
  assert.notEqual(expanded, source);
  assert.equal(translateFor("en-XA", "shell.skip").includes("{"), false);
  assert.match(translateFor("en-XA", "shell.pending", { count: 2 }), /2/);
});

test("ar-XB mirrors brackets and isolates the run", () => {
  assert.equal(mirrorArabic("Home (2)"), "\u2067Home )2(\u2069");
  const value = translateFor("ar-XB", "shell.skip");
  assert.ok(value.startsWith("\u2067") && value.endsWith("\u2069"));
});

// ---------------------------------------------------------------------------
// Disclosure copy
// ---------------------------------------------------------------------------

test("the file-sharing consent names the wider scope before a parent accepts it", () => {
  // A parent consenting to file sharing is consenting to everything the phone can
  // enumerate, not only the media folders a narrow storage grant exposed. The copy has to
  // say so, in both languages, and the metadata boundary has to survive the wider scope.
  const en = translateFor("en", "body.w11b.policy-forms.file-system-mirror");
  const es = translateFor("es", "body.w11b.policy-forms.file-system-mirror");
  // The English root names, and their Spanish spellings, in the same order.
  const roots = [
    ["shared storage", "almacenamiento compartido"],
    ["Downloads", "Descargas"],
    ["Documents", "Documentos"],
  ];
  for (const [locale, sentence] of [["en", en], ["es", es]]) {
    for (const [english, spanish] of roots) {
      const word = locale === "en" ? english : spanish;
      assert.ok(sentence.includes(word), `${locale} copy must name ${word}: ${sentence}`);
    }
  }
  assert.match(en, /by name and size/);
  // The label stays the metadata promise: a wider inventory is still names and sizes.
  assert.match(translateFor("en", "body.w11b.policy-forms.file-system-label"), /File names and storage details/);
  assert.match(translateFor("es", "body.w11b.policy-forms.file-system-label"), /Nombres de archivos/);
});

test("the disclosure-copy check can fail (negative control)", () => {
  assert.equal(translateFor("en", "no.such.disclosure.key"), "⟦no.such.disclosure.key⟧");
  assert.doesNotMatch(translateFor("en", "shell.skip"), /shared storage/);
});

test("trust disclosures and sign-in magic-link guidance are localized and accurate in en and es", () => {
  const forbidden = /passkey step-up|key retirement|GET invite|Supabase sends no link/i;
  const keys = [
    "trust.sessions.summary",
    "trust.sessions.cookie",
    "trust.sessions.timeouts",
    "trust.sessions.rls",
    "trust.sensitive.summary",
    "trust.sensitive.plaintext",
    "trust.sensitive.audit",
    "trust.retention.summary",
    "trust.retention.snapshotExpiry",
    "signIn.googleEmailLinkNote",
    "account.emailLink.direct",
    "account.emailLink.google",
  ];
  for (const locale of ["en", "es"]) {
    for (const key of keys) {
      const text = translateFor(locale, key, { email: "parent@example.com" });
      assert.ok(text && !text.startsWith("⟦"), `${locale}:${key} must translate`);
      assert.doesNotMatch(text, forbidden, `${locale}:${key} must not contain unverified or outdated claims`);
    }
    assert.match(translateFor(locale, "trust.sessions.cookie"), /AES-256-GCM/);
    assert.match(translateFor(locale, "trust.sessions.cookie"), /__Host-/);
    assert.match(translateFor(locale, "trust.sessions.timeouts"), /30/);
    assert.match(translateFor(locale, "trust.sessions.timeouts"), /12/);
    assert.match(translateFor(locale, "trust.sensitive.plaintext"), /Postgres/);
    assert.match(translateFor(locale, "trust.sensitive.audit"), /READ_SENSITIVE_DATA/);
    assert.match(translateFor(locale, "trust.retention.snapshotExpiry"), /72/);
  }
});

test("pseudo catalogs are generated per locale, not shared", () => {
  assert.notDeepEqual(catalogFor("en-XA"), catalogFor("ar-XB"));
  assert.deepEqual(catalogFor("en"), en);
});

// ---------------------------------------------------------------------------
// Dates and numbers
// ---------------------------------------------------------------------------

test("a date is written in the reader's language, not just their zone", () => {
  const english = formatDateTime("2026-12-06T18:00:00Z", { locale: "en", timeZone: "UTC" });
  const spanish = formatDateTime("2026-12-06T18:00:00Z", { locale: "es", timeZone: "UTC" });
  assert.match(english, /Dec/);
  assert.match(spanish, /dic/);
  assert.notEqual(english, spanish);
  assert.equal(formatDateTime("", { locale: "es" }), "");
  assert.match(formatDate("2026-12-06T18:00:00Z", { locale: "es", timeZone: "UTC" }), /2026/);
});

test("a number is grouped and separated by the reader's locale", () => {
  assert.equal(formatNumber(12345.5, { locale: "en" }), "12,345.5");
  assert.equal(formatNumber(12345.5, { locale: "es" }), "12.345,5");
});

test("bidi isolation wraps only a run that has one", () => {
  assert.equal(bidiIsolate("15 minutes"), "\u206815 minutes\u2069");
  assert.equal(bidiIsolate(""), "");
});

// ---------------------------------------------------------------------------
// The frame, in both directions
// ---------------------------------------------------------------------------

test("layout writes the locale and direction into the document", () => {
  const spanish = runWithLocale("es", () =>
    layout({ title: "Inicio", familyId: "fam1", current: "overview", body: "<h1>Hola</h1>" }),
  );
  assert.match(spanish, /<html lang="es" dir="ltr">/);
  assert.match(spanish, />Inicio</);
  assert.match(spanish, /Idioma/);
  assert.doesNotMatch(spanish, />Home</);

  const mirrored = runWithLocale("ar-XB", () => layout({ title: "Home", body: "<h1>Home</h1>" }));
  assert.match(mirrored, /<html lang="ar-XB" dir="rtl">/);
  assert.match(mirrored, /\u2067/);
});

// ---------------------------------------------------------------------------
// The stylesheet
// ---------------------------------------------------------------------------

/**
 * Physical direction properties in a stylesheet, outside comments.
 *
 * Logical properties are the only ones a mirrored page can honour without a second copy of
 * every rule; `left`/`right` are still allowed inside `translateX` (a transform is physical
 * by definition) but not as a position.
 *
 * @param {string} sheet
 * @returns {string[]}
 */
function physicalProperties(sheet) {
  const css = sheet.replace(/\/\*[\s\S]*?\*\//g, "");
  /** @type {string[]} */
  const found = [];
  for (const match of css.matchAll(/[;{]\s*(margin|padding)-(left|right)\s*:/g)) found.push(match[0]);
  for (const match of css.matchAll(/[;{]\s*border-(left|right)(-color|-width|-style)?\s*:/g)) found.push(match[0]);
  for (const match of css.matchAll(/text-align\s*:\s*(left|right)\b/g)) found.push(match[0]);
  for (const match of css.matchAll(/[;{]\s*(left|right)\s*:\s*[^;]+/g)) found.push(match[0]);
  for (const match of css.matchAll(/border-(top|bottom)-(left|right)-radius\s*:/g)) found.push(match[0]);
  return found;
}

test("the stylesheet uses logical direction properties", () => {
  assert.deepEqual(physicalProperties(CSS), []);
});

test("the physical-property check can fail (negative control)", () => {
  assert.equal(physicalProperties("a { margin-left: 1rem; }").length, 1);
  assert.equal(physicalProperties("a { border-left-color: red; }").length, 1);
  assert.equal(physicalProperties("a { inset-inline-start: 1rem; }").length, 0);
});

// ---------------------------------------------------------------------------
// Punitive copy
// ---------------------------------------------------------------------------

/** Words this product does not use about a child. */
const PUNITIVE = /\b(punish\w*|naughty|grounded|grounding|lazy|sneaky|snoop\w*|spy|spying|disobedien\w*|misbehav\w*|castig\w*|perezos\w*|esp[ií]a\w*)\b/i;

function stripXmlComments(text) {
  let current = text;
  while (true) {
    const next = current.replace(/<!--[\s\S]*?-->/g, "");
    if (next === current) return next;
    current = next;
  }
}

test("neither catalog nor the phone's resource strings punish a child", () => {
  /** @type {string[]} */
  const offenders = [];
  for (const [locale, catalog] of [["en", en], ["es", es]]) {
    for (const [key, value] of Object.entries(catalog)) {
      const sentences = typeof value === "string" ? [value] : Object.values(value);
      for (const sentence of sentences) {
        if (PUNITIVE.test(sentence)) offenders.push(`${locale}:${key}`);
      }
    }
  }
  const android = new URL("../../android", import.meta.url).pathname;
  const walk = (dir) => {
    for (const name of readdirSync(dir)) {
      const path = join(dir, name);
      if (statSync(path).isDirectory()) walk(path);
      else if (name === "strings.xml") {
        const text = stripXmlComments(readFileSync(path, "utf8"));
        for (const match of text.matchAll(/<string[^>]*>([\s\S]*?)<\/string>/g)) {
          if (PUNITIVE.test(match[1])) offenders.push(path);
        }
      }
    }
  };
  walk(android);
  assert.deepEqual(offenders, []);
});

test("the punitive-copy check can fail (negative control)", () => {
  assert.equal(PUNITIVE.test("You were punished for that."), true);
  assert.equal(PUNITIVE.test("You were naughty."), true);
  assert.equal(PUNITIVE.test("Nothing is being blocked."), false);
});
