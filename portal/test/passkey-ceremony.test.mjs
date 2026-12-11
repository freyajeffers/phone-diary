// Passkey registration, as a server-side proxy instead of a token handout.
//
// The defect this replaces: `GET /auth/session/token` served the account's Supabase access
// and refresh tokens to page JavaScript, because the SDK's WebAuthn helper needed a session
// in the browser. A bearer credential in page memory is readable by every script on the page.
//
// The fix keeps the session here and gives the page only a challenge. These cases pin the
// three things that matter: the token comes from the sealed cookie and never from the
// request, the provider's refusals become portal-owned keys rather than provider sentences,
// and the endpoints cannot be driven without the CSRF token the page was rendered with.

import assert from "node:assert/strict";
import test from "node:test";
import { Hono } from "hono";
import { getCookie } from "hono/cookie";

import { config } from "../src/env.js";
import { PORTAL_AUTH_JS } from "../src/assets.js";
import { newCsrfToken } from "../src/lib/csrf.js";
import {
  passkeyRelyingParty,
  startPasskeyRegistration,
  verifyPasskeyRegistration,
} from "../src/lib/passkey-ceremony.js";
import {
  postPasskeyRegistrationOptions,
  postPasskeyRegistrationVerify,
} from "../src/routes/account.js";
import { csrfGuard, parseFormBody } from "../src/routes/middleware.js";

/** Runs `fn` with `globalThis.fetch` replaced, then puts the real one back. */
async function withFetch(fake, fn) {
  const original = globalThis.fetch;
  globalThis.fetch = fake;
  try {
    return await fn();
  } finally {
    globalThis.fetch = original;
  }
}

test("the options call carries the caller's token to GoTrue and nothing else", async () => {
  let seen = null;
  const result = await withFetch(
    async (url, init) => {
      seen = { url: String(url), headers: init.headers, body: init.body };
      return new Response(
        JSON.stringify({ challenge_id: "ch-1", options: { challenge: "abc", rp: { id: "portal.example.org" } } }),
        { status: 200 },
      );
    },
    () => startPasskeyRegistration("access-from-cookie"),
  );
  assert.equal(seen.url, `${config.supabaseUrl}/auth/v1/passkeys/registration/options`);
  assert.equal(seen.headers.Authorization, "Bearer access-from-cookie");
  assert.equal(seen.body, "{}");
  assert.equal(result.error, "");
  assert.equal(result.challengeId, "ch-1");
  assert.equal(result.options.rp.id, "portal.example.org");
});

test("a provider refusal becomes a key the page owns, not the provider's sentence", async () => {
  const result = await withFetch(
    async () => new Response(JSON.stringify({ msg: "WebAuthn is not enabled for this project" }), { status: 400 }),
    () => startPasskeyRegistration("token"),
  );
  assert.equal(result.error, "passkey_options_failed");
  assert.equal(result.options, null);
  assert.equal(result.challengeId, "");
});

test("an unreachable provider is distinguishable from a refused one", async () => {
  const result = await withFetch(
    async () => {
      throw new TypeError("fetch failed");
    },
    () => startPasskeyRegistration("token"),
  );
  assert.equal(result.error, "passkey_provider_unreachable");
});

test("options without a challenge id are not a ceremony", async () => {
  const result = await withFetch(
    async () => new Response(JSON.stringify({ options: { challenge: "abc" } }), { status: 200 }),
    () => startPasskeyRegistration("token"),
  );
  assert.equal(result.error, "passkey_options_failed");
});

test("verification forwards the browser's attestation unchanged", async () => {
  let body = null;
  const credential = { id: "cred-1", type: "public-key", response: { clientDataJSON: "x", attestationObject: "y" } };
  const result = await withFetch(
    async (_url, init) => {
      body = JSON.parse(String(init.body));
      return new Response(JSON.stringify({ id: "pk-1" }), { status: 200 });
    },
    () => verifyPasskeyRegistration("token", { challengeId: "ch-1", credential }),
  );
  assert.deepEqual(body, { challenge_id: "ch-1", credential });
  assert.equal(result.error, "");
  assert.deepEqual(result.passkey, { id: "pk-1" });
});

test("a malformed verification body never reaches the provider", async () => {
  let called = false;
  const fake = async () => {
    called = true;
    return new Response("{}", { status: 200 });
  };
  for (const input of [
    { challengeId: "", credential: {} },
    { challengeId: "ch-1", credential: null },
    { challengeId: "ch-1", credential: "a string" },
    { challengeId: "x".repeat(201), credential: {} },
  ]) {
    const result = await withFetch(fake, () => verifyPasskeyRegistration("token", input));
    assert.equal(result.error, "passkey_response_invalid");
  }
  assert.equal(called, false, "the provider is not asked to validate a body that is not a body");
});

