// @ts-check
// Server-rendered HTML. No client framework, no third-party scripts, and no
// inline style or script, so the CSP can stay `default-src 'self'`.

import {
  absoluteTime,
  accessibleDuration,
  deviceTimezone,
  duration,
  escapeHtml,
  isoDateTime,
  relativeTime,
  timeUntil,
} from "./lib/format.js";
import { prettifyPackage } from "./lib/usage.js";
import { dailyScreenTimeChart, intensityStrip, rhythmChart, topAppsChart } from "./lib/charts.js";
import { emptyState } from "./lib/empty-state.js";
import {
  activityTimeline,
  filterChips,
  pageHref,
  pager,
  searchSection,
  timeZoneBadge,
} from "./lib/diary-view.js";
import { passkeyConfig } from "./auth.js";
import {
  DANGER_FALLBACK_WORDS,
  dangerConfirmationName,
  PAUSE_PRESETS,
  UNENROLL_CONFIRMATION,
} from "./lib/portal-controls.js";
import { pairingQrSvg, spokenCode } from "./lib/qr-svg.js";
import { BADGE_SHAPES, iconSvg } from "./lib/icons.js";
import { CAPTURE_INTERVAL_FIELDS, LOCATION_INTERVAL_FIELD } from "./lib/policy-errors.js";
import {
  APP_BUDGET_EXACT,
  APP_BUDGET_PRESETS,
  appBudgetPreset,
  clockMinutes,
  dailyWindowCrossesMidnight,
  dailyWindowMinutes,
  managedDevicePolicyDefaults,
  POLICY_COLLECTION_FORM_TOKENS,
  policyEditorDefaults,
} from "./lib/policy-editor.js";

/**
 * JSON for a <script type="application/json"> block.
 *
 * Escapes "<" only. HTML-escaping the quotes (the obvious choice) makes
 * JSON.parse throw in the browser, which fails silently: the page renders and the
 * script never runs. Kept in one place so that mistake cannot come back.
 */
function jsonBlock(value) {
  return JSON.stringify(value).replace(/</g, "\\u003c");
}

/**
 * `<time datetime="…" title="…">words</time>`, or the words alone when the value is not a
 * time.
 *
 * The attribute is a machine-readable format, so it is written from `isoDateTime()` and
 * never from the stored column: a Postgres timestamp printed with a space is not a
 * datetime, and the browser drops the whole attribute rather than guessing. A blank or
 * unreadable value renders as plain text instead of an element with no value, which is
 * invalid HTML and reads as "the portal knows when, but will not say".
 *
 * `title` is the moment itself, because the visible words are relative and a relative
 * time is the one fact a reader cannot turn back into a date: "Signed in 3 days ago" says
 * nothing a parent can compare with a bank statement, and a session list is exactly where
 * someone checks a machine against a date they remember. It is UTC rather than the
 * reader's zone — the server renders this page and does not know where the reader is, and
 * a title that claimed to be local while printing UTC would be worse than naming it.
 *
 * @param {string|number|Date|null|undefined} value
 * @param {string} [words] what the reader sees; relative by default, because "3 hours
 *   ago" is the question a session list answers
 */
function timeElement(value, words = relativeTime(value)) {
  const iso = isoDateTime(value);
  if (!iso) return escapeHtml(words);
  const exact = absoluteTime(value, "UTC");
  const title = exact ? ` title="${escapeHtml(`${exact} UTC`)}"` : "";
  return `<time datetime="${escapeHtml(iso)}"${title}>${escapeHtml(words)}</time>`;
}

/**
 * The five themes, as tokens.
 *
 * One object per mode, the same keys in every mode, so a token cannot exist in light and
 * be forgotten in OLED. The stylesheet is generated from this table rather than written
 * out five times: a value that appears once cannot be corrected in four places and missed
 * in the fifth, and `portal/test/theme-tokens.test.mjs` measures these values directly —
 * 34 pairs in each of the five themes, 170 measurements, each held to its WCAG floor.
 *
 * The names are the words the product uses: `bg` is the page, `card` a raised surface,
 * `sunken` an inset one (a command box), `fg` the reading ink, `muted` the quiet ink,
 * `line` the hairline between rows, `cardEdge` the edge of a raised surface — a hairline
 * everywhere, and on OLED a step lighter than `line`, because true black has no room for a
 * shadow and the edge is the only elevation there is — `rule` a boundary that carries meaning, `accent` the
 * action fill, `tertiary` the warm amber that means "close to a limit" — never failure,
 * which is `bad` — and `ok` the one thing that went right.
 *
 * Light and dark are the same two surfaces the Android app draws on (#FBFAF8 and
 * #16171A), so a parent moving between the phone and the portal is looking at one product.
 *
 * @type {Readonly<Record<string, Readonly<Record<string, string>>>>}
 */
export const THEME_TOKENS = Object.freeze({
  light: Object.freeze({
    bg: "#fbfaf8",
    card: "#ffffff",
    sunken: "#f2efe8",
    fg: "#1c1b18",
    muted: "#5c574e",
    line: "#e2ded7",
    cardEdge: "#e2ded7",
    rule: "#6f6a60",
    accent: "#2f6f5e",
    onAccent: "#ffffff",
    accentSoft: "#d9e7e0",
    onAccentSoft: "#14372c",
    tertiary: "#8a5a1a",
    onTertiary: "#ffffff",
    tertiarySoft: "#f5e3c6",
    // The deeper parchment an illustration's shadow shapes are drawn in. Not text,
    // never measured against a reading floor — it exists so artwork has a second
    // warm step that is not a semantic role pretending to mean something.
    parchmentDeep: "#e4cfa8",
    onTertiarySoft: "#3a2505",
    bad: "#8c2f2f",
    onBad: "#ffffff",
    badSoft: "#f8dcdc",
    onBadSoft: "#410e0e",
    ok: "#2f6b3f",
    onOk: "#ffffff",
    okSoft: "#dcede1",
    onOkSoft: "#102f1c",
    // The search-hit highlight. `<mark>` is the one place a reader is asked to see a wash
    // rather than read a word, so it is measured twice: the ink on it is AA text (5.28:1)
    // and the wash itself clears 1.4.11's 3:1 against both the page (3.41:1) and the card
    // (3.55:1) it sits on. A pale yellow — the obvious choice — is 1.2:1 on white, which is
    // a highlight nobody can see.
    mark: "#b07f24",
    onMark: "#1a1000",
  }),
  dark: Object.freeze({
    bg: "#16171a",
    card: "#1d1f23",
    sunken: "#101114",
    fg: "#ecebee",
    muted: "#9a978f",
    line: "#2b2d31",
    cardEdge: "#2b2d31",
    rule: "#8c8578",
    accent: "#7fc3ac",
    // --accent-fg: #0b1f19. The ink a filled accent carries, in Dark, OLED and HC-Dark:
    // a literal white was 2:1 on this pale green. It is declared as --on-accent and
    // aliased as --accent-fg so the two names can never disagree.
    onAccent: "#0b1f19",
    accentSoft: "#23372f",
    onAccentSoft: "#c8e8da",
    tertiary: "#d8a75c",
    onTertiary: "#241703",
    tertiarySoft: "#40331b",
    parchmentDeep: "#4c4231",
    onTertiarySoft: "#f5dfb8",
    bad: "#e08585",
    onBad: "#2b0a0a",
    badSoft: "#4a1f1f",
    onBadSoft: "#fbdcdc",
    ok: "#8fd4a8",
    onOk: "#08210f",
    okSoft: "#1e3a28",
    onOkSoft: "#cff3dc",
    // 5.09:1 against the card and 5.53:1 against the page; the ink on it is 5.80:1.
    mark: "#b8862a",
    onMark: "#1a1000",
  }),
  oled: Object.freeze({
    bg: "#000000",
    card: "#0b0b0c",
    sunken: "#050506",
    fg: "#f2f1ee",
    muted: "#b9b5ac",
    line: "#1a1a1a",
    cardEdge: "#262626",
    rule: "#a9a499",
    accent: "#8fd4bb",
    // --accent-fg: #0b1f19, the same ink as Dark: the accent is lifted, the text on it
    // is not flipped to white.
    onAccent: "#0b1f19",
    accentSoft: "#123a2e",
    onAccentSoft: "#bff0de",
    tertiary: "#e4b46a",
    onTertiary: "#261a05",
    tertiarySoft: "#463317",
    parchmentDeep: "#3a3327",
    onTertiarySoft: "#f7e3be",
    bad: "#f09a9a",
    onBad: "#2e0808",
    badSoft: "#4a1d1d",
    onBadSoft: "#fbdede",
    ok: "#9be7ae",
    onOk: "#052210",
    okSoft: "#14351f",
    onOkSoft: "#cff3d8",
    // On a true-black page the same wash clears 6.07:1 against the card.
    mark: "#b8862a",
    onMark: "#1a1000",
  }),
  "hc-light": Object.freeze({
    bg: "#ffffff",
    card: "#ffffff",
    sunken: "#f2f2f2",
    fg: "#000000",
    muted: "#2e2e2e",
    line: "#767676",
    cardEdge: "#767676",
    rule: "#3a3a3a",
    accent: "#00402f",
    onAccent: "#ffffff",
    accentSoft: "#d5ede3",
    onAccentSoft: "#00140d",
    tertiary: "#5c3500",
    onTertiary: "#ffffff",
    tertiarySoft: "#fbe7c6",
    parchmentDeep: "#d8c6a4",
    onTertiarySoft: "#1f1100",
    bad: "#7a1010",
    onBad: "#ffffff",
    badSoft: "#fbdcdc",
    onBadSoft: "#2a0000",
    ok: "#0b4a22",
    onOk: "#ffffff",
    okSoft: "#d9f0de",
    onOkSoft: "#00230c",
    // Reverse video, not a tint: in a theme whose whole point is that nothing depends on
    // telling two colours apart, a matched word is white on black.
    mark: "#000000",
    onMark: "#ffffff",
  }),
  "hc-dark": Object.freeze({
    bg: "#000000",
    card: "#000000",
    sunken: "#000000",
    fg: "#ffffff",
    muted: "#e4e4e4",
    line: "#767676",
    cardEdge: "#767676",
    rule: "#d0d0d0",
    accent: "#a8f2d6",
    // --accent-fg: #0b1f19 again: the pale mint carries the same near-black green as the
    // dark theme's sage, at 13:1.
    onAccent: "#0b1f19",
    accentSoft: "#00301f",
    onAccentSoft: "#cff7e8",
    tertiary: "#ffc46b",
    onTertiary: "#1a1000",
    tertiarySoft: "#3a2600",
    parchmentDeep: "#3c3c3c",
    onTertiarySoft: "#ffe0a8",
    bad: "#ffabab",
    onBad: "#2a0000",
    badSoft: "#450909",
    onBadSoft: "#ffd7d7",
    ok: "#9cf0b4",
    onOk: "#00210c",
    okSoft: "#10331a",
    onOkSoft: "#cff7d8",
    mark: "#ffffff",
    onMark: "#000000",
  }),
});

/** Every theme in the order the stylesheet declares them. */
export const THEME_NAMES = Object.freeze(Object.keys(THEME_TOKENS));

/** `onAccent` → `--on-accent`. @param {string} key @returns {string} */
function cssTokenName(key) {
  return `--${key.replace(/([A-Z])/g, "-$1").toLowerCase()}`;
}

/**
 * One theme's declarations, in a stable order.
 *
 * `--accent-fg` and `--warn` are aliases, not values: the first is the older name for
 * "what sits on the accent" and the second is the older name for the amber, and both are
 * kept so a stylesheet from an earlier release still resolves. Aliasing them here means
 * they cannot drift from the token they name.
 *
 * @param {keyof typeof THEME_TOKENS} name
 */
function themeDeclarations(name) {
  const tokens = THEME_TOKENS[name];
  const declared = Object.entries(tokens).map(([key, value]) => `${cssTokenName(key)}: ${value};`);
  return `${declared.join(" ")} --accent-fg: var(--on-accent); --warn: var(--tertiary);`;
}

/**
 * The non-colour tokens: one type scale, one spacing scale, one radius scale.
 *
 * The type scale is modular — every step is 1.125× the one below it, a major second —
 * rather than six sizes chosen at the call site, because a page whose small text is
 * sometimes 13px and sometimes 14px reads as unsettled even when no single size is wrong.
 * Digits are tabular everywhere: this is a product full of counts, durations and
 * timestamps, and proportional figures make a number jump as it changes.
 *
 * The spacing and radius scales are on a 4px grid, so a gap is a step rather than a guess.
 */
const SCALE_TOKENS = `
  --font-sans: ui-sans-serif, system-ui, -apple-system, "Segoe UI", sans-serif;
  --font-mono: ui-monospace, SFMono-Regular, Menlo, monospace;
  --text-2xs: 0.79rem; --text-xs: 0.889rem; --text-base: 1rem; --text-md: 1.125rem;
  --text-lg: 1.266rem; --text-xl: 1.424rem; --text-2xl: 1.602rem;
  --space-1: 0.25rem; --space-2: 0.5rem; --space-3: 0.75rem; --space-4: 1rem;
  --space-5: 1.25rem; --space-6: 1.5rem; --space-8: 2rem;
  --radius-sm: 0.25rem; --radius-md: 0.5rem; --radius-lg: 0.75rem; --radius-xl: 1rem;
  --radius-pill: 999px;
  /* W02-34's motion vocabulary: three lengths and one easing, so a transition is a choice
     between them rather than a number typed at the rule. A page that fades a notice in is
     answering something the parent just did; nothing else on the portal moves, because a
     parent reading a diary does not need to be shown the page arriving. The reduced-motion
     block zeroes all three, which is how a reader who asked for stillness gets the end
     state instead of a very fast animation. */
  --motion-fast: 120ms; --motion-base: 200ms; --motion-slow: 280ms;
  --motion-ease: cubic-bezier(.2, 0, 0, 1);
`;

/**
 * The seven collection categories, in the order the phone lists them.
 *
 * Each row is the policy's category name, the opaque token the HTML form posts, the
 * sentence a parent reads beside the switch, and — the fourth column — what the child's
 * phone will say it collects. The last of those is the mirror's copy: it is the same
 * fact as the switch, said from the other side of the phone, and the two are written in
 * one table so they cannot drift apart.
 */
const COLLECTION_CATEGORIES = Object.freeze([
  ["usage", POLICY_COLLECTION_FORM_TOKENS.usage, "App usage (needed for daily limits)",
    "which apps ran, and for how long"],
  ["screen", POLICY_COLLECTION_FORM_TOKENS.screen, "Screen on and off",
    "when the screen turned on and off"],
  ["notifications", POLICY_COLLECTION_FORM_TOKENS.notifications, "Which apps posted notifications",
    "which apps sent notifications, and when"],
  ["notification_text", POLICY_COLLECTION_FORM_TOKENS.notification_text, "Notification text (needs the child's consent)",
    "what those notifications said"],
  ["location", POLICY_COLLECTION_FORM_TOKENS.location, "Approximate location",
    "roughly where the phone is"],
  ["screen_text", POLICY_COLLECTION_FORM_TOKENS.screen_text, "Screen text (needs the child's consent)",
    "the words on the screen"],
  ["location_precise", POLICY_COLLECTION_FORM_TOKENS.location_precise, "Precise location (GPS-level; needs the child's consent)",
    "exactly where the phone is"],
]);

/** A day, in minutes. */
const DAY_MINUTES = 24 * 60;

/**
 * The portal's only stylesheet, in eight cascade layers.
 *
 * The order is declared once, at the top, and is the whole point of the file: `reset`
 * normalises the browser, `tokens` and `themes` paint, `base` styles elements, `layout`
 * places the page's blocks, `components` styles the named pieces, `utilities` carries the
 * one-off classes, and `overrides` holds the queries that must win — the narrow-screen
 * drawer, high contrast, reduced motion and print. A rule moved between layers changes
 * what beats what without changing its specificity, so the layer a rule belongs to is the
 * decision, not an accident of where it was typed.
 *
 * Two rules of the house: no inline style attributes and no remote or `data:` asset, so
 * the CSP can stay `default-src 'self'`; and every rule the tests pin by name — the
 * 40rem block, the forced-colours block, the theme blocks — stays recognisable in the
 * text, because a stylesheet this size is only testable while it is legible.
 */
