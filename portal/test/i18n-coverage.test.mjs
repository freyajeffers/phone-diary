// @ts-check
// Zero-budget localization coverage gate for the Parent Portal view and route layers.
//
// Every user-facing string in `portal/src/views/*.js` and HTML-producing modules in
// `portal/src/routes/*.js` must come from `t()` / `tp()` in `portal/src/i18n/`.
//
// The detector extracts every template literal (and HTML-bearing string literal) outside JS
// comments, strips non-translatable `<style>`, `<script>`, `<pre>`, and `<code>` blocks, and
// flags:
//   1. Any static text node between `>` and `<` containing words (including short labels,
//      buttons, and interpolated fragments such as `<p>${t("a")} your account.</p>`).
//   2. Any user-facing HTML attribute (`aria-label`, `placeholder`, `title`, `alt`) containing
//      static words outside `${...}` interpolations.

import assert from "node:assert/strict";
import { readdirSync, readFileSync } from "node:fs";
import { join } from "node:path";
import test from "node:test";

const VIEWS = new URL("../src/views", import.meta.url).pathname;
const ROUTES = new URL("../src/routes", import.meta.url).pathname;

/** Non-translatable brand names and protocol/format acronyms. */
const NON_TRANSLATABLE_WORDS = new Set([
  "Phone",
  "Diary",
  "GitHub",
  "QR",
  "SMS",
  "JSON",
  "CSV",
  "UTC",
  "DNS",
  "VPN",
  "URL",
  "APK",
  "HTTPS",
  "HTTP",
  "API",
  "SHA",
  "WebAuthn",
  "FIDO2",
  "Android",
  "Google",
  "CSP",
]);

/**
 * Extract template literals and HTML-bearing string literals from JS source, skipping
 * `//` and `/* *\/` comments and replacing `${...}` interpolations with a sentinel (`\uE000`).
 * @param {string} src
 * @returns {string[]}
 */
function extractMarkupLiterals(src) {
  /** @type {string[]} */
  const results = [];
  let i = 0;
  const n = src.length;

  function skipLineComment() {
    while (i < n && src[i] !== "\n") i++;
  }

  function skipBlockComment() {
    i += 2;
    while (i < n && !(src[i] === "*" && src[i + 1] === "/")) i++;
    i += 2;
  }

  /** @param {string} quote */
  function readQuotedString(quote) {
    let buf = "";
    i++;
    while (i < n) {
      if (src[i] === "\\") {
        buf += src.slice(i, i + 2);
        i += 2;
      } else if (src[i] === quote) {
        i++;
        break;
      } else {
        buf += src[i++];
      }
    }
    if (/<[a-zA-Z]/.test(buf)) results.push(buf);
  }

  function readTemplate() {
    let buf = "";
    i++;
    while (i < n) {
      if (src[i] === "\\") {
        buf += src.slice(i, i + 2);
        i += 2;
      } else if (src[i] === "`") {
        i++;
        break;
      } else if (src[i] === "$" && src[i + 1] === "{") {
        buf += "\uE000";
        i += 2;
        skipExpr(1);
      } else {
        buf += src[i++];
      }
    }
    results.push(buf);
  }

  /** @param {number} depth */
  function skipExpr(depth) {
    while (i < n && depth > 0) {
      const c = src[i];
      if (c === "/" && src[i + 1] === "/") skipLineComment();
      else if (c === "/" && src[i + 1] === "*") skipBlockComment();
      else if (c === '"' || c === "'") readQuotedString(c);
      else if (c === "`") readTemplate();
      else if (c === "{") {
        depth++;
        i++;
      } else if (c === "}") {
        depth--;
        i++;
      } else {
        i++;
      }
    }
  }

  while (i < n) {
    const c = src[i];
    if (c === "/" && src[i + 1] === "/") skipLineComment();
    else if (c === "/" && src[i + 1] === "*") skipBlockComment();
    else if (c === '"' || c === "'") readQuotedString(c);
    else if (c === "`") readTemplate();
    else i++;
  }

  return results;
}

