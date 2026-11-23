import assert from "node:assert/strict";
import test from "node:test";

import { duration } from "../src/lib/format.js";

// The bug this file exists for: 86 370 seconds rendered as "24h 60m", because the
// remainder was rounded on its own while the hour stayed put. A parent reading that
// concludes the app is broken.
test("a minute never overflows into sixty", () => {
  assert.equal(duration(86370), "23h 59m");
  assert.equal(duration(3570), "59m");
  assert.equal(duration(3599), "59m");
});

test("past a day it says days, not hours", () => {
  assert.equal(duration(86400), "1d 0h");
  assert.equal(duration(90000), "1d 1h");
  assert.equal(duration(86399), "23h 59m");
});

test("usage is floored, never overstated", () => {
  assert.equal(duration(0), "0m");
  assert.equal(duration(59), "0m");
  assert.equal(duration(-5), "0m");
  assert.equal(duration(3600), "1h 0m");
});
