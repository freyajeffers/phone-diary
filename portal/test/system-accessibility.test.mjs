// @ts-check
// W02-02: the stylesheet has to keep working when the screen is paper, when colour
// has been taken away, and when motion makes someone ill.
//
// None of those is a preference the portal can observe from JavaScript, and none of
// them may depend on a client script: the only place that can honour them is the
// stylesheet the browser is already reading. These tests pin the contract, not the
// pixels — there is no browser in this suite, so what is asserted is that the rules
// exist, name the right system keywords, and stay reachable through the cascade.

import assert from "node:assert/strict";
import test from "node:test";

import { CSS, THEME_TOKENS, layout } from "../src/views.js";

/** One complete rule block, from its at-rule through the matching closing brace. @param {string} query */
function mediaBlock(query) {
  const start = CSS.indexOf(query);
  assert.notEqual(start, -1, `CSS has no ${query} block`);
  let depth = 0;
  for (let i = CSS.indexOf("{", start); i < CSS.length; i += 1) {
    if (CSS[i] === "{") depth += 1;
    if (CSS[i] === "}") {
      depth -= 1;
      if (depth === 0) return CSS.slice(start, i + 1);
    }
  }
  assert.fail(`${query} is never closed`);
}

/** Relative luminance of a `#rrggbb` colour, per WCAG 2.x. @param {string} hex */
function luminance(hex) {
  const channels = [1, 3, 5].map((at) => parseInt(hex.slice(at, at + 2), 16) / 255);
  const [r, g, b] = channels.map((c) => (c <= 0.03928 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4));
  return 0.2126 * r + 0.7152 * g + 0.0722 * b;
}

/** WCAG contrast ratio between two `#rrggbb` colours. @param {string} a @param {string} b */
function contrast(a, b) {
  const [light, dark] = [luminance(a), luminance(b)].sort((x, y) => y - x);
  return (light + 0.05) / (dark + 0.05);
}

/** Composite a foreground over a surface at `alpha`, as a hex colour. @param {string} foreground @param {string} surface @param {number} alpha */
function composite(foreground, surface, alpha) {
  return `#${[1, 3, 5]
    .map((at) => Math.round(Number.parseInt(foreground.slice(at, at + 2), 16) * alpha + Number.parseInt(surface.slice(at, at + 2), 16) * (1 - alpha)).toString(16).padStart(2, "0"))
    .join("")}`;
}

