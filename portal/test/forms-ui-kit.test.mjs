// @ts-check
// W02-28: the zero-JavaScript form kit.
//
// Five controls on the policy and device pages are drawn entirely by the stylesheet, and
// every one of them is a real form control underneath: a radio group that looks like a
// row of chips, a checkbox that looks like a switch, a mirror that is the form's own
// state seen from the phone's side, a day bar whose night is the cells the renderer
// coloured, and a table that becomes a card on a phone. None of them can be checked by
// looking at a screenshot, and most of them cannot be checked by grepping for a class
// either — what makes a chip look chosen is a `:has(:checked)` rule in a particular
// layer, and what makes a table a card is a rule inside one particular media query.
//
// So these tests read the rendered page and the parsed stylesheet together: the markup
// says what the control is, the stylesheet says what draws it, and a control whose state
// is drawn by a rule that has gone missing fails here rather than in a browser.

import assert from "node:assert/strict";
import test from "node:test";

import { CSS, advancedPolicyPage, deviceControlsPage, devicePage, policyPage, requestsPage } from "../src/views.js";
import { APP_BUDGET_PRESETS, POLICY_COLLECTION_FORM_TOKENS } from "../src/lib/policy-editor.js";
import { PAUSE_PRESETS } from "../src/lib/portal-controls.js";

const family = { id: "f1", name: "Household" };
const device = {
  id: "d1",
  family_id: "f1",
  nickname: "Sam's phone",
  model: "Pixel 7a",
  policy_state: "active",
  last_seen_at: "2026-12-06T17:00:00Z",
};
const installedApps = [
  { package: "com.example.chat", label: "Chat" },
  { package: "com.example.game", label: "Game" },
];
const revision = (/** @type {any} */ body) => ({
  revision: 2,
  body,
  published_at: "2026-12-06T17:00:00Z",
  signing_key_id: "local-dev-1",
});

/** @param {any} body @param {Record<string, any>} [extra] */
function limits(body, extra = {}) {
  return policyPage({
    device,
    policy: { current_revision: 2 },
    revision: revision(body),
    family,
    email: "parent@example.com",
    csrf: "csrf",
    installedApps,
    ...extra,
  });
}

/** @param {any} body */
function advanced(body) {
  return advancedPolicyPage({
    device,
    policy: { current_revision: 2 },
    revision: revision(body),
    family,
    email: "parent@example.com",
    csrf: "csrf",
  });
}

function devicePageOf() {
  return devicePage({
    device,
    policy: { current_revision: 2 },
    revision: revision({ rules: { apps: [] } }),
    usageRows: [],
    commands: [],
    family,
    email: "parent@example.com",
    csrf: "csrf",
  });
}

