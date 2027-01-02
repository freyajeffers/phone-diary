// @ts-check
// Copying a policy from one device in the family to another.
//
// Pure transformation: loads a source revision body, removes any device-bound
// identifiers if present, and returns a clean policy body ready for preview,
// safety linting, and confirmation through the normal signed publish path.

/** Top-level keys that identify a specific device or signed revision rather than rules. */
const TOP_LEVEL_DEVICE_KEYS = new Set([
  "device_id",
  "deviceId",
  "enrollment_id",
  "enrollmentId",
  "key_fingerprint",
  "keyFingerprint",
  "signing_key_id",
  "signingKeyId",
  "body_sha256",
  "bodySha256",
  "revision",
  "published_at",
  "publishedAt",
]);

/** Keys inside managed-device blocks that belong only to one physical handset. */
const NESTED_DEVICE_KEYS = new Set([
  "device_id",
  "deviceId",
  "enrollment_id",
  "enrollmentId",
  "key_fingerprint",
  "keyFingerprint",
  "serial",
  "imei",
  "android_id",
  "androidId",
]);

/**
 * Deep-clone a JSON value while stripping device-specific keys at the root and in
 * known nested blocks.
 *
 * @param {any} value
 * @param {boolean} isRoot
 * @returns {any}
 */
function stripDeviceIdentifiers(value, isRoot) {
  if (Array.isArray(value)) {
    return value.map((item) => stripDeviceIdentifiers(item, false));
  }
  if (!value || typeof value !== "object") {
    return value;
  }
  const blocked = isRoot ? TOP_LEVEL_DEVICE_KEYS : NESTED_DEVICE_KEYS;
  /** @type {Record<string, any>} */
  const out = {};
  for (const [key, entry] of Object.entries(value)) {
    if (blocked.has(key)) continue;
    out[key] = stripDeviceIdentifiers(entry, false);
  }
  return out;
}

/**
 * Prepare a source device's policy body for preview and publish onto another device.
 *
 * Preserves app budgets, exceptions (ensuring emergency calling is present), capture
 * intervals, collection requirements, trust level, and managed-device settings while
 * stripping any device-bound identifiers.
 *
 * @param {any} sourceBody
 * @returns {Record<string, any>}
 */
export function prepareCopiedPolicy(sourceBody) {
  const base =
    sourceBody && typeof sourceBody === "object" && !Array.isArray(sourceBody)
      ? stripDeviceIdentifiers(sourceBody, true)
      : {};

  const rules =
    base.rules && typeof base.rules === "object" && !Array.isArray(base.rules)
      ? { ...base.rules }
      : {};

  const exceptions = Array.isArray(rules.exceptions) ? [...rules.exceptions] : [];
  if (!exceptions.some((entry) => entry && entry.kind === "emergency_calling")) {
    exceptions.push({ kind: "emergency_calling" });
  }
  rules.exceptions = exceptions;

  return {
    ...base,
    rules,
  };
}

/**
 * Short counts for the copy-policy preview banner.
 *
 * @param {any} body
 * @returns {{appCount: number, hasBedtime: boolean, hasManagedControls: boolean, requiredCategories: number}}
 */
export function copiedPolicySummary(body) {
  const apps = Array.isArray(body?.rules?.apps)
    ? body.rules.apps.filter((a) => a?.package && Number.isFinite(Number(a.daily_budget_seconds)))
    : [];
  const managed = body?.device_owner ?? body?.rules?.device_owner ?? null;
  const hasBedtime = Boolean(
    managed?.bedtime?.start && managed?.bedtime?.end,
  );
  const hasManagedControls = Boolean(managed && typeof managed === "object" && Object.keys(managed).length > 0);
  const required = Array.isArray(body?.rules?.collection?.required)
    ? body.rules.collection.required.length
    : 0;
  return {
    appCount: apps.length,
    hasBedtime,
    hasManagedControls,
    requiredCategories: required,
  };
}
