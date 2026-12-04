import assert from "node:assert/strict";
import test from "node:test";

import { requestManualSync } from "../src/lib/queries.js";
import { PORTAL_REFRESH_JS } from "../src/assets.js";

test("manual sync uses the authenticated device-scoped RPC", async () => {
  const calls = [];
  const result = await requestManualSync(
    {
      rpc(name, args) {
        calls.push({ name, args });
        return Promise.resolve({ data: { state: "queued", deduplicated: false }, error: null });
      },
    },
    "device-1",
  );

  assert.deepEqual(calls, [{ name: "rpc_request_sync_v1", args: { p_device: "device-1" } }]);
  assert.deepEqual(result, { state: "queued", deduplicated: false });
});

test("manual sync surfaces RPC failures without exposing endpoint data", async () => {
  await assert.rejects(
    requestManualSync(
      {
        rpc() {
          return Promise.resolve({ data: null, error: { message: "request denied" } });
        },
      },
      "device-1",
    ),
    /request denied/,
  );
});

test("live refresh is same-origin, visibility-aware, and token-free", () => {
  assert.match(PORTAL_REFRESH_JS, /credentials: "same-origin"/);
  assert.match(PORTAL_REFRESH_JS, /visibilitychange/);
  assert.match(PORTAL_REFRESH_JS, /document\.hidden/);
  assert.match(PORTAL_REFRESH_JS, /Cache-Control|cache: "no-store"/);
  assert.doesNotMatch(PORTAL_REFRESH_JS, /access_token|refresh_token|service_role/i);
});
