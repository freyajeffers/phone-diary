// @ts-check
// The offline break-glass code: the four things a parent may ask for, and the sentences
// that describe them.
//
// The ids are a contract with two other implementations — the SQL that derives the code
// and the Kotlin that verifies it — because the scope is the HKDF `info` string. Renaming
// one would silently invalidate every code in flight, so the ids live here once and the
// vector file (`contracts/breakglass-vectors.json`) pins them.

export const BREAKGLASS_SCOPES = [
  {
    id: "bonus_30m",
    label: "30 extra minutes",
    hint: "Adds 30 minutes to the app that is blocked. This is the gentlest code.",
    ownerOnly: false,
  },
  {
    id: "dns_pause_15m",
    label: "Pause the phone for 15 minutes",
    hint: "Pauses every app with a limit, the same as the pause button. Emergency calls still work.",
    ownerOnly: false,
  },
  {
    id: "exit_focus",
    label: "Let the blocked app open",
    hint: "Releases the app that is on screen. The limits themselves are unchanged.",
    ownerOnly: false,
  },
  {
    id: "unenroll",
    label: "Remove this phone (owners only)",
    hint: "The most powerful code. It is never accepted on the child's screen; use this only with the remove-this-phone flow.",
    ownerOnly: true,
  },
];

/** @param {string} id */
export function breakGlassScope(id) {
  return BREAKGLASS_SCOPES.find((scope) => scope.id === id) ?? null;
}

/** @param {string} id */
export function breakGlassScopeLabel(id) {
  return breakGlassScope(id)?.label ?? "";
}

/**
 * The flash key for a refused derivation.
 *
 * PostgREST reports the SQLSTATE and the message together, so the mapping reads the name
 * rather than the number: `PT404` alone would also cover a phone that is simply gone.
 * @param {unknown} error
 */
export function breakGlassErrorKey(error) {
  const message = String(/** @type {any} */ (error)?.message ?? error ?? "");
  if (message.includes("BREAKGLASS_NOT_SET_UP")) return "breakglass-not-set-up";
  if (message.includes("BREAKGLASS_KEK_MISSING")) return "breakglass-unavailable";
  if (message.includes("SCOPE_RETIRED")) return "breakglass-scope-retired";
  if (message.includes("RATE_LIMITED")) return "breakglass-rate-limited";
  if (message.includes("FORBIDDEN")) return "breakglass-forbidden";
  return "breakglass-failed";
}

/**
 * Whether an issued code is still worth showing.
 *
 * The code is minted for one thirty-second step, and the phone accepts the step either
 * side of it. Past that the digits are simply wrong, and a page still showing them would
 * send a parent reading out a code that cannot work.
 * @param {string} expiresAt
 * @param {number} now
 */
export function breakGlassSecondsLeft(expiresAt, now = Date.now()) {
  const end = new Date(String(expiresAt ?? "")).getTime();
  if (!Number.isFinite(end)) return 0;
  return Math.max(0, Math.ceil((end - now) / 1000));
}
