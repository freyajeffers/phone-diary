// The sign-policy handler: the prepared canonical a parent co-signed must come back
// byte-identical, beside the v2 envelope that replaces `canonical` for the phone.
//
// The handler is TypeScript and touches `Deno.serve`/`Deno.env`, so this test bundles
// the real index.ts with esbuild and drives the captured handler under Node with a
// stubbed Deno and a mocked PostgREST. That keeps the assertions on the deployed code
// path — the same operations.js/envelope.mjs/cosign.mjs the Edge Function runs — without
// making Deno a prerequisite of the Node test gate.
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import {
  createHash,
  createPublicKey,
  generateKeyPairSync,
  sign as signBytes,
  verify as verifyBytes,
} from "node:crypto";
import { existsSync } from "node:fs";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { after, test } from "node:test";

import {
  POLICY_DOMAIN,
  UNENROLL_DOMAIN,
  envelopeText,
  normalizeUtcTimestamp,
  unenrollEnvelope,
} from "./envelope.mjs";

const HERE = dirname(fileURLToPath(import.meta.url));
const SOURCE = join(HERE, "index.ts");

// Fixtures. The UUIDs are RFC-shaped so the handler's parser accepts them; the database
// is mocked, so nothing here needs a real Postgres sequence.
const KEY_ID = "w12-key";
const FAMILY_ID = "22222222-2222-4222-8222-222222222222";
const DEVICE_ID = "11111111-1111-4111-8111-111111111111";
const COMMAND_ID = "33333333-3333-4333-8333-333333333333";
const DEVICE_FINGERPRINT = "fp-device-0001";
const PARENT_KEY_ID = "parent-key-0001";
const POLICY_REVISION = 7;
const POLICY_BODY_TEXT = '{"rules":{"apps":[]}}';

// Postgres renders the prepared expiry with microseconds and a literal +00:00; the v2
// envelope must truncate it to milliseconds and Z. The two cannot be confused, which is
// the whole point of carrying both.
const EXPIRES_AT = "2027-01-01T05:46:00.987654+00:00";
const EXPIRES_AT_MILLIS = "2027-01-01T05:46:00.987Z";

const serverKey = generateKeyPairSync("ed25519");
const serverPkcs8 = serverKey.privateKey.export({ type: "pkcs8", format: "der" }).toString("base64");
const serverPublicPem = serverKey.publicKey.export({ type: "spki", format: "pem" }).toString();

const parentKey = generateKeyPairSync("ed25519");
const PARENT_PUBLIC_PEM = parentKey.publicKey.export({ type: "spki", format: "pem" }).toString();

const sha256Hex = (text) => createHash("sha256").update(text, "utf8").digest("hex");
const b64url = (bytes) => Buffer.from(bytes).toString("base64url");
const base64 = (text) => Buffer.from(text, "utf8").toString("base64");

/** The authorization rpc_prepare_unenroll_v1 returns: jsonb text, microseconds, +00:00.
 *
 * The key order mirrors Postgres's jsonb text rendering (keys by length, then bytes) and
 * the expires_at rendering the SQL fixes with to_char, so the fixture has the real shape
 * rather than a plausible one. The handler never parses this text — it signs and returns
 * it verbatim — so a failure means the handler changed the bytes, not that the fixture
 * merely looks like the database. */
function preparedCanonical({ expiresAt = EXPIRES_AT, revision = POLICY_REVISION } = {}) {
  return JSON.stringify({
    kind: "unenroll_device_owner",
    device_id: DEVICE_ID,
    command_id: COMMAND_ID,
    expires_at: expiresAt,
    policy_key_id: KEY_ID,
    policy_revision: revision,
    device_key_fingerprint: DEVICE_FINGERPRINT,
  });
}

/** The same authorization, rendered as the v2 envelope the phone receives instead. */
function envelopeFor(prepared) {
  const authorization = JSON.parse(prepared);
  // The response's `canonical` is the envelope without its domain tag; `signed_payload`
  // carries the tag, which is what the signature covers.
  return envelopeText(
    UNENROLL_DOMAIN,
    unenrollEnvelope({
      commandId: authorization.command_id,
      deviceId: authorization.device_id,
      deviceKeyFingerprint: authorization.device_key_fingerprint,
      expiresAt: authorization.expires_at,
      familyId: FAMILY_ID,
      kind: authorization.kind,
      policyKeyId: authorization.policy_key_id,
      policyRevision: authorization.policy_revision,
    }),
  ).slice(UNENROLL_DOMAIN.length);
}

