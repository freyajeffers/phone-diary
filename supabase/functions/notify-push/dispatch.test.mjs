import assert from "node:assert/strict";
import test from "node:test";
import { classifyPushOutcome, preflightTarget } from "./dispatch.js";

test("preflight passes a public endpoint and refuses a private one", () => {
  assert.deepEqual(preflightTarget("https://push.example.org/up/device"), { ok: true, detail: "" });

  for (const endpoint of [
    "http://push.example.org/x",
    "https://169.254.169.254/latest/meta-data/",
    "https://10.0.0.1/path",
    "https://localhost/path",
  ]) {
    const verdict = preflightTarget(endpoint);
    assert.equal(verdict.ok, false, `${endpoint} must not be contacted`);
    assert.match(verdict.detail, /unsupported push endpoint/i);
  }
});

test("a delivery with failed outcome persistence is retriable, not sent", () => {
  const result = classifyPushOutcome({
    deviceId: "device-1",
    delivery: { ok: true, status: 204, detail: "delivered" },
    outcome: null,
    outcomeError: new Error("database unavailable"),
  });

  assert.deepEqual(result, {
    sent: 0,
    failed: 0,
    persistenceFailed: 1,
    error: {
      device_id: "device-1",
      status: 0,
      detail: "outcome_persistence_failed",
      disabled: false,
    },
  });
});

test("a successful delivery with persisted outcome counts as sent", () => {
  assert.deepEqual(
    classifyPushOutcome({
      deviceId: "device-2",
      delivery: { ok: true, status: 201, detail: "delivered" },
      outcome: { status: "recorded" },
      outcomeError: null,
    }),
    { sent: 1, failed: 0, persistenceFailed: 0, error: null },
  );
});

test("a failed delivery preserves the persisted disabled status", () => {
  assert.deepEqual(
    classifyPushOutcome({
      deviceId: "device-3",
      delivery: { ok: false, status: 410, detail: "HTTP 410" },
      outcome: { status: "disabled" },
      outcomeError: null,
    }),
    {
      sent: 0,
      failed: 1,
      persistenceFailed: 0,
      error: {
        device_id: "device-3",
        status: 410,
        detail: "HTTP 410",
        disabled: true,
      },
    },
  );
});
