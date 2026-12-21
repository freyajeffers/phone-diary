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

import { readFileSync } from "node:fs";

import { roleOf } from "./worker-token.mjs";

/** The one role this worker may present. Anything else is a refusal, not a downgrade. */
export const REQUIRED_ROLE = "pd_embed_worker";

/**
 * Where the token comes from: never an argument, and never the environment file.
 *
 * The unit passes it as a systemd credential (`LoadCredential=embed-token:…`), which
 * systemd decrypts into a read-only tmpfs at `$CREDENTIALS_DIRECTORY`. The environment
 * file holds the non-secret configuration only, so a `ps` of the unit, a `journalctl -o
 * verbose` of its start line, or a world-readable copy of embed.env has nothing to show.
 */
export const TOKEN_VARIABLE = "PD_EMBED_WORKER_TOKEN";

/** The credential name the unit declares, and the file it appears as. */
export const CREDENTIAL_NAME = "embed-token";

/** Where systemd puts it: `$CREDENTIALS_DIRECTORY/embed-token`. */
export function credentialPath(env = process.env) {
  const directory = String(env.CREDENTIALS_DIRECTORY ?? "").trim();
  return directory === "" ? null : `${directory}/${CREDENTIAL_NAME}`;
}


/**
 * The name the worker used to read. It is recognised only so the refusal can say what to
 * do about it; it is never used as a credential.
 */
export const RETIRED_VARIABLE = "SUPABASE_SERVICE_ROLE_KEY";

/**
 * The token to send, or a throw that names what is wrong.
 *
 * Read from the systemd credential first (`$CREDENTIALS_DIRECTORY/embed-token`), then from
 * `PD_EMBED_WORKER_TOKEN` for the operator who runs the script by hand. The order matters:
 * on the host the credential is the one that exists, and a stale variable left in a shell
 * must not win over it.
 *
 * `env` supplies both the credential directory and the variable, and `readFile` is
 * injectable so the decision can be tested without a real credentials mount.
 */
export function embedToken(env = process.env, readFile = (path) => readFileSync(path, "utf8")) {
  const path = credentialPath(env);
  let token = "";
  if (path !== null) {
    try {
      token = String(readFile(path)).trim();
    } catch (error) {
      throw new Error(
        `cannot read the embedder credential at ${path}: ${error.code ?? error.message}. ` +
          `It is installed by deploy/systemd/install-embed-worker.sh`,
      );
    }
  }
  if (token === "") token = String(env[TOKEN_VARIABLE] ?? "").trim();
  if (token === "") {
    const retired = String(env[RETIRED_VARIABLE] ?? "").trim();
    if (retired !== "") {
      throw new Error(
        `${RETIRED_VARIABLE} is set but no ${REQUIRED_ROLE} credential is: this worker no ` +
          `longer presents a key that bypasses row level security. Mint a ${REQUIRED_ROLE} ` +
          `token with \`SUPABASE_JWT_SECRET=… node tools/ops/worker-token.mjs mint --role ` +
          `${REQUIRED_ROLE}\` and install it with deploy/systemd/install-embed-worker.sh`,
      );
    }
    throw new Error(
      `no ${REQUIRED_ROLE} credential: the unit supplies it as the \`${CREDENTIAL_NAME}\` ` +
        `systemd credential, or set ${TOKEN_VARIABLE} to mint one with \`SUPABASE_JWT_SECRET=… ` +
        `node tools/ops/worker-token.mjs mint --role ${REQUIRED_ROLE}\``,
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