function cosign(canonical) {
  return {
    parent_key_id: PARENT_KEY_ID,
    scheme: "ed25519",
    signature_b64: b64url(signBytes(null, Buffer.from(canonical, "utf8"), parentKey.privateKey)),
  };
}

function unenrollRequest({ envelopeVersion = 2, parentCosignature, expiresAt = EXPIRES_AT } = {}) {
  return {
    operation: "unenroll_device_owner",
    device_id: DEVICE_ID,
    command_id: COMMAND_ID,
    kind: "unenroll_device_owner",
    ttl_seconds: 600,
    envelope_version: envelopeVersion,
    expires_at: expiresAt,
    ...(parentCosignature ? { parent_cosignature: parentCosignature } : {}),
  };
}

function publishRequest(body = JSON.parse(POLICY_BODY_TEXT)) {
  return { operation: "publish_policy", device_id: DEVICE_ID, body };
}

function installRpcs(routes) {
  const calls = [];
  globalThis.fetch = async (url, init) => {
    const name = new URL(String(url)).pathname.split("/").pop();
    const body = JSON.parse(init.body);
    calls.push({ name, body });
    if (!routes[name]) throw new Error(`unexpected rpc ${name}`);
    return new Response(JSON.stringify(await routes[name](body)), {
      status: 200,
      headers: { "content-type": "application/json" },
    });
  };
  return calls;
}

function callHandler(request) {
  return handler(new Request("http://sign-policy.test/", {
    method: "POST",
    headers: { authorization: "Bearer test-user" },
    body: JSON.stringify(request),
  })).then(async (response) => ({ status: response.status, body: await response.json() }));
}

const ENV = {
  SUPABASE_URL: "http://supabase.test",
  SUPABASE_ANON_KEY: "test-anon-key",
  POLICY_SIGNING_KEY_ID: KEY_ID,
  POLICY_SIGNING_KEY_PKCS8: serverPkcs8,
};
const env = {};
let handler;

/**
 * Compile the handler once. A local esbuild binary wins; otherwise the pinned package is
 * fetched on demand so the test never depends on a global install.
 */
async function bundleHandler() {
  const workdir = await mkdtemp(join(tmpdir(), "sign-policy-handler-"));
  const outfile = join(workdir, "index.mjs");
  const local = [
    join(HERE, "../../../node_modules/.bin/esbuild"),
    join(HERE, "../../../portal/node_modules/.bin/esbuild"),
  ].find((candidate) => existsSync(candidate));
  const args = local
    ? [local, SOURCE, "--bundle", "--format=esm", "--platform=neutral", `--outfile=${outfile}`]
    : ["npx", "--yes", "esbuild@0.28.2", SOURCE, "--bundle", "--format=esm", "--platform=neutral", `--outfile=${outfile}`];
  try {
    execFileSync(args[0], args.slice(1), { stdio: ["ignore", "pipe", "pipe"] });
  } catch (error) {
    const detail = error.stderr?.toString().trim() ?? error.message;
    throw new Error(`could not bundle ${SOURCE} for the Node test: ${detail}`);
  }
  return workdir;
}

const workdir = await bundleHandler();

// The stub must exist before the bundle is imported: index.ts calls Deno.serve at load.
globalThis.Deno = {
  env: { get: (key) => env[key] },
  serve: (captured) => { handler = captured; },
};
await import(pathToFileURL(join(workdir, "index.mjs")).href);
after(() => rm(workdir, { recursive: true, force: true }));

function configureEnv(overrides = {}) {
  Object.assign(env, ENV, overrides);
}

// ---------------------------------------------------------------------------
// unenroll_device_owner, v2
// ---------------------------------------------------------------------------

