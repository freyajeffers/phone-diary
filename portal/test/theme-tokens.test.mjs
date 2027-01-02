// @ts-check
// W02-19: the five themes, measured.
//
// The stylesheet used to hold two colour blocks, written out twice (once for :root and
// once for html.theme-light) and once more each for dark and OLED, so a value could be
// corrected in three places and missed in the fourth. It is generated from one table now,
// and this file is the measurement that table has to survive:
//
//   * 34 pairs in each of the five themes — 170 measurements — each held to its WCAG 2.2
//     floor (4.5:1 for ordinary text, 7:1 for the AAA pairs that carry the reading, 3:1
//     for a boundary that means something);
//   * `--accent-fg` really is #0b1f19 wherever the accent is a pale green, which is the
//     contrast fix this card exists for;
//   * the amber is one token with two names, not two ambers;
//   * both high-contrast themes are selectable from the header and paintable by the
//     stylesheet, because a theme nobody can reach is a theme that does not exist;
//   * the type scale is modular and digits are tabular, so a number does not jump.
//
// There is no browser in this suite: what is asserted is the token table and the CSS it
// generates, which is what a browser would read.

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";

import { CSS, THEME_NAMES, THEME_TOKENS, layout, preferencesPage } from "../src/views.js";
import { bundle } from "./source-bundle.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const indexSource = bundle();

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

/** The declarations of one `html.theme-<name> { … }` block, as a token map. @param {string} name */
function themeBlock(name) {
  const marker = `html.theme-${name} {`;
  const start = CSS.indexOf(marker);
  assert.notEqual(start, -1, `the stylesheet declares no ${marker}`);
  const end = CSS.indexOf("}", start);
  const body = CSS.slice(start + marker.length, end);
  /** @type {Record<string, string>} */
  const declared = {};
  for (const match of body.matchAll(/(--[a-z0-9-]+):\s*([^;]+);/g)) {
    declared[match[1]] = match[2].trim();
  }
  return declared;
}

/** `onAccent` → `--on-accent`, the same mapping the stylesheet uses. @param {string} key */
function cssName(key) {
  return `--${key.replace(/([A-Z])/g, "-$1").toLowerCase()}`;
}

const THEMES = ["light", "dark", "oled", "hc-light", "hc-dark"];

const AA_TEXT = 4.5;
const AAA_TEXT = 7.0;
const AA_NON_TEXT = 3.0;

/**
 * The 34 pairs, times five themes, is the 170 the plan claims.
 *
 * Each pair is one a page can actually draw: the reading ink on every surface, the quiet
 * ink where it is used, the action colour as a link, each container's own ink on its
 * container, the amber and the failure colour as text, the inverse surface, the boundary
 * that carries meaning, and one container pair for the tinted notice.
 *
 * @type {[string, string, number][]}
 */
const PAIRS = [
  ["fg", "bg", AAA_TEXT],
  ["fg", "card", AAA_TEXT],
  ["fg", "sunken", AAA_TEXT],
  ["muted", "bg", AA_TEXT],
  ["muted", "card", AA_TEXT],
  ["muted", "sunken", AA_TEXT],
  ["accent", "bg", AA_TEXT],
  ["accent", "card", AA_TEXT],
  ["accent", "sunken", AA_TEXT],
  ["onAccent", "accent", AA_TEXT],
  ["onAccentSoft", "accentSoft", AA_TEXT],
  ["tertiary", "bg", AA_TEXT],
  ["tertiary", "card", AA_TEXT],
  ["tertiary", "sunken", AA_TEXT],
  ["onTertiary", "tertiary", AA_TEXT],
  ["onTertiarySoft", "tertiarySoft", AA_TEXT],
  ["bad", "bg", AA_TEXT],
  ["bad", "card", AA_TEXT],
  ["bad", "sunken", AA_TEXT],
  ["onBad", "bad", AA_TEXT],
  ["onBadSoft", "badSoft", AA_TEXT],
  ["ok", "bg", AA_TEXT],
  ["ok", "card", AA_TEXT],
  ["ok", "sunken", AA_TEXT],
  ["onOk", "ok", AA_TEXT],
  ["onOkSoft", "okSoft", AA_TEXT],
  ["fg", "accentSoft", AA_TEXT],
  ["fg", "tertiarySoft", AA_TEXT],
  ["fg", "badSoft", AA_TEXT],
  ["fg", "okSoft", AA_TEXT],
  ["bad", "badSoft", AA_TEXT],
  ["rule", "bg", AA_NON_TEXT],
  ["rule", "card", AA_NON_TEXT],
  ["rule", "sunken", AA_NON_TEXT],
];

