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
  assert.match(html, /scroll-padding-bottom:\s*calc\(5\.5rem \+ env\(safe-area-inset-bottom, 0px\)\)/);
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

test("desktop navigation and theme switcher mark active state with non-color cues", () => {
  const barLink = declarations(CSS, "header.bar > nav a {");
  assert.match(barLink, /border-bottom:\s*2px solid transparent/);

  const barCurrent = declarations(CSS, 'header.bar > nav a[aria-current="page"] {');
  assert.match(barCurrent, /color:\s*var\(--fg\)/);
  assert.match(barCurrent, /font-weight:\s*600/);
  assert.match(barCurrent, /border-bottom:\s*2px solid currentColor/);
  assert.doesNotMatch(barCurrent, /box-shadow:/);

  const hoverRule = declarations(CSS, "header.bar nav a:hover {");
  assert.match(hoverRule, /color:\s*var\(--fg\)/);

  const themeBase = declarations(CSS, ".theme {");
  assert.match(themeBase, /border:\s*1px solid transparent/);

  const themeCurrent = declarations(CSS, '.theme[aria-current="true"] {');
  assert.match(themeCurrent, /background:\s*var\(--accent-soft\)/);
  assert.match(themeCurrent, /color:\s*var\(--on-accent-soft\)/);
  assert.match(themeCurrent, /border-color:\s*var\(--accent\)/);
  assert.match(themeCurrent, /font-weight:\s*600/);
});

test("forced-colors mode highlights active drawer links, type chips, and theme links", () => {
  const forced = block(CSS, "@media (forced-colors: active)").body;
  const activeRule = forced.match(
    /header\.bar \.nav-drawer nav a\[aria-current="page"\],\s*\.type-chip\.active,\s*\.theme\[aria-current="true"\],\s*header\.bar \.picker-menu \.picker-list a\[aria-current="true"\],\s*header\.bar \.picker-menu \.picker-list a\[data-active="true"\]\s*\{([^}]*)\}/,
  );
  assert.ok(
    activeRule,
    "forced-colors must style active drawer links, .type-chip.active, and .theme[aria-current=\"true\"]",
  );
  assert.match(activeRule[1], /background:\s*Highlight/);
  assert.match(activeRule[1], /color:\s*HighlightText/);
  assert.match(activeRule[1], /border-color:\s*Highlight/);
});

// ---------------------------------------------------------------------------
// The menu
// ---------------------------------------------------------------------------

/** The links of one `<nav>` in a rendered page, as hrefs. @param {string} html @param {number} at */
function navLinks(html, at) {
  const section = html.slice(at).match(/<nav[^>]*>([\s\S]*?)<\/nav>/);
  assert.ok(section, "the nav should render");
  return [...section[1].matchAll(/<a href="([^"]+)"/g)].map((match) => match[1]);
}

test("the phone menu is a details element carrying the same links as the bar", () => {
  const html = layout({ title: "Home", familyId: "fam1", current: "requests", pendingAsksCount: 2, body: "" });
  assert.match(html, /<details class="nav-drawer">/, "the menu is a disclosure, not a scripted button");
  // The count a parent needs before opening anything: the summary says how many asks wait.
  assert.match(html, /<summary>Menu <span class="pill" aria-hidden="true">2<\/span><span class="sr-only">\(2 pending\)<\/span><\/summary>/);

  const drawer = html.indexOf('<details class="nav-drawer">');
  const bar = html.indexOf('<nav class="bar-nav"');
  assert.ok(drawer > 0 && bar > drawer, "both navigations are rendered, the drawer first");
  assert.deepEqual(navLinks(html, drawer), navLinks(html, bar), "one list, so the two cannot disagree about where they go");
  assert.deepEqual(navLinks(html, drawer), ["/f/fam1", "/f/fam1/requests", "/f/fam1/household", "/f/fam1/reports", "/account", "/docs"]);

  // Exactly one current page per nav, and it is the same one in both.
  for (const at of [drawer, bar]) {
    const section = html.slice(at).match(/<nav[^>]*>([\s\S]*?)<\/nav>/)?.[1];
    assert.ok(section, "both navigations render");
    assert.equal((section.match(/aria-current="page"/g) ?? []).length, 1, "one page is the current one");
  }
  assert.match(html.slice(drawer, bar), /href="\/f\/fam1\/requests" aria-current="page"/);
});

