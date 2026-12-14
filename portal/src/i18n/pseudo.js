// @ts-check
// Pseudo-locales, generated from the English catalog at read time.
//
// They are not translations and are never offered in the switcher. Their job is to make
// a layout prove itself: `en-XA` lengthens every sentence past what a translator's
// German or Finnish will need, so a button that clips or a row that wraps is caught
// before a real catalog exists; `ar-XB` keeps the words but flips the frame to right to
// left, so a margin, an arrow or a rounded corner that was written for one direction
// becomes visible.

/** Accented look-alikes, the same trick Android's `en-XA` uses. @type {Record<string, string>} */
const ACCENTS = {
  a: "á", b: "ƀ", c: "ç", d: "ð", e: "é", f: "ƒ", g: "ĝ", h: "ĥ", i: "í", j: "ĵ",
  k: "ķ", l: "ļ", m: "ɱ", n: "ñ", o: "ó", p: "þ", q: "Q", r: "ŕ", s: "š", t: "ţ",
  u: "ú", v: "ṽ", w: "ŵ", x: "ẋ", y: "ý", z: "ž",
  A: "Á", B: "Ɓ", C: "Ç", D: "Ð", E: "É", F: "Ƒ", G: "Ĝ", H: "Ĥ", I: "Í", J: "Ĵ",
  K: "Ķ", L: "Ļ", M: "Ṁ", N: "Ñ", O: "Ó", P: "Þ", Q: "Ɋ", R: "Ŕ", S: "Š", T: "Ţ",
  U: "Ú", V: "Ṽ", W: "Ŵ", X: "Ẋ", Y: "Ý", Z: "Ž",
};

/** A `{named}` placeholder: the pseudo-locales must not touch its name or its braces. */
const PLACEHOLDER = /\{[a-zA-Z][a-zA-Z0-9_]*\}/g;

/**
 * Apply a transform to the literal parts of a sentence, leaving placeholders exactly as
 * they are. A pseudo-locale that accents `count` turns `{count}` into `{çóúñţ}`, which
 * interpolates nothing and renders the braces to a reader.
 *
 * @param {string} text
 * @param {(part: string) => string} transform
 */
function transformOutsidePlaceholders(text, transform) {
  // A sentinel that cannot occur in catalog text splits the sentence into literal runs and
  // placeholders; the placeholder runs are handed back untouched.
  const marked = String(text).replace(PLACEHOLDER, (placeholder) => `\u0000${placeholder}\u0000`);
  return marked
    .split("\u0000")
    .map((part) => (/^\{[a-zA-Z][a-zA-Z0-9_]*\}$/.test(part) ? part : transform(part)))
    .join("");
}

/**
 * The expansion factor. Android's pseudo-locale adds ~30%; a third more is enough to
 * break a row without turning a sentence into nonsense. The padding is inside the
 * brackets so the brackets still frame the whole run.
 *
 * @param {string} text
 */
export function expandEnglish(text) {
  const accented = transformOutsidePlaceholders(text, (part) =>
    part.replace(/[A-Za-z]/g, (character) => ACCENTS[character] ?? character),
  );
  const target = Math.ceil(text.length * 1.35);
  const framed = `[${accented}]`;
  const pad = Math.max(0, target - framed.length);
  return pad > 0 ? `[${accented}${"·".repeat(pad)}]` : framed;
}

/** ASCII pairs whose glyphs are supposed to mirror in a right-to-left run. @type {Record<string, string>} */
const MIRROR = { "(": ")", ")": "(", "[": "]", "]": "[", "{": "}", "}": "{", "<": ">", ">": "<" };

/**
 * Bidi-isolate a run and mirror its bracket glyphs.
 *
 * `\u2067` (RLI) and `\u2069` (PDI) are the Unicode-isolate pair: they keep a run's
 * direction from leaking into the number or name beside it, which is exactly the class of
 * bug a mirrored layout ships. The brackets are mirrored as characters because the HTML
 * direction alone moves boxes, not glyphs.
 *
 * @param {string} text
 */
export function mirrorArabic(text) {
  return `\u2067${transformOutsidePlaceholders(text, (part) =>
    part.replace(/[()[\]{}<>]/g, (character) => MIRROR[character] ?? character),
  )}\u2069`;
}

/**
 * Apply a pseudo-locale transform to one catalog value.
 * @param {string} locale
 * @param {string | Record<string, string>} value
 */
export function pseudoValue(locale, value) {
  const transform = locale === "ar-XB" ? mirrorArabic : expandEnglish;
  return typeof value === "string"
    ? transform(value)
    : Object.fromEntries(Object.entries(value).map(([category, text]) => [category, transform(text)]));
}

/**
 * A whole pseudo catalog derived from the English one.
 * @param {string} locale
 * @param {Record<string, string | Record<string, string>>} source
 */
export function pseudoCatalog(locale, source) {
  /** @type {Record<string, string | Record<string, string>>} */
  const out = {};
  for (const [key, value] of Object.entries(source)) out[key] = pseudoValue(locale, value);
  return out;
}
