// @ts-check
// The two one-time secrets the portal hands from a POST to the GET that follows.
//
// Both used to travel in a URL. A restore code in a Location header is a live credential
// in the address bar, in the history of a shared device, and in any log that records a
// request line — and a restore code is enough to take a phone's diary back. An invite
// link is a bearer credential too.
//
// index.js starts a server at import time and cannot be imported by a unit test, so this
// file does two things: it exercises the payload codec directly (the module the routes
// import), and it pins the route shapes as source contracts. The live behaviour — a real
// 303 whose Location carries no code, a real Set-Cookie, a second GET that shows nothing —
// is covered by e2e.sh and first-run.sh.

import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { createServer } from "node:http";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";

import {
  CONTROL_COOKIE_TTL_SECONDS,
  DANGER_FALLBACK_WORDS,
  dangerConfirmationName,
  INVITE_CREATED_COOKIE,
  RESTORE_CODE_COOKIE,
  decodeInviteCreated,
  decodeRestoreCode,
  encodeInviteCreated,
  restoreCodeIsFresh,
  encodeRestoreCode,
  inviteCreatedPath,
  inviteAcceptedTarget,
  inviteLink,
  inviteToken,
  restoreCodePath,
  sessionId,
  typedConfirmationMatches,
  UNENROLL_CONFIRMATION,
} from "../src/lib/portal-controls.js";
import { sealPayload } from "../src/lib/session-seal.js";
import { devicePage, joinPage, overviewPage } from "../src/views.js";
import { bundle, route as routeSource } from "./source-bundle.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const source = bundle();

const family = { id: "family-1", name: "Our family" };
const device = { id: "device-1", nickname: "Child phone", model: "Pixel" };
const base = { device, family, email: "parent@example.com", csrf: "csrf" };

/** The text of one route handler, from its registration to the closing `});`. */
/** @param {string} marker */
function route(marker) {
  const match = /^app\.(get|post)\("([^"]+)"/.exec(marker);
  assert.ok(match, `${marker} should name a route`);
  return routeSource(match[2], match[1]);
}

test("an accepted invite redirects to the validated family overview", () => {
  assert.equal(inviteAcceptedTarget("family-1"), "/f/family-1?notice=joined");
  assert.equal(inviteAcceptedTarget("../other"), "/");
});

test("a restore code survives the cookie it is parked in", () => {
  const issued = { code: "7KQ4MN2PXR", expiresAt: "2026-12-06T08:15:00+00:00" };
  assert.deepEqual(decodeRestoreCode(encodeRestoreCode(issued)), issued);
});

test("a restore-code cookie that is not exactly what this portal writes is refused", () => {
  const good = encodeRestoreCode({ code: "7KQ4MN2PXR", expiresAt: "2026-12-06T08:15:00+00:00" });
  assert.equal(decodeRestoreCode(undefined), null);
  assert.equal(decodeRestoreCode(""), null);
  assert.equal(decodeRestoreCode("not json"), null);
  assert.equal(decodeRestoreCode("[]"), null, "an array is not a payload");
  assert.equal(decodeRestoreCode("null"), null);
  assert.equal(decodeRestoreCode('{"code":"7KQ4MN2PXR"}'), null, "the expiry is part of the shape");
  assert.equal(decodeRestoreCode('{"code":"7KQ4MN2PXR","expiresAt":"soon"}'), null);
  assert.equal(decodeRestoreCode('{"code":"7 Q4MN2PXR","expiresAt":"2026-12-06T08:15:00Z"}'), null);
  assert.ok(
    decodeRestoreCode('{"code":"7KQ4MN2PXR","expiresAt":"2026-12-06T08:15:00Z","x":1}'),
    "an unknown sibling field is ignored, not fatal",
  );
  assert.ok(decodeRestoreCode(good), "the value the portal writes is readable");
  assert.equal(decodeRestoreCode("x".repeat(4096)), null, "an oversized cookie is not parsed");
});

test("an expired restore code is not eligible for display", () => {
  const issued = { code: "7KQ4MN2PXR", expiresAt: "2026-12-20T08:00:00.000Z" };
  assert.equal(restoreCodeIsFresh(issued, Date.parse("2026-12-20T08:00:00.001Z")), false);
  assert.equal(restoreCodeIsFresh(issued, Date.parse("2026-12-20T07:59:59.999Z")), true);
});

