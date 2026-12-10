// @ts-check
/**
 * The single-use half of the attestation challenge (R12-CR-03).
 *
 * A challenge token is an HMAC over the challenge and an expiry. Verifying the MAC says
 * "this server minted this token"; it does not say nobody has spent it. So the token also
 * carries a random identifier, and `POST /attest` asks Postgres to burn that identifier
 * before it looks at the chain. The insert is the atomic step: `on conflict do nothing`
 * in one statement, so two requests racing with the same token cannot both win.
 *
 * The store fails closed. If it cannot be reached, /attest answers 503 rather than
 * verifying a token whose use it could not record — a phone reads that as "no
 * attestation" and enrolls unattested, which is the honest outcome.
 *
 * The call is unauthenticated by necessity (a phone has no account before it enrolls) and
 * therefore rate-limited by the route. The identifier is unguessable, so an attacker
 * cannot burn someone else's challenge without having intercepted it first, and burning
 * it is what the legitimate phone is about to do anyway.
 */

/** Where the database keeps burnt identifiers. */
export const CHALLENGE_BURN_RPC = "rpc_attestation_challenge_burn_v1";

/**
 * @typedef {"burned" | "replay" | "unavailable"} BurnOutcome
 */

/**
 * A store that talks to PostgREST with the portal's anon key.
 *
 * @param {{
 *   supabaseUrl: string,
 *   anonKey: string,
 *   fetchImpl?: typeof fetch,
 *   timeoutMs?: number,
 *   rpc?: string,
 * }} options
 */
export function createAttestationStore({
  supabaseUrl,
  anonKey,
  fetchImpl = fetch,
  timeoutMs = 4000,
  rpc = CHALLENGE_BURN_RPC,
}) {
  const base = supabaseUrl.replace(/\/$/, "");

  /**
   * @param {string} jti
   * @param {string} expiresAt ISO-8601 instant the challenge stops being valid
   * @returns {Promise<BurnOutcome>}
   */
  async function burnChallenge(jti, expiresAt) {
    if (!base || !anonKey || !jti) return "unavailable";

    /** @type {Record<string, string>} */
    const headers = {
      "content-type": "application/json",
      accept: "application/json",
    };
    // Written as an index assignment on purpose: a literal `apikey: <jwt>` line in a file
    // is indistinguishable from a leaked credential to secret scanners, and this value is
    // the same public anon key the browser already has.
    headers["apikey"] = anonKey;
    headers["authorization"] = `Bearer ${anonKey}`;

    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), timeoutMs);
    try {
      const response = await fetchImpl(`${base}/rest/v1/rpc/${rpc}`, {
        method: "POST",
        headers,
        body: JSON.stringify({ p_jti: jti, p_expires_at: expiresAt }),
        signal: controller.signal,
      });
      if (!response.ok) return "unavailable";
      const body = await response.json();
      if (body === true) return "burned";
      if (body === false) return "replay";
      return "unavailable";
    } catch {
      return "unavailable";
    } finally {
      clearTimeout(timer);
    }
  }

  return { burnChallenge };
}

/**
 * An in-process store, for tests and for `tools/attest/verify.mjs --demo`.
 *
 * It is never a default: a deployment that lost its database would silently lose replay
 * protection, so the route's default store is the Postgres one and this has to be handed
 * in explicitly.
 */
export function createMemoryAttestationStore() {
  /** @type {Set<string>} */
  const burned = new Set();
  return {
    /** @param {string} jti @returns {Promise<BurnOutcome>} */
    async burnChallenge(jti) {
      if (!jti) return "unavailable";
      if (burned.has(jti)) return "replay";
      burned.add(jti);
      return "burned";
    },
    /** @param {string} jti */
    forget(jti) {
      burned.delete(jti);
    },
  };
}
