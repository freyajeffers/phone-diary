/**
 * Which credential the anchoring daemon presents, and why it is not the service-role key.
 *
 * The anchoring daemon only reads checkpoint inputs and records an anchor. The database
 * gives that work a narrow role (`pd_witness_worker`: NOBYPASSRLS, no table access, execute
 * on the two witness job functions), and a narrow role is only reachable through a token
 * whose `role` claim names it. `PD_WITNESS_WORKER_TOKEN` lives in the systemd unit's
 * EnvironmentFile with mode 0600.
 */

import { roleOf } from "./worker-token.mjs";

export const REQUIRED_ROLE = "pd_witness_worker";
export const TOKEN_VARIABLE = "PD_WITNESS_WORKER_TOKEN";
export const RETIRED_VARIABLE = "SUPABASE_SERVICE_ROLE_KEY";

export function witnessToken(env = process.env) {
  const token = String(env[TOKEN_VARIABLE] ?? "").trim();
  if (token === "") {
    const retired = String(env[RETIRED_VARIABLE] ?? "").trim();
    if (retired !== "") {
      throw new Error(
        `${RETIRED_VARIABLE} is set but ${TOKEN_VARIABLE} is not: the witness daemon no ` +
          `longer presents a key that bypasses row level security. Mint a ${REQUIRED_ROLE} ` +
          `token with \`SUPABASE_JWT_SECRET=… node tools/ops/worker-token.mjs mint --role ` +
          `${REQUIRED_ROLE}\` and put it in ${TOKEN_VARIABLE} in /etc/phone-diary/witness.env`,
      );
    }
    throw new Error(
      `${TOKEN_VARIABLE} is required: mint one with \`SUPABASE_JWT_SECRET=… node ` +
        `tools/ops/worker-token.mjs mint --role ${REQUIRED_ROLE}\``,
    );
  }
  const role = roleOf(token);
  if (role !== REQUIRED_ROLE) {
    throw new Error(
      `${TOKEN_VARIABLE} names role ${role}; the witness daemon may only present ` +
        `${REQUIRED_ROLE}, so it can call its two job functions and nothing else`,
    );
  }
  return token;
}
