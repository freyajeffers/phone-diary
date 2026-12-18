// @ts-check
// KB-W07-02B: the square a parent scans instead of typing a code.
//
// Three things have to be true and each fails silently on a phone:
//
//   1. the payload is exactly what `android/feature-admin` parses — the shared contract file
//      `contracts/zerotouch-bundle.json` is the arbiter, and this reads it rather than
//      keeping a second copy of the key names;
//   2. the encoder can actually draw a payload that big — a provisioning bundle is ~200-270
//      bytes, which is versions 10-12, not the version 3 a pairing link uses;
//   3. the page never publishes a square it cannot draw, and never publishes the token
//      anywhere but that one response.
//
// The QR geometry itself is checked against python-qrcode in `pairing-qr.test.mjs`; this
// file is about the payload and the page.

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";

import {
  FULLY_MANAGED,
  PROVISION_KEYS,
  PROVISION_TTL_SECONDS,
  dpcConfigured,
  isProvisioningToken,
  provisioningBundle,
  provisioningNickname,
  provisioningQrSvg,
  provisioningUrl,
  zeroTouchPayload,
} from "../src/lib/provision-qr.js";
import { qrMatrix } from "../src/lib/qr-svg.js";
import { provisionPage } from "../src/views.js";

const CONTRACT = JSON.parse(
  readFileSync(new URL("../../contracts/zerotouch-bundle.json", import.meta.url), "utf8"),
);

const TOKEN = "Gx7vQ2mB9rT4sK1pL8nC3dF6hJ0wY5zA2bE4uM7iP9q";
const BASE = {
  portalUrl: "https://portal.freyajeffers.rocks",
  supabaseUrl: "https://uwkvafirzncltapkbnjx.supabase.co",
  token: TOKEN,
  nickname: "Casey's phone",
};

// --- The contract the two languages share --------------------------------------------

test("the key names are the ones the phone parses", () => {
  assert.equal(PROVISION_KEYS.extras, CONTRACT.keys.extras);
  for (const name of ["portal_url", "supabase_url", "token", "nickname", "profile"]) {
    assert.equal(PROVISION_KEYS[name], CONTRACT.keys[name], `${name} drifted from the contract`);
  }
});

test("every accepted vector rebuilds byte for byte", () => {
  for (const [why, vector] of Object.entries(CONTRACT.accepted)) {
    const fields = vector.fields;
    const payload = provisioningBundle({
      portalUrl: fields.portal_url,
      supabaseUrl: fields.supabase_url,
      token: fields.token,
      nickname: fields.nickname,
      profile: fields.profile ?? FULLY_MANAGED,
    });
    assert.ok(payload, `${why}: the portal refuses a bundle the phone accepts`);
    // The vector's own `expect` block is the normalised form — a nickname is trimmed before
    // it is written — and `profile` is the one key a square may omit: the portal writes it
    // out, because a decoder should not have to know the default.
    const normalized = vector.expect;
    assert.deepEqual(
      JSON.parse(payload),
      {
        portal_url: normalized.portalUrl,
        supabase_url: normalized.supabaseUrl,
        token: normalized.token,
        nickname: normalized.nickname,
        profile: normalized.profile,
      },
      `${why}: the payload is not the vector`,
    );
    assert.equal(payload.includes("\n"), false, `${why}: a compact payload has no newlines`);
  }
});

test("every rejected vector is refused here too, before it can be drawn", () => {
  for (const [why, vector] of Object.entries(CONTRACT.rejected)) {
    const fields = vector.fields;
    const payload = provisioningBundle({
      portalUrl: fields.portal_url,
      supabaseUrl: fields.supabase_url,
      token: fields.token,
      nickname: fields.nickname,
      profile: fields.profile ?? FULLY_MANAGED,
    });
    // A missing key arrives as `undefined`; anything else the phone refuses must be refused
    // here. The phone's reason is tested in Kotlin; this only pins that the portal does not
    // draw a square the wizard will throw away.
    assert.equal(payload, null, `${why}: the portal drew a bundle the phone refuses`);
  }
});

// --- The fields, one rule at a time --------------------------------------------------

test("a token is 43 url-safe characters and nothing else", () => {
  assert.equal(isProvisioningToken(TOKEN), true);
  for (const bad of [TOKEN.slice(0, 42), `${TOKEN}=`, `${TOKEN} `, "", null, undefined, "x".repeat(43) + "+"]) {
    assert.equal(isProvisioningToken(bad), false, `${String(bad)} was accepted as a token`);
  }
});

test("a nickname is trimmed, bounded and control-character free", () => {
  assert.equal(provisioningNickname("  Spare phone "), "Spare phone");
  assert.equal(provisioningNickname("C".repeat(60)), "C".repeat(60));
  assert.equal(provisioningNickname("   "), null);
  assert.equal(provisioningNickname("C".repeat(61)), null);
  assert.equal(provisioningNickname("Casey\u0007"), null);
  assert.equal(provisioningNickname(null), null);
});