test("a v2 unenroll returns the prepared canonical byte-identical to the co-signature and the envelope as canonical", async () => {
  const prepared = preparedCanonical();
  configureEnv();
  const calls = installRpcs({
    rpc_signing_context_v1: () => ({
      family_id: FAMILY_ID,
      signing_key_id: KEY_ID,
      envelope_v2: true,
      split_custody_latched: true,
      current_revision: POLICY_REVISION,
    }),
    rpc_prepare_unenroll_v1: (args) => {
      // The named expiry must reach the database verbatim: re-rendering microseconds here
      // would change the bytes the parent's key signed.
      assert.equal(args.p_expires_at, EXPIRES_AT);
      return {
        canonical: prepared,
        sha256: sha256Hex(prepared),
        policy_key_id: KEY_ID,
        policy_revision: POLICY_REVISION,
        device_key_fingerprint: DEVICE_FINGERPRINT,
        expires_at: EXPIRES_AT,
      };
    },
    rpc_parent_key_v1: () => ({
      parent_key_id: PARENT_KEY_ID,
      scheme: "ed25519",
      public_key_pem: PARENT_PUBLIC_PEM,
      rp_id: "portal.test",
    }),
  });

  const { status, body } = await callHandler(unenrollRequest({ parentCosignature: cosign(prepared) }));
  assert.equal(status, 200);

  // The prepared canonical is returned verbatim, not a re-render and not the envelope.
  assert.equal(body.prepared_canonical, prepared);
  assert.equal(body.canonical, envelopeFor(prepared), "canonical is the v2 envelope");
  assert.notEqual(body.canonical, prepared);

  // The envelope carries the same instant at millisecond precision, and only there.
  assert.equal(JSON.parse(body.canonical).expires_at, EXPIRES_AT_MILLIS);
  assert.match(body.prepared_canonical, /"expires_at":"2027-01-01T05:46:00\.987654\+00:00"/);
  assert.doesNotMatch(body.canonical, /987654/);

  // The signed payload is the tag plus the envelope, and the server really signed it.
  const signed = Buffer.from(body.signed_payload, "base64");
  assert.equal(signed.toString("utf8"), `${UNENROLL_DOMAIN}${body.canonical}`);
  assert.equal(body.sha256, sha256Hex(signed.toString("utf8")));
  assert.equal(verifyBytes(null, signed, createPublicKey(serverPublicPem), Buffer.from(body.signature, "base64url")), true);

  // Two different digests, deliberately: body_sha256 names the prepared canonical (the
  // custody challenge), sha256 names the signed envelope.
  assert.equal(body.body_sha256, sha256Hex(prepared));
  assert.equal(body.sha256, sha256Hex(`${UNENROLL_DOMAIN}${body.canonical}`));
  assert.notEqual(body.body_sha256, body.sha256);

  // The co-signature's challenge names the prepared canonical, so the database's
  // "was this signature made for this command" check sees the same bytes the phone verifies.
  assert.equal(body.parent_cosignature.parent_key_id, PARENT_KEY_ID);
  assert.equal(
    body.parent_cosignature.challenge_b64url,
    b64url(createHash("sha256").update(prepared, "utf8").digest()),
  );

  assert.equal(body.envelope_version, 2);
  assert.equal(body.domain, "PD_UNENROLL_V1");
  assert.equal(body.key_id, KEY_ID);
  assert.equal(body.expected_revision, null);
  assert.deepEqual(calls.map((call) => call.name), [
    "rpc_signing_context_v1",
    "rpc_prepare_unenroll_v1",
    "rpc_parent_key_v1",
  ]);
});

test("a co-signature over the re-rendered envelope is refused, so the verified text is the prepared one", async () => {
  const prepared = preparedCanonical();
  const envelope = envelopeFor(prepared);
  configureEnv();
  installRpcs({
    rpc_signing_context_v1: () => ({
      family_id: FAMILY_ID,
      signing_key_id: KEY_ID,
      envelope_v2: true,
      split_custody_latched: true,
      current_revision: POLICY_REVISION,
    }),
    rpc_prepare_unenroll_v1: () => ({
      canonical: prepared,
      sha256: sha256Hex(prepared),
      policy_key_id: KEY_ID,
      policy_revision: POLICY_REVISION,
      device_key_fingerprint: DEVICE_FINGERPRINT,
      expires_at: EXPIRES_AT,
    }),
    rpc_parent_key_v1: () => ({
      parent_key_id: PARENT_KEY_ID,
      scheme: "ed25519",
      public_key_pem: PARENT_PUBLIC_PEM,
      rp_id: "portal.test",
    }),
  });

  // Signing the envelope is exactly what a caller would do if it believed `canonical`
  // were the bytes the parent covers. Refusing it proves the handler verified the
  // prepared text, and that the prepared text is what it hands back.
  const { status, body } = await callHandler(unenrollRequest({ parentCosignature: cosign(envelope) }));
  assert.equal(status, 403);
  assert.equal(body.error, "cosignature_invalid");
});

// ---------------------------------------------------------------------------
// unenroll_device_owner, v1 (no envelope substitution)
// ---------------------------------------------------------------------------

