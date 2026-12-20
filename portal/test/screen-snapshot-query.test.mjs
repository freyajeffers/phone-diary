import assert from "node:assert/strict";
import test from "node:test";

import { readScreenSnapshot } from "../src/lib/queries.js";

function clientFor(result) {
  const calls = [];
  return {
    calls,
    rpc(name, params) {
      calls.push({ name, params });
      return Promise.resolve(result);
    },
  };
}

test("readScreenSnapshot calls the device/event RPC and returns its payload", async () => {
  const payload = { event_id: "event-1", snapshot: { v: "pd.screen_snapshot.v1" } };
  const client = clientFor({ data: payload, error: null });

  const result = await readScreenSnapshot(client, "device-1", "event-1");

  assert.deepEqual(result, payload);
  assert.deepEqual(client.calls, [
    {
      name: "rpc_read_screen_snapshot_v1",
      params: { p_device: "device-1", p_event: "event-1" },
    },
  ]);
});

test("readScreenSnapshot preserves actionable RPC errors", async () => {
  const client = clientFor({
    data: null,
    error: { code: "PT404", message: "NOT_FOUND", details: "snapshot unavailable" },
  });

  await assert.rejects(
    () => readScreenSnapshot(client, "device-1", "event-1"),
    (error) =>
      error instanceof Error &&
      error.message.includes("rpc_read_screen_snapshot_v1") &&
      error.message.includes("device-1") &&
      error.message.includes("event-1") &&
      error.message.includes("NOT_FOUND") &&
      error.message.includes("snapshot unavailable") &&
      error.code === "PT404",
  );
});