test("an invite token survives its cookie and the link is rebuilt from the current base", () => {
  const token = "A".repeat(43);
  const expiresAt = "2026-12-13T08:00:00+00:00";
  assert.deepEqual(decodeInviteCreated(encodeInviteCreated({ token, expiresAt })), { token, expiresAt });
  assert.equal(decodeInviteCreated(encodeInviteCreated({ token: "short", expiresAt })), null);
  assert.equal(decodeInviteCreated(encodeInviteCreated({ token, expiresAt: "" })), null);
  assert.equal(inviteLink("https://portal.example", token), `https://portal.example/join/${token}`);
  assert.equal(inviteLink("https://portal.example/", token), `https://portal.example/join/${token}`);
  assert.equal(inviteLink("https://portal.example", "not a token"), "", "a bad token builds no link");
});

test("the join form accepts a whole link, a link with a query, or the code alone", () => {
  const token = "Zm9vYmFyLWJheg_0123456789-ABCDEFGHIJK";
  assert.equal(inviteToken(token), token);
  assert.equal(inviteToken(`  ${token}  `), token, "whitespace from a paste is not part of the token");
  assert.equal(inviteToken(`https://portal.example/join/${token}`), token);
  assert.equal(inviteToken(`https://portal.example/join/${token}?from=mail#top`), token);
  assert.equal(inviteToken(`https://portal.example/join/${token}/`), token);
  assert.equal(inviteToken("https://portal.example/join/"), "");
  assert.equal(inviteToken("too-short"), "");
  assert.equal(inviteToken("has spaces in it and is long enough"), "");
  assert.equal(inviteToken(""), "");
  assert.equal(inviteToken(undefined), "");
});

test("a cookie path is one page, never a route param that escaped", () => {
  assert.equal(restoreCodePath("family-1", "device-1"), "/f/family-1/devices/device-1");
  assert.equal(inviteCreatedPath("family-1"), "/f/family-1");
  for (const bad of ["../etc", "a/b", "a;b", "a b", "%2F", ""]) {
    assert.equal(restoreCodePath(bad, "device-1"), "", `family id ${JSON.stringify(bad)} should be refused`);
    assert.equal(restoreCodePath("family-1", bad), "", `device id ${JSON.stringify(bad)} should be refused`);
    assert.equal(inviteCreatedPath(bad), "", `family id ${JSON.stringify(bad)} should be refused`);
  }
});

test("the restore form still posts its own CSRF token, and shows a code only when given one", () => {
  const common = { ...base, policy: { current_revision: 0 }, revision: null, usageRows: [], commands: [] };
  const without = devicePage(common);
  const form = without.match(/<form method="post" action="\/f\/family-1\/devices\/device-1\/restore-code">[^]*?<\/form>/)?.[0];
  assert.ok(form, "the restore form should be rendered");
  assert.match(form, /<input type="hidden" name="csrf" value="csrf">/);
  assert.doesNotMatch(without, /7KQ4MN2PXR/, "no code is shown when none was handed over");

  const withCode = devicePage({ ...common, restoreCode: { code: "7KQ4MN2PXR", expiresAt: "2026-12-06T08:15:00Z" } });
  assert.match(withCode, /7KQ4MN2PXR/);
  assert.match(withCode, /It works once/);
});

