/**
 * What a control hands to the request that follows it.
 *
 * The portal's one-time secrets — a phone's restore code, an invite link — are issued by
 * a POST and read by the GET that follows. They used to travel in the URL, which puts a
 * live credential in the Location header, in the browser's address bar, and in the
 * history of a shared device (a restore code is enough to take a phone's diary back).
 * They now travel in a short-lived `HttpOnly` cookie the reading page expires as it
 * reads, and this module is the only place that shape is written down.
 *
 * Everything here is pure: a value in, a value out, no request, no clock. `index.js`
 * starts a server at import time and cannot be imported by a test, so the payloads a
 * route depends on have to live somewhere a test can reach.
 */

/** The restore code issued for one device, read once by that device's page. */
export const RESTORE_CODE_COOKIE = "pd_restore_code";

/** The existing-device recovery code issued for one device, read once by its page. */
export const DEVICE_RECOVERY_CODE_COOKIE = "pd_device_recovery_code";

/** The invite token a parent just created, read once by the family overview. */
export const INVITE_CREATED_COOKIE = "pd_invite_created";

/**
 * Two minutes: long enough for a 303 round trip and one page render, short enough that a
 * secret is not sitting in the cookie jar while the parent reads the page aloud.
 */
export const CONTROL_COOKIE_TTL_SECONDS = 120;

/**
 * The alphabet a restore code is drawn from (`rpc_create_restore_code_v1`: no 0/O/1/I).
 * Ten characters today; the range allows the backend to widen it without this rejecting
 * a code the backend itself just issued.
 */
const RESTORE_CODE_SHAPE = /^[A-Za-z0-9]{6,32}$/;

/** Invite tokens are 32 random bytes, base64url, ~43 characters, and at least 16. */
const INVITE_TOKEN_SHAPE = /^[A-Za-z0-9_-]{16,128}$/;

/**
 * One path segment, from a route param, on its way into a cookie Path attribute.
 * Deliberately narrow: `/`, `.`, `%` and `;` in a cookie path are how a secret ends up
 * somewhere other than the page that asked for it.
 */
const PATH_SEGMENT_SHAPE = /^[A-Za-z0-9-]{1,64}$/;

/** @param {unknown} value @returns {value is string} */
function isTimestamp(value) {
  return typeof value === "string" && value.length > 0 && value.length <= 40 && Number.isFinite(Date.parse(value));
}

/**
 * A restore code cookie path: the one device's page, and nothing else.
 *
 * @param {string} familyId
 * @param {string} deviceId
 * @returns {string} `/f/<family>/devices/<device>`, or `""` when either id is not a
 *   plain path segment — the caller should then not set the cookie at all rather than
 *   fall back to `/`.
 */
export function restoreCodePath(familyId, deviceId) {
  const family = String(familyId ?? "");
  const device = String(deviceId ?? "");
  if (!PATH_SEGMENT_SHAPE.test(family) || !PATH_SEGMENT_SHAPE.test(device)) return "";
  return `/f/${family}/devices/${device}`;
}

/**
 * An invite cookie path: the household page that renders the one-time link.
 *
 * @param {string} familyId
 * @returns {string}
 */
export function inviteCreatedPath(familyId) {
  const family = String(familyId ?? "");
  return PATH_SEGMENT_SHAPE.test(family) ? `/f/${family}/household` : "";
}

/**
 * The safe overview target after an invite is accepted.
 *
 * @param {string} familyId
 * @returns {string}
 */
export function inviteAcceptedTarget(familyId) {
  const family = String(familyId ?? "");
  return PATH_SEGMENT_SHAPE.test(family) ? `/f/${family}?notice=joined` : "/";
}

/**
 * The payload is JSON rather than `code|expiry`: a code is drawn from a fixed alphabet
 * today, but a separator that can also appear in a value is a bug waiting for the first
 * change to the alphabet. Hono's cookie helpers encode and decode exactly once, so the
 * value is written as-is.
 *
 * @param {{code: string, expiresAt: string}} issued
 * @returns {string}
 */
export function encodeRestoreCode({ code, expiresAt }) {
  return JSON.stringify({ code: String(code ?? ""), expiresAt: String(expiresAt ?? "") });
}

