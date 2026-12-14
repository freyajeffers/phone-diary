import assert from "node:assert/strict";
import { test } from "node:test";

import {
  ALLOWED_ROLES,
  MINIMUM_SECRET_LENGTH,
  expiresAt,
  mint,
  roleOf,
  signatureMatches,
} from "./worker-token.mjs";
import { REQUIRED_ROLE, TOKEN_VARIABLE, embedToken } from "./embed-credential.mjs";
import {
  REQUIRED_ROLE as WITNESS_ROLE,
  TOKEN_VARIABLE as WITNESS_TOKEN_VARIABLE,
  witnessToken,
} from "./witness-credential.mjs";

const SECRET = "s".repeat(MINIMUM_SECRET_LENGTH);

test("a minted token names the role it was asked for", () => {
  for (const role of ALLOWED_ROLES) {
    assert.equal(roleOf(mint({ role, secret: SECRET })), role);
  }
});

test("the header is an HS256 JWT", () => {
  const [header] = mint({ role: "pd_embed_worker", secret: SECRET }).split(".");
  assert.deepEqual(JSON.parse(Buffer.from(header, "base64url").toString()), {
    alg: "HS256",
    typ: "JWT",
  });
});

test("a service-role token cannot be minted by mistake", () => {
  for (const role of ["service_role", "anon", "authenticated", "postgres", "pd_backup", ""]) {
    assert.throws(() => mint({ role, secret: SECRET }), /refusing to mint/);
  }
  assert.throws(() => mint({ secret: SECRET }), /refusing to mint/);
});

test("a short signing secret is refused", () => {
  assert.throws(
    () => mint({ role: "pd_embed_worker", secret: "short" }),
    /at least 32 characters/,
  );
  assert.throws(() => mint({ role: "pd_embed_worker" }), /at least 32 characters/);
});

test("the expiry is derived from the requested lifetime", () => {
  const now = 1_700_000_000_000;
  const token = mint({ role: "pd_embed_worker", secret: SECRET, ttlSeconds: 600, now });
  assert.equal(expiresAt(token), Math.floor(now / 1000) + 600);
});

test("a token signed with another secret does not verify", () => {
  const token = mint({ role: "pd_embed_worker", secret: SECRET });
  assert.equal(signatureMatches(token, SECRET), true);
  assert.equal(signatureMatches(token, "x".repeat(MINIMUM_SECRET_LENGTH)), false);
  assert.equal(signatureMatches(token, undefined), false);
});

test("a malformed token is refused rather than read as anonymous", () => {
  assert.throws(() => roleOf("not-a-jwt"), /three dot-separated parts/);
  assert.throws(() => roleOf("a.%%%.c"), /not JSON/);
  assert.throws(() => roleOf(`a.${Buffer.from("{}").toString("base64url")}.c`), /no role claim/);
  assert.throws(() => roleOf(undefined), /three dot-separated parts/);
});

// --- the embedder's own check (R12-SC-05) --------------------------------------------
// The worker cannot verify a signature (PostgREST holds the secret), but it can refuse a
// credential that is not for it — which is the mistake that actually happens: a key copied
// into the wrong environment file.

test("the embedder presents the token it was given", () => {
  const token = mint({ role: REQUIRED_ROLE, secret: SECRET });
  assert.equal(embedToken({ [TOKEN_VARIABLE]: token }), token);
});

test("an absent token is a sentence, not an anonymous call", () => {
  assert.throws(() => embedToken({}), /PD_EMBED_WORKER_TOKEN is required/);
  assert.throws(() => embedToken({ [TOKEN_VARIABLE]: "  " }), /is required/);
});

test("the retired service-role key is named, and never used", () => {
  assert.throws(
    () => embedToken({ SUPABASE_SERVICE_ROLE_KEY: "service-role-key" }),
    /no longer presents a key that bypasses row level security/,
  );
  // Even beside a valid token, the presence of the old key does not change what is sent.
  const token = mint({ role: REQUIRED_ROLE, secret: SECRET });
  assert.equal(
    embedToken({ [TOKEN_VARIABLE]: token, SUPABASE_SERVICE_ROLE_KEY: "service-role-key" }),
    token,
  );
});

test("a token minted for another worker is refused by name", () => {
  const push = mint({ role: "pd_push_worker", secret: SECRET });
  assert.throws(() => embedToken({ [TOKEN_VARIABLE]: push }), /names role pd_push_worker/);
});

test("a token that is not a JWT is refused before it is sent", () => {
  assert.throws(
    () => embedToken({ [TOKEN_VARIABLE]: "not-a-jwt" }),
    /three dot-separated parts/,
  );
});


// --- the anchoring daemon's own check (KB-W12-02E) -----------------------------------
test("the witness daemon presents a pd_witness_worker token and nothing else", () => {
  const token = mint({ role: WITNESS_ROLE, secret: SECRET });
  assert.equal(witnessToken({ [WITNESS_TOKEN_VARIABLE]: token }), token);
  assert.throws(
    () => witnessToken({ SUPABASE_SERVICE_ROLE_KEY: "service-role-key" }),
    /no longer presents a key that bypasses row level security/,
  );
  const embed = mint({ role: "pd_embed_worker", secret: SECRET });
  assert.throws(
    () => witnessToken({ [WITNESS_TOKEN_VARIABLE]: embed }),
    /names role pd_embed_worker/,
  );
});
