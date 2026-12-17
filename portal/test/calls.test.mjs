import assert from "node:assert/strict";
import test from "node:test";
import { callLog } from "../src/lib/queries.js";
import { callsPage } from "../src/views.js";

const family = { id: "fam1", name: "Household" };
const device = { id: "dev1", nickname: "Child phone", timezone: "America/Los_Angeles" };

test("callLog uses the audited paginated RPC shape", async () => {
  const calls = [];
  const client = { rpc: async (...args) => { calls.push(args); return { data: { results: [], total: 0 }, error: null }; } };
  const result = await callLog(client, device.id, 25, 50);
  assert.deepEqual(result, { results: [], total: 0 });
  assert.deepEqual(calls, [["rpc_call_log_v1", { p_device: "dev1", p_limit: 25, p_offset: 50 }]]);
});

test("calls page is local-time, accessible, and zero-JS paginated", () => {
  const html = callsPage({
    family,
    device,
    total: 26,
    page: 1,
    rows: [{ observed_at: "2026-12-06T18:00:00Z", call_type: "outgoing", number: "peer:hash", duration_seconds: 125 }],
  });
  assert.match(html, /Dec 6, 2026, 10:00 AM/);
  assert.match(html, /aria-label="2 minutes"/);
  assert.match(html, /href="\/f\/fam1\/devices\/dev1\/calls\?page=2"/);
  assert.match(html, /class="pill call-type call-outgoing"/);
  assert.doesNotMatch(html, /<script/i);
});

test("empty calls page provides a status message", () => {
  const html = callsPage({ family, device, rows: [], total: 0 });
  assert.match(html, /No call records have been reported yet/);
  assert.match(html, /role="status"/);
});
