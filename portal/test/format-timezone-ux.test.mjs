import assert from "node:assert/strict";
import test from "node:test";

import { formatToParts } from "../src/lib/format.js";

test("formatToParts names the same instant in each requested timezone", () => {
  const options = {
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    hour12: false,
  };
  const instant = "2026-12-05T20:02:00Z";

  assert.deepEqual(formatToParts(instant, options, "Asia/Tokyo"), {
    month: "12",
    literal: ":",
    day: "06",
    year: "2026",
    hour: "05",
    minute: "02",
  });
  assert.deepEqual(formatToParts(instant, options, "America/New_York"), {
    month: "12",
    literal: ":",
    day: "05",
    year: "2026",
    hour: "15",
    minute: "02",
  });
});

test("formatToParts uses UTC rather than the host timezone for an invalid or missing zone", () => {
  const instant = "2026-12-05T20:02:00Z";
  const options = { year: "numeric", month: "2-digit", day: "2-digit" };
  assert.deepEqual(formatToParts(instant, options, "Not/AZone"), formatToParts(instant, options, "UTC"));
  assert.deepEqual(formatToParts(instant, options), formatToParts(instant, options, "UTC"));
});
