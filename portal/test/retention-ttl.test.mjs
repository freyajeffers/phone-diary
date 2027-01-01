import test from "node:test";
import assert from "node:assert/strict";
import { captureSection } from "../src/views/device-sections.js";

test("captureSection renders configurable snapshot TTL and screenshot TTL (capped at 72h)", () => {
  const html = captureSection(
    { id: "dev-1", nickname: "Phone" },
    { id: "fam-1" },
    "csrf-1",
    { retention_days: 14, snapshot_ttl_hours: 168, screenshot_ttl_hours: 24, blocked: [] },
    [],
    false,
  );
  assert.match(html, /name="snapshot_ttl_hours"/);
  assert.match(html, /<option value="168" selected>/);
  assert.match(html, /name="screenshot_ttl_hours"/);
  assert.match(html, /<option value="24" selected>/);
  // Screenshot TTL must never offer a value above 72 hours.
  const screenshotSelect = html.match(/<select name="screenshot_ttl_hours">([\s\S]*?)<\/select>/)?.[1] ?? "";
  const optionValues = [...screenshotSelect.matchAll(/value="(\d+)"/g)].map((m) => Number(m[1]));
  assert.ok(optionValues.length > 0);
  assert.ok(Math.max(...optionValues) <= 72, `max screenshot TTL was ${Math.max(...optionValues)}`);
});