export const CSS = `
@layer reset, tokens, themes, base, layout, components, utilities, overrides;

@layer reset {
  * { box-sizing: border-box; }
  /* Nothing on a portal page needs to be dragged sideways, and a stray wide child used to
     be able to push the whole document. Clipping the root in the inline axis contains it
     without turning the page into a scroll container, which is what an overflow rule of
     hidden would do. The two scroll paddings are WCAG 2.2 AA 2.4.11: an element focused
     from a link or a fragment lands clear of the top of the window, and clear of the
     bottom edge a phone draws its own bars over. */
  html { overflow-x: clip; scroll-padding-top: 5rem; scroll-padding-bottom: 5.5rem; }
}

@layer tokens {
  :root {
    color-scheme: light dark;
    ${SCALE_TOKENS}
    ${themeDeclarations("light")}
    /* The inner half of the focus halo: a ring of the page's own colour, drawn between
       the control and the accent ring, so the indicator stays legible on a control that is
       already filled with the accent. */
    --focus-inner: var(--bg);
  }
}

@layer themes {
  @media (prefers-color-scheme: dark) {
    :root { color-scheme: dark; ${themeDeclarations("dark")} }
  }
  /* An explicit choice wins over the system, in both directions — including the two
     high-contrast themes, which are a parent's answer to "I cannot read this" and must
     not be overridden by a phone set to dark at night. */
  html.theme-light { color-scheme: light; ${themeDeclarations("light")} }
  html.theme-dark { color-scheme: dark; ${themeDeclarations("dark")} }
  /* OLED: true black, for screens that are the only light in the room. */
  html.theme-oled { color-scheme: dark; ${themeDeclarations("oled")} }
  /* High contrast light: black on white, with the action colours pushed to their deep ends. */
  html.theme-hc-light { color-scheme: light; ${themeDeclarations("hc-light")} }
  /* High contrast dark: white on black, with the action colours lifted to pastels. */
  html.theme-hc-dark { color-scheme: dark; ${themeDeclarations("hc-dark")} }
}

@layer base {
  body { margin: 0; background: var(--bg); color: var(--fg);
    font: var(--text-base)/1.55 var(--font-sans); font-variant-numeric: tabular-nums; }
  h1 { font-size: var(--text-2xl); margin: 0 0 1rem; font-weight: 600; }
  h2 { font-size: var(--text-lg); margin: 1.75rem 0 .6rem; font-weight: 600; }
  p.lede { color: var(--muted); margin: -.4rem 0 1.2rem; }
  table { width: 100%; border-collapse: collapse; font-size: var(--text-xs); }
  th, td { text-align: left; padding: .45rem .3rem; border-bottom: 1px solid var(--line); }
  th { color: var(--muted); font-weight: 500; }
  fieldset { border: 1px solid var(--line); border-radius: var(--radius-md); padding: .8rem;
             /* A fieldset's own default minimum is its content's min-content width, so a
                single wide child — a select listing a long option, a row of two time
                inputs — stops the whole box shrinking and pushes the page sideways on a
                phone. Zero lets the box be as narrow as its parent and the children
                wrap inside it. */
             min-width: 0; }
  fieldset legend { padding: 0 .35rem; font-weight: 600; }
  label { font-size: var(--text-xs); color: var(--muted); }
  /* 44px is the smallest target a thumb reliably hits; the theme glyphs were 12x16.
     max-width keeps a control that is naturally wider than the phone — a select sized by
     its longest option, a text input at its default 20 characters — inside the column
     rather than scrolling the document. */
  input, textarea, select, button { font: inherit; padding: .5rem .6rem;
    border-radius: var(--radius-sm);
    min-height: 44px;
    min-width: 0;
    max-width: 100%;
    border: 1px solid var(--line); background: var(--card); color: var(--fg); }
  textarea { min-height: 14rem; font-family: var(--font-mono); font-size: .85rem; }
  /* The accent is a fill, and what sits on it is --on-accent: white on the deep
     light-theme green, near-black on the pale dark-theme one. A literal #fff was
     2:1 in dark mode — legible to nobody. --accent-fg is the older name for the
     same token, kept as an alias so nothing that reads it starts lying. */
  button { background: var(--accent); color: var(--on-accent); border: none; cursor: pointer; }
  button.secondary { background: transparent; color: var(--fg); border: 1px solid var(--line); }
  footer { color: var(--muted); font-size: var(--text-2xs); padding: 1rem 1.25rem 2rem;
    text-align: center; }
  /* A keyboard user must be able to see where they are: the inner ring is the surface the
     control sits on, the outer ring is the accent. Both are drawn outside the border box,
     so neither eats into the control's own edge. */
  a:focus-visible, button:focus-visible, input:focus-visible, select:focus-visible,
  textarea:focus-visible, summary:focus-visible, [tabindex]:focus-visible,
  pre.command:focus-visible {
    outline: 2px solid var(--accent); outline-offset: 2px;
    box-shadow: 0 0 0 2px var(--focus-inner);
  }
}

@layer layout {
  /* The header is the page's frame, and the containing block for the phone menu that drops
     out of it: an absolutely positioned drawer measures itself against this bar. */
  header.bar { display: flex; gap: 1rem; align-items: baseline; flex-wrap: wrap;
    position: relative;
    padding: .85rem 1.25rem; border-bottom: 1px solid var(--card-edge); background: var(--card); }
  header.bar strong { font-size: var(--text-base); letter-spacing: .01em; }
  header.bar nav { display: flex; gap: .9rem; font-size: var(--text-xs); }
  /* One link per line's worth of words: a count pill that wrapped away from its label
     would read as a number belonging to nothing. The nav scrolls sideways on a narrow
     screen rather than breaking a link in half. */
  header.bar nav a { color: var(--muted); text-decoration: none; white-space: nowrap; }
  header.bar nav a:hover, header.bar nav a[aria-current="page"] { color: var(--fg); }
  header.bar .who { margin-left: auto; color: var(--muted); font-size: .85rem; }
  .who { display: inline-flex; align-items: center; gap: .35rem; flex-wrap: wrap; }
  .theme-group { display: inline-flex; flex-wrap: wrap; gap: .15rem; }
  /* The signed-in address is one unbreakable token — an email has no spaces to wrap at — so
     at 200% type it was wider than the phone and the whole page scrolled sideways. Anywhere
     is the right break for an address: a hyphen would invent one that is not there. */
  .who-text { color: var(--muted); font-size: var(--text-xs); overflow-wrap: anywhere; }
  /* Above 900px the drawer stays shut and shut means gone: the same four links are in the
     bar. Below it, the last block of this sheet turns it on and turns the bar's copy off. */
  header.bar .nav-drawer { display: none; }
  /* The sub-navigation is a row of text links, and a text link is a target: at the old
     size ("Home", "Device status") the glyphs were 13px tall and 10px apart, so WCAG 2.2's
     2.5.8 — 24 by 24 CSS pixels, or enough space around the target that a 24px circle
     touches nothing else — was failed by every short label. The padding is what makes the
     box 24px and the gap is reduced by exactly what the padding adds, so the row looks the
     same and the thing a thumb lands on is twice as tall. Flex-wrap still handles 320px;
     the padding is inside each link, so wrapping happens between them as before. */
  .subnav { display: flex; flex-wrap: wrap; gap: .25rem; margin: -.35rem 0 1rem; font-size: var(--text-xs); }
  .subnav a { display: inline-flex; align-items: center; min-height: 1.5rem; min-width: 1.5rem;
    padding: .25rem .5rem; border-radius: 6px; color: var(--muted); }
  .subnav a[aria-current="page"] { color: var(--fg); font-weight: 600; }
  main { max-width: 62rem; margin: 0 auto; padding: 1.5rem 1.25rem 4rem; }
  /* Every list of cards is the same grid until it is not: one track per 17rem that fits,
     then the leftover divided evenly. The family page adds .dashboard-grid and counts its
     tracks in twelfths above 1200px, because twelve columns at 900px is arithmetic
     pretending to be a layout. The cards themselves measure their own width for their
     internal arrangement — that is what the container queries further down are for. */
  /* The minimum track is capped by the container rather than left at 17rem: a rem doubles
     with the reader's type size, so at 200% a 17rem minimum is 544px and a 320px phone
     would scroll sideways to show a card that should have been the width of the page.
     min(17rem, 100%) says "one card's worth of room, or everything there is". */
  .cards, .dashboard-grid { display: grid; gap: .9rem;
    grid-template-columns: repeat(auto-fill, minmax(min(17rem, 100%), 1fr)); }
  @media (min-width: 75rem) {
    .dashboard-grid { grid-template-columns: repeat(12, minmax(0, 1fr)); gap: var(--space-4); }
    .dashboard-grid > .card { grid-column: span 4; }
  }
  .row { display: flex; gap: .6rem; flex-wrap: wrap; align-items: center; }
  .row-search { gap: .5rem; align-items: flex-end; }
  /* Answering a child's ask is a decision, not a form to fill in: the two answers sit
     beside each other and wrap together on a narrow screen. The same block is used on
     the overview and on Requests, so a fix to one is a fix to both. */
  .asks form { display: flex; gap: .5rem; flex-wrap: wrap; margin: 0; }
  /* A summary of the phone, not a paragraph about it: three answers a parent checks on
     arriving, each labelled, in the order she asks them. */
  /* Same cap as the card grid, for the same reason: 15rem is a comfortable column of facts
     at 100% and a 480px column at 200%, which no phone can show. */
  .facts { display: grid; gap: .7rem; grid-template-columns: repeat(auto-fit, minmax(min(15rem, 100%), 1fr));
           margin: 0 0 1.2rem; padding: 0; }
  .facts > div { border: 1px solid var(--line); border-radius: var(--radius-md); padding: .7rem .85rem;
                 background: var(--card); }
  .facts dt { color: var(--muted); font-size: var(--text-2xs); letter-spacing: .04em;
              text-transform: uppercase; }
  .facts dd { margin: .2rem 0 0; }
  /* The values in a facts block are tokens rather than prose — a package id, a zone name,
     an ISO timestamp — and none of them has a space to wrap at. Anywhere is the break that
     keeps a 200% reader on a 320px phone from scrolling sideways. */
  .facts dd, .meta { overflow-wrap: anywhere; }
  /* The pairing code twice over: as a square a camera can read and as letters a person
     can type. They sit side by side when the screen is wide enough and stack when it is
     not, with the square first because it is the faster path. */
  .pair { display: flex; gap: 1rem; align-items: flex-start; flex-wrap: wrap; }
  /* Shrinkable, so the square can be capped by the column rather than by its own 10rem:
     a flex item that cannot shrink keeps its content's width and widens the row. */
  .pair-qr { flex: 0 1 auto; min-width: 0; max-width: 100%; }
  .pair-words { flex: 1 1 14rem; min-width: 0; }
  .pair-words p:first-child { margin-top: 0; }
  /* Server-rendered paging: two anchors and a page number, no script. */
  .pager { display: flex; gap: .6rem; align-items: center; flex-wrap: wrap; margin: 1.1rem 0 .4rem; }
  /* A vertical form keeps its own slightly looser gap: form.stack is a more specific
     selector than .stack, so it wins inside one layer, and it has to stay in this layer
     for that to remain true — a layer boundary would beat the specificity.
     minmax(0, 1fr) rather than the implicit auto column: a grid track's automatic
     minimum is its largest child's min-content width, so one wide child — a select sized
     by its longest option — made the column wider than the phone and pushed the document
     sideways. A zero floor lets the column be the width it has and the child clamp. */
  form.stack { display: grid; gap: .6rem; max-width: 34rem; grid-template-columns: minmax(0, 1fr); }
  .stack { display: grid; gap: .5rem; grid-template-columns: minmax(0, 1fr); }
  .block { display: block; margin: .35rem 0; }
  .block input { display: block; margin-top: .15rem; }
  .check { display: flex; gap: .5rem; align-items: center; }
  .chart-legend { display: flex; gap: 1rem; flex-wrap: wrap; margin: .1rem 0 .7rem;
    color: var(--muted); font-size: var(--text-2xs); }
  .chart-key { display: inline-flex; align-items: center; gap: .35rem; }
}

@layer components {
  .card { background: var(--card); border: 1px solid var(--card-edge); border-radius: var(--radius-md);
    padding: var(--space-4);
    container: card / inline-size; }
  /* The title and the badge that qualifies it share a line when the card has the room,
     and stack when it has not. The measurement is the card's own inline size: a card is a
     third of the dashboard on a laptop and the whole page on a phone, and a viewport query
     cannot know which one it is looking at. */
  .card-head { display: flex; flex-wrap: wrap; align-items: baseline;
    justify-content: space-between; gap: var(--space-2); }
  .card-head > :first-child { margin-bottom: 0; }
  /* A note that opens spans the card rather than the width of its own badge: the pill is
     a label, the sentence under it is a paragraph, and a paragraph the width of a pill is
     four words a line. */
  .card-head > .pill-note[open] { flex-basis: 100%; }
  @container card (max-width: 16rem) {
    .card-head { display: block; }
    .card-head > :first-child { margin-bottom: var(--space-1); }
  }
  .card h2 { margin: 0 0 .35rem; font-size: var(--text-md); }
  .card h2 a { color: inherit; text-decoration: none; }
  .card h2 a:hover { text-decoration: underline; }
  /* A pill is one label. It used to refuse to wrap at all, which held for a count and broke
     at 200% type: a phrase like "named by the phone" is 294px wide at that size, wider than
     the card it sits in, and the page scrolled sideways to show it. A short count still
     never wraps — it does not need to — while a phrase breaks at its spaces and an
     unbreakable word breaks under itself rather than widening the page. */
  .pill { display: inline-block; font-size: var(--text-2xs); padding: .1rem .45rem;
    border-radius: var(--radius-pill); white-space: normal; overflow-wrap: anywhere;
    max-width: 100%;
    border: 1px solid var(--line); color: var(--muted); }
  .pill.active { color: var(--accent); border-color: currentColor; }
  .pill.stale, .pill.warn { color: var(--warn); border-color: currentColor; }
  .pill.bad { color: var(--bad); border-color: currentColor; }
  /* The child's own words, as a chip: it is the reason for the ask, so it sits beside the
     app and the amount it is about. A pill never breaks inside itself, and that rule had to
     give way here — a note is up to 200 characters, and one unbroken run of them widened the
     ask table past a 360px phone. */
  .pill.reason { white-space: normal; text-align: left; color: var(--fg);
    max-width: 24rem; }
  /* A pill that explains itself on activation rather than on hover: a title tooltip is
     reachable by a mouse and by nothing else. */
  .pill-note { display: block; margin: .2rem 0 .4rem; }
  /* The caret belongs to the badge rather than to the browser: a native marker is drawn
     outside the pill's frame and indents it away from the title it qualifies, which read
     as a stray triangle beside a badge rather than as a control. Same caret as the phone
     menu, because it is the same gesture. */
  .pill-note > summary { display: inline-flex; align-items: center; gap: .3rem;
    cursor: pointer; list-style: none; }
  .pill-note > summary::-webkit-details-marker { display: none; }
  .pill-note > summary::after { content: "▾"; font-size: .8em; line-height: 1; }
  .pill-note[open] > summary::after { content: "▴"; }
  .pill-note > p { margin: .3rem 0 0; }
  /* --- Status badges ------------------------------------------------------------
     A state is carried by three things at once: a shape, a glyph and the word. The
     shape differs in geometry, not in hue, so a reader who cannot separate sage from
     amber still tells "in force" from "not on the phone yet" — WCAG 1.4.1's actual
     demand, rather than a colour that has been checked for contrast and then trusted
     to carry the meaning alone. The label sits on the tone's soft container at 9.4:1
     or better in every theme; portal/test/badges-empty-states.test.mjs measures all
     five rather than trusting this sentence. */
  .badge { display: inline-flex; align-items: center; gap: .35rem;
    padding: .15rem .5rem .15rem .4rem; border-radius: var(--radius-pill);
    border: 1px solid var(--rule); font-size: var(--text-2xs); font-weight: 600;
    line-height: 1.6; max-width: 100%; }
  /* A badge's label may be a sentence — "Waiting for this phone to check in" is one state
     in five words — and at 360px an unbreakable one pushed the whole device page sideways.
     Wrapping is what a badge does when it runs out of room; a two-word label never
     reaches the wrap point, so the one-line look is unchanged everywhere it fits. */
  .badge-label { white-space: normal; }
  .badge .pd-icon { width: 1em; height: 1em; flex: none; color: var(--badge-icon, currentColor); }
  .badge-shape { width: .8em; height: .8em; flex: none; fill: currentColor; }
  .badge-ok { background: var(--ok-soft); color: var(--on-ok-soft); --badge-icon: var(--ok); }
  .badge-warn { background: var(--tertiary-soft); color: var(--on-tertiary-soft); --badge-icon: var(--tertiary); }
  .badge-bad { background: var(--bad-soft); color: var(--on-bad-soft); --badge-icon: var(--bad); }
  .badge-active { background: var(--accent-soft); color: var(--on-accent-soft); --badge-icon: var(--accent); }
  .badge-neutral { background: var(--sunken); color: var(--fg); --badge-icon: var(--muted); }
  /* Base sizing for every inline icon: the width/height attributes are the fallback
     when a stylesheet has not loaded, and lose to these rules when one has. */
  svg.pd-icon { display: inline-block; vertical-align: -.15em; }

  /* --- Illustrations and empty states --------------------------------------------
     The drawings are decorative: every empty state still says its sentence in words,
     and the picture is the calm version of the same fact. A dashed rule rather than a
     coloured one says "nothing here yet" without saying "something is wrong". */
  .pd-illustration { display: block; width: 9rem; height: auto; }
  .pd-illustration .ill-parchment { fill: var(--tertiary-soft); }
  .pd-illustration .ill-parchment-deep { fill: var(--parchment-deep); }
  .pd-illustration .ill-sage { fill: var(--accent); }
  .pd-illustration .ill-sage-soft { fill: var(--accent-soft); }
  .pd-illustration .ill-line { fill: var(--rule); }
  .pd-illustration [data-stroke] { fill: none; }
  .pd-illustration [data-stroke="parchment"] { stroke: var(--tertiary-soft); }
  .pd-illustration [data-stroke="sage"] { stroke: var(--accent); }
  .pd-illustration [data-stroke="line"] { stroke: var(--rule); }
  .empty { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-4);
    margin: 0 0 1rem; padding: var(--space-4); background: var(--card);
    border: 1px dashed var(--rule); border-radius: var(--radius-md); }
  /* A notice that lands inside an empty state is the sentence, not a second frame: the
     dashed block already says "this is the whole of what is here", and a 3px accent edge
     beside a drawing reads as a divider between them rather than as emphasis. */
  .empty .notice { border-left-width: 0; padding-left: 0; background: transparent; }
  .empty > .pd-illustration { width: 7rem; flex: none; }
  .empty-copy { flex: 1 1 14rem; min-width: 0; }
  .empty-copy > :first-child { margin-top: 0; }
  .empty-copy > :last-child { margin-bottom: 0; }

  .theme { display: inline-flex; align-items: center; gap: .3rem;
    padding: .2rem .45rem; border-radius: var(--radius-sm); font-size: var(--text-xs);
    color: var(--muted); text-decoration: none; }
  .theme:hover { color: var(--fg); background: var(--line); }
  .notice { border-left: 3px solid var(--accent); padding: .6rem .8rem; background: var(--card);
    border-radius: 0 var(--radius-sm) var(--radius-sm) 0; margin: 0 0 1rem; }
  .notice.warn { border-color: var(--warn); background: var(--tertiary-soft); color: var(--on-tertiary-soft); }
  .notice.bad { border-color: var(--bad); background: var(--bad-soft); color: var(--on-bad-soft); }
  .notice.ok { border-color: var(--ok); background: var(--ok-soft); color: var(--on-ok-soft); }
  /* A notice is the portal's answer to something the parent just did — saved, refused, sent
     — so it is the one surface that is allowed to arrive rather than simply be there. The
     motion is opacity only: no slide, no scale, nothing that moves across the page for a
     reader with a vestibular disorder to track. It takes the base token, so the reduced-
     motion block below (which zeroes the tokens) turns it into an instant appearance
     without this rule needing a second media query of its own. */
  @keyframes pd-calm-in { from { opacity: 0; } to { opacity: 1; } }
  .notice { animation: pd-calm-in var(--motion-base) var(--motion-ease) both; }
  /* Controls answer a pointer and a focus ring in the fast token: a colour change a hand can
     follow, not a movement. The transition lives in the hover and focus rules rather than on
     the control's resting state, and that placement is the design: a transition declared on
     the base rule would also animate every colour the page repaints when a parent switches
     theme — a 120ms wash of interpolated colours, and, as the contrast gate found, a
     measurement taken halfway through an ink that is nobody's. Entering a hover eases;
     changing the palette, or leaving, repaints immediately. */
  @media (prefers-reduced-motion: no-preference) {
    a:hover, button:hover, .button:hover, summary:hover, .chip:hover, .filter-chip:hover,
    a:focus-visible, button:focus-visible, .button:focus-visible, summary:focus-visible,
    .chip:focus-visible, .filter-chip:focus-visible, input:focus-visible, select:focus-visible,
    textarea:focus-visible {
      transition:
        background-color var(--motion-fast) var(--motion-ease),
        border-color var(--motion-fast) var(--motion-ease),
        color var(--motion-fast) var(--motion-ease),
        box-shadow var(--motion-fast) var(--motion-ease);
    }
  }
  /* A notice is a tinted surface, and the quiet ink that works on the page does not
     automatically work on the tint: in the dark theme, muted on the amber wash is 4.22:1
     and muted on the sage wash 4.26:1 — both below 4.5, and both invisible to a token test
     that only measures the page and the card. Each tint therefore states the ink measured
     against it (the same on-*-soft tokens the matching badge uses), and the .meta sentence
     inside inherits that ink instead of falling back to --muted. The hierarchy is carried
     by the border and the wash, not by making the second sentence unreadable. */
  /* A sentence beside the input it is about, not only at the top of the form: a page with
     twenty interval and device-owner fields puts the summary an eye-line away from the one
     number that is wrong. */
  .field-error { display: block; margin-top: .25rem; color: var(--bad); font-size: var(--text-xs); }
  /* The sentence a field points at with aria-describedby: on screen under the input, and
     read as part of the field rather than as the next thing on the page. */
  .field-hint { display: block; margin-top: .2rem; }
  /* Arriving from an app name on the family card: the row that answers it should be
     visible without hunting, and without a colour that reads as a warning. */
  tr:target { background: var(--accent-soft); outline: 2px solid var(--accent);
              outline-offset: -2px; }

  /* --- Chips: a preset, chosen with a radio and drawn by its label ----------------
     A radio is the right control for "one of these five" and the browser's own radio is
     13px. The chip is the label at the 44px floor, and :has(:checked) is what makes it
     look chosen — no script, and the value is still a real form field. The input stays
     in the document, hidden with opacity rather than display: none, which would take it
     out of the tab order and off the accessibility tree and leave a picture of a
     control: arrow keys still move between presets, and a screen reader still says
     "1 of 6". */
  .chips { margin: 0; padding: 0; border: 0; min-width: 0; }
  .chips-row { display: flex; flex-wrap: wrap; align-items: center; gap: .3rem; }
  /* A chip is a word in a pill, and it used to refuse to break at all. At 200% type inside
     the narrow value column of a phone table, "Unlimited" is wider than the column it sits
     in, and the page scrolled sideways to show it. A short label still fits on one line at
     every size the portal actually renders; when it cannot, it breaks rather than pushes. */
  .chip { position: relative; display: inline-flex; align-items: center; justify-content: center;
    min-height: 44px; padding: .3rem .75rem; cursor: pointer;
    border: 1px solid var(--line); border-radius: var(--radius-pill);
    background: var(--card); color: var(--fg);
    font-size: var(--text-xs); font-weight: 600; white-space: normal;
    overflow-wrap: anywhere; max-width: 100%; }
  .chip:hover { border-color: var(--accent); }
  .chip > input { position: absolute; width: 1px; height: 1px; min-height: 1px;
    margin: 0; padding: 0; border: 0; opacity: 0; }
  .chip:has(> input:checked) { background: var(--accent-soft); color: var(--on-accent-soft);
    border-color: var(--accent); }
  /* The label carries the indicator, because the input it belongs to is invisible: the
     same two rings as every other control, drawn where the eye already is. */
  .chip:has(> input:focus-visible) { outline: 2px solid var(--accent); outline-offset: 2px;
    box-shadow: 0 0 0 2px var(--focus-inner); }
  .chip > input:focus-visible { outline: none; box-shadow: none; }
  /* The number box a parent reaches for when the answer is forty-five minutes. It is in
     the group and drawn only while Exact is the chosen chip, and :has() is what decides
     that: the radio says which control is authoritative, so a hidden box that still
     posts cannot quietly win. */
  .chip-exact { display: none; align-items: center; gap: .35rem; }
  .chips:has(input[value="exact"]:checked) .chip-exact { display: inline-flex; }
  .chip-exact input { width: 5.5rem; }

  /* --- Diary: a search you can take apart, and a capture that reads as a quote ------
     Every narrowing filter on a running search is a chip whose × links back to the same
     page without that one token. Removal is a URL: it works from the keyboard, with the
     back button, in a new tab, and with no script at all. The 44px floor is the one every
     other control on the page keeps. */
  .filter-chips { display: flex; flex-wrap: wrap; gap: .4rem; margin: .5rem 0 .8rem;
    padding: 0; list-style: none; }
  .filter-chip { display: inline-flex; align-items: center; gap: .45rem; max-width: 100%;
    min-height: 44px; padding: .3rem .7rem; border: 1px solid var(--line);
    border-radius: var(--radius-pill); background: var(--card); color: var(--fg);
    font-size: var(--text-xs); font-weight: 600; text-decoration: none;
    overflow-wrap: anywhere; }
  .filter-chip:hover { border-color: var(--accent); }
  .filter-chip-x { color: var(--muted); font-size: 1.15em; line-height: 1; }
  .filter-chip:hover .filter-chip-x { color: var(--fg); }
  /* A screen capture is a quotation and has to look like one: the row's own meta line
     says "screen text", and a rule down the side keeps the diary's voice separate from
     the words it quoted. A long capture scrolls inside its quote rather than pushing the
     rest of the day off the screen; nothing is truncated in the document, and print —
     where scrolling does not exist — shows it whole. */
  .timeline blockquote { margin: .45rem 0 .15rem; padding: .55rem .75rem;
    border-left: 3px solid var(--accent); border-radius: 0 var(--radius-sm) var(--radius-sm) 0;
    background: var(--sunken); color: var(--fg); overflow-wrap: anywhere; }
  @media screen {
    .timeline blockquote { max-height: 14rem; overflow: auto; }
  }

  /* --- Switches: an on/off question, not a list -----------------------------------
     A checkbox drawn as a switch for the questions whose answer is on or off ("collect
     location") rather than "which of these". The whole label is the target at the same
     44px floor, the knob moves when the box is checked, and the track takes the accent
     so the state is carried by shape and colour together. */
  .switch { position: relative; display: flex; align-items: center; gap: .6rem;
    min-height: 44px; cursor: pointer; font-size: var(--text-xs); color: var(--fg); }
  .switch > input { position: absolute; width: 1px; height: 1px; min-height: 1px;
    margin: 0; padding: 0; border: 0; opacity: 0; }
  .switch-track { position: relative; flex: none; width: 2.75rem; height: 1.5rem;
    border-radius: var(--radius-pill); background: var(--sunken); border: 1px solid var(--line); }
  .switch-track::after { content: ""; position: absolute; top: .15rem; left: .15rem;
    width: 1.1rem; height: 1.1rem; border-radius: 50%; background: var(--muted); }
  .switch:has(> input:checked) .switch-track { background: var(--accent); border-color: var(--accent); }
  .switch:has(> input:checked) .switch-track::after { transform: translateX(1.25rem); background: var(--on-accent); }
  .switch:has(> input:focus-visible) .switch-track { outline: 2px solid var(--accent);
    outline-offset: 2px; box-shadow: 0 0 0 2px var(--focus-inner); }
  .switch > input:focus-visible { outline: none; box-shadow: none; }

  /* --- The child-phone mirror -----------------------------------------------------
     The seven collection switches, said from the phone's side: a card that lists what
     her phone will show it collects. Each line is drawn by the switch that shares its
     token — a :has() rule asks the editor whether that input is checked, and shows the
     line that answers to it — so the preview is the form's own state with no script and
     no second copy of the truth. The rules below are generated from the same table the
     switches are, one per category. */
  .collection-editor { display: grid; gap: var(--space-4); grid-template-columns: minmax(0, 1fr); }
  @media (min-width: 48rem) {
    .collection-editor { grid-template-columns: minmax(0, 1fr) 15rem; align-items: start; }
  }
  .mirror { border: 1px solid var(--card-edge); border-radius: var(--radius-lg);
    background: var(--sunken); padding: var(--space-3); }
  .mirror h3 { margin: 0 0 .5rem; font-size: var(--text-2xs); letter-spacing: .06em;
    text-transform: uppercase; color: var(--muted); font-weight: 600; }
  .mirror ul { margin: 0; padding: 0; list-style: none; display: grid; gap: .35rem;
    font-size: var(--text-xs); }
  .mirror li { display: none; gap: .4rem; align-items: baseline; }
  .mirror li::before { content: "✓"; flex: none; color: var(--accent); font-weight: 700; }
  .mirror .mirror-none { display: flex; color: var(--muted); }
  .mirror .mirror-none::before { content: "—"; color: var(--muted); }
  ${COLLECTION_CATEGORIES
    .map(([, token]) => `.collection-editor:has(input[value="${token}"]:checked) .mirror [data-mirror="${token}"] { display: flex; }`)
    .join("\n  ")}
  ${`.collection-editor:has(${COLLECTION_CATEGORIES
    .map(([, token]) => `input[value="${token}"]:checked`)
    .join(", ")}) .mirror .mirror-none { display: none; }`}

  /* --- The bedtime bar ------------------------------------------------------------
     One cell per hour of the phone's own day, and the night is the run of cells inside
     the window. Nothing is computed in CSS and nothing is scripted: the cells that are
     inside the window are written with the night class by the renderer, which already
     knows the two clock times. Hour resolution is deliberate — the sentence under it
     carries the exact minutes, and a graphic that claimed to show 21:30 to 07:15 to the
     minute would be three pixels wide at 360px. */
  .bedtime-figure { margin: .5rem 0 .2rem; }
  .bedtime-bar { display: grid; grid-template-columns: repeat(24, minmax(0, 1fr));
    gap: 1px; padding: 2px; background: var(--line); border-radius: var(--radius-sm); }
  .bedtime-bar > span { height: .85rem; background: var(--card); }
  .bedtime-bar > span.night { background: var(--accent); }
  .bedtime-axis { display: flex; justify-content: space-between; margin: .25rem 0 0;
    color: var(--muted); font-size: var(--text-2xs); }

  /* The publish row follows the parent down the page. The limits page is forty rows
     long, and "Publish these limits" sat below every one of them; a sticky row keeps the
     action in sight without taking it out of the form (a fixed bar would cover the last
     row it is meant to save). The reset layer's scroll padding already reserves the room
     this occupies when a field is scrolled into view. */
  .policy-actions { position: sticky; bottom: 0; z-index: 1; margin: .75rem 0 0;
    padding: .6rem 0; background: var(--bg); border-top: 1px solid var(--card-edge); }
  /* Two equal paths on the first screen: neither is the "advanced" one. A panel measures
     itself for its contents the same way a card does: the one control a panel usually
     holds is a button, and a button stretched the width of a desktop panel reads as the
     panel's only action rather than as a form's submit. On a phone it keeps the whole
     width, because there the panel is the whole screen and the whole width is the target. */
  .panel { border: 1px solid var(--rule); border-radius: var(--radius-lg);
           padding: var(--space-4) 1.1rem;
           margin: 1rem 0; background: var(--card);
           container: panel / inline-size; }
  .panel h2 { margin-top: 0; font-size: 1.1rem; }
  .panel form { display: grid; gap: .5rem; margin: .75rem 0 0; }
  /* A form in a panel that is one press beside a sentence — asking for a fresh pairing
     code — rather than a column of fields. It lives in this layer and not in the layout
     layer because the panel form rule above is in this layer too: a layer boundary beats
     specificity, so a .row class on the same form would lose to that grid however specific
     it looks. */
  .panel form.inline { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-2); }
  .panel label { font-weight: 600; }
  .panel input { padding: .6rem .7rem; font-size: var(--text-base); border: 1px solid var(--rule);
                 border-radius: var(--radius-sm); }
  /* A link that has to look like the action it is. */
  .panel button.secondary { background: transparent; color: inherit; border: 1px solid var(--rule); }
  @container panel (min-width: 30rem) {
    .panel form > button { justify-self: start; }
  }
  .button { display: inline-block; padding: .6rem .9rem; border-radius: var(--radius-sm);
            background: var(--accent); color: var(--on-accent); text-decoration: none; font-weight: 600; }
  /* The secondary link-button: the same shape without the accent fill. A form button has
     had a .secondary style since the first stylesheet, but a *link* that was secondary had
     no rule at all — every pager, retry and recovery link was painted as the page's one
     primary action, which is the opposite of what the class asks for. */
  .button.secondary { background: transparent; color: var(--fg); border: 1px solid var(--line); }
  .button.secondary:hover { border-color: var(--accent); }
  /* A download is an action, not a decoration: the export buttons keep the 44px floor
     every other control on the page holds itself to, and sit beside each other until the
     column is too narrow, at which point they stack rather than shrink. */
  .export-actions .button { display: inline-flex; align-items: center; min-height: 44px; }
  /* What the file leaves out, said before it is downloaded rather than discovered as a
     blank cell: a short list, because three sentences beside two buttons is read and a
     paragraph is skipped. */
  .export-notes { display: grid; gap: .4rem; margin: 0 0 1rem; padding-left: 1.1rem;
    font-size: var(--text-xs); color: var(--muted); }
  .export-notes strong { color: var(--fg); }
  /* The sign-out control is a form, not a link: a GET can be fired by a prefetcher, by a
     link scanner, or by any page that can include an <img src>. It stays the size of the
     theme links beside it rather than a 44px button, because the header is a toolbar. */
  .sign-out { display: inline; margin: 0; }
  .sign-out button.plain { display: inline-flex; align-items: center; min-height: 0;
    padding: .2rem .45rem; border: 0; border-radius: var(--radius-sm); background: none;
    color: var(--muted); font: inherit; font-size: var(--text-xs); cursor: pointer; }
  .sign-out button.plain:hover { color: var(--fg); background: var(--line); }
  .restore-code { font-size: 1.5rem; letter-spacing: .2em; margin: .25rem 0; }
  /* A bar a parent reads a number off has to be a bar: at 35% opacity it was a pale
     suggestion against the card, and the 3:1 non-text contrast WCAG 1.4.11 asks of a
     graphical object was not there. Full strength, in the row's own ink, beside the figure
     it repeats — and the number is always in the same cell, so the bar is decoration. */
  .meter { height: .6rem; background: currentColor; opacity: 1; border-radius: 2px; }
  /* Server-rendered charts (lib/charts.js). Every colour here is a theme token, because an
     SVG presentation attribute cannot read a custom property — fill="var(--accent)" is
     parsed with SVG's own grammar and silently dropped, so the module writes only classes
     and these rules give them their paint. .chart-bar-pattern is deliberately absent:
     its own fill attribute is url(#…), pointing at the hatch, and a rule here would
     override it. */
  .chart-svg { display: block; width: 100%; height: auto; max-width: 44rem; margin: .3rem 0 .9rem; }
  /* The week strip is a glance, not a chart: seven cells at a phone's width, not a sheet. */
  .chart-strip { max-width: 15rem; margin-bottom: .5rem; }
  .chart-bar { fill: var(--accent); }
  .chart-hatch-line { stroke: var(--accent); stroke-width: 2; }
  .chart-grid { stroke: var(--line); stroke-width: 1; }
  .chart-gap { stroke: var(--muted); stroke-width: 1; stroke-dasharray: 2 2; }
  /* A strip cell with nothing in it is drawn, not filled: the outline says "this day
     exists and recorded nothing", where a short bar would say "almost nothing happened". */
  .chart-gap-cell { fill: none; stroke: var(--muted); stroke-width: 1.5; stroke-dasharray: 3 2; }
  /* The allowance rule. Its dash is longer than a no-report gap's on purpose: a gap is a
     mark where a bar would be, and this is a ruler across the whole plot, so the two must
     not read as the same kind of line. It carries the hatch's weight: the drawing is 372
     units wide and 333 pixels on a phone, where 1.5 units is a hairline a reader hunts for. */
  .chart-budget { stroke: var(--muted); stroke-width: 2; stroke-dasharray: 5 4; }
  .chart-label { fill: var(--muted); font-size: 10px; }
  .chart-value { fill: var(--fg); font-size: 10px; }
  .chart-key-svg { width: 12px; height: 12px; }
  .chart-note { margin: -.3rem 0 .8rem; }
  /* The numbers behind a drawing, as a disclosure that starts open. The summary is a real
     44px target, because it is the one control on a chart and a chart is read on a phone. */
  .chart-table { margin: 0 0 .9rem; }
  /* display:flex drops the UA's disclosure marker (it is only drawn for list-item), so the
     control would read as a heading and nobody would know the table can be folded away.
     The chevron is drawn instead — the same one the phone menu uses — and turns over when
     the details is open. */
  .chart-table > summary { display: flex; align-items: center; gap: .4rem; min-height: 44px;
    font-size: var(--text-xs); color: var(--muted); cursor: pointer; list-style: none; }
  .chart-table > summary::-webkit-details-marker { display: none; }
  .chart-table > summary::after { content: "▾"; font-size: .8em; line-height: 1; }
  .chart-table[open] > summary::after { content: "▴"; }
  .chart-table > summary:hover { color: var(--fg); }
  .chart-table[open] > summary { margin-bottom: .2rem; }
  /* A search hit, in all five modes. mark is the one place a reader is asked to see a
     wash rather than read a word, so the token is measured for both jobs: the ink on it is
     AA text and the wash itself clears 1.4.11's 3:1 against the page and the card. The
     default UA yellow is 1.2:1 on this background — a highlight nobody can see. */
  mark { background: var(--mark); color: var(--on-mark); border-radius: 2px; padding: 0 .08em; }
  .invite { word-break: break-all; font-size: .9rem; }
  /* A command a parent retypes on a computer somewhere else. It gets its own scroll box
     rather than wrapping, because a shell command broken across lines is a command that
     runs wrong, and a box that scrolls has to be reachable by a keyboard — WCAG 2.1.1.
     That is what the tabindex on the element is for; without a focus ring it would be a
     stop a keyboard user cannot see.

     "min-width: 0" is the difference between a box that scrolls and a page that does:
     a block child of the page is as wide as its container and its overflow scrolls, but
     the same element inside a flex or grid parent gets an automatic minimum of its
     *min-content* width — the whole command, on one line — and pushes the page sideways
     instead. Measured in Chromium at 320px: the page is 320px wide and the box scrolls
     internally (646px of content in 291px), which is the behaviour this keeps. */
  pre.command { margin: .55rem 0; padding: .55rem .75rem; overflow-x: auto;
    min-width: 0; max-width: 100%;
    background: var(--sunken); border: 1px solid var(--line); border-radius: var(--radius-sm);
    font-family: var(--font-mono); font-size: .85rem;
    line-height: 1.45; white-space: pre; }
  pre.command code { font: inherit; color: inherit; }
  /* The actions that end this phone's place in the family, kept together and away from
     "pause for 15 minutes". The border is the containment; each action is its own
     disclosure so nothing destructive is one click from the page. */
  .panel.danger { border-color: var(--bad); }
  .danger-action { border-top: 1px solid var(--line); padding: .7rem 0 .15rem; }
  .danger-action:first-of-type { border-top: 0; }
  .danger-action > summary { font-weight: 600; cursor: pointer; }
  .danger-action > p { margin: .5rem 0 0; }
  /* The same shape for a control that forgets something rather than ending something:
     closed until asked, and separated from the sentence above it by the same rule. A
     button reading "forget" under a paragraph is a button pressed while scrolling. */
  .confirm { border-top: 1px solid var(--line); margin-top: 1rem; padding-top: .55rem; }
  .confirm > summary { font-weight: 600; cursor: pointer; }
  .confirm > p { margin: .5rem 0 0; }
  .confirm > form { margin: .6rem 0 0; }
  .code { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 1.35rem;
          letter-spacing: .12em; }
  /* Sized by the stylesheet, not by width/height attributes, so the code stays sharp at
     any zoom and prints at the page's own scale rather than at a pixel size chosen for a
     screen. The white square around the modules is inside the SVG: a dark theme that
     painted the margin would leave a QR with no quiet zone, which is the one part of it
     that must stay light.
     Forced colours replace fill and stroke with system colours, which paints the quiet
     zone and the modules the same and leaves a black rectangle. The meaning of this
     graphic is its exact two colours, so it opts out — the one place on the portal where
     that is the accessible choice rather than a shortcut. */
  /* A QR square is 10rem at 100% and 20rem at 200%, which is wider than a phone: the width
     is capped at the column and the height follows the square's own ratio. */
  .pair-qr svg { display: block; width: 10rem; max-width: 100%; height: auto; aspect-ratio: 1;
    forced-color-adjust: none; }
  .skip-link { position: absolute; left: .75rem; top: -4rem; z-index: 2; padding: .5rem .7rem;
    background: var(--card); color: var(--fg); border: 2px solid var(--accent);
    border-radius: var(--radius-sm); }
  .skip-link:focus { top: .75rem; }
}

@layer utilities {
  /* Single-purpose classes, last before the overrides so a utility always means what it
     says: this is the layer a page reaches for when it needs one deviation, not a new
     component. */
  .meta { color: var(--muted); font-size: var(--text-xs); }
  /* The quiet sentence inside a tinted notice inherits the notice's ink. It has to live in
     this layer, not beside the notice itself: a layer beats specificity, and .meta is a
     utility, so the same selector written in components loses to this rule however
     specific it is. Measured: in the dark theme muted-on-amber is 4.22:1 and
     muted-on-sage 4.26:1, both under 4.5, while each notice's own ink is 9.4+ there. */
  .notice.warn .meta, .notice.bad .meta, .notice.ok .meta { color: inherit; }
  /* Text that belongs to a screen reader and not to the page: the compact form and the
     spoken form of the same duration cannot both be read aloud without saying it twice. */
  .sr-only { position: absolute; width: 1px; height: 1px; padding: 0; margin: -1px;
    overflow: hidden; clip: rect(0 0 0 0); white-space: nowrap; border: 0; }
  .grow { flex: 1; }
  .wide { width: 100%; }
  /* A pairing code is read aloud and typed on another device: space it, keep it legible. */
  .plain { color: inherit; }
  .pre { white-space: pre-wrap; }
  /* One class per step, because a dynamic inline width is exactly what the CSP drops. */
  ${Array.from({ length: 21 }, (_, i) => `.w${i * 5} { width: ${i * 5}%; }`).join(" ")}
}

@layer overrides {
  @media (max-width: 40rem) {
    header.bar { align-items: flex-start; padding: .75rem 1rem; }
    /* The account nav, and any nav still in the bar: the family's four links are in the
       drawer at this width, and the drawer's own rules (further down) give its list its
       geometry. */
    header.bar nav { width: 100%; gap: .7rem; overflow-x: auto; padding-bottom: .15rem; }
    header.bar .who { margin-left: 0; width: 100%; }
    main { padding: 1rem .85rem 3rem; }
    h1 { font-size: var(--text-xl); }
    table { display: block; overflow-x: auto; white-space: nowrap; }
    /* A cell whose value is a sentence — the last event and its timestamp — wraps instead of
       pushing the table sideways, because a clipped timestamp is a time nobody can read. */
    table tbody td { white-space: normal; }
    .row > input, .row > select, .row > button { max-width: 100%; }
    /* minmax(0, 1fr), not 1fr: a fraction's automatic minimum is its item's min-content,
       and one unbreakable token — a time zone name, a package id — is wider than a 320px
       phone at 200% type. The explicit zero floor lets the text wrap inside the track
       instead of widening the page. */
    .facts { grid-template-columns: minmax(0, 1fr); }
    .subnav { gap: 0; }
  }
  /* A table on a phone is a list of cards, not a sideways scroll. The scroll above is
     the fallback for a table that has not opted in; a table with the table-cards class
     restates its own headers beside each cell from the cell's data-label attribute, so
     the row reads top to bottom — a six-column table at 360px is otherwise either a
     horizontal drag that loses the other cells while you look at one, or six words a line
     under a header the reader has already scrolled past.
     Screen-only: on paper the table is the right shape and printing is not 360px wide
     just because the preview is. */
  @media screen and (max-width: 40rem) {
    .table-cards { display: block; overflow-x: visible; white-space: normal; }
    /* A caption keeps its table-caption display inside a table that is now a block, and in
       Chromium that shrinks it to a column one word wide. It is the table's name, so it is
       drawn as the block it reads as. */
    .table-cards caption { display: block; text-align: left; margin: 0 0 .4rem; }
    /* The headings move into the cells, so the header row would be a row of names with
       no values above a card that already says each name. */
    .table-cards thead { display: none; }
    .table-cards tbody, .table-cards tr, .table-cards td { display: block; }
    .table-cards tr { margin: 0 0 .6rem; padding: .5rem .7rem;
      background: var(--card); border: 1px solid var(--card-edge); border-radius: var(--radius-md); }
    .table-cards tr:last-child { margin-bottom: 0; }
    /* The label column is capped the same way: at 200% a 6rem label column is 192px, which
       left the answer column zero pixels wide on a 320px phone and pushed every control in
       it out of the table. */
    /* A value is a token as often as a sentence — a zone name, a package id, a time — and
       none of them has a space to wrap at, so the cell breaks them rather than scrolling. */
    .table-cards td { overflow-wrap: anywhere; display: grid; grid-template-columns: minmax(min(6rem, 40%), 40%) minmax(0, 1fr);
      gap: .5rem; align-items: baseline;
      padding: .2rem 0; border-bottom: 0; overflow-wrap: anywhere; }
    /* A labelled cell is two columns when the card is wide enough for both: the label on
       the left, the value on the right. At 200% type on a 320px phone the label column is
       65px, where "FOREGROUND" and "com.example.chat" both break into three characters a
       line — technically not overflowing, practically unreadable. The query is in em, so it
       measures the row in its own type sizes: 16em at 100% is narrower than any card this
       layout produces, and at 200% it is wider than all of them, which is exactly the point
       at which the two columns stop fitting. Nothing changes at 100%. */
    .table-cards tr { container-type: inline-size; }
    @container (max-width: 16em) {
      .table-cards td { grid-template-columns: minmax(0, 1fr); }
      .table-cards td::before { margin-bottom: .15rem; }
    }
    .table-cards td::before { content: attr(data-label); color: var(--muted);
      font-size: var(--text-2xs); letter-spacing: .04em; text-transform: uppercase; }
    /* A cell with no label spans the card: the app name cell on the limits page already
       carries its own checkbox label, and inventing a heading for it would be worse. */
    .table-cards td:not([data-label]) { display: block; }
    .table-cards td:not([data-label])::before { content: none; }
    .table-cards tr:target { outline-offset: 2px; }
  }
  /* The phone menu: a <details> because the CSP allows no script, and a <details> opens
     without one. It is the same four links as the bar, rendered from the same list, so the
     two cannot disagree about where they go or which page is marked as open. This block
     comes after the narrow-screen block above so its geometry wins there. */
  @media (max-width: 900px) {
    header.bar { align-items: center; }
    header.bar .nav-drawer { display: block; }
    header.bar > .bar-nav { display: none; }
    header.bar .nav-drawer > summary {
      display: inline-flex; align-items: center; gap: .4rem;
      min-height: 44px; padding: .35rem .65rem;
      border: 1px solid var(--card-edge); border-radius: var(--radius-sm);
      background: var(--card); color: var(--fg);
      font-size: var(--text-xs); font-weight: 600;
      list-style: none; cursor: pointer;
    }
    header.bar .nav-drawer > summary::-webkit-details-marker { display: none; }
    header.bar .nav-drawer > summary::after { content: "▾"; font-size: .8em; line-height: 1; }
    header.bar .nav-drawer[open] > summary { background: var(--sunken); }
    header.bar .nav-drawer[open] > summary::after { content: "▴"; }
    /* The panel drops out of the bar rather than pushing the page down: opening a menu
       must not move the content a parent is reading. */
    header.bar .nav-drawer nav {
      position: absolute; left: 1rem; right: 1rem; top: calc(100% - .3rem); z-index: 3;
      width: auto;
      display: grid; gap: .1rem; padding: .4rem;
      background: var(--card); border: 1px solid var(--card-edge);
      border-radius: var(--radius-md); font-size: var(--text-base);
    }
    header.bar .nav-drawer nav a {
      display: flex; align-items: center; gap: .4rem;
      min-height: 44px; padding: 0 .5rem;
      border-radius: var(--radius-sm); color: var(--fg);
    }
    header.bar .nav-drawer nav a:hover { background: var(--sunken); }
    header.bar .nav-drawer nav a[aria-current="page"] {
      background: var(--accent-soft); color: var(--on-accent-soft);
    }
  }
  /* Windows High Contrast replaces colour with a handful of system keywords, and a
     border drawn from a custom property is not one of them: the card outlines and the
     focus ring survived only because they happened to be dark enough. Boundaries are
     named as CanvasText and the focus ring as Highlight, so the page keeps its shape
     when colour is taken away. Filled controls get the platform's own button pair. */
  @media (forced-colors: active) {
    :root, html.theme-light, html.theme-dark, html.theme-oled,
    html.theme-hc-light, html.theme-hc-dark {
      --bg: Canvas; --fg: CanvasText; --muted: CanvasText;
      --card: Canvas; --accent: LinkText; --on-accent: Canvas; --accent-fg: var(--on-accent);
      --warn: CanvasText; --bad: CanvasText;
    }
    .card, .panel, .facts > div, fieldset, .notice, .notice.warn, .notice.bad, .notice.ok,
    .pill, .badge, .empty, .danger-action, .confirm, pre.command, input, select, textarea, table, th, td,
    .nav-drawer > summary, .nav-drawer nav, .chip, .switch-track, .mirror, .bedtime-bar,
    .filter-chip, .policy-actions { border-color: CanvasText; }
    /* A quotation is marked by its rule, which colour cannot carry here: the rule is
       kept and drawn in the system ink like every other border on the page. */
    .timeline blockquote { background: Canvas; border-left-color: CanvasText; color: CanvasText; }
    button, .button { background: ButtonFace; color: ButtonText; border: 1px solid ButtonText; }
    button.secondary, .button.secondary { background: Canvas; color: ButtonText; border-color: ButtonText; }
    /* The two controls whose state is drawn with a background rather than a word: with
       colour taken away an unchecked and a checked chip are the same rectangle, so the
       chosen one is re-drawn in the system's own highlight pair. */
    .chip:has(> input:checked) { background: Highlight; color: HighlightText; border-color: Highlight; }
    /* A matched word's wash is a background, and forced colours replace backgrounds with
       the canvas: without this a search hit is a word like any other, which is the one
       thing a highlight must not be. */
    mark { background: Highlight; color: HighlightText; }
    .switch:has(> input:checked) .switch-track { background: Highlight; border-color: Highlight; }
    .switch:has(> input:checked) .switch-track::after { background: HighlightText; }
    .bedtime-bar > span.night { background: Highlight; }
    .mirror li::before, .mirror .mirror-none::before { color: CanvasText; }
    .skip-link { border-color: CanvasText; }
    a:focus-visible, button:focus-visible, input:focus-visible, select:focus-visible,
    textarea:focus-visible, summary:focus-visible, [tabindex]:focus-visible,
    pre.command:focus-visible { outline: 2px solid Highlight; outline-offset: 2px; box-shadow: none; }
  }
  /* A preference, so it wins over whatever a later wave adds: an animation that only
     fades a card is still motion to a vestibular disorder, and a transition left at
     0.01ms is not a transition at all. The delay is zeroed too, because a zero duration
     with a delay still leaves the page waiting. */
  @media (prefers-reduced-motion: reduce) {
    /* The tokens are zeroed as well as the universal rule below: a component that uses
       var(--motion-base) in an animation shorthand would otherwise keep its length, and
       the universal rule only reaches properties that were actually used in a transition or
       animation. Zeroing the token is the contract; the rule is the belt. */
    :root { --motion-fast: .01ms; --motion-base: .01ms; --motion-slow: .01ms; }
    *, *::before, *::after {
      animation-delay: 0s !important;
      animation-duration: .01ms !important;
      animation-iteration-count: 1 !important;
      scroll-behavior: auto !important;
      transition-delay: 0s !important;
      transition-duration: .01ms !important;
    }
  }
  /* Paper is not a screen. The chrome, the theme switcher and every form disappear so a
     printed page is the record rather than a screenshot of an app; the theme's colours
     are replaced with one ink on white, because a dark scheme printed as-is is a page of
     near-black rectangles. Cards and rows refuse to split across a page break; a table
     may break between rows, never through one, and repeats its headings. */
  @media print {
    header.bar, footer, .subnav, .skip-link, .pager, .nav-drawer, form, button, .button,
    .filter-chips { display: none; }
    :root { color-scheme: light; }
    body { background: #fff; color: #000; font-size: 11pt; }
    main { max-width: none; margin: 0; padding: 0; }
    h1, h2, h3 { color: #000; break-after: avoid; }
    a, a:visited { color: #000; text-decoration: underline; }
    .card, .panel, .panel.danger, .facts > div, fieldset, .notice, .notice.warn, .notice.bad, .notice.ok {
      background: #fff; border-color: #000;
    }
    .facts dt, .meta, p.lede, th, .pill, .pill.active, .pill.stale, .pill.warn, .pill.bad,
    .badge, .badge-ok, .badge-warn, .badge-bad, .badge-active, .badge-neutral { color: #000; }
    .pill, .pill.active, .pill.stale, .pill.warn, .pill.bad, .badge, .empty { border-color: #000; }
    /* A badge prints as an outlined label: the soft container is a screen cue, and on
       paper the shape, the glyph and the word are what carry the state. */
    .badge { background: #fff; }
    .pd-illustration .ill-parchment, .pd-illustration .ill-parchment-deep { fill: #eee; }
    .pd-illustration .ill-sage, .pd-illustration .ill-sage-soft, .pd-illustration .ill-line { fill: #000; }
    th, td { border-bottom: 1px solid #000; }
    tr:target { background: #fff; outline: 1px solid #000; }
    .meter { background: #000; opacity: 1; }
    /* A command box is a theme surface on screen and would print as a dark rectangle
       around the one line a parent copies. The confirmation keeps its rule in ink. */
    pre.command { background: #fff; border-color: #000; }
    /* A capture prints whole and in ink: a tinted panel would be a grey block, and the
       screen-only scroll box is not a thing paper has. */
    .timeline blockquote { background: #fff; border-left-color: #000; }
    .confirm { border-top-color: #000; }
    /* A chart prints as ink: the bars, the hatch lines, the rules and the numbers are all
       the same black, and the hatching still separates the series — and the part of a bar
       above the allowance — without colour. */
    .chart-bar, .chart-value, .chart-label { fill: #000; }
    .chart-hatch-line, .chart-grid, .chart-gap, .chart-budget { stroke: #000; }
    .chart-svg { max-width: 100%; break-inside: avoid; }
    /* The numbers behind a drawing print whether or not someone collapsed them on screen:
       paper has no disclosure triangle, and a printed chart with no table is a picture of
       a week with no record of one. */
    .chart-table::details-content { content-visibility: visible; }
    .chart-table > summary { display: none; }
    /* A highlight on paper is not a background — browsers drop it by default — so a matched
       word is marked the way ink marks one: with a rule under it. */
    mark { background: #fff; color: #000; text-decoration: underline;
      text-decoration-thickness: 2px; text-underline-offset: .15em; }
    .card, .panel, .facts > div, .notice, .pill-note, tr { break-inside: avoid; }
    thead { display: table-header-group; }
  }
}
`;