test("the join page asks before it joins: POST, token, CSRF, and a way out", () => {
  const html = joinPage({ csrf: "csrf-1", token: "A".repeat(43), email: "parent@example.com" });
  assert.match(html, /<form method="post" action="\/start\/join"/);
  assert.match(html, /<input type="hidden" name="csrf" value="csrf-1">/);
  assert.match(html, new RegExp(`<input type="hidden" name="token" value="${"A".repeat(43)}">`));
  assert.match(html, /parent@example\.com/);
  assert.match(html, /Not now/);
  assert.doesNotMatch(html, /<script/i, "the portal ships no inline script");
  assert.doesNotMatch(html, /style="/, "the portal ships no inline style");
});

// ---------------------------------------------------------------------------
// Route contracts
// ---------------------------------------------------------------------------

test("a restore code is issued into an HttpOnly cookie and never into the Location", () => {
  const post = route('app.post("/f/:familyId/devices/:deviceId/restore-code"');
  assert.match(post, /setCookie\(c, RESTORE_CODE_COOKIE/);
  assert.match(post, /httpOnly: true/);
  assert.match(post, /sameSite: "Lax"/);
  assert.match(post, /maxAge: CONTROL_COOKIE_TTL_SECONDS/);
  assert.match(post, /path,/);
  assert.match(post, /redirect\(`\/f\/\$\{family\.id\}\/devices\/\$\{device\.id\}#device-restore-code`, 303\)/);
  assert.doesNotMatch(post, /encodeURIComponent\(issued\.code\)/);
  assert.doesNotMatch(post, /\?[^`]*issued\.code/, "the code must not be placed in a query parameter");

  // And the device page no longer reads one from the URL either: reading it would keep
  // the leak alive for every link already in the wild.
  const get = route('app.get("/f/:familyId/devices/:deviceId"');
  assert.doesNotMatch(get, /req\.query\("restore"\)/);
  assert.match(get, /getCookie\(c, RESTORE_CODE_COOKIE\)/);
  assert.match(get, /deleteCookie\(c, RESTORE_CODE_COOKIE, \{ path \}\)/);
  assert.match(get, /decodeRestoreCode\(raw\)/);
  assert.match(get, /restoreCodeIsFresh\(issued\)/);
});

test("the invite form redirects, and the overview reads the token once", () => {
  const post = route('app.post("/f/:familyId/invite"');
  assert.match(post, /setCookie\(c, INVITE_CREATED_COOKIE/);
  assert.match(post, /httpOnly: true/);
  assert.match(post, /maxAge: CONTROL_COOKIE_TTL_SECONDS/);
  assert.match(post, /return c\.redirect\(back, 303\)/);
  assert.doesNotMatch(post, /overviewPage\(/, "a POST response is not a page: reload must not re-issue");
  assert.doesNotMatch(post, /usage: \{\}/, "the empty-usage overview is what PRG removes");
  // T37: a stale token comes back as ?error=session on the page it was sent from, and
  // that page announces it with role="alert" (asserted below). It used to be a notice key
  // of its own, which put the same fact in two vocabularies. The redirect itself is the
  // central guard's job now, so what is asserted here is that the route no longer owns a
  // second copy of the check or of the destination.
  assert.doesNotMatch(post, /formValue\(c, "csrf"\)/, "one middleware decides, not thirteen routes");
  assert.doesNotMatch(post, /formErrorPath\(/, "the refusal destination lives in lib/csrf.js");
  assert.match(post, /\?notice=invite-failed/);

  const get = route('app.get("/f/:familyId"');
  assert.match(get, /getCookie\(c, INVITE_CREATED_COOKIE\)/);
  assert.match(get, /deleteCookie\(c, INVITE_CREATED_COOKIE, \{ path \}\)/);
  assert.match(get, /inviteLink\(publicBaseUrl\(c\.req\.raw\), issued\.token\)/);
});

test("a parent who already has a family is asked about an invite instead of being sent home", () => {
  const join = route('app.get("/join/:token"');
  assert.match(join, /inviteToken\(c\.req\.param\("token"\)\)/);
  assert.match(join, /const families = await listFamilies\(clientFor\(session\)\)/);
  assert.match(join, /joinPage\(\{ csrf: ensureCsrf\(c\), token, email: session\.email \?\? "" \}\)/);
  assert.match(join, /return c\.redirect\("\/start", 303\)/, "a parent with no family still uses the first-run page");
  // A GET that joins by itself would be a link anyone can make a parent follow.
  assert.doesNotMatch(join, /rpc_accept_invite_v1/);
  assert.doesNotMatch(join, /deleteCookie/);
});

test("a cross-site GET /join/:token without CSRF renders the POST confirmation form and never accepts the invite", async () => {
  const inviteTokenValue = "testinvitetoken0123456789abcdef01";
  const sessionSecret = "test-session-secret-for-join-csrf-regression";
  const csrfSecret = "test-csrf-secret-for-join-csrf-regression";
  /** @type {string[]} */
  const rpcCalls = [];

  const mockSupabase = createServer((req, res) => {
    const url = new URL(req.url ?? "/", "http://127.0.0.1");
    if (req.method === "GET" && url.pathname === "/auth/v1/health") {
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ status: "ok" }));
      return;
    }
    if (req.method === "POST" && url.pathname === "/rest/v1/rpc/rpc_portal_session_touch_v1") {
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ ok: true }));
      return;
    }
    if (req.method === "GET" && url.pathname === "/rest/v1/families") {
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(
        JSON.stringify([
          {
            id: "11111111-1111-4111-8111-111111111111",
            name: "Existing household",
            created_at: "2026-01-01T00:00:00Z",
          },
        ]),
      );
      return;
    }
    if (url.pathname.startsWith("/rest/v1/rpc/")) {
      rpcCalls.push(`${req.method} ${url.pathname}`);
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ family_id: "22222222-2222-4222-8222-222222222222" }));
      return;
    }
    res.writeHead(404, { "Content-Type": "application/json" });
    res.end(JSON.stringify({ message: "not found" }));
  });

  await new Promise((resolve) => mockSupabase.listen(0, "127.0.0.1", () => resolve(undefined)));
  const supabaseAddress = mockSupabase.address();
  assert.ok(supabaseAddress && typeof supabaseAddress === "object");
  const supabaseUrl = `http://127.0.0.1:${supabaseAddress.port}`;

  // Reserve an ephemeral port for the portal process.
  const portProbe = createServer();
  await new Promise((resolve) => portProbe.listen(0, "127.0.0.1", () => resolve(undefined)));
  const probeAddress = portProbe.address();
  assert.ok(probeAddress && typeof probeAddress === "object");
  const portalPort = probeAddress.port;
  await new Promise((resolve) => portProbe.close(() => resolve(undefined)));

  const portalProc = spawn(process.execPath, ["src/index.js"], {
    cwd: join(here, ".."),
    env: {
      ...process.env,
      PORT: String(portalPort),
      SUPABASE_URL: supabaseUrl,
      SUPABASE_ANON_KEY: "test-anon-key",
      PORTAL_SESSION_SECRET: sessionSecret,
      PORTAL_CSRF_SECRET: csrfSecret,
      PORTAL_PUBLIC_URL: "",
      PORTAL_ALLOWED_HOSTS: "",
      NODE_ENV: "test",
      PORTAL_ENV: "test",
    },
    stdio: ["ignore", "pipe", "pipe"],
  });

  let stderr = "";
  portalProc.stderr.on("data", (chunk) => {
    stderr += chunk.toString();
  });

  try {
    const portalBase = `http://127.0.0.1:${portalPort}`;
    let ready = false;
    for (let i = 0; i < 60; i++) {
      if (portalProc.exitCode !== null) {
        throw new Error(`portal exited early (${portalProc.exitCode}): ${stderr}`);
      }
      try {
        const health = await fetch(`${portalBase}/health`);
        if (health.ok) {
          ready = true;
          break;
        }
      } catch {
        // Not listening yet.
      }
      await new Promise((resolve) => setTimeout(resolve, 100));
    }
    assert.ok(ready, `portal did not become ready: ${stderr}`);

    const cookieName =
      "pd_session_" + createHash("sha256").update(supabaseUrl).digest("hex").slice(0, 8);
    const sessionKey = createHash("sha256").update(`pd-session-v1|${sessionSecret}`).digest();
    const sealed = sealPayload(
      {
        access_token: "test-access-token",
        refresh_token: "test-refresh-token",
        expires_at: Math.floor(Date.now() / 1000) + 3600,
        email: "parent@example.com",
        user_id: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
        sid: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
      },
      sessionKey,
      `session|${cookieName}`,
    );

    const response = await fetch(`${portalBase}/join/${inviteTokenValue}`, {
      redirect: "manual",
      headers: {
        Cookie: `${cookieName}=${sealed}`,
        "Sec-Fetch-Site": "cross-site",
        "Sec-Fetch-Mode": "navigate",
        Referer: "https://external.example/",
      },
    });
    const body = await response.text();

    assert.equal(response.status, 200, `expected 200 confirmation page, got ${response.status}`);
    assert.match(body, /<form method="post" action="\/start\/join"/);
    assert.match(body, /<input type="hidden" name="csrf" value="pd1\.[^"]+">/);
    assert.match(body, new RegExp(`<input type="hidden" name="token" value="${inviteTokenValue}">`));
    assert.deepEqual(rpcCalls, [], "GET /join/:token must never invoke rpc_accept_invite_v1");
  } finally {
    portalProc.kill("SIGTERM");
    await new Promise((resolve) => {
      if (portalProc.exitCode !== null) return resolve(undefined);
      portalProc.once("exit", () => resolve(undefined));
      setTimeout(() => {
        portalProc.kill("SIGKILL");
        resolve(undefined);
      }, 2000).unref();
    });
    await new Promise((resolve) => mockSupabase.close(() => resolve(undefined)));
  }
});

test("accepting an invite validates the token and answers on the page it came from", () => {
  const accept = route('app.post("/start/join"');
  assert.match(accept, /const token = inviteToken\(raw\)/);
  assert.match(accept, /rpc_accept_invite_v1/);
  assert.match(accept, /families\.length > 0/);
  assert.match(accept, /joinPage\(\{ csrf: ensureCsrf\(c\), token: raw/);
  assert.match(accept, /startPage\(\{ csrf: ensureCsrf\(c\), error: message, pendingToken: raw \}\)/);
  assert.match(accept, /deleteCookie\(c, "pd_invite", \{ path: "\/" \}\)/);
});

test("the account page is told which browser is holding the session", () => {
  const get = route('app.get("/account"');
  assert.match(get, /currentUserAgent: c\.req\.header\("user-agent"\) \?\? ""/);
});

test("a session id from the URL is checked before the RPC sees it", () => {
  assert.equal(sessionId("0b7f9d0e-1a2b-4c3d-8e4f-5a6b7c8d9e0f"), "0b7f9d0e-1a2b-4c3d-8e4f-5a6b7c8d9e0f");
  assert.equal(
    sessionId("  0B7F9D0E-1A2B-4C3D-8E4F-5A6B7C8D9E0F  "),
    "0B7F9D0E-1A2B-4C3D-8E4F-5A6B7C8D9E0F",
    "Postgres accepts either case",
  );
  // `rpc_portal_session_end_v1(p_session uuid)` would answer a malformed value with a cast
  // error, which reads on the page as "nothing happened" for no stated reason.
  for (const bad of [
    "",
    " ",
    "not-a-uuid",
    "0b7f9d0e1a2b4c3d8e4f5a6b7c8d9e0f",
    "0b7f9d0e-1a2b-4c3d-8e4f-5a6b7c8d9e0f;drop",
    "../0b7f9d0e-1a2b-4c3d-8e4f-5a6b7c8d9e0f",
    null,
    undefined,
  ]) {
    assert.equal(sessionId(bad), "", String(bad));
  }
});

test("ending one browser is a CSRF-checked POST for one id, and this browser goes to sign-out", () => {
  const end = route('app.post("/account/sessions/:id/end"');
  // The check is the central guard's, not this route's: it refuses the request before the
  // handler runs, so the handler cannot revoke a row first and ask afterwards.
  assert.doesNotMatch(end, /formValue\(c, "csrf"\)/);
  assert.match(end, /const id = sessionId\(c\.req\.param\("id"\)\)/);
  assert.match(end, /formErrorPath\("\/account\/sessions", "session-missing"\)/);
  // The row that is this browser has no form of its own; a hand-made POST for it must not
  // half-end anything, so it lands on the sign-out form that revokes row and cookie together.
  assert.match(end, /if \(id === session\.sid\) return c\.redirect\("\/sign-out", 303\)/);
  assert.match(end, /rpc\(\s*"rpc_portal_session_end_v1"/);
  assert.match(end, /formErrorPath\("\/account\/sessions", "session-failed"\)/);
  assert.match(end, /notice=session-ended/);
  // A GET must never end a session: a prefetcher or an <img> can fire one.
  assert.doesNotMatch(source, /app\.get\("\/account\/sessions\/:id\/end"/);
});

test("the one-time cookie names and lifetime are the documented ones", () => {
  assert.equal(RESTORE_CODE_COOKIE, "pd_restore_code");
  assert.equal(INVITE_CREATED_COOKIE, "pd_invite_created");
  assert.equal(CONTROL_COOKIE_TTL_SECONDS, 120);
  // Two minutes is shorter than the pair-code cookie's own window and far shorter than
  // the fifteen-minute code: the secret is in the jar for one page render, not for its
  // whole life.
  assert.ok(CONTROL_COOKIE_TTL_SECONDS <= 300);
});

test("an overview notice can be an error, and the invite panel carries its own CSRF", () => {
  const page = overviewPage({
    devices: [],
    usage: {},
    family,
    email: "parent@example.com",
    csrf: "csrf-1",
    notice: "form-expired",
  });
  assert.match(page, /role="alert"[^>]*>That form expired/, "an expired form is an error, not a confirmation");
  assert.match(page, /<form method="post" action="\/f\/family-1\/invite">/);
  assert.match(page, /<input type="hidden" name="csrf" value="csrf-1">/);
});

// ---------------------------------------------------------------------------
// The confirmation a danger action asks for
// ---------------------------------------------------------------------------
//
// The page prints the name and the route compares against it, so the two have to agree
// about everything a phone keyboard does that a parent did not mean: capitals, a space
// before the first letter, two spaces where the name has one, and the curly apostrophe
// iOS inserts into "Sam's phone". They must not agree about the letters.

test("a typed name matches its own phone and nothing else", () => {
  assert.equal(typedConfirmationMatches("Sam's phone", "Sam's phone"), true);
  assert.equal(typedConfirmationMatches("  sam's PHONE  ", "Sam's phone"), true);
  assert.equal(typedConfirmationMatches("Sam's  phone", "Sam's phone"), true);
  assert.equal(typedConfirmationMatches("Sam\u2019s phone", "Sam's phone"), true, "a phone keyboard's apostrophe");
  assert.equal(typedConfirmationMatches("Sam's tablet", "Sam's phone"), false);
  assert.equal(typedConfirmationMatches("", "Sam's phone"), false);
  assert.equal(typedConfirmationMatches("Sam's phone", ""), false, "an empty expectation is not a confirmation");
  assert.equal(typedConfirmationMatches(undefined, undefined), false);
});

test("a phone with no name falls back to the word the page prints", () => {
  assert.equal(dangerConfirmationName("Kitchen phone", "REMOVE"), "Kitchen phone");
  assert.equal(dangerConfirmationName("  Kitchen phone  ", "REMOVE"), "Kitchen phone");
  assert.equal(dangerConfirmationName("", "REMOVE"), "REMOVE");
  assert.equal(dangerConfirmationName(null, "RESET"), "RESET");
  // The fallback words are one table, because the form and the route both read them and a
  // form that asks for RESET while the route expects REMOVE is a control that never works.
  assert.equal(DANGER_FALLBACK_WORDS.reset, "RESET");
  assert.equal(DANGER_FALLBACK_WORDS.remove, "REMOVE");
});

test("the Device Owner word is the one the signed payload carries", () => {
  // v0.5.3's guard: the portal signs `UNENROLL` into the command the phone verifies.
  // Nothing may "tidy" this into the phone's name.
  assert.equal(UNENROLL_CONFIRMATION, "UNENROLL");
});

// The form is not the check. A POST that skips the page — a stale tab, a hand-made
// request — has to be refused by the route, and it has to be refused against the same
// name the page printed.
test("removing a phone is checked against its name on the server", () => {
  const remove = route('app.post("/f/:familyId/devices/:deviceId/remove"');
  assert.match(remove, /deviceInFamily\(client, family, deviceId\)/);
  assert.match(remove, /dangerConfirmationName\(device\.nickname, DANGER_FALLBACK_WORDS\.remove\)/);
  assert.match(remove, /typedConfirmationMatches\(formValue\(c, "confirm"\), expected\)/);
  assert.match(remove, /error=confirm-name/);
  // The old word must not survive as a second way in.
  assert.doesNotMatch(remove, /"REMOVE"/);
});

test("resetting a phone is checked against its name on the server, and UNENROLL is not", () => {
  const commands = route('app.post("/f/:familyId/devices/:deviceId/commands"');
  assert.match(commands, /dangerConfirmationName\(device\.nickname, DANGER_FALLBACK_WORDS\.reset\)/);
  assert.match(commands, /typedConfirmationMatches\(formValue\(c, "confirm"\), resetName\)/);
  assert.match(commands, /error=confirm-reset/);
  assert.doesNotMatch(commands, /"RESET"/, "the reset command must not fall back to the word as a second way in");
  // Offboarding still compares the signed word, and still names it in the refusal.
  assert.match(commands, /String\(formValue\(c, "confirmation"\)\)\.trim\(\)\.toUpperCase\(\) !== UNENROLL_CONFIRMATION/);
  assert.match(commands, /error=Type\+UNENROLL\+to\+confirm/);
});