test("a QR names HTTPS, or this machine", () => {
  assert.equal(provisioningUrl("https://portal.example.test"), true);
  assert.equal(provisioningUrl("http://127.0.0.1:8091"), true, "the local stack is loopback");
  assert.equal(provisioningUrl("http://localhost:54321"), true);
  assert.equal(provisioningUrl("http://portal.example.test"), false, "a token over cleartext");
  assert.equal(provisioningUrl("https://example.test/a b"), false);
  assert.equal(provisioningUrl("https://"), false);
  assert.equal(provisioningUrl(`https://example.test/${"a".repeat(300)}`), false);
  assert.equal(provisioningUrl(null), false);
});

test("the profile is one the phone provisions", () => {
  assert.equal(provisioningBundle({ ...BASE, profile: "carrot" }), null);
  assert.equal(provisioningBundle({ ...BASE, profile: "managed_profile" }), null, "managed-profile provisioning is not implemented");
  const payload = provisioningBundle(BASE);
  assert.equal(JSON.parse(/** @type {string} */ (payload)).profile, FULLY_MANAGED);
});

// --- The square ----------------------------------------------------------------------

const DOCUMENT = {
  ...BASE,
  downloadUrl: "https://fdroid.freyajeffers.rocks/repo/com.jeffers.phonediary_2026120802.apk",
  signerChecksum: "T3vcIJLEhW_sRl-Xw2r-cD--okc9YyjgiH5QpAuNdyM",
};

test("the square is drawn from the whole document, not the bundle inside it", () => {
  // The bundle is ~200 bytes and lands at version 11; the document that actually goes in a
  // square is the platform's own extras keys spelled out around it, 640-720 bytes. A test
  // that measured only the bundle passed while the page answered "the square could not be
  // drawn" for every real configuration, because the encoder stopped at version 13.
  const document = /** @type {string} */ (zeroTouchPayload(DOCUMENT));
  const bundle = /** @type {string} */ (provisioningBundle(BASE));
  assert.ok(Buffer.byteLength(document) > 600, `a real document is 640-720 bytes, got ${Buffer.byteLength(document)}`);
  const matrix = qrMatrix(document);
  assert.ok(matrix.version >= 18, `a ${Buffer.byteLength(document)}-byte document became version ${matrix.version}`);
  assert.ok(matrix.version <= 22, `the encoder should not need a ${matrix.size}-module symbol`);
  assert.ok(bundle.length < document.length, "the document is more than the bundle");
  assert.match(provisioningQrSvg(document), /^<svg /);
  assert.equal(provisioningQrSvg(null), "");
});

test("the worst-case document still fits a symbol", () => {
  // A sixty-character nickname and two long host names is the largest square the form can
  // produce; if this stopped fitting, the page would refuse for the families with the
  // longest names rather than for everyone.
  const worst = /** @type {string} */ (
    zeroTouchPayload({
      ...DOCUMENT,
      nickname: "C".repeat(60),
      portalUrl: "https://portal.example-long-domain-name.test",
      supabaseUrl: "https://averylongprojectreferenceidentifier.supabase.co",
    })
  );
  const matrix = qrMatrix(worst);
  assert.ok(matrix.version <= 24, `a ${Buffer.byteLength(worst)}-byte document became version ${matrix.version}`);
  assert.match(provisioningQrSvg(worst), /^<svg /);
});

test("a flag that means the platform's default is not written", () => {
  // Each explicit false costs ~60 bytes of symbol. Both default to false in the platform's
  // ProvisioningParams, so writing them only makes the square denser for a phone camera.
  const document = JSON.parse(/** @type {string} */ (zeroTouchPayload(DOCUMENT)));
  assert.equal(document["android.app.extra.PROVISIONING_SKIP_ENCRYPTION"], undefined);
  assert.equal(document["android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED"], undefined);
  const kept = JSON.parse(
    /** @type {string} */ (zeroTouchPayload({ ...DOCUMENT, leaveAllSystemAppsEnabled: true })),
  );
  assert.equal(kept["android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED"], true);
});

test("a nickname at the limit still fits a symbol", () => {
  const payload = provisioningBundle({ ...BASE, nickname: "C".repeat(60) });
  assert.ok(payload);
  assert.ok(qrMatrix(/** @type {string} */ (payload)).version <= 13);
  assert.match(provisioningQrSvg(payload), /^<svg /);
});

// --- The page ------------------------------------------------------------------------

const page = (options = {}) => provisionPage({ familyId: "fam1", csrf: "csrf-token", ...options });