/**
 * Reads a restore-code cookie back, and refuses anything that is not exactly the shape
 * this portal writes. A tampered or truncated cookie renders nothing rather than
 * half a code.
 *
 * @param {string | undefined | null} raw
 * @returns {{code: string, expiresAt: string} | null}
 */
export function decodeRestoreCode(raw) {
  const value = parseJsonObject(raw);
  if (!value) return null;
  const code = typeof value.code === "string" ? value.code.trim() : "";
  if (!RESTORE_CODE_SHAPE.test(code)) return null;
  if (!isTimestamp(value.expiresAt)) return null;
  return { code, expiresAt: value.expiresAt };
}

/**
 * Whether a decoded restore code may be shown now. Keep the clock injectable so expiry
 * behavior is testable without sleeping, and so an expired cookie can be discarded before
 * its bearer value reaches the rendered page.
 *
 * @param {{code: string, expiresAt: string} | null | undefined} issued
 * @param {number} [now]
 * @returns {boolean}
 */
export function restoreCodeIsFresh(issued, now = Date.now()) {
  if (!issued || !isTimestamp(issued.expiresAt) || !Number.isFinite(now)) return false;
  return Date.parse(issued.expiresAt) > now;
}

/**
 * A recovery code's one-shot payload, as the device page reads it back.
 *
 * The RPC answers with the code, its expiry, the device it is bound to and whether it
 * was reused or newly minted. The cookie carries exactly that answer, filtered: a code
 * is a credential, the target details are what the parent checks it against, and
 * nothing else from the response needs to survive the redirect. `reused` is kept as a
 * separate machine value rather than folded into a sentence, because the page has to
 * say "this is the code you already had" and "this is a new code" differently.
 *
 * @param {any} issued the RPC's jsonb answer
 * @returns {string} the JSON payload the one-shot cookie carries
 */
export function encodeRecoveryCode(issued) {
  const reused = issued?.reused === true;
  const seconds = Number(issued?.seconds_remaining);
  return JSON.stringify({
    code: String(issued?.code ?? ""),
    expires_at: String(issued?.expires_at ?? ""),
    family_id: String(issued?.family_id ?? ""),
    device_id: String(issued?.device_id ?? ""),
    model: String(issued?.model ?? ""),
    nickname: String(issued?.nickname ?? ""),
    recovery_id: String(issued?.recovery_id ?? ""),
    reused,
    // The hardened RPC returns it; the original one does not, and the page computes the
    // countdown from expires_at anyway when it is absent.
    seconds_remaining: Number.isFinite(seconds) && seconds >= 0 ? Math.round(seconds) : null,
  });
}

/** A recovery code as the RPC draws it: one alphabet, no 0/O/1/I. */
const RECOVERY_CODE_SHAPE = /^[A-Za-z0-9]{6,32}$/;

/**
 * Reads a recovery-code cookie back, refusing anything that is not the shape this portal
 * wrote. A tampered or truncated cookie renders nothing rather than half a code.
 *
 * @param {string | undefined | null} raw
 * @returns {{code: string, expires_at: string, family_id: string, device_id: string, model: string, nickname: string, recovery_id: string, reused: boolean, seconds_remaining: number | null} | null}
 */
export function decodeRecoveryCode(raw) {
  const value = parseJsonObject(raw);
  if (!value) return null;
  const code = typeof value.code === "string" ? value.code.trim() : "";
  if (!RECOVERY_CODE_SHAPE.test(code)) return null;
  if (!isTimestamp(value.expires_at)) return null;
  const text = (key) => (typeof value[key] === "string" ? value[key] : "");
  const seconds = Number(value.seconds_remaining);
  return {
    code,
    expires_at: value.expires_at,
    family_id: text("family_id"),
    device_id: text("device_id"),
    model: text("model"),
    nickname: text("nickname"),
    recovery_id: text("recovery_id"),
    reused: value.reused === true,
    seconds_remaining: Number.isFinite(seconds) && seconds >= 0 ? Math.round(seconds) : null,
  };
}

/**
 * Whether a decoded recovery code may be shown now.
 *
 * Same rule as a restore code: an expired one is discarded before its bearer value
 * reaches the rendered page. The clock is injectable so expiry is testable without
 * sleeping.
 *
 * @param {{expires_at: string} | null | undefined} issued
 * @param {number} [now]
 * @returns {boolean}
 */
