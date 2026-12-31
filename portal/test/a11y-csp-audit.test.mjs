// @ts-check
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";

import { securityHeaders } from "../src/lib/http-security.js";
import * as views from "../src/views.js";

import { RENDERS } from "./a11y/pages.mjs";

const PAGES_SOURCE = readFileSync(new URL("./a11y/pages.mjs", import.meta.url), "utf8");
const CSP_SOURCE = readFileSync(new URL("../src/lib/http-security.js", import.meta.url), "utf8");

/** @param {string} text @param {number} index */
function lineNumber(text, index) {
  return text.slice(0, index).split("\n").length;
}

/** @param {string} text @param {string} needle */
function sourceLine(text, needle) {
  const index = text.indexOf(needle);
  return index === -1 ? 1 : lineNumber(text, index);
}

/** @param {{name: string}} render */
function renderLocation(render) {
  const needle = `name: ${JSON.stringify(render.name)}`;
  return `portal/test/a11y/pages.mjs:${sourceLine(PAGES_SOURCE, needle)} (${render.name})`;
}

function cspLocation() {
  return `portal/src/lib/http-security.js:${sourceLine(CSP_SOURCE, '"Content-Security-Policy"')}`;
}

// The Stage 1A exit gate for the portal.
//
// Every page this product shows a parent is rendered here, from `views.js`, with fixtures
// that exercise its populated branches — the pairing square, a rejected revision, a child's
// waiting ask, a home with a fix, an empty family, a refused publish — and the result is
// audited against six rules that a screenshot cannot check and nobody remembers to check
// by hand:
//
//   1. no inline `style=` and no `on…=` handler, because the CSP is `default-src 'self'`
//      and a handler the browser silently drops is a control that does nothing;
//   2. exactly one `<main>` and one `<h1>` per page, because a second main is two documents
//      to a screen reader and a second h1 is two page titles;
//   3. every `<input>`, `<select>` and `<textarea>` has an accessible name — an explicit
//      `<label for>`, a wrapping `<label>`, `aria-label` or `aria-labelledby`;
//   4. every `<form method="post">` carries a `csrf` input, because a mutation without the
//      double-submit token is a request the server must refuse;
//   5. every inline `<svg>` is either decorative (`aria-hidden="true"`) or an image with a
//      name (`role="img"` and a `<title>`);
//   6. the copy talks about "your child" without assuming a gender — a portal sold to
//      any household should not write one family role over half its readers.
//
// It is deliberately offline: the renderers are pure functions over plain data, so this
// runs in the same `node --test test/*.test.mjs` sweep as the rest of the portal units and
// needs no database, no Supabase, no network. `tools/check-ci.sh` and the workflow run that
// sweep, so a new page that breaks one of these fails the build rather than shipping.
//
// A rule is only worth having if it can fail. Each checker has a negative-control test at
// the bottom of this file: a hand-made page that breaks exactly that rule, asserted to be
// caught. That is what keeps the empty `offenders` lists below from meaning "the regex is
// broken".


// ---------------------------------------------------------------------------
// CSP and markup helpers
// ---------------------------------------------------------------------------

const REQUIRED_CSP_TOKENS = new Map([
  ["default-src", ["'self'"]],
  ["img-src", ["'self'"]],
  ["style-src", ["'self'"]],
  ["script-src", ["'self'"]],
  ["connect-src", ["'self'"]],
  ["frame-ancestors", ["'none'"]],
  ["base-uri", ["'none'"]],
  ["form-action", ["'self'"]],
]);
const DISALLOWED_CSP_TOKENS = new Set(["*", "'unsafe-inline'", "'unsafe-eval'", "'wasm-unsafe-eval'"]);

/** @param {string} csp @returns {Map<string, string[]>} */
function parseCsp(csp) {
  const directives = new Map();
  for (const rawDirective of String(csp).split(";")) {
    const tokens = rawDirective.trim().split(/\s+/).filter(Boolean);
    if (tokens.length === 0) continue;
    const [name, ...values] = tokens;
    directives.set(name.toLowerCase(), values);
  }
  return directives;
}

