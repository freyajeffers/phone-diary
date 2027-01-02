import assert from "node:assert/strict";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";

import {
  MAX_PAUSE_SECONDS,
  MEDIA_KINDS,
  PAUSE_CHOICES,
  canControlRelease,
  graduationFilename,
  mediaKind,
  mediaStateLabel,
  missingSignoffs,
  pauseSeconds,
  storageObjectUrl,
} from "../src/lib/release03.js";
import * as views from "../src/views.js";

const here = dirname(fileURLToPath(import.meta.url));

/* -------------------------------------------------------------------------- */
/* The pause lengths the server would accept                                   */
/* -------------------------------------------------------------------------- */

test("a pause chip becomes the exact number of seconds the database is given", () => {
  assert.equal(pauseSeconds("15"), 900);
  assert.equal(pauseSeconds("60"), 3600);
  assert.equal(pauseSeconds("1440"), MAX_PAUSE_SECONDS);
});

test("a pause outside one minute .. twenty-four hours is refused, not clamped", () => {
  // Clamping is the failure this guards: a parent who typed 2000 minutes would be told
  // "paused until tomorrow" while the phone paused for less.
  assert.equal(pauseSeconds("0"), null);
  assert.equal(pauseSeconds("1441"), null);
  assert.equal(pauseSeconds("-30"), null);
});

test("an empty or non-numeric pause is null, not zero", () => {
  // `Number("")` is 0, and a check written as `value < MIN` would let it through as a
  // zero-length pause the database then refuses with a different sentence.
  for (const value of ["", "  ", "abc", "1.5", "1e3", null, undefined]) {
    assert.equal(pauseSeconds(value), null, `${JSON.stringify(value)} must not be a pause`);
  }
});

test("every chip offered is one the database accepts", () => {
  for (const choice of PAUSE_CHOICES) {
    assert.equal(pauseSeconds(String(choice.minutes)), choice.minutes * 60);
  }
});

/* -------------------------------------------------------------------------- */
/* Capture vocabulary                                                          */
/* -------------------------------------------------------------------------- */

test("the four capture kinds are the database's four", () => {
  assert.deepEqual(
    MEDIA_KINDS.map((kind) => kind.id),
    ["photo", "screenshot", "audio", "video"],
  );
});

test("an unknown capture kind is null rather than a guessed label", () => {
  assert.equal(mediaKind("selfie"), null);
  assert.equal(mediaKind(""), null);
  assert.equal(mediaKind(undefined), null);
  assert.equal(mediaKind("photo").label, "Photo");
});

test("every stored request state has a sentence, and an impossible one says so", () => {
  const states = ["pending", "accepted", "completed", "declined", "permission_denied", "expired"];
  for (const state of states) {
    assert.notEqual(mediaStateLabel(state).label, "unknown", `${state} must be named`);
  }
  assert.equal(mediaStateLabel("approved_by_phone").label, "unknown");
});

test("permission_denied is the one bad tone: Android refused, the parent did nothing wrong", () => {
  assert.equal(mediaStateLabel("permission_denied").tone, "bad");
  assert.equal(mediaStateLabel("declined").tone, "");
});

/* -------------------------------------------------------------------------- */
/* Who may press                                                               */
/* -------------------------------------------------------------------------- */

test("only an owner or a parent can control the release surface", () => {
  assert.equal(canControlRelease("owner"), true);
  assert.equal(canControlRelease("parent"), true);
  assert.equal(canControlRelease("viewer"), false);
  assert.equal(canControlRelease(""), false);
});

/* -------------------------------------------------------------------------- */
/* The gate                                                                    */
/* -------------------------------------------------------------------------- */

test("the banner names both missing approvals, not just the first", () => {
  assert.deepEqual(missingSignoffs({ legal: false, storage: false }), [
    "the California COPPA/CCPA legal review (WP-D4)",
    "proof that the media buckets are private (WP-C18)",
  ]);
  assert.deepEqual(missingSignoffs({ legal: true, storage: false }), [
    "proof that the media buckets are private (WP-C18)",
  ]);
  assert.deepEqual(missingSignoffs({ legal: true, storage: true }), []);
});