export function recoveryCodeIsFresh(issued, now = Date.now()) {
  if (!issued || !isTimestamp(issued.expires_at) || !Number.isFinite(now)) return false;
  return Date.parse(issued.expires_at) > now;
}

/**
 * @param {{token: string, expiresAt: string}} issued
 * @returns {string}
 */
export function encodeInviteCreated({ token, expiresAt }) {
  return JSON.stringify({ token: String(token ?? ""), expiresAt: String(expiresAt ?? "") });
}

/**
 * @param {string | undefined | null} raw
 * @returns {{token: string, expiresAt: string} | null}
 */
export function decodeInviteCreated(raw) {
  const value = parseJsonObject(raw);
  if (!value) return null;
  const token = typeof value.token === "string" ? value.token.trim() : "";
  if (!INVITE_TOKEN_SHAPE.test(token)) return null;
  if (!isTimestamp(value.expiresAt)) return null;
  return { token, expiresAt: value.expiresAt };
}

/**
 * The token a parent pasted: the whole link, a link with a query string, or the code on
 * its own. The join form has always accepted all three, and a token that does not look
 * like one is refused here rather than sent to the backend to fail obscurely.
 *
 * @param {string | undefined | null} raw
 * @returns {string} the token, or `""` when the text does not carry one
 */
