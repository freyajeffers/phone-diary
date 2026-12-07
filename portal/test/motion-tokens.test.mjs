// @ts-check
// W02-34: the portal's motion, measured.
//
// The portal is a server-rendered page a parent reads; it is not an app that performs. What
// motion it has is one thing: an answer to something the parent just did, fading in. That is
// a design claim, so it is testable — the sheet must have exactly one animation, its frames
// may only change opacity (a slide or a scale is the part of motion a vestibular disorder
// reacts to), and every duration must come from one of the three tokens rather than being
// typed at a rule.
//
// The reduced-motion half is the one that matters most: a reader who asked the platform for
// stillness must get the end state, not a 1ms animation that still schedules work. The
// stylesheet zeroes the tokens and keeps the universal !important rule as a second belt, and
// both are asserted here.

import assert from "node:assert/strict";
import test from "node:test";

import { CSS } from "../src/views.js";

/** CSS with comments removed, so a rule quoted in a comment cannot satisfy a test. @param {string} css */
function code(css) {
  return css.replace(/\/\*[\s\S]*?\*\//g, "");
}

const sheet = code(CSS);

/** Every declaration of [property] in the sheet, as `selector-ish :: value` strings. @param {string} property */
function declarations(property) {
  const found = [];
  const pattern = new RegExp(`(?:^|[;{])\\s*${property}\\s*:\\s*([^;}]+)`, "gi");
  for (const match of sheet.matchAll(pattern)) found.push(match[1].trim());
  return found;
}

/** The body of every `@keyframes <name> { ... }` block, by brace matching. @returns {Map<string, string>} */
function keyframes() {
  const blocks = new Map();
  const opener = /@keyframes\s+([\w-]+)\s*\{/g;
  for (const match of sheet.matchAll(opener)) {
    const start = match.index + match[0].length;
    let depth = 1;
    let index = start;
    while (index < sheet.length && depth > 0) {
      if (sheet[index] === "{") depth += 1;
      if (sheet[index] === "}") depth -= 1;
      index += 1;
    }
    blocks.set(match[1], sheet.slice(start, index - 1));
  }
  return blocks;
}

test("the three lengths are the plan's, and they are named", () => {
  assert.match(sheet, /--motion-fast:\s*120ms;/);
  assert.match(sheet, /--motion-base:\s*200ms;/);
  assert.match(sheet, /--motion-slow:\s*280ms;/);
  assert.match(sheet, /--motion-ease:\s*cubic-bezier\(/);
});

test("every duration in the sheet comes from a motion token", () => {
  // The transitions are written as one `transition:` shorthand inside the hover/focus rules,
  // so the durations are read from there and each must name a token. A literal duration in
  // that shorthand is a duration somebody chose at the rule.
  const transitions = declarations("transition").filter((value) => !value.includes("!important"));
  assert.ok(transitions.length > 0, "the portal should answer a pointer with a transition");
  for (const value of transitions) {
    const durations = value.match(/\d*\.?\d+m?s/g) ?? [];
    assert.deepEqual(
      durations,
      [],
      `a duration was typed at the rule instead of taken from a token: ${value}`,
    );
    assert.match(value, /var\(--motion-(fast|base|slow)\)/);
  }
  // The one exception is the reduced-motion rule, which overrides everything with !important
  // and is asserted separately below.
  assert.match(sheet, /prefers-reduced-motion: reduce/);
  assert.match(sheet, /transition-duration:\s*\.01ms\s*!important;/);
  assert.match(sheet, /animation-duration:\s*\.01ms\s*!important;/);
});

test("a transition is a reply to a pointer, never to a palette change", () => {
  // Declared on the hover/focus rules rather than on the resting control: a base-rule
  // transition would animate every colour the page repaints when the theme changes, which is
  // both a wash of interpolated ink and — measured halfway through — a contrast failure.
  const motionQuery = sheet.slice(sheet.indexOf("@media (prefers-reduced-motion: no-preference)"));
  const block = motionQuery.slice(0, motionQuery.indexOf("\n  }") + 4);
  assert.match(block, /a:hover, button:hover/);
  assert.match(block, /a:focus-visible/);
  // And it must not be declared on the bare selectors outside a hover/focus rule.
  assert.doesNotMatch(
    sheet,
    /(^|[};])\s*(a|button|input|select|textarea|summary|\\.chip)\\s*\\{[^}]*transition:/,
  );
});

test("the animation shorthand takes its length from a token too", () => {
  const shorthands = declarations("animation").filter((value) => !value.includes("!important"));
  assert.equal(shorthands.length, 1, "the portal has exactly one animation");
  assert.match(shorthands[0], /var\(--motion-base\)/);
  assert.match(shorthands[0], /var\(--motion-ease\)/);
});

test("the one animation is an opacity fade, not a movement", () => {
  const blocks = keyframes();
  assert.deepEqual([...blocks.keys()], ["pd-calm-in"]);
  const frames = blocks.get("pd-calm-in") ?? "";
  assert.match(frames, /opacity:\s*0/);
  assert.match(frames, /opacity:\s*1/);
  for (const forbidden of ["transform", "translate", "scale", "rotate", "top:", "left:", "background-position"]) {
    assert.ok(
      !frames.includes(forbidden),
      `a calm appearance must not ${forbidden}: opacity only`,
    );
  }
});

test("a shimmer is not in the vocabulary", () => {
  assert.ok(!sheet.toLowerCase().includes("shimmer"), "a shimmer is a moving light, not a placeholder");
  assert.ok(!/@keyframes[^{]*\{[^}]*background-position/s.test(sheet), "no sweeping gradient");
});

test("a reader who asked for stillness gets the end state, not a short animation", () => {
  const reduced = sheet.slice(sheet.indexOf("prefers-reduced-motion: reduce"));
  assert.match(
    reduced,
    /:root\s*\{\s*--motion-fast:\s*\.01ms;\s*--motion-base:\s*\.01ms;\s*--motion-slow:\s*\.01ms;\s*\}/,
    "the tokens themselves must collapse, so a component using one cannot keep its length",
  );
  // Both belts: the token and the universal rule that catches a literal duration nobody
  // routed through a token.
  assert.match(reduced, /\*,\s*\*::before,\s*\*::after\s*\{/);
  assert.match(reduced, /animation-iteration-count:\s*1\s*!important;/);
  assert.match(reduced, /scroll-behavior:\s*auto\s*!important;/);
});