/* -------------------------------------------------------------------------- */
/* Paths a URL is built from                                                   */
/* -------------------------------------------------------------------------- */

test("a storage path is encoded once, segment by segment", () => {
  assert.equal(
    storageObjectUrl("https://db.example", "media", "fam/dev/req/object.bin"),
    "https://db.example/storage/v1/object/sign/media/fam/dev/req/object.bin",
  );
  // A traversal segment is dropped, not encoded: `..%2F` is still read as a path separator
  // by some proxies, and the only honest thing to do with a segment that means "go up" is
  // to refuse it.
  assert.equal(
    storageObjectUrl("https://db.example/", "media", "fam/../secret"),
    "https://db.example/storage/v1/object/sign/media/fam/secret",
  );
});

test("the graduation filename is a name, never a path", () => {
  const name = graduationFilename("Freya's phone/../etc");
  assert.match(name, /^graduation-[A-Za-z0-9-]+-\d{4}-\d{2}-\d{2}\.json$/);
  assert.ok(!name.includes("/"), "a filename with a slash is a path");
  assert.match(graduationFilename(""), /^graduation-phone-\d{4}-\d{2}-\d{2}\.json$/);
});

/* -------------------------------------------------------------------------- */
/* The page itself                                                             */
/* -------------------------------------------------------------------------- */

const family = { id: "f1", name: "Release household" };
const base = {
  family,
  email: "parent@example.com",
  csrf: "csrf-token",
  role: "owner",
  gate: { legal: true, storage: true, enabled: true },
  pause: null,
  devices: [],
};

test("a gated page keeps family pause enabled while blocking media capture controls", () => {
  const html = views.release03Page({
    ...base,
    gate: { legal: false, storage: false, enabled: false },
  });
  // Family pause is decoupled from media sign-offs; media ask forms stay absent and the banner names what is missing.
  assert.ok(html.includes('action="/f/f1/pause"'), "family pause form stays enabled while media gate is closed");
  assert.ok(!html.includes('/media"'), "no ask form while gated");
  assert.match(html, /WP-D4/);
  assert.match(html, /WP-C18/);
});

test("a graduated phone has no ask form and no level form", () => {
  const html = views.release03Page({
    ...base,
    devices: [
      { id: "d1", nickname: "Spare phone", trust_level: "graduated", graduated: true, requests: [], artifacts: [], history: [] },
    ],
  });
  assert.ok(!html.includes('action="/f/f1/devices/d1/media"'));
  assert.ok(!html.includes('action="/f/f1/devices/d1/trust-level"'));
  assert.match(html, /has graduated/);
});

test("a viewer sees the page and none of its buttons", () => {
  const html = views.release03Page({
    ...base,
    role: "viewer",
    devices: [{ id: "d1", nickname: "Freya", trust_level: "balanced", graduated: false, requests: [], artifacts: [], history: [] }],
  });
  assert.ok(!html.includes('action="/f/f1/pause"'));
  assert.ok(!html.includes('action="/f/f1/devices/d1/media"'));
  assert.ok(!html.includes('action="/f/f1/devices/d1/trust-level"'));
});

test("a waiting ask says when it lapses and that silence is not consent", () => {
  const html = views.release03Page({
    ...base,
    now: Date.parse("2026-12-06T18:00:00Z"),
    devices: [
      {
        id: "d1",
        nickname: "Freya",
        trust_level: "balanced",
        graduated: false,
        requests: [{ id: "r1", kind: "photo", state: "pending", requested_at: "2026-12-06T17:58:00Z", expires_at: "2026-12-06T18:03:00Z" }],
        artifacts: [],
        history: [],
      },
    ],
  });
  assert.match(html, /One ask is waiting/);
  assert.match(html, /in 3 minutes/);
  assert.match(html, /Silence never counts as a yes/);
  // One ask at a time: no second form while the first is unanswered.
  assert.ok(!html.includes('action="/f/f1/devices/d1/media"'));
});