const NON_TRANSLATABLE_TAGS = new Set(["style", "script", "pre", "code"]);

/**
 * Strip non-translatable HTML blocks (styles, scripts, code/pre technical snippets, comments)
 * using a linear character scanner rather than regex tag filters.
 * @param {string} html
 * @returns {string}
 */
function stripNonTranslatableHtml(html) {
  const lower = html.toLowerCase();
  const n = html.length;
  let out = "";
  let i = 0;

  while (i < n) {
    if (html[i] !== "<") {
      out += html[i++];
      continue;
    }

    // HTML comment: <!-- ... -->
    if (html.startsWith("<!--", i)) {
      const end = html.indexOf("-->", i + 4);
      i = end === -1 ? n : end + 3;
      continue;
    }

    // Opening tag whose name is in NON_TRANSLATABLE_TAGS.
    let j = i + 1;
    while (j < n && lower[j] >= "a" && lower[j] <= "z") j++;
    const tag = lower.slice(i + 1, j);
    const nextChar = j < n ? html[j] : "";
    const isTagBoundary =
      nextChar === ">" ||
      nextChar === "/" ||
      nextChar === " " ||
      nextChar === "\t" ||
      nextChar === "\n" ||
      nextChar === "\r";

    if (NON_TRANSLATABLE_TAGS.has(tag) && isTagBoundary) {
      const openEnd = html.indexOf(">", j);
      if (openEnd === -1) {
        i = n;
        continue;
      }
      if (html[openEnd - 1] === "/") {
        i = openEnd + 1;
        continue;
      }
      // Find matching closing tag `</tag` followed by optional whitespace and `>`.
      const closePrefix = `</${tag}`;
      let searchFrom = openEnd + 1;
      let closedAt = -1;
      while (searchFrom < n) {
        const idx = lower.indexOf(closePrefix, searchFrom);
        if (idx === -1) break;
        let k = idx + closePrefix.length;
        while (
          k < n &&
          (html[k] === " " || html[k] === "\t" || html[k] === "\n" || html[k] === "\r")
        ) {
          k++;
        }
        if (k < n && html[k] === ">") {
          closedAt = k + 1;
          break;
        }
        searchFrom = idx + closePrefix.length;
      }
      i = closedAt === -1 ? n : closedAt;
      continue;
    }

    out += html[i++];
  }

  return out;
}

/**
 * Find untranslated UI text nodes and user-facing attributes in a JS module.
 * @param {string} source
 * @returns {string[]}
 */
