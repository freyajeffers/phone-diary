// @ts-check
// Where the page's blocks go, and the one-off utility classes.

/** Part of the portal stylesheet. Assembled in order by sheet.js. */
export const LAYOUT_CSS = `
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
  header.bar nav a { color: var(--muted); text-decoration: none; white-space: nowrap;
    /* WCAG 2.2 SC 2.5.8 sets a 24×24 minimum for a target; a bare text link at this size was
       22px tall. The box is the target, so the link gets the height and the gap stays as it
       is — the row does not grow, only the thing a thumb lands on does. */
    display: inline-flex; align-items: center; min-height: 1.5rem; }
  header.bar nav a:hover, header.bar nav a[aria-current="page"] { color: var(--fg); }
  header.bar .who { margin-inline-start: auto; color: var(--muted); font-size: .85rem; }
  /* The language switcher is a toolbar control, like the theme links: one word of label,
     a select the width of the longest language name, and a button that names the action.
     A select whose visible label is only its own value is a control a screen-reader user
     cannot tell from the theme; the label above is screen-reader-only, so it is announced and the
     bar stays one line. */
  header.bar .language { display: inline-flex; flex-wrap: wrap; align-items: center; gap: .25rem;
    min-width: 0; font-size: var(--text-xs); }
  header.bar .language select { min-height: 1.5rem; max-width: 100%; min-width: 0;
    padding: 0 .2rem; font-size: var(--text-xs); }
  header.bar .language button { min-height: 1.5rem; padding: .15rem .4rem; font-size: var(--text-xs);
    background: transparent; border: 0; color: inherit; }
  header.bar .language button:hover { color: var(--fg); background: var(--line); }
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
  .workflow-rail { display: flex; flex-wrap: wrap; align-items: center; gap: .25rem .4rem;
    margin: -.45rem 0 1.1rem; padding: .35rem .65rem;
    background: var(--sunken); border: 1px solid var(--line); border-radius: var(--radius-md);
    font-size: var(--text-xs); }
  .workflow-rail-label { color: var(--muted); font-weight: 600; margin-inline-end: .15rem; }
  .workflow-rail a { display: inline-flex; align-items: center; min-height: 1.5rem; min-width: 1.5rem;
    padding: .2rem .45rem; border: 1px solid transparent; border-radius: var(--radius-sm);
    color: var(--muted); text-decoration: none; }
  .workflow-rail a:hover { color: var(--fg); background: var(--card); }
  .workflow-rail a[aria-current="page"] { color: var(--fg); font-weight: 600; background: var(--card);
    border-color: var(--line); }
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
  #device-restore-code .pair { min-width: 0; max-width: 100%; }
  /* Shrinkable, so the square can be capped by the column rather than by its own 10rem:
     a flex item that cannot shrink keeps its content's width and widens the row. */
  .pair-qr { flex: 0 1 auto; min-width: 0; max-width: 100%; }
  .pair-words { flex: 1 1 14rem; min-width: 0; }
  .pair-words p:first-child { margin-top: 0; }
  #device-restore-code .pair-words { max-width: 100%; overflow-wrap: anywhere; }
  #device-restore-code .restore-code { overflow-wrap: anywhere; word-break: break-all; }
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
  header.bar .brand-link { color: inherit; text-decoration: none; }
  header.bar .brand-link:hover { text-decoration: underline; }
  header.bar .picker-menu { position: relative; display: inline-block; margin: 0; }
  header.bar .picker-menu > summary {
    list-style: none; cursor: pointer; display: inline-flex; align-items: center; gap: .3rem;
    padding: .25rem .55rem; border: 1px solid var(--line); border-radius: var(--radius-sm);
    background: var(--card); color: var(--fg); font-size: .85rem; font-weight: 500;
    min-height: 2rem; white-space: nowrap;
  }
  header.bar .picker-menu > summary::-webkit-details-marker { display: none; }
  header.bar .picker-menu > summary::after { content: "▾"; font-size: .75em; line-height: 1; }
  header.bar .picker-menu[open] > summary { background: var(--sunken); }
  header.bar .picker-menu[open] > summary::after { content: "▴"; }
  header.bar .picker-menu .picker-list {
    position: absolute; inset-inline-end: 0; top: calc(100% + .25rem); min-width: min(10.5rem, calc(100vw - 1.5rem)); max-width: calc(100vw - 1.5rem);
    background: var(--card); border: 1px solid var(--line); border-radius: var(--radius-md);
    padding: .3rem; z-index: 30; display: grid; gap: .1rem;
  }
  header.bar .picker-menu .picker-list a {
    display: flex; align-items: center; padding: .4rem .6rem; border-radius: var(--radius-sm);
    color: var(--fg); text-decoration: none; font-size: .85rem; white-space: nowrap;
  }
  header.bar .picker-menu .picker-list a:hover { background: var(--sunken); }
  header.bar .picker-menu .picker-list a[data-active="true"] {
    font-weight: 600; background: var(--sunken);
  }
}
`;

/** Part of the portal stylesheet. Assembled in order by sheet.js. */
export const UTILITIES_CSS = `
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
     * spoken form of the same duration cannot both be read aloud without saying it twice. */
  .sr-only { position: absolute; width: 1px; height: 1px; padding: 0; margin: -1px;
    overflow: hidden; clip: rect(0 0 0 0); white-space: nowrap; border: 0; }
  .grow { flex: 1; }
  .wide { width: 100%; }
  /* A pairing code is read aloud and typed on another device: space it, keep it legible. */
  .plain { color: inherit; }
  /* A <pre> is a record, not a sentence: it keeps the recorded newlines but has to wrap at
     all. The UA default pre lets a JSON blob stay one line wide, and a line longer than
     the viewport pushes the whole page sideways — measured at 320px, the snapshot's details
     block was 666px wide in a 320px window. pre-wrap keeps the newlines; overflow-wrap gives
     a token with no space (a long key, a hash) a place to break instead of widening the
     document past the phone. */
  .pre { white-space: pre-wrap; overflow-wrap: anywhere; max-width: 100%; }
  /* One class per step, because a dynamic inline width is exactly what the CSP drops. */
  ${Array.from({ length: 21 }, (_, i) => `.w${i * 5} { width: ${i * 5}%; }`).join(" ")}
}
`;