test("the page offers the form before there is a square", () => {
  const html = page();
  assert.match(html, /<h1[^>]*>Set up a fully managed phone<\/h1>/);
  assert.match(html, /<form method="post" action="\/f\/fam1\/devices\/provision-qr"/);
  assert.match(html, /<label for="provision-nickname">/);
  assert.match(html, /<input id="provision-nickname" name="nickname"/);
  assert.match(html, /<label for="provision-replaces">/);
  assert.match(html, /name="csrf" value="csrf-token"/);
  assert.doesNotMatch(html, /<svg/, "no square before a token exists");
});

test("a phone that can be replaced is offered by name", () => {
  const html = page({ devices: [{ id: "dev1", nickname: "Old phone" }] });
  assert.match(html, /<option value="dev1">Old phone<\/option>/);
  assert.match(html, /<option value="">No, this is an additional phone<\/option>/);
});

test("the square is shown once, with its expiry and the way to withdraw it", () => {
  const expiresAt = new Date(Date.now() + 15 * 60 * 1000).toISOString();
  const html = page({
    token: TOKEN,
    tokenId: "11111111-2222-3333-4444-555555555555",
    expiresAt,
    qr: provisioningQrSvg(zeroTouchPayload(DOCUMENT)),
    nickname: "Casey's phone",
  });
  assert.match(html, /<div class="pair-qr provision-qr"><svg /);
  assert.match(html, /role="status"/);
  assert.match(html, /expires <time datetime="\d{4}-\d{2}-\d{2}T[0-9:.]+Z"/);
  assert.match(html, /action="\/f\/fam1\/devices\/provision-qr\/revoke"/);
  assert.match(html, /name="token_id" value="11111111-2222-3333-4444-555555555555"/);
  // The square and its withdrawal are two forms, and both carry the token: a POST without
  // one is the request the CSRF guard refuses.
  assert.equal((html.match(/name="csrf"/g) ?? []).length, 2);
  assert.doesNotMatch(html, / style=/, "the CSP drops inline style");
  assert.doesNotMatch(html, /<script/, "no client script on a page that shows a credential");
});

test("the token never appears in the page outside the square", () => {
  const html = page({
    token: TOKEN,
    tokenId: "11111111-2222-3333-4444-555555555555",
    expiresAt: "2026-12-07T18:15:00Z",
    qr: provisioningQrSvg(provisioningBundle(BASE)),
  });
  assert.equal(html.includes(TOKEN), false, "the token is written into the markup");
});

test("the page keeps the form when it has something to say", () => {
  const html = page({ error: "Give this phone a name of 1 to 60 characters.", nickname: "A" });
  assert.match(html, /role="alert"/);
  assert.match(html, /value="A"/, "a refused form forgets what was typed");
  assert.match(html, /Show the QR code/);
});

test("withdrawing a square says so", () => {
  const html = page({ notice: "That square has been withdrawn." });
  assert.match(html, /role="status"/);
  assert.match(html, /been withdrawn/);
});

test("the square lasts fifteen minutes, which is what the RPC defaults to", () => {
  // The form does not offer a choice: a longer-lived square is a photograph that stays
  // dangerous, and `rpc_create_provisioning_token_v1` caps at an hour anyway.
  assert.equal(PROVISION_TTL_SECONDS, 900);
});

// --- Nothing is issued for a square that cannot be drawn ------------------------------

test("a deployment without the release's two values cannot be configured", () => {
  const checksum = "a".repeat(43);
  assert.equal(dpcConfigured({ downloadUrl: "https://fdroid.example.test/app.apk", signerChecksum: checksum }), true);
  // Unset is the ordinary state of a developer's .env, and it must read as unconfigured.
  assert.equal(dpcConfigured({ downloadUrl: "", signerChecksum: "" }), false);
  assert.equal(dpcConfigured({}), false);
  // Cleartext to anywhere but this machine is not a download address a token may travel to.
  assert.equal(dpcConfigured({ downloadUrl: "http://fdroid.example.test/app.apk", signerChecksum: checksum }), false);
  assert.equal(dpcConfigured({ downloadUrl: "https://fdroid.example.test/app.apk", signerChecksum: "short" }), false);
  assert.equal(
    dpcConfigured({ downloadUrl: "https://fdroid.example.test/app.apk", signerChecksum: `${checksum}=` }),
    false,
    "a padded checksum is not the base64url the platform compares",
  );
});

test("the route asks whether a square is drawable before it issues a token", () => {
  // A token nobody can scan is a redeemable credential left in the database, so the check
  // has to come first. Reading the handler's own source is the only way to pin an ordering
  // that a live test would have to observe from inside a transaction.
  const route = readFileSync(new URL("../src/routes/provisioning.js", import.meta.url), "utf8");
  const handler = route.slice(route.indexOf("export async function postProvisionQr"));
  const guard = handler.indexOf("if (!zeroTouchConfigured())");
  const issue = handler.indexOf("rpc_create_provisioning_token_v1");
  assert.ok(guard > 0, "the handler checks its configuration");
  assert.ok(issue > 0, "the handler still issues tokens");
  assert.ok(guard < issue, "a token was issued before the page knew it could be drawn");
});