function untranslatedMarkup(source) {
  /** @type {string[]} */
  const findings = [];
  for (const tpl of extractMarkupLiterals(source)) {
    if (!tpl.includes("<")) continue;
    const html = stripNonTranslatableHtml(tpl);

    // 1. Static text between `>` and `<` (prose, short labels, buttons, interpolated fragments).
    for (const m of html.matchAll(/>([^<]+)</g)) {
      const cleaned = m[1]
        .replace(/\uE000/g, " ")
        .replace(/&[a-zA-Z0-9#]+;/g, " ")
        .trim();
      const words = (cleaned.match(/[A-Za-z]{2,}/g) ?? []).filter(
        (w) => !NON_TRANSLATABLE_WORDS.has(w),
      );
      if (words.length > 0) {
        findings.push(`TEXT: ${m[1].replace(/\uE000/g, "${...}").trim().slice(0, 100)}`);
      }
    }

    // 2. User-facing HTML attributes outside `${...}`.
    for (const m of html.matchAll(/\b(aria-label|placeholder|title|alt)="([^"]+)"/g)) {
      const cleaned = m[2]
        .replace(/\uE000/g, " ")
        .replace(/&[a-zA-Z0-9#]+;/g, " ")
        .trim();
      const words = (cleaned.match(/[A-Za-z]{2,}/g) ?? []).filter(
        (w) => !NON_TRANSLATABLE_WORDS.has(w),
      );
      if (words.length > 0) {
        findings.push(`ATTR(${m[1]}): ${m[2].replace(/\uE000/g, "${...}").slice(0, 100)}`);
      }
    }
  }
  return findings;
}

test("no portal view module carries untranslated markup or user-facing attributes (0 budget)", () => {
  const files = readdirSync(VIEWS)
    .filter((name) => name.endsWith(".js"))
    .sort();
  assert.ok(files.length > 0, "expected portal/src/views/*.js files");
  /** @type {string[]} */
  const offenders = [];
  for (const name of files) {
    const src = readFileSync(join(VIEWS, name), "utf8");
    for (const hit of untranslatedMarkup(src)) {
      offenders.push(`${name}: ${hit}`);
    }
  }
  assert.deepEqual(
    offenders,
    [],
    "Every view string, label, button, fragment, and user-facing attribute must use t() / tp()",
  );
});

test("no portal route module carries untranslated markup or user-facing attributes (0 budget)", () => {
  const files = readdirSync(ROUTES)
    .filter((name) => name.endsWith(".js"))
    .sort();
  assert.ok(files.length > 0, "expected portal/src/routes/*.js files");
  /** @type {string[]} */
  const offenders = [];
  for (const name of files) {
    const src = readFileSync(join(ROUTES, name), "utf8");
    for (const hit of untranslatedMarkup(src)) {
      offenders.push(`${name}: ${hit}`);
    }
  }
  assert.deepEqual(
    offenders,
    [],
    "Every route-level HTML string and user-facing attribute must use t() / tp()",
  );
});

test("the detector catches hardcoded prose, buttons, fragments, and attributes (negative control)", () => {
  assert.equal(
    untranslatedMarkup("const html = `<p>Time limits are not being enforced on this phone today.</p>`;").length,
    1,
    "must catch hardcoded prose",
  );
  assert.equal(
    untranslatedMarkup("const html = `<button>Save</button>`;").length,
    1,
    "must catch hardcoded short button labels",
  );
  assert.equal(
    untranslatedMarkup('const html = `<p>${t("a")} your account.</p>`;').length,
    1,
    "must catch concatenated sentence fragments around interpolations",
  );
  assert.equal(
    untranslatedMarkup('const html = `<button aria-label="Close">&times;</button>`;').length,
    1,
    "must catch hardcoded aria-label attribute",
  );
  assert.equal(
    untranslatedMarkup('const html = `<input placeholder="Search devices">`;').length,
    1,
    "must catch hardcoded placeholder attribute",
  );
  assert.equal(
    untranslatedMarkup('const html = `<span title="More info">?</span>`;').length,
    1,
    "must catch hardcoded title attribute",
  );
  assert.equal(
    untranslatedMarkup('const html = `<img alt="Device photo" src="/x.png">`;').length,
    1,
    "must catch hardcoded alt attribute",
  );
  assert.equal(
    untranslatedMarkup('const html = "<button>Save</button>";').length,
    1,
    "must catch HTML inside double-quoted strings",
  );
  // Positive controls: properly localized markup, code snippets, and comments must pass.
  assert.equal(
    untranslatedMarkup('const html = `<button>${t("common.save")}</button>`;').length,
    0,
    "localized button must pass",
  );
  assert.equal(
    untranslatedMarkup('const html = `<button aria-label="${t("common.close")}">&times;</button>`;').length,
    0,
    "localized attribute and HTML entity must pass",
  );
  assert.equal(
    untranslatedMarkup("const html = `<pre><code>adb shell dpm set-device-owner</code></pre>`;").length,
    0,
    "technical commands in <code>/<pre> must pass",
  );
  assert.equal(
    untranslatedMarkup(
      "const html = `<!-- internal note --><style>.card { color: red; }</style ><script>const ok = true;</script >`;",
    ).length,
    0,
    "HTML comments, <style>, and <script> blocks (including spaced end tags) must be stripped",
  );
  assert.equal(
    untranslatedMarkup("// This comment is English prose and must not be counted as UI text.").length,
    0,
    "comments are writing, not interface",
  );
});
