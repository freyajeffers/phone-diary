// @ts-check
// `/attest` — the one place a phone proves what hardware it is (§19.3, §19.8).
//
// Deliberately unauthenticated and stateless. A phone has no account before it enrolls,
// so the endpoints cannot require one; and the answer is a short-lived signed token, so
// there is nothing to store. What replaces authentication is the challenge: the server
// mints it, the phone creates its attestation key with it, and the chain must echo it
// back. A chain captured from a real phone cannot answer a challenge it never saw.
//
// Two endpoints, one contract:
//   POST /attest/challenge  { }                                  -> { challenge, challenge_token, expires_at }
//   POST /attest            { challenge_token, chain, app_version } -> { token, security_level, expires_at }
//
// The device never sends a raw secret, and the server never stores a chain.

import { config } from "../env.js";
import {
  issueChallenge,
  openToken,
  PACKAGE_NAME,
  sealToken,
  verifyKeyAttestation,
} from "../lib/attest.js";
import { GOOGLE_ATTESTATION_ROOTS } from "../lib/attest-roots.js";
import { clientKey, createRateLimiter } from "../lib/rate-limit.js";

/** A challenge is cheap; a caller asking for thousands is not enrolling. */
const challengeLimiter = createRateLimiter({ limit: 60, windowMs: 60_000 });

/** Verification costs a signature check per certificate. */
const attestLimiter = createRateLimiter({ limit: 30, windowMs: 60_000 });

/**
 * The anchors a chain may reach: Google's published roots, plus any PEM a deployment added
 * through `PORTAL_ATTESTATION_EXTRA_ROOTS`. Nothing here can remove an anchor.
 *
 * @returns {{pem: string}[]}
 */
function trustAnchors() {
  const extra = config.attestationExtraRoots.match(
    /-----BEGIN CERTIFICATE-----[\s\S]*?-----END CERTIFICATE-----/g,
  );
  return [
    ...GOOGLE_ATTESTATION_ROOTS,
    ...(extra ?? []).map((pem) => ({ pem })),
  ];
}

/** The maximum body a chain request may have: a real chain is a few kilobytes. */
const MAX_BODY_BYTES = 16 * 1024;

/** How long a verdict token is accepted by enrollment. */
const TOKEN_TTL_SECONDS = 900;

/**
 * @param {import("hono").Context} c
 * @param {ReturnType<typeof createRateLimiter>} limiter
 */
function limited(c, limiter) {
  const key = clientKey(c.req, c.env?.incoming?.socket?.remoteAddress ?? null, config.trustCfProxy);
  const result = limiter.check(key);
  if (result.allowed) return false;
  c.header("Retry-After", String(result.retryAfterSeconds));
  c.json({ error: "rate_limited", retry_after_seconds: result.retryAfterSeconds }, 429);
  return true;
}

/**
 * Says so plainly when the deployment has no signing secret, instead of issuing a token
 * that cannot be verified. Enrollment treats this as "no attestation" rather than an
 * error, so the phone still pairs.
 *
 * @param {import("hono").Context} c
 */
function notConfigured(c) {
  // Returned, not written-and-flagged: a handler that ends on `c.json()` inside a helper
  // and then returns a boolean leaves Hono with no response of its own, and @hono/node-server
  // answers an empty 200. The phone then reads "challenge missing" from a success status.
  return c.json({ error: "attestation_not_configured" }, 503);
}

/** `POST /attest/challenge`. */
export async function postAttestChallenge(c) {
  if (limited(c, challengeLimiter)) return c.res;
  if (!config.attestationSecret) return notConfigured(c);

  const issued = issueChallenge(config.attestationSecret);
  return c.json({
    challenge: issued.challenge,
    challenge_token: issued.challenge_token,
    expires_at: issued.expires_at,
  });
}

/**
 * Reads the JSON body, refusing anything that is not a small JSON object.
 *
 * @param {import("hono").Context} c
 */
async function readBody(c) {
  const declared = Number(c.req.header("content-length") ?? 0);
  if (!Number.isFinite(declared) || declared > MAX_BODY_BYTES) return null;

  let body;
  try {
    body = await c.req.json();
  } catch {
    return null;
  }
  if (!body || typeof body !== "object" || Array.isArray(body)) return null;
  return body;
}

/** `POST /attest`. */
export async function postAttest(c) {
  if (limited(c, attestLimiter)) return c.res;
  if (!config.attestationSecret) return notConfigured(c);

  const body = await readBody(c);
  if (!body) return c.json({ error: "invalid_request" }, 400);

  const challengeToken = typeof body.challenge_token === "string" ? body.challenge_token : "";
  const opened = openToken(challengeToken, config.attestationSecret, { kind: "challenge" });
  if (!opened.ok) {
    // `expired` and `bad_signature` are the same answer to a phone: start again.
    return c.json({ error: "challenge_rejected", reason: opened.reason }, 400);
  }

  const challenge = typeof opened.payload.c === "string" ? opened.payload.c : "";
  const chain = Array.isArray(body.chain) ? body.chain.filter((pem) => typeof pem === "string") : [];
  if (!challenge || chain.length === 0) return c.json({ error: "invalid_request" }, 400);

  const verdict = verifyKeyAttestation({
    chain,
    challenge,
    packageName: PACKAGE_NAME,
    trustedRoots: trustAnchors(),
    allowSoftware: true,
  });

  if (!verdict.accepted) {
    // Reasons are stable codes. The chain itself never appears in a response or a log.
    return c.json({ error: "attestation_rejected", reasons: verdict.reasons }, 422);
  }

  const appVersion = typeof body.app_version === "string" ? body.app_version.slice(0, 40) : null;
  const exp = Math.floor(Date.now() / 1000) + TOKEN_TTL_SECONDS;
  const token = sealToken(
    "attestation",
    {
      v: 1,
      lvl: verdict.security_level,
      boot: verdict.verified_boot_state,
      app: verdict.package_name ?? PACKAGE_NAME,
      ver: appVersion,
      ch: challenge,
      exp,
    },
    config.attestationSecret,
  );

  return c.json({
    token,
    security_level: verdict.security_level,
    verified_boot_state: verdict.verified_boot_state,
    device_locked: verdict.device_locked,
    expires_at: new Date(exp * 1000).toISOString(),
  });
}