test("a stored capture links through the portal, never to storage", () => {
  const html = views.release03Page({
    ...base,
    now: Date.parse("2026-12-06T18:00:00Z"),
    devices: [
      {
        id: "d1",
        nickname: "Freya",
        trust_level: "balanced",
        graduated: false,
        requests: [],
        artifacts: [{ id: "a1", kind: "audio", duration_seconds: 12.5, created_at: "2026-12-06T17:00:00Z", expires_at: "2026-12-09T17:00:00Z" }],
        history: [],
      },
    ],
  });
  assert.match(html, /href="\/f\/f1\/devices\/d1\/media\/a1\/playback"/);
  assert.match(html, /12\.5 seconds/);
  assert.ok(!html.includes("storage/v1"), "the page never prints a storage URL");
});

test("every POST form on the page carries the CSRF token", () => {
  const html = views.release03Page({
    ...base,
    devices: [{ id: "d1", nickname: "Freya", trust_level: "guided", graduated: false, requests: [], artifacts: [], history: [] }],
  });
  const forms = html.match(/<form[\s\S]*?<\/form>/g) ?? [];
  assert.ok(forms.length >= 2, `expected the pause and device forms, found ${forms.length}`);
  for (const form of forms) {
    assert.match(form, /method="post"/);
    assert.match(form, /name="csrf"/);
  }
});

test("the release source tree is present where the routes expect it", async () => {
  // A cheap guard against a rename that would leave the route returning a 500 on a page
  // nobody opens in the unit suite.
  const { readFileSync } = await import("node:fs");
  const source = readFileSync(join(here, "../src/routes/release03.js"), "utf8");
  assert.match(source, /rpc_issue_family_pause_v1/);
  assert.match(source, /rpc_request_media_v1/);
  assert.match(source, /rpc_record_trust_level_v1/);
  // The audited read must happen before the URL is minted, not after an upload.
  const auditAt = source.indexOf("rpc_media_playback_v1");
  const mintAt = source.indexOf("const url = storageObjectUrl(");
  assert.ok(auditAt > -1 && mintAt > -1 && auditAt < mintAt, "audit the read before minting a URL");
});

test("no rpc in the release routes can report success for a refusal", async () => {
  // supabase-js resolves `{ data, error }` and never rejects, so `await client.rpc(...)`
  // inside a `try`/`catch` swallows every refusal the database makes. That bug shipped in
  // this card's first draft and a live probe found it: a closed gate, an already-running
  // pause and a second capture ask all redirected with `?notice=…` while nothing had
  // happened. The `catch` only sees errors that were thrown, so the check has to be here.
  const { readFileSync } = await import("node:fs");
  const source = readFileSync(join(here, "../src/routes/release03.js"), "utf8");
  const lines = source.split("\n");
  // The error is either inspected a line or two below the call, or the call goes through
  // `callRpc`, which does the inspecting.
  const guarded = (line, window) =>
    /if \(error\) throw error|if \(response\.error\) throw/.test(window) || /callRpc\(/.test(line);

  let calls = 0;
  for (const [index, line] of lines.entries()) {
    if (!line.includes("client.rpc(")) continue;
    // A sentence about the call is not a call: the doc comment on `callRpc` names the
    // pattern it exists to forbid.
    if (/^\s*(?:\*|\/\/|\/\*)/.test(line)) continue;
    calls += 1;
    const window = lines.slice(index, index + 6).join("\n");
    assert.ok(guarded(line, window), `unchecked rpc at line ${index + 1}: ${line.trim()}`);
  }
  // Three direct calls live here: the thrower itself, the audited read and the manifest. The
  // four writes go through `callRpc`, and they have to keep doing so.
  assert.ok(calls >= 3, `the walk covered the direct calls at all (saw ${calls})`);
  assert.ok(
    (source.match(/callRpc\(client,/g) ?? []).length >= 4,
    "every write goes through the thrower",
  );

  // Negative control: the same predicate has to fail a bare call, or this test proves nothing.
  const bare = '    await client.rpc("rpc_x", { p: 1 });';
  assert.equal(guarded(bare, bare), false, "a bare rpc call must not pass the guard");
});