/** @param {string} csp @returns {string[]} */
function cspViolations(csp) {
  /** @type {string[]} */
  const failures = [];
  if (typeof csp !== "string" || csp.trim() === "") return ["missing Content-Security-Policy header"];

  const directives = parseCsp(csp);
  for (const [name, required] of REQUIRED_CSP_TOKENS) {
    const values = directives.get(name);
    if (!values) {
      failures.push(`missing ${name} directive`);
      continue;
    }
    for (const token of required) {
      if (!values.includes(token)) failures.push(`${name} must include ${token}`);
    }
  }
  for (const [name, values] of directives) {
    for (const token of values) {
      if (DISALLOWED_CSP_TOKENS.has(token.toLowerCase())) {
        failures.push(`${name} contains disallowed ${token}`);
      }
    }
  }
  return failures;
}

/** @param {string} html @param {number} index */
function excerpt(html, index) {
  const start = Math.max(0, index - 30);
  return `line ${lineNumber(html, index)} ${JSON.stringify(html.slice(start, Math.min(html.length, index + 90)).replace(/\s+/g, " "))}`;
}

/**
 * A start tag's attributes, lower-cased.
 *
 * Values are read from quoted or bare attributes; the tag's own name ends up in the map
 * too, which is harmless because every lookup is by a real attribute name. This portal is
 * generated by template literals with escaped values, so a `>` inside an attribute is
 * always `&gt;` and `[^>]*` is enough to find the end of a tag.
 *
 * @param {string} tag
 * @returns {Map<string, string>}
 */
