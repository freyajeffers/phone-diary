// @ts-check
// `/attest` — the one place a phone proves what hardware it is (§19.3, §19.8).
//
// Deliberately unauthenticated and stateless in the sense that matters: a phone has no
// account before it enrolls, so the endpoints cannot require one, and the server stores
// no chain. What replaces authentication is the challenge — the server mints it, the
// phone creates its attestation key with it, and the chain must echo it back. The
// challenge is single use: its identifier is burned in the database the moment it is
// presented, so a captured token cannot be replayed for its ten-minute life.
//
// Two endpoints, one contract:
//   POST /attest/challenge  { }                                  -> { challenge, challenge_token, expires_at }
//   POST /attest            { challenge_token, chain, app_version } -> { token, security_level, expires_at }
//
// The device never sends a raw secret, and the server never stores a chain. The verdict
// token it hands back (`pda1`) names the attested key (`kfp`) and carries a single-use
// identifier (`jti`) so the database can refuse a second enrollment with the same one.
//
// Everything the verdict depends on fails closed (R12-CR-02/03): a missing signer pin, a
// chain without a verifiable TEE root of trust, an unlocked bootloader, a revoked serial,
// or a revocation list this host could not fetch. A phone that cannot meet those
// conditions still enrolls — it enrolls *unattested*, which is a different thing from
// "attested, believe me".

import { config } from "../env.js";
import { tracedSupabaseFetch } from "../lib/tracing.js";
import {
  issueChallenge,
  newTokenId,
  openToken,
  PACKAGE_NAME,
  sealToken,
  verifyKeyAttestation,
} from "../lib/attest.js";
import { createRevocationCache } from "../lib/attest-crl.js";
import { GOOGLE_ATTESTATION_ROOTS } from "../lib/attest-roots.js";
import { createAttestationStore } from "../lib/attest-store.js";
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
  return [...GOOGLE_ATTESTATION_ROOTS, ...(extra ?? []).map((pem) => ({ pem }))];
}

/** The maximum body a chain request may have: a real chain is a few kilobytes. */
const MAX_BODY_BYTES = 16 * 1024;

/** How long a verdict token is accepted by enrollment. */
const TOKEN_TTL_SECONDS = 900;

/** @type {ReturnType<typeof createRevocationCache> | null} */
let revocationCache = null;

/**
 * Google's revocation list, cached for its `max-age`.
 *
 * A test hands in its own snapshot through the Hono env (`revocationSnapshot`), so the
 * suite never touches the network.
 *
 * @param {import("hono").Context} c
 */
function revocation(c) {
  const injected = c.env?.revocationSnapshot;
  if (injected) return Promise.resolve(injected);
  revocationCache ??= createRevocationCache({
    url: config.attestationCrlUrl,
    timeoutMs: config.attestationCrlTimeoutMs,
  });
  return revocationCache.get();
}

/** @type {ReturnType<typeof createAttestationStore> | null} */
let defaultStore = null;

/**
 * The single-use challenge store. A test injects one through the Hono env.
 *
 * @param {import("hono").Context} c
 */
function challengeStore(c) {
  if (c.env?.attestationStore) return c.env.attestationStore;
  defaultStore ??= createAttestationStore({
    supabaseUrl: config.attestationStoreUrl || config.supabaseUrl,
    anonKey: config.anonKey,
    fetchImpl: tracedSupabaseFetch,
  });
  return defaultStore;
}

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
 * Says so plainly when the deployment cannot verify anything, instead of issuing a token
 * that claims more than the server checked. Enrollment treats this as "no attestation"
 * rather than an error, so the phone still pairs.
 *
 * Three things are required: the HMAC secret, at least one pinned signer digest (an
 * attestation that does not name our signing certificate attests some other app), and a
 * reachable challenge store.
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
  if (!config.attestationSecret || config.attestationSignerDigests.length === 0) {
    return notConfigured(c);
  }

  const issued = issueChallenge(config.attestationSecret);
  return c.json({
    challenge: issued.challenge,
    challenge_token: issued.challenge_token,
    expires_at: issued.expires_at,
  });
}