/**
 * Where the header's sign-out form goes.
 *
 * Signing out is a POST now: a GET can be fired by a browser prefetcher, a link
 * scanner, or any page that can include an `<img src>`, and any of those ending a
 * parent's session is a bug. layout() cannot mint the per-browser double-submit token
 * itself, and it is called fifty times — so it leaves this slot and index.js's html(),
 * the one function every page passes through, fills it in. One that forgot to pass a
 * token would be a header with no way out.
 */
export const SIGN_OUT_SLOT = "<!--pd-sign-out-->";

/** @param {string} csrf */
export function signOutForm(csrf) {
  return `<form class="sign-out" method="post" action="/sign-out">
      <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
      <button type="submit" class="plain">Sign out</button>
    </form>`;
}

/**
 * What `GET /sign-out` renders: a confirmation, never an action.
 *
 * The route used to end the session on a GET. A prefetcher, a bookmark sync, or a
 * stale link therefore signed a parent out with no click. Someone arriving from an old
 * link now gets one button that does what the link used to do.
 *
 * @param {{csrf: string, email?: string, error?: string}} opts
 */
export function signOutPage({ csrf, email = "", error = "" }) {
  return `<h1>Sign out of Phone Diary?</h1>
<p class="lede">${email ? `This ends the sign-in for ${escapeHtml(email)} in this browser only.` : "This ends the sign-in for this browser only."}</p>
${error ? `<div class="notice bad" role="alert">${escapeHtml(error)}</div>` : ""}
<form class="stack" method="post" action="/sign-out">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <button type="submit">Sign out</button>
</form>
<p class="meta">The phone keeps recording, and any other browser stays signed in. To end
all of them, open <a href="/account/sessions">Sessions</a>.</p>
<p class="meta"><a href="/">Stay signed in</a></p>`;
}

/**
 * The shape a status badge's mark takes, as a tiny filled path.
 *
 * A separate element from the icon rather than a background image, because the
 * shape has to be in the accessibility tree's blind spot *and* in the printout:
 * `aria-hidden` on an inline SVG does both, while a CSS background would vanish in
 * forced-colors mode and a glyph from a font would drag in a font dependency.
 *
 * @param {keyof typeof BADGE_SHAPES} shape
 */
function badgeShape(shape) {
  const mark = BADGE_SHAPES[shape];
  if (!mark) throw new Error(`unknown badge shape: ${shape}`);
  return (
    `<svg class="badge-shape" viewBox="0 0 12 12" width="10" height="10"` +
    ` aria-hidden="true" focusable="false"><path d="${mark.d}"/></svg>`
  );
}

/**
 * One state, said three ways at once: a shape, a glyph and a word.
 *
 * The word is the badge's text and the only thing a screen reader hears; the shape
 * and the glyph are `aria-hidden`, because repeating "warning triangle" before
 * "not on the phone yet" is noise, not information. What they buy is the reader who
 * cannot tell the amber from the sage: the triangle and the square are still
 * different shapes in a greyscale screenshot, in a monochrome print, and in
 * Windows High Contrast, which is the whole of WCAG 1.4.1.
 *
 * Colours are theme tokens on the tone's soft container — never a solid brand fill,
 * whose light-theme success pair measured 6.37:1 and would have made the AAA claim
 * false. `portal/test/badges-empty-states.test.mjs` walks all five themes x five
 * tones against a 7.74:1 floor.
 *
 * @param {{tone?: "ok"|"warn"|"bad"|"active"|"neutral", label: string, icon?: string}} opts
 */
export function statusBadge({ tone = "neutral", label, icon }) {
  const spec = BADGE_TONES[tone];
  if (!spec) throw new Error(`unknown badge tone: ${tone}`);
  // A badge is a word first. An empty or missing label would render a pill that says
  // "undefined" — a state invented by a caller's bug, on the page a parent trusts.
  if (typeof label !== "string" || label.trim() === "") {
    throw new Error("a status badge needs a label");
  }
  const glyph = icon ?? spec.icon;
  return (
    `<span class="badge badge-${tone}" data-shape="${spec.shape}">` +
    `${badgeShape(spec.shape)}${iconSvg(glyph)}` +
    `<span class="badge-label">${escapeHtml(label)}</span></span>`
  );
}

/**
 * The five tones, and the shape and glyph each one owns.
 *
 * Shape and tone are one-to-one on purpose: a test asserts that no two tones share a
 * shape, so "triangle" always means "look at this" no matter which page it is on.
 * The icons are the semantic ones — a tick, a warning triangle, a cross, a shield —
 * rather than a generic dot per colour.
 */
const BADGE_TONES = Object.freeze({
  ok: Object.freeze({ shape: "circle", icon: "check" }),
  warn: Object.freeze({ shape: "triangle", icon: "alert" }),
  bad: Object.freeze({ shape: "square", icon: "cross" }),
  active: Object.freeze({ shape: "diamond", icon: "shield" }),
  // The hourglass, not the clock: a clock's face is a circle, and beside the circle
  // badge it read as two circles with a dash between them. The silhouette has to be
  // unmistakable on its own, so the neutral glyph is the one that is not round.
  neutral: Object.freeze({ shape: "bar", icon: "hourglass" }),
});

/**
 * The badge tone for a pill class that predates badges.
 *
 * The `.pill` vocabulary is older and coarser than the badge vocabulary — it has
 * `stale` and an empty string where a badge has `warn` and `neutral` — and it is
 * still used for inline labels that carry no state (a count, a disclosure). This map
 * is the one place the two vocabularies are bridged, so a status that was `active`
 * becomes a badge with a shape and a glyph rather than a differently-coloured pill.
 *
 * @type {Readonly<Record<string, "ok"|"warn"|"bad"|"active"|"neutral">>}
 */
const BADGE_TONE_FOR_PILL = Object.freeze({
  "": "neutral",
  active: "ok",
  warn: "warn",
  stale: "warn",
  bad: "bad",
});

/**
 * A status badge from a legacy pill class and its label.
 *
 * @param {string} label @param {string} pillTone
 */
function pillBadge(label, pillTone) {
  return statusBadge({ tone: BADGE_TONE_FOR_PILL[pillTone] ?? "neutral", label });
}

/**
 * An empty state: the drawing, and whatever the caller already said.
 *
 * The caller keeps its sentence — these are the pages whose exact wording a dozen
 * tests and three UX reviews pinned — and this adds the calm picture beside it. The
 * illustration is decorative, so the markup stays `aria-hidden` and the meaning
 * stays in the words.
 *
 * The function itself lives in lib/empty-state.js now, because the diary's timeline and
 * its zero-result search need the same drawing and importing it from here would have made
 * the two view modules import each other. It is re-exported from this file so callers and
 * tests that have always reached for `views.emptyState` keep working.
 */
export { emptyState };

/**
 * The count of waiting asks, as a pill inside the Requests link.
 *
 * A child who is waiting is the one thing on the portal that needs an answer rather
 * than a reading, and before this the only page that said so was the one she had to
 * open first. The number now travels in the frame, so it is on every family page.
 *
 * The digits are hidden from the assistive tree and the sentence behind them is not:
 * read literally the link would be "Requests 2 (2 pending)", the same number twice.
 * Sighted speech-input users still get "Requests" as the start of the visible label,
 * which is what WCAG 2.5.3 asks for.
 *
 * Zero renders nothing at all — a pill reading 0 is a badge about a problem that does
 * not exist, and it would sit in the header of every quiet day.
 *
 * @param {number} count
 */
function requestsBadge(count) {
  const n = Number(count);
  // A count is a whole number no smaller than one. A fraction would be a bug upstream,
  // and rounding it into a badge would turn that bug into a plausible-looking figure.
  if (!Number.isInteger(n) || n < 1) return "";
  // The space before the pill separates the two visible parts; the spoken sentence
  // follows the hidden digits directly, so the link is read "Requests (2 pending)".
  return ` <span class="pill" aria-hidden="true">${n}</span><span class="sr-only">(${n} pending)</span>`;
}

/**
 * @param {{title: string, body: string, email?: string, familyId?: string, current?: string,
 *   scripts?: string, noindex?: boolean, pendingAsksCount?: number}} opts
 */
export function layout({
  title,
  body,
  email = "",
  familyId = "",
  current = "",
  scripts = "",
  noindex = false,
  pendingAsksCount = 0,
}) {
  // A single-link Account nav is still a nav: the page it points at says so while it is
  // open, which is the same state the family nav and every subnav carry.
  const onAccount = current === "account" || current === "passkeys" || current === "sessions";
  // The four destinations, written once. The bar shows them above 900px and the drawer
  // shows them below it — the same list, rendered twice, because a link that existed in
  // one and not the other would be a page a parent cannot reach from the phone she is
  // holding. The drawer is a <details> for the same reason the sign-out control is a
  // form: the CSP allows no script, so a menu that needed one would be a menu that is
  // missing.
  const familyLinks = familyId
    ? `
         <a href="/f/${familyId}" ${current === "overview" ? 'aria-current="page"' : ""}>Home</a>
         <a href="/f/${familyId}/requests" ${current === "requests" ? 'aria-current="page"' : ""}>Requests${requestsBadge(pendingAsksCount)}</a>
         <a href="/f/${familyId}/reports" ${current === "reports" ? 'aria-current="page"' : ""}>Reports</a>
         <a href="/account">Account</a>
       `
    : "";
  const nav = familyId
    ? `<details class="nav-drawer">
  <summary>Menu${requestsBadge(pendingAsksCount)}</summary>
  <nav aria-label="Family navigation">${familyLinks}</nav>
</details>
     <nav class="bar-nav" aria-label="Family navigation">${familyLinks}</nav>`
    : email
      ? `<nav aria-label="Account navigation"><a href="/account" ${onAccount ? 'aria-current="page"' : ""}>Account</a></nav>`
      : "";

  return `<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="referrer" content="same-origin">
<title>${escapeHtml(title)} · Phone Diary</title>
${noindex
    // /demo shows a fictional family so a parent can judge the product before installing
    // anything. Invented names and numbers in a search result would be the opposite of
    // that: a real-looking page about a child who does not exist.
    ? `<meta name="robots" content="noindex">
`
    : ""}<link rel="icon" href="/favicon.svg" type="image/svg+xml">
<link rel="icon" href="/favicon.ico" sizes="any">
<link rel="apple-touch-icon" href="/apple-touch-icon.png">
<link rel="manifest" href="/manifest.webmanifest">
<meta name="theme-color" content="#fbfaf8" media="(prefers-color-scheme: light)">
<meta name="theme-color" content="#16171a" media="(prefers-color-scheme: dark)">
<meta name="mobile-web-app-capable" content="yes">
<meta name="apple-mobile-web-app-capable" content="yes">
<meta name="apple-mobile-web-app-status-bar-style" content="default">
<meta name="apple-mobile-web-app-title" content="Phone Diary">
<meta name="description" content="Phone Diary: see what is recorded on the child’s phone, and set limits.">
<link rel="stylesheet" href="/assets/portal.css">
</head>
<body>
<a class="skip-link" href="#main-content">Skip to main content</a>
<header class="bar">
  <strong>Phone Diary</strong>
  ${nav}
  <span class="who">
    <!-- Words, not glyphs. The labels used to be ☀ ☾ ● A with title tooltips, which
         are invisible on a touch screen and unreadable at 12 px for the parent this is
         built for; the glyphs survive as decoration only. axe cannot measure the contrast
         of a symbol character — it reports these two as needing review rather than as
         violations — which is why Pa11y's "needs review" results are warnings in this
         repository's gate and not errors. -->
    <span class="theme-group" role="group" aria-label="Colour theme">
      <a href="/theme?set=light" class="theme"><span aria-hidden="true">☀</span> Light</a>
      <a href="/theme?set=dark" class="theme"><span aria-hidden="true">☾</span> Dark</a>
      <a href="/theme?set=oled" class="theme"><span aria-hidden="true">●</span> Black</a>
      <a href="/theme?set=system" class="theme"><span aria-hidden="true">A</span> Auto</a>
      <!-- The two high-contrast modes are written out rather than hidden behind a menu:
           the parent who needs them is the one least able to go looking, and a theme
           nobody can find is a theme that does not exist. -->
      <a href="/theme?set=hc-light" class="theme">Contrast light</a>
      <a href="/theme?set=hc-dark" class="theme">Contrast dark</a>
    </span>
    ${email ? `<span class="who-text">${escapeHtml(email)}</span> ${SIGN_OUT_SLOT}` : ""}
  </span>
</header>
<main id="main-content">${body}</main>
<footer>Transparent, permission-scoped monitoring. The child can see what is recorded.</footer>
${scripts}
</body>
</html>`;
}

/** @param {{id: string}} family @param {{id: string}} device @param {string} current */
function deviceNavigation(family, device, current) {
  const base = `/f/${family.id}/devices/${device.id}`;
  const links = [
    ["Home", `/f/${family.id}`, ""],
    ["Device status", base, "status"],
    ["Limits", `${base}/policy`, "limits"],
    ["Stats", `${base}/stats`, "stats"],
    ["Advanced collection", `${base}/policy/advanced`, "advanced"],
    ["Diary", `${base}/diary`, "diary"],
  ];
  return `<nav class="subnav" aria-label="Phone navigation">${links
    .map(([label, href, key]) => `<a href="${href}" ${current === key ? 'aria-current="page"' : ""}>${label}</a>`)
    .join(" · ")}</nav>`;
}

/**
 * The demo's own navigation: the sections this one page actually renders.
 *
 * `/demo` was built with the real subnav — Home, Device status, Limits, Stats, Advanced
 * collection, Diary — pointed at `/f/demo-family/...`, and those are session-guarded
 * routes: every one of them answered a visitor with a redirect to sign-in. The demo exists
 * for someone who has not installed anything yet, so a page whose controls all lead to a
 * login is the wrong first impression. These anchors point at what is on the page, in the
 * order it is on the page, and there is nothing here that does not resolve.
 */
function demoNavigation() {
  const links = [
    ["This phone", "#device-live-summary"],
    ["Limits", "#limits"],
    ["Last 7 days", "#stats"],
    ["Recent commands", "#device-live-commands"],
  ];
  return `<nav class="subnav" aria-label="Demo sections">${links
    .map(([label, href]) => `<a href="${href}">${label}</a>`)
    .join(" · ")}</nav>`;
}

/**
 * The one navigation the three account pages share.
 *
 * They are one place — who you are, how you get in, and where you are signed in — reached
 * from three links in the header, and each page used to end at its own edge: a parent who
 * signed in on a laptop and wanted to end that session had to go back to the header to
 * find the way. The same three links in the same order on all three pages make the group
 * navigable, and `aria-current="page"` is the only thing that changes between them — the
 * control tells a screen reader which page this is, rather than relying on a visual
 * highlight that a high-contrast theme or a screen reader user never sees.
 *
 * Exported so a test can hold all three pages to one navigation instead of pinning three
 * copies of the same markup.
 *
 * @param {string} [current] the page being rendered: "account", "passkeys" or "sessions"
 */
export function accountSubNav(current = "") {
  const links = [
    ["Account", "/account", "account"],
    ["Passkeys", "/account/passkeys", "passkeys"],
    ["Sessions", "/account/sessions", "sessions"],
  ];
  return `<nav class="subnav" aria-label="Account navigation">${links
    .map(([label, href, key]) => `<a href="${href}" ${current === key ? 'aria-current="page"' : ""}>${label}</a>`)
    .join(" · ")}</nav>`;
}

/** @param {{csrf: string, error?: string, notice?: string, passkeysAvailable?: boolean, passwordLogin?: boolean, emailSignIn?: boolean}} opts */
export function signInPage({ csrf, error = "", notice = "", passkeysAvailable = true, passwordLogin = false, emailSignIn = true }) {
  return `
<h1>Sign in</h1>
<p class="lede">The parent portal shows what is recorded, and lets you set limits.</p>
<p class="meta">${passwordLogin
    ? "Development mode: password sign-in is enabled as well."
    : emailSignIn
      ? "There is no password. Use a link, your Google account, or a passkey."
      : "There is no password. Use your Google account or a passkey."}</p>
${error ? `<div class="notice bad" role="alert">${escapeHtml(error)}</div>` : ""}
${notice ? `<div class="notice" role="status">${escapeHtml(notice)}</div>` : ""}

${emailSignIn
    ? `<h2>Email me a link</h2>
<form class="stack" method="post" action="/auth/magic-link">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <label for="email">Email</label>
  <input id="email" name="email" type="email" autocomplete="email" required>
  <button type="submit">Send the link</button>
  <p class="meta">Already signed in with Google? Use Google again. Supabase sends no link
  for an account created that way, so an email that never arrives is not a fault.</p>
</form>`
    : `<div class="notice warn" role="status">
  <p><strong>Email sign-in is not available on this portal yet.</strong></p>
  <p class="meta">It cannot send mail until the owner finishes the email setup. Use
  <strong>Continue with Google</strong> below — it signs you in without sending anything.</p>
</div>`}

<h2>Continue with Google</h2>
<p class="meta">You will be taken to Google and brought straight back.</p>
<a class="button" href="/auth/google">Continue with Google</a>

<h2>Use a passkey</h2>
<p class="meta">A passkey lives on your device and cannot be phished or reused elsewhere.</p>
${passkeysAvailable
    ? `<div id="passkey-panel" aria-busy="false">
  <button type="button" id="passkey-signin">Sign in with a passkey</button>
  <p class="meta" id="passkey-status" role="status"></p>
  <div class="notice bad" id="passkey-error" hidden></div>
</div>
<noscript>
  <div class="notice warn" role="status">
    <p><strong>Signing in with a passkey needs JavaScript.</strong> The browser runs the
    ceremony, so the button above will not respond with scripts switched off — use the
    email link or <em>Continue with Google</em>, which both finish on the server.</p>
  </div>
</noscript>
<script src="/assets/supabase.js"></script>
<script type="application/json" id="pd-auth-config">${jsonBlock({ action: "passkey-signin", csrf, supabaseUrl: passkeyConfig.supabaseUrl, anonKey: passkeyConfig.anonKey })}</script>
<script src="/assets/portal-auth.js"></script>`
    : `<p class="meta">Passkeys need HTTPS. Use a link or Google on this address.</p>`}
<p class="meta">Adding a passkey happens after your first sign-in, from <a href="/account/passkeys">your account</a>.</p>
${passwordLogin ? `<h2>Development: password</h2>
<form class="stack" method="post" action="/sign-in">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <label for="dev-email">Email</label>
  <input id="dev-email" name="email" type="email" autocomplete="email" required>
  <label for="dev-password">Password</label>
  <input id="dev-password" name="password" type="password" autocomplete="current-password" required>
  <button type="submit">Sign in with a password</button>
</form>` : ""}`;
}

/**
 * OAuth lands here with the tokens in the URL *fragment* (Supabase's implicit
 * flow), which the server never sees. The browser posts them to /auth/session,
 * which verifies them with getUser before issuing a cookie — the same rule as
 * passkeys: tokens are not trusted because a page sent them.
 */
export function fragmentCallbackPage({ csrf }) {
  // CSP is script-src 'self', so the handler is an external file and its
  // configuration is a JSON block (data, never executed).
  // Escaped for "<" only: HTML-escaping quotes here would make the JSON
  // unparseable, and JSON.parse failing is a silent dead page.
  const config = jsonBlock({ action: "fragment", csrf });
  return `
<h1>Signing you in…</h1>
<p class="meta">Finishing sign-in with Google.</p>
<div class="notice bad" id="pd-auth-error" hidden></div>
<noscript>
  <div class="notice warn" role="alert">
    <p><strong>This last step needs JavaScript.</strong> Google hands the sign-in back to
    this page, and the page cannot read it with scripts switched off.</p>
    <p>Turn JavaScript on for this site and reload, or <a href="/sign-in">go back and ask
    for an email link</a> — the link in that email finishes sign-in on the server, so it
    works without scripts.</p>
  </div>
</noscript>
<script type="application/json" id="pd-auth-config">${config}</script>
<script src="/assets/portal-auth.js"></script>`;
}

/** Manage passkeys for the signed-in account. */
/**
 * Account settings: which ways in this person has.
 *
 * A Google-first parent has no email credential of their own — GoTrue created the account
 * from the provider — so "sign in with a link" would silently depend on a mailbox they
 * never confirmed here. This page makes the gap visible and offers the link step.
 */
/**
 * The Device Owner walkthrough.
 *
 * The re-arm code ships, but a parent could not reach it: nothing in the product said what
 * provisioning is, what it costs, or what to type. This page is that missing path, and it
 * leads with the cost, because the first step erases the phone.
 *
 * Nothing here is guessed: the component name is PhoneDiaryAdmin.component(), and every
 * caveat below is one §24.3 of docs/13-guard-hardening.md already records.
 */
export function managedPhonePage({ device, family, email = "" }) {
  const component = "com.jeffers.phonediary/.admin.PhoneDiaryAdmin";
  return `<h1>Make this phone fully managed</h1>
${deviceNavigation(family, device, "status")}
<p class="lede">Optional. ${escapeHtml(device.nickname)} keeps working without this.</p>

<div class="notice bad" role="alert">
  <p><strong>The first step erases the phone.</strong> Provisioning only works on a device
  that has just been reset and has no accounts on it. Everything on ${escapeHtml(device.nickname)}
  goes, including photos and messages. Do not start this on a phone that is in use.</p>
</div>

<h2>What it changes</h2>
<p>Today, if the accessibility service is switched off, nothing blocks a limited app and the
portal can only say so. With this phone fully managed, the app is allowed to switch the
service back on itself — so "limits paused" heals within a minute instead of waiting for
someone to notice.</p>
<p>It does not hide anything. The switch is visibly on, and the phone's own list records
that the limits were switched back on.</p>

<h2>What you need</h2>
<ul>
  <li>A computer with this phone attached by USB, and <code>adb</code> installed.</li>
  <li>The Phone Diary APK on that computer.</li>
  <li>About twenty minutes, and the child's phone in front of you.</li>
</ul>

<h2>Steps</h2>
<ol>
  <li><strong>Back up anything you want to keep.</strong> There is no way round this step.</li>
  <li><strong>Factory reset</strong> the phone, and during setup <strong>skip signing in</strong>
  to any account. A device with an account already on it is refused.</li>
  <li>Finish setup, then enable <strong>Developer options → USB debugging</strong>.</li>
  <li>Install the app from the computer: <code>adb install phone-diary.apk</code></li>
  <li>Make it the owner:
    <pre class="command" tabindex="0"><code>adb shell dpm set-device-owner ${escapeHtml(component)}</code></pre>
    A line reading <code>Success</code> is what you want.</li>
  <li>Open Phone Diary and pair it to ${escapeHtml(family.name)} with a pairing code, as usual.</li>
</ol>

<h2>Undoing it</h2>
<p>An owner cannot simply be deleted: the app can release ownership from its own settings, or
a factory reset removes it. That is also why this is worth deciding once, deliberately.</p>

<p class="meta">The technical record, including why the shared test handsets are not
provisioned, is in <code>docs/13-guard-hardening.md</code> §24.3.</p>`;
}

/**
 * The account page: which ways in this person has, and the one fact about the browser she
 * is holding.
 *
 * A parent opening `/account` is asking two things — "can I still get in?" and "is this
 * the browser I think it is?". The first was answered; the second was only a link to a
 * list she then had to read. The request's own User-Agent answers it in one line, and
 * nothing here is inferred beyond what the browser itself said: an unknown agent gets
 * "This browser" rather than a guess, and "Other browser" is not repeated, because the
 * badge already says which browser this is ("other" than what?).
 *
 * @param {{email: string, providers?: string[], hasEmailIdentity?: boolean, passkeys?: number, notice?: string, error?: string, currentUserAgent?: string}} opts
 */
export function accountPage({
  email,
  providers = [],
  hasEmailIdentity = false,
  passkeys = 0,
  notice = "",
  error = "",
  currentUserAgent = "",
}) {
  // "connected" is the wrong word for a way in that works without being set up: a magic
  // link signs in a Google-only account because GoTrue matches the address, so calling it
  // "not connected" beside a paragraph saying it works was the page arguing with itself.
  const method = (name, state) =>
    `<li>${escapeHtml(name)} — ${statusBadge({
      tone: state === "connected" || state === "available" ? "ok" : "warn",
      label: state,
      icon: state === "connected" || state === "available" ? "key" : "alert",
    })}</li>`;
  // browserLabel() answers "Browser not identified" and "Other browser" for agents it
  // does not know; beside a "Current session" badge both would read as a contradiction,
  // so the sentence falls back to the one thing that is certainly true.
  const agent = browserLabel(currentUserAgent);
  const named = agent === "Browser not identified" || agent === "Other browser" ? "" : agent;
  const currentBrowserLine = named ? `${escapeHtml(named)} — this browser, signed in now` : "This browser, signed in now";
  return `<h1>Your account</h1>
${accountSubNav("account")}
<p class="lede">${escapeHtml(email)}</p>
${notice ? `<div class="notice ok" role="status">${escapeHtml(notice)}</div>` : ""}
${error ? `<div class="notice bad" role="alert">${escapeHtml(error)}</div>` : ""}

<h2>How you sign in</h2>
<ul>
  ${method("Google", providers.includes("google") ? "connected" : "not connected")}
  ${method("Email link", "available")}
  ${method(`Passkey${passkeys === 1 ? "" : "s"}`, passkeys > 0 ? "connected" : "none yet")}
</ul>

<p class="meta">${hasEmailIdentity
    ? `A link sent to ${escapeHtml(email)} signs you in.`
    : `A link sent to ${escapeHtml(email)} also signs you in, to this same account — GoTrue
       matches on the address, so there is nothing to set up. It needs the portal's mail
       service; the sign-in page says whether that is working.`}</p>

<h2>Passkeys</h2>
<p><a href="/account/passkeys">Manage passkeys</a></p>

<h2>Where you are signed in</h2>
<p>${statusBadge({ tone: "active", label: "Current session", icon: "key" })} ${currentBrowserLine}.</p>
<p><a href="/account/sessions">Every browser signed in to this account</a>, and a way to end
one you do not recognise.</p>`;
}

/**
 * Manage passkeys for the signed-in account.
 *
 * Two halves of one ceremony. The page is readable with scripts off, so what needs
 * JavaScript says so in a `<noscript>` rather than leaving a button that quietly does
 * nothing; and while the browser's own prompt is open the region holding the button is
 * `aria-busy`, with a status line saying what is being waited for — a disabled button is
 * not re-announced, so a changed label reaches only the people who can see it.
 *
 * @param {{csrf: string, email: string, passkeys?: any[], unavailable?: boolean}} opts
 */