test("a v1 unenroll returns the prepared canonical as the canonical, with no envelope substitution", async () => {
  const prepared = preparedCanonical();
  configureEnv();
  installRpcs({
    rpc_signing_context_v1: () => ({
      family_id: FAMILY_ID,
      signing_key_id: KEY_ID,
      envelope_v2: false,
      split_custody_latched: false,
      current_revision: POLICY_REVISION,
    }),
    rpc_prepare_unenroll_v1: () => ({
      canonical: prepared,
      sha256: sha256Hex(prepared),
      policy_key_id: KEY_ID,
      policy_revision: POLICY_REVISION,
      device_key_fingerprint: DEVICE_FINGERPRINT,
      expires_at: EXPIRES_AT,
    }),
    rpc_parent_key_v1: () => ({
      parent_key_id: PARENT_KEY_ID,
      scheme: "ed25519",
      public_key_pem: PARENT_PUBLIC_PEM,
      rp_id: "portal.test",
    }),
  });

  const { status, body } = await callHandler(unenrollRequest({ envelopeVersion: 1, parentCosignature: cosign(prepared) }));
  assert.equal(status, 200);
  assert.equal(body.envelope_version, 1);
  assert.equal(body.domain, null);
  // v1 signs the authorization text itself; the new key echoes it. Every pre-existing
  // field keeps its name and value — no envelope is substituted.
  assert.equal(body.canonical, prepared);
  assert.equal(body.prepared_canonical, prepared);
  assert.equal(body.signed_payload, base64(prepared));
  assert.equal(body.sha256, sha256Hex(prepared));
  assert.equal(body.body_sha256, sha256Hex(prepared));
  assert.equal(body.expected_revision, null);
  assert.equal(
    body.parent_cosignature.challenge_b64url,
    b64url(createHash("sha256").update(prepared, "utf8").digest()),
  );
  assert.equal(
    verifyBytes(null, Buffer.from(prepared, "utf8"), createPublicKey(serverPublicPem), Buffer.from(body.signature, "base64url")),
    true,
  );
});

// ---------------------------------------------------------------------------
// unlatched: no parent signature required, prepared canonical still returned
// ---------------------------------------------------------------------------

test("an unlatched household without a parent signature still gets the prepared canonical and the v2 envelope", async () => {
  const prepared = preparedCanonical();
  configureEnv();
  installRpcs({
    rpc_signing_context_v1: () => ({
      family_id: FAMILY_ID,
      signing_key_id: KEY_ID,
      envelope_v2: true,
      split_custody_latched: false,
      current_revision: POLICY_REVISION,
    }),
    rpc_prepare_unenroll_v1: () => ({
      canonical: prepared,
      sha256: sha256Hex(prepared),
      policy_key_id: KEY_ID,
      policy_revision: POLICY_REVISION,
      device_key_fingerprint: DEVICE_FINGERPRINT,
      expires_at: EXPIRES_AT,
    }),
  });

  const { status, body } = await callHandler(unenrollRequest());
  assert.equal(status, 200);
  assert.equal(body.prepared_canonical, prepared);
  assert.equal(body.canonical, envelopeFor(prepared));
  assert.equal(body.envelope_version, 2);
  assert.equal(body.parent_cosignature, null);
  assert.equal(body.sha256, sha256Hex(`${UNENROLL_DOMAIN}${body.canonical}`));
});

// ---------------------------------------------------------------------------
// publish_policy: no prepared canonical exists, and the envelope is unchanged
// ---------------------------------------------------------------------------