test("the five themes carry the same tokens", () => {
  assert.deepEqual([...THEME_NAMES], THEMES, "the stylesheet's themes are the five modes");
  const keys = Object.keys(THEME_TOKENS.light).sort();
  assert.ok(keys.length >= 20, `expected a full token set, saw ${keys.length}`);

  for (const name of THEMES) {
    const tokens = THEME_TOKENS[name];
    assert.deepEqual(Object.keys(tokens).sort(), keys, `${name} does not carry the same tokens as light`);
    for (const [key, value] of Object.entries(tokens)) {
      assert.match(value, /^#[0-9a-f]{6}$/, `${name} ${key} is not a six-digit colour: ${value}`);
      assert.notEqual(value, "#000000ff", "a colour is #rrggbb, not #rrggbbaa");
    }
  }
});

test("the stylesheet is generated from the table, in every theme", () => {
  for (const name of THEMES) {
    const declared = themeBlock(name);
    for (const [key, value] of Object.entries(THEME_TOKENS[name])) {
      assert.equal(declared[cssName(key)], value, `${name} ${cssName(key)} drifted from the token table`);
    }
    // The two aliases are declarations, not values: one name for what sits on the accent,
    // one name for the amber's older spelling.
    assert.equal(declared["--accent-fg"], "var(--on-accent)", `${name} should alias --accent-fg`);
    assert.equal(declared["--warn"], "var(--tertiary)", `${name} should alias --warn`);
  }
});

test("all 170 contrast pairs clear their WCAG floors", () => {
  assert.equal(PAIRS.length, 34, "the matrix is 34 pairs");
  let measured = 0;
  for (const name of THEMES) {
    const tokens = THEME_TOKENS[name];
    for (const [foreground, background, floor] of PAIRS) {
      const ratio = contrast(tokens[foreground], tokens[background]);
      measured += 1;
      assert.ok(
        ratio >= floor,
        `${name}: ${foreground} on ${background} measured ${ratio.toFixed(2)}:1, below ${floor}:1`,
      );
    }
  }
  assert.equal(measured, 170, "34 pairs in each of five themes");
});

test("the accent carries #0b1f19 wherever it is the pale green", () => {
  // The defect this card names: the primary button's text was a literal white on the pale
  // dark-theme accent — 2:1, legible to nobody.
  for (const name of ["dark", "oled", "hc-dark"]) {
    assert.equal(THEME_TOKENS[name].onAccent, "#0b1f19", `${name} accent ink`);
    assert.ok(
      contrast("#0b1f19", THEME_TOKENS[name].accent) >= AA_TEXT,
      `${name} accent pair measured ${contrast("#0b1f19", THEME_TOKENS[name].accent).toFixed(2)}:1`,
    );
  }
  // Light and HC-Light keep white, because their accents are deep.
  for (const name of ["light", "hc-light"]) {
    assert.equal(THEME_TOKENS[name].onAccent, "#ffffff", `${name} accent ink`);
  }
  // And there is no second, literal white competing with the token.
  assert.doesNotMatch(CSS, /color:\s*#fff\b/);
});

test("the amber is one token with two names", () => {
  for (const name of THEMES) {
    const declared = themeBlock(name);
    assert.equal(declared["--warn"], "var(--tertiary)");
    assert.match(declared["--tertiary"], /^#[0-9a-f]{6}$/);
  }
  // No block assigns a colour to --warn: two ambers would drift.
  assert.doesNotMatch(CSS, /--warn:\s*#/);
  // The warm amber the plan names, in the two themes that carry it.
  assert.equal(THEME_TOKENS.light.tertiary, "#8a5a1a");
  assert.equal(THEME_TOKENS.dark.tertiary, "#d8a75c");
});

test("both high-contrast themes are selectable and paintable", () => {
  for (const name of ["hc-light", "hc-dark"]) {
    assert.ok(THEME_NAMES.includes(name), `${name} is not a theme`);
    assert.ok(CSS.includes(`html.theme-${name} {`), `the stylesheet cannot paint ${name}`);
  }

  const page = layout({ title: "Preferences", familyId: "family-1", current: "preferences", body: preferencesPage({ theme: "hc-dark" }) });
  for (const name of ["light", "dark", "oled", "system", "hc-light", "hc-dark"]) {
    assert.match(page, new RegExp(`href="/theme\\?set=${name}(?:&amp;back=[^"]*)?"`), `the preferences page offers no ${name} theme`);
  }
  assert.match(page, />Contrast light<\/span>/);
  assert.match(page, />Contrast dark<\/span>/);
  assert.match(page, /href="\/theme\?set=hc-dark[^"]*" aria-current="true" data-active="true"/);

  // index.js starts a server at import time, so the cookie contract is pinned as source:
  // every name the stylesheet can paint is a name the /theme route may store.
  const themesLine = indexSource.match(/const THEMES = new Set\(\[([^\]]+)\]\)/);
  assert.ok(themesLine, "index.js no longer declares THEMES");
  for (const name of THEMES) {
    assert.ok(themesLine[1].includes(`"${name}"`), `THEMES does not accept ${name}`);
  }
  assert.ok(themesLine[1].includes('"system"'), "the system option is still a theme");
});

test("forced colours still reach every theme's boundaries", () => {
  const start = CSS.indexOf("@media (forced-colors: active)");
  assert.notEqual(start, -1);
  const end = CSS.indexOf("@media (prefers-reduced-motion", start);
  const block = CSS.slice(start, end);

  for (const name of THEMES) {
    assert.ok(block.includes(`html.theme-${name}`), `forced colours do not cover ${name}`);
  }
  assert.match(block, /--accent:\s*LinkText/);
  assert.match(block, /border-color:\s*CanvasText/);
  assert.match(block, /outline:\s*2px solid Highlight/);
  assert.doesNotMatch(block, /--accent:\s*#/, "a high-contrast mode is system colours, not ours");
});

test("the type scale is modular", () => {
  /** @type {Record<string, number>} */
  const scale = {};
  for (const match of CSS.matchAll(/(--text-[a-z0-9]+):\s*([\d.]+)rem/g)) {
    scale[match[1]] = Number(match[2]);
  }
  const steps = ["--text-2xs", "--text-xs", "--text-base", "--text-md", "--text-lg", "--text-xl", "--text-2xl"];
  assert.deepEqual(Object.keys(scale).sort(), [...steps].sort(), "the scale is those seven steps");

  const ordered = steps.map((key) => {
    assert.ok(scale[key], `${key} is not declared`);
    return scale[key];
  });
  for (let index = 1; index < ordered.length; index += 1) {
    assert.ok(ordered[index] > ordered[index - 1], "the scale must grow");
    const stride = ordered[index] / ordered[index - 1];
    assert.ok(
      Math.abs(stride - 1.125) < 0.01,
      `${steps[index]} is ${stride.toFixed(3)}× ${steps[index - 1]}, not a major second`,
    );
  }
  // The scale is used, not merely declared: the page sets its body and headings from it.
  assert.match(CSS, /body \{[^}]*font:\s*var\(--text-base\)\//);
  assert.match(CSS, /h1 \{[^}]*font-size:\s*var\(--text-2xl\)/);
  assert.match(CSS, /h2 \{[^}]*font-size:\s*var\(--text-lg\)/);
  assert.match(CSS, /table \{[^}]*font-size:\s*var\(--text-xs\)/);
});

test("digits are tabular and the spacing and radius scales sit on a 4px grid", () => {
  // Every number in this product ticks: minutes left, opens today, a revision. In
  // proportional figures the sentence moves under the reader as the number changes.
  assert.match(CSS, /body \{[^}]*font-variant-numeric:\s*tabular-nums/);

  /** @type {Record<string, number>} */
  const spaces = {};
  for (const match of CSS.matchAll(/(--space-[0-9]):\s*([\d.]+)rem/g)) {
    spaces[match[1]] = Number(match[2]);
  }
  assert.ok(Object.keys(spaces).length >= 6, "expected the whole spacing scale");
  for (const [name, value] of Object.entries(spaces)) {
    assert.ok(Math.abs((value / 0.25) % 1) < 1e-9, `${name} is ${value}rem, off the 4px grid`);
  }

  /** @type {Record<string, number>} */
  const radii = {};
  for (const match of CSS.matchAll(/(--radius-[a-z]+):\s*([\d.]+)(rem|px)/g)) {
    radii[match[1]] = match[3] === "rem" ? Number(match[2]) : Number(match[2]) / 16;
  }
  for (const [name, rem] of Object.entries(radii)) {
    if (name === "--radius-pill") continue;
    assert.ok(Math.abs((rem / 0.25) % 1) < 1e-9, `${name} is ${rem}rem, off the 4px grid`);
  }
  // The components read the scale rather than restating a value.
  assert.match(CSS, /\.card \{[^}]*border-radius:\s*var\(--radius-md\)/);
  assert.match(CSS, /\.panel \{[^}]*border-radius:\s*var\(--radius-lg\)/);
  assert.match(CSS, /input, textarea, select, button \{[^}]*border-radius:\s*var\(--radius-sm\)/);
  assert.match(CSS, /\.pill \{[^}]*border-radius:\s*var\(--radius-pill\)/);
});

test("every custom property the stylesheet reads is declared", () => {
  const declared = new Set([...CSS.matchAll(/(--[a-z0-9-]+):/g)].map((match) => match[1]));
  const read = new Set([...CSS.matchAll(/var\((--[a-z0-9-]+)/g)].map((match) => match[1]));
  const missing = [...read].filter((name) => !declared.has(name));
  assert.deepEqual(missing, [], `the stylesheet reads tokens nothing declares: ${missing.join(", ")}`);
  // And the theme tokens are the ones in the table, so a rename cannot orphan a rule.
  // The two aliases are the exception: they are names, not values, and each resolves to a
  // token that is in the table.
  const aliases = new Set(["--accent-fg", "--warn"]);
  const tableNames = new Set(Object.keys(THEME_TOKENS.light).map(cssName));
  const painted = [...read].filter((name) => THEMES.some((theme) => name in themeBlock(theme)));
  for (const name of painted) {
    if (aliases.has(name)) continue;
    assert.ok(tableNames.has(name), `${name} is declared by hand rather than by the theme table`);
  }
});
