// @ts-check
/**
 * Passkey registration, proxied through this server.
 *
 * WebAuthn is a browser API — `navigator.credentials.create()` cannot run anywhere else — but
 * the *session* it needs does not have to be in the browser. The page used to fetch
 * `GET /auth/session/token` and hand the raw Supabase access and refresh tokens to its own
 * JavaScript so the SDK could start the ceremony, which meant a bearer credential for the
 * whole account sat in a page's memory where any injected script could read it. (`R9-PT-05`.)
 *
 * The two halves below are the same two calls GoTrue makes, with the caller's JWT taken from
 * the sealed cookie on this server instead:
 *
 *   1. `options` — GoTrue mints a challenge and returns it with a `challenge_id`.
 *   2. `verify`  — the browser's assertion comes back here and this server forwards it.
 *
 * The page only ever sees a public challenge and never a token. The RP ID and the origin that
 * GoTrue verifies against are the deployment's own, not values a caller can influence: the
 * provider reads them from its own configuration, which is why a hostile page cannot make
 * this portal mint a credential for a domain it does not own.
 */

import { config } from "../env.js";

const TIMEOUT_MS = 10_000;

/**
 * Calls one GoTrue passkey endpoint with the caller's access token.
 *
 * @param {string} path
 * @param {string} accessToken
 * @param {object} [body] omit for a GET
 * @returns {Promise<{ok: boolean, status: number, data: any}>}
 */
async function gotruePasskey(path, accessToken, body) {
  /** @type {Response} */
  let response;
  try {
    response = await fetch(`${config.supabaseUrl}/auth/v1${path}`, {
      method: body === undefined ? "GET" : "POST",
      headers: {
        apikey: config.anonKey,
        ...(accessToken ? { Authorization: `Bearer ${accessToken}` } : {}),
        ...(body === undefined ? {} : { "content-type": "application/json" }),
      },
      ...(body === undefined ? {} : { body: JSON.stringify(body) }),
      signal: AbortSignal.timeout(TIMEOUT_MS),
    });
  } catch {
    return { ok: false, status: 0, data: null };
  }
  const data = await response.json().catch(() => null);
  return { ok: response.ok, status: response.status, data };
}

/**
 * Starts a registration ceremony.
 *
 * @param {string} accessToken
 * @returns {Promise<{challengeId: string, options: any, error: string}>} `error` is "" on success
 */
export async function startPasskeyRegistration(accessToken) {
  const result = await gotruePasskey("/passkeys/registration/options", accessToken, {});
  if (!result.ok) {
    // The provider's own sentence can name internals ("WebAuthn is not enabled for this
    // project"); the page gets a key and reads the sentence it owns.
    return {
      challengeId: "",
      options: null,
      error: result.status === 0 ? "passkey_provider_unreachable" : "passkey_options_failed",
    };
  }
  const challengeId = String(result.data?.challenge_id ?? "");
  const options = result.data?.options;
  if (!challengeId || !options || typeof options !== "object") {
    return { challengeId: "", options: null, error: "passkey_options_failed" };
  }
  return { challengeId, options, error: "" };
}

/**
 * Finishes a registration ceremony with the browser's assertion.
 *
 * The shape check is deliberately shallow: GoTrue is the verifier, and a portal that
 * re-implemented attestation parsing would be a second, worse verifier. What this refuses is
 * a body that is not the shape the endpoint accepts at all, so a malformed request never
 * reaches the provider as a 500.
 *
 * @param {string} accessToken
 * @param {{challengeId: unknown, credential: unknown}} input
 * @returns {Promise<{passkey: any, error: string}>} `error` is "" on success
 */
export async function verifyPasskeyRegistration(accessToken, { challengeId, credential }) {
  const id = String(challengeId ?? "");
  if (!id || id.length > 200) return { passkey: null, error: "passkey_response_invalid" };
  if (!credential || typeof credential !== "object") {
    return { passkey: null, error: "passkey_response_invalid" };
  }

  const result = await gotruePasskey("/passkeys/registration/verify", accessToken, {
    challenge_id: id,
    credential,
  });
  if (!result.ok) {
    return {
      passkey: null,
      error: result.status === 0 ? "passkey_provider_unreachable" : "passkey_verify_failed",
    };
  }
  return { passkey: result.data ?? null, error: "" };
}

/**
 * Starts a WebAuthn authentication ceremony for passkey step-up.
 *
 * @returns {Promise<{challengeId: string, options: any, error: string}>} `error` is "" on success
 */
export async function startPasskeyAuthentication() {
  const result = await gotruePasskey("/passkeys/authentication/options", "", {});
  if (!result.ok) {
    return {
      challengeId: "",
      options: null,
      error: result.status === 0 ? "passkey_provider_unreachable" : "passkey_options_failed",
    };
  }
  const challengeId = String(result.data?.challenge_id ?? "");
  const options = result.data?.options;
  if (!challengeId || !options || typeof options !== "object") {
    return { challengeId: "", options: null, error: "passkey_options_failed" };
  }
  return { challengeId, options, error: "" };
}

/**
 * Verifies a browser WebAuthn assertion directly with GoTrue.
 *
 * Returns the verified user ID and access token (for `amr` freshness inspection) without
 * handing any bearer token to the browser.
 *
 * @param {{challengeId: unknown, credential: unknown}} input
 * @returns {Promise<{userId: string, accessToken: string, error: string}>} `error` is "" on success
 */
export async function verifyPasskeyAuthentication({ challengeId, credential }) {
  const id = String(challengeId ?? "");
  if (!id || id.length > 200) return { userId: "", accessToken: "", error: "passkey_response_invalid" };
  if (!credential || typeof credential !== "object") {
    return { userId: "", accessToken: "", error: "passkey_response_invalid" };
  }

  const result = await gotruePasskey("/passkeys/authentication/verify", "", {
    challenge_id: id,
    credential,
  });
  if (!result.ok) {
    return {
      userId: "",
      accessToken: "",
      error: result.status === 0 ? "passkey_provider_unreachable" : "passkey_verify_failed",
    };
  }
  const userId = String(result.data?.user?.id ?? result.data?.session?.user?.id ?? "");
  const accessToken = String(result.data?.access_token ?? result.data?.session?.access_token ?? "");
  return { userId, accessToken, error: "" };
}

/**
 * The RP ID and origins this deployment holds credentials for.
 *
 * Handed to the page so its own ceremony can be attempted with the right values (a browser
 * needs `rp.id` on creation, and refuses a mismatch). The authoritative check is GoTrue's:
 * these are read-only echoes of this deployment's configuration, never a value supplied by a
 * request, which is why pinning them here is a convenience rather than a control.
 *
 * @param {string} publicBaseUrl
 */
export function passkeyRelyingParty(publicBaseUrl) {
  try {
    const url = new URL(publicBaseUrl);
    return { rpId: url.hostname, origin: url.origin };
  } catch {
    return { rpId: "", origin: "" };
  }
}