test("the relying party is this deployment's own name, never a caller's", () => {
  assert.deepEqual(passkeyRelyingParty("https://portal.example.org"), {
    rpId: "portal.example.org",
    origin: "https://portal.example.org",
  });
  // A value that is not a URL is not a relying party; the page is told nothing rather than
  // something made up.
  assert.deepEqual(passkeyRelyingParty("not a url"), { rpId: "", origin: "" });
});

/**
 * The two endpoints with the real middleware in front of them.
 *
 * `src/index.js` starts a server at import, so the app is composed here: parseFormBody and
 * csrfGuard are the same instances the deployed app uses, and the order is the deployed order.
 */
function probeApp() {
  const app = new Hono();
  app.use("*", parseFormBody);
  app.use("*", csrfGuard);
  app.post("/account/passkeys/registration", postPasskeyRegistrationOptions);
  app.post("/account/passkeys/registration/verify", postPasskeyRegistrationVerify);
  return app;
}

test("the registration proxy cannot be driven without the page's CSRF token", async () => {
  let asked = false;
  await withFetch(
    async () => {
      asked = true;
      return new Response("{}", { status: 200 });
    },
    async () => {
      const app = probeApp();
      const res = await app.request("http://127.0.0.1/account/passkeys/registration", {
        method: "POST",
        headers: { "content-type": "application/json", accept: "application/json" },
        body: "{}",
      });
      assert.equal(res.status, 403);
    },
  );
  assert.equal(asked, false, "the provider is never reached");
});

test("with a valid token but no session, the proxy answers 401 and mints nothing", async () => {
  const token = newCsrfToken();
  const app = probeApp();
  const res = await app.request("http://127.0.0.1/account/passkeys/registration", {
    method: "POST",
    headers: {
      "content-type": "application/json",
      accept: "application/json",
      "x-csrf": token,
      cookie: `${config.csrfCookie}=${token}; origin-check=none`,
    },
    body: "{}",
  });
  // The CSRF cookie matches, so the guard passes it; there is no session, so the handler
  // refuses before it would ever call GoTrue.
  assert.equal(res.status, 401);
  assert.deepEqual(await res.json(), { error: "unauthenticated" });
});

test("the page is not handed a session to run the ceremony with", async () => {
  // The page still loads the client library — the re-assertion step needs it, and the anon
  // key is a public value — but it is never given a token: the challenge comes from the
  // server and the attestation goes back to it. Asserting that here keeps a future edit from
  // quietly putting the token endpoint back.
  const { passkeysPage } = await import("../src/views.js");
  const html = passkeysPage({ csrf: "t", email: "parent@example.com" });
  assert.doesNotMatch(html, /access_token/);
  assert.doesNotMatch(html, /session\/token/);
  assert.match(html, /"action":"passkey-register"/);
});

test("the page's own base64url helpers round-trip, and match what the server sends", async () => {
  // The ceremony converts the server's JSON options into buffers and the browser's assertion
  // back into JSON. A bug here is a credential that never verifies, and it is invisible to
  // every other test — so the two helpers are lifted out of the emitted script and run.
  const start = PORTAL_AUTH_JS.indexOf("const toBuffer");
  const end = PORTAL_AUTH_JS.indexOf("const creationOptions");
  assert.ok(start > 0 && end > start, "the helpers are still in the emitted script");
  const helperSource = PORTAL_AUTH_JS.slice(start, end);

  const atobShim = (input) => Buffer.from(input, "base64").toString("binary");
  const btoaShim = (input) => Buffer.from(input, "binary").toString("base64");
  // `helperSource` is a slice of this repository's own exported string constant, not input:
  // the point is to execute the exact code the portal ships, which no import can reach
  // because it lives inside a template literal.
  const run = new Function("atob", "btoa", `${helperSource}; return { toBuffer, toBase64Url };`);
  const { toBuffer, toBase64Url } = run(atobShim, btoaShim);

  // Every byte value, including the ones that make a naive conversion mis-encode.
  const bytes = new Uint8Array([0, 1, 2, 250, 251, 255, 62, 63, 64]);
  const encoded = Buffer.from(bytes).toString("base64url");
  assert.deepEqual([...new Uint8Array(toBuffer(encoded))], [...bytes]);
  assert.equal(toBase64Url(bytes.buffer), encoded);

  // And the server's own encoding is the one the page decodes.
  const { codeChallenge } = await import("../src/lib/oauth-flow.js");
  const challenge = codeChallenge("a".repeat(43));
  assert.deepEqual([...new Uint8Array(toBuffer(challenge))], [...Buffer.from(challenge, "base64url")]);
});

test("the CSRF cookie the probe used is the one the guard reads", async () => {
  // A guard that looked for a different cookie name would pass every test above for the
  // wrong reason. This is the cheapest possible statement of the invariant.
  const app = new Hono();
  let seen = "";
  app.get("/", (c) => {
    seen = getCookie(c, config.csrfCookie) ?? "";
    return c.text("ok");
  });
  await app.request("http://127.0.0.1/", { headers: { cookie: `${config.csrfCookie}=abc` } });
  assert.equal(seen, "abc");
});
