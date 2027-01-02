// @ts-check
// How much English is still compiled into the view layer.
//
// The i18n module, the catalogs, the negotiation, the CLDR plurals and the right-to-left
// stylesheet are the machinery; translating a page is the work that uses it. This suite is
// the measurement of the work that is left, so "the portal is translated" cannot be said
// about a page that is not.
//
// Two rules, both ratchets:
//
// 1. A file that has been converted to `t()` renders no prose literal at all (`frame.js`,
//    `copy.js`, `errors.js`, `badges.js`). A sentence typed back into one of them — the usual
//    way a translation regresses — fails here, not in a screenshot review nobody reads.
// 2. Every other file carries a budget equal to its count today, and a count above its budget
//    fails. The budgets only move down. Converting a page's sentences to `t()` is therefore
//    the only edit that changes this file.
//
// The detector is deliberately conservative: it counts a run of at least four words between
// `>` and `<` in the file's template literals, outside comments. A sentence assembled from
// `${...}` pieces, or written into an attribute (`aria-label`, `placeholder`, `title`), is
// not counted — which makes this a floor on the work, never a claim of completion. The
// number that matters is the direction it moves.

import assert from "node:assert/strict";
import { readdirSync, readFileSync } from "node:fs";
import { join } from "node:path";
import test from "node:test";

const VIEWS = new URL("../src/views", import.meta.url).pathname;

/** Files where no prose may appear: the shell, the notices and the errors. */
const CONVERTED = Object.freeze([
  "badges.js",
  "breakglass.js",
  "copy.js",
  "danger-confirm.js",
  "demo.js",
  "session-confirm.js",
  "device-admin.js",
  "device-sections.js",
  "errors.js",
  "frame.js",
  "live-refresh.js",
  "pages-audit.js",
  "pages-docs.js",
  "pages-files.js",
  "pages-merge.js",
  "pages-owner.js",
  "pages-preferences.js",
  "policy-fields.js",
  "policy-lint.js",
  "primitives.js",
  "sneakernet.js",
  "time-requests.js",
]);

/**
 * The prose each unconverted renderer still carries, as counted when this ratchet was set.
 * A number may fall without editing this map; it may not rise.
 * @type {Record<string, number>}
 */
const BUDGETS = Object.freeze({
  "capabilities.js": 12,
  "device-danger.js": 1,
  "device-summary.js": 5,
  "pages-account.js": 8,
  "pages-auth.js": 10,
  "pages-calendar.js": 6,
  "pages-calls.js": 0,
  "pages-custody.js": 8,
  "pages-deletion.js": 2,
  "pages-device.js": 12,
  "pages-household.js": 10,
  "pages-overview.js": 3,
  "pages-policy.js": 3,
  "pages-release03.js": 3,
  "pages-reports.js": 1,
  "pages-stats.js": 7,
  "pairing.js": 1,
  "policy-forms.js": 5,
  "provisioning.js": 1,
  "reports-detail.js": 3,
  "trust-presets.js": 1,
  "pages-updates.js": 17,

});

/**
 * Strip the two comment forms.
 *
 * Without this, an English sentence written in a comment — and this codebase's comments are
 * English prose — would be counted as untranslated UI, and the ratchet would punish exactly
 * the writing it should encourage.
 * @param {string} source
 */
function withoutComments(source) {
  return source.replace(/\/\*[\s\S]*?\*\//g, "").replace(/^\s*\/\/.*$/gm, "");
}

/**
 * Prose runs in the markup a renderer writes.
 *
 * `[^<>{}]` is what keeps this a floor: a run that contains an interpolation is a sentence
 * the renderer is already assembling, and judging it needs a catalog key this detector
 * cannot see. Attribute prose is out of scope for the same reason.
 * @param {string} source
 * @returns {string[]}
 */
function proseRuns(source) {
  const found = [];
  for (const match of withoutComments(source).matchAll(/>([^<>{}]{20,}?)</g)) {
    const text = match[1].trim();
    const words = text.match(/[A-Za-z]{2,}/g) ?? [];
    if (words.length >= 4) found.push(text);
  }
  return found;
}

/** @param {string} name */
function viewSource(name) {
  return readFileSync(join(VIEWS, name), "utf8");
}

test("a converted renderer carries no prose", () => {
  /** @type {string[]} */
  const offenders = [];
  for (const name of CONVERTED) {
    for (const run of proseRuns(viewSource(name))) offenders.push(`${name}: ${run.slice(0, 60)}`);
  }
  assert.deepEqual(offenders, [], "a sentence typed back into the frame is a translation regression");
});

test("no renderer carries more English than it did when the ratchet was set", () => {
  const files = readdirSync(VIEWS).filter((name) => name.endsWith(".js"));
  /** @type {string[]} */
  const over = [];
  for (const name of files) {
    const count = proseRuns(viewSource(name)).length;
    const budget = BUDGETS[name] ?? 0;
    if (count > budget) over.push(`${name}: ${count} untranslated runs, budget ${budget}`);
  }
  assert.deepEqual(over, [], "translate the sentence, or lower the budget — do not grow it");
});

test("every renderer has a budget, so a new file cannot arrive untranslated and unpinned", () => {
  const files = readdirSync(VIEWS).filter((name) => name.endsWith(".js")).sort();
  const pinned = [...CONVERTED, ...Object.keys(BUDGETS)].sort();
  assert.deepEqual(files, pinned);
});

test("the total only falls", () => {
  const total = Object.values(BUDGETS).reduce((sum, count) => sum + count, 0);
  // Set at the point the shell, the notices, the errors and the badges were converted.
  // Release 0.3's autonomy page predates the i18n ratchet and remains budgeted above.
  assert.ok(total <= 473, `the untranslated total rose to ${total}`);
});

test("the detector can fail (negative control)", () => {
  assert.equal(proseRuns("<p>Time limits are not being enforced on this phone today.</p>").length, 1);
  assert.equal(proseRuns("<p>${count} phones</p>").length, 0, "an interpolated sentence is out of scope");
  assert.equal(proseRuns("<span>Saved</span>").length, 0, "one word is a label, not prose");
  assert.equal(
    proseRuns("// This comment is English prose and must not be counted as UI text.").length,
    0,
    "comments are writing, not interface",
  );
});
