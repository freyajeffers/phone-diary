// @ts-check
// The named components, first half.

/** Part of the portal stylesheet. Assembled in order by sheet.js. */
export const COMPONENTS_A_CSS = `
@layer components {
  /* Eight digits a parent reads aloud: the one thing on its page that has to be legible
     across a room. Tabular figures so 1 and 7 do not look alike at that size, and
     anywhere-wrapping so a narrow phone never clips the last digit. */
  .breakglass-code { font-size: var(--text-2xl); font-weight: 600; font-variant-numeric: tabular-nums;
    letter-spacing: .12em; margin: .4rem 0 .6rem; overflow-wrap: anywhere; }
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
  .card h2 a { color: inherit; text-decoration: none;
    /* The title is the card's primary control and it used to be a 21px strip of text.
       SC 2.5.8 wants 24×24 minimum and the AAA target-size is 44×44, so the whole title
       line is the target: a parent who meant to open the phone hits it wherever the title
       is. The h2 grows with it, which is the point — the click area and the visible title
       are the same box. */
    display: inline-flex; align-items: center; min-height: 2.75rem; }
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
  .pill.reason { white-space: normal; text-align: start; color: var(--fg);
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
  .empty .notice { border-inline-start-width: 0; padding-inline-start: 0; background: transparent; }
  .empty > .pd-illustration { width: 7rem; flex: none; }
  .empty-copy { flex: 1 1 14rem; min-width: 0; }
  .empty-copy > :first-child { margin-top: 0; }
  .empty-copy > :last-child { margin-bottom: 0; }

  .theme { display: inline-flex; align-items: center; gap: .3rem;
    padding: .2rem .45rem; border-radius: var(--radius-sm); font-size: var(--text-xs);
    color: var(--muted); text-decoration: none; }
  .theme:hover { color: var(--fg); background: var(--line); }
  .notice { border-inline-start: 3px solid var(--accent); padding: .6rem .8rem; background: var(--card);
    border-start-start-radius: 0; border-end-start-radius: 0;
    border-start-end-radius: var(--radius-sm); border-end-end-radius: var(--radius-sm); margin: 0 0 1rem; }
  .notice.warn { border-color: var(--warn); background: var(--tertiary-soft); color: var(--on-tertiary-soft); }
  .notice.bad { border-color: var(--bad); background: var(--bad-soft); color: var(--on-bad-soft); }
  .notice.ok { border-color: var(--ok); background: var(--ok-soft); color: var(--on-ok-soft); }
  /* Error recovery pages: status eyebrow, crimson-accented guidance card with separated
     request reference, and a clear next-steps action row. Uses logical properties so RTL
     locales mirror cleanly and preserves theme contrast tokens across all five themes. */
  .error-status { margin: 0 0 var(--space-2); font-size: var(--text-xs); font-weight: 600;
    letter-spacing: .04em; text-transform: uppercase; color: var(--muted); }
  .notice.bad.error-card { background: var(--card); color: var(--fg);
    border: 1px solid var(--card-edge); border-inline-start: 4px solid var(--bad);
    border-radius: var(--radius-md); padding: var(--space-4); margin: 0 0 1.5rem; }
  .error-card > p { margin: 0; }
  .error-ref { margin-block-start: var(--space-3); padding-block-start: var(--space-3);
    border-block-start: 1px solid var(--line); font-size: var(--text-xs); color: var(--muted); }
  .error-ref .code { font-size: inherit; color: var(--fg); user-select: all; overflow-wrap: anywhere; }
  .error-recovery { margin-block-start: 1.5rem; }
  .error-recovery > h2 { margin: 0 0 var(--space-3); font-size: var(--text-md); }
  .error-actions { display: flex; flex-wrap: wrap; align-items: center; gap: .6rem; margin: 0; }
  .error-actions .button { display: inline-flex; align-items: center; min-height: 44px; }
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
    .type-chip:hover,
    a:focus-visible, button:focus-visible, .button:focus-visible, summary:focus-visible,
    .chip:focus-visible, .filter-chip:focus-visible, .type-chip:focus-visible,
    input:focus-visible, select:focus-visible,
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
  .chip:has(> input:disabled) { cursor: not-allowed; opacity: .6; }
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
  /* The diary's one-click type filters. Same pill, same 44px floor, same wrapping
     as the removal chips above — the only new statement is what "chosen" looks
     like, and it is the same accent pair a checked radio chip draws
     (.chip:has(:checked) below), so one kind of "this one" reads the same
     everywhere on the page. The active chip is still a link: it re-states the
     URL the parent is already on, which the back button and a bookmark both
     understand, and aria-current is what tells a screen reader which pill that
     is. "Clear filter" is the same pill with the × the removal chips use, and
     it is a list item of its own so the row's flex-wrap treats it as one
     indivisible word rather than splitting "Clear" from "filter". */
  .type-chips { display: flex; flex-wrap: wrap; gap: .4rem; margin: .5rem 0 .8rem;
    padding: 0; list-style: none; }
  .type-chip { display: inline-flex; align-items: center; gap: .45rem; max-width: 100%;
    min-height: 44px; padding: .3rem .7rem; border: 1px solid var(--line);
    border-radius: var(--radius-pill); background: var(--card); color: var(--fg);
    font-size: var(--text-xs); font-weight: 600; text-decoration: none;
    overflow-wrap: anywhere; }
  .type-chip:hover { border-color: var(--accent); }
  .type-chip.active { background: var(--accent-soft); color: var(--on-accent-soft);
    border-color: var(--accent); }
  /* A screen capture is a quotation and has to look like one: the row's own meta line
     says "screen text", and a rule down the side keeps the diary's voice separate from
     the words it quoted. A long capture scrolls inside its quote rather than pushing the
     rest of the day off the screen; nothing is truncated in the document, and print —
     where scrolling does not exist — shows it whole. */
  .timeline blockquote { margin: .45rem 0 .15rem; padding: .55rem .75rem;
    border-inline-start: 3px solid var(--accent);
    border-start-start-radius: 0; border-end-start-radius: 0;
    border-start-end-radius: var(--radius-sm); border-end-end-radius: var(--radius-sm);
    background: var(--sunken); color: var(--fg); overflow-wrap: anywhere; }
  @media screen {
    .timeline blockquote { max-height: 14rem; overflow: auto; }
  }

  /* --- Structural screen previews -------------------------------------------------
     The phone sends a schematic, never a screenshot. Keep its paint in this external
     sheet so the SVG remains safe under style-src 'self' and can inherit the portal's
     selected appearance without putting style attributes in the event data. The
     screen-preview-* values are deliberately separate aliases: a preview can carry a
     captured phone palette while the surrounding page uses a different theme. */
  .screen-preview-svg {
    --screen-preview-palette: var(--card);
    --screen-preview-stroke: var(--rule);
    --screen-preview-hatch: var(--line);
    --screen-preview-muted-text: var(--muted);
    --screen-preview-scroll-track: var(--line);
    --screen-preview-truncation-footer: var(--muted);
    --screen-preview-webview: var(--sunken);
    --screen-preview-web-tag: var(--muted);
    --screen-preview-overlap: var(--card);
    --screen-preview-text: var(--fg);
    display: block;
    max-width: 100%;
    height: auto;
    background: var(--screen-preview-palette);
    color: var(--screen-preview-text);
  }
  /* Snapshot appearance wins over the portal page appearance. The high-contrast aliases
     keep the monochrome diagram legible when the parent has selected an accessibility mode. */
  .screen-preview-svg.screen-preview-light {
    --screen-preview-palette: #fff;
    --screen-preview-stroke: #6f6a60;
    --screen-preview-hatch: #e2ded7;
    --screen-preview-muted-text: #5c574e;
    --screen-preview-scroll-track: #b4afa5;
    --screen-preview-truncation-footer: #5c574e;
    --screen-preview-webview: #f2efe8;
    --screen-preview-web-tag: #5c574e;
    --screen-preview-overlap: #fff;
    --screen-preview-text: #1c1b18;
  }
  .screen-preview-svg.screen-preview-dark,
  .screen-preview-svg.screen-preview-oled,
  .screen-preview-svg.screen-preview-hc-dark {
    --screen-preview-palette: #16171a;
    --screen-preview-stroke: #8c8578;
    --screen-preview-hatch: #2b2d31;
    --screen-preview-muted-text: #9a978f;
    --screen-preview-scroll-track: #56585d;
    --screen-preview-truncation-footer: #9a978f;
    --screen-preview-webview: #101114;
    --screen-preview-web-tag: #9a978f;
    --screen-preview-overlap: #1d1f23;
    --screen-preview-text: #ecebee;
  }
  .screen-preview-svg.screen-preview-hc-light {
    --screen-preview-palette: #fff;
    --screen-preview-stroke: #3a3a3a;
    --screen-preview-hatch: #767676;
    --screen-preview-muted-text: #2e2e2e;
    --screen-preview-scroll-track: #767676;
    --screen-preview-truncation-footer: #2e2e2e;
    --screen-preview-webview: #f2f2f2;
    --screen-preview-web-tag: #2e2e2e;
    --screen-preview-overlap: #fff;
    --screen-preview-text: #000;
  }
  .screen-preview-svg.screen-preview-dark,
  .screen-preview-svg.screen-preview-oled,
  .screen-preview-svg.screen-preview-hc-dark,
  .screen-preview-svg.screen-preview-light,
  .screen-preview-svg.screen-preview-hc-light {
    stroke-linecap: round;
    stroke-linejoin: round;
  }
  .screen-preview-svg .screen-preview-node {
    fill: var(--screen-preview-palette);
    stroke: var(--screen-preview-stroke);
    stroke-width: 1;
    vector-effect: non-scaling-stroke;
  }
  .screen-preview-svg .screen-preview-control,
  .screen-preview-svg .screen-preview-clickable-card {
    fill: var(--screen-preview-palette);
    stroke: var(--screen-preview-stroke);
    stroke-width: 1.25;
  }
  .screen-preview-svg .screen-preview-overlap-fill {
    fill: var(--screen-preview-overlap);
    fill-opacity: 1;
    stroke: var(--screen-preview-stroke);
    stroke-width: 1;
    vector-effect: non-scaling-stroke;
  }
  .screen-preview-svg .screen-preview-canvas-halo {
    fill: none;
    stroke: var(--screen-preview-palette);
    stroke-width: 3;
    vector-effect: non-scaling-stroke;
  }
  .screen-preview-svg { font-size: 10.5px; }
  .screen-preview-svg .screen-preview-text,
  .screen-preview-svg .screen-preview-web-text {
    fill: var(--screen-preview-muted-text);
    font-family: var(--font-sans);
  }
  .screen-preview-svg .screen-preview-font-floor { font-size: max(10px, .85em); }
  .screen-preview-svg .screen-preview-scroll-track {
    fill: none;
    stroke: var(--screen-preview-scroll-track);
    stroke-width: 2;
    opacity: .8;
    vector-effect: non-scaling-stroke;
  }
  .screen-preview-svg .screen-preview-truncation-footer,
  .screen-preview-svg .screen-preview-chat-gap {
    fill: none;
    stroke: var(--screen-preview-truncation-footer);
    stroke-width: 1.25;
    stroke-dasharray: 4 3;
    vector-effect: non-scaling-stroke;
  }
  .screen-preview-svg .screen-preview-hatch-line {
    fill: none;
    stroke: var(--screen-preview-hatch);
    stroke-width: 1;
  }
  .screen-preview-svg .screen-preview-webview { fill: var(--screen-preview-webview); }
  .screen-preview-svg .screen-preview-webview-surface,
  .screen-preview-svg .screen-preview-webview-placeholder {
    stroke: var(--screen-preview-stroke);
    stroke-width: 1;
    vector-effect: non-scaling-stroke;
  }
  .screen-preview-svg .screen-preview-web-card {
    fill: var(--card);
    stroke: var(--screen-preview-stroke);
    stroke-width: 1;
    vector-effect: non-scaling-stroke;
  }
  .screen-preview-svg .screen-preview-web-tag {
    fill: var(--screen-preview-web-tag);
    font-family: var(--font-mono);
    font-weight: 700;
    letter-spacing: .08em;
  }
  .screen-preview-svg .screen-preview-band,
  .screen-preview-svg .screen-preview-band-sys,
  .screen-preview-svg .screen-preview-band-ime {
    fill: var(--screen-preview-webview);
    stroke: var(--screen-preview-stroke);
    stroke-width: 1;
    vector-effect: non-scaling-stroke;
  }
  .screen-preview-svg .screen-preview-band-ime {
    stroke-dasharray: 4 3;
  }
  .screen-preview-svg .screen-preview-band-label {
    fill: var(--screen-preview-web-tag);
    font-family: var(--font-mono);
    font-size: 9px;
    font-weight: 700;
    letter-spacing: .08em;
  }
  .screen-preview-svg.screen-preview-bounds .screen-preview-node,
  .screen-preview-svg.screen-preview-bounds .screen-preview-control,
  .screen-preview-svg.screen-preview-bounds .screen-preview-clickable-card,
  .screen-preview-svg.screen-preview-bounds .screen-preview-overlap-fill,
  .screen-preview-svg.screen-preview-bounds .screen-preview-webview-surface {
    fill: none;
  }
  .screen-preview-svg.screen-preview-bounds .screen-preview-node {
    stroke-dasharray: 3 2;
    stroke-width: 1;
  }
  .screen-preview-svg.screen-preview-bounds .screen-preview-control,
  .screen-preview-svg.screen-preview-bounds .screen-preview-clickable-card {
    stroke-width: 1.5;
  }
  .screen-preview-svg.screen-preview-bounds .screen-preview-text,
  .screen-preview-svg.screen-preview-bounds .screen-preview-web-text {
    font-family: var(--font-mono);
    opacity: .72;
  }

  .link-button { display: inline; padding: 0; border: 0; background: none; color: var(--accent);
    font: inherit; text-decoration: underline; cursor: pointer; }
  .snapshot-fallback { display: inline-block; margin-inline-start: .5rem; }
  .snapshot-fallback > summary { display: inline; cursor: pointer; color: var(--muted); }
  .snapshot-modal-enhanced .snapshot-fallback { display: none; }
  .session-confirm { width: min(32rem, calc(100vw - 2rem)); max-height: calc(100dvh - 2rem);
    padding: 0; border: 2px solid var(--rule); border-radius: var(--radius-lg);
    background: var(--bg); color: var(--fg); }
  .session-confirm::backdrop { background: rgb(0 0 0 / .62); }
  .session-confirm-panel { max-height: calc(100dvh - 2rem); overflow: auto; padding: 1rem; }
  .session-confirm-panel h2 { margin-block-start: 0; }
  .session-confirm-actions { display: flex; flex-wrap: wrap; gap: .6rem; justify-content: flex-end; margin-block-start: 1rem; }
  .session-confirm-actions button { margin: 0; }
  .snapshot-modal { max-width: min(52rem, calc(100vw - 2rem)); max-height: calc(100dvh - 2rem);
    padding: 0; border: 2px solid var(--rule); border-radius: var(--radius-lg);
    background: var(--bg); color: var(--fg); }
  .snapshot-modal::backdrop { background: rgb(0 0 0 / .62); }
  .snapshot-modal-panel { max-height: calc(100dvh - 2rem); overflow: auto; padding: 1rem; }
  .snapshot-modal-panel > button {
    position: sticky; top: 0; float: none; display: block; width: fit-content;
    margin-inline-start: auto; margin-block: 0 .5rem; z-index: 2; background: var(--bg);
  }
  .screen-preview-figure { margin: 0; text-align: center; }
  .screen-preview-screenshot { display: block; max-width: 100%; height: auto; max-height: 70dvh; margin-inline: auto; border: 1px solid var(--rule); border-radius: var(--radius-md); background: var(--sunken); }
  .snapshot-modal-panel .screen-preview-svg,
  .snapshot-modal-panel .screen-preview-screenshot { max-height: 55dvh; margin-inline: auto; }
  .snapshot-modal-panel .page-heading { clear: both; padding-block-start: 1rem; }
`;
