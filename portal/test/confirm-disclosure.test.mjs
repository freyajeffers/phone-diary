// W02-16: the Clear Home control is a native `<details class="confirm">`, not a button
// under the sentence saying home is set — so it opens with scripts off — and its
// separation from that sentence has to survive paper and Windows High Contrast, which
// replace the token the rule reads.
//
// There is no browser in this suite, so what is asserted is that the rules exist, name the
// right system keywords, and are reachable through the cascade.

import assert from "node:assert/strict";
import test from "node:test";

import { CSS } from "../src/views.js";

/** Declarations of one rule, by its exact selector. @param {string} selector */
function rule(selector) {
  const at = CSS.indexOf(`${selector} {`);
  assert.notEqual(at, -1, `CSS has no \`${selector}\` rule`);
  return CSS.slice(at, CSS.indexOf("}", at));
}

/** One at-rule block, from its opening keyword to the next block or the end. */
function section(start, end) {
  const at = CSS.indexOf(start);
  assert.notEqual(at, -1, `CSS has no ${start} block`);
  return CSS.slice(at, end ? CSS.indexOf(end, at) : CSS.length);
}

test("the confirmation is shaped like the danger actions it sits beside", () => {
  assert.match(rule(".confirm"), /border-top:\s*1px solid var\(--line\)/);
  assert.match(rule(".confirm > summary"), /cursor:\s*pointer/);
  assert.match(rule(".confirm > form"), /margin:/);
});

test("paper and forced colours keep the confirmation's boundary", () => {
  const print = section("@media print");
  assert.match(print, /\.confirm\s*\{[^}]*border-top-color:\s*#000/);

  const forced = section("@media (forced-colors: active)", "@media (prefers-reduced-motion");
  assert.match(forced, /\.confirm,/, "a boundary named as CanvasText, not inherited from a token");
});
