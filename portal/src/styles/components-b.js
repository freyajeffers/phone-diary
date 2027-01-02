// @ts-check
// The named components, second half.

import { COLLECTION_CATEGORIES } from "../lib/collection-categories.js";

/** Part of the portal stylesheet. Assembled in order by sheet.js. */
export const COMPONENTS_B_CSS = `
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
  .switch-track::after { content: ""; position: absolute; top: .15rem; inset-inline-start: .15rem;
    width: 1.1rem; height: 1.1rem; border-radius: 50%; background: var(--muted); }
  .switch:has(> input:checked) .switch-track { background: var(--accent); border-color: var(--accent); }
  .switch:has(> input:checked) .switch-track::after { transform: translateX(1.25rem); background: var(--on-accent); }
  .switch:has(> input:disabled) { cursor: not-allowed; opacity: .6; }
  /* The knob travels toward the reading end of the track. translateX is a physical
     transform, so the mirrored page needs the mirrored distance rather than a logical
     property the engine would flip on its own. */
  [dir="rtl"] .switch:has(> input:checked) .switch-track::after { transform: translateX(-1.25rem); }
  .switch:has(> input:focus-visible) .switch-track { outline: 2px solid var(--accent);
    outline-offset: 2px; box-shadow: 0 0 0 2px var(--focus-inner); }
  .switch > input:focus-visible { outline: none; box-shadow: none; }

  /* --- The child-phone mirror -----------------------------------------------------
     The nine collection switches, said from the phone's side: a card that lists what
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
     row it is meant to save). The bottom padding keeps the actions above a phone's home
     indicator, while the fallback below leaves the row in normal flow on older browsers. */
  .policy-actions { position: sticky; bottom: 0; z-index: 1; margin: .75rem 0 0;
    padding: .6rem 0; padding-bottom: calc(.6rem + env(safe-area-inset-bottom, 0px));
    background: var(--bg); border-top: 1px solid var(--card-edge); }
  @supports not (position: sticky) {
    .policy-actions { position: static; }
  }
  .policy-actions-hint { margin-inline-start: auto; }

  /* --- Policy Hub: cross-tab summary strip, tab bar, and workflow cards ------------ */
  .policy-summary { display: flex; flex-wrap: wrap; align-items: center; gap: .45rem 1.25rem;
    margin: .65rem 0 1rem; padding: .6rem .9rem;
    background: var(--card); border: 1px solid var(--card-edge); border-radius: var(--radius-lg);
    font-size: var(--text-xs); font-variant-numeric: tabular-nums; }
  .policy-summary-item { display: inline-flex; flex-wrap: wrap; align-items: baseline; gap: .3rem; min-width: 0; }
  .policy-summary-item dt { margin: 0; color: var(--fg); font-weight: 600; }
  .policy-summary-item dd { margin: 0; color: var(--muted); overflow-wrap: anywhere; }

  .policy-tabs { display: flex; flex-wrap: wrap; gap: .25rem 1.25rem;
    margin: 0 0 1.25rem; border-bottom: 1px solid var(--card-edge); }
  .policy-tabs a { display: inline-flex; align-items: center; min-height: 44px;
    padding: .45rem .15rem; margin-bottom: -1px;
    color: var(--muted); text-decoration: none; font-size: var(--text-xs); font-weight: 500;
    border-bottom: 2px solid transparent; }
  .policy-tabs a:hover { color: var(--fg); }
  .policy-tabs a[aria-current="page"] { color: var(--fg); font-weight: 600; border-bottom-color: var(--accent); }

  form.stack.policy-hub-form { max-width: none; }
  .policy-cards { display: grid; gap: var(--space-4); grid-template-columns: minmax(0, 1fr); }
  @media (min-width: 48rem) {
    .policy-cards { grid-template-columns: repeat(2, minmax(0, 1fr)); align-items: start; }
  }
  .policy-card { padding: var(--space-4); background: var(--card);
    border: 1px solid var(--card-edge); border-radius: var(--radius-lg); min-width: 0; }
  .policy-card h2 { margin: 0; font-size: var(--text-lg); }
  .policy-card label.block { display: grid; gap: .35rem; }
  .policy-card textarea, .policy-card input[type="text"] { width: 100%; max-width: 100%; }
  .policy-card textarea { min-height: 5.5rem; }
  .policy-card-footer { margin-top: .35rem; padding-top: .75rem; border-top: 1px solid var(--line); }
  .policy-time-grid { display: grid; gap: .75rem; grid-template-columns: repeat(auto-fit, minmax(min(10rem, 100%), 1fr)); }
  .policy-time-grid input { width: 100%; font-variant-numeric: tabular-nums; }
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
  .export-notes { display: grid; gap: .4rem; margin: 0 0 1rem; padding-inline-start: 1.1rem;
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
     stop a keyboard user cannot see. Long ADB output is bounded as well, so a stream stays
     inside the box instead of pushing the rest of the page below the fold.

     "min-width: 0" is the difference between a box that scrolls and a page that does:
     a block child of the page is as wide as its container and its overflow scrolls, but
     the same element inside a flex or grid parent gets an automatic minimum of its
     *min-content* width — the whole command, on one line — and pushes the page sideways
     instead. Measured in Chromium at 320px: the page is 320px wide and the box scrolls
     internally (646px of content in 291px), which is the behaviour this keeps. */
  pre.command { margin: .55rem 0; padding: .55rem .75rem; overflow: auto;
    max-height: 20rem; min-width: 0; max-width: 100%;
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
  /* A zero-touch square carries a whole provisioning document — Android's own extra keys
     spelled out — so it is a version 18-22 symbol, not the version 3 a pairing link is. At
     the 10rem a pairing square uses, a version-19 symbol is under two pixels a module and no
     camera resolves it: this one is drawn at the column's width, up to 22rem (~3.5 px a
     module on a phone). The cap keeps a 320px screen showing the whole square. */
  .provision-qr svg { width: min(100%, 22rem); }
  .skip-link { position: absolute; inset-inline-start: .75rem; top: -4rem; z-index: 2; padding: .5rem .7rem;
    background: var(--card); color: var(--fg); border: 2px solid var(--accent);
    border-radius: var(--radius-sm); }
  .skip-link:focus { top: .75rem; }
  /* --- Alerts: what needs an answer, and what it was computed from -----------------
     The queue is a list of facts, not a scoreboard: each row carries its own evidence,
     and the acknowledgement sits under the evidence rather than beside the headline, so
     the button is pressed after reading rather than before. */
  .alert-list { list-style: none; margin: .6rem 0 0; padding: 0; display: grid; gap: .9rem; }
  .alert-row { border-top: 1px solid var(--line); padding-top: .9rem; }
  .alert-list > .alert-row:first-child { border-top: 0; padding-top: 0; }
  .alert-head { display: flex; flex-wrap: wrap; align-items: center; gap: .45rem; margin: 0 0 .25rem; }
  .alert-row p { margin: .25rem 0; }
  .evidence { margin: .4rem 0 .6rem; padding-inline-start: 1.1rem; font-size: var(--text-xs); color: var(--muted); }
  .evidence a { display: inline-block; padding: .2rem .1rem; }
  .alert-row form { display: flex; flex-wrap: wrap; align-items: center; gap: .5rem; margin: .5rem 0 0; }
  .alert-row form .meta { flex-basis: 100%; }
  /* The working behind a number, closed until asked for: a parent who trusts the figure
     is not made to scroll past its arithmetic. */
  .drill { margin-top: .4rem; font-size: var(--text-xs); }
  .drill > summary { cursor: pointer; color: var(--muted); }
  .drill-list { margin: .35rem 0 0; padding-inline-start: 1.1rem; font-size: var(--text-xs); color: var(--muted); }
  .drill-list strong { color: var(--fg); font-weight: 600; }
  .summary-minutes { font-variant-numeric: tabular-nums; }

  .diary-day-heading {
  margin-block-start: var(--space-6);
  margin-block-end: var(--space-2);
  font-size: 0.9rem;
  color: var(--muted);
  border-block-end: 1px solid var(--line);
  padding-block-end: var(--space-1);
}
.diary-day-nav {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-end;
  justify-content: space-between;
  gap: var(--space-3);
  margin-block: var(--space-3) var(--space-5);
}
.diary-day-form,
.diary-day-links {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-end;
  gap: var(--space-2);
}

  .signin-hero { margin-block-end: var(--space-5); }
  .signin-features {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(14rem, 1fr));
    gap: var(--space-3);
    margin-block-start: var(--space-3);
  }
  .signin-feature {
    padding: var(--space-3);
    border: 1px solid var(--line);
    border-radius: var(--radius-md);
    background: var(--bg);
  }
  .signin-feature h2 { font-size: var(--text-base); margin-block: 0 var(--space-1); }
  .docs-grid {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(16rem, 1fr));
    gap: var(--space-4);
    margin-block: var(--space-4);
  }
  .docs-form-grid {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(15rem, 1fr));
    gap: var(--space-3);
  }
  .checkbox-row {
    display: flex;
    align-items: flex-start;
    gap: var(--space-2);
    font-weight: 400;
  }
  .checkbox-row input[type="checkbox"] { width: auto; margin-block-start: 0.25rem; }
  .docs-qr-output { margin-block-start: var(--space-4); }
  .docs-actions { margin-block-start: var(--space-4); }
  .docs-source-box { margin-block-start: var(--space-4); }
}
`;
