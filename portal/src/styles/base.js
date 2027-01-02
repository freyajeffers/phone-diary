// @ts-check
// The sheet's first four layers: the order, reset, tokens, themes and element defaults.

import { SCALE_TOKENS, themeDeclarations } from "./tokens.js";

/** Part of the portal stylesheet. Assembled in order by sheet.js. */
export const BASE_CSS = `
@layer reset, tokens, themes, base, layout, components, utilities, overrides;

@layer reset {
  * { box-sizing: border-box; }
  /* "hidden" is how a server says "this element has nothing true to show yet": the live
     refresh status region is shipped that way and unhidden by the script that fills it.
     The UA stylesheet already hides it; stating it here keeps a later rule that sets
     display on the element from quietly making an empty claim visible. */
  [hidden] { display: none; }
  /* Nothing on a portal page needs to be dragged sideways, and a stray wide child used to
     be able to push the whole document. Clipping the root in the inline axis contains it
     without turning the page into a scroll container, which is what an overflow rule of
     hidden would do. The two scroll paddings are WCAG 2.2 AA 2.4.11: an element focused
     from a link or a fragment lands clear of the top of the window, and clear of the
     bottom edge a phone draws its own bars over. The safe-area fallback is zero on screens
     without a home indicator. */
  html { overflow-x: clip; scroll-padding-top: 5rem;
    scroll-padding-bottom: calc(5.5rem + env(safe-area-inset-bottom, 0px)); }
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
  /* Values that are runs of one direction inside a page of another — an email, a package
     id, a command — are isolated so the bidi algorithm cannot move the punctuation around
     them. The attribute is the CSS half of the bidi isolation helper in the i18n module. */
  code, .code, .who-text, .command { unicode-bidi: isolate; }
  th, td { text-align: start; padding: .45rem .3rem; border-bottom: 1px solid var(--line); }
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
  footer p { margin: 0 0 .35rem; }
  footer .footer-links { display: inline-flex; flex-wrap: wrap; justify-content: center;
    align-items: center; gap: .35rem; }
  footer .footer-links a { padding: .25rem .35rem; }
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
`;