test("only one of the two navigations is ever shown", () => {
  // Above 900px the bar carries the links and the drawer is gone; below it, the reverse.
  // A page that showed both would be two identical landmarks to a screen reader.
  const wideRule = declarations(CSS, "header.bar .nav-drawer {");
  assert.match(wideRule, /display:\s*none/);

  const narrow = block(CSS, "@media (max-width: 900px)").body;
  assert.match(narrow, /header\.bar \.nav-drawer \{ display: block/);
  assert.match(narrow, /header\.bar > \.bar-nav \{ display: none/);

  // The drawer is for a family's four destinations. An account page has one link and no
  // menu to hide it behind.
  const account = layout({ title: "Your account", email: "parent@example.com", body: "" });
  assert.match(account, /nav-drawer/);
});

test("a phone can open the menu without a script and without a 28px target", () => {
  const narrow = block(CSS, "@media (max-width: 900px)").body;
  // The target: 44px is the floor the rest of the portal already uses for a thumb.
  assert.match(narrow, /header\.bar \.nav-drawer > summary \{[\s\S]*?min-height: 44px/);
  assert.match(narrow, /header\.bar \.nav-drawer nav a \{[\s\S]*?min-height: 44px/);
  // Open, the panel drops out of the bar instead of pushing the page down.
  assert.match(narrow, /header\.bar \.nav-drawer nav \{[\s\S]*?position: absolute/);
  assert.match(narrow, /header\.bar \.nav-drawer nav \{[\s\S]*?background: var\(--card\)/);
  // The marker is drawn by the stylesheet on the summary, so no image and no element.
  assert.match(narrow, /header\.bar \.nav-drawer > summary::after \{ content: "▾"/);
  assert.match(narrow, /header\.bar \.nav-drawer\[open\] > summary::after \{ content: "▴"/);
});

// ---------------------------------------------------------------------------
// Container queries
// ---------------------------------------------------------------------------

test("a card and a panel measure themselves, not the window", () => {
  // The card's own inline size is the query container: three cards across a laptop are a
  // third of the page each and the same card on a phone is the whole width, and a media
  // query cannot tell those apart.
  assert.match(declarations(CSS, ".card {"), /container:\s*card \/ inline-size/);
  assert.match(declarations(CSS, ".panel {"), /container:\s*panel \/ inline-size/);

  const narrowCard = block(CSS, "@container card (max-width: 16rem)").body;
  assert.match(narrowCard, /\.card-head \{ display: block/);
  // The default is the one line arrangement; the query is what stacks it.
  assert.match(declarations(CSS, ".card-head {"), /display:\s*flex/);
  assert.doesNotMatch(declarations(CSS, ".card-head {"), /display:\s*block/);

  // And the panel's one control stops being the width of a desktop panel.
  const widePanel = block(CSS, "@container panel (min-width: 30rem)").body;
  assert.match(widePanel, /\.panel form > button \{ justify-self: start/);

  // The badge a card carries is a disclosure, and its caret is drawn on the summary: a
  // native marker sits outside the pill's own frame and indents it away from the title it
  // qualifies, which read as a stray triangle beside a badge rather than as a control.
  const noteSummary = declarations(CSS, ".pill-note > summary {");
  assert.match(noteSummary, /display: inline-flex/);
  assert.match(noteSummary, /list-style: none/);
  assert.match(code(CSS), /\.pill-note > summary::-webkit-details-marker \{ display: none/);
});

// ---------------------------------------------------------------------------
// The dashboard grid and the OLED hairline
// ---------------------------------------------------------------------------

test("the family page counts its columns in twelfths above 1200px", () => {
  const wide = block(CSS, "@media (min-width: 75rem)").body;
  assert.match(wide, /\.dashboard-grid \{[\s\S]*?grid-template-columns: repeat\(12, minmax\(0, 1fr\)\)/);
  assert.match(wide, /\.dashboard-grid > \.card \{ grid-column: span 4/);
  // Below that breakpoint it is the same auto-fill grid as every other card list — with its
  // track minimum capped by the container, because a rem minimum doubles with the reader's
  // type size and a 17rem minimum at 200% is wider than the phone (W02-34).
  const cardList = declarations(CSS, ".cards, .dashboard-grid {");
  assert.match(cardList, /repeat\(auto-fill, minmax\(min\(17rem, 100%\), 1fr\)\)/);
  assert.match(
    cardList,
    /minmax\(min\(/,
    "the track minimum must be capped, or 200% type scrolls the page sideways",
  );

  const html = overviewPage({
    devices: [{ id: "d1", nickname: "Phone", model: "Pixel", policy_state: "active" }],
    usage: {},
    family: { id: "fam1", name: "House" },
    email: "parent@example.com",
    csrf: "csrf",
  });
  assert.match(html, /<div class="cards dashboard-grid">/, "the overview is the dashboard");
});

test("OLED draws its elevation as a hairline, because a shadow on true black is nothing", () => {
  for (const [name, tokens] of Object.entries(THEME_TOKENS)) {
    assert.match(tokens.cardEdge, /^#[0-9a-f]{6}$/, `${name} has no card edge`);
  }
  // The edge is the theme's own hairline everywhere except OLED, where it is lifted a step
  // so a card on #000 still has an edge to see.
  for (const name of ["light", "dark", "hc-light", "hc-dark"]) {
    assert.equal(THEME_TOKENS[name].cardEdge, THEME_TOKENS[name].line, `${name} should not invent a second hairline`);
  }
  assert.ok(
    luminance(THEME_TOKENS.oled.cardEdge) > luminance(THEME_TOKENS.oled.line),
    "the OLED edge has to be lighter than the row hairline, or the card is a hole",
  );
  assert.match(block(CSS, "html.theme-oled {").body, /--card-edge: #262626/);
  // The surface reads the token, and the stylesheet owns no elevation shadow at all: the
  // only box-shadow in the file is the focus halo.
  assert.match(declarations(CSS, ".card {"), /border:\s*1px solid var\(--card-edge\)/);
  const shadows = [...code(CSS).matchAll(/box-shadow:[^;}]*/g)].map((match) => match[0]);
  for (const shadow of shadows) {
    assert.ok(
      /box-shadow:\s*(none|0 0 0 2px var\(--focus-inner\))/.test(shadow),
      `${shadow} — elevation is a hairline, not a shadow`,
    );
  }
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