/**
 * Reads the JSON body with a hard byte cap.
 *
 * `content-length` is a claim, not a fact — a chunked request has none, and a hostile one
 * can understate it — so the cap is enforced while reading. Anything over the limit is
 * 413 and the stream is cancelled rather than drained, which is the difference between
 * refusing a 2 GB body and buffering it first (`R12-PT-03`).
 *
 * @param {import("hono").Context} c
 * @returns {Promise<{status: 200, body: Record<string, unknown>} | {status: 400 | 413}>}
 */
async function readBody(c) {
  const declared = Number(c.req.header("content-length") ?? 0);
  if (Number.isFinite(declared) && declared > MAX_BODY_BYTES) return { status: 413 };

  const stream = c.req.raw.body;
  if (!stream) return { status: 400 };

  const reader = stream.getReader();
  /** @type {Buffer[]} */
  const chunks = [];
  let total = 0;
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      if (!value) continue;
      total += value.byteLength;
      if (total > MAX_BODY_BYTES) {
        await reader.cancel().catch(() => {});
        return { status: 413 };
      }
      chunks.push(Buffer.from(value));
    }
  } catch {
    return { status: 400 };
  } finally {
    reader.releaseLock();
  }

  if (total === 0) return { status: 400 };
  let body;
  try {
    body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
  } catch {
    return { status: 400 };
  }
  if (!body || typeof body !== "object" || Array.isArray(body)) return { status: 400 };
  return { status: 200, body };
}

/** `POST /attest`. */
export async function postAttest(c) {
  if (limited(c, attestLimiter)) return c.res;
  if (!config.attestationSecret || config.attestationSignerDigests.length === 0) {
    return notConfigured(c);
  }

  const measured = await readBody(c);
  if (measured.status === 413) {
    return c.json({ error: "payload_too_large", max_bytes: MAX_BODY_BYTES }, 413);
  }
  if (measured.status !== 200) return c.json({ error: "invalid_request" }, 400);
  const body = measured.body;

  const challengeToken = typeof body.challenge_token === "string" ? body.challenge_token : "";
  const opened = openToken(challengeToken, config.attestationSecret, { kind: "challenge" });
  if (!opened.ok) {
    // `expired` and `bad_signature` are the same answer to a phone: start again.
    return c.json({ error: "challenge_rejected", reason: opened.reason }, 400);
  }

  const challenge = typeof opened.payload.c === "string" ? opened.payload.c : "";
  const jti = typeof opened.payload.j === "string" ? opened.payload.j : "";
  const expiresAt = new Date(Number(opened.payload.exp) * 1000).toISOString();
  const chain = Array.isArray(body.chain) ? body.chain.filter((pem) => typeof pem === "string") : [];
  if (!challenge || !jti || chain.length === 0) return c.json({ error: "invalid_request" }, 400);

  // Spend the challenge before looking at the chain. A refused chain still costs its
  // challenge, so a caller cannot grind candidate chains against one minted value.
  const burned = await challengeStore(c).burnChallenge(jti, expiresAt);
  if (burned === "replay") {
    return c.json({ error: "challenge_replayed" }, 409);
  }
  if (burned === "unavailable") {
    // Fail closed: without the burn there is no replay protection, and answering 200
    // would hand out a verdict this host could not tie to one use.
    return c.json({ error: "attestation_store_unavailable" }, 503);
  }

  const verdict = verifyKeyAttestation({
    chain,
    challenge,
    packageName: PACKAGE_NAME,
    trustedRoots: trustAnchors(),
    allowSoftware: false,
    signerDigests: config.attestationSignerDigests,
    revocation: await revocation(c),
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
      v: 2,
      lvl: verdict.security_level,
      boot: verdict.verified_boot_state,
      app: verdict.package_name ?? PACKAGE_NAME,
      ver: appVersion,
      ch: challenge,
      // The attested key, so the verdict cannot be transplanted onto another key.
      kfp: verdict.key_fp,
      // Single use: enrollment records this identifier and refuses a second one.
      jti: newTokenId(),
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
