// @ts-check
// The stylesheet's own structure, pinned.
//
// W02-27 turned one long list of rules into eight cascade layers and added the pieces that
// only work because of them: the phone menu that is a <details> and no script, cards and
// panels that measure themselves instead of the window, a two-ring focus indicator, and a
// true-black theme whose elevation is a hairline rather than a shadow.
//
// None of that can be checked by looking at a screenshot, and most of it cannot be checked
// by grepping for a declaration either: a layer boundary beats specificity, so the same
// rule can win or lose depending on which layer it sits in. These tests parse the sheet,
// so a rule that lands in the wrong layer fails here rather than in a browser somebody
// happens to open.

import assert from "node:assert/strict";
import test from "node:test";

import { CSS, THEME_TOKENS, layout, overviewPage } from "../src/views.js";

const LAYERS = ["reset", "tokens", "themes", "base", "layout", "components", "utilities", "overrides"];

/** CSS with comments removed, so a rule quoted in a comment cannot satisfy a test. @param {string} css */
function code(css) {
  return css.replace(/\/\*[\s\S]*?\*\//g, "");
}

/**
 * Every block head that opens at the top level of the sheet, in order.
 *
 * A head is the text between the previous closing brace and the `{` that opens a block, so
 * a stylesheet whose rules all live inside `@layer` blocks reports only those blocks. A
 * rule left outside one reports itself, which is what the first test exists to catch.
 *
 * @param {string} css
 * @returns {string[]}
 */
function topLevelHeads(css) {
  const text = code(css);
  /** @type {string[]} */
  const heads = [];
  let depth = 0;
  let buffer = "";
  for (const character of text) {
    if (character === "{") {
      if (depth === 0) {
        heads.push(buffer.trim());
        buffer = "";
      }
      depth += 1;
      continue;
    }
    if (character === "}") {
      depth -= 1;
      buffer = "";
      continue;
    }
    if (depth === 0) buffer += character;
  }
  return heads;
}

/**
 * One complete block, from its opening text through the matching closing brace.
 *
 * @param {string} css
 * @param {string} marker
 * @returns {{ head: string, body: string }}
 */
function block(css, marker) {
  const text = code(css);
  const at = text.indexOf(marker);
  assert.notEqual(at, -1, `the stylesheet has no block starting "${marker}"`);
  let depth = 0;
  for (let index = text.indexOf("{", at); index < text.length; index += 1) {
    if (text[index] === "{") depth += 1;
    else if (text[index] === "}") {
      depth -= 1;
      if (depth === 0) {
        return { head: text.slice(at, text.indexOf("{", at)).trim(), body: text.slice(text.indexOf("{", at) + 1, index) };
      }
    }
  }
  assert.fail(`the block starting "${marker}" is never closed`);
}

/**
 * Every declaration in one selector's own rule.
 *
 * The marker is anchored to a rule that starts a line: `".card {"` is a substring of
 * `.dashboard-grid > .card {`, and a helper that took the first substring would happily
 * report the wrong rule's body.
 *
 * @param {string} css
 * @param {string} selector
 */
function declarations(css, selector) {
  return block(css, `\n  ${selector}`).body;
}

/** Relative luminance of a `#rrggbb` colour, per WCAG 2.x. @param {string} hex */
function luminance(hex) {
  const channels = [1, 3, 5].map((at) => parseInt(hex.slice(at, at + 2), 16) / 255);
  const [r, g, b] = channels.map((c) => (c <= 0.03928 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4));
  return 0.2126 * r + 0.7152 * g + 0.0722 * b;
}

// ---------------------------------------------------------------------------
// The cascade
// ---------------------------------------------------------------------------

test("the sheet declares its eight layers once, in order, and has nothing outside them", () => {
  const statement = CSS.trimStart().match(/^@layer\s+([a-z,\s]+);/);
  assert.ok(statement, "the stylesheet opens with an @layer statement, which is what fixes the order");
  assert.deepEqual(
    statement[1].split(",").map((name) => name.trim()),
    LAYERS,
    "the order is the architecture: a later layer beats an earlier one whatever the specificity",
  );

  const heads = topLevelHeads(CSS.slice(CSS.indexOf(statement[0]) + statement[0].length));
  assert.deepEqual(
    heads,
    LAYERS.map((name) => `@layer ${name}`),
    "every rule lives in one of the eight layers, and each layer is declared once",
  );
});

test("a rule outside a layer is caught, so the check above cannot pass by being broken", () => {
  // The negative control: the parser has to see the rule that is not in a layer, or an
  // empty list of offenders means nothing.
  const strays = topLevelHeads("@layer reset, base;\n@layer base { body { margin: 0 } }\np.lede { color: red }")
    .filter((head) => !head.startsWith("@layer "));
  assert.deepEqual(strays, ["p.lede"]);
  // And one layer's rules stay in that layer: the scanner does not confuse nesting.
  assert.deepEqual(
    topLevelHeads("@layer base { body { margin: 0 } @media print { body { color: #000 } } }"),
    ["@layer base"],
  );
});

test("no rule shouts its way out of the cascade except the motion preference", () => {
  // `!important` defeats the layer order, which is the one thing this file exists to fix.
  // The reduced-motion block is the single exception, and it is a preference a later wave
  // must not be able to override — that is what its own comment says.
  const important = [...code(CSS).matchAll(/[^;{}]*!important/g)].map((match) => match[0]);
  assert.ok(important.length > 0, "reduced motion is still enforced");
  const motion = block(CSS, "@media (prefers-reduced-motion: reduce)").body;
  for (const rule of important) {
    assert.ok(motion.includes(rule.trim()), `${rule.trim()} uses !important outside the reduced-motion block`);
  }
});

// ---------------------------------------------------------------------------
// Scrolling and focus
// ---------------------------------------------------------------------------

test("the page cannot be dragged sideways and a focused thing is never hidden behind the edge", () => {
  // WCAG 2.2 AA 2.4.11: following a #hash or tabbing to a link scrolls the target clear of
  // the top of the window and of the bottom edge a phone draws its own bars over.
  const html = declarations(CSS, "html { overflow-x: clip");
  assert.match(html, /scroll-padding-top:\s*5rem/);
  assert.match(html, /scroll-padding-bottom:\s*5\.5rem/);
  // `clip` rather than `hidden`: hidden makes the root a scroll container and breaks
  // position: sticky in the chrome that arrives in a later wave.
  assert.doesNotMatch(html, /overflow-x:\s*hidden/);
});

test("the focus indicator is two rings, and High Contrast names them in system colours", () => {
  const halo = declarations(CSS, "a:focus-visible, button:focus-visible");
  // The outer ring is the accent — the colour the whole product uses for "this is the
  // active thing" — and the inner ring is the surface, so the indicator separates from a
  // control that is itself filled with the accent.
  assert.match(halo, /outline:\s*2px solid var\(--accent\)/);
  assert.match(halo, /outline-offset:\s*2px/);
  assert.match(halo, /box-shadow:\s*0 0 0 2px var\(--focus-inner\)/);
  assert.match(code(CSS), /--focus-inner:\s*var\(--bg\)/);

  // Forced colours discard box-shadow, so the second ring has to come back as an outline
  // the platform can paint.
  const forced = block(CSS, "@media (forced-colors: active)").body;
  assert.match(forced, /outline:\s*2px solid Highlight/);
  assert.match(forced, /box-shadow:\s*none/);
});

// ---------------------------------------------------------------------------
// The CSP
// ---------------------------------------------------------------------------

test("no page writes a style attribute and the stylesheet fetches nothing", () => {
  const pages = [
    layout({ title: "Home", familyId: "fam1", body: "<h1>Home</h1>" }),
    overviewPage({
      devices: [{ id: "d1", nickname: "Phone", model: "Pixel", policy_state: "active" }],
      usage: {},
      family: { id: "fam1", name: "House" },
      email: "parent@example.com",
      csrf: "csrf",
      asks: [],
    }),
  ];
  for (const page of pages) assert.doesNotMatch(page, /\sstyle="/, "the CSP is default-src 'self'");
  // A `data:` stylesheet, an imported font or a remote image is the same failure in CSS.
  // Comments are stripped first: the chart section explains in prose why a `url(#hatch)`
  // attribute is not a rule that could be written here.
  assert.doesNotMatch(code(CSS), /url\s*\(/, "the stylesheet embeds and fetches nothing");
  assert.doesNotMatch(code(CSS), /@import/, "one sheet, served from /assets/portal.css");
});
