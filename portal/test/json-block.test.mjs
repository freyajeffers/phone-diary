import assert from "node:assert/strict";
import test from "node:test";

import { jsonBlock } from "../src/views/primitives.js";

// R4-06: a JSON block must not be able to end its <script> element, be remark-etected as
// HTML, or split a JavaScript string literal. It must still parse back to the same value.
const payload = {
  tag: "</script><!-- & <b>",
  paragraph: "line\u2028separator\u2029end",
  nested: ["a<b", "c>d", "e&f"],
};

test("jsonBlock escapes the five characters that can break a script block", () => {
  const block = jsonBlock(payload);
  assert.doesNotMatch(block, /</);
  assert.doesNotMatch(block, />/);
  assert.doesNotMatch(block, /&/);
  assert.doesNotMatch(block, /\u2028|\u2029/);
  assert.match(block, /\\u003c/);
  assert.match(block, /\\u003e/);
  assert.match(block, /\\u0026/);
  assert.match(block, /\\u2028/);
  assert.match(block, /\\u2029/);
});

test("jsonBlock still parses back to the original value", () => {
  assert.deepEqual(JSON.parse(jsonBlock(payload)), payload);
});

test("jsonBlock leaves an ordinary value readable", () => {
  assert.equal(jsonBlock({ action: "passkey-signin", n: 3 }), '{"action":"passkey-signin","n":3}');
});