function attributes(tag) {
  const found = new Map();
  for (const match of tag.matchAll(/([a-zA-Z_:][-a-zA-Z0-9_:.]*)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'>=`]+)))?/g)) {
    const [, name, doubleQuoted, singleQuoted, bare] = match;
    found.set(name.toLowerCase(), doubleQuoted ?? singleQuoted ?? bare ?? "");
  }
  return found;
}

/**
 * Every `style=` and `on…=` in the document.
 *
 * `style` is matched whether quoted or not, because the CSP drops both; `on…` is limited to
 * a quote after the `=` so prose that happens to contain `on…=` is not a finding.
 *
 * @param {string} html
 * @returns {string[]}
 */
function inlineViolations(html) {
  /** @type {string[]} */
  const found = [];
  for (const match of html.matchAll(/\sstyle\s*=\s*(?:"[^"]*"|'[^']*'|[^\s>]+)/gi)) {
    found.push(`inline style at ${excerpt(html, match.index ?? 0)}`);
  }
  for (const match of html.matchAll(/\son[a-z][a-z0-9:_-]*\s*=\s*(?:"[^"]*"|'[^']*'|[^\s>]+)/gi)) {
    found.push(`inline event handler ${match[0].trim()} at ${excerpt(html, match.index ?? 0)}`);
  }
  return found;
}

/**
 * How many of a tag a document has, as a start-tag count.
 *
 * @param {string} html
 * @param {string} name
 */
function countOf(html, name) {
  return (html.match(new RegExp(`<${name}\\b`, "gi")) ?? []).length;
}

/**
 * Controls with no accessible name.
 *
 * A control is named by `aria-label`, by `aria-labelledby`, by an explicit `<label for>`
 * pointing at its id, or by sitting inside a `<label>` (the implicit association; the
 * checkbox rows on these pages use it and it is exactly as binding as `for=`). A hidden
 * input is not a control a person operates, so it is not expected to have a label — its
 * presence is governed by the CSRF rule instead.
 *
 * @param {string} html
 * @returns {string[]}
 */
function textContent(fragment) {
  return fragment
    .replace(/<[^>]*>/g, " ")
    .replace(/&(?:nbsp|amp|lt|gt|quot|#39);/gi, " ")
    .replace(/\s+/g, " ")
    .trim();
}

/** @param {string} html @param {string} id @returns {boolean} */
function elementIdExists(html, id) {
  const escaped = id.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  const idPattern = new RegExp(`\\bid\\s*=\\s*["']${escaped}["']`, "i");
  return [...html.matchAll(/<([a-z][a-z0-9:-]*)\b[^>]*>/gi)].some((match) => idPattern.test(match[0]));
}

/** @param {string} html @param {string} id @returns {boolean} */
function namedElementExists(html, id) {
  const escaped = id.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  const idPattern = new RegExp(`\\bid\\s*=\\s*["']${escaped}["']`, "i");
  for (const match of html.matchAll(/<([a-z][a-z0-9:-]*)\b[^>]*>/gi)) {
    if (!idPattern.test(match[0])) continue;
    const tagName = match[1];
    const bodyStart = (match.index ?? 0) + match[0].length;
    const bodyEnd = html.toLowerCase().indexOf(`</${tagName.toLowerCase()}>`, bodyStart);
    if (bodyEnd === -1) return false;
    return textContent(html.slice(bodyStart, bodyEnd)).length > 0;
  }
  return false;
}

/** @param {string} html @returns {string[]} */
function unlabelledControls(html) {
  /** @type {string[]} */
  const found = [];
  const labelSpans = [...html.matchAll(/<label\b[^>]*>[\s\S]*?<\/label>/gi)].map((match) => ({
    start: match.index ?? 0,
    end: (match.index ?? 0) + match[0].length,
    named: textContent(match[0]).length > 0,
  }));
  const labelTargets = new Set(
    [...html.matchAll(/<label\b[^>]*>/gi)]
      .map((match) => {
        const attrs = attributes(match[0]);
        const id = attrs.get("for");
        return id && elementIdExists(match.input ?? html, id) ? id : "";
      })
      .filter(Boolean),
  );

  for (const tagName of ["input", "select", "textarea"]) {
    for (const match of html.matchAll(new RegExp(`<${tagName}\\b[^>]*>`, "gi"))) {
      const index = match.index ?? 0;
      const attrs = attributes(match[0]);
      if (tagName === "input" && (attrs.get("type") ?? "").toLowerCase() === "hidden") continue;
      const ariaLabel = attrs.get("aria-label")?.trim() ?? "";
      const ariaLabelledBy = attrs.get("aria-labelledby")?.trim() ?? "";
      if (ariaLabel || (ariaLabelledBy && ariaLabelledBy.split(/\s+/).every((id) => namedElementExists(html, id)))) continue;
      const id = attrs.get("id");
      if (id && labelTargets.has(id)) continue;
      if (labelSpans.some((span) => span.named && index > span.start && index < span.end)) continue;
      found.push(
        `<${tagName}${id ? ` id="${id}"` : attrs.get("name") ? ` name="${attrs.get("name")}"` : ""}> at ${excerpt(html, index)}`,
      );
    }
  }
  return found;
}

/**
 * POST forms whose body carries no `csrf` input.
 *
 * @param {string} html
 * @returns {string[]}
 */
function formsWithoutCsrf(html) {
  /** @type {string[]} */
  const found = [];
  for (const match of html.matchAll(/<form\b[^>]*>/gi)) {
    const attrs = attributes(match[0]);
    if ((attrs.get("method") ?? "").toLowerCase() !== "post") continue;
    const bodyStart = (match.index ?? 0) + match[0].length;
    const bodyEnd = html.indexOf("</form>", bodyStart);
    const body = html.slice(bodyStart, bodyEnd === -1 ? undefined : bodyEnd);
    const hasCsrf = [...body.matchAll(/<input\b[^>]*>/gi)].some(
      (input) => attributes(input[0]).get("name") === "csrf",
    );
    if (!hasCsrf) {
      found.push(`form ${attrs.get("action") ?? "(no action)"} at ${excerpt(html, match.index ?? 0)}`);
    }
  }
  return found;
}

/**
 * SVGs that are neither hidden nor named.
 *
 * The drawing is either decoration (`aria-hidden="true"`, which removes it from the
 * accessibility tree entirely) or an image: `role="img"` plus a `<title>`. The charts and
 * the pairing square both carry a `<title>`, so a new drawing has one obvious way to
 * comply.
 *
 * @param {string} html
 * @returns {string[]}
 */
function unnamedSvgs(html) {
  /** @type {string[]} */
  const found = [];
  for (const match of html.matchAll(/<svg\b[^>]*>/gi)) {
    const attrs = attributes(match[0]);
    if ((attrs.get("aria-hidden") ?? "").toLowerCase() === "true") continue;
    const bodyStart = (match.index ?? 0) + match[0].length;
    const bodyEnd = html.indexOf("</svg>", bodyStart);
    const body = html.slice(bodyStart, bodyEnd === -1 ? undefined : bodyEnd);
    const problems = [];
    if (attrs.get("role") !== "img") problems.push("no role=\"img\"");
    if (!/<title\b/i.test(body)) problems.push("no <title>");
    if (problems.length) found.push(`svg at ${excerpt(html, match.index ?? 0)}: ${problems.join(", ")}`);
  }
  return found;
}

/** @param {string} html @returns {string[]} */
function imagesWithoutAlt(html) {
  /** @type {string[]} */
  const found = [];
  for (const match of html.matchAll(/<img\b[^>]*>/gi)) {
    const attrs = attributes(match[0]);
    if (!attrs.has("alt")) found.push(`image without alt text at ${excerpt(html, match.index ?? 0)}`);
  }
  return found;
}

/**
 * @param {string} html
 * @param {string} tag
 * @returns {string}
 */
function withoutElement(html, tag) {
  const lower = html.toLowerCase();
  const open = `<${tag}`;
  const close = `</${tag}>`;
  let out = "";
  let index = 0;
  for (;;) {
    const start = lower.indexOf(open, index);
    const end = start === -1 ? -1 : lower.indexOf(close, start);
    if (start === -1 || end === -1) return out + html.slice(index);
    out += `${html.slice(index, start)} `;
    index = end + close.length;
  }
}

/**
 * @param {string} html
 * @returns {string}
 */
function withoutComments(html) {
  let out = "";
  let index = 0;
  for (;;) {
    const start = html.indexOf("<!--", index);
    const end = start === -1 ? -1 : html.indexOf("-->", start + 4);
    if (start === -1 || end === -1) return out + html.slice(index);
    out += `${html.slice(index, start)} `;
    index = end + 3;
  }
}

/**
 * Rule 6: rendered copy uses gender-neutral pronouns and family roles.
 *
 * The portal was written about one imaginary child and it leaked into the sentences: a
 * phone confirmed gendered limits, a mirror described what was collected on a gendered
 * device, and a mirror line said the child consented alone. A household reads every one
 * of those as a page written for someone else — and the audience this product is for is
 * any household, not the one the first draft pictured. The rule is the pronoun and
 * family-role list, scanned over the whole render (visible text *and* the names in
 * `aria-label`/`title`, because a screen reader hears those too), with `<style>`,
 * `<script>` and HTML comments
 * removed: the stylesheet's comments talk about a hypothetical parent, and that is not
 * copy.
 *
 * @param {string} html
 * @returns {string[]}
 */
function genderedCopy(html) {
  const text = withoutComments(withoutElement(withoutElement(html, "style"), "script"));
  /** @type {string[]} */
  const found = [];
  for (const match of text.matchAll(
    /\b(she|her|hers|herself|he|him|his|himself|mum|mom|dad|father|mother|daughter|son|boyfriend|girlfriend|wife|husband|sister|brother|aunt|uncle|grandma|grandmother|grandpa|grandfather)\b/gi,
  )) {
    found.push(`${match[0]} in ${excerpt(text, match.index ?? 0)}`);
  }
  return found;
}

/** @param {(html: string) => string[]} rule */
function auditPages(rule) {
  /** @type {string[]} */
  const failures = [];
  for (const render of RENDERS) {
    const found = rule(render.html);
    if (found.length) failures.push(`${renderLocation(render)}: ${found.join("; ")}`);
  }
  return failures;
}

// ---------------------------------------------------------------------------
// The rules, asserted over every render
// ---------------------------------------------------------------------------

test("the portal response CSP is strict and complete", () => {
  const csp = securityHeaders({ secureCookies: false, supabaseUrl: "https://supabase.example.test" })["Content-Security-Policy"];
  assert.deepEqual(cspViolations(csp), [], `${cspLocation()} must keep same-origin CSP without unsafe allowances: ${csp}`);
});

test("no page carries an inline style or an inline event handler", () => {
  assert.deepEqual(auditPages(inlineViolations), [], "the CSP is default-src 'self'; these would be dropped");
});

test("every page has exactly one main and one h1", () => {
  /** @type {string[]} */
  const failures = [];
  for (const render of RENDERS) {
    if (render.fullPage === false) continue;
    const mains = countOf(render.html, "main");
    const headings = countOf(render.html, "h1");
    const mainBody = render.html.match(/<main\b[^>]*>([\s\S]*?)<\/main>/i)?.[1] ?? "";
    if (mains !== 1 || headings !== 1 || countOf(mainBody, "h1") !== 1) {
      failures.push(`${renderLocation(render)}: expected exactly one <main> and one <h1> inside it; found ${mains} <main>, ${headings} total <h1>`);
    }
  }
  assert.deepEqual(failures, []);
});

test("every control has a name a screen reader can announce", () => {
  assert.deepEqual(auditPages(unlabelledControls), []);
});

test("every POST form carries its CSRF token", () => {
  assert.deepEqual(auditPages(formsWithoutCsrf), []);
});

test("every rendered image declares alt text", () => {
  assert.deepEqual(auditPages(imagesWithoutAlt), []);
});

test("every inline SVG is hidden or a named image", () => {
  const failures = auditPages(unnamedSvgs);
  // There is at least one drawing in the audit — the pairing square and the three stats
  // charts — or rule 5 would be vacuously true.
  const drawings = RENDERS.reduce((total, render) => total + countOf(render.html, "svg"), 0);
  assert.ok(drawings >= 4, `expected the audit to render the inline drawings, found ${drawings}`);
  assert.deepEqual(failures, []);
});

test("rendered copy uses gender-neutral language", () => {
  assert.deepEqual(auditPages(genderedCopy), [], "a portal for any household cannot assume a gendered role");
});

// ---------------------------------------------------------------------------
// Coverage: a page nobody renders is a page nobody audits
// ---------------------------------------------------------------------------

test("every page function in views.js is rendered and audited", () => {
  const exportedPages = Object.entries(views)
    .filter(([name, value]) => name.endsWith("Page") && typeof value === "function")
    .map(([name]) => name);
  const audited = new Set(RENDERS.map((render) => render.source).filter(Boolean));
  const missing = exportedPages.filter((name) => !audited.has(name));
  assert.deepEqual(missing, [], "add the new page to RENDERS so the exit gate covers it");
});

test("the audit renders the populated branches, not just the empty ones", () => {
  // If a fixture stops producing content, the rules above pass by checking nothing. These
  // are the counts that prove the renders above are real pages: forms, controls, drawings.
  const html = RENDERS.map((render) => render.html).join("\n");
  assert.ok(countOf(html, "form") >= 25, "the audit should walk the pages' forms");
  assert.ok(countOf(html, "input") >= 60, "the audit should walk the pages' controls");
  assert.ok(countOf(html, "svg") >= 4, "the audit should walk the pairing square and the charts");
  assert.ok(countOf(html, "table") >= 15, "the audit should walk the pages' tables");
});

// ---------------------------------------------------------------------------
// Negative controls — each rule fails when it should
// ---------------------------------------------------------------------------

const broken = {
  style: '<main><h1>t</h1><div style="color: red">x</div></main>',
  handler: "<main><h1>t</h1><button onclick=\"alert('x')\">x</button></main>",
  unsafeCsp: "default-src 'self'; img-src 'self'; style-src 'self' 'unsafe-inline'; script-src 'self'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'",
  missingCspDirective: "default-src 'self'; img-src 'self'; style-src 'self'; script-src 'self'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'",
  twoMains: "<main><h1>one</h1></main><main><h1>two</h1></main>",
  noH1: "<main><h2>subtitle only</h2></main>",
  unlabelled: '<main><h1>t</h1><input name="q"><select name="days"></select></main>',
  unlabelledTextarea: "<main><h1>t</h1><textarea name=\"raw_body\"></textarea></main>",
  formNoCsrf: '<form method="post" action="/x"><input name="a" aria-label="A"></form>',
  imageNoAlt: '<main><h1>t</h1><img src="phone.png"></main>',
  svgNoName: "<svg viewBox=\"0 0 10 10\"><rect width=\"1\" height=\"1\"/></svg>",
  svgNoTitle: "<svg role=\"img\" viewBox=\"0 0 10 10\"><rect width=\"1\" height=\"1\"/></svg>",
};

test("negative control: the CSP rule bites", () => {
  assert.match(cspViolations(broken.unsafeCsp).join("; "), /unsafe-inline/);
  assert.match(cspViolations(broken.missingCspDirective).join("; "), /form-action/);
  assert.deepEqual(cspViolations(securityHeaders({ secureCookies: false })["Content-Security-Policy"]), []);
});

test("negative control: the inline-style and handler rule bites", () => {
  assert.equal(inlineViolations(broken.style).length, 1);
  assert.equal(inlineViolations(broken.handler).length, 1);
  assert.deepEqual(inlineViolations("<main class=\"style-guide\"><h1>t</h1></main>"), []);
});

test("negative control: the one-main/one-h1 rule bites", () => {
  assert.equal(countOf(broken.twoMains, "main"), 2);
  assert.equal(countOf(broken.twoMains, "h1"), 2);
  assert.equal(countOf(broken.noH1, "h1"), 0);
});

test("negative control: the control-name rule bites", () => {
  assert.equal(unlabelledControls(broken.unlabelled).length, 2);
  assert.equal(unlabelledControls(broken.unlabelledTextarea).length, 1);
  // A wrapping label and an explicit for= both count.
  assert.deepEqual(unlabelledControls('<label for="q">Q</label><input id="q" name="q">'), []);
  assert.deepEqual(unlabelledControls('<label>Q<input name="q"></label>'), []);
  assert.deepEqual(unlabelledControls('<input name="q" aria-label="Search">'), []);
  assert.deepEqual(unlabelledControls('<h2 id="search-title">Search</h2><input name="q" aria-labelledby="search-title">'), []);
  assert.equal(unlabelledControls('<input name="q" aria-labelledby="missing-title">').length, 1);
  // A hidden input is not a control.
  assert.deepEqual(unlabelledControls('<input type="hidden" name="csrf" value="t">'), []);
});

test("negative control: the CSRF rule bites", () => {
  assert.equal(formsWithoutCsrf(broken.formNoCsrf).length, 1);
  assert.equal(
    formsWithoutCsrf('<form method="post" action="/x"><input type="hidden" name="csrf" value="t"></form>').length,
    0,
  );
  // A GET form carries no token and needs none.
  assert.equal(formsWithoutCsrf('<form method="get" action="/search"><input name="q"></form>').length, 0);
});

test("negative control: the image alt rule bites", () => {
  assert.equal(imagesWithoutAlt(broken.imageNoAlt).length, 1);
  assert.deepEqual(imagesWithoutAlt('<main><h1>t</h1><img src="phone.png" alt="Phone"></main>'), []);
  assert.deepEqual(imagesWithoutAlt('<main><h1>t</h1><img src="decoration.png" alt=""></main>'), []);
});

test("negative control: the SVG rule bites", () => {
  assert.equal(unnamedSvgs(broken.svgNoName).length, 1);
  assert.equal(unnamedSvgs(broken.svgNoTitle).length, 1);
  assert.deepEqual(unnamedSvgs('<svg aria-hidden="true"><rect/></svg>'), []);
  assert.deepEqual(unnamedSvgs('<svg role="img"><title>Screen time</title><rect/></svg>'), []);
});

test("negative control: the gendered-copy rule bites", () => {
  assert.equal(genderedCopy("<main><h1>t</h1><p>Her phone confirmed it.</p></main>").length, 1);
  // A name a screen reader reads out of an attribute is copy too.
  assert.equal(genderedCopy('<main><h1>t</h1><p aria-label="her limits">x</p></main>').length, 1);
  assert.equal(genderedCopy("<main><h1>t</h1><p>The child consented herself.</p></main>").length, 1);
  assert.equal(genderedCopy("<main><h1>t</h1><p>Dad called about the child.</p></main>").length, 1);
  // A stylesheet's comments are not copy, and a word that merely contains the letters is
  // not a pronoun: rule 6 has to be quiet on the stylesheet and on "there"/"other".
  assert.deepEqual(
    genderedCopy("<style>/* she answered the ask */</style><main><h1>t</h1><p>Other phones are there.</p></main>"),
    [],
  );
});
