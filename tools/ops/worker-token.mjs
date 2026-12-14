#!/usr/bin/env node
/**
 * Mint and read the JWT a background worker presents to PostgREST (R12-SC-05).
 *
 * The host timers used to authenticate with `SUPABASE_SERVICE_ROLE_KEY` — a credential that
 * bypasses every policy in the schema — to call two job functions. The database now has
 * narrow roles for this (`pd_embed_worker`, `pd_push_worker`: NOBYPASSRLS, no table access,
 * execute on two functions each), and a narrow role is only reachable through a token whose
 * `role` claim names it. This module is that claim, and nothing more:
 *
 *   - `mint()` refuses any role outside the allowlist, so a service-role token cannot be
 *     produced by a typo;
 *   - `roleOf()` decodes a token without verifying it, which is all the *worker* needs: it
 *     is checking that the secret it was handed is the right shape of credential before it
 *     sends it anywhere;
 *   - verification is the database's job. A token this host cannot forge for another role is
 *     a token PostgREST will still check against its own secret.
 *
 * Usage (the secret comes from the environment, never an argument, never a file we write):
 *
 *   SUPABASE_JWT_SECRET=… node tools/ops/worker-token.mjs mint --role pd_embed_worker
 *   node tools/ops/worker-token.mjs inspect <token>
 */

import { createHmac, timingSafeEqual } from "node:crypto";

/** The roles a host timer may hold. Anything else is a refusal, not a default. */
export const ALLOWED_ROLES = Object.freeze([
  "pd_embed_worker",
  "pd_push_worker",
  "pd_witness_worker",
]);

/** HS256 needs a real secret; a short one is a secret an attacker can brute-force offline. */
export const MINIMUM_SECRET_LENGTH = 32;

const b64url = (value) => Buffer.from(value).toString("base64url");

export function roleOf(token) {
  const parts = String(token ?? "").split(".");
  if (parts.length !== 3) throw new Error("a JWT has three dot-separated parts");
  let payload;
  try {
    payload = JSON.parse(Buffer.from(parts[1], "base64url").toString("utf8"));
  } catch {
    throw new Error("the token's payload is not JSON");
  }
  if (typeof payload?.role !== "string" || payload.role.length === 0) {
    throw new Error("the token carries no role claim");
  }
  return payload.role;
}

export function expiresAt(token) {
  const parts = String(token ?? "").split(".");
  if (parts.length !== 3) throw new Error("a JWT has three dot-separated parts");
  const payload = JSON.parse(Buffer.from(parts[1], "base64url").toString("utf8"));
  return typeof payload.exp === "number" ? payload.exp : null;
}

export function mint({ role, secret, ttlSeconds = 60 * 60 * 24 * 365, now = Date.now() } = {}) {
  if (!ALLOWED_ROLES.includes(role)) {
    throw new Error(
      `refusing to mint a token for ${role ?? "<no role>"}: only ${ALLOWED_ROLES.join(", ")} may be minted here`,
    );
  }
  if (typeof secret !== "string" || secret.length < MINIMUM_SECRET_LENGTH) {
    throw new Error(`the signing secret must be at least ${MINIMUM_SECRET_LENGTH} characters`);
  }
  if (!Number.isInteger(ttlSeconds) || ttlSeconds <= 0) {
    throw new Error("ttlSeconds must be a positive integer");
  }
  const issuedAt = Math.floor(now / 1000);
  const header = b64url(JSON.stringify({ alg: "HS256", typ: "JWT" }));
  const payload = b64url(
    JSON.stringify({ role, iat: issuedAt, exp: issuedAt + ttlSeconds }),
  );
  const signature = createHmac("sha256", secret)
    .update(`${header}.${payload}`)
    .digest("base64url");
  return `${header}.${payload}.${signature}`;
}

export function signatureMatches(token, secret) {
  const parts = String(token ?? "").split(".");
  if (parts.length !== 3 || typeof secret !== "string") return false;
  const expected = createHmac("sha256", secret).update(`${parts[0]}.${parts[1]}`).digest();
  let given;
  try {
    given = Buffer.from(parts[2], "base64url");
  } catch {
    return false;
  }
  return given.length === expected.length && timingSafeEqual(given, expected);
}

function main(argv) {
  const [command, ...rest] = argv;
  if (command === "mint") {
    const roleIndex = rest.indexOf("--role");
    const role = roleIndex === -1 ? undefined : rest[roleIndex + 1];
    const ttlIndex = rest.indexOf("--ttl-seconds");
    const ttlSeconds = ttlIndex === -1 ? undefined : Number(rest[ttlIndex + 1]);
    const token = mint({
      role,
      secret: process.env.SUPABASE_JWT_SECRET,
      ...(ttlSeconds ? { ttlSeconds } : {}),
    });
    process.stdout.write(`${token}\n`);
    return 0;
  }
  if (command === "inspect") {
    const token = rest[0] ?? "";
    process.stdout.write(`role=${roleOf(token)} expires=${new Date((expiresAt(token) ?? 0) * 1000).toISOString()}\n`);
    return 0;
  }
  process.stderr.write(
    "usage: worker-token.mjs mint --role <pd_embed_worker|pd_push_worker> [--ttl-seconds N]\n" +
      "       worker-token.mjs inspect <token>\n",
  );
  return 2;
}

if (import.meta.url === `file://${process.argv[1]}`) {
  try {
    process.exit(main(process.argv.slice(2)));
  } catch (error) {
    process.stderr.write(`${error.message}\n`);
    process.exit(2);
  }
}
