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

test("the passkey page explains what needs JavaScript instead of leaving a dead button", () => {
  const html = passkeysPage({ csrf: "csrf", email: "parent@example.com" });
  const noscript = html.match(/<noscript>([\s\S]*?)<\/noscript>/)?.[1] ?? "";
  assert.ok(noscript, "passkeysPage should carry a <noscript> fallback");
  assert.match(noscript, /Adding a passkey needs JavaScript/);
  assert.match(noscript, /will not\s+respond/);
  // The way out is a way the parent already has, named in the same breath.
  assert.match(noscript, /email link or your Google account/);
  assert.match(noscript, /keeps working/);
});

test("the feature-detection fallback disables the button and repeats the recovery path", () => {
  assert.match(PORTAL_AUTH_JS, /typeof window\.PublicKeyCredential !== "function"/);
  assert.match(PORTAL_AUTH_JS, /showWebAuthnFallback\(button\)/);
  assert.match(PORTAL_AUTH_JS, /Adding a passkey needs JavaScript/);
  assert.match(PORTAL_AUTH_JS, /email link or your Google account/);
});

test("the ceremony is marked busy while the browser waits, and put back when it ends", () => {
  const html = passkeysPage({ csrf: "csrf", email: "parent@example.com" });
  assert.match(html, /<div id="passkey-panel" aria-busy="false">/);
  assert.match(html, /<p class="meta" id="passkey-status" data-enhance-only role="status"><\/p>/);
  assert.match(html, /id="passkey-error" data-enhance-only aria-live="polite" hidden/);
  assert.match(PORTAL_AUTH_JS, /setAttribute\("aria-busy", busy \? "true" : "false"\)/);
  assert.match(PORTAL_AUTH_JS, /setBusy\(true, WAITING\)/);
  assert.match(PORTAL_AUTH_JS, /const WAITING = "Waiting for passkey confirmation\./);
  // The v0.5.3 waiting state is unchanged: the button still says what it is waiting for.
  assert.match(PORTAL_AUTH_JS, /button\.textContent = "Waiting for passkey confirmation…"/);
  // An aria-busy region holds its changes back, so the sentence about the failure is
  // written after the region stops being busy — in every ceremony (sign in, step up, add).
  const catches = [...PORTAL_AUTH_JS.matchAll(/catch \(err\) \{\n\s+button\.disabled = false;[\s\S]*?showError\(/g)];
  assert.equal(catches.length, 3, "every passkey ceremony reports its own failure");
  for (const [block] of catches) {
    assert.ok(block.indexOf("setBusy(false)") < block.indexOf("showError"), "busy ends before the alert");
  }
});

test("a passkey's creation time is read, not printed raw", () => {
  const html = passkeysPage({
    csrf: "csrf",
    email: "parent@example.com",
    passkeys: [{ id: "pk-1", friendly_name: "Pixel 8", created_at: "2026-11-30 10:00:00+00" }],
  });
  assert.match(html, /<time datetime="2026-11-30T10:00:00.000Z" title="[^"]+ UTC">/);
  assert.doesNotMatch(html, /10:00:00\+00<\/td>/, "the raw column is not the reader's copy");
  // Nothing to show is said in words, never as an empty cell.
  assert.match(
    passkeysPage({ csrf: "c", email: "p@example.com", passkeys: [{ id: "pk-2" }] }),
    /Not recorded/,
  );
});