test("every theme says what sits on its accent, and the pair can be read", () => {
  // `--on-accent` is the foreground for a filled accent surface. It is declared beside
  // every `--accent`, in all five themes, and measured rather than assumed: a literal
  // white was 2:1 on the pale dark-theme green.
  const blocks = CSS.split("}").filter((block) => /--accent:\s*#[0-9a-f]{6}/i.test(block));
  assert.ok(blocks.length >= 5, `expected five theme blocks, saw ${blocks.length}`);

  for (const block of blocks) {
    const accent = block.match(/--accent:\s*(#[0-9a-f]{6})/i)?.[1];
    const onAccent = block.match(/--on-accent:\s*(#[0-9a-f]{6})/i)?.[1];
    assert.ok(accent, "a theme block declares --accent without a colour");
    assert.ok(onAccent, `a block with --accent ${accent} declares no --on-accent`);
    // The older name still resolves, so nothing that reads --accent-fg starts lying.
    assert.match(block, /--accent-fg:\s*var\(--on-accent\)/);
    const ratio = contrast(onAccent, accent);
    assert.ok(ratio >= 4.5, `${onAccent} on ${accent} measured ${ratio.toFixed(2)}:1, below AA`);
  }
});

test("printing drops the controls and prints one ink on white", () => {
  const print = mediaBlock("@media print");

  // The chrome and every control that only means something on a screen.
  const text = print;
  for (const selector of ["header.bar", "footer", ".subnav", ".skip-link", ".pager", "form", "button", ".button"]) {
    assert.ok(
      new RegExp(`${selector.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}[^{}]*\\{[^}]*display:\\s*none`).test(text),
      `print should hide ${selector}`,
    );
  }
  // A dark theme printed as-is is a page of near-black rectangles.
  assert.match(print, /background:\s*#fff/);
  assert.match(print, /color:\s*#000/);
  assert.doesNotMatch(print, /var\(--(?:bg|fg|card|accent)\)/, "print must not inherit the screen's colours");
  // A card cut in half by a page break reads as two cards; a table repeats its headings.
  assert.match(print, /break-inside:\s*avoid/);
  assert.match(print, /thead\s*\{[^}]*display:\s*table-header-group/);
});

test("print resets themed surfaces and keeps the state graphics in ink", () => {
  const print = mediaBlock("@media print");

  // One ink on white. The reset is not !important, so the component rules below can
  // re-draw the few backgrounds that carry meaning; a dark theme must not print a dark
  // publish bar with black text, a light quotation on a white box, or pastel notice ink.
  assert.match(print, /html,\s*body,\s*body\s*\*\s*\{[^}]*background-color:\s*transparent[^}]*color:\s*#000;\s*\}/s);
  assert.match(print, /\.timeline blockquote \{ color: #000; \}/);
  assert.match(print, /\.bedtime-bar > span\.night \{ background: #000; \}/);
  assert.match(print, /\.switch:has\(> input:checked\) \.switch-track \{ background: #000; border-color: #000; \}/);
  assert.match(print, /\.empty, \.mirror, \.policy-actions \{ background: #fff; border-color: #000; \}/);
});

test("forced colours keep their boundaries and focus, in system keywords", () => {
  const block = mediaBlock("@media (forced-colors: active)");

  for (const keyword of ["CanvasText", "Highlight", "ButtonText"]) {
    assert.ok(block.includes(keyword), `forced-colors should use the ${keyword} system colour`);
  }
  assert.match(block, /border-color:\s*CanvasText/, "card and field boundaries");
  assert.match(block, /outline:\s*2px solid Highlight/, "the keyboard focus ring");
  assert.match(block, /border:\s*1px solid ButtonText/, "a filled control keeps an edge");
  // The token block names system colours; a hex here would be the bug.
  assert.match(block, /--on-accent:\s*Canvas\b/);
  assert.match(block, /--accent-fg:\s*var\(--on-accent\)/);
  assert.doesNotMatch(block, /--accent:\s*#/);
});

test("meters stay fully opaque and meet non-text contrast in normal, forced-colour, and print modes", () => {
  const normal = CSS.match(/\.meter\s*\{([^}]*)\}/)?.[1] ?? "";
  const opacity = Number(normal.match(/opacity:\s*([\d.]+)/)?.[1]);
  assert.equal(opacity, 1, "normal meters are not faded");
  assert.match(normal, /background:\s*currentColor/, "the meter uses the row's readable ink");

  for (const [name, tokens] of Object.entries(THEME_TOKENS)) {
    const visible = composite(tokens.fg, tokens.card, opacity);
    const ratio = contrast(visible, tokens.card);
    assert.ok(ratio >= 3, `${name}: a normal meter measures ${ratio.toFixed(2)}:1 against its card`);
  }

  const forced = mediaBlock("@media (forced-colors: active)");
  assert.match(forced, /--fg:\s*CanvasText/);
  assert.match(forced, /--card:\s*Canvas/);
  assert.doesNotMatch(forced, /\.meter\s*\{[^}]*opacity:\s*(?!1(?:\.0+)?\b)[\d.]+/);

  const print = mediaBlock("@media print");
  assert.match(print, /\.meter\s*\{[^}]*background:\s*#000[^}]*opacity:\s*1/);
});

test("reduced motion leaves nothing to wait for", () => {
  const block = mediaBlock("@media (prefers-reduced-motion: reduce)");

  assert.match(block, /\*,\s*\*::before,\s*\*::after/);
  assert.match(block, /animation-duration:\s*\.01ms\s*!important/);
  assert.match(block, /animation-iteration-count:\s*1\s*!important/);
  assert.match(block, /transition-duration:\s*\.01ms\s*!important/);
  assert.match(block, /scroll-behavior:\s*auto\s*!important/);
});

test("the new queries add no inline style and no remote asset", () => {
  const html = layout({ title: "Home", familyId: "family-1", body: "<h1>Home</h1>" });
  assert.doesNotMatch(html, /\sstyle="/, "CSP stays default-src 'self': no inline style attributes");
  assert.match(html, /href="\/assets\/portal\.css"/);
  assert.doesNotMatch(CSS, /url\(\s*['"]?https?:/i, "the stylesheet fetches nothing off-site");
});
