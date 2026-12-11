// @ts-check
// What sign-policy is allowed to sign.
//
// R12-CR-08: the function used to treat any request without
// `operation === "unenroll_device_owner"` as a policy publish, so an unknown
// operation fell through to the policy path and was signed. It also checked the
// policy's key id only on the unenroll path. Both are fixed by making the
// request vocabulary explicit here: two operations, one shape each, and a
// refusal for anything else. The function body then has no default branch to
// fall into.
//
// Kept free of Deno APIs so `node --test` covers it.

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;

/** The closed set of operations this function signs. */
export const OPERATIONS = Object.freeze(["publish_policy", "unenroll_device_owner"]);

/** The two spellings of the unenroll kind the database accepts. */
const UNENROLL_KINDS = Object.freeze(["unenroll_device_owner", "UNENROLL_DEVICE_OWNER"]);

/**
 * @typedef {object} PublishRequest
 * @property {"publish_policy"} operation
 * @property {string} device_id
 * @property {Record<string, unknown>} body
 * @property {number | null} envelope_version
 */

/**
 * @typedef {object} UnenrollRequest
 * @property {"unenroll_device_owner"} operation
 * @property {string} device_id
 * @property {string} command_id
 * @property {string} kind
 * @property {number} ttl_seconds
 * @property {number | null} envelope_version
 */

/**
 * @typedef {{ok: true, value: PublishRequest | UnenrollRequest}} ParsedRequest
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
  const operation = /** @type {"publish_policy" | "unenroll_device_owner"} */ (
    rawOperation ?? "publish_policy"
  );

  const deviceId = request.device_id;
  if (typeof deviceId !== "string" || !UUID_RE.test(deviceId)) {
    return { ok: false, status: 400, error: "device_id_required" };
  }

  if (operation === "publish_policy") {
    if (!isObject(request.body)) return { ok: false, status: 400, error: "body_required" };
    return {
      ok: true,
      value: {
        operation,
        device_id: deviceId,
        body: /** @type {Record<string, unknown>} */ (request.body),
        envelope_version: optionalVersion(request.envelope_version),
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
    },
  };
}
