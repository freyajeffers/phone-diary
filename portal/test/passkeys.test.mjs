import assert from "node:assert/strict";
import test from "node:test";

import { loadPasskeys } from "../src/lib/passkeys.js";
import { PORTAL_AUTH_JS } from "../src/assets.js";
import { passkeysPage } from "../src/views.js";

test("loads passkeys through the Supabase passkey namespace", async () => {
  let bound;
  const result = await loadPasskeys(
    {
      auth: {
        async setSession(session) {
          bound = session;
          return { error: null };
        },
        passkey: {
          async list() {
            return { data: [{ id: "pk-1" }], error: null };
          },
        },
      },
    },
    { access_token: "access", refresh_token: "refresh" },
  );
  assert.deepEqual(result, { passkeys: [{ id: "pk-1" }], unavailable: false });
  assert.deepEqual(bound, { access_token: "access", refresh_token: "refresh" });
});

test("turns a passkey provider failure into an unavailable state", async () => {
  const result = await loadPasskeys(
    {
      auth: {
        async setSession() {
          return { error: null };
        },
        passkey: {
          async list() {
            return { data: null, error: new Error("provider detail") };
          },
        },
      },
    },
    { access_token: "access", refresh_token: "refresh" },
  );
  assert.deepEqual(result, { passkeys: [], unavailable: true });
});

test("renders a stable recovery notice when passkeys are unavailable", () => {
  const html = passkeysPage({ csrf: "csrf", email: "parent@example.com", unavailable: true });
  assert.match(html, /Passkeys are temporarily unavailable/);
  assert.match(html, /reload this page/i);
  assert.match(html, /role="alert"/);
});

test("passkey registration displays browser errors in the page", () => {
  assert.match(PORTAL_AUTH_JS, /getElementById\("pd-auth-error"\)/);
  assert.match(PORTAL_AUTH_JS, /getElementById\("passkey-error"\)/);
  assert.match(PORTAL_AUTH_JS, /Waiting for passkey confirmation/);
});
