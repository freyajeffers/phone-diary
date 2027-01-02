import assert from "node:assert/strict";
import test from "node:test";

process.env.PORTAL_SUPABASE_URL = process.env.PORTAL_SUPABASE_URL || "http://127.0.0.1:54321";
process.env.PORTAL_SUPABASE_ANON_KEY = process.env.PORTAL_SUPABASE_ANON_KEY || "test-anon-key";

const { Hono } = await import("hono");
const { getDeviceSms } = await import("../src/routes/device-data.js");

const FAMILY = "family-1";
const DEVICE = "device-1";
const PEER = "+15550001";
const SMS = `/f/${FAMILY}/devices/${DEVICE}/sms`;

function fakeClient() {
  const calls = [];
  const client = {
    calls,
    from() {
      const chain = {
        select: () => chain,
        eq: () => chain,
        maybeSingle: async () => ({
          data: {
            id: DEVICE,
            family_id: FAMILY,
            nickname: "Child phone",
            timezone: "America/Los_Angeles",
          },
          error: null,
        }),
      };
      return chain;
    },
    async rpc(name, args) {
      calls.push({ name, args });
      if (name === "rpc_sms_messages_v1") {
        return {
          data: [
            {
              direction: "incoming",
              observed_at: "2026-12-06T18:00:00Z",
              body: "Your verification code is 483920",
            },
            {
              direction: "incoming",
              observed_at: "2026-12-06T18:01:00Z",
              body: "2FA: 884422",
            },
          ],
          error: null,
        };
      }
      return { data: null, error: null };
    },
  };
  return client;
}

function appFor(client) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("client", client);
    c.set("family", { id: FAMILY, name: "Our family" });
    c.set("session", { email: "parent@example.test" });
    c.set("theme", "system");
    c.set("pendingAsksCount", 0);
    c.set("locale", "en");
    await next();
  });
  app.get("/f/:familyId/devices/:deviceId/sms", getDeviceSms);
  return app;
}

test("the /sms route masks plaintext verification codes from stored payloads", async () => {
  const client = fakeClient();
  const response = await appFor(client).request(`${SMS}?peer=${encodeURIComponent(PEER)}`);
  const body = await response.text();

  assert.equal(response.status, 200);
  assert.match(body, /\[REDACTED_VERIFICATION_CODE\]/);
  assert.doesNotMatch(body, /483920|884422/);
  assert.match(body, /Your verification code is \[REDACTED_VERIFICATION_CODE\]/);
  assert.match(body, /2FA: \[REDACTED_VERIFICATION_CODE\]/);
  assert.deepEqual(client.calls[0], {
    name: "rpc_sms_messages_v1",
    args: {
      p_device: DEVICE,
      p_peer: PEER,
      p_limit: 51,
      p_offset: 0,
    },
  });
});