/** CSS with comments removed, so a rule quoted in a comment cannot satisfy a test. @param {string} css */
function code(css) {
  return css.replace(/\/\*[\s\S]*?\*\//g, "");
}

/**
 * One complete block, from its opening text through the matching closing brace.
 *
 * @param {string} marker
 * @returns {{ head: string, body: string }}
 */
function block(marker) {
  const text = code(CSS);
  const at = text.indexOf(marker);
  assert.notEqual(at, -1, `the stylesheet has no block starting "${marker}"`);
  const open = text.indexOf("{", at);
  let depth = 0;
  for (let index = open; index < text.length; index += 1) {
    if (text[index] === "{") depth += 1;
    else if (text[index] === "}") {
      depth -= 1;
      if (depth === 0) return { head: text.slice(at, open).trim(), body: text.slice(open + 1, index) };
    }
  }
  return assert.fail(`the block starting "${marker}" is never closed`);
}

/**
 * One rule's own body, anchored to the start of a line so `.chip {` does not match
 * `.chip-exact {` or `.chips-row {`.
 *
 * @param {string} selector
 */
function declarations(selector) {
  return block(`\n  ${selector}`).body;
}

/** How many times a pattern matches. @param {string} html @param {RegExp} pattern */
function count(html, pattern) {
  return [...html.matchAll(pattern)].length;
}

// ---------------------------------------------------------------------------
// Chips
// ---------------------------------------------------------------------------

test("a daily budget is a row of chips, and the row still posts one form value", () => {
  // Half an hour is the middle preset, so this is the case where a wrong default is
  // visible: the page must open on 30m, not on the first chip.
  const html = limits({ rules: { apps: [{ package: "com.example.chat", daily_budget_seconds: 1800 }] } });
  assert.match(html, /<fieldset class="chips" aria-label="Minutes a day for Chat"/);

  for (const preset of APP_BUDGET_PRESETS) {
    assert.match(
      html,
      new RegExp(`<input type="radio" name="minutes_com_example_chat" value="${preset.value}"`),
      `${preset.label} is not offered`,
    );
  }
  // The five presets the plan names, in the order it names them, plus the escape hatch.
  assert.deepEqual(
    APP_BUDGET_PRESETS.map((preset) => preset.label),
    ["15m", "30m", "1h", "Unlimited", "Blocked"],
  );
  assert.match(html, /name="minutes_com_example_chat" value="30" checked/);
  // Exactly one chip is chosen: two checked radios in one group is a form that posts
  // whichever the browser feels like, and no chip at all posts nothing.
  assert.equal(count(html, /name="minutes_com_example_chat"[^>]* checked/g), 1);
  // The number box the chips replace is gone from this row; the only number left is the
  // one Exact reveals, and it belongs to a different field.
  assert.doesNotMatch(html, /<input name="minutes_com_example_chat" type="number"/);
});

test("an app with no limit opens on Unlimited, not on an invented hour", () => {
  // The policy has a row for one app and no rule for the other. A page that showed 1h
  // selected beside an app with no limit would be arguing with the document it edits —
  // and ticking the row would then publish a limit nobody chose.
  const html = limits({ rules: { apps: [{ package: "com.example.chat", daily_budget_seconds: 1800 }] } });
  assert.match(html, /name="minutes_com_example_game" value="unlimited" checked/);
  assert.doesNotMatch(html, /name="minutes_com_example_game" value="60" checked/);
});

test("a budget that is not a preset reopens on Exact with the number kept", () => {
  // 2700 seconds is forty-five minutes: no chip means that, so the Exact chip carries it.
  const html = limits({ rules: { apps: [{ package: "com.example.chat", daily_budget_seconds: 2700 }] } });
  assert.match(html, /name="minutes_com_example_chat" value="exact" checked/);
  assert.match(html, /name="minutes_exact_com_example_chat"[^>]*value="45"/);
});

test("the chip's chosen state is drawn by :has(:checked), and its input is still focusable", () => {
  const chip = declarations(".chip {");
  // 44px is the thumb floor the rest of the portal uses, and the chip is the target.
  assert.match(chip, /min-height:\s*44px/);
  assert.match(chip, /border-radius:\s*var\(--radius-pill\)/);

  // Hidden with opacity, never display: none — a display: none radio is off the tab
  // order and out of the accessibility tree, which leaves a picture of a control.
  const input = declarations(".chip > input {");
  assert.match(input, /opacity:\s*0/);
  assert.match(input, /position:\s*absolute/);
  assert.doesNotMatch(input, /display:\s*none/);

  const chosen = declarations(".chip:has(> input:checked) {");
  assert.match(chosen, /background:\s*var\(--accent-soft\)/);
  assert.match(chosen, /color:\s*var\(--on-accent-soft\)/);

  // The label carries the focus ring, because the input it belongs to is invisible.
  const ring = declarations(".chip:has(> input:focus-visible) {");
  assert.match(ring, /outline:\s*2px solid var\(--accent\)/);
  assert.match(ring, /box-shadow:\s*0 0 0 2px var\(--focus-inner\)/);

  // The Exact box is in the group and only drawn while its chip is chosen.
  assert.match(code(CSS), /\.chips:has\(input\[value="exact"\]:checked\) \.chip-exact \{ display: inline-flex/);
  assert.match(declarations(".chip-exact {"), /display:\s*none/);
});

test("disabled chips and switches keep their native state visible", () => {
  // A disabled native input is still the source of truth. The label/track must make that
  // state legible without replacing the input or hiding a checked state behind a script.
  for (const selector of [".chip:has(> input:disabled) {", ".switch:has(> input:disabled) {"]) {
    const disabled = declarations(selector);
    assert.match(disabled, /cursor:\s*not-allowed/);
    assert.match(disabled, /opacity:\s*\.6/);
  }
});

test("the pause control is the same chips, and still posts one pause_minutes", () => {
  const html = deviceControlsPage({
    device,
    policy: { current_revision: 2 },
    revision: revision({ rules: { apps: [] } }),
    commands: [],
    family,
    csrf: "csrf",
  });
  // A fieldset keeps the id the e2e locates the control by, and the radio keeps the name
  // the route reads: the control changed shape, not its contract.
  assert.match(html, /<fieldset class="chips" id="pause_minutes">/);
  for (const preset of PAUSE_PRESETS) {
    assert.match(html, new RegExp(`<input type="radio" name="pause_minutes" value="${preset.value}"`));
    assert.match(html, new RegExp(`>${preset.short}</span>`), `${preset.label} has no chip word`);
  }
  assert.match(html, /name="pause_minutes" value="60" checked/);
  assert.equal(count(html, /name="pause_minutes"[^>]* checked/g), 1);
});

// ---------------------------------------------------------------------------
// Switches and the child-phone mirror
// ---------------------------------------------------------------------------

test("every collection category is a switch, and each switch has a mirror line", () => {
  const html = advanced({ rules: { collection: { required: ["usage", "location"] } } });
  const tokens = Object.values(POLICY_COLLECTION_FORM_TOKENS);
  const total = tokens.length;

  assert.equal(count(html, /<label class="switch">/g), total, `${total} categories, ${total} switches`);
  assert.equal(count(html, /class="switch-track"/g), total, "every switch draws its own track");
  // The checkbox is the control; the track is the picture of it.
  for (const token of tokens) {
    assert.match(html, new RegExp(`<input type="checkbox" name="require_category" value="${token}"`));
    assert.match(html, new RegExp(`<li data-mirror="${token}">`), `${token} has no mirror line`);
  }

  // A mirror line is drawn by a :has() rule naming the input it mirrors, generated from
  // the same table — so the two cannot name different things.
  for (const token of tokens) {
    assert.match(
      code(CSS),
      new RegExp(`\\.collection-editor:has\\(input\\[value="${token}"\\]:checked\\) \\.mirror \\[data-mirror="${token}"\\] \\{ display: flex; \\}`),
      `${token} is mirrored by nothing`,
    );
  }
  // With nothing switched on, the card says so instead of being an empty box.
  assert.match(html, /<li class="mirror-none">Nothing yet\./);
  assert.match(code(CSS), /\.mirror \.mirror-none \{ display: flex/);

  const track = declarations(".switch-track {");
  assert.match(track, /border-radius:\s*var\(--radius-pill\)/);
  assert.match(declarations(".switch {"), /min-height:\s*44px/);
  assert.match(declarations(".switch:has(> input:checked) .switch-track {"), /background:\s*var\(--accent\)/);
});

test("the mirror is the phone's side of the same facts, not a second copy", () => {
  const html = advanced({ rules: { collection: { required: [] } } });
  const mirror = html.slice(html.indexOf('<aside class="mirror"'), html.indexOf("</aside>"));
  // Every line is the phone's own sentence about the same fact, and none of them is the
  // switch's label repeated: a card that said "App usage" twice would be a card of nothing.
  const labels = [...html.matchAll(/<label class="switch">[\s\S]*?<span>([^<]+)<\/span>\s*<\/label>/g)]
    .map((match) => match[1]);
  const categories = Object.keys(POLICY_COLLECTION_FORM_TOKENS).length;
  assert.equal(labels.length, categories, `the switches name ${categories} categories`);
  for (const label of labels) {
    assert.ok(!mirror.includes(`>${label}<`), `the mirror repeats the switch's label "${label}"`);
  }
  assert.equal(count(mirror, /data-mirror="/g), categories, "every category has a line in the mirror");
  // The card is a labelled region, so a screen reader says what it is before reading it.
  // "The phone", not "her phone": the portal is sold to any household.
  assert.match(html, /<aside class="mirror" aria-labelledby="mirror-heading">/);
  assert.match(html, /<h3 id="mirror-heading">On the phone<\/h3>/);
});

// ---------------------------------------------------------------------------
// The bedtime bar
// ---------------------------------------------------------------------------

/** The night cells of the first bedtime bar on a page. @param {string} html */
function nightCells(html) {
  const figure = html.match(/<div class="bedtime-bar"[^>]*>([\s\S]*?)<\/div>/)?.[1] ?? "";
  return count(figure, /class="night"/g);
}

test("the bedtime bar is a day, and the night is the hours inside the window", () => {
  // 21:00 to 07:00 is ten hours and crosses midnight: the case the old two-number form
  // made a reader work out for herself.
  const overnight = advanced({ device_owner: { bedtime: { start: "21:00", end: "07:00" } } });
  assert.match(overnight, /<div class="bedtime-bar" aria-hidden="true">/);
  assert.equal(count(overnight.match(/<div class="bedtime-bar"[^>]*>([\s\S]*?)<\/div>/)?.[1] ?? "", /<span/g), 24);
  assert.equal(nightCells(overnight), 10, "21:00 to 07:00 shades ten hours");

  // Half past nine to half past six is nine hours, and the bar shades the hours whose own
  // start is inside the window — 22:00 through 06:00 — because an hour is the resolution
  // a bar this wide can carry honestly. The sentence below it has the exact minutes.
  const offset = advanced({ device_owner: { bedtime: { start: "21:30", end: "06:30" } } });
  assert.equal(nightCells(offset), 9, "21:30 to 06:30 starts nine hours inside the window");

  // No window, no bar: a figure of an empty day would be a control the parent cannot set.
  const none = advanced({ device_owner: {} });
  assert.doesNotMatch(none, /bedtime-bar/);

  // The coloured cells repeat the sentence beside them, so only the decorative bar is
  // hidden; the semantic hour list supplies an accessible equivalent for every segment.
  assert.match(overnight, /<figure class="bedtime-figure" aria-describedby="bedtime-window">/);
  assert.match(overnight, /Bedtime runs from 21:00 to 07:00, crossing midnight — 10 hours\./);
});

test("the bar is painted by the stylesheet, one cell per hour", () => {
  assert.match(declarations(".bedtime-bar {"), /grid-template-columns:\s*repeat\(24, minmax\(0, 1fr\)\)/);
  assert.match(declarations(".bedtime-bar > span.night {"), /background:\s*var\(--accent\)/);
  // The bar is a ruler of the theme's own hairline, not a shadowed widget.
  assert.match(declarations(".bedtime-bar {"), /background:\s*var\(--line\)/);
});

test("the bedtime figure gives each visual hour a semantic text equivalent", () => {
  const html = advanced({ device_owner: { bedtime: { start: "21:00", end: "07:00" } } });
  assert.match(html, /<figure class="bedtime-figure" aria-describedby="bedtime-window">/);
  assert.match(html, /<div class="bedtime-bar" aria-hidden="true">/);
  const schedule = html.match(/<ol class="sr-only" aria-label="Bedtime hours">([\s\S]*?)<\/ol>/)?.[1] ?? "";
  assert.equal(count(schedule, /<li>/g), 24, "the text schedule covers the full day");
  assert.match(schedule, /00:00–01:00: bedtime/);
  assert.match(schedule, /06:00–07:00: bedtime/);
  assert.match(schedule, /07:00–08:00: daytime/);
  assert.match(schedule, /21:00–22:00: bedtime/);
});

// ---------------------------------------------------------------------------
// The sticky policy footer
// ---------------------------------------------------------------------------

test("publish follows the parent down the page, inside the form it publishes", () => {
  const limitsPageHtml = limits({ rules: { apps: [{ package: "com.example.chat", daily_budget_seconds: 1800 }] } });
  const advancedPageHtml = advanced({ rules: {} });
  for (const [name, html] of [["limits", limitsPageHtml], ["advanced", advancedPageHtml]]) {
    const at = html.indexOf('<div class="row policy-actions">');
    assert.ok(at > 0, `${name}: the publish row is not sticky`);
    // It stays in the form: a fixed bar would be outside the document flow and could not
    // submit anything.
    assert.ok(html.lastIndexOf("<form", at) > html.lastIndexOf("</form>", at), `${name}: the row left the form`);
    assert.match(html.slice(at), /<button type="submit">Publish/, `${name}: the sticky row holds the submit`);
  }

  const sticky = declarations(".policy-actions {");
  assert.match(sticky, /position:\s*sticky/);
  assert.match(sticky, /bottom:\s*0/);
  // Opaque, because it scrolls over rows of numbers.
  assert.match(sticky, /background:\s*var\(--bg\)/);
  assert.match(sticky, /border-top:\s*1px solid var\(--card-edge\)/);
  assert.match(sticky, /padding-bottom:\s*calc\(\.6rem \+ env\(safe-area-inset-bottom, 0px\)\)/);

  // A browser without sticky positioning must leave the action row in normal flow rather
  // than making an unsupported overlay that can cover the last field.
  const fallback = block("@supports not (position: sticky)");
  assert.match(fallback.body, /\.policy-actions \{ position:\s*static; \}/);

  // Focused controls also need the phone's bottom inset included in the landing reserve.
  assert.match(declarations("html {"), /scroll-padding-bottom:\s*calc\(5\.5rem \+ env\(safe-area-inset-bottom, 0px\)\)/);
});

// ---------------------------------------------------------------------------
// Tables on a phone
// ---------------------------------------------------------------------------

test("a phone turns the tables into cards labelled by their own headers", () => {
  const html = limits({ rules: { apps: [{ package: "com.example.chat", daily_budget_seconds: 1800 }] } });
  assert.match(html, /<table class="table-cards">/);
  // Every cell that has a heading carries it, or the card would lose a column's meaning.
  const cellCount = count(html, /<td[ >]/g);
  const labelled = count(html, /<td data-label="/g);
  assert.equal(labelled, cellCount, `${cellCount - labelled} cells have no mobile label`);
  for (const label of ["Include", "App", "Minutes per day"]) {
    assert.match(html, new RegExp(`data-label="${label}"`));
    assert.match(html, new RegExp(`<th scope="col">${label}</th>`));
  }

  // The requests table is the other six-column one, and it opts in the same way.
  const requests = requestsPage({
    family,
    devices: [device],
    commands: [{ id: "c1", device_id: "d1", kind: "pause", state: "pending", issued_at: "2026-12-06T17:00:00Z" }],
    email: "parent@example.com",
    csrf: "csrf",
  });
  assert.match(requests, /<table class="table-cards">/);
  assert.equal(count(requests, /<td[ >]/g), count(requests, /<td data-label="/g));
  for (const label of ["Device", "Command", "State", "Issued"]) {
    assert.match(requests, new RegExp(`<th scope="col">${label}</th>`));
  }
});

test("the card transform is a narrow-screen query, and print keeps the table", () => {
  const narrow = block("@media screen and (max-width: 40rem)");
  // Headers stay in the accessibility tree: the card view clips them visually instead of
  // removing them with display:none, so scope-based relationships remain available.
  assert.match(narrow.body, /\.table-cards thead \{ position: absolute/);
  assert.doesNotMatch(narrow.body, /\.table-cards thead \{ display: none/);
  assert.match(narrow.body, /clip-path: inset\(50%\)/);
  assert.match(narrow.body, /\.table-cards tbody, \.table-cards tr, \.table-cards th, \.table-cards td \{ display: block/);
  assert.match(narrow.body, /\.table-cards td::before \{ content: attr\(data-label\)/);
  assert.match(narrow.body, /\.table-cards \{ display: block; overflow-x: visible; white-space: normal/);
  // A cell with no label spans the card rather than showing an empty label column.
  assert.match(narrow.body, /\.table-cards td:not\(\[data-label\]\)::before \{ content: none/);
  // The block is screen-only: a printed page is a table at any window width. The plain
  // width query above it holds the sideways-scroll fallback and no transform at all, so
  // a print preview never becomes a stack of cards.
  assert.doesNotMatch(block("@media (max-width: 40rem)").body, /\.table-cards/);
});

// ---------------------------------------------------------------------------
// Forced colours
// ---------------------------------------------------------------------------

test("a wide child cannot push the page sideways on a phone", () => {
  // Every one of these was measured at 360px on the advanced page: a select sized by its
  // longest option ("Hybrid native suspension with visible fallback") is 393px wide, and
  // nothing inside a smaller column can clamp it unless each ancestor is allowed to be
  // narrower than its contents. The page scrolled 51px before these rules existed.
  assert.match(declarations("fieldset {"), /min-width:\s*0/);
  const controls = declarations("input, textarea, select, button {");
  assert.match(controls, /min-width:\s*0/);
  assert.match(controls, /max-width:\s*100%/);
  // A grid track's automatic minimum is its largest child's min-content width, so a
  // `.stack` column has to be given a zero floor explicitly.
  assert.match(declarations(".stack {"), /grid-template-columns:\s*minmax\(0, 1fr\)/);
  assert.match(declarations("form.stack {"), /grid-template-columns:\s*minmax\(0, 1fr\)/);
  // A badge whose label is a sentence — "Waiting for this phone to check in" — wrapped
  // nothing at 360px and pushed the device page 80px sideways.
  assert.match(declarations(".badge-label {"), /white-space:\s*normal/);
  assert.doesNotMatch(declarations(".badge {"), /white-space:\s*nowrap/);
});

test("with colour taken away, the chosen chip and the closed switch are still distinguishable", () => {
  const forced = block("@media (forced-colors: active)").body;
  // The state is a background, and a background is the first thing forced colours
  // replaces: without these rules a checked chip and an unchecked chip are the same box.
  assert.match(forced, /\.chip:has\(> input:checked\) \{ background: Highlight; color: HighlightText/);
  assert.match(forced, /\.switch:has\(> input:checked\) \.switch-track \{ background: Highlight/);
  assert.match(forced, /\.bedtime-bar > span\.night \{ background: Highlight/);
  assert.match(forced, /\.chip, \.switch-track, \.mirror, \.bedtime-bar/);
});