export function passkeysPage({ csrf, email, passkeys = [], unavailable = false }) {
  const rows = passkeys
    .map((k) => {
      // `created_at` arrives in whatever shape the provider prints — a `<time datetime>`
      // needs ISO, and the reader needs words rather than `2026-11-30 10:00:00+00`.
      const added = k.created_at ? timeElement(k.created_at) : "Not recorded";
      return `<tr><td>${escapeHtml(k.friendly_name || "Passkey")}</td>
      <td class="meta">${added}</td></tr>`;
    })
    .join("");
  const content = unavailable
    ? `<div class="notice bad" role="alert"><p><strong>Passkeys are temporarily unavailable.</strong></p><p>Reload this page to try again. Your existing sign-in methods are unchanged.</p></div>`
    : rows
      ? `<table><thead><tr><th>Name</th><th>Added</th></tr></thead><tbody>${rows}</tbody></table>`
      : `<p class="meta">No passkeys yet.</p>`;

  return `
<h1>Your account</h1>
${accountSubNav("passkeys")}
<p class="lede">${escapeHtml(email)}</p>
<h2>Passkeys</h2>
${content}
<div id="passkey-panel" aria-busy="false">
  <p class="meta">A passkey lets you sign in without email, and cannot be reused on another site.</p>
  <button type="button" id="passkey-register">Add a passkey</button>
  <p class="meta">Your browser asks for your fingerprint, face, or screen lock. That check
  happens on this device; the portal only receives the public half.</p>
  <p class="meta" id="passkey-status" role="status"></p>
  <div class="notice bad" id="passkey-error" hidden></div>
</div>
<noscript>
  <div class="notice warn" role="status">
    <p><strong>Adding a passkey needs JavaScript.</strong> Your browser runs the ceremony,
    and this page cannot start it with scripts switched off — the button above will not
    respond.</p>
    <p>You can still sign in with an email link or your Google account, and a passkey you
    already have keeps working.</p>
  </div>
</noscript>
<script src="/assets/supabase.js"></script>
<script type="application/json" id="pd-auth-config">${jsonBlock({ action: "passkey-register", csrf, supabaseUrl: passkeyConfig.supabaseUrl, anonKey: passkeyConfig.anonKey })}</script>
<script src="/assets/portal-auth.js"></script>`;
}

/** @param {{families: any[], email: string}} opts */
export function noFamilyPage({ families, email }) {
  if (families.length > 0) {
    return `<h1>Choose a family</h1>
<ul>${families.map((f) => `<li><a href="/f/${f.id}">${escapeHtml(f.name)}</a></li>`).join("")}</ul>`;
  }
  // Reachable only if a redirect is skipped; the chooser lives at /start.
  return `<h1>No family yet</h1>
<p class="lede">This account is signed in but is not a member of a family.</p>
<p><a class="button" href="/start">Set up a family, or join one</a></p>`;
}

/**
 * The first screen a new parent sees, and the only one where the two paths are put
 * side by side: start a household, or join the one they were invited to. The old page
 * told them to "create one from the app" and offered neither.
 *
 * @param {{csrf: string, error?: string, notice?: string, pendingToken?: string}} opts
 */
export function startPage({ csrf, error = "", notice = "", pendingToken = "" }) {
  return `<h1>Set up Phone Diary</h1>
<p class="lede">Two ways in. One of them is yours — you can start a family or join the
one another parent made.</p>
${error ? `<div class="notice bad" role="alert">${escapeHtml(error)}</div>` : ""}
${notice ? `<div class="notice" role="status">${escapeHtml(notice)}</div>` : ""}

<section class="panel">
  <h2>Start a new family</h2>
  <p>If you are the first parent setting this up, name your household. You will get a
  pairing code to type on your child's phone.</p>
  <form method="post" action="/start/family">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <label for="family-name">What should we call your household?</label>
    <input id="family-name" name="name" required maxlength="80" autocomplete="off"
           placeholder="e.g. Winslow household">
    <button type="submit">Create our family</button>
  </form>
</section>

<section class="panel">
  <h2>Join a family that already exists</h2>
  <p>If another parent set this up — the other parent, or a grandparent — paste the
  invite they sent you. The whole link or just the long code from it.</p>
  <form method="post" action="/start/join">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <label for="invite-token">Invite link or code</label>
    <input id="invite-token" name="token" required autocomplete="off"
           value="${escapeHtml(pendingToken)}">
    <button type="submit">Join the family</button>
  </form>
</section>

<p class="meta">Whatever you choose, your child can see everything this account records.</p>`;
}

/**
 * A parent who already has a family, clicking an invite link.
 *
 * `/start` cannot answer this: it sends an account that already belongs to a family
 * straight to its own overview, so the token was parked in a cookie and never offered
 * again — the link appeared to do nothing. This page says what the link is for, and the
 * button is a POST, because a GET that silently adds an account to another family is a
 * link anyone could make a parent follow.
 *
 * @param {{csrf: string, token: string, email?: string, error?: string}} opts
 */
export function joinPage({ csrf, token, email = "", error = "" }) {
  return `<h1>Join this family</h1>
<p class="lede">${email ? `You are signed in as ${escapeHtml(email)}. ` : ""}The invitation
adds this account to the family that sent it. You will see the same screens that family's
other parent sees — and so will the child.</p>
${error ? `<div class="notice bad" role="alert">${escapeHtml(error)}</div>` : ""}
<form method="post" action="/start/join" class="stack">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="token" value="${escapeHtml(token)}">
  <button type="submit">Join this family</button>
</form>
<p class="meta"><a href="/">Not now</a> — nothing changes unless you press the button.</p>`;
}

/**
 * "Set up your child's phone": the code, or the way to ask for one.
 *
 * This is the body of the first screen a parent meets when the family has no phone
 * reporting to it — the exact moment the product used to leave them with "Open the app on
 * the child's phone and enter a pairing code" and no code.
 *
 * This is a body rather than a panel of its own. It used to render `<div class="panel">`
 * and the overview wrapped it in `<details class="panel">`, so a parent with a paired phone
 * saw two borders for one section, two names for it ("Add another phone" and "Set up your
 * child's phone"), and — the sentence that made this a defect rather than untidiness —
 * "No phone is reporting to this family yet" printed directly above a card listing that
 * phone. `firstPhone` is that fact, passed by the page that knows it.
 *
 * With a code in hand the same eight characters are shown three ways: grouped the way they
 * are typed, spelled out for the ear (the visible code is `aria-hidden`, so a screen reader
 * hears "B 8 C 4 B A C 2" once rather than a word that sounds like "bate"), and as a square
 * a camera reads. The expiry is a `<time datetime>`, not a phrase, and asking again is a
 * form in the panel: a lapsed code used to be replaced only by reloading the page and
 * hoping the one-time cookie handed the button back.
 *
 * @param {{csrf: string, familyId: string, code?: string, expiresAt?: string,
 *   error?: string, firstPhone?: boolean}} opts
 */
export function pairingPanel({
  csrf,
  familyId,
  code = "",
  expiresAt = "",
  error = "",
  firstPhone = true,
}) {
  const failure = error ? badNotice(error) : "";
  const action = `/f/${escapeHtml(familyId)}/pairing-code`;
  const csrfField = `<input type="hidden" name="csrf" value="${escapeHtml(csrf)}">`;

  if (!code) {
    return `${failure}<p>${firstPhone
      ? "No phone is reporting to this family yet. Get a code, then type it into the app on your child's phone."
      : "Get a code, then type it into the app on your child's phone. Each phone needs its own."}</p>
<form method="post" action="${action}">
  ${csrfField}
  <button type="submit">Get a pairing code</button>
</form>`;
  }

  // Grouped the way it will be typed. The server ignores separators
  // (normalise_pairing_code), so this is cosmetic — but "7NTA9PM2" in one run is a
  // transcription error waiting to happen for someone reading it in drugstore glasses.
  const shown = code.length === 8 ? `${code.slice(0, 4)}-${code.slice(4)}` : code;
  // The same eight characters as a picture. A camera does in one press what reading a
  // code aloud does in eight, so the square and the letters sit beside each other and
  // say the same thing; the letters stay, because a phone with a cracked lens or a
  // parent on the other end of a phone call cannot use a photograph.
  const qr = pairingQrSvg(code);
  const how = qr
    ? `Point your child's phone camera at the square, or type it into the Phone Diary app,
      where it says "Pairing code from the parent".`
    : `Type it into the Phone Diary app, where it says "Pairing code from the parent".`;
  return `${failure}<div class="notice ok" role="status">
  <div class="pair">
    ${qr ? `<div class="pair-qr">${qr}</div>` : ""}
    <div class="pair-words">
      <p><strong aria-hidden="true">Pairing code: <span class="code">${escapeHtml(shown)}</span></strong><span class="sr-only">Pairing code: ${escapeHtml(spokenCode(code))}.</span></p>
      <p class="meta">${how}</p>
      <p class="meta">It works once and expires ${timeElement(expiresAt, timeUntil(expiresAt))}.</p>
      <form method="post" action="${action}" class="inline">
        ${csrfField}
        <button type="submit" class="secondary">Get a new code</button>
      </form>
      <p class="meta">Asking again replaces this one; the phone can only use the newest.</p>
    </div>
  </div>
</div>`;
}

/** "2026-11-23" → "Sun 23 Nov", for a heading a parent has to trust. */
function dayLabel(isoDate) {
  if (!isoDate) return "";
  const d = new Date(`${isoDate}T12:00:00Z`);
  if (Number.isNaN(d.getTime())) return isoDate;
  return d.toLocaleDateString("en-GB", { weekday: "short", day: "numeric", month: "short", timeZone: "UTC" });
}

/**
 * Last resort when the phone never listed an app it reported usage for: ``org.lineageos.jelly``
 * becomes "Jelly". This is a readable form of the id, not a name invented for it — the full
 * package is always printed alongside, so the parent can tell the difference.
 */
function humanPackage(pkg) {
  const tail = String(pkg ?? "").split(".").filter(Boolean).pop() ?? "";
  const tidy = tail.replace(/[_-]+/g, " ").trim();
  return tidy ? tidy.charAt(0).toUpperCase() + tidy.slice(1) : String(pkg ?? "");
}

/**
 * The sentence that answers "did that work?" after a redirect.
 *
 * Each entry carries its tone, because a redirect that reports a refusal in the same
 * green panel as a success is worse than silence: the shape is `{text, tone}` so the one
 * sentence a key stands for cannot be rendered in the wrong voice. `tone: "bad"` is an
 * error (role="alert", announced immediately); anything else is a confirmation
 * (role="status").
 */
function noticeSentence(notice) {
  /** @type {Record<string, {text: string, tone?: "ok" | "bad"}>} */
  const sentences = {
    "family-created": { text: "Your family is set up. The next step is your child's phone." },
    "family-exists": { text: "You already had a family, so here it is — nothing was duplicated." },
    joined: { text: "You joined this family. You can see what it records, and so can the child." },
    "device-removed": { text: "That phone is removed from your list. Its history stays in the diary." },
    "home-set": { text: "Home is set. Each phone now says whether it is there." },
    "home-cleared": { text: "Home is forgotten. Nothing is inferred in its place." },
    "home-no-location": { text: "No phone has reported a location yet, so there is no place to use." },
    // A home that did not save used to arrive in the same green panel as one that did.
    "home-failed": { text: "That did not save. Try again.", tone: "bad" },
    "home-expired": { text: "That form expired. Try again.", tone: "bad" },
    // The invite form posts and redirects: a stale token or a refused RPC has to come
    // back as a sentence on the overview, because the POST response is no longer a page.
    "form-expired": { text: "That form expired. Try again.", tone: "bad" },
    "invite-failed": { text: "An invite could not be created just now. Try again.", tone: "bad" },
    // A command, an answered request and a capture setting are all POSTs that redirect.
    // Each one used to land on a page that said nothing about what had just happened —
    // the answer was recorded and the parent could not tell, so she answered again.
    "command-sent": { text: "Command queued. The device applies it on its next check-in." },
    // Ending one browser is a POST that redirects back to the list it acted on, so the
    // row it removed is gone by the time the page renders and the page has to say so.
    "session-ended": { text: "That browser is signed out. It stops on its next click." },
    // The bulk action is the same shape, and its rows are gone by the time the page
    // renders, so the sentence is the only record of what just happened.
    "sessions-ended": { text: "The other browsers are signed out. They stop on their next click." },
    "sessions-none": { text: "Nothing was left to sign out. This browser is the only one signed in." },
    "time-request-approved": { text: "Time granted. The phone adds the minutes on its next check-in." },
    "time-request-denied": { text: "No time added. The phone keeps today's limit for that app." },
    "capture-saved": { text: "Capture settings saved. The phone applies them on its next check-in." },
  };
  // `Object.hasOwn`, not a plain lookup: the key arrives in a URL, and `?notice=constructor`
  // would otherwise find Object.prototype.constructor and render "undefined" in a green
  // panel — a sentence the portal never wrote, produced by a string anyone can send.
  const entry = Object.hasOwn(sentences, notice) ? sentences[notice] : undefined;
  if (!entry) return "";
  const tone = entry.tone ?? "ok";
  return `<div class="notice ${tone}" role="${tone === "bad" ? "alert" : "status"}">${escapeHtml(entry.text)}</div>`;
}

/**
 * One error sentence in the one place an error is announced.
 * @param {string} text
 */
function badNotice(text) {
  return `<div class="notice bad" role="alert">${escapeHtml(text)}</div>`;
}

/**
 * Why a form came back saying nothing was changed.
 *
 * Every mutating form is a POST with a double-submit token, and a tab left open long
 * enough outlives it. The route then redirects here rather than rendering a 400 page or
 * bouncing silently to the overview — the parent keeps the page, the sentence says what
 * happened, and the form they came for is still in front of them with a fresh token.
 *
 * The keys are looked up, never echoed: `?error=` arrives in a URL, and a URL is
 * something anyone can write.
 *
 * @param {string | undefined | null} code
 * @returns {string}
 */
export function formErrorSentence(code) {
  switch (String(code ?? "")) {
    case "session":
    case "csrf":
      return "That form expired, so nothing was changed. Try again.";
    case "confirm-name":
      return "That is not this phone's name, so nothing was changed.";
    case "confirm-reset":
      return "That is not this phone's name, so the phone was not reset.";
    case "already":
      return "That phone is already removed.";
    case "missing":
      return "That phone is not in this family any more.";
    case "failed":
      return "That phone could not be removed just now. Try again.";
    case "sync-request-expired":
      return "That sync form expired. Reload the page and try again.";
    case "sync-request-failed":
      return "The sync request could not be queued. The phone was not changed; try again.";
    // A capture toggle is its own POST, so its refusal has to be a sentence on the page
    // it came back to: the old 400 page left the parent on a dead end with no way back
    // to the control she was using.
    case "capture-failed":
      return "That capture setting was not saved. Nothing changed; try again.";
    // Signing out one browser is its own POST, and the list is the page that can answer
    // for it. "Not signed in any more" is what a reloaded tab or a second press means.
    case "session-missing":
      return "That browser is not signed in any more. The list below is what is left.";
    case "session-failed":
      return "That browser could not be signed out just now. Nothing changed; try again.";
    // The bulk action can fail as a whole, and its sentence is about the many rather than
    // the one: "that browser could not be signed out" beside a button that ends all of
    // them would be a page answering a different question.
    case "session-others-failed":
      return "The other browsers could not be signed out just now. Nothing changed; try again.";
    default:
      return "";
  }
}

/**
 * "Add the other parent." The invite RPC has always existed; without this the join half
 * of the first screen had nothing to join.
 *
 * Two states, one name. A link in hand is a panel with a heading, because what is on
 * screen is the invitation itself; before that the form sits behind a disclosure, because
 * a family with one parent should not be asked to invite someone on every visit. The
 * expiry is a `<time datetime>` in both, so a reader that can use a timestamp is given one
 * rather than a phrase.
 *
 * @param {{csrf: string, familyId: string, link?: string, expiresAt?: string, error?: string}} opts
 */
export function invitePanel({ csrf, familyId, link = "", expiresAt = "", error = "" }) {
  const failure = error ? badNotice(error) : "";
  const expires = timeElement(expiresAt, timeUntil(expiresAt));
  if (link) {
    return `<section class="panel" id="invite">
  <h2>Add the other parent</h2>
  ${failure}
  <p>Send this to the other parent. They sign in — or create an account — and the link fills
  in the form for them.</p>
  <p><code class="invite">${escapeHtml(link)}</code></p>
  <p class="meta">It works once and expires ${expires}.</p>
</section>`;
  }
  return `<details class="panel" id="invite">
  <summary>Add the other parent</summary>
  ${failure}
  <p>If another adult helps look after your child — the other parent, a grandparent —
  send them a link. They will see the same screens you do.</p>
  <form method="post" action="/f/${escapeHtml(familyId)}/invite">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <button type="submit">Create an invite link</button>
  </form>
</details>`;
}

/** "1.2 km" or "340 m": a distance a parent can picture, not a coordinate pair. */
function distanceWords(metres) {
  const m = Number(metres);
  if (!Number.isFinite(m)) return "";
  if (m < 1000) return `${Math.round(m / 10) * 10} m`;
  return `${(m / 1000).toFixed(1)} km`;
}

/**
 * "Is she home?" — the persona's first question, answerable only once a parent has said
 * where home is. The product never infers it, so before that the panel asks, and the
 * point it offers is a place the phone actually reported, named with its age.
 *
 * Withdrawing it is a `<details class="confirm">` rather than a button under the sentence:
 * this is the one control on the page that deletes the only point the family ever
 * declared, and it sat a scroll-thumb's width from the text saying home was set. The
 * confirmation says what goes and what stays, because "forget" sounds larger than it is —
 * the location samples the phone reported are untouched.
 *
 * @param {{csrf: string, familyId: string, home: any, newestFix: any, notice?: string}} opts
 */
export function homePanel({ csrf, familyId, home, newestFix, notice = "" }) {
  if (home) {
    return `<section class="panel" id="home">
  <h2>Home</h2>
  <p class="lede">A phone counts as home when it is within ${escapeHtml(String(home.radius_m))} m
  of the place you set, ${timeElement(home.set_at)}.</p>
  <details class="confirm">
  <summary>Forget where home is</summary>
  <p class="meta">This deletes the place you set, so this page stops answering whether your
  child is home. Nothing else goes with it: the places already in the diary stay, and nothing
  is guessed to take its place. You can set home again from the last place the phone
  reports.</p>
  <form method="post" action="/f/${escapeHtml(familyId)}/home/clear">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <button type="submit" class="secondary">Forget where home is</button>
  </form>
  </details>
</section>`;
  }
  if (!newestFix) {
    return `<section class="panel" id="home">
  <h2>Home</h2>
  <p>To answer "is your child home", the portal needs two things: a place you call home, and
  a location from the phone. Neither is here yet${notice ? ` — ${escapeHtml(notice)}` : ""}.</p>
  <p class="meta">Location is only recorded when it is switched on for this phone.</p>
</section>`;
  }
  return `<section class="panel" id="home">
  <h2>Home</h2>
  <p>Set home and this page will tell you whether the phone is there. This uses the last
  place the phone was seen — ${timeElement(newestFix.observed_at)}${
    newestFix.accuracy_m ? `, accurate to about ${escapeHtml(distanceWords(newestFix.accuracy_m))}` : ""
  }. If your child is not home right now, set this another time, from home.</p>
  <form method="post" action="/f/${escapeHtml(familyId)}/home">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <input type="hidden" name="source" value="last_seen">
    <label for="home-radius">How close counts as home?</label>
    <select id="home-radius" name="radius_m">
      <option value="100">Within 100 m — a house</option>
      <option value="150" selected>Within 150 m — a house and its garden</option>
      <option value="300">Within 300 m — a small block</option>
      <option value="1000">Within 1 km — a village or campus</option>
    </select>
    <button type="submit">Use the last place as home</button>
  </form>
</section>`;
}

/**
 * Decides what the last position actually supports. Pure, so the awkward cases can be
 * tested without a database or a page.
 *
 * The rule this replaces was `distance <= radius + accuracy`, which was wrong in two
 * directions: a coarsened fix (a ~1 km grid, reporting a correspondingly huge accuracy)
 * made the slack swallow the radius so *everything* read "At home", and an accuracy wider
 * than the circle was treated as evidence of being inside it rather than of not knowing.
 *
 * @param {{distance_m: number|null, accuracy_m: number|null, radius_m: number,
 *          precision?: string|null, observed_at?: string|null,
 *          sample_age_seconds?: number|null}} input
 * @returns {{kind: "unknown"|"cannot-tell"|"home"|"away", reason?: string,
 *            distance_m?: number, accuracy_m?: number}}
 */
export function homeAnswer(input) {
  const radius = Number(input?.radius_m);
  const distance = input?.distance_m === null || input?.distance_m === undefined
    ? null : Number(input.distance_m);
  const accuracy = input?.accuracy_m === null || input?.accuracy_m === undefined
    ? null : Number(input.accuracy_m);
  const precision = input?.precision ?? null;

  if (distance === null || Number.isNaN(distance) || !Number.isFinite(radius)) {
    return { kind: "unknown" };
  }
  // A coarsened position cannot place a phone inside a circle measured in metres.
  if (precision !== null && precision !== "exact") {
    return { kind: "cannot-tell", reason: "coarse", distance_m: distance, accuracy_m: accuracy };
  }
  // Inside the circle but outside the accuracy is not a finding.
  if (accuracy !== null && Number.isFinite(accuracy) && accuracy > radius) {
    return { kind: "cannot-tell", reason: "imprecise", distance_m: distance, accuracy_m: accuracy };
  }
  if (distance <= radius) {
    return { kind: "home", distance_m: distance, accuracy_m: accuracy };
  }
  return { kind: "away", distance_m: distance, accuracy_m: accuracy };
}

/** One sentence per phone, answering the question the card is for. */
function homeLine(status, home) {
  // Silence was the worst answer available. Without a home the card said nothing at all
  // about where the child is — the one question this product exists to answer — and the
  // control that fixes it sat unmentioned at the bottom of the same page.
  if (!home) {
    return `<p class="meta"><strong>No home set.</strong> <a href="#home">Choose the place that counts as home</a> and this card will answer whether your child is there.</p>`;
  }
  if (!status) return `<p class="meta">No location reported yet.</p>`;
  if (status.observed_at === null || status.observed_at === undefined) {
    return `<p class="meta">No location reported yet.</p>`;
  }
  // `<time datetime>` rather than a phrase: every "last seen" on the page is the same kind
  // of fact, and a reader that can use a timestamp should get one.
  const seen = timeElement(status.observed_at);
  const answer = homeAnswer({ ...status, radius_m: home.radius_m });

  // A position from hours ago is a fact about then. Saying so once, plainly, is the
  // difference between a diary and a claim of live tracking.
  const ageSeconds = Number(status.sample_age_seconds ?? 0);
  const stale = ageSeconds > 2 * 60 * 60
    ? `<p class="meta">That is the last position the phone got, not where it is now.</p>`
    : "";

  if (answer.kind === "unknown") return `<p class="meta">Last seen ${seen}.</p>`;
  if (answer.kind === "cannot-tell") {
    const why = answer.reason === "coarse"
      ? "location is only approximate — to about a kilometre"
      : `the phone is accurate to about ${escapeHtml(distanceWords(answer.accuracy_m))} and the circle is ${escapeHtml(String(home.radius_m))} m`;
    return `<p class="meta"><strong>Can't tell</strong> whether your child is home: ${escapeHtml(why)}. Last seen ${seen}.</p>${stale}`;
  }
  return answer.kind === "home"
    ? `<p class="meta"><strong>At home</strong> · last seen ${seen}</p>${stale}`
    : `<p class="meta"><strong>${escapeHtml(distanceWords(answer.distance_m))} from home</strong> · last seen ${seen}</p>${stale}`;
}