export function inviteToken(raw) {
  const text = String(raw ?? "").trim();
  if (text === "") return "";
  // Drop a query string or fragment first: the last path segment of
  // `https://host/join/<token>?from=mail#top` is not `<token>?from=mail`.
  const path = text.split(/[?#]/, 1)[0];
  const candidate = path.includes("/") ? (path.split("/").filter(Boolean).pop() ?? "") : path;
  return INVITE_TOKEN_SHAPE.test(candidate) ? candidate : "";
}

/**
 * The link a parent sends. Built from the public base and the token, never stored: a URL
 * kept in a cookie would go stale the moment the portal moves.
 *
 * @param {string} baseUrl
 * @param {string} token
 * @returns {string}
 */
export function inviteLink(baseUrl, token) {
  const base = String(baseUrl ?? "").replace(/\/+$/, "");
  const value = String(token ?? "");
  return INVITE_TOKEN_SHAPE.test(value) ? `${base}/join/${value}` : "";
}

/**
 * @param {string | undefined | null} raw
 * @returns {Record<string, unknown> | null}
 */
function parseJsonObject(raw) {
  if (typeof raw !== "string" || raw.length === 0 || raw.length > 512) return null;
  let parsed;
  try {
    parsed = JSON.parse(raw);
  } catch {
    return null;
  }
  if (parsed === null || typeof parsed !== "object" || Array.isArray(parsed)) return null;
  return parsed;
}

// ---------------------------------------------------------------------------
// A form that expired: where to send the parent, and how long a pause lasts
// ---------------------------------------------------------------------------

/** The query key a refused form comes back with, and the one reason it carries. */
export const FORM_ERROR_QUERY_KEY = "error";
export const SESSION_EXPIRED = "session";

/** A reason code that is safe in a URL and in a lookup table. */
const REASON_SHAPE = /^[a-z0-9-]{1,32}$/;

/**
 * A path this portal may redirect to, or `""` for anything else.
 *
 * A double-submit token that no longer matches is not a security incident — it is an
 * expired tab — and answering it with a 400 page or a silent bounce to the overview
 * loses the page the parent was working on. The answer is a redirect back to where they
 * were, which means the target has to be a path on this origin and nothing else. Parsed
 * through `URL` rather than string tests so `//host`, `/\host`, and the rest of the
 * browser's normalisation are all judged by the same parser the browser uses.
 *
 * @param {string | undefined | null} value
 * @returns {string}
 */
export function sameSitePath(value) {
  const text = String(value ?? "").trim();
  if (text === "" || text.length > 512) return "";
  if (!text.startsWith("/") || text.startsWith("//")) return "";
  if (/[\u0000-\u001f\u007f]/.test(text)) return "";
  try {
    const parsed = new URL(text, "https://portal.invalid");
    if (parsed.origin !== "https://portal.invalid") return "";
    return `${parsed.pathname}${parsed.search}${parsed.hash}`;
  } catch {
    return "";
  }
}

/**
 * A portal session id, as `portal_sessions.id` writes it: a UUID.
 *
 * The value arrives as a route param and goes straight into `rpc_portal_session_end_v1`,
 * whose parameter is a `uuid` — so a malformed one is a Postgres cast error rather than a
 * refusal, and the parent gets a page that says nothing happened for no stated reason.
 * Held to the alphabet Postgres itself accepts, it is refused here instead.
 */
const SESSION_ID_SHAPE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

/**
 * @param {string | undefined | null} value
 * @returns {string} the id, or `""` when the value is not one
 */
export function sessionId(value) {
  const text = String(value ?? "").trim();
  return SESSION_ID_SHAPE.test(text) ? text : "";
}

/**
 * `path` with `?error=session` — or `&error=session` when it already has a query.
 *
 * @param {string | undefined | null} path
 * @param {string} [code]
 * @returns {string} the path to redirect to; `/` when the path is not one of ours
 */
export function formErrorPath(path, code = SESSION_EXPIRED) {
  const target = sameSitePath(path);
  if (!target) return "/";
  const reason = String(code ?? "").trim();
  const query = REASON_SHAPE.test(reason) ? reason : SESSION_EXPIRED;
  const hashAt = target.indexOf("#");
  const address = hashAt === -1 ? target : target.slice(0, hashAt);
  const hash = hashAt === -1 ? "" : target.slice(hashAt);
  return `${address}${address.includes("?") ? "&" : "?"}${FORM_ERROR_QUERY_KEY}=${query}${hash}`;
}

/**
 * Where a theme switch goes back to.
 *
 * The links in the page header carry no `back` (the layout renders them for every page
 * and does not know the path), so a switch used to land on `/` and cost the parent the
 * page they were reading. `Referer` is the obvious fix and an open redirect is the
 * obvious bug: any page can set it. So it is parsed, its origin must be this portal's,
 * and only then does its path survive — and a referer that is the theme route itself is
 * dropped, or a switch would redirect to a switch.
 *
 * @param {{back?: string, referer?: string, baseUrl?: string}} [input]
 * @returns {string}
 */
export function themeBackTarget({ back = "", referer = "", baseUrl = "" } = {}) {
  const explicit = sameSitePath(back);
  if (explicit && !isThemeRoute(explicit)) return explicit;
  const fromReferer = sameOriginRefererPath(referer, baseUrl);
  if (fromReferer && !isThemeRoute(fromReferer)) return fromReferer;
  return "/";
}

/**
 * The path of `referer`, when it is a page on this portal.
 *
 * @param {string | undefined | null} referer
 * @param {string | undefined | null} baseUrl
 * @returns {string} `""` for a missing, cross-origin or malformed referer
 */
export function sameOriginRefererPath(referer, baseUrl) {
  const raw = String(referer ?? "").trim();
  if (raw === "") return "";
  try {
    // Referer is an absolute URL header. Do not resolve a relative value against our
    // origin: a malformed or hand-crafted header must take the safe fallback rather than
    // being granted an origin merely because it happens to start with `/`.
    const base = new URL(String(baseUrl ?? ""));
    const from = new URL(raw);
    if (from.origin === "null" || from.origin !== base.origin) return "";
    return sameSitePath(`${from.pathname}${from.search}`);
  } catch {
    return "";
  }
}

/** @param {string} path */
function isThemeRoute(path) {
  return path.split(/[?#]/, 1)[0] === "/theme";
}

/**
 * The durations the pause control offers.
 *
 * Zero JavaScript: a plain row of chips over a radio group, because a pause is a thing a
 * parent picks in one motion ("an hour, she is at dinner"), not a number to work out in
 * a text field. The device reads the end of a pause from the command's own `expires_at`
 * (`CommandApplier.applyPause`), so the command's TTL is the pause — these values are the
 * only place that conversion is written down.
 *
 * `short` is the chip's own word, because "Until tomorrow (24 hours)" is a sentence and a
 * chip is a label: the full one stays for anything that has room for it.
 *
 * The last preset is a day rather than a wall-clock "tomorrow morning": the portal does
 * not know the phone's bedtime, and a pause that claimed to end at a time it guessed
 * would be a promise the device does not keep.
 *
 * @type {ReadonlyArray<{value: string, minutes: number, label: string, short: string}>}
 */
export const PAUSE_PRESETS = Object.freeze([
  { value: "15", minutes: 15, label: "15 minutes", short: "15m" },
  { value: "30", minutes: 30, label: "30 minutes", short: "30m" },
  { value: "60", minutes: 60, label: "1 hour", short: "1h" },
  { value: "1440", minutes: 1440, label: "Until tomorrow (24 hours)", short: "24h" },
]);

/** What the phone itself used before presets existed (`DEFAULT_PAUSE_MILLIS`). */
export const DEFAULT_PAUSE_MINUTES = 60;

/** `rpc_issue_command_v1` accepts a TTL between one minute and one day. */
const MIN_PAUSE_SECONDS = 60;
const MAX_PAUSE_SECONDS = 86400;

/**
 * The minutes a preset (or a typed number) asks for, clamped to what the backend accepts.
 *
 * A value it cannot read is the default rather than a refusal: the control is a pause,
 * and a pause that silently does nothing is worse than one that lasts an hour.
 *
 * @param {string | number | undefined | null} value
 * @returns {number}
 */
export function pauseMinutes(value) {
  const text = String(value ?? "").trim();
  const preset = PAUSE_PRESETS.find((p) => p.value === text);
  if (preset) return preset.minutes;
  const minutes = Number(text);
  if (!Number.isFinite(minutes) || minutes <= 0) return DEFAULT_PAUSE_MINUTES;
  return Math.max(1, Math.min(MAX_PAUSE_SECONDS / 60, Math.round(minutes)));
}

/**
 * The `p_ttl_seconds` a pause command must carry for the phone to pause this long.
 *
 * @param {string | number | undefined | null} value
 * @returns {number}
 */
export function pauseTtlSeconds(value) {
  const seconds = pauseMinutes(value) * 60;
  return Math.max(MIN_PAUSE_SECONDS, Math.min(MAX_PAUSE_SECONDS, seconds));
}

// ---------------------------------------------------------------------------
// A one-tap snow day or sick day
// ---------------------------------------------------------------------------

/**
 * The two days a parent can press, and the payload each command carries.
 *
 * The phone dates the override itself when it applies the command — a portal session in
 * another timezone must not decide which calendar day a child's phone is having — so the
 * payload names only which kind of day it is.
 */
export const DAY_OVERRIDE_KINDS = Object.freeze(["snow_day", "sick_day"]);

/** Long enough to survive a check-in cycle, short enough that a stale press cannot linger. */
export const DAY_OVERRIDE_TTL_SECONDS = 12 * 60 * 60;

/**
 * The `p_payload` for a day override, or null when the posted word is not one of the two.
 *
 * @param {string | undefined | null} value
 * @returns {{day: string} | null}
 */
export function dayOverridePayload(value) {
  const day = String(value ?? "").trim().toLowerCase();
  return DAY_OVERRIDE_KINDS.includes(day) ? { day } : null;
}

// ---------------------------------------------------------------------------
// The two numbers a command carries
// ---------------------------------------------------------------------------
//
// A command is a kind plus a body plus a lifetime, and every kind uses all three
// differently. Written as nested ternaries in the route they were unreadable and
// untestable; written here they are a table with a test.

/** A per-app override may open for a minute or for a day, and no longer. */
export const MIN_OVERRIDE_MINUTES = 1;
export const MAX_OVERRIDE_MINUTES = 24 * 60;
/** What a parent who typed nothing asked for: the "one hour of research" case. */
export const DEFAULT_OVERRIDE_MINUTES = 60;

/**
 * The body a command carries.
 *
 * Only three kinds have one. A pause deliberately does not: the phone ends a pause at the
 * command's own `expires_at` (`CommandApplier.applyPause`) and reads no minutes field, so a
 * `{minutes}` here would look authoritative and be ignored.
 *
 * @param {string} kind
 * @param {{ minutes?: number, overridePackage?: string, overrideMinutes?: number, lost?: boolean }} input
 * @returns {Record<string, any>}
 */
export function commandPayload(kind, input = {}) {
  switch (kind) {
    case "bonus_time":
      return { minutes: input.minutes };
    case "override_allow":
      return { package: input.overridePackage, minutes: overrideMinutes(input.overrideMinutes) };
    case "lost_mode":
      return { enabled: input.lost === true };
    default:
      return {};
  }
}

/**
 * The `p_ttl_seconds` a command carries.
 *
 * For a pause and an override the TTL *is* the duration — the phone ends both at the
 * command's `expires_at` — so the lifetime and the payload can never disagree. Everything
 * else uses the backend's default hour, and an offboarding authorization keeps the TTL it
 * was signed with.
 *
 * @param {string} kind
 * @param {{ unenrollSeconds?: number, pauseSeconds?: number, overrideMinutes?: number }} input
 * @returns {number}
 */
export function commandTtlSeconds(kind, input = {}) {
  switch (kind) {
    case "unenroll_device_owner":
      return Number(input.unenrollSeconds) || 600;
    case "pause":
      return Number(input.pauseSeconds) || DEFAULT_PAUSE_MINUTES * 60;
    case "override_allow":
      return Math.min(overrideMinutes(input.overrideMinutes) * 60, MAX_PAUSE_SECONDS);
    default:
      return 3600;
  }
}

/**
 * An override length clamped to what the page offers and the backend accepts.
 *
 * @param {string | number | undefined | null} value
 * @returns {number}
 */
export function overrideMinutes(value) {
  const minutes = Math.round(Number(String(value ?? "").trim()));
  if (!Number.isFinite(minutes) || minutes <= 0) return DEFAULT_OVERRIDE_MINUTES;
  return Math.max(MIN_OVERRIDE_MINUTES, Math.min(MAX_OVERRIDE_MINUTES, minutes));
}

// ---------------------------------------------------------------------------
// What a danger action asks a parent to type
// ---------------------------------------------------------------------------
//
// The three actions that end a phone's place in the family were confirmed by typing a
// word the page chose — REMOVE, RESET, UNENROLL — and a word that is true of every phone
// is a word a parent can type without reading which phone is on screen. Two identically
// named handsets and one wrong scroll is all it took to erase the wrong diary.
//
// Reset and Remove now ask for the phone's own name, which is the one string on the page
// that belongs to that phone. UNENROLL stays exactly as it was: it is the `v0.5.3` guard
// that signs a Device Owner offboarding (`signUnenrollment`), the phone checks that same
// word in the signed payload, and changing it would break the authorization the phone
// already verifies. Keeping it here, named once, is what stops a copy sweep from
// "tidying" it away.

/** The word the Device Owner offboarding has asked for since `v0.5.3`. */
export const UNENROLL_CONFIRMATION = "UNENROLL";

/**
 * The words Reset and Remove ask for when a phone has no name to ask for.
 *
 * A device row cannot be nameless (`devices.nickname` is `not null`, 1–60 characters), so
 * this is the branch that keeps a damaged row from making the action impossible rather
 * than a second design. The page and the route both read it from here, so the fallback
 * cannot be one word in the form and another in the check.
 */
export const DANGER_FALLBACK_WORDS = Object.freeze({
  reset: "RESET",
  remove: "REMOVE",
  // Only reachable for a family with no name, which the schema forbids (1–80 chars): the
  // fallback exists so `dangerConfirmationName` always has a word to ask for, not because
  // a nameless family is expected.
  family: "DELETE",
});

/**
 * The string a parent has to type to confirm one danger action.
 *
 * @param {unknown} nickname the phone's own name, as the page prints it
 * @param {string} fallback one of `DANGER_FALLBACK_WORDS`
 * @returns {string}
 */
export function dangerConfirmationName(nickname, fallback) {
  const name = String(nickname ?? "").trim();
  return name === "" ? String(fallback) : name;
}

/**
 * Whether what a parent typed is the name the page asked for.
 *
 * Forgiving about the things a phone keyboard does and a person does not intend — case,
 * leading or trailing space, two spaces where the name has one, the curly apostrophe an
 * iOS keyboard inserts where the name has a straight one — and exact about the letters.
 * An empty expectation never matches: a confirmation that a blank field satisfies would
 * be no confirmation at all.
 *
 * @param {unknown} typed
 * @param {unknown} name
 * @returns {boolean}
 */
export function typedConfirmationMatches(typed, name) {
  const fold = (value) =>
    String(value ?? "")
      .normalize("NFKC")
      .replace(/[\u2018\u2019\u201b`\u00b4]/g, "'")
      .replace(/\s+/g, " ")
      .trim()
      .toLowerCase();
  const expected = fold(name);
  return expected !== "" && fold(typed) === expected;
}
