// @ts-check
// What sign-policy is allowed to sign, and what it is allowed to verify.
//
// R12-CR-08: the function used to treat any request without
// `operation === "unenroll_device_owner"` as a policy publish, so an unknown
// operation fell through to the policy path and was signed. It also checked the
// policy's key id only on the unenroll path. Both are fixed by making the
// request vocabulary explicit here: three operations, one shape each, and a
// refusal for anything else. The function body then has no default branch to
// fall into.
//
// W12-02B adds two things to that vocabulary:
//
//   * `parent_cosignature` on the two operations that sign something a parent has to
//     authorise (`publish_policy`, `unenroll_device_owner`). It is passed through as an
//     opaque object and verified by `cosign.mjs` — this module only checks that it is an
//     object, because a shape error there should read as a signature problem.
//   * `cosign_action`, which signs nothing: it verifies a co-signature over a *prepared*
//     destructive action (DELETE_FAMILY, RESET_DEVICE) and records it. The action's own
//     trigger consumes that record, which is why the operation exists at all — there is no
//     envelope to sign for "delete the household".
//
// Kept free of Deno APIs so `node --test` covers it.

// PostgreSQL accepts any hexadecimal UUID layout, including deterministic test
// fixtures whose version/variant bits are zero. The database casts these values
// to uuid before authorization, so rejecting them here would only make the edge
// function stricter than its persistence boundary.
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
/** An ISO-8601 instant with a UTC offset, which is what a canonical `expires_at` carries. */
const EXPIRES_AT_RE = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,6})?(?:Z|[+-]\d{2}:\d{2})$/;

/** The closed set of operations this function knows. */
export const OPERATIONS = Object.freeze([
  "publish_policy",
  "unenroll_device_owner",
  "cosign_action",
]);

/** The two spellings of the unenroll kind the database accepts. */
const UNENROLL_KINDS = Object.freeze(["unenroll_device_owner", "UNENROLL_DEVICE_OWNER"]);

/**
 * @typedef {object} PublishRequest
 * @property {"publish_policy"} operation
 * @property {string} device_id
 * @property {Record<string, unknown>} body
 * @property {number | null} envelope_version
 * @property {Record<string, unknown> | null} parent_cosignature
 */

/**
 * @typedef {object} UnenrollRequest
 * @property {"unenroll_device_owner"} operation
 * @property {string} device_id
 * @property {string} command_id
 * @property {string} kind
 * @property {number} ttl_seconds
 * @property {number | null} envelope_version
 * @property {Record<string, unknown> | null} parent_cosignature
 * @property {string | null} expires_at
 */

/**
 * @typedef {object} CosignActionRequest
 * @property {"cosign_action"} operation
 * @property {string} challenge_id
 * @property {Record<string, unknown>} parent_cosignature
 */

/**
 * @typedef {{ok: true, value: PublishRequest | UnenrollRequest | CosignActionRequest}}
 *   ParsedRequest
 * @typedef {{ok: false, status: number, error: string}} RefusedRequest
 */

