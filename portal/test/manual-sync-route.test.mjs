import assert from "node:assert/strict";
import test from "node:test";

process.env.PORTAL_SUPABASE_URL = process.env.PORTAL_SUPABASE_URL || "http://127.0.0.1:54321";
process.env.PORTAL_SUPABASE_ANON_KEY = process.env.PORTAL_SUPABASE_ANON_KEY || "test-anon-key";

const { Hono } = await import("hono");
const { postDeviceSync } = await import("../src/routes/commands.js");

const FAMILY = "family-1";
const DEVICE = "device-1";

function fakeClient({ enrollmentState = "active", syncError = null } = {}) {
  const rpcCalls = [];
  const client = {
    rpcCalls,
    from() {
      const chain = {
        select: () => chain,
        eq: () => chain,
        maybeSingle: async () => ({
          data: { id: DEVICE, family_id: FAMILY, nickname: "Phone", enrollment_state: enrollmentState },
          error: null,
        }),
      };
      return chain;
    },
    async rpc(name, args) {
      rpcCalls.push({ name, args });
      if (syncError) return { data: null, error: syncError };
      return { data: { state: "queued", deduplicated: false }, error: null };
    },
  };
  return client;
}

function appFor(client) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("client", client);
    c.set("family", { id: FAMILY, name: "Family" });
    c.set("session", { email: "parent@example.test" });
    await next();
  });
  app.post("/f/:familyId/devices/:deviceId/sync", postDeviceSync);
  return app;
}

const postSync = (app) => app.request(`/f/${FAMILY}/devices/${DEVICE}/sync`, { method: "POST" });

// The sync panel is no longer rendered for a removed phone, but a tab opened
// before the removal still holds the form. Posting it reached
// rpc_request_sync_v1, which refuses a non-active device with `PT409
// CONFLICT_STATE`, and the parent was told the generic "could not be queued …
// try again" sentence for an action that can never succeed.
test("a removed phone's sync POST is refused with a sentence that is true, without calling the RPC", async () => {
  const client = fakeClient({ enrollmentState: "revoked" });
  const response = await postSync(appFor(client));
  assert.equal(response.status, 303);
  assert.match(response.headers.get("location"), /error=already$/);
  assert.doesNotMatch(response.headers.get("location"), /sync-request-failed/);
  assert.deepEqual(client.rpcCalls, []);
});

test("an active phone's sync POST still queues the wake", async () => {
  const client = fakeClient();
  const response = await postSync(appFor(client));
  assert.equal(response.status, 303);
  assert.match(response.headers.get("location"), /ok=sync-requested$/);
  assert.deepEqual(client.rpcCalls.map((call) => call.name), ["rpc_request_sync_v1"]);
});
