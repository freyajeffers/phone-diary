// @ts-check

const PACKAGE_NAME = /^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$/;

/**
 * Return a new policy document with one capture block changed.
 *
 * The signed document is the authority; the app_capture_blocks table is only its projection.
 * @param {any} body
 * @param {"block"|"unblock"} action
 * @param {string} packageName
 */
export function capturePolicyEdit(body, action, packageName) {
  const pkg = String(packageName ?? "").trim();
  if (!PACKAGE_NAME.test(pkg)) throw new Error("invalid package name");
  if (action !== "block" && action !== "unblock") throw new Error("invalid capture action");

  const current = Array.isArray(body?.rules?.capture?.blocked_apps)
    ? body.rules.capture.blocked_apps.filter((/** @type {unknown} */ value) => typeof value === "string")
    : [];
  const blocked = action === "block"
    ? [...new Set([...current, pkg])]
    : current.filter((value) => value !== pkg);

  return {
    ...body,
    rules: {
      ...(body?.rules ?? {}),
      capture: {
        ...(body?.rules?.capture ?? {}),
        blocked_apps: blocked,
      },
    },
  };
}

/** @param {any} revision @param {any} fallback */
export function captureFromSignedRevision(revision, fallback = {}) {
  const blocked = revision?.body?.rules?.capture?.blocked_apps;
  return {
    ...fallback,
    blocked: Array.isArray(blocked) ? blocked.filter((/** @type {unknown} */ value) => typeof value === "string") : (fallback.blocked ?? []),
    policy_revision: revision?.revision ?? null,
    policy_source: revision ? "signed policy" : "projection",
  };
}