/** @param {string} userAgent */
export function browserLabel(userAgent) {
  const value = String(userAgent ?? "");
  const lower = value.toLowerCase();
  const ios = /iphone|ipad|ipod/.test(lower);
  const android = /android/.test(lower);
  if (!value) return "Browser not identified";

  // Embedded browsers should be named before the engine token they often carry.
  if (/instagram\s|\binstagram\//i.test(value)) return "Instagram in-app browser";
  if (/\bFBAN\//i.test(value) || /\bFBAV\//i.test(value) || /\bFB_IAB\//i.test(value)) {
    return "Facebook in-app browser";
  }
  if (/\bLine\//i.test(value)) return "LINE in-app browser";
  if (/\bTwitter(?: for (?:iPhone|Android)|Android)\b/i.test(value)) {
    return "X in-app browser";
  }
  if (/\bSnapchat\//i.test(value)) return "Snapchat in-app browser";
  if (/\bTikTok\//i.test(value)) return "TikTok in-app browser";
  if (/\bLinkedInApp\//i.test(value)) return "LinkedIn in-app browser";
  if (/\bPinterest\//i.test(value)) return "Pinterest in-app browser";
  if (/\bGSA\//i.test(value)) return "Google app browser";

  // Android WebView normally includes both Chrome and the standalone `wv` token.
  if (android && (/(?:;|\s)wv(?:;|\s|\)|$)/i.test(value) || /Version\/4\.0.*\bChrome\//i.test(value))) {
    return "Android WebView";
  }
  if (/\bElectron\//i.test(value)) return "Electron";
  if (/\bTauri\//i.test(value)) return "Tauri";

  if (/EdgiOS\//i.test(value)) return "Microsoft Edge on iPhone";
  if (/EdgA\//i.test(value)) return "Microsoft Edge on Android";
  if (/Edg\//i.test(value) || /Edge\//i.test(value)) return "Microsoft Edge";
  if (/OPiOS\//i.test(value)) return "Opera on iPhone";
  if (/OPR\//i.test(value) || /Opera (?:Mini|Mobi)\//i.test(value)) {
    return android ? "Opera on Android" : "Opera";
  }
  if (/SamsungBrowser\//i.test(value)) return "Samsung Internet";
  if (/YaBrowser\//i.test(value)) return "Yandex Browser";
  if (/UCBrowser\//i.test(value)) return "UC Browser";
  if (/HuaweiBrowser\//i.test(value)) return "Huawei Browser";
  if (/Vivaldi\//i.test(value)) return "Vivaldi";
  if (/\bBrave\//i.test(value)) return "Brave";
  if (/DuckDuckGo\//i.test(value)) return "DuckDuckGo";
  if (/Arc\//i.test(value)) return "Arc";
  if (/Whale\//i.test(value)) return "Whale";
  if (/Puffin\//i.test(value)) return "Puffin";
  if (/Kiwi\//i.test(value)) return "Kiwi Browser";
  if (/Ecosia\//i.test(value)) return "Ecosia";

  if (/FxiOS\//i.test(value)) return "Firefox on iPhone";
  if (/Firefox Focus\//i.test(value)) return ios ? "Firefox Focus on iPhone" : "Firefox Focus";
  if (/Firefox\//i.test(value)) return android ? "Firefox on Android" : "Firefox";
  if (/HeadlessChrome\//i.test(value) || /Chromium\//i.test(value)) return "Chromium";
  if (/CriOS\//i.test(value)) return "Chrome on iPhone";
  if (/Chrome\//i.test(value)) return android ? "Chrome on Android" : "Chrome";
  if (/Safari\//i.test(value)) {
    if (/iphone|ipod/i.test(value)) return "Safari on iPhone";
    if (/ipad/i.test(value)) return "Safari on iPad";
    return "Safari";
  }
  return "Other browser";
}

/**
 * "Where you are signed in" — the list §13.11 asks for, and the only place a parent can
 * end a session they no longer control (a laptop left at work, a shared tablet).
 *
 * Two things the list used to leave the reader to work out. The browser she is holding
 * was only marked with "(this browser)" inside the label, which reads as part of the
 * browser's name; it is now a badge in the row, and that row carries no sign-out form —
 * leaving from here is the sign-out form, which revokes the row and the cookie together.
 * And every time was a sentence ("2 hours ago") with nothing a machine could read, so the
 * exact moment was unavailable to a screen reader, a translation, or a copied line: each
 * one is a `<time datetime>` now.
 *
 * The two bulk actions are not the same action. *Sign out everywhere, including here* is
 * for "I do not recognise any of this" and costs the browser the parent is reading the
 * page in; *Sign out other sessions* is for the ordinary case — a laptop left at work, a
 * tablet a child borrowed — and keeps the session in hand. That second one is drawn only
 * when there is another browser to end, because a control with nothing to act on reads as
 * a broken button.
 *
 * @param {{csrf: string, sessions: any[], email?: string, unavailable?: boolean, error?: string, notice?: string, currentSessionId?: string, currentUserAgent?: string}} opts
 */
export function sessionsPage({
  csrf,
  sessions,
  email = "",
  unavailable = false,
  error = "",
  notice = "",
  currentSessionId = "",
  currentUserAgent = "",
}) {
  const rows = sessions
    .map((s) => {
      const current = s.id === currentSessionId;
      const agent = s.user_agent || (current ? currentUserAgent : "");
      const label = browserLabel(agent);
      const badge = current ? ` ${statusBadge({ tone: "active", label: "Current session", icon: "key" })}` : "";
      // The row's own start time, not the browser's: "how long has this been open" and
      // "when was it last used" are different questions, and a session list that answers
      // only the second cannot explain a machine left signed in since Tuesday.
      const signedIn = s.started_at
        ? `<br><span class="meta">Signed in ${timeElement(s.started_at)}</span>`
        : "";
      const action = current
        ? // This row is the browser making the request, so its sign-out is the portal's own
          // sign-out form — a POST from here would end the row while the cookie stayed, and
          // the next click would meet a session the server has already revoked.
          `<a href="/sign-out" aria-label="Sign out of Phone Diary in this browser">Sign out</a>`
        : `<form method="post" action="/account/sessions/${escapeHtml(String(s.id))}/end">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <button type="submit" class="secondary"
            aria-label="Sign out ${escapeHtml(spokenBrowser(label))}, last used ${escapeHtml(relativeTime(s.last_seen_at))}">Sign out</button>
  </form>`;
      return `<tr>
  <td data-label="Browser">${escapeHtml(label)}${badge}${signedIn}</td>
  <td data-label="Last used">${timeElement(s.last_seen_at)}</td>
  <td data-label="Ends if unused">${timeElement(s.idle_expires_at)}</td>
  <td data-label="Sign out">${action}</td>
</tr>`;
    })
    .join("");
  // How many browsers are signed in besides this one. The bulk action is only drawn when
  // there is something for it to end, and the count in its sentence is this same number,
  // so the button and the words beside it cannot disagree about how many it means.
  const others = sessions.filter((s) => s.id !== currentSessionId).length;
  return `<h1>Where you are signed in</h1>
${accountSubNav("sessions")}
<p class="lede">Each entry is a browser holding a working sign-in. Ending one here stops
it on its next click.</p>
${noticeSentence(notice)}
${error ? badNotice(error) : ""}
${
  unavailable
    ? `<div class="notice bad" role="alert">Could not load signed-in sessions. Reload this page to try again.</div>`
    : sessions.length
      ? `<table class="table-cards"><thead><tr><th>Browser</th><th>Last used</th><th>Ends if unused</th><th>Sign out</th></tr></thead>
<tbody>${rows}</tbody></table>`
      : `<p class="meta">No other browsers are signed in.</p>`
}
${
  others > 0
    ? `<form class="stack" method="post" action="/account/sessions/end-others">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <button type="submit">Sign out other sessions</button>
  <p class="meta">Ends ${others === 1 ? "the other browser" : `the other ${others} browsers`} and leaves this one signed in.</p>
</form>`
    : ""
}
<form method="post" action="/account/sessions/end-all">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <button type="submit" class="secondary">Sign out everywhere, including here</button>
</form>
<p class="meta">Signed in as ${escapeHtml(email)}.</p>`;
}

/**
 * How a row's browser is named in a button label.
 *
 * The visible label can say "Browser not identified" because the column beside it lists
 * browsers; a button's accessible name is read out of context, so the same words would
 * arrive as a sentence with no noun in it.
 *
 * @param {string} label
 */
function spokenBrowser(label) {
  return label === "Browser not identified" ? "the browser that did not name itself" : label;
}

/**
 * The page for a family that is gone, or no longer this account's.
 *
 * RLS makes "deleted" and "you are not a member" indistinguishable to the portal, and that
 * is deliberate: confirming that a family id exists is a membership oracle. The page
 * therefore says both possibilities and gives a way forward, instead of one line that reads
 * like a broken link.
 */
export function familyUnavailablePage({ email = "", state = "missing" } = {}) {
  const sentences = {
    missing:
      "This family is not available to your account. It may have been deleted, or your " +
      "access to it may have been removed by another parent.",
    pending_deletion:
      "This family is scheduled for deletion. Nothing new is being recorded into it, and " +
      "its data will be removed.",
    deleted: "This family was deleted. Its records are gone with it.",
  };
  return `<h1>${state === "missing" ? "That family is not available" : "This family is closing"}</h1>
<p class="lede">${escapeHtml(email)}</p>
<div class="notice warn" role="status">${escapeHtml(sentences[state] ?? sentences.missing)}</div>
<p>You can start a new family, or join one you have been invited to.</p>
<p><a class="button" href="/start">Start or join a family</a></p>
<p class="meta">If you expected to still be here, ask the parent who set it up — and check
you are signed in as the right address.</p>`;
}

/** A banner on the family's own pages while it is not active. */
export function familyStateNotice(state) {
  if (!state || state === "active") return "";
  const text =
    state === "pending_deletion"
      ? "This family is scheduled for deletion, so nothing new is being recorded. Ask the parent who set it up if that was not intended."
      : "This family has been deleted. What is left here is read-only.";
  return `<div class="notice warn" role="status">${escapeHtml(text)}</div>`;
}

/**
 * "named by the phone" — the name is the child's, not the parent's.
 *
 * A child can rename her own handset, and that stays possible (the default is a model
 * string, useless when a family has two). What the parent must not have to infer is whose
 * word "old phone" is.
 *
 * The explanation is a `<details>` rather than a `title` tooltip: a tooltip is reachable
 * by a mouse and by nothing else — no keyboard focus, no touch, no screen reader — and
 * this is the one pill on the page whose meaning is not obvious from its words. It is a
 * block element, so it renders after the heading rather than inside it.
 */
function namedByPill(device) {
  if (device?.nickname_set_by !== "child") return "";
  return ` <details class="pill-note">
  <summary><span class="pill warn">named by the phone</span></summary>
  <p class="meta">The child renamed this phone. It is the name they chose, not one you set.</p>
</details>`;
}

/**
 * How a parent gets a phone the app can actually hold on to.
 *
 * Without Device Owner, "time limits" are an accessibility service anybody can switch off,
 * and the app can only say so. Provisioning is the one operation that changes that — and it
 * costs a factory reset, so the page has to say what will be lost and what will be gained
 * before it says how.
 */
export function deviceOwnerPage({ device, family, email, isOwner }) {
  if (isOwner) {
    return `<h1>Managed phone · ${escapeHtml(device.nickname)}</h1>
${deviceNavigation(family, device, "status")}
<div class="notice ok" role="status">
  <p><strong>This phone is managed by Phone Diary.</strong></p>
  <p class="meta">If the accessibility service is switched off, the app turns it back on and
  records that it did — the child sees the entry in their own list.</p>
</div>
<p>To stop managing this phone, use the remote offboarding action below. It preserves the diary,
restores only settings Phone Diary recorded, and waits for the phone to check in before removing
Device Owner management.</p>
<p><a class="button" href="/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}#unenroll">Stop managing this phone</a></p>
<p><a href="/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}">Back to the phone</a></p>`;
  }

  const command = "adb shell dpm set-device-owner com.jeffers.phonediary/.admin.PhoneDiaryAdmin";
  return `<h1>Make limits enforceable · ${escapeHtml(device.nickname)}</h1>
${deviceNavigation(family, device, "status")}
<p class="lede">This phone has not reported that it is managed. Until it does, anyone holding it
can switch time limits off in Settings, and the app can only tell you that it happened.
Managing the phone lets the app switch them back on.</p>

<h2>What it costs, before the steps</h2>
<ul>
  <li><strong>A factory reset.</strong> Android only accepts a Device Owner on a phone with no
  accounts, so this has to happen during setup — not on a phone already in use.</li>
  <li><strong>The phone becomes managed.</strong> This app can block its own uninstall and
  re-enable the accessibility service. It cannot see anything new: the diary is unchanged.</li>
  <li><strong>Undoing it needs the same care.</strong> Removing a Device Owner is the same
  command plus <code>--remove</code>, or another factory reset.</li>
</ul>

<h2>What to do</h2>
<ol>
  <li>Move anything off the phone you want to keep — photos, messages, downloads.</li>
  <li>Set the phone up from a factory reset, and <strong>skip adding a Google account</strong>
  when it offers.</li>
  <li>Turn on Developer options (tap Build number seven times) and USB debugging.</li>
  <li>Connect it to a computer with the Android tools and run:</li>
</ol>
<pre class="command" tabindex="0"><code>${escapeHtml(command)}</code></pre>
<p class="meta">It should answer <code>Success: Device owner set to package
com.jeffers.phonediary</code>. If it answers that the phone already has accounts, start again
at the reset.</p>
<ol start="5">
  <li>Install Phone Diary and pair it with a code from the family page.</li>
</ol>

<div class="notice warn">
  <p><strong>This page cannot tell whether it worked.</strong> Once the phone checks in, its
  page says <em>managed by Phone Diary</em> — until then the only evidence is the command's own
  answer.</p>
</div>

<p><a href="/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}">Back to the phone</a></p>`;
}

/**
 * Whether this app can put the time-limit switch back on by itself — the third fact on
 * the summary card.
 *
 * The distinction a parent needs: an ordinary install can only report that limits are off, a
 * managed phone can re-enable them. Naming which one they have is the difference between a
 * warning they can act on and one they cannot.
 *
 * It reads as the value of a <dt>/<dd> pair, so it returns the sentence rather than a
 * paragraph: the fact's `<dd>` is the block. It used to sit five sections down, under the
 * pause controls, where a parent had already decided the page said nothing about it.
 *
 * @param {any} device
 * @param {any} family
 */
function guardStanding(device, family, demo = false) {
  const revoked = String(device.enrollment_state ?? "") === "revoked";
  if (revoked) {
    return `${statusBadge({ tone: "bad", label: "removed" })} This phone was removed from the family. Its synced history remains readable, but it no longer receives commands.`;
  }
  const managed = String(device.info?.device_owner ?? "") === "true";
  const href = `/f/${family.id}/devices/${device.id}/owner`;
  // On `/demo` there is no owner page to open: the family is invented, so the link would
  // be one more control that lands on sign-in. The sentence is the part a parent is
  // reading for, and it stays exactly as it is.
  const details = demo
    ? ""
    : managed
      ? ` <a href="${href}">Details</a>`
      : ` <a href="${href}">Make limits enforceable</a>`;
  return managed
    ? `${statusBadge({ tone: "active", label: "managed phone" })} Limits that are switched off are switched back on by the app, and the child sees that it happened.${details}`
    : `${statusBadge({ tone: "warn", label: "not managed" })} Anyone can switch time limits off in Settings, and the app can only report it.${details}`;
}

// Reason codes the device can report. The parent should never see a bare
// identifier: "signature_invalid" tells them nothing about what to do, and a
// hardening failure arrives as "hardening_failed: <platform detail>" — the code is
// that first segment, and the detail belongs in a log, not in front of a parent.
/** @type {Record<string, string>} */
const rejectionReason = {
  hash_mismatch: "the policy that arrived did not match its own hash — publish it again",
  signature_invalid:
    "the signature did not verify against the key this phone pinned — publish it again, and pair the phone again if the family's signing key was rotated",
  signature_not_base64: "the signature on it could not be read — publish it again",
  key_changed: "it was signed with a different key than this phone trusts — pair the phone again so it accepts the new key",
  incomplete_envelope: "it arrived without a signature to check — publish it again",
  hardening_failed: "the phone could not switch on all of the phone-management rules that came with it",
  invalid_policy: "the phone rejected the policy as invalid",
};

/**
 * The plain sentence for a device's reason code.
 *
 * `reason_code` is a small vocabulary the phone controls, but a hardening failure
 * carries the platform's own message after a colon. Only the code is translated; the
 * detail is deliberately dropped rather than shown, because an exception's text is not
 * an explanation a parent can act on.
 * @param {string | null | undefined} code
 */
function rejectionSentence(code) {
  const kind = String(code ?? "").split(":")[0].trim();
  return rejectionReason[kind] ?? "the phone rejected this policy for an unspecified reason";
}

/**
 * Three background sync windows. Long enough that one dropped sync is not an alarm, short
 * enough that a phone which vanished after school is visible before bedtime.
 */
const SILENT_AFTER_SECONDS = 3 * 15 * 60;

/** @type {Record<string, [string, string]>} */
const policyLabel = {
  // `policy_state` is what the DEVICE has applied, not what the parent published. The
  // old label said "no limits yet" beside "Revision 1 · published a minute ago", which
  // reads as "your limit vanished" during the minutes before the phone checks in.
  none: ["not applied yet", "warn"],
  active: ["policy active", "active"],
  stale: ["policy stale", "stale"],
  rejected: ["policy rejected", "bad"],
};

/**
 * Form field names and row anchors both derive from a package name. One definition, so a
 * link from the family card can always find the row it points at.
 */
const fieldKey = (pkg) => String(pkg).replace(/[^A-Za-z0-9]/g, "_");

/** The one-click grants the queue offers, in bonus minutes: a quarter hour and half an hour. */
const ASK_GRANTS = Object.freeze([15, 30]);

/**
 * One answer on an ask: a submit that names the minutes it grants.
 *
 * The visible words are the accessible name's first words — WCAG 2.5.3, so a speech-input
 * user can say what she reads — and the rest of the name lives in a `sr-only` span that
 * says which app on which phone. Six rows of `+15m` are six identical buttons to a screen
 * reader otherwise, and the row's own cells are not part of a button's name.
 *
 * `value` is what the route reads: a number of minutes, or `asked` for "the amount the
 * child asked for", which is a number only the database knows.
 *
 * @param {{value: string|number, label: string, spoken?: string, app: string, on: string}} opts
 */
function answerButton({ value, label, spoken = "", app, on }) {
  const middle = spoken ? `: ${spoken}` : "";
  return `<button type="submit" name="grant" value="${escapeHtml(String(value))}">${escapeHtml(label)}<span class="sr-only">${escapeHtml(middle)} for ${escapeHtml(app)}${escapeHtml(on)}</span></button>`;
}

/**
 * The asks a child is still waiting on, as one landmark both pages can show.
 *
 * A child's block screen tells them to ask a parent, so an unanswered ask is the one
 * thing on this portal that is a person waiting rather than a number to read. It can be
 * answered from the family overview and from Requests, and it used to be laid out in
 * both places by hand: buttons reading "Give time" and "No" that a screen reader hears
 * once per row with nothing to tell the rows apart, a duration written "15 min" that is
 * spoken as "fifteen min", and a timestamp that was a relative phrase with no machine-
 * readable value behind it.
 *
 * One renderer now, so the two pages cannot drift apart again. Each answer is its own
 * POST form carrying the CSRF token and the page it came from (validated by
 * `timeRequestReturnTarget`), so it works with scripting off and the redirect comes back
 * to the page the parent answered on with the sentence that says what happened. The
 * visible button words name the amount; the spoken name adds the app and the phone,
 * because five buttons called "Approve 15 minutes" are a list a screen-reader user
 * cannot navigate.
 *
 * The answers are one click each — the phone asks for a quarter of an hour
 * (`BLOCK_REQUEST_MINUTES`), so a quarter hour and half an hour are the two a parent
 * actually gives — and the ask's own size gets a button of its own whenever it is neither,
 * because a request for an hour has to be answerable at an hour. The rows are oldest
 * first: the child who has been waiting longest is the one to answer first.
 *
 * @param {{asks?: any[], devices: any[], appLabels?: Map<string, string>, family: any,
 *   csrf: string, returnTo: string}} opts
 */
function timeRequestTriage({ asks = [], devices, appLabels = new Map(), family, csrf, returnTo }) {
  if (asks.length === 0) return "";

  const names = new Map(devices.map((d) => [d.id, d.nickname]));
  // Oldest first, across phones: the per-device query is already ordered, but the overview
  // flattens one list per phone, so the queue's own order is the only one a parent reads
  // top-down. A row whose timestamp cannot be read goes last rather than first.
  const when = (/** @type {any} */ ask) => {
    const at = Date.parse(ask.created_at);
    return Number.isNaN(at) ? Number.POSITIVE_INFINITY : at;
  };
  const rows = [...asks]
    .sort((a, b) => when(a) - when(b))
    .map((a) => {
      const app = appLabels.get(a.package_name) || humanPackage(a.package_name);
      const phone = names.get(a.device_id) ?? "";
      // Only when the row can name the phone: "on null" is worse than saying less.
      const on = phone ? ` on ${phone}` : "";
      // Floored like every other duration here: this number is a promise about a child's
      // time, so it may be understated and never overstated.
      const minutes = Math.max(0, Math.floor(Number(a.minutes_requested) || 0));
      // `label`, not `text`: "15 minutes" is what the button says and what is spoken,
      // and it is the same string the amount column shows, so they cannot disagree.
      const spoken = accessibleDuration(minutes * 60).label;
      // The child's own words, as a chip rather than a paragraph in a cell: it is the
      // reason for the ask, so it sits beside the app and the amount it is about.
      const reason = a.note
        ? `<span class="pill reason">${escapeHtml(a.note)}</span>`
        : `<span class="meta">—</span>`;
      // The two presets are absolute bonus minutes, not steps on top of the ask: the phone
      // asks for fifteen (`BLOCK_REQUEST_MINUTES`), so "+30m" on that ask is double, and
      // "Approve 15 minutes" is the ask itself. An ask at another size keeps a button of
      // its own, because the one number a parent may want to give is the one asked for.
      const grants = ASK_GRANTS.map((preset) =>
        answerButton({
          value: preset,
          label: `+${preset}m`,
          spoken: `give ${preset} more minutes`,
          app,
          on,
        }),
      );
      if (!ASK_GRANTS.includes(minutes) && minutes >= 5 && minutes <= 120) {
        grants.push(answerButton({ value: "asked", label: `Approve ${spoken}`, app, on }));
      }
      return `<tr>
    <td data-label="Phone">${escapeHtml(phone || "This phone")}</td>
    <td data-label="App" title="${escapeHtml(a.package_name)}">${escapeHtml(app)}</td>
    <td data-label="Asked for">${escapeHtml(spoken)}</td>
    <td data-label="They said" class="meta">${reason}</td>
    <td data-label="When" class="meta">${timeElement(a.created_at)}</td>
    <td data-label="Answer">
      <form method="post" action="/f/${escapeHtml(family.id)}/time-requests/${escapeHtml(a.id)}">
        <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
        <input type="hidden" name="return_to" value="${escapeHtml(returnTo)}">
        <input type="hidden" name="minutes" value="${escapeHtml(String(minutes))}">
        ${grants.join("\n        ")}
        <button type="submit" name="decision" value="deny" class="secondary">Decline<span class="sr-only"> the request for ${escapeHtml(app)}${escapeHtml(on)}</span></button>
      </form>
    </td>
  </tr>`;
    })
    .join("");

  const heading = asks.length === 1 ? "1 ask waiting for an answer" : `${asks.length} asks waiting for an answer`;
  return `<section class="card asks" aria-labelledby="asks-waiting">
<h2 id="asks-waiting">${escapeHtml(heading)}</h2>
<p class="meta">A yes adds the minutes on top of today's limit for that app, on that phone.
The ask that has waited longest is first.</p>
<table class="table-cards">
  <thead><tr><th scope="col">Phone</th><th scope="col">App</th><th scope="col">Asked for</th><th scope="col">They said</th><th scope="col">When</th><th scope="col">Answer</th></tr></thead>
  <tbody>${rows}</tbody>
</table>
</section>`;
}

/** @param {{devices: any[], usage: Record<string, any>, family: any, email: string, csrf: string, topByDevice?: Record<string, any[]>, pairingCode?: string, pairingExpiresAt?: string, pairingError?: string, notice?: string, error?: string, familyState?: string, inviteLink?: string, inviteExpiresAt?: string, inviteError?: string, home?: any, homeStatus?: any, newestFix?: any, homeNotice?: string, guardOff?: any[], guardByDevice?: Record<string, any>, asks?: any[], appLabels?: Map<string, string>}} opts */
export function overviewPage({
  devices, usage, family, email, csrf, topByDevice = {},
  pairingCode = "", pairingExpiresAt = "", pairingError = "", notice = "", error = "",
  familyState = "active",
  inviteLink = "", inviteExpiresAt = "", inviteError = "",
  home = null, homeStatus: homes = { devices: [] }, newestFix = null, homeNotice = "",
  guardOff = [],
  guardByDevice = {},
  asks = [],
  appLabels = new Map(),
}) {
  const guardBanner = guardOff.length
    ? `<div class="notice bad" role="alert">
  <p><strong>${guardOff.length === 1 ? "Time limits are not being enforced" : "Time limits are not being enforced on " + guardOff.length + " phones"}.</strong></p>
  <p class="meta">${guardOff
    .map((d) => {
      const since = guardByDevice[d.id]?.event_type === "GUARD_DISABLED"
        ? ` It was switched off ${escapeHtml(relativeTime(guardByDevice[d.id].observed_at))}.`
        : "";
      return `${escapeHtml(d.nickname)} — the accessibility service is switched off, so nothing stops a limited app from opening.${since} <a href="/f/${family.id}/devices/${d.id}">Fix on this phone</a>`;
    })
    .join("<br>")}</p>
</div>`
    : "";

  const cards = devices
    .map((d) => {
      const [label, tone] = policyLabel[d.policy_state] ?? ["unknown", ""];
      const u = usage[d.id] ?? { seconds: 0, basis: "today" };
      const seconds = Number(u.seconds ?? 0);

      // The number always arrives with the window it came from. "20h 7m today" on a
      // phone paired a minute ago was two defensible columns and one false sentence.
      // If the reported time is longer than the phone has existed here, the figure
      // includes use from before the app was installed — that is what the platform's
      // counters return, and saying so is the only honest reading of it.
      const ageSeconds = Number.isFinite(Date.parse(u.paired_at))
        ? (Date.now() - Date.parse(u.paired_at)) / 1000
        : null;
      const includesBeforeSetUp = ageSeconds !== null && seconds > ageSeconds + 120;

      // The server caps the total at the time the window has contained and says when it
      // did (overlapping device counters can sum to more than a day). Printing "1d 0h"
      // for a phone set up 39 minutes ago is a number a parent can disprove with a
      // clock, so the sentence has to carry the cap rather than the arithmetic.
      const clampedNote = u.clamped
        ? " — the phone's own counts overlap, so this is the most the period could hold"
        : "";

      // Minutes, not "an hour ago": relativeTime rounds to the nearest coarse unit, so a
      // phone set up 1h25m ago read "set up an hour ago" beside "1h 21m" of use — true,
      // and arithmetic a parent can disprove by looking at a clock. The age and the usage
      // are compared directly, so they are stated at the same precision.
      const ageText = ageSeconds !== null && ageSeconds < 172800
        ? `${escapeHtml(duration(ageSeconds))} ago`
        : escapeHtml(relativeTime(u.paired_at));

      const usageLine = u.basis === "since_pairing"
        ? (seconds === 0
            ? `Nothing reported yet — set up ${ageText}`
            : includesBeforeSetUp
              ? `${escapeHtml(duration(seconds))} reported — set up ${ageText}, so some of that is use from before set-up`
              : `${escapeHtml(duration(seconds))} since set-up (${ageText})`) + clampedNote
        : (seconds > 0
            ? `Today: ${escapeHtml(duration(seconds))}${clampedNote}`
            : "No usage reported today");

      // Never both "never synced" and "checked in 2 minutes ago": one column, one line.
      // The question behind "how long has she been on that TikTok thing", one line up
      // from the device page instead of two.
      const tops = topByDevice[d.id] ?? [];
      // Each app is a link to its own row on the limits page. The review's remaining
      // complaint was that "how long on TikTok" and "make it stop" were two pages apart;
      // the number a parent reacts to is now the control that answers it.
      const topsLine = tops.length
        ? `<p class="meta">Most used ${u.basis === "since_pairing" ? "since set-up" : "today"}: ${tops
            .map((t) => {
              const href = `/f/${escapeHtml(family.id)}/devices/${escapeHtml(d.id)}/policy#app-${escapeHtml(fieldKey(t.package))}`;
              return `<a href="${href}" title="Set a limit for ${escapeHtml(t.label)}">${escapeHtml(t.label)} ${escapeHtml(duration(t.seconds))}</a>`;
            })
            .join(" · ")}</p>`
        : "";

      const checkIn = d.last_seen_at
        ? `Last check-in: <time datetime="${escapeHtml(d.last_seen_at)}">${escapeHtml(relativeTime(d.last_seen_at))}</time>`
        : "This phone has not checked in yet";

      // An app cannot report its own uninstall: the package is being deleted, so nothing in
      // it runs. The honest proxy is silence — a phone that has not spoken in hours is off,
      // offline, or missing the app, and the portal should say all three rather than let a
      // parent assume the diary is simply quiet.
      // The only evidence an uninstall leaves: nothing. Android runs no code in an app being
      // removed, so silence is the proxy — and "switched off", "out of signal" and "app
      // removed" are indistinguishable from here, which is why the sentence names all three
      // instead of accusing the child of anything.
      const silentSeconds = d.last_seen_at ? (Date.now() - Date.parse(d.last_seen_at)) / 1000 : null;
      const silence = silentSeconds !== null && silentSeconds >= SILENT_AFTER_SECONDS
        ? `<p class="meta">${statusBadge({ tone: "warn", label: `quiet for ${duration(silentSeconds)}`, icon: "hourglass" })}
       Nothing has arrived since. The phone may be off, out of signal, or the app may have
       been removed — the portal cannot tell these apart.</p>`
        : "";

      // The persona's first question, answered on the card rather than one page down.
      const whereLine = homeLine(
        (homes.devices ?? []).find((s) => s.device_id === d.id),
        home,
      );

      // The title and the badge that qualifies it are one row when the card has room for
      // both and two when it has not. The measurement is the card's own width, in the
      // stylesheet: a card is a third of the dashboard on a laptop and the whole page on a
      // phone, and a viewport query cannot know which one it is looking at.
      return `<article class="card">
  <div class="card-head"><h2><a href="/f/${family.id}/devices/${d.id}">${escapeHtml(d.nickname)}</a></h2>${namedByPill(d)}</div>
  <p class="meta">${d.model && d.model !== d.nickname ? `${escapeHtml(d.model)} · ` : ""}${pillBadge(label, tone)}</p>
  <p class="meta">${checkIn}</p>
  ${silence}
  ${whereLine}
  <p class="meta">${usageLine}</p>
  ${topsLine}
  ${d.policy_state === "rejected" ? `<p class="meta">${statusBadge({ tone: "bad", label: "limits not in force" })} this phone refused the last policy</p>` : ""}
</article>`;
    })
    .join("");

  // A child is waiting on the answer, so the ask comes before the family's own summary:
  // the overview is the page a parent opens first, and the ask used to live one click
  // away on Requests.
  return `
<h1>${escapeHtml(family.name)}</h1>
${guardBanner}
${familyStateNotice(familyState)}
${error ? badNotice(error) : ""}
${noticeSentence(notice)}
${timeRequestTriage({ asks, devices, appLabels, family, csrf, returnTo: `/f/${family.id}` })}
<p class="lede">${devices.length === 1 ? "1 device" : `${devices.length} devices`} · everything here is visible to the child too.</p>
${devices.length === 0
    ? `<section class="panel" id="pairing">
  <h2>Set up your child's phone</h2>
  ${pairingPanel({ csrf, familyId: family.id, code: pairingCode, expiresAt: pairingExpiresAt, error: pairingError })}
</section>`
    : `<div class="cards dashboard-grid">${cards}</div>
<details class="panel" id="pairing"${pairingCode || pairingError ? " open" : ""}>
  <summary>Add another phone</summary>
  ${pairingPanel({ csrf, familyId: family.id, code: pairingCode, expiresAt: pairingExpiresAt, error: pairingError, firstPhone: false })}
</details>`}
${homePanel({ csrf, familyId: family.id, home, newestFix, notice: homeNotice })}
${invitePanel({ csrf, familyId: family.id, link: inviteLink, expiresAt: inviteExpiresAt, error: inviteError })}`;
}

function ackNotice(ack) {
  if (!ack) return "";
  if (ack.result === "applied") {
    // Announced as a status, not an alert: the phone did what it was told, and a
    // success that interrupts the screen reader is the same noise as a failure.
    return `<p class="meta" role="status">This phone accepted revision ${escapeHtml(String(ack.revision))} ${escapeHtml(relativeTime(ack.acknowledged_at))}.</p>`;
  }
  const why = rejectionSentence(ack.reason_code);
  return `<div class="notice bad" role="alert">
    <strong>This phone refused revision ${escapeHtml(String(ack.revision))}</strong> ${escapeHtml(relativeTime(ack.acknowledged_at))}:
    ${escapeHtml(why)}. The limits below are not in force until that is fixed.
  </div>`;
}

const deviceInfoLabels = [
  ["manufacturer", "Manufacturer"],
  ["model", "Model"],
  ["brand", "Brand"],
  ["hardware", "Hardware"],
  ["release", "Android"],
  ["sdk_int", "SDK"],
  ["security_patch", "Security patch"],
  ["locale", "Locale"],
  ["timezone", "Time zone"],
  ["screen_width_px", "Screen width"],
  ["screen_height_px", "Screen height"],
  ["density_dpi", "Density"],
  ["abi", "ABI"],
  ["app_version", "App version"],
  ["device_owner_hardening_profile", "Device Owner hardening"],
  ["device_owner_affiliation_ids", "Device Owner affiliation IDs"],
  ["device_owner_expected_affiliation_id", "Expected affiliation ID"],
  ["device_owner_affiliation_verified", "Device Owner affiliation"],
  ["device_owner_restrictions", "Device Owner restrictions"],
  ["device_owner_update_outcome", "Device Owner update"],
  ["device_owner_update_checked_at", "Device Owner update checked"],
  ["device_owner_update_candidate_version", "Device Owner candidate version"],
];

/** What the phone says it is — enough to confirm it is the right phone. */
function deviceIdentitySection(device) {
  const info = device.info ?? {};
  const rows = deviceInfoLabels
    .filter(([key]) => info[key] !== undefined && info[key] !== "")
    .map(
      ([key, label]) =>
        `<tr><th>${escapeHtml(label)}</th><td>${escapeHtml(String(info[key]))}</td></tr>`,
    )
    .join("");

  if (!rows) {
    return `<h2>This phone</h2><p class="meta">It has not reported its details yet — they arrive with the next sync.</p>`;
  }
  return `<h2>This phone</h2><table><tbody>${rows}</tbody></table>`;
}

/** How long things are kept, and which apps are never read. */
function captureSection(device, family, csrf, capture, installedApps, readOnly = false) {
  const days = capture?.retention_days ?? 7;
  const blocked = capture?.blocked ?? [];
  const choices = [1, 7, 14, 30, 90]
    .map(
      (d) =>
        `<option value="${d}" ${Number(days) === d ? "selected" : ""}>${d} day${d === 1 ? "" : "s"}</option>`,
    )
    .join("");

  const blockedRows = blocked.length
    ? blocked
        .map(
          (pkg) => `<tr><td class="meta">${escapeHtml(pkg)}</td>
      <td>${readOnly
        ? `<span class="meta">blocked</span>`
        : `<form method="post" action="/f/${family.id}/devices/${device.id}/capture">
        <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
        <input type="hidden" name="action" value="unblock">
        <input type="hidden" name="package" value="${escapeHtml(pkg)}">
        <button type="submit" class="plain">Stop blocking</button>
      </form>`}</td></tr>`,
        )
        .join("")
    : `<tr><td class="meta" colspan="2">Nothing is blocked.</td></tr>`;

  const options = (installedApps ?? [])
    .filter((a) => !a.removed && !blocked.includes(a.package))
    .map(
      (a) =>
        `<option value="${escapeHtml(a.package)}">${escapeHtml(a.label || a.package)}</option>`,
    )
    .join("");

  return `<h2>How long things are kept</h2>
${readOnly ? "" : `<form method="post" action="/f/${family.id}/devices/${device.id}/capture" class="row">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="action" value="retention">
  <label>Keep
    <select name="days">${choices}</select>
  </label>
  <button type="submit">Save</button>
</form>`}
<p class="meta">Once an entry passes this window it moves out of the live set and stays readable —
search and the diary still find it. The maximum is 90 days; shorter is safer.</p>

<h2>Not recorded</h2>
<p class="meta">A blocked app is skipped before anything is read, and nothing new is recorded for it.
What was already recorded is kept — a block is about what happens next, not about rewriting
the past. The phone shows this same list to whoever uses it.</p>
<table><tbody>${blockedRows}</tbody></table>
${options && !readOnly ? `<form method="post" action="/f/${family.id}/devices/${device.id}/capture" class="row">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="action" value="block">
  <label>Block <select name="package">${options}</select></label>
  <button type="submit">Block this app</button>
</form>` : ""}`;
}

/**
 * Erasing the phone and putting it back to setup.
 *
 * Remote on purpose: doing it from the device would let whoever holds the phone
 * erase the diary, which is the opposite of the point. The confirmation is typed
 * because it is the only action here with nothing to undo.
 *
 * A disclosure rather than a heading and a bare form: it is the last thing in the
 * Danger Zone and the only one that destroys anything, and a button a scroll away from
 * "Pause the phone" is a button pressed by mistake. The confirmation is the phone's own
 * name rather than a word: two handsets in one family can be called the same thing, and
 * the name is the only string in the form that says which phone this erases.
 *
 * @param {any} device
 * @param {string} csrf
 * @param {string} familyId
 */
function resetSection(device, csrf, familyId) {
  const word = dangerConfirmationName(device.nickname, DANGER_FALLBACK_WORDS.reset);
  return `<details id="start-over" class="danger-action">
  <summary>Start over on this phone</summary>
  <p class="meta">Clears the diary and the pairing on this phone, and returns it to setup.
  The phone reports and applies this on its next check-in. Nothing on the portal is
  deleted, so the history already synced stays here — and pairing again does not undo
  what was cleared on the phone.</p>
  <form method="post" action="/f/${familyId}/devices/${device.id}/commands" class="stack">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <input type="hidden" name="kind" value="reset_device">
    <label for="reset-confirm">Type <strong>${escapeHtml(word)}</strong> to confirm</label>
    <input id="reset-confirm" name="confirm" autocomplete="off" autocapitalize="none" spellcheck="false" required>
    <button type="submit">Clear this phone and restart setup</button>
  </form>
</details>`;
}

function unenrollSection({ csrf, familyId, device }) {
  return `<details id="unenroll" class="danger-action">
  <summary>Stop managing this phone</summary>
  <p class="meta">This sends a one-use, expiring request to remove Device Owner management.
  The phone restores only settings that Phone Diary recorded. If any restore or read-back
  check fails, it stays managed so a partial rollback cannot leave the phone less safe.</p>
  <p class="meta">This does not erase the diary or other apps. The child sees the request and
  the result on the phone.</p>
  <form method="post" action="/f/${familyId}/devices/${device.id}/commands" class="stack">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <input type="hidden" name="kind" value="unenroll_device_owner">
    <label for="unenroll-confirm">Type <strong>${UNENROLL_CONFIRMATION}</strong> to confirm</label>
    <input id="unenroll-confirm" name="confirmation" autocomplete="off" autocapitalize="characters" spellcheck="false" required>
    <button type="submit">Stop managing this phone</button>
  </form>
</details>`;
}

/**
 * Removing a phone from the family.
 *
 * This stops a phone reporting without touching what is on it, which is the right answer
 * when a handset was replaced or an app was reinstalled and left a stale row behind. It
 * sits above "Start over" in the Danger Zone because it costs less: the diary on the
 * phone survives, and the only loss is the connection. It mirrors the typed-confirmation
 * pattern, because a parent with two identically named phones can click the wrong one.
 *
 * @param {{csrf: string, familyId: string, device: any}} opts
 */
function removeSection({ csrf, familyId, device }) {
  const word = dangerConfirmationName(device.nickname, DANGER_FALLBACK_WORDS.remove);
  return `<details id="remove-phone" class="danger-action">
  <summary>Remove this phone from the family</summary>
  <p class="meta">Removing stops this phone reporting and takes it out of your list. Its
  history stays in the diary. The phone is not wiped — your child's other apps are
  untouched — but the app on it will say it needs setting up again.</p>
  <form method="post" action="/f/${familyId}/devices/${device.id}/remove" class="stack">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <label for="remove-confirm">Type <strong>${escapeHtml(word)}</strong> to confirm</label>
    <input id="remove-confirm" name="confirm" autocomplete="off" autocapitalize="none" spellcheck="false" required>
    <button type="submit">Remove this phone</button>
  </form>
</details>`;
}

/**
 * The actions that end this phone's place in the family, in one labelled box.
 *
 * They were in two places and one was inside the other: "Remove this phone from the
 * family" was a disclosure nested inside "Start over on this phone", so a parent who
 * opened the erase confirmation read a second, different action's consequences in the
 * middle of it — and both sat a half-screen below "Pause for 15 minutes" with nothing
 * but a border colour between an ordinary control and an irreversible one.
 *
 * Inside the zone they are ordered by what they cost: stop managing (reversible, and
 * only offered when the phone is managed), remove (the phone keeps everything, the
 * family loses the phone), start over (the phone loses everything). Each is its own
 * `<details>` with its own confirmation, so no action is one click from the page — and
 * reset and remove ask for this phone's name, not a word that would do for any phone.
 *
 * A revoked phone gets no zone: every control in it would target a phone that no longer
 * receives commands, and the summary card already says it was removed. The demo page
 * keeps the box and its explanation, because its whole purpose is to show what a real
 * family's page holds.
 *
 * @param {{device: any, family: any, csrf: string, managed?: boolean, readOnly?: boolean}} opts
 */
function dangerZone({ device, family, csrf, managed = false, readOnly = false }) {
  if (String(device.enrollment_state ?? "") === "revoked") return "";
  const actions = [
    managed && !readOnly ? unenrollSection({ csrf, familyId: family.id, device }) : "",
    readOnly ? "" : removeSection({ csrf, familyId: family.id, device }),
    readOnly ? "" : resetSection(device, csrf, family.id),
  ].filter(Boolean);

  return `<section id="danger-zone" class="panel danger" aria-labelledby="danger-zone-heading">
  <h2 id="danger-zone-heading">Danger Zone</h2>
  <p class="meta">These change or end this phone's place in the family. Each asks you to
  confirm first, and none of them can be undone from this page.</p>
  ${readOnly
    ? `<p class="meta">In a real family this is where you would stop managing this phone,
  remove it from the family, or start over on it.</p>`
    : actions.join("\n")}
</section>`;
}

/**
 * A restore code, shown once.
 *
 * This is the only thing that lets a phone take its history back after the app is
 * reinstalled, and it is deliberately short-lived: fifteen minutes, one use. It is
 * rendered large because it gets read across a room.
 * @param {any} device
 * @param {any} code
 * @param {string} familyId
 * @param {string} csrf
 */
function restoreSection(device, code, familyId, csrf) {
  return `<h2>Restoring this phone</h2>
<p class="meta">If the app is reinstalled — including switching between a debug and a
release build — the phone can take its diary and identity back. It needs a code from
here: one use, fifteen minutes.</p>
${code
    ? `<div class="notice"><p class="restore-code">
        ${escapeHtml(code.code)}</p>
      <p class="meta">Expires ${escapeHtml(relativeTime(code.expiresAt))}. It works once.</p></div>`
    : ""}
<form method="post" action="/f/${familyId}/devices/${device.id}/restore-code">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <button type="submit">Generate a restore code</button>
</form>`;
}

/** Where it last was, and how precisely anyone is entitled to know. */
function locationSection(location, { locationRequired = false } = {}) {
  if (!location || !location.available) {
    // Two different silences, and the parent cannot tell them apart from one sentence.
    // "Off" is a decision they can change; "on, waiting for a fix" is weather.
    return locationRequired
      ? `<h2>Last location</h2><p class="meta">Location is switched on for this phone, but no position has arrived yet. A phone reports when it gets a fix — indoors, that can take a while.</p>`
      : `<h2>Last location</h2><p class="meta">Location is switched off for this phone. Turn it on in the phone's limits if you want to know where it is.</p>`;
  }

  const coords = `${location.latitude}, ${location.longitude}`;
  const parts = [
    location.precision === "exact" ? "exact" : "approximate (~1 km)",
    location.accuracy_m ? `±${location.accuracy_m} m` : null,
    location.provider,
    location.altitude_m ? `${location.altitude_m} m altitude` : null,
    location.speed_mps ? `${location.speed_mps} m/s` : null,
  ].filter(Boolean);

  // A cached fix replayed by the provider is still a real position — at the time it was
  // measured. Saying how old it is costs one sentence and stops the page implying she is
  // there now.
  const ageSeconds = Number(location.fix_age_seconds ?? 0);
  const ageNote = ageSeconds > 90
    ? `<p class="meta">Measured ${escapeHtml(duration(ageSeconds))} before it was read — this is where the phone last got a fix, not necessarily where it is now.</p>`
    : "";

  return `<h2>Last location</h2>
${location.is_mocked ? `<div class="notice warn">This position is marked as a mock location by the device, so it may not be real.</div>` : ""}
<p><strong>${escapeHtml(coords)}</strong></p>
<p class="meta">${parts.map((p) => escapeHtml(String(p))).join(" · ")}</p>
<p class="meta"><time datetime="${escapeHtml(location.observed_at ?? "")}">${escapeHtml(relativeTime(location.observed_at))}</time></p>
${ageNote}`;
}

/** @type {Readonly<Record<string, string>>} */
const collectionLabels = Object.freeze({
  usage: "App usage",
  screen: "Screen on and off",
  notifications: "Notification activity",
  notification_text: "Notification text/content",
  location: "Approximate location",
  screen_text: "Text visible on the screen",
  location_precise: "Precise location (GPS-level detail)",
});

/** @param {string} category */
function collectionLabel(category) {
  return collectionLabels[category] ?? "Other requested collection";
}

/** @param {string[]} categories */
function collectionLabelList(categories) {
  return [...new Set(categories)].map(collectionLabel).join(", ");
}

/** @type {Readonly<Record<string, string>>} */
const permissionGapExplanations = Object.freeze({
  usage: "the Usage access setting is switched off in Android settings",
  screen: "the accessibility service is switched off",
  screen_text: "the accessibility service is switched off",
  notifications: "Android notification access is not enabled for this app",
  notification_text: "Android notification access is not enabled for this app",
  location: "the location permission is switched off for this app",
  location_precise: "the location permission is switched off for this app",
});

/** @param {string[]} categories @param {any[]} capabilities */
function collectionPermissionExplanation(categories, capabilities = []) {
  const states = capabilityStates(capabilities);
  const explanations = [...new Set(categories)]
    .map((category) => permissionGapExplanation(category, states));
  return [...new Set(explanations)].join("; ");
}

/** @param {any[]} capabilities @returns {Map<string, string>} */
function capabilityStates(capabilities) {
  return new Map((capabilities ?? []).map((c) => [c.capability, c.state]));
}

/**
 * Why Android is refusing one policy category.
 *
 * The state matters as much as the category. "The permission is switched off" is the
 * right sentence for `denied` and the wrong one for `unavailable`: a phone reports
 * `unavailable` when its own Location switch is off, and the fix is in the phone's quick
 * settings, not the app's permission page. One sentence for both sent a parent to the
 * screen that already said "allowed".
 *
 * @param {string} category
 * @param {Map<string, string>} states
 */
function permissionGapExplanation(category, states) {
  const capability = requiredCapability[category];
  const switchOff =
    (capability === "location" || capability === "location_precise") &&
    states.get(capability) === "unavailable";
  if (switchOff) {
    return "Android's location switch is turned off for the whole phone, so the app cannot read a position even though it has permission";
  }
  return permissionGapExplanations[category] ?? "the required Android permission is not enabled";
}

/**
 * What to do about a permission gap, which depends on which refusal it is.
 *
 * A switch in the phone's own settings is not something a child can "allow in Android":
 * the app already holds the permission, so sending them through the permission prompt
 * fixes nothing. Both used to get the same paragraph.
 *
 * @param {string[]} categories
 * @param {any[]} capabilities
 */
function collectionPermissionRemedy(categories, capabilities) {
  const states = capabilityStates(capabilities);
  const switchOff = categories.some((category) => {
    const capability = requiredCapability[category];
    return (
      (capability === "location" || capability === "location_precise") &&
      states.get(capability) === "unavailable"
    );
  });
  if (switchOff) {
    return "Turn Location on for the phone itself, then reload here after the phone's next check-in. The app already holds the permission; the phone's Location switch is what is off.";
  }
  return "Ask the child to open Phone Diary → Collection access, choose Allow in Android, complete the Android Settings screen, and return to the app. Nothing is recorded until the permission is on; reload here after the phone's next check-in.";
}

/** @param {any} gaps @param {boolean} unavailable @param {any[]} capabilities */
function collectionSection(gaps, unavailable = false, capabilities = []) {
  if (unavailable) {
    return `<div class="notice bad" role="alert">
  <p><strong>Could not load collection status.</strong></p>
  <p>Reload this page to try again. The portal could not verify which collection categories
  the phone has agreed to or delivered.</p>
</div>`;
  }
  if (!gaps) return "";
  const required = Array.isArray(gaps.required) ? gaps.required : [];
  if (required.length === 0) return "";

  // `unsatisfied` is the union retained for compatibility. The two specific arrays are
  // what a parent needs: a missing consent decision is not the same thing as an Android
  // permission that the child has not enabled.
  const consentGaps = Array.isArray(gaps.consent_gaps)
    ? gaps.consent_gaps
    : (Array.isArray(gaps.unsatisfied) ? gaps.unsatisfied : []);
  const permissionGaps = Array.isArray(gaps.permission_gaps) ? gaps.permission_gaps : [];
  const missing = [...new Set([...consentGaps, ...permissionGaps])];
  // Consented and still silent. Reported separately because the sentence that used to
  // stand here — "Everything required is being collected" — was true of the permission
  // and false of the delivery, so an empty timeline read as a quiet evening.
  const waiting = (Array.isArray(gaps.awaiting) ? gaps.awaiting : []).filter(
    (c) => !missing.includes(c),
  );
  // The one limitation that is neither a consent gap nor a permission gap: a foreground
  // grant collects nothing while the app is closed. Saying "everything is being collected"
  // over that would be the contradiction this section exists to avoid, in a new place.
  const states = capabilityStates(capabilities);
  const backgroundLimited =
    (required.includes("location") || required.includes("location_precise")) &&
    states.get("location") === "granted" &&
    states.get("location_background") === "denied";

  return `
<h2>Collection the policy requires</h2>
<p class="meta">${collectionLabelList(required)}</p>
${consentGaps.length > 0
    ? `<div class="notice warn">Not yet available because this phone has not agreed to it in these areas:
       <strong>${collectionLabelList(consentGaps)}</strong>. The phone must show and accept a consent
       prompt before it records this. Ask the child to open <strong>Phone Diary → Collection access</strong>,
       choose <strong>Enable collection</strong>, and accept the prompt. Then return here and reload
       after the phone's next check-in.</div>`
    : ""}
${permissionGaps.length > 0
    ? `<div class="notice warn"><p><strong>This phone cannot collect everything your policy asks for.</strong></p>
       <p>An Android permission is not ready for:
       <strong>${collectionLabelList(permissionGaps)}</strong>. ${escapeHtml(collectionPermissionExplanation(permissionGaps, capabilities))}.</p>
       <p>${escapeHtml(collectionPermissionRemedy(permissionGaps, capabilities))}</p></div>`
    : ""}
${waiting.length > 0
    ? `<div class="notice warn">The phone agreed to <strong>${collectionLabelList(waiting)}</strong>,
       but nothing arrived in the last day. That is usually a permission or battery setting,
       not a quiet day — the diary below stays empty until the phone reports.</div>`
    : ""}
${missing.length === 0 && waiting.length === 0
    ? (backgroundLimited
      ? `<p class="meta">Everything the policy requires is being collected while the app is open.</p>`
      : `<p class="meta">Everything required is being collected.</p>`)
    : ""}`;
}

/**
 * @param {any[]} requests
 * @param {any} device
 * @param {any} family
 * @param {string} csrf
 * @param {boolean} readOnly
 */
function timeRequestSection(requests, device, family, csrf, readOnly = false) {
  if (!requests || requests.length === 0) return "";
  const rows = requests
    .map((r) => {
      const answer = readOnly
        ? `<span class="meta">This phone is no longer active, so this request cannot be answered.</span>`
        : `<form method="post" action="/f/${family.id}/time-requests/${r.id}" class="row">
          <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
          <input type="hidden" name="return_to" value="/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}">
          <input name="minutes" type="number" inputmode="numeric" min="5" max="120" step="5"
                 value="${escapeHtml(String(r.minutes_requested))}" aria-label="Minutes to grant">
          <button type="submit" name="decision" value="approve">Give time</button>
          <button type="submit" name="decision" value="deny" class="secondary">No</button>
        </form>`;
      return `<tr>
      <td data-label="App">${escapeHtml(r.package_name)}</td>
      <td data-label="Asked for">${escapeHtml(String(r.minutes_requested))} min</td>
      <td data-label="They said" class="meta">${escapeHtml(r.note ?? "")}</td>
      <td data-label="Answer">${answer}</td>
    </tr>`;
    })
    .join("");

  return `
<h2>Asks waiting for an answer</h2>
<p class="meta">A yes adds the minutes on top of today's limit for that app.</p>
<table class="table-cards">
  <thead><tr><th>App</th><th>Asked for</th><th>They said</th><th>Answer</th></tr></thead>
  <tbody>${rows}</tbody>
</table>`;
}

/** @param {{device: any, policy: any, revision: any, usageRows: any[], commands: any[], family: any, email: string, csrf: string, ack?: any, timeRequests?: any[], collectionGaps?: any, flash?: string, error?: string}} opts */
/**
 * A capability the policy needs and the phone does not have.
 *
 * The collection-gaps mechanism already covers "the family has not consented"; this is
 * the other half — consent given, operating system refusing — which produced exactly
 * this silence on the test device: location required, nothing ever arriving, and no
 * sentence anywhere to explain it.
 */
/** @type {Record<string, string>} */
const capabilitySentence = {
  location: "location — the location permission is switched off for this app",
  location_precise: "precise location — the location permission is switched off for this app",
  usage_access: "app use — “Usage access” is switched off in Android settings",
  notification_access: "notifications — notification access is switched off",
  notification_text: "notification text — notification access is switched off",
  accessibility: "which apps are open, and any blocking — the accessibility service is switched off",
  screen_text: "screen text — the accessibility service is switched off",
};

/** @type {Record<string, string>} */
const requiredCapability = {
  location: "location",
  location_precise: "location_precise",
  usage: "usage_access",
  notification_text: "notification_access",
  notifications: "notification_access",
  screen: "accessibility",
  screen_text: "accessibility",
};

/**
 * The one location limitation that is not a missing permission and has no policy category
 * of its own: the grant covers "while using the app" only, so every sync that runs with
 * the app closed records nothing. The phone reports it as `location_background`, which
 * exists so this can be said without marking a working permission as not granted — that
 * would have stopped the family enabling location collection at all.
 */
const LOCATION_BACKGROUND_SENTENCE =
  "location while the app is closed — Android only lets this app use location while it is open. " +
  "To collect while the phone is closed, allow “All the time” in Settings → Apps → Phone Diary → " +
  "Permissions → Location";

/**
 * Why one policy category cannot be collected, in the parent's terms.
 *
 * The state decides the sentence, not only the capability: `unavailable` is the phone's own
 * Location switch, `denied` is the permission. Printing the permission sentence for both
 * sent a parent to the app's permission page, which already said "allowed".
 *
 * @param {string} category
 * @param {Map<string, string>} denied
 */
function capabilityMissingSentence(category, denied) {
  const capability = requiredCapability[category] ?? category;
  if (denied.get(capability) === "unavailable") {
    return capability === "location_precise"
      ? "precise location — Android's location switch is turned off for the whole phone"
      : "location — Android's location switch is turned off for the whole phone";
  }
  return capabilitySentence[category] ?? capabilitySentence[capability];
}

/**
 * @param {string[]} required
 * @param {any[]} capabilities
 * @param {any} collectionGaps
 * @param {boolean} collectionGapsUnavailable
 */
function capabilityWarnings(required = [], capabilities = [], collectionGaps = null, collectionGapsUnavailable = false) {
  const denied = new Map(
    capabilities.filter((c) => c.state !== "granted").map((c) => [c.capability, c.state]),
  );
  // When the gap RPC succeeded, its permission_gaps result is the authoritative
  // parent-facing explanation for the OS state it covers. Rendering the lower-level
  // capability sentence as well would tell the parent two different things for one
  // category.
  const gapCategories = !collectionGapsUnavailable && collectionGaps
    ? new Set(Array.isArray(collectionGaps.permission_gaps) ? collectionGaps.permission_gaps : [])
    : new Set();
  const missing = [...new Set(required)]
    .filter((category) => !gapCategories.has(category))
    .filter((category) => requiredCapability[category] && denied.has(requiredCapability[category]))
    .map((category) => capabilityMissingSentence(category, denied));

  // Only when location is actually asked for and the permission itself is fine: a family
  // that collects no location is not warned about a location setting, and a phone whose
  // location is refused outright already gets the sentence above instead of two.
  const locationAsked = required.includes("location") || required.includes("location_precise");
  const lines =
    locationAsked && denied.has("location_background") && !denied.has("location")
      ? [...missing, LOCATION_BACKGROUND_SENTENCE]
      : missing;

  if (lines.length === 0) return "";
  return `<div class="notice warn" role="status">
  <p><strong>This phone cannot collect everything your policy asks for.</strong></p>
  <ul>${lines.map((s) => `<li>${escapeHtml(s)}</li>`).join("")}</ul>
  <p class="meta">Turn it on in the phone's settings, then reload this page — the phone
  reports this on its next check-in.</p>
</div>`;
}

/** @param {any} command @param {number} now */
export function unenrollCommandStatus(command, now = Date.now()) {
  const state = String(command?.state ?? "");
  const expiresAt = Date.parse(command?.expires_at ?? "");
  if ((state === "queued" || state === "delivered") && Number.isFinite(expiresAt) && expiresAt <= now) {
    return {
      label: "Request expired",
      tone: "bad",
      detail: "The phone did not check in before the one-use authorization expired. Submit a new request while the phone is online.",
      retry: true,
    };
  }
  if (state === "queued") {
    return {
      label: "Waiting for this phone to check in",
      tone: "warn",
      detail: `Management is still active. The phone must connect before this authorization expires ${timeUntil(command.expires_at)}.`,
      retry: false,
    };
  }
  if (state === "delivered") {
    return {
      label: "Request received by the phone",
      tone: "warn",
      detail: "Management is still active. The phone is restoring its recorded settings and will report whether removal was safe.",
      retry: false,
    };
  }
  if (state === "applied") {
    return {
      label: "Management removed",
      tone: "active",
      detail: "The phone reported that its recorded settings were restored before Device Owner management was removed.",
      retry: false,
    };
  }
  if (state === "rejected") {
    return {
      label: "Management kept in place",
      tone: "bad",
      detail: "The phone could not verify a safe restoration, so it stayed managed. Review the phone and submit a new request.",
      retry: true,
    };
  }
  return {
    label: "Offboarding needs review",
    tone: "warn",
    detail: "The phone has not confirmed a safe change to management. Wait for its next check-in or submit a new request.",
    retry: false,
  };
}

/**
 * The three facts a parent checks on arriving, as a description list.
 *
 * Each of these used to live somewhere else. Last check-in was one clause in a lede
 * made of the model, the policy pill and the clock; the phone's own time zone was
 * inside the collapsed "Phone details" drawer, though it decides which calendar day
 * every figure on the page is filed under; and whether a limit can actually hold was
 * five sections further down, under the pause controls.
 *
 * A `<dl>` with a `<div>` per fact is the shape for this: the label is a label, not a
 * bold paragraph (a screen reader reads "Last check-in, 2 minutes ago"), and the CSS
 * can lay the facts out as cards without faking a table.
 *
 * The time zone is only claimed when the phone reported one. `deviceTimezone()` falls
 * back to UTC so the day arithmetic has a zone to use, but printing "UTC" where the
 * phone said nothing would be the page inventing a fact.
 *
 * @param {any} device
 * @param {any} family
 */
function deviceSummaryFacts(device, family, demo = false) {
  const zone = deviceTimezone(device);
  const zoneReported = typeof device.timezone === "string" && device.timezone.trim() !== "";
  const lastSeen = device.last_seen_at
    ? `<time datetime="${escapeHtml(device.last_seen_at)}">${escapeHtml(relativeTime(device.last_seen_at))}</time><br>
   <span class="meta">${escapeHtml(absoluteTime(device.last_seen_at, zone))}</span>`
    : `Not yet — this phone has not checked in since it was paired.`;

  return `<dl class="facts">
  <div>
    <dt>Last check-in</dt>
    <dd>${lastSeen}</dd>
  </div>
  <div>
    <dt>Its own time zone</dt>
    <dd>${zoneReported
      ? `${escapeHtml(zone)}<br>
   <span class="meta">The day below is this phone's own, not the server's.</span>`
      : `Not reported yet<br>
   <span class="meta">Until the phone says, days are counted in UTC and can be a day out.</span>`}</dd>
  </div>
  <div>
    <dt>Will a limit hold?</dt>
    <dd>${guardStanding(device, family, demo)}</dd>
  </div>
</dl>`;
}

/**
 * The summary block the live refresh replaces, rendered once for both callers.
 *
 * `data-refresh-target` means the 15-second fragment swaps this element wholesale, so
 * the page and the fragment have to agree on what is in it. They did not: the page's
 * summary carried the enforcement and collection warnings and the fragment's did not,
 * so a page left open quietly lost them on the first refresh. The facts and the wrapper
 * are now one function and the caller supplies only what it owns (the usage table, or
 * the empty/unavailable sentences for it).
 *
 * @param {{device: any, family: any, refreshUrl?: string, body?: string, demo?: boolean}} opts
 */
function deviceSummarySection({ device, family, refreshUrl = "", body = "", demo = false }) {
  const [label, tone] = policyLabel[device.policy_state] ?? ["unknown", ""];
  const refresh = refreshUrl ? ` data-refresh-url="${escapeHtml(refreshUrl)}"` : "";
  return `<section id="device-live-summary" data-refresh-target="device-live-summary" aria-label="This phone at a glance"${refresh}>
<p class="lede">${escapeHtml(device.model ?? "Android device")} · ${pillBadge(label, tone)}</p>
${deviceSummaryFacts(device, family, demo)}
${body}
</section>`;
}

/** @param {{device: any, family: any, usageRows?: any[], usageDate?: string, usageIsToday?: boolean, usageStatus?: string, usage?: any, commands?: any[], installedApps?: any[], refreshUrl?: string}} options */
export function deviceLiveFragment({
  device,
  family,
  usageRows = [],
  usageDate = "",
  usageIsToday = true,
  usageStatus = usageRows.length ? "available" : "empty",
  usage = null,
  commands = [],
  installedApps = [],
  refreshUrl = "",
}) {
  const target = (id) => ` id="${id}" data-refresh-target="${id}"`;
  const appLabels = new Map((installedApps ?? []).map((/** @type {any} */ a) => [a.package_name, a.label]));
  const prettyName = (pkg) => appLabels.get(pkg) || humanPackage(pkg);
  const rows = [...(usageRows ?? [])].sort(
    (a, b) => Number(b.foreground_seconds) - Number(a.foreground_seconds),
  );
  const hasCategory = rows.some((r) => r.category);
  const total = rows.reduce((n, r) => n + Number(r.foreground_seconds), 0);
  const usageTable = rows.length
    ? `<table class="table-cards">
  <thead><tr><th>App</th>${hasCategory ? "<th>Category</th>" : ""}<th>Foreground</th><th>Reported</th></tr></thead>
  <tbody>${rows
    .map(
      (r) => `<tr><td data-label="App">${escapeHtml(prettyName(r.package_name))}<br><span class="meta">${escapeHtml(r.package_name)}</span></td>${hasCategory ? `<td data-label="Category" class="meta">${escapeHtml(r.category ?? "—")}</td>` : ""}
      <td data-label="Foreground">${escapeHtml(duration(r.foreground_seconds))}</td><td data-label="Reported" class="meta">${escapeHtml(r.completeness ?? "—")}</td></tr>`,
    )
    .join("")}</tbody>
</table>
<p class="meta">Total ${escapeHtml(duration(total))} ${usageIsToday ? "today" : `on ${escapeHtml(dayLabel(usageDate))}`}.</p>`
    : "";

  let usageState;
  if (usageStatus === "unavailable") {
    usageState = `<div class="notice bad" role="alert"><strong>Usage data is temporarily unavailable.</strong>
  Reload this page to try again. The portal is not treating this failure as zero activity.</div>`;
  } else if (usageStatus === "failed") {
    usageState = `<div class="notice bad" role="alert"><strong>Usage data could not be refreshed.</strong>
  Reload this page to try again. Existing data is not being replaced with an empty report.</div>`;
  } else if (usageStatus === "empty") {
    usageState = `<p class="meta">No usage reported for today yet.</p>`;
  } else {
    usageState = `${!usageIsToday ? `<p class="meta">This phone has not reported since ${escapeHtml(dayLabel(usageDate))}, so these are that day's numbers.</p>` : ""}${usageTable}`;
  }

  const usageHeading = usage?.basis === "since_pairing" ? "Since this phone was set up" : "Today";
  const usageAge = usage?.paired_at ? `Set up ${escapeHtml(duration(Math.max(0, (Date.now() - Date.parse(usage.paired_at)) / 1000)))} ago. ` : "";
  const usageBasis = usage?.basis === "since_pairing"
    ? `<p class="meta">${usageAge}Android keeps these totals itself, so some of them may be use from before this app was installed.</p>`
    : "";

  const commandRows = (commands ?? []).length
    ? `<table class="table-cards">
  <thead><tr><th>Command</th><th>Status</th><th>Issued</th><th>Result</th></tr></thead>
  <tbody>${commands
    .map((command) => {
      const offboarding = command.kind === "unenroll_device_owner" || command.kind === "UNENROLL_DEVICE_OWNER";
      const status = offboarding ? unenrollCommandStatus(command) : {
        label: command.state,
        tone: command.state === "applied" ? "active" : "",
        detail: command.applied_at ? `Applied ${relativeTime(command.applied_at)}.` : "The device will report back after its next check-in.",
        retry: false,
      };
      return `<tr><td data-label="Command">${escapeHtml(offboarding ? "Stop managing this phone" : command.kind)}</td>
      <td data-label="Status">${pillBadge(status.label, status.tone)}<br><span class="meta">${escapeHtml(status.detail)}</span></td>
      <td data-label="Issued" class="meta">${escapeHtml(relativeTime(command.issued_at))}</td>
      <td data-label="Result" class="meta">${offboarding && status.retry ? "Submit a new request from Stop managing this phone." : escapeHtml(command.applied_at ? `Applied ${relativeTime(command.applied_at)}` : "—")}</td></tr>`;
    })
    .join("")}</tbody>
</table>`
    : `<p class="meta">No commands issued yet.</p>`;

  return `${deviceSummarySection({
    device,
    family,
    refreshUrl,
    body: `<h2>${usageHeading}</h2>
  ${usageBasis}
  ${usageState}`,
  })}
<section${target("device-live-commands")}>
  <h2>Recent commands</h2>
  ${commandRows}
</section>`;
}

/** @param {any} opts */
export function devicePage({
  device,
  policy,
  revision,
  usageRows,
  usageDate = "",
  usageIsToday = true,
  commands,
  family,
  email,
  csrf,
  ack = null,
  timeRequests = [],
  collectionGaps = null,
  collectionGapsUnavailable = false,
  location = null,
  restoreCode = null,
  capture = null,
  installedApps = [],
  capabilities = [],
  required = [],
  usage = null,
  flash = "",
  notice = "",
  error = "",
  readOnly = false,
  demo = false,
  liveRefreshUrl = "",
}) {
  // A revoked row remains readable for diary continuity, but it must render as a
  // historical record rather than a live phone with controls that can still target it.
  const revoked = String(device.enrollment_state ?? "") === "revoked";
  const viewReadOnly = readOnly || revoked;

  // What the parent asked to collect, so a silence can say which kind of silence it is.
  const locationRequired = required.includes("location") || required.includes("location_precise");

  // Limits are enforced by the accessibility service, and that dependency had no
  // sentence of its own: the collection warning only mentions a11y when a *capture*
  // category needs it, so a family that set app limits and no collection saw "policy
  // active", set a one-minute budget, and watched the browser open normally. The
  // device said accessibility=denied the whole time; nothing read it in this context.
  const limitedApps = (policyBody(revision)?.rules?.apps ?? []).filter(
    (a) => Number(a?.daily_budget_seconds) > 0,
  ).length;
  const enforcementWarning =
    limitedApps > 0 &&
    capabilities.some((/** @type {any} */ c) => c.capability === "accessibility" && c.state !== "granted")
      ? `<div class="notice bad" role="alert">
  <p><strong>These limits are not being enforced.</strong></p>
  <p>The accessibility service is switched off on this phone, so nothing stops a limited
  app from opening. Turn it on in Settings → Accessibility → Phone Diary time limits.
  ${limitedApps === 1 ? "One app is" : `${limitedApps} apps are`} waiting on it.</p>
  <p class="meta">If this keeps happening, <a href="/f/${family.id}/devices/${device.id}/managed">make
  this phone fully managed</a> so the app can switch the service back on itself. It needs a
  factory reset, so read that page before deciding.</p>
</div>`
      : "";
  const managed = !revoked && String(device.info?.device_owner ?? "") === "true";
  const managementLinkLabel = managed ? "Management details" : "Make this phone managed";
  const total = usageRows.reduce((n, r) => n + Number(r.foreground_seconds), 0);

  // The same basis the family card uses. Without it the page said "Today" over
  // numbers seeded from a phone paired minutes ago — the exact complaint the card fixed.
  const usagePairedAt = usage?.paired_at ? new Date(usage.paired_at).getTime() : null;
  const usageAgeSeconds = usagePairedAt === null ? null
    : Math.max(0, Math.floor((Date.now() - usagePairedAt) / 1000));
  const usageAge = usageAgeSeconds === null ? ""
    : `Set up ${escapeHtml(duration(usageAgeSeconds))} ago. `;

  // The phone reports a label for every app it lists; the usage rows carry only package
  // ids. A parent reading "com.jeffers.notimindlite" learns nothing, and the child's own
  // screen already says "Browser", so the portal was the only place printing ids.
  // A column of em dashes is noise, but dropping the column would lose the data on the
  // day a phone starts reporting categories. Show it when there is something to show.
  const hasCategory = usageRows.some((r) => r.category);
  const appLabels = new Map((installedApps ?? []).map((/** @type {any} */ a) => [a.package_name, a.label]));
  const prettyName = (pkg) => appLabels.get(pkg) || humanPackage(pkg);

  const usageTable = usageRows.length
    ? `<table class="table-cards">
  <thead><tr><th>App</th>${hasCategory ? "<th>Category</th>" : ""}<th>Foreground</th><th>Reported</th></tr></thead>
  <tbody>${usageRows
    .sort((a, b) => Number(b.foreground_seconds) - Number(a.foreground_seconds))
    .map(
      (/** @type {any} */ r) => `<tr><td data-label="App">${escapeHtml(prettyName(r.package_name))}<br><span class="meta">${escapeHtml(r.package_name)}</span></td>${hasCategory ? `<td data-label="Category" class="meta">${escapeHtml(r.category ?? "—")}</td>` : ""}
      <td data-label="Foreground">${escapeHtml(duration(r.foreground_seconds))}</td><td data-label="Reported" class="meta">${escapeHtml(r.completeness)}</td></tr>`,
    )
    .join("")}</tbody>
</table>
<p class="meta">Total ${escapeHtml(duration(total))} ${usageIsToday ? "today" : `on ${escapeHtml(dayLabel(usageDate))}`}.</p>`
    : `<p class="meta">No usage reported for today yet.</p>`;

  // A table of yesterday's numbers under a "Today" heading is the same lie the family
  // card used to tell, one level down. Name the day whenever it is not today.
  const usageDayNotice = !usageIsToday && usageRows.length
    ? `<p class="meta">This phone has not reported since ${escapeHtml(dayLabel(usageDate))}, so these are that day's numbers.</p>`
    : "";

  const commandRows = commands.length
    ? `<table class="table-cards">
  <thead><tr><th>Command</th><th>Status</th><th>Issued</th><th>Result</th></tr></thead>
  <tbody>${commands
    .map((/** @type {any} */ command) => {
      const offboarding = command.kind === "unenroll_device_owner" || command.kind === "UNENROLL_DEVICE_OWNER";
      const status = offboarding ? unenrollCommandStatus(command) : {
        label: command.state,
        tone: command.state === "applied" ? "active" : "",
        detail: command.applied_at ? `Applied ${relativeTime(command.applied_at)}.` : "The device will report back after its next check-in.",
        retry: false,
      };
      return `<tr><td data-label="Command">${escapeHtml(offboarding ? "Stop managing this phone" : command.kind)}</td>
      <td data-label="Status">${pillBadge(status.label, status.tone)}<br><span class="meta">${escapeHtml(status.detail)}</span></td>
      <td data-label="Issued" class="meta">${escapeHtml(relativeTime(command.issued_at))}</td>
      <td data-label="Result" class="meta">${offboarding && status.retry ? "Submit a new request from Stop managing this phone." : escapeHtml(command.applied_at ? `Applied ${relativeTime(command.applied_at)}` : "—")}</td></tr>`;
    })
    .join("")}</tbody>
</table>`
    : `<p class="meta">No commands issued yet.</p>`;

  // Ordered the way a parent asks: what happened, what is limited, then the knobs.
  // The hardware table used to be first — SDK, ABI, density — before anything they
  // came for, and "Start over" sat among ordinary controls.
  //
  // The notices sit outside `#device-live-summary` on purpose. That element is replaced
  // wholesale every fifteen seconds by `/live`, and the fragment cannot rebuild a
  // capability warning or a collection gap without re-running the RPCs that produced
  // them: inside the section they vanished on the first refresh. What the fragment does
  // own — the facts and the usage table — is rendered by deviceSummarySection() for both
  // callers, so the two cannot drift apart again.
  return `
<h1>${escapeHtml(device.nickname)}</h1>${namedByPill(device)}
${demo ? demoNavigation() : deviceNavigation(family, device, "status")}
${liveRefreshUrl
      // The sentence is about a refresh that this renderer starts; the demo is a static
      // page with no `/live` endpoint behind it, so on `/demo` it was a claim about
      // something that does not exist.
      ? `<p id="device-refresh-status" data-refresh-status class="meta" role="status" aria-live="polite">Live data refresh is active while this page is visible.</p>`
      : ""}
${flash ? `<div class="notice">${escapeHtml(flash)}</div>` : ""}
${noticeSentence(notice)}
${error ? `<div class="notice bad" role="alert">${escapeHtml(error)}</div>` : ""}
${ackNotice(ack)}
${enforcementWarning}
${capabilityWarnings(required, capabilities, collectionGaps, collectionGapsUnavailable)}
${collectionSection(collectionGaps, collectionGapsUnavailable, capabilities)}
${deviceSummarySection({
    device,
    family,
    demo,
    refreshUrl: liveRefreshUrl,
    body: `<h2>${usage?.basis === "since_pairing" ? "Since this phone was set up" : "Today"}</h2>
${usage?.basis === "since_pairing"
      ? `<p class="meta">${usageAge}Android keeps these totals itself, so some of them may be use from before this app was installed.</p>`
      : ""}
${usageDayNotice}
${usageTable}`,
  })}

${readOnly ? "" : `<section class="panel" aria-labelledby="manual-sync-heading">
  <h2 id="manual-sync-heading">Check in now</h2>
  <p>Ask this phone to sync as soon as it can. The request contains no diary data; the phone fetches its data through its normal authenticated connection.</p>
  <form method="post" action="/f/${family.id}/devices/${device.id}/sync">
    <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
    <button type="submit">Request a sync now</button>
  </form>
  <p class="meta">This is a request, not proof that the phone received or applied it. Periodic and foreground sync remain active.</p>
</section>`}

<h2 id="limits">Limits</h2>
<p class="meta">Revision ${policy?.current_revision ?? 0}${revision ? ` · published ${escapeHtml(relativeTime(revision.published_at))} · signed with ${escapeHtml(revision.signing_key_id)}` : ""}</p>
${demo
      // Every one of these is a real route in a real family, and every one of them is
      // behind the session guard: on `/demo` they were four links to a sign-in page, which
      // reads as "the demo is broken" rather than "the demo is a demo".
      ? `<p class="meta">In a real family this is where you would change the limits, read the
diary, or make this phone managed. The last seven days are below.</p>`
      : `<p><a href="/f/${family.id}/devices/${device.id}/policy">Change the limits</a> ·
<a href="/f/${family.id}/devices/${device.id}/diary">Diary</a> ·
<a href="/f/${family.id}/devices/${device.id}/owner">${managementLinkLabel}</a> ·
<a href="/f/${family.id}/devices/${device.id}/stats">Last 7 days</a></p>`}

<h2>Pause and bonus time</h2>
${viewReadOnly
      ? `<p class="meta">In a real family this is where you would pause the phone, resume it, or grant bonus time.</p>`
      : `<form class="row" method="post" action="/f/${family.id}/devices/${device.id}/commands">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="kind" value="pause">
  <fieldset class="chips" id="pause_minutes">
    <legend class="sr-only">Pause for</legend>
    <div class="chips-row">
      ${PAUSE_PRESETS.map(
        (preset) =>
          `<label class="chip"><input type="radio" name="pause_minutes" value="${preset.value}"${preset.value === "60" ? " checked" : ""}><span>${escapeHtml(preset.short)}</span><span class="sr-only"> — ${escapeHtml(preset.label)}</span></label>`,
      ).join("\n      ")}
    </div>
  </fieldset>
  <button type="submit">Pause the phone</button>
</form>
<form class="row" method="post" action="/f/${family.id}/devices/${device.id}/commands">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="kind" value="resume">
  <button type="submit" class="secondary">Resume now</button>
</form>
<form class="row" method="post" action="/f/${family.id}/devices/${device.id}/commands">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="kind" value="bonus_time">
  <label for="minutes">Bonus minutes</label>
  <input id="minutes" name="minutes" type="number" inputmode="numeric" min="5" max="240" step="5" value="15">
  <button type="submit" class="secondary">Grant bonus time</button>
</form>
${managed
        ? `<form class="row" method="post" action="/f/${family.id}/devices/${device.id}/commands">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="kind" value="check_update">
  <button type="submit" class="secondary">Check for app update</button>
</form>`
        : ""}`}
<p class="meta">The device applies this on its next check-in. It is never assumed applied: the phone reports back.
A pause ends when the phone's own clock reaches the end of the time you chose, and a lost
network cannot leave it paused past that.</p>
${managed ? `<p class="meta">The update check uses the signed F-Droid repository; the phone verifies the index, APK hash, size, and signer before installation.</p>` : ""}

${locationSection(location, { locationRequired })}
${timeRequestSection(timeRequests, device, family, csrf, viewReadOnly)}

<details class="panel">
  <summary>Phone details</summary>
  ${deviceIdentitySection(device)}
  ${captureSection(device, family, csrf, capture, installedApps, viewReadOnly)}
</details>

<details class="panel">
  <summary>Moving to a new phone</summary>
  ${viewReadOnly ? `<p class="meta">In a real family this is where a restore code would appear.</p>` : restoreSection(device, restoreCode, family.id, csrf)}
</details>
${dangerZone({ device, family, csrf, managed, readOnly: viewReadOnly })}

<section id="device-live-commands" data-refresh-target="device-live-commands">
<h2>Recent commands</h2>
${commandRows}
</section>`;
}

// ---------------------------------------------------------------------------
// Policy, in two halves
//
// A parent sets a limit. An engineer tunes collection. Those were one page, so a time
// limit sat four scrolls from `usage_reseed_seconds`, and the app list — the thing the
// parent came for — was preceded by the phone's SDK and ABI. The halves are now
// separate pages over the same document.
// ---------------------------------------------------------------------------

/** The policy document, with the shape the editor expects. */
function policyBody(revision) {
  return revision?.body ?? {
    rules: { apps: [], exceptions: [{ kind: "emergency_calling" }] },
    bedtime: { start: "21:00", end: "07:00" },
  };
}

/**
 * Each app's daily budget, in seconds, from the policy the phone is being asked to apply.
 *
 * Only a positive budget is a limit. `0` closes an app for the day rather than allowing it,
 * and a rule with no `daily_budget_seconds` is "Unlimited" — neither is a number a chart can
 * compare foreground time against, and treating either as one would draw a limit the policy
 * does not have.
 *
 * @param {any} revision
 * @returns {Map<string, number>}
 */
function appBudgets(revision) {
  /** @type {Map<string, number>} */
  const budgets = new Map();
  const apps = policyBody(revision)?.rules?.apps;
  if (!Array.isArray(apps)) return budgets;
  for (const app of apps) {
    const pkg = String(app?.package ?? "");
    const seconds = Math.round(Number(app?.daily_budget_seconds));
    if (pkg && Number.isFinite(seconds) && seconds > 0) budgets.set(pkg, seconds);
  }
  return budgets;
}

/** What is in force versus what was published — the gap is invisible without words. */
function inForceSentence(policy, revision, ack) {
  const current = Number(policy?.current_revision ?? revision?.revision ?? 0);
  if (current === 0) return `<p class="meta">No limits have been set for this phone yet.</p>`;
  if (ack && Number(ack.revision) >= current && ack.result === "applied") {
    // The human sentence leads; the revision stays in the line because a parent may be
    // asked "which one?" by support, and because the device page's own test reads it.
    return `<p class="meta" role="status">${statusBadge({ tone: "ok", label: "in force" })} The phone confirmed these limits ${escapeHtml(relativeTime(ack.acknowledged_at))}. (Revision ${current}.)</p>`;
  }
  if (ack && Number(ack.revision) >= current && ack.result === "rejected") {
    const why = rejectionSentence(ack.reason_code);
    return `<p class="meta" role="status">${statusBadge({ tone: "bad", label: "rejected" })} The phone refused these limits ${escapeHtml(relativeTime(ack.acknowledged_at))}: ${escapeHtml(why)}. They are not in force.</p>`;
  }
  const sent = revision?.published_at ? ` (published ${escapeHtml(relativeTime(revision.published_at))})` : "";
  return `<p class="meta" role="status">${statusBadge({ tone: "warn", label: "not on the phone yet" })} Published here first as revision ${current}${sent}. The phone confirms it when it next connects — usually within 15 minutes.</p>`;
}

/**
 * One field as the form posted it, or `null` when the form did not carry it.
 *
 * `draft` is the body of a refused publish (`c.get("formBody")`). Rendering from it is
 * what keeps a parent's typed number on the page after the server refused it: the policy
 * document does not contain a value that failed its range, so reading only the document
 * would show the old number beside the sentence complaining about the new one.
 *
 * @param {{get?: (name: string) => unknown} | null | undefined} draft
 * @param {string} name
 * @returns {string | null}
 */
function draftValue(draft, name) {
  if (!draft || typeof draft.get !== "function") return null;
  const value = draft.get(name);
  return value === null || value === undefined ? null : String(value);
}

/**
 * Every value the form posted under `name`.
 *
 * @param {{getAll?: (name: string) => unknown[]} | null | undefined} draft
 * @param {string} name
 * @returns {string[]}
 */
function draftValues(draft, name) {
  if (!draft || typeof draft.getAll !== "function") return [];
  return (draft.getAll(name) ?? []).map((value) => String(value));
}

/**
 * The problem a field has, if any.
 *
 * @param {ReadonlyArray<any>} problems
 * @param {string} field
 * @returns {{field: string, message: string} | null}
 */
function fieldProblem(problems, field) {
  if (!Array.isArray(problems)) return null;
  return problems.find((problem) => problem && typeof problem === "object" && problem.field === field) ?? null;
}

/** @param {{field: string, message: string} | null} problem @param {string} field */
function fieldErrorHtml(problem, field) {
  return problem
    ? `<span class="field-error" id="${field}-error">${escapeHtml(problem.message)}</span>`
    : "";
}

/**
 * `aria-invalid` and every id that describes a field, in one attribute.
 *
 * A field can be described by the sentence that refused it *and* by the hint that says
 * what it wants, and `aria-describedby` is a single attribute: writing it twice keeps
 * only the last one, so the refused number would lose its hint, or the hint would swallow
 * the refusal. One helper writes both, in the order a reader should hear them.
 *
 * @param {{field: string, message: string} | null} problem
 * @param {string} field
 * @param {ReadonlyArray<string>} [hints] ids of the hint sentences beside the field
 */
function fieldAria(problem, field, hints = []) {
  const ids = [...(problem ? [`${field}-error`] : []), ...hints].filter(Boolean);
  return `${problem ? ` aria-invalid="true"` : ""}${ids.length ? ` aria-describedby="${ids.join(" ")}"` : ""}`;
}

/**
 * The sentence a field points at with `aria-describedby`.
 *
 * @param {string} id
 * @param {string} text
 */
function hintHtml(id, text) {
  return `<span class="meta field-hint" id="${id}">${escapeHtml(text)}</span>`;
}

/** How the advanced page words each interval: the unit is part of the question. */
/** @type {Readonly<Record<string, string>>} */
const CAPTURE_FIELD_LABELS = Object.freeze({
  capture_screen_text: "Screen text every (seconds)",
  capture_app_open: "App opens every (seconds)",
  capture_usage_reseed: "Re-read usage every (seconds)",
  capture_sync: "Sync every (minutes)",
});

/**
 * The intervals the advanced page edits.
 *
 * The bounds and the unit come from `policy-errors.js`, which is the same table the route
 * range-checks against, so the hint a screen reader reads, the `min`/`max` the browser
 * enforces and the sentence a refusal shows are one opinion rather than three.
 *
 * @param {any} body
 * @param {{draft?: any, problems?: ReadonlyArray<any>}} [opts]
 */
function captureFieldsHtml(body, { draft = null, problems = [] } = {}) {
  const capture = policyEditorDefaults(body).capture;
  return CAPTURE_INTERVAL_FIELDS.map((item) => {
    const name = item.field;
    const problem = fieldProblem(problems, name);
    const shown = draftValue(draft, name) ?? String(capture[item.key] ?? "");
    const hint = `${name}-hint`;
    return `<label class="block" for="${name}">
        <span class="meta">${escapeHtml(CAPTURE_FIELD_LABELS[name] ?? item.label)}</span>
        <input id="${name}" name="${name}" type="number" inputmode="numeric" min="${item.min}" max="${item.max}" step="1" value="${escapeHtml(shown)}"${fieldAria(problem, name, [hint])}>
        ${fieldErrorHtml(problem, name)}
        ${hintHtml(hint, `Between ${item.min} and ${item.max} ${item.unit}.`)}
      </label>`;
  }).join("");
}

/**
 * The seven collection switches, and the phone's own view of them.
 *
 * The switch answers "does this policy ask her phone to collect this"; the card beside
 * it answers the question a parent actually has, which is "so what will it collect".
 * Both are drawn from `COLLECTION_CATEGORIES`, and the stylesheet decides which mirror
 * lines are visible from the state of the inputs — so the preview cannot disagree with
 * the switches, because it is not a second copy of anything.
 *
 * @param {any} body
 */
function collectionBoxesHtml(body) {
  const required = new Set(Array.isArray(body?.rules?.collection?.required) ? body.rules.collection.required : []);
  const switches = COLLECTION_CATEGORIES.map(
    ([category, token, label]) => `<label class="switch">
          <input type="checkbox" name="require_category" value="${token}" ${required.has(category) ? "checked" : ""}>
          <span class="switch-track" aria-hidden="true"></span>
          <span>${escapeHtml(label)}</span>
        </label>`,
  ).join("");
  // `data-mirror` is the token the stylesheet asks about: one attribute, so the seven
  // rules in the components layer and these seven lines cannot name different things.
  const mirrorLines = COLLECTION_CATEGORIES.map(
    ([, token, , collecting]) => `<li data-mirror="${token}">${escapeHtml(collecting)}</li>`,
  ).join("");
  return `<div class="collection-editor">
      <div class="stack">${switches}</div>
      <aside class="mirror" aria-labelledby="mirror-heading">
        <h3 id="mirror-heading">On the phone</h3>
        <ul>${mirrorLines}<li class="mirror-none">Nothing yet. The phone collects only what has been consented to on the phone itself.</li></ul>
      </aside>
    </div>`;
}

/**
 * @param {any} body
 * @param {{draft?: any, problems?: ReadonlyArray<any>}} [opts]
 */
function locationFieldsHtml(body, { draft = null, problems = [] } = {}) {
  const capture = body?.rules?.capture ?? {};
  const minutes = Math.round(Number(capture.location_seconds ?? 900) / 60);
  // A posted form carries every checkbox it showed and none it did not, so an empty
  // list is a real answer ("collect from no provider") and must not fall back to the
  // document's list — that would silently re-tick a box she had just cleared.
  const postedProviders = draftValues(draft, "location_provider");
  const chosen = new Set(
    draft
      ? postedProviders
      : Array.isArray(capture.location_providers) ? capture.location_providers : ["gps", "network"],
  );
  const boxes = [
    ["gps", "GPS — accurate, costs battery"],
    ["network", "Network — coarse, cheap"],
    ["passive", "Passive — only when something else asks"],
    ["fused", "Fused — only on devices with Play services"],
  ]
    .map(
      ([value, label]) => `<label class="check">
        <input type="checkbox" name="location_provider" value="${value}" aria-describedby="location-provider-hint" ${chosen.has(value) ? "checked" : ""}>
        <span>${escapeHtml(label)}</span>
      </label>`,
    )
    .join("");
  const problem = fieldProblem(problems, LOCATION_INTERVAL_FIELD.field);
  const shown = draftValue(draft, LOCATION_INTERVAL_FIELD.field) ?? String(minutes);
  return `<label class="block" for="${LOCATION_INTERVAL_FIELD.field}">
    <span class="meta">Every how many minutes (${LOCATION_INTERVAL_FIELD.min}–${LOCATION_INTERVAL_FIELD.max})</span>
    <input id="${LOCATION_INTERVAL_FIELD.field}" name="${LOCATION_INTERVAL_FIELD.field}" type="number" inputmode="numeric" min="${LOCATION_INTERVAL_FIELD.min}" max="${LOCATION_INTERVAL_FIELD.max}" step="1" value="${escapeHtml(shown)}"${fieldAria(problem, LOCATION_INTERVAL_FIELD.field, ["capture_location_minutes-hint"])}>
    ${fieldErrorHtml(problem, LOCATION_INTERVAL_FIELD.field)}
    ${hintHtml("capture_location_minutes-hint", "How often the phone reads its location. A shorter interval shows more and costs more battery.")}
  </label>
  <p class="meta field-hint" id="location-provider-hint">Tick every source the phone may use. The phone still needs the child's location permission.</p>
  <div class="stack">${boxes}</div>`;
}

/**
 * The page a parent actually uses: which apps, how many minutes, and publish.
 *
 * `draftBody` and `draft` are a refused publish: the document as the form built it, and
 * the body it posted. Both are optional — a GET renders from the revision alone — but
 * without them a refused app limit re-renders as the *old* limit, with a sentence about
 * the new one somewhere above it.
 *
 * @param {{device: any, policy: any, revision: any, family: any, email: string, csrf: string, installedApps?: any[], usageOnlyApps?: any[], ack?: any, error?: string, retryHref?: string, flash?: string, notice?: string, q?: string, draftBody?: any, draft?: any, problems?: ReadonlyArray<any>}} opts
 */
export function policyPage({
  device,
  policy,
  revision,
  family,
  email,
  csrf,
  installedApps = [],
  usageOnlyApps = [],
  error = "",
  flash = "",
  notice = "",
  ack = null,
  q = "",
  retryHref = "",
  draftBody = null,
  draft = null,
  problems = [],
}) {
  const body = draftBody ?? policyBody(revision);
  const apps = Array.isArray(body?.rules?.apps) ? body.rules.apps : [];
  const exceptions = Array.isArray(body?.rules?.exceptions) && body.rules.exceptions.length
    ? body.rules.exceptions
    : [{ kind: "emergency_calling" }];

  const budgets = new Map(
    apps.map((a) => [a.package, Math.round(Number(a.daily_budget_seconds ?? 0) / 60)]),
  );
  const key = fieldKey;
  // Apps the phone recorded time in but never listed. Without them the page has no row
  // (and no anchor) for the app a parent came to limit, which is what a deep link from
  // the family card exposed.
  const listed = new Set(installedApps.map((a) => a?.package));
  const usageOnly = usageOnlyApps
    .filter((pkg) => pkg && !listed.has(pkg))
    .map((pkg) => ({ package: pkg, label: prettifyPackage(pkg), usedOnly: true }));
  const present = [...installedApps.filter((a) => !a.removed), ...usageOnly];

  // Search without JavaScript: the CSP forbids inline script, and a 40-app list needs
  // a filter more than it needs an instant one.
  const needle = String(q ?? "").trim().toLowerCase();
  const matches = (a) =>
    needle.length === 0 ||
    String(a.label ?? "").toLowerCase().includes(needle) ||
    String(a.package ?? "").toLowerCase().includes(needle);
  const found = present.filter(matches);
  const ordinary = found.filter((a) => !a.is_system);
  const system = found.filter((a) => a.is_system);

  // Limits for apps the phone has not reported (installed later, or removed) are kept
  // rather than dropped: they cannot be ticked, so silently discarding them would look
  // like the limit stopped existing.
  const known = new Set(present.map((a) => a.package));
  const offPhone = apps.filter((a) => a.package && !known.has(a.package));

  // What the phone is limited to, before the list. A parent opening this page to check
  // "did my limit save?" should not have to add up rows to find out, and the answer is
  // also the one thing the page could not previously say at all. Read from the draft
  // document when a publish was refused, so the count is of the numbers on screen.
  // "Nothing set" is left to `inForceSentence`, which already says it in the page's own
  // words; a second sentence saying it would be noise.
  /** @type {any[]} */
  const limited = apps.filter((a) => a?.package && Number.isFinite(Number(a.daily_budget_seconds)));
  const limitedMinutes = limited.reduce((total, a) => total + Math.round(Number(a.daily_budget_seconds) / 60), 0);
  const limitsCount = limited.length === 0
    ? ""
    : `<p class="meta" id="limits-count" role="status">${limited.length === 1 ? "1 app limit" : `${limited.length} app limits`} set: ${limitedMinutes === 1 ? "1 minute" : `${limitedMinutes} minutes`} a day${limited.length === 1 ? "" : " in total"}.</p>`;

  const row = (a) => {
    const k = key(a.package);
    const posted = draftValue(draft, `minutes_${k}`);
    const stored = budgets.get(a.package) ?? null;
    // A draft is the form as it was posted, so its preset word is what she chose and its
    // Exact box is what she typed. Without one, the document's stored minutes are the
    // state — and an app with no rule is Unlimited rather than a default hour, because a
    // page that showed "1h" for an app with no limit would be arguing with the policy.
    const chosen = draft
      ? posted === null
        ? "unlimited"
        : [APP_BUDGET_EXACT, ...APP_BUDGET_PRESETS.map((preset) => preset.value)].includes(posted)
          ? posted
          : appBudgetPreset(Number(posted))
      : appBudgetPreset(stored);
    const exactShown = draft
      ? draftValue(draft, `minutes_exact_${k}`) ?? (chosen === APP_BUDGET_EXACT && posted !== APP_BUDGET_EXACT ? posted ?? "" : "")
      : chosen === APP_BUDGET_EXACT ? String(stored ?? "") : "";
    // A posted form says which boxes were ticked by which boxes it carried; with no
    // draft, the document's own budget list is the answer.
    const ticked = draft ? Boolean(draft.get(`pick_${k}`)) : budgets.has(a.package);
    const problem = fieldProblem(problems, `minutes_${k}`);
    const name = a.label || a.package;
    const chips = APP_BUDGET_PRESETS.map(
      (preset) => `<label class="chip"><input type="radio" name="minutes_${k}" value="${preset.value}"${chosen === preset.value ? " checked" : ""}><span>${escapeHtml(preset.label)}</span></label>`,
    ).join("");
    return `<tr id="app-${escapeHtml(k)}">
      <td data-label="Include"><label class="check"><input type="checkbox" name="pick_${k}" ${ticked ? "checked" : ""}>
        <span>${escapeHtml(name)}</span></label></td>
      <td data-label="App" class="meta">${escapeHtml(a.package)}${a.usedOnly ? `<br><span class="pill warn" title="The phone reports which apps are installed; this one appears only in its usage totals, which happens when the phone cannot see it as installed. It can still be limited.">used, not listed</span>` : ""}</td>
      <td data-label="Minutes per day"><fieldset class="chips" aria-label="Minutes a day for ${escapeHtml(name)}"${fieldAria(problem, `minutes_${k}`, ["daily-limits-hint"])}>
        <div class="chips-row">${chips}<label class="chip"><input type="radio" name="minutes_${k}" value="${APP_BUDGET_EXACT}"${chosen === APP_BUDGET_EXACT ? " checked" : ""}><span>Exact</span></label>
          <label class="chip-exact"><span class="sr-only">Exact minutes a day for ${escapeHtml(name)}</span>
            <input name="minutes_exact_${k}" type="number" inputmode="numeric" min="0" max="1440" step="5" value="${escapeHtml(exactShown)}" aria-describedby="daily-limits-hint"></label>
        </div>
      </fieldset>${fieldErrorHtml(problem, `minutes_${k}`)}</td>
    </tr>`;
  };

  /** @param {string} rows */
  const table = (rows) => `<table class="table-cards">
    <thead><tr><th>Include</th><th>App</th><th>Minutes per day</th></tr></thead>
    <tbody>${rows}</tbody>
  </table>`;

  // The search form and the tables are separate: a GET form may not be nested inside
  // the POST form below. Only the tables move into it.
  const appSearch = present.length
    ? `<form method="get" action="/f/${family.id}/devices/${device.id}/policy" class="row">
  <label for="q">Find an app</label>
  <input id="q" name="q" value="${escapeHtml(q)}" placeholder="name or package" autocomplete="off">
  <button type="submit">Search</button>
  ${needle ? `<a href="/f/${family.id}/devices/${device.id}/policy">Clear</a>` : ""}
</form>
${needle && found.length === 0 ? `<div class="notice warn">Nothing on this phone matches “${escapeHtml(q)}”.</div>` : ""}
${offPhone.length ? `<div class="notice warn">Already limited, but this phone has not reported them: ${offPhone
        .map((a) => `<strong>${escapeHtml(a.package)}</strong>`)
        .join(", ")}. Those limits are kept.</div>` : ""}`
    : `<h2>Apps on this phone</h2>
  <p class="meta">This phone has not reported its app list yet. It arrives with the next
  sync, and the list below fills in by itself.</p>`;

  // These rows must be inside the publish form. They were rendered beside it, so their
  // checkboxes had `form === null`: ticking an app and pressing "Publish these limits"
  // submitted no limits at all, and the server answered "Nothing changed" no matter how
  // many times a parent tried. An e2e that posts the fields directly cannot see this.
  const appTables = present.length
    ? `${ordinary.length ? table(ordinary.map(row).join("")) : ""}
${system.length ? `<details><summary class="meta">System apps (${system.length})</summary>${table(system.map(row).join(""))}</details>` : ""}`
    : "";

  return `
<h1>Limits · ${escapeHtml(device.nickname)}</h1>
${deviceNavigation(family, device, "limits")}
${inForceSentence(policy, revision, ack)}
${limitsCount}
${flash ? `<div class="notice ok" role="status">${escapeHtml(flash)}</div>` : ""}
${noticeSentence(notice)}
${error ? `<div class="notice bad" role="alert">${escapeHtml(error)}${retryHref ? ` <a href="${escapeHtml(retryHref)}">Return to the policy editor and try again</a>` : ""}</div>` : ""}
<p class="lede">Tick an app and give it minutes a day. 0 closes it for the day.</p>

${appSearch}

<form method="post" action="/f/${family.id}/devices/${device.id}/policy" class="stack">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="mode" value="editor">
  <input type="hidden" name="section" value="limits">
  <input type="hidden" name="exceptions" value="${escapeHtml(JSON.stringify(exceptions))}">
  <fieldset class="stack">
    <legend>Daily limits</legend>
    <p class="meta field-hint" id="daily-limits-hint">Minutes a day for each app, counted across the whole day. Emergency calls are always allowed.</p>
    ${appTables}
  </fieldset>
  <div class="row policy-actions">
    <button type="submit">Publish these limits</button>
    <a href="/f/${family.id}/devices/${device.id}/policy/advanced">Advanced settings</a>
    <a href="/f/${family.id}/devices/${device.id}">Cancel</a>
  </div>
</form>

<p class="meta">Saving here first; the phone gets these limits the next time it connects.
Emergency calls are always allowed, whatever you set.</p>`;
}

/**
 * What a pair of clock times adds up to, in words.
 *
 * "21:00 to 07:00" looks backwards, and that is exactly the pair a parent second-guesses
 * before saving it. The sentence says whether the window crosses midnight and how long it
 * lasts, so the form answers the question instead of leaving the reader to work it out.
 * A window that is blank, half-typed or degenerate gets no sentence: there is no length
 * to report, and the field's own problem says why.
 *
 * @param {{start: string, end: string}} window
 * @param {string} label
 * @param {string} id
 */
function dayWindowSentence(window, label, id) {
  const minutes = dailyWindowMinutes(window);
  if (minutes === null) return "";
  const crossing = dailyWindowCrossesMidnight(window);
  const span = accessibleDuration(minutes * 60).label;
  return `<p class="meta" id="${id}">${escapeHtml(label)} runs from ${escapeHtml(window.start)} to ${escapeHtml(window.end)}${crossing ? ", crossing midnight" : ""} — ${escapeHtml(span)}.</p>`;
}

/**
 * The day as twenty-four cells, with the window painted across them.
 *
 * A bedtime of 21:00 to 07:00 is the one setting on this page whose shape a reader has
 * to work out from two numbers that look backwards, and the sentence below it says the
 * length in words. This is the same fact seen at once: a run of night across a day.
 *
 * The hours are written here rather than computed in the stylesheet, because the server
 * already knows both clock times — and the whole figure is hidden from assistive
 * technology, because it says nothing the sentence beside it has not already said.
 *
 * @param {{start?: string, end?: string}} window
 */
function bedtimeBar(window) {
  const minutes = dailyWindowMinutes(window);
  const start = clockMinutes(window?.start);
  if (minutes === null || start === null) return "";
  const cells = Array.from({ length: 24 }, (_, hour) => {
    const inside = (hour * 60 - start + DAY_MINUTES) % DAY_MINUTES < minutes;
    return inside ? `<span class="night"></span>` : `<span></span>`;
  }).join("");
  return `<div class="bedtime-figure" aria-hidden="true">
      <div class="bedtime-bar">${cells}</div>
      <p class="bedtime-axis"><span>00:00</span><span>06:00</span><span>12:00</span><span>18:00</span><span>24:00</span></p>
    </div>`;
}

/**
 * The managed-device block.
 *
 * `draft` and `problems` are a refused publish: the posted body, so a half-typed bedtime
 * keeps the time she chose even though the managed block drops an incomplete window, and
 * the sentences to put beside the field they came from. Both are optional — a GET renders
 * from the document alone.
 *
 * @param {any} body @param {any} device @param {any} family
 * @param {{draft?: any, problems?: ReadonlyArray<any>}} [opts]
 */
function deviceOwnerFieldsHtml(body, device, family, { draft = null, problems = [] } = {}) {
  const managed = managedDevicePolicyDefaults(body);
  const checked = (value) => value ? "checked" : "";
  const text = (values) => escapeHtml(values.join("\\n"));
  const owner = String(device?.info?.device_owner ?? "") === "true";
  // A refused publish can carry a window the managed block would not keep, so the inputs
  // read the posted body first and the document second.
  const focusStart = draftValue(draft, "device_owner_focus_start") ?? managed.focus_start;
  const focusEnd = draftValue(draft, "device_owner_focus_end") ?? managed.focus_end;
  const bedtimeStart = draftValue(draft, "device_owner_bedtime_start") ?? managed.bedtime_start;
  const bedtimeEnd = draftValue(draft, "device_owner_bedtime_end") ?? managed.bedtime_end;
  const bedtimeStartProblem = fieldProblem(problems, "device_owner_bedtime_start");
  const bedtimeEndProblem = fieldProblem(problems, "device_owner_bedtime_end");
  return `<fieldset class="stack">
    <legend>Managed device controls</legend>
    <p class="meta">These settings apply only when this phone is a fully managed Device Owner.
    A regular installation remains unchanged. The child-facing status screen names every active
    restriction, suspended or hidden package, DNS host, VPN lockdown state, and FRP account count.</p>
    ${owner
      ? `<div class="notice ok" role="status">This phone reports itself as fully managed.</div>`
      : `<div class="notice warn" role="status">This phone is not fully managed yet. Saving these settings records them safely,
         but Android will not apply Device Owner controls until the lifecycle gate and provisioning steps are complete.</div>`}
    <label class="check">
      <input type="checkbox" name="managed_device_owner" value="on" ${checked(managed.enabled)}>
      <span>Use managed-device controls for this phone</span>
    </label>
    <p class="meta">${owner
      ? `Unchecking this changes the policy controls only; it does not remove Android Device Owner management. To stop managing this phone, use <a href="/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}#unenroll">Stop managing this phone</a>. The diary stays intact.`
      : "Leave this unchecked to remove the managed-device block without changing limits or collection."}</p>

    <label class="block" for="device_owner_hardening_profile"><span class="meta">Hardening profile</span>
      <select id="device_owner_hardening_profile" name="device_owner_hardening_profile">
        <option value="dev" ${managed.hardening_profile === "dev" ? "selected" : ""}>Development — no restrictive defaults</option>
        <option value="standard" ${managed.hardening_profile === "standard" ? "selected" : ""}>Standard — protect the guard and updater</option>
        <option value="strict" ${managed.hardening_profile === "strict" ? "selected" : ""}>Strict — add the selected OS controls below</option>
      </select>
    </label>
    <label class="check"><input type="checkbox" name="device_owner_auto_update" value="on" ${checked(managed.auto_update)}><span>Allow signed F-Droid self-updates</span></label>
    <label class="block" for="device_owner_update_repository_url"><span class="meta">Trusted update repository (fixed)</span>
      <input id="device_owner_update_repository_url" name="device_owner_update_repository_url" type="url" value="${escapeHtml(managed.update_repository_url || "https://fdroid.freyajeffers.rocks/repo/")}" readonly>
    </label>
    <label class="block" for="device_owner_curated_update_packages"><span class="meta">Additional signed app packages to keep curated, one per line</span>
      <textarea id="device_owner_curated_update_packages" name="device_owner_curated_update_packages" rows="2" placeholder="com.jeffers.pantrycraft">${text(managed.curated_update_packages)}</textarea>
    </label>
    <label class="check"><input type="checkbox" name="device_owner_lock_debugging" value="on" ${checked(managed.lock_debugging)}><span>Block debugging features</span></label>
    <label class="check"><input type="checkbox" name="device_owner_lock_factory_reset" value="on" ${checked(managed.lock_factory_reset)}><span>Block factory reset from the child-facing settings</span></label>
    <label class="check"><input type="checkbox" name="device_owner_lock_tethering" value="on" ${checked(managed.lock_tethering)}><span>Block changes to tethering settings</span></label>
    <label class="block" for="device_owner_enforcement_mode"><span class="meta">App enforcement mode</span>
      <select id="device_owner_enforcement_mode" name="device_owner_enforcement_mode">
        <option value="overlay" ${managed.enforcement_mode === "overlay" ? "selected" : ""}>Visible Phone Diary block screen</option>
        <option value="suspend" ${managed.enforcement_mode === "suspend" ? "selected" : ""}>Android package suspension</option>
        <option value="hybrid" ${managed.enforcement_mode === "hybrid" ? "selected" : ""}>Hybrid native suspension with visible fallback</option>
      </select>
    </label>

    <h3>System apps and Focus Mode</h3>
    <label class="check"><input type="checkbox" name="device_owner_restore_system_apps" value="on" ${checked(managed.restore_system_apps)}><span>Restore system apps during managed-policy application and offboarding</span></label>
    <label class="block" for="device_owner_allowed_system_apps"><span class="meta">Allowed system-app packages to enable, one per line</span>
      <textarea id="device_owner_allowed_system_apps" name="device_owner_allowed_system_apps" rows="3" placeholder="com.android.camera">${text(managed.allowed_system_apps)}</textarea>
    </label>
    <label class="block" for="device_owner_hidden_system_apps"><span class="meta">Packages to hide or suspend, one per line</span>
      <textarea id="device_owner_hidden_system_apps" name="device_owner_hidden_system_apps" rows="3" placeholder="com.example.package">${text(managed.hidden_system_apps)}</textarea>
    </label>
    <label class="check"><input type="checkbox" name="device_owner_focus_enabled" value="on" ${checked(managed.focus_enabled)}><span>Enable Focus Mode lock task</span></label>
    <label class="block" for="device_owner_focus_packages"><span class="meta">Focus Mode allowlist packages, one per line (dialer remains available)</span>
      <textarea id="device_owner_focus_packages" name="device_owner_focus_packages" rows="3" placeholder="com.example.study">${text(managed.focus_packages)}</textarea>
    </label>
    <p class="meta field-hint" id="focus-window-hint">Both times use the phone's own clock. A Focus window may cross midnight.</p>
    <div class="row">
      <label class="block" for="device_owner_focus_start"><span class="meta">Focus starts (local time)</span>
        <input id="device_owner_focus_start" name="device_owner_focus_start" type="time" value="${escapeHtml(focusStart)}"${fieldAria(null, "device_owner_focus_start", ["focus-window-hint"])}>
      </label>
      <label class="block" for="device_owner_focus_end"><span class="meta">Focus ends (local time)</span>
        <input id="device_owner_focus_end" name="device_owner_focus_end" type="time" value="${escapeHtml(focusEnd)}"${fieldAria(null, "device_owner_focus_end", ["focus-window-hint"])}>
      </label>
    </div>
    <fieldset class="stack">
      <legend>Bedtime</legend>
      <p class="meta field-hint" id="bedtime-hint">Both times use the phone's own clock. A bedtime may cross midnight — 21:00 to 07:00 is one night, not a mistake. Leave both blank for no bedtime.</p>
      <div class="row">
        <label class="block" for="device_owner_bedtime_start"><span class="meta">Bedtime starts (local time)</span>
          <input id="device_owner_bedtime_start" name="device_owner_bedtime_start" type="time" value="${escapeHtml(bedtimeStart)}"${fieldAria(bedtimeStartProblem, "device_owner_bedtime_start", ["bedtime-hint"])}>
          ${fieldErrorHtml(bedtimeStartProblem, "device_owner_bedtime_start")}
        </label>
        <label class="block" for="device_owner_bedtime_end"><span class="meta">Bedtime ends (local time)</span>
          <input id="device_owner_bedtime_end" name="device_owner_bedtime_end" type="time" value="${escapeHtml(bedtimeEnd)}"${fieldAria(bedtimeEndProblem, "device_owner_bedtime_end", ["bedtime-hint"])}>
          ${fieldErrorHtml(bedtimeEndProblem, "device_owner_bedtime_end")}
        </label>
      </div>
      ${bedtimeBar({ start: bedtimeStart, end: bedtimeEnd })}
      ${dayWindowSentence({ start: bedtimeStart, end: bedtimeEnd }, "Bedtime", "bedtime-window")}
    </fieldset>

    <h3>Network and recovery</h3>
    <label class="block" for="device_owner_private_dns_host"><span class="meta">Private DNS hostname only (blank returns to automatic)</span>
      <input id="device_owner_private_dns_host" name="device_owner_private_dns_host" type="text" inputmode="url" value="${escapeHtml(managed.private_dns_host)}" placeholder="dns.example.test" autocomplete="off">
    </label>
    <label class="block" for="device_owner_vpn_package"><span class="meta">Always-on VPN package (blank clears it)</span>
      <input id="device_owner_vpn_package" name="device_owner_vpn_package" type="text" value="${escapeHtml(managed.vpn_package)}" placeholder="com.example.vpn" autocomplete="off">
    </label>
    <label class="check"><input type="checkbox" name="device_owner_vpn_lockdown" value="on" ${checked(managed.vpn_lockdown)}><span>VPN lockdown — block network traffic outside the VPN</span></label>
    <label class="block" for="device_owner_vpn_allowlist"><span class="meta">VPN lockdown allowlist packages, one per line</span>
      <textarea id="device_owner_vpn_allowlist" name="device_owner_vpn_allowlist" rows="3" placeholder="com.jeffers.phonediary">${text(managed.vpn_allowlist)}</textarea>
    </label>
    <label class="block" for="device_owner_frp_accounts"><span class="meta">Factory-reset protection parent accounts, one per line</span>
      <textarea id="device_owner_frp_accounts" name="device_owner_frp_accounts" rows="2" placeholder="parent@example.test">${text(managed.frp_account_ids)}</textarea>
    </label>
    <p class="meta">Android validates package names, DNS hostnames, account addresses, signer continuity,
    and Device Owner status before applying these settings. Offboarding restores controls before ownership is removed.</p>
  </fieldset>`;
}

/**
 * Everything that tunes collection rather than limits. A parent should not arrive here
 * by accident; an engineer should not have to scroll past limits to reach it.
 *
 * `draftBody`/`draft`/`problems` are a refused publish from this page: the document the
 * form built (so the device-owner block shows what she chose), the posted body (so the
 * one number that was refused keeps the text she typed), and the sentences to put
 * beside their fields. On a GET all three are absent and the revision is the source.
 *
 * @param {{device: any, policy: any, revision: any, family: any, email: string, csrf: string, ack?: any, flash?: string, notice?: string, error?: string, retryHref?: string, draftBody?: any, draft?: any, problems?: ReadonlyArray<any>}} opts
 */
export function advancedPolicyPage({
  device, policy, revision, family, email, csrf, ack = null, flash = "", notice = "", error = "",
  retryHref = "", draftBody = null, draft = null, problems = [],
}) {
  const body = draftBody ?? policyBody(revision);
  const exceptions = Array.isArray(body?.rules?.exceptions) && body.rules.exceptions.length
    ? body.rules.exceptions
    : [{ kind: "emergency_calling" }];

  return `
<h1>Advanced collection · ${escapeHtml(device.nickname)}</h1>
${deviceNavigation(family, device, "advanced")}
${inForceSentence(policy, revision, ack)}
${flash ? `<div class="notice ok" role="status">${escapeHtml(flash)}</div>` : ""}
${noticeSentence(notice)}
${error ? `<div class="notice bad" role="alert">${escapeHtml(error)}${retryHref ? ` <a href="${escapeHtml(retryHref)}">Return to the policy editor and try again</a>` : ""}</div>` : ""}
<p class="lede">How the phone collects, and what it must collect. Limits live on their own
page and are not changed here.</p>

<form method="post" action="/f/${family.id}/devices/${device.id}/policy" class="stack">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="mode" value="editor">
  <input type="hidden" name="section" value="advanced">
  <input type="hidden" name="exceptions" value="${escapeHtml(JSON.stringify(exceptions))}">

  <fieldset class="stack">
    <legend>How often the phone reports</legend>
    <p class="meta">Finer is more detail and more data. Bounded so a setting cannot flood the
    phone or silently stop collection.</p>
    <div class="stack">${captureFieldsHtml(body, { draft, problems })}</div>
  </fieldset>

  <fieldset class="stack">
    <legend>What this policy requires collected</legend>
    <p class="meta">A consent choice on the phone is always required. This policy can ask for a
    category, but it never overrides the child's consent; the phone reports a gap when consent
    or an Android permission is missing.</p>
    <div class="stack">${collectionBoxesHtml(body)}</div>
  </fieldset>

  <fieldset class="stack">
    <legend>Location</legend>
    <p class="meta">Approximate location is a broad area. Precise location is GPS-level detail.
    Both require the child's consent and the matching Android permission.</p>
    ${locationFieldsHtml(body, { draft, problems })}
  </fieldset>

  ${deviceOwnerFieldsHtml(body, device, family, { draft, problems })}

  <details>
    <summary class="meta">Edit the policy document directly</summary>
    <p class="meta" id="raw-body-hint">If this is filled in, it replaces everything above.</p>
    <label class="block"><span class="meta">Policy document</span>
      <textarea name="raw_body" spellcheck="false" aria-describedby="raw-body-hint" placeholder="Leave blank to use the fields above">${escapeHtml(draftValue(draft, "raw_body") ?? "")}</textarea>
    </label>
    <p class="meta">Current document:</p>
    <pre class="meta pre">${escapeHtml(JSON.stringify(body, null, 2))}</pre>
  </details>

  <div class="row policy-actions">
    <button type="submit">Publish</button>
    <a href="/f/${family.id}/devices/${device.id}/policy">Back to limits</a>
  </div>
</form>`;
}

/** @param {{family: any, commands: any[], devices: any[], email: string, csrf: string, asks?: any[], appLabels?: Map<string, string>, error?: string, notice?: string}} opts */
export function requestsPage({ family, commands, devices, email, csrf, asks = [], appLabels = new Map(), error = "", notice = "" }) {
  const name = new Map(devices.map((d) => [d.id, d.nickname]));
  const rows = commands.length
    ? `<table class="table-cards">
  <thead><tr><th scope="col">Device</th><th scope="col">Command</th><th scope="col">State</th><th scope="col">Issued</th></tr></thead>
  <tbody>${commands
    .map(
      (c) => `<tr><td data-label="Device">${escapeHtml(name.get(c.device_id) ?? c.device_id)}</td><td data-label="Command">${escapeHtml(c.kind)}</td>
      <td data-label="State"><span class="pill">${escapeHtml(c.state)}</span></td><td data-label="Issued" class="meta">${timeElement(c.issued_at)}</td></tr>`,
    )
    .join("")}</tbody></table>`
    : emptyState({
        illustration: "no_requests",
        html: `<p class="meta">Nothing waiting.</p>`,
      });

  // The child's "ask for 15 more minutes" landed under Pause and bonus time on one
  // device page, so this page — the one called Requests, and the one the child's own
  // screen points at — answered "Nothing waiting" while a child was waiting. An ask is
  // a request; it belongs here, above the commands, in the same landmark the overview
  // uses so the two pages cannot drift.
  const askSection = timeRequestTriage({
    asks,
    devices,
    appLabels,
    family,
    csrf,
    returnTo: `/f/${family.id}/requests`,
  });

  return `
<h1>Requests</h1>
${noticeSentence(notice)}
${error ? badNotice(error) : ""}
${askSection}
<h2>Commands</h2>
<p class="lede">Commands the family has sent that the device has not yet acknowledged.</p>
${rows}`;
}

/** The windows the reports page is laid out for, in columns. */
const REPORT_WINDOWS = [7, 14, 30, 90];

/**
 * The reporting window switcher.
 *
 * Anchors with a query parameter, not a form or a script: the window is a URL a
 * parent can bookmark or send, it works with scripting off, and it leaves the
 * page's own state (there is none besides this) alone. `aria-current` is what
 * says which column count is on screen, because the visual difference between
 * four muted links is not something a screen reader can see.
 *
 * @param {string} familyId
 * @param {number} active
 */
function windowTabs(familyId, active) {
  const tabs = REPORT_WINDOWS.map((days) => {
    const current = days === active ? ' aria-current="page"' : "";
    return `<a href="/f/${escapeHtml(familyId)}/reports?days=${days}"${current}>${days} days</a>`;
  }).join("");
  return `<nav class="subnav" aria-label="Reporting window">${tabs}</nav>`;
}

/** @param {{family: any, devices: any[], totals: Map<string, Record<string, number>>, dates: string[], days?: number, email: string, csrf: string}} opts */
export function reportsPage({ family, devices, totals, dates, days = 7, email, csrf }) {
  // Validated again here rather than trusted: this function is called from a
  // route, from tests, and from a demo page, and a window it was not designed
  // for would render a table with no selected tab at all.
  const active = REPORT_WINDOWS.includes(Number(days)) ? Number(days) : 7;

  const rows = devices
    .map((d) => {
      const per = totals.get(d.id) ?? {};
      // Each date is its own column, so each date is its own label on a phone: the
      // card reads "2026-12-01 · 2h 10m" rather than a row of numbers under a heading
      // the reader has scrolled past.
      const cells = dates
        .map((date) => `<td data-label="${escapeHtml(date)}">${per[date] ? escapeHtml(duration(per[date])) : "—"}</td>`)
        .join("");
      return `<tr><td data-label="Device">${escapeHtml(d.nickname)}</td>${cells}</tr>`;
    })
    .join("");

  return `
<h1>Usage reports</h1>
<p class="lede">Foreground time per device, as reported by the phone. Missing days mean no report, not zero use.</p>
${windowTabs(family.id, active)}
${
    devices.length === 0
      ? emptyState({
          illustration: "no_devices",
          html: `<div class="notice" role="status"><strong>No phones are connected yet.</strong> Go to <a href="/f/${family.id}">Home</a> to pair a phone and start receiving reports.</div>`,
        })
      : ""
  }
<table class="table-cards">
  <thead><tr><th scope="col">Device</th>${dates.map((d) => `<th scope="col">${escapeHtml(d.slice(5))}</th>`).join("")}</tr></thead>
  <tbody>${rows || `<tr><td colspan="${dates.length + 1}" class="meta">No devices yet.</td></tr>`}</tbody>
</table>`;
}

/** Fictional data for /demo. Never read from the database, never written to it. */
export const DEMO = {
  device: {
    id: "demo-device",
    nickname: "Sam's phone",
    model: "Pixel 7a",
    // The state the demo policy is in, and when the phone last spoke. Without the first the
    // pill read "unknown" — a problem the demo does not have — and without the second the
    // summary said the phone had never checked in while showing a week of its usage.
    policy_state: "active",
    last_seen_at: new Date(Date.now() - 6 * 60 * 1000).toISOString(),
    timezone: "America/Los_Angeles",
    info: {
      manufacturer: "Google", model: "Pixel 7a", release: "14", sdk_int: "34",
      locale: "en-US", timezone: "America/Los_Angeles", app_version: "0.1.0",
    },
  },
  family: { id: "demo-family", name: "Demo household" },
  days: [
    { local_date: "2026-11-16", events: 41, app_opens: 18, notifications: 21, locations: 2, screen_texts: 0 },
    { local_date: "2026-11-17", events: 57, app_opens: 25, notifications: 30, locations: 2, screen_texts: 0 },
    { local_date: "2026-11-18", events: 33, app_opens: 14, notifications: 17, locations: 2, screen_texts: 0 },
    { local_date: "2026-11-19", events: 62, app_opens: 28, notifications: 32, locations: 2, screen_texts: 0 },
    { local_date: "2026-11-20", events: 48, app_opens: 22, notifications: 24, locations: 2, screen_texts: 0 },
  ],
  // The screen-time chart's own series. It is separate from `days` on purpose: the stats
  // RPC counts events and has no per-day foreground figure, so a demo row that carried
  // both would teach the next reader that `daily[]` has a `seconds` field it has not got.
  screenTime: [
    { date: "2026-11-16", seconds: 5040, reported: true },
    { date: "2026-11-17", seconds: 7320, reported: true },
    { date: "2026-11-18", seconds: 3960, reported: true },
    { date: "2026-11-19", seconds: 8160, reported: true },
    { date: "2026-11-20", seconds: 6120, reported: true },
  ],
  mix: { notifications: 124, app_opens: 107, app_changes: 3, locations: 10, screen_texts: 0 },
  top_apps: [
    { package: "com.example.chat", label: "Chat", seconds: 7200 },
    { package: "com.example.video", label: "Video", seconds: 5400 },
    { package: "com.example.school", label: "School portal", seconds: 1800 },
  ],
  health: {
    last_event_at: new Date(Date.now() - 6 * 60 * 1000).toISOString(),
    last_sync_at: new Date(Date.now() - 6 * 60 * 1000).toISOString(),
    screen_texts: 0, blocked_apps: 1, unembedded: 0,
  },
  activity: [
    { event_type: "NOTIFICATION_POSTED", label: "Chat", title: "Mum", observed_at: new Date(Date.now() - 40 * 60 * 1000).toISOString() },
    { event_type: "APP_FOREGROUND_STARTED", label: "School portal", observed_at: new Date(Date.now() - 55 * 60 * 1000).toISOString() },
    { event_type: "APP_INSTALLED", label: "Video", observed_at: new Date(Date.now() - 3 * 60 * 60 * 1000).toISOString() },
    { event_type: "NOTIFICATION_POSTED", label: "Chat", title: "Mum", observed_at: new Date(Date.now() - 5 * 60 * 60 * 1000).toISOString() },
  ],
};

/**
 * One phone's figures, in the order a parent asks the questions: is it working, how much
 * was it used, what was it doing, and what kind of thing was recorded.
 *
 * Two sources, because they answer different questions and neither can stand in for the
 * other: `rpc_device_stats_v1` counts recorded events, and a day's foreground minutes are
 * `usage_buckets` summed per local date. The route walks the calendar once (in the phone's
 * own zone) and hands that series in as `screenTime`, so the charts share one axis — and so
 * "the phone reported nothing that day" is a different mark from "the phone reported zero".
 *
 * @param {{device: any, stats: any, family: any, email?: string, days?: number, demo?: boolean,
 *   screenTime?: Array<{date: string, seconds?: number|null, reported?: boolean}>,
 *   revision?: any}} opts
 */
export function statsPage({ device, stats, family, email, days = 7, demo = false, screenTime = [], revision = null }) {
  const daily = Array.isArray(stats?.daily) ? stats.daily : [];
  // What the policy allows, in the only shape it has: one daily budget per app. Added
  // together that is the most foreground time the limited apps can account for, which is
  // the one reference line a chart of *total* screen time can draw without lying — time in
  // an app with no limit sits above it, and the note under the chart says so.
  const budgets = appBudgets(revision);
  const dailyAllowance = [...budgets.values()].reduce((total, seconds) => total + seconds, 0);
  const mix = stats?.mix ?? {};
  // A phone that has not reported its app inventory (or a package visibility rule that hid
  // it) leaves `label` null, and the old table printed "com.android.chrome" at a parent.
  // prettifyPackage() is what every other surface uses to turn a bundle id into a name;
  // the drawing then has something short enough to fit beside its bar.
  const top = (Array.isArray(stats?.top_apps) ? stats.top_apps : []).map((/** @type {any} */ app) => ({
    ...app,
    label: app?.label || prettifyPackage(app?.package ?? ""),
  }));
  const health = stats?.health ?? {};

  // One day axis for the whole page. The screen-time series has already walked every day in
  // the window, so it is the axis when the route supplied one; a caller that did not (a
  // test, the demo) gets the days the stats RPC itself returned.
  /** @type {Array<{date: string, seconds?: number|null, reported?: boolean}>} */
  const screen = Array.isArray(screenTime) ? screenTime : [];
  /** @type {string[]} */
  const axis = screen.length > 0
    ? screen.map((day) => String(day.date))
    : daily.map((row) => String(row.local_date)).sort();
  const byDate = new Map(daily.map((row) => [String(row.local_date), row]));
  const rhythm = axis.map((/** @type {string} */ date) => {
    const row = byDate.get(date) ?? {};
    return {
      date,
      appOpens: row.app_opens,
      notifications: row.notifications,
      locations: row.locations,
      screenTexts: row.screen_texts,
      events: row.events,
    };
  });

  const lastEvent = health.last_event_at
    ? `${escapeHtml(relativeTime(health.last_event_at))} (${escapeHtml(String(health.last_event_at).slice(0, 16).replace("T", " "))})`
    : "never";

  return `
<h1 id="stats">${escapeHtml(device.nickname)} · last ${days} days</h1>
${demo ? demoNavigation() : deviceNavigation(family, device, "stats")}
<p class="lede">Counts only. Nothing here is a new capture — it is the diary, added up.</p>

<h2>Capture health</h2>
<table><tbody>
  <tr><th>Last event</th><td>${lastEvent}</td></tr>
  <tr><th>Last sync</th><td>${health.last_sync_at ? escapeHtml(relativeTime(health.last_sync_at)) : "never"}</td></tr>
  <tr><th>Screen text captured</th><td>${escapeHtml(String(health.screen_texts ?? 0))}</td></tr>
  <tr><th>Apps excluded by you</th><td>${escapeHtml(String(health.blocked_apps ?? 0))}</td></tr>
  <tr><th>Waiting to be embedded</th><td>${escapeHtml(String(health.unembedded ?? 0))}</td></tr>
</tbody></table>
<p class="meta">Time zone: ${escapeHtml(stats?.timezone ?? "unknown")} — days are the child's days.</p>

<h2>Screen time</h2>
<p class="lede">Foreground minutes from the phone's own counters. A day it did not report is not a day at zero.</p>
${dailyScreenTimeChart({
    id: "screen-time",
    days: screen,
    caption: `Screen time, last ${days} days`,
    budgetSeconds: dailyAllowance,
  })}

<h2>By day</h2>
<p class="lede">What the phone was doing, day by day.</p>
${rhythmChart({ id: "rhythm", days: rhythm, caption: "App opens and notifications by day" })}

<h2>What kind</h2>
<table><tbody>
  ${Object.entries({ notifications: "Notifications", app_opens: "App opens", app_changes: "Installs and removals", locations: "Locations", screen_texts: "Screen text", other: "Other" })
    .map(([key, label]) => `<tr><th>${escapeHtml(label)}</th><td>${escapeHtml(String(mix[key] ?? 0))}</td></tr>`)
    .join("")}
</tbody></table>

<h2>Most used</h2>
<p class="lede">Foreground time per app, biggest first, for this window.</p>
${topAppsChart({
    id: "top-apps",
    apps: top.map((app) => ({ ...app, budgetSeconds: budgets.get(String(app.package ?? "")) ?? 0 })),
    caption: "Foreground time by app",
    // A budget is daily and this chart sums the window: multiplying is the difference
    // between "this app broke its limit" and "this app exists for seven days".
    windowDays: days,
  })}

<h2>Take a copy</h2>
<p class="meta">Every export includes a manifest: how many rows, which window, and a SHA-256 of the file,
so you can prove what you received is what was recorded.</p>
${demo
      // A download of invented data would be a file a parent could mistake for a record of
      // a real child, and both links were a redirect to sign-in anyway.
      ? `<p class="meta">In a real family this is where you would download that copy as JSON or CSV.</p>`
      : `<div class="take-copy">
  <ul class="export-notes">
    <li><strong>No passwords, ever.</strong> The phone skips a password field before it reads a character, so no password can appear in this file.</li>
    <li><strong>A blocked app is missing, not blank.</strong> Events from an app on your block list are never recorded, so they are absent from the file rather than empty rows.</li>
    <li><strong>Text is stored only with consent.</strong> Notification and screen text appear only with your child's consent; where the text is absent it was withheld, and the manifest reports how many screen captures that affected.</li>
  </ul>
  <p class="row export-actions">
    <a class="button secondary" href="/f/${family.id}/devices/${device.id}/export?format=json" download>Export JSON</a>
    <a class="button secondary" href="/f/${family.id}/devices/${device.id}/export?format=csv" download>Export CSV</a>
  </p>
</div>`}`;
}

/**
 * One page of a diary.
 *
 * The search box is always on the page — including on an empty diary and on a
 * search that matched nothing — because a search box that only appears after a
 * result exists is a box nobody can use to produce one.
 *
 * Paging is server-rendered: `?page=` is a URL, the links are anchors, and only
 * one list is paged at a time. While a search is running the page number belongs
 * to the results, since those are what the parent is reading; the entries below
 * stay on their first page rather than answering a page number nobody aimed at
 * them.
 *
 * @param {{device: any, entries: any[], family: any, email?: string, csrf?: string,
 *   activity?: any[], page?: number, entriesHasNext?: boolean, timeZone?: string,
 *   week?: Array<{date: string, events?: number|null}>,
 *   search?: null | {q: string, results?: any[], total?: number, described?: string,
 *     unknown?: string[], mode?: string, degraded?: boolean, page?: number,
 *     pageSize?: number, recovery?: {label: string, q: string}[],
 *     filters?: {token: string, label: string, q: string}[]}}} params
 */
export function diaryPage({
  device,
  entries,
  family,
  email,
  csrf,
  activity = [],
  search = null,
  page = 1,
  entriesHasNext = false,
  timeZone = "UTC",
  week = [],
}) {
  const currentPage = Number.isSafeInteger(Number(page)) && Number(page) >= 1 ? Number(page) : 1;
  const diaryPath = `/f/${family.id}/devices/${device.id}/diary`;
  const heading = `<h1>Diary · ${escapeHtml(device.nickname)}</h1>
${deviceNavigation(family, device, "diary")}
${timeZoneBadge(timeZone)}`;

  // The week above the list: seven bars, so the page a parent scrolls has a shape before
  // it has a first sentence. It is drawn only when the route could count the days — a
  // caller without counts (a test, a fragment) gets the page it always got, rather than an
  // empty frame claiming nothing was recorded.
  const weekStrip = Array.isArray(week) && week.length > 0
    ? `<h2>This week</h2>${intensityStrip({
        id: "diary-week",
        days: week,
        caption: `How much was recorded, last ${week.length} days`,
      })}`
    : "";

  const timeline = `<h2>What happened</h2>${activityTimeline(activity)}`;
  const searchHtml = searchSection({ ...(search ?? {}), action: diaryPath });

  const entriesPager = search
    ? ""
    : pager({
        label: "Diary pages",
        page: currentPage,
        hasPrev: currentPage > 1,
        hasNext: Boolean(entriesHasNext),
        prevHref: pageHref(diaryPath, { page: currentPage - 1 }),
        nextHref: pageHref(diaryPath, { page: currentPage + 1 }),
        prevLabel: "Newer entries",
        nextLabel: "Older entries",
      });

  if (!entries || entries.length === 0) {
    // A page past the end is not an empty diary: saying "no entries yet" there
    // would tell a parent her child's phone had recorded nothing, which is a
    // different and alarming claim from "this link is out of date".
    const notice = currentPage > 1 && !search
      ? `<div class="notice" role="status"><strong>That page has no entries.</strong> <a href="${escapeHtml(pageHref(diaryPath))}">Go to the first page</a>.</div>`
      : emptyState({
          illustration: "quiet_day",
          html: `<div class="notice" role="status"><strong>No diary entries yet.</strong> Check the phone's permissions and <a href="/f/${family.id}/devices/${device.id}/policy/advanced">collection settings</a>; entries appear after the phone consents and syncs.</div>`,
        });
    return `
${heading}
${weekStrip}
${timeline}
${searchHtml}
${notice}`;
  }

  const rows = entries
    .map((entry) => {
      const latest = entry.latest ?? {};
      const title = latest.title ? escapeHtml(latest.title) : escapeHtml(entry.package ?? "");
      const body = latest.text ?? latest.big_text ?? null;
      const meta = [
        entry.package,
        entry.group_key ? `group ${entry.group_key}` : null,
        entry.category,
        latest.channel_id,
        entry.updates > 1 ? `${entry.updates} updates` : null,
      ]
        .filter(Boolean)
        .map((part) => escapeHtml(String(part)))
        .join(" · ");

      const details = Object.entries(latest)
        .filter(([key]) => !["title", "text", "big_text", "sub_text"].includes(key))
        .map(
          ([key, value]) =>
            `<tr><th>${escapeHtml(key)}</th><td>${escapeHtml(String(value ?? ""))}</td></tr>`,
        )
        .join("");

      return `<article class="card">
  <h2>${title}</h2>
  ${body ? `<p>${escapeHtml(body)}</p>` : `<p class="meta">No text recorded (consent not granted).</p>`}
  ${latest.big_text && latest.big_text !== latest.text ? `<p class="meta">${escapeHtml(latest.big_text)}</p>` : ""}
  <p class="meta">${meta}</p>
  <p class="meta"><time datetime="${escapeHtml(entry.latest_at ?? "")}">${escapeHtml(relativeTime(entry.latest_at))}</time></p>
  <details><summary class="meta">All captured fields</summary><table><tbody>${details}</tbody></table></details>
</article>`;
    })
    .join("");

  return `
${heading}
${weekStrip}
${timeline}
${searchHtml}
<p class="lede">One entry per notification, showing the latest content and how many times it changed.</p>
<div class="cards">${rows}</div>
${entriesPager}`;
}

/**
 * The heading is a parameter because a 500 that says "Not found" sends whoever
 * is debugging it looking at routing. A fault and a missing thing are different
 * answers and should not share a page.
 *
 * `links` are the recovery paths: pages that still work for this person, offered
 * next to the one link that answers "where do I go now". They are deliberately
 * secondary styling, so the page has one recommendation rather than a menu.
 *
 * @param {{
 *   message?: string,
 *   heading?: string,
 *   actionHref?: string,
 *   actionLabel?: string,
 *   retryHref?: string,
 *   retryLabel?: string,
 *   links?: { href: string, label: string }[],
 * }} opts
 */
export function errorPage({
  message = "Something went wrong.",
  heading = "Not found",
  actionHref = "/",
  actionLabel = "Return to home",
  retryHref = "",
  retryLabel = "Try again",
  links = [],
}) {
  const retry = retryHref
    ? `<a class="button secondary" href="${escapeHtml(retryHref)}">${escapeHtml(retryLabel)}</a> `
    : "";
  // A single link is a dead end wearing the costume of an answer. The parent who
  // arrives here arrived from somewhere specific — a bookmark for a phone that is no
  // longer paired, a page that broke mid-render — and the useful sentence is the next
  // thing that will work for her, not "start over".
  const recovery = links
    .filter((link) => link?.href && link?.label)
    .map(
      (link) =>
        `<a class="button secondary" href="${escapeHtml(link.href)}">${escapeHtml(link.label)}</a>`,
    )
    .join(" ");
  return `<h1>${escapeHtml(heading)}</h1><div class="notice bad" role="alert">${escapeHtml(message)}</div>
<p>${retry}<a class="button" href="${escapeHtml(actionHref)}">${escapeHtml(actionLabel)}</a></p>${
    recovery ? `\n<p class="row">${recovery}</p>` : ""
  }`;
}

/**
 * The two dead ends, and what is left to try from them.
 *
 * Both used to end with one "Return to home", which answers nothing for a parent whose
 * bookmark outlived a phone or whose page failed halfway: she needs "that link is out
 * of date, here is your account" or "sign in again", not "start over". `signedIn` only
 * decides which of those sentences is true, and it comes from decoding the session
 * cookie — a 404 must not become a database query, so the route does not load a session
 * to render it.
 *
 * @param {{ signedIn?: boolean }} [opts]
 */
export function notFoundPage({ signedIn = false } = {}) {
  return errorPage({
    heading: "Page not found",
    message:
      "That page is not here. It may be a link to a phone or family that was removed, or the address may have been mistyped.",
    actionHref: signedIn ? "/" : "/sign-in",
    actionLabel: signedIn ? "Go to your families" : "Sign in",
    links: signedIn
      ? [{ href: "/account", label: "Your account" }]
      : [{ href: "/", label: "Portal home" }],
  });
}

/**
 * A fault, said in a way someone can act on: a reference to quote, the page to reload
 * if reloading can help, and the two pages that still work.
 *
 * @param {{ requestId?: string, retryHref?: string, signedIn?: boolean }} [opts]
 */
export function serverErrorPage({ requestId = "", retryHref = "", signedIn = false } = {}) {
  return errorPage({
    heading: "Something went wrong",
    message: requestId
      ? `The portal hit an unexpected error. Reference ${requestId}.`
      : "The portal hit an unexpected error.",
    retryHref,
    retryLabel: "Reload this page",
    actionHref: signedIn ? "/" : "/sign-in",
    actionLabel: signedIn ? "Go to your families" : "Sign in again",
    links: signedIn
      ? [
          { href: "/account", label: "Your account" },
          { href: "/sign-in", label: "Sign in again" },
        ]
      : [{ href: "/", label: "Portal home" }],
  });
}
