// W02-16: the Device Owner command is retyped on another computer, from a page read on
// this one, so it is a `<pre class="command" tabindex="0">` rather than a `<code>` in a
// paragraph. The box scrolls instead of wrapping — a shell command broken across lines is
// a command that runs wrong — and it takes focus, because WCAG 2.1.1 asks that a region
// which scrolls be reachable by a keyboard. The ring that says where the keyboard is has
// to survive Windows High Contrast, which replaces the accent token with system colours.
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

test("a command scrolls instead of wrapping, in a face a command is read in", () => {
  const command = rule("pre.command");
  assert.match(command, /overflow:\s*auto\b/);
  assert.match(command, /white-space:\s*pre\b/, "wrapping a shell command changes what it runs");
  // The face comes from the mono token, and that token is a monospace stack: a command set
  // in a proportional face loses the column alignment that makes it readable.
  assert.match(command, /font-family:\s*var\(--font-mono\)/);
  assert.match(CSS, /--font-mono:[^;]*monospace/);
});

test("a long ADB log stays inside a bounded, two-axis scroll box", () => {
  const command = rule("pre.command");
  assert.match(command, /overflow:\s*auto\b/, "both long lines and long streams scroll inside the log");
  assert.match(command, /max-height:\s*20rem\b/, "the log cannot stretch the page indefinitely");
  assert.match(command, /white-space:\s*pre\b/, "log line formatting remains intact");
});

test("the command box scrolls itself instead of widening the page", () => {
  const command = rule("pre.command");
  // The failure mode this pins: a flex or grid parent gives a child an automatic minimum
  // of its min-content width, which for `white-space: pre` is the whole command on one
  // line, so the scroll box would push the page sideways at 320px instead of scrolling
  // inside itself. Measured in Chromium at 320px today: the document is 320px wide and the
  // box holds 646px of content in 291px — this is the rule that keeps that true when the
  // element moves into a panel that lays its children out as tracks.
  assert.match(command, /min-width:\s*0/);
  assert.match(command, /max-width:\s*100%/);
});

test("a box that scrolls is reachable and visible from the keyboard", () => {
  const rings = CSS.split("}").filter((block) => block.includes("pre.command:focus-visible"));
  assert.equal(rings.length, 2, "one ring for the page, one for forced colours");
  assert.match(rings[0], /outline:\s*2px solid var\(--accent\)/);
  assert.ok(
    rings.some((ring) => /outline:\s*2px solid Highlight/.test(ring)),
    "High Contrast drops the accent, so the ring has to be named as Highlight",
  );
});

test("paper prints the command as ink, not as a theme surface", () => {
  const print = section("@media print");
  assert.match(print, /pre\.command\s*\{[^}]*background:\s*#fff/);
  assert.match(print, /pre\.command\s*\{[^}]*border-color:\s*#000/);

  const forced = section("@media (forced-colors: active)", "@media (prefers-reduced-motion");
  assert.match(forced, /pre\.command/, "the scroll box keeps a visible edge without colour");
});