test("a v2 policy publish carries no prepared canonical and signs the body through its envelope", async () => {
  configureEnv();
  installRpcs({
    rpc_signing_context_v1: () => ({
      family_id: FAMILY_ID,
      signing_key_id: KEY_ID,
      envelope_v2: true,
      split_custody_latched: false,
      current_revision: POLICY_REVISION,
    }),
    rpc_policy_canonical_v1: () => ({
      canonical: POLICY_BODY_TEXT,
      sha256: sha256Hex(POLICY_BODY_TEXT),
    }),
  });

  const { status, body } = await callHandler(publishRequest());
  assert.equal(status, 200);
  assert.equal(
    Object.prototype.hasOwnProperty.call(body, "prepared_canonical"),
    false,
    "a publish has no prepared canonical, so the key is absent rather than null",
  );
  assert.equal(body.envelope_version, 2);
  assert.equal(body.domain, "PD_POLICY_V1");
  assert.equal(body.body_sha256, sha256Hex(POLICY_BODY_TEXT));
  assert.equal(body.expected_revision, POLICY_REVISION);

  const envelope = JSON.parse(body.canonical);
  assert.equal(envelope.envelope_version, 2);
  assert.equal(envelope.policy_version, POLICY_REVISION + 1);
  assert.equal(envelope.body_sha256, sha256Hex(POLICY_BODY_TEXT));
  assert.match(envelope.issued_at, /\.\d{3}Z$/);
  assert.notEqual(body.canonical, POLICY_BODY_TEXT, "the envelope carries the body digest, not the body");

  const signed = Buffer.from(body.signed_payload, "base64");
  assert.equal(signed.toString("utf8"), `${POLICY_DOMAIN}${body.canonical}`);
  assert.equal(body.sha256, sha256Hex(signed.toString("utf8")));
  assert.equal(
    verifyBytes(null, signed, createPublicKey(serverPublicPem), Buffer.from(body.signature, "base64url")),
    true,
  );
});

test("a v1 policy publish returns the body canonical unchanged and carries no prepared canonical", async () => {
  configureEnv();
  installRpcs({
    rpc_signing_context_v1: () => ({
      family_id: FAMILY_ID,
      signing_key_id: KEY_ID,
      envelope_v2: false,
      split_custody_latched: false,
      current_revision: POLICY_REVISION,
    }),
    rpc_policy_canonical_v1: () => ({
      canonical: POLICY_BODY_TEXT,
      sha256: sha256Hex(POLICY_BODY_TEXT),
    }),
  });

  const { status, body } = await callHandler(publishRequest());
  assert.equal(status, 200);
  assert.equal(body.envelope_version, 1);
  assert.equal(body.domain, null);
  assert.equal(body.canonical, POLICY_BODY_TEXT);
  assert.equal(Object.prototype.hasOwnProperty.call(body, "prepared_canonical"), false);
  assert.equal(body.signed_payload, base64(POLICY_BODY_TEXT));
  assert.equal(body.sha256, sha256Hex(POLICY_BODY_TEXT));
  assert.equal(body.body_sha256, sha256Hex(POLICY_BODY_TEXT));
  // v1 has no expected revision: the envelope's revision is what a v2 caller compares.
  assert.equal(body.expected_revision, null);
  assert.equal(
    verifyBytes(null, Buffer.from(POLICY_BODY_TEXT, "utf8"), createPublicKey(serverPublicPem), Buffer.from(body.signature, "base64url")),
    true,
  );
});

// The microseconds case is also asserted directly: a prepared canonical whose expiry
// cannot be reconstructed from the envelope must come back untouched.
test("a prepared canonical with microsecond precision is returned byte-for-byte", async () => {
  const prepared = preparedCanonical({ expiresAt: "2027-06-15T23:59:59.000001+00:00" });
  configureEnv();
  installRpcs({
    rpc_signing_context_v1: () => ({
      family_id: FAMILY_ID,
      signing_key_id: KEY_ID,
      envelope_v2: true,
      split_custody_latched: true,
      current_revision: POLICY_REVISION,
    }),
    rpc_prepare_unenroll_v1: () => ({
      canonical: prepared,
      sha256: sha256Hex(prepared),
      policy_key_id: KEY_ID,
      policy_revision: POLICY_REVISION,
      device_key_fingerprint: DEVICE_FINGERPRINT,
      expires_at: "2027-06-15T23:59:59.000001+00:00",
    }),
    rpc_parent_key_v1: () => ({
      parent_key_id: PARENT_KEY_ID,
      scheme: "ed25519",
      public_key_pem: PARENT_PUBLIC_PEM,
      rp_id: "portal.test",
    }),
  });

  const { status, body } = await callHandler(unenrollRequest({ parentCosignature: cosign(prepared) }));
  assert.equal(status, 200);
  assert.equal(body.prepared_canonical, prepared);
  assert.equal(JSON.parse(body.prepared_canonical).expires_at, "2027-06-15T23:59:59.000001+00:00");
  assert.equal(
    JSON.parse(body.canonical).expires_at,
    normalizeUtcTimestamp("2027-06-15T23:59:59.000001+00:00"),
  );
  assert.equal(
    JSON.parse(body.canonical).expires_at,
    "2027-06-15T23:59:59.000Z",
  );
});