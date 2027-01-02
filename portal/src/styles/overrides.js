// @ts-check
// The queries that must win: narrow screen, high contrast, reduced motion, print.

/** Part of the portal stylesheet. Assembled in order by sheet.js. */
export const OVERRIDES_CSS = `
@layer overrides {
  @media (max-width: 40rem) {
    header.bar { align-items: flex-start; padding: .75rem 1rem; }
    /* The account nav, and any nav still in the bar: the family's four links are in the
       drawer at this width, and the drawer's own rules (further down) give its list its
       geometry. */
    header.bar nav { width: 100%; gap: .7rem; overflow-x: auto; padding-bottom: .15rem; }
    header.bar .who { margin-inline-start: 0; width: 100%; }
    header.bar .picker-menu .picker-list { inset-inline-start: 0; inset-inline-end: auto; }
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
    .table-cards caption { display: block; text-align: start; margin: 0 0 .4rem; }
    /* Keep the column headers in the accessibility tree. They are visually clipped rather
       than display:none, so the native table/header relationships remain available while
       the data-label pseudo-labels provide the visual card labels. */
    .table-cards thead { position: absolute; width: 1px; height: 1px; padding: 0; margin: -1px;
      overflow: hidden; clip: rect(0 0 0 0); clip-path: inset(50%); white-space: nowrap; border: 0; }
    .table-cards tbody, .table-cards tr, .table-cards th, .table-cards td { display: block; }
    .table-cards tr { margin: 0 0 .6rem; padding: .5rem .7rem;
      background: var(--card); border: 1px solid var(--card-edge); border-radius: var(--radius-md); }
    .table-cards tr:last-child { margin-bottom: 0; }
    /* Row headers (used by the chart tables and key/value tables) stay visible as the first
       line of a card. Column headers above them are clipped but still semantic. */
    .table-cards tbody > tr > th { padding: .2rem 0; border-bottom: 0; overflow-wrap: anywhere; }
    /* The label column is capped the same way: at 200% a 6rem label column is 192px, which
       left the answer column zero pixels wide on a 320px phone and pushed every control in
       it out of the table. */
    /* A value is a token as often as a sentence — a zone name, a package id, a time — and
       none of them has a space to wrap at, so the cell breaks them rather than scrolling. */
    .table-cards td { overflow-wrap: anywhere; display: grid; grid-template-columns: minmax(min(6rem, 40%), 40%) minmax(0, 1fr);
      gap: .5rem; align-items: baseline;
      padding: .2rem 0; border-bottom: 0; overflow-wrap: anywhere; }
    /* A nested form or fieldset is a grid item too; cap it before its controls' min-content
       widths can make the card wider than the viewport. */
    .table-cards td > form, .table-cards td > fieldset, .table-cards td > .chips {
      min-width: 0; max-width: 100%; }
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
      position: absolute; inset-inline: 1rem; top: calc(100% - .3rem); z-index: 3;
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
    .nav-drawer > summary, .nav-drawer nav, .picker-menu > summary, .picker-menu .picker-list, .chip, .switch-track, .mirror, .bedtime-bar,
    .filter-chip, .type-chip, .policy-actions { border-color: CanvasText; }
    /* A quotation is marked by its rule, which colour cannot carry here: the rule is
       kept and drawn in the system ink like every other border on the page. */
    .timeline blockquote { background: Canvas; border-inline-start-color: CanvasText; color: CanvasText; }
    button, .button { background: ButtonFace; color: ButtonText; border: 1px solid ButtonText; }
    button.secondary, .button.secondary { background: Canvas; color: ButtonText; border-color: ButtonText; }
    /* The two controls whose state is drawn with a background rather than a word: with
       colour taken away an unchecked and a checked chip are the same rectangle, so the
       chosen one is re-drawn in the system's own highlight pair. */
    .chip:has(> input:checked) { background: Highlight; color: HighlightText; border-color: Highlight; }
    header.bar > nav a { border-bottom-color: Canvas; }
    header.bar > nav a[aria-current="page"] { border-bottom-color: currentColor; }
    header.bar .nav-drawer nav a[aria-current="page"],
    .type-chip.active,
    .theme[aria-current="true"],
    header.bar .picker-menu .picker-list a[aria-current="true"],
    header.bar .picker-menu .picker-list a[data-active="true"] {
      forced-color-adjust: none;
      background: Highlight; color: HighlightText; border-color: Highlight;
    }
    header.bar .nav-drawer nav a[aria-current="page"] .pill {
      color: HighlightText; border-color: HighlightText;
    }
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
    header.bar, footer, .subnav, .skip-link, .pager, .nav-drawer, .back-link, dialog.snapshot-modal,
    form, button, .button, .filter-chips, .type-chips, .link-button, .tooltip, [role="tooltip"], [data-tooltip] {
      display: none;
    }
    .screen-preview, .screen-preview-svg { break-inside: avoid; }
    /* Every themed surface is a screen cue, not content. Reset the document to one ink
       on white first; the rules below re-draw the few backgrounds that carry meaning
       (the meter, the bedtime run, a switch's track). Without this a
       dark theme prints a dark publish bar with black text, a light quotation on a
       white quote box, or a pastel notice ink on white. The reset deliberately has no
       !important: the component rules in this same block are later and win the cascade. */
    html, body, body * { background-color: transparent; color: #000; }
    html, body, body * { background-image: none; box-shadow: none; }
    :root { color-scheme: light; }
    body { background: #fff; color: #000; font-size: 11pt; }
    main { max-width: none; margin: 0; padding: 0; }
    h1, h2, h3 { color: #000; break-after: avoid; }
    a, a:visited { color: #000; text-decoration: underline; }
    /* Only external links get their destination appended. Local navigation is already
       meaningful in the printed page, and .url/data-print-url="same" opt out when a
       visible label is itself the URL, avoiding a duplicated address. */
    a[href]:is([href^="http://"], [href^="https://"]):not(.url):not([data-print-url="same"]):not([data-print-url="omit"])::after {
      content: " (" attr(href) ")"; overflow-wrap: anywhere; text-decoration: none;
    }
    .card, .panel, .panel.danger, .facts > div, fieldset, .notice, .notice.warn, .notice.bad, .notice.ok {
      background: #fff; border-color: #000;
    }
    .card, .panel, .panel.danger, .facts > div, fieldset, .notice, .notice.warn, .notice.bad, .notice.ok {
      border-width: 1px;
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
    /* The bedtime strip and the switch are graphics that carry state rather than
       words; keep them in ink so the printed page still shows the window and the
       on/off position. A checked filter prints as a black label, so the state
       survives without colour. */
    .bedtime-bar { background: #fff; }
    .bedtime-bar > span { background: #fff; }
    .bedtime-bar > span.night { background: #000; }
    .bedtime-axis { color: #000; }
    .switch, .switch-track { background: #fff; border-color: #000; }
    .switch-track::after { background: #000; }
    .switch:has(> input:checked) .switch-track { background: #000; border-color: #000; }
    .switch:has(> input:checked) .switch-track::after { background: #fff; }
    .empty, .mirror, .policy-actions { background: #fff; border-color: #000; }
    /* A command box is a theme surface on screen and would print as a dark rectangle
       around the one line a parent copies. The confirmation keeps its rule in ink. */
    pre.command { background: #fff; border-color: #000; }
    /* A capture prints whole and in ink: a tinted panel would be a grey block, and the
       screen-only scroll box is not a thing paper has. */
    .timeline blockquote { background: #fff; border-inline-start-color: #000; }
    .timeline blockquote { border-inline-start-width: 1px; }
    /* The quotation's ink is the document ink, not the theme's light ink. */
    .timeline blockquote { color: #000; }
    .confirm { border-top-color: #000; }
    /* A chart prints as ink: the bars, the hatch lines, the rules and the numbers are all
       the same black, and the hatching still separates the series — and the part of a bar
       above the allowance — without colour. */
    .chart-bar, .chart-value, .chart-label { fill: #000; }
    .chart-hatch-line, .chart-grid, .chart-gap, .chart-budget { stroke: #000; }
    .chart-svg { max-width: 100%; break-inside: avoid; }
    .chart-svg { height: auto; overflow: visible; page-break-inside: avoid; }
    /* The tiny legend swatches are decorative duplicates of the words beside them. The
       chart's actual bars, labels and hatch remain, so paper keeps the data without a
       second set of unlabeled SVG marks. */
    .chart-key-svg { display: none; }
    .chart-gap-cell { fill: #fff; stroke: #000; }
    /* The numbers behind a drawing print whether or not someone collapsed them on screen:
       paper has no disclosure triangle, and a printed chart with no table is a picture of
       a week with no record of one. */
    .chart-table::details-content { content-visibility: visible; }
    .chart-table::details-content { display: block; }
    .chart-table > summary { display: none; }
    /* The chart renderer keeps the accessible table in the screen-reader-only wrapper.
       Restore that wrapper to normal flow for paper, including a chart whose disclosure was collapsed
       just before printing. This is one table path, not a second print-only copy. */
    .chart-table { display: block; break-inside: avoid; page-break-inside: avoid; }
    .chart-table:not([open]) > table { display: table; }
    .chart-table:not([open]) > .chart-table-data,
    .chart-table[open] > .chart-table-data { display: block; }
    .chart-table > .chart-table-data.sr-only {
      position: static; width: auto; height: auto; max-width: 100%;
      margin: 0; padding: 0; overflow: visible; clip: auto; clip-path: none;
      white-space: normal;
    }
    .chart-table-data.sr-only > table { display: table; width: 100%; }
    /* A highlight on paper is not a background — browsers drop it by default — so a matched
       word is marked the way ink marks one: with a rule under it. */
    mark { background: #fff; color: #000; text-decoration: underline;
      text-decoration-thickness: 2px; text-underline-offset: .15em; }
    .card, .panel, .facts > div, .notice, .pill-note, tr { break-inside: avoid; }
    .card, .panel, .facts > div, .notice, .pill-note, tr,
    .diary-entry, .timeline > li, .screen-snapshot {
      page-break-inside: avoid;
    }
    .diary-entry, .timeline > li { break-inside: avoid; }
    h1, h2, h3, h4, h5, h6 { page-break-after: avoid; }
    p, li, blockquote, td { orphans: 3; widows: 3; }
    thead { display: table-header-group; }
  }
}
`;
