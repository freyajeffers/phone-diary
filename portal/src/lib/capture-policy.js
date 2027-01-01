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
    // The digest the phone's copy of the policy is signed with, so the page can name
    // where a block came from rather than only which revision number it was.
    policy_sha256: typeof revision?.body_sha256 === "string" ? revision.body_sha256 : null,
    policy_source: revision ? "signed policy" : "projection",
  };
}

/**
 * The facts a reconcile redirect carries, parsed strictly.
 *
 * The redirect is built by this portal, but the URL is a value anyone can type: a count
 * that is not a safe non-negative integer is ignored rather than rendered. Nothing here
 * is trusted enough to write into the page without that check.
 *
 * @param {Record<string, string | undefined>} [query] the request's query string
 * @returns {{failed: boolean, ok: boolean, revision: number | null,
 *   applied: number | null, added: number | null, removed: number | null}}
 */
export function captureReconciliation(query = {}) {
  const readCount = (key) => {
    const value = Number(query[key]);
    return Number.isSafeInteger(value) && value >= 0 ? value : null;
  };
  const failed = query["reconcile-failed"] === "1";
  const revision = readCount("revision");
  const applied = readCount("applied");
  const added = readCount("added");
  const removed = readCount("removed");
  return {
    failed,
    ok:
      !failed &&
      query.reconciled === "1" &&
      revision !== null &&
      applied !== null &&
      added !== null &&
      removed !== null,
    revision,
    applied,
    added,
    removed,
  };
}
