/**
 * Which credential the embedder presents, and why it is not the service-role key
 * (R12-SC-05).
 *
 * `tools/embed-events.mjs` used to read `SUPABASE_SERVICE_ROLE_KEY`: a credential that
 * bypasses every policy in the schema, held by a timer that only needs to call two job
 * functions. KB-S0-1A3 gave the database narrow roles for exactly this (`pd_embed_worker`:
 * NOBYPASSRLS, no table access, execute on two functions), and a narrow role is only
 * reachable through a token whose `role` claim names it.
 *
 * The check here is deliberately the *worker's* check, not a verification: the signature
 * belongs to PostgREST, which holds the secret. What this refuses is the class of mistake
 * that a signature check would also miss until runtime — a service-role token copied into
 * the wrong environment file, a token minted for another worker, a truncated value. A
 * wrong-role token is a refusal here, by name, rather than a 401 from a database an hour
 * later (or worse, a 200 from a credential that was never narrowed at all).
 */

import { roleOf } from "./worker-token.mjs";

/** The one role this worker may present. Anything else is a refusal, not a downgrade. */
export const REQUIRED_ROLE = "pd_embed_worker";

/** Where the token comes from: the unit's EnvironmentFile, never an argument. */
export const TOKEN_VARIABLE = "PD_EMBED_WORKER_TOKEN";

/**
 * The name the worker used to read. It is recognised only so the refusal can say what to
 * do about it; it is never used as a credential.
 */
export const RETIRED_VARIABLE = "SUPABASE_SERVICE_ROLE_KEY";

/**
 * The token to send, or a throw that names what is wrong.
 *
 * `mintCommand` is spelled out because the only reason this fails on a working host is a
 * missing or stale environment file, and the fix belongs in the message.
 */
export function embedToken(env = process.env) {
  const token = String(env[TOKEN_VARIABLE] ?? "").trim();
  if (token === "") {
    const retired = String(env[RETIRED_VARIABLE] ?? "").trim();
    if (retired !== "") {
      throw new Error(
        `${RETIRED_VARIABLE} is set but ${TOKEN_VARIABLE} is not: this worker no longer ` +
          `presents a key that bypasses row level security. Mint a ${REQUIRED_ROLE} token ` +
          `with \`SUPABASE_JWT_SECRET=… node tools/ops/worker-token.mjs mint --role ` +
          `${REQUIRED_ROLE}\` and put it in ${TOKEN_VARIABLE} in /etc/phone-diary/embed.env`,
      );
    }
    throw new Error(
      `${TOKEN_VARIABLE} is required: mint one with \`SUPABASE_JWT_SECRET=… node ` +
        `tools/ops/worker-token.mjs mint --role ${REQUIRED_ROLE}\``,
    );
  }

  // Throws on a value that is not a JWT at all, so a truncated or quoted token is a
  // sentence rather than an empty `role` claim interpreted as anonymous.
  const role = roleOf(token);
  if (role !== REQUIRED_ROLE) {
    throw new Error(
      `${TOKEN_VARIABLE} names role ${role}; this worker may only present ${REQUIRED_ROLE}, ` +
        `so it can call its two job functions and nothing else`,
    );
  }
  return token;
}