/** @param {unknown} value @returns {boolean} */
function isObject(value) {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

/** @param {unknown} value */
function optionalVersion(value) {
  if (value === undefined || value === null) return null;
  return Number(value);
}

/**
 * A co-signature is either absent or an object. Absence is not an error here because a
 * household that is not in split custody sends none; whether it is *required* is a
 * decision the database makes (it owns the latch) and this function asks it.
 *
 * @param {unknown} value
 * @returns {Record<string, unknown> | null | "invalid"}
 */
function optionalCosignature(value) {
  if (value === undefined || value === null) return null;
  return isObject(value) ? /** @type {Record<string, unknown>} */ (value) : "invalid";
}

/**
 * An optional expiry, as the exact text the canonical carries.
 *
 * It exists only on the unenroll path and only so a hardware key can sign the *same* bytes
 * the server will sign: the canonical carries an `expires_at`, and a value stamped twice is
 * two different messages. A string rather than an epoch, because microseconds are part of
 * the canonical and `Math.round`ing them away would be the bug this field exists to avoid.
 * The database clamps it to the lifetime the command asked for, so this is a pass-through
 * rather than a policy.
 *
 * @param {unknown} value
 * @returns {string | "invalid" | null}
 */
function optionalExpiresAt(value) {
  if (value === undefined || value === null || value === "") return null;
  if (typeof value !== "string" || !EXPIRES_AT_RE.test(value)) return "invalid";
  const parsed = Date.parse(value);
  if (!Number.isFinite(parsed)) return "invalid";
  return value;
}

/**
 * Parse and validate the request body.
 *
 * `operation` is optional for `publish_policy` because the portal has always
 * sent `{device_id, body}` and there is no reason to break a caller that names
 * no operation to get the default one. What is *not* optional is that an
 * unrecognised operation refuses — a typo must not be read as "publish".
 *
 * @param {unknown} payload
 * @returns {ParsedRequest | RefusedRequest}
 */
export function parseSignRequest(payload) {
  if (!isObject(payload)) return { ok: false, status: 400, error: "invalid_request" };

  const request = /** @type {Record<string, unknown>} */ (payload);
  const rawOperation = request.operation;
  if (rawOperation !== undefined && rawOperation !== null
    && (typeof rawOperation !== "string" || !OPERATIONS.includes(rawOperation))) {
    return { ok: false, status: 400, error: "unknown_operation" };
  }
  const operation = /** @type {"publish_policy" | "unenroll_device_owner" | "cosign_action"} */ (
    rawOperation ?? "publish_policy"
  );

  if (operation === "cosign_action") {
    const challengeId = request.challenge_id;
    if (typeof challengeId !== "string" || !UUID_RE.test(challengeId)) {
      return { ok: false, status: 400, error: "challenge_id_required" };
    }
    const cosignature = optionalCosignature(request.parent_cosignature);
    if (cosignature === null || cosignature === "invalid") {
      return { ok: false, status: 400, error: "parent_cosignature_required" };
    }
    return { ok: true, value: { operation, challenge_id: challengeId, parent_cosignature: cosignature } };
  }

  const deviceId = request.device_id;
  if (typeof deviceId !== "string" || !UUID_RE.test(deviceId)) {
    return { ok: false, status: 400, error: "device_id_required" };
  }

  const cosignature = optionalCosignature(request.parent_cosignature);
  if (cosignature === "invalid") return { ok: false, status: 400, error: "parent_cosignature_malformed" };

  const expiresAt = optionalExpiresAt(request.expires_at);
  if (expiresAt === "invalid") return { ok: false, status: 400, error: "expires_at_invalid" };

  if (operation === "publish_policy") {
    if (!isObject(request.body)) return { ok: false, status: 400, error: "body_required" };
    if (expiresAt !== null) {
      // A policy has no expiry of its own: the revision is what a phone fetches, and there
      // is nothing here for one to name. Refused rather than ignored, because a caller that
      // sends it has misunderstood which operation it is calling.
      return { ok: false, status: 400, error: "expires_at_not_supported" };
    }
    return {
      ok: true,
      value: {
        operation,
        device_id: deviceId,
        body: /** @type {Record<string, unknown>} */ (request.body),
        envelope_version: optionalVersion(request.envelope_version),
        parent_cosignature: cosignature,
      },
    };
  }

  const commandId = request.command_id;
  if (typeof commandId !== "string" || !UUID_RE.test(commandId)) {
    return { ok: false, status: 400, error: "invalid_unenrollment_request" };
  }
  const kind = request.kind;
  if (typeof kind !== "string" || !UNENROLL_KINDS.includes(kind)) {
    return { ok: false, status: 400, error: "invalid_unenrollment_request" };
  }
  const ttl = request.ttl_seconds;
  if (!Number.isInteger(ttl) || /** @type {number} */ (ttl) < 60 || /** @type {number} */ (ttl) > 86_400) {
    return { ok: false, status: 400, error: "invalid_unenrollment_request" };
  }

  return {
    ok: true,
    value: {
      operation,
      device_id: deviceId,
      command_id: commandId,
      kind,
      ttl_seconds: Number(ttl),
      envelope_version: optionalVersion(request.envelope_version),
      parent_cosignature: cosignature,
      expires_at: expiresAt,
    },
  };
}
