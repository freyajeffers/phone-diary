// @ts-check
// Three versions of one policy: base, theirs, mine — and what a parent must decide.
//
// The editor used to re-read `current_revision` at publish time, so the optimistic lock in
// `rpc_publish_policy_v1` could never fire from the portal: a co-parent who published while
// this parent was editing was silently overwritten. The form now carries the revision it
// was drawn from, and a refusal means three documents exist:
//
//   base    — the revision this form was rendered from (what she started editing)
//   theirs  — the revision a co-parent published in the meantime
//   mine    — what this form posted
//
// Most changes do not collide. A field only she touched is kept, a field only the co-parent
// touched takes their value, and a field neither touched stays as it was. Only the fields
// both changed, differently, need a human decision — and those are exactly the ones the
// merge page asks about. Applying this here rather than in the route means the arithmetic
// is testable without a database, a request, or a clock.
//
// Identity, not position: `rules.apps` is a list of per-package rules, so it is compared
// by `package`, never by index. Reordering two rows is not a conflict, and a package one
// parent added and the other removed is.

import { stableStringify } from "../routes/form-values.js";

/**
 * @typedef {{path: string[], theirs: unknown, mine: unknown, base: unknown}} PolicyConflict
 */

/** A value is "absent" when the key is not there at all; JSON has no undefined. */
const ABSENT = Symbol.for("pd.policy.absent");

/**
 * @param {unknown} value
 * @returns {unknown}
 */
function present(value) {
  return value === undefined ? ABSENT : value;
}

/**
 * Equal including absence, and with object keys in a fixed order.
 *
 * @param {unknown} a
 * @param {unknown} b
 * @returns {boolean}
 */
function same(a, b) {
  const left = present(a);
  const right = present(b);
  if (left === ABSENT || right === ABSENT) return left === right;
  return stableStringify(left) === stableStringify(right);
}

/**
 * @param {unknown} value
 * @returns {value is Record<string, unknown>}
 */
function isObject(value) {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

/**
 * @param {unknown} value
 * @returns {unknown}
 */
function clone(value) {
  return value === undefined ? undefined : JSON.parse(JSON.stringify(value));
}

/**
 * @param {Record<string, unknown>} target
 * @param {string[]} path
 * @param {unknown} value
 */
function assign(target, path, value) {
  let node = target;
  for (let index = 0; index < path.length - 1; index += 1) {
    const key = path[index];
    const next = node[key];
    if (!isObject(next)) {
      if (value === ABSENT) return;
      node[key] = {};
    }
    node = /** @type {Record<string, unknown>} */ (node[key]);
  }
  const last = path[path.length - 1];
  if (value === ABSENT) delete node[last];
  else node[last] = clone(value);
}

/**
 * `rules.apps` is a list of rules, one per package. Everything else is compared as a
 * value: a set of providers or a list of exceptions is one decision, not five.
 *
 * @param {string[]} path
 * @returns {boolean}
 */
function isAppList(path) {
  return path.length === 2 && path[0] === "rules" && path[1] === "apps";
}

/**
 * @param {unknown[]} rows
 * @returns {Map<string, Record<string, unknown>>}
 */
function byPackage(rows) {
  /** @type {Map<string, Record<string, unknown>>} */
  const map = new Map();
  for (const row of rows) {
    if (isObject(row) && typeof row.package === "string" && row.package.length > 0) {
      map.set(row.package, row);
    }
  }
  return map;
}

/**
 * @param {unknown} value
 * @returns {unknown[]}
 */
function asArray(value) {
  return Array.isArray(value) ? value : [];
}

/**
 * Merge three policy documents, keeping every change that does not collide and reporting
 * the ones that do.
 *
 * `merged` is the document with every non-conflicting change applied and, for a conflict,
 * the *base* value until a choice is made — so a caller that renders before deciding can
 * still show the form it will publish.
 *
 * @param {any} base
 * @param {any} theirs
 * @param {any} mine
 * @returns {{merged: any, conflicts: PolicyConflict[]}}
 */
export function threeWayPolicyMerge(base, theirs, mine) {
  /** @type {any} */
  const merged = isObject(base) ? clone(base) : {};
  /** @type {PolicyConflict[]} */
  const conflicts = [];
  walk(base, theirs, mine, [], merged, conflicts);
  return { merged, conflicts };
}

/**
 * @param {unknown} base
 * @param {unknown} theirs
 * @param {unknown} mine
 * @param {string[]} path
 * @param {any} merged
 * @param {PolicyConflict[]} conflicts
 */
function walk(base, theirs, mine, path, merged, conflicts) {
  if (isAppList(path)) {
    const baseRows = byPackage(asArray(base));
    const theirRows = byPackage(asArray(theirs));
    const myRows = byPackage(asArray(mine));
    const packages = [...new Set([
      ...baseRows.keys(),
      ...theirRows.keys(),
      ...myRows.keys(),
    ])].sort();

    // A rule is one decision — this package, this many minutes — so the row is compared,
    // added and removed as a unit rather than field by field. A parent choosing between
    // two values for one app is one question, and "keep my half of a row" is not a thing
    // the editor can express anyway.
    for (const pkg of packages) {
      const baseRow = baseRows.get(pkg);
      const theirRow = theirRows.get(pkg);
      const myRow = myRows.get(pkg);
      const rowPath = [...path, pkg];

      if (same(theirRow, myRow)) {
        setPackage(merged, pkg, myRow);
      } else if (same(baseRow, myRow)) {
        setPackage(merged, pkg, theirRow);
      } else if (same(baseRow, theirRow)) {
        setPackage(merged, pkg, myRow);
      } else {
        conflicts.push({ path: rowPath, base: baseRow, theirs: theirRow, mine: myRow });
      }
    }
    return;
  }

  if (isObject(base) || isObject(theirs) || isObject(mine)) {
    const keys = [...new Set([
      ...Object.keys(isObject(base) ? base : {}),
      ...Object.keys(isObject(theirs) ? theirs : {}),
      ...Object.keys(isObject(mine) ? mine : {}),
    ])].sort();

    for (const key of keys) {
      const nextPath = [...path, key];
      walk(
        isObject(base) ? base[key] : undefined,
        isObject(theirs) ? theirs[key] : undefined,
        isObject(mine) ? mine[key] : undefined,
        nextPath,
        merged,
        conflicts,
      );
    }
    return;
  }

  if (same(mine, theirs)) {
    setPath(merged, path, mine);
    return;
  }
  if (same(base, mine)) {
    setPath(merged, path, theirs);
    return;
  }
  if (same(base, theirs)) {
    setPath(merged, path, mine);
    return;
  }
  conflicts.push({ path, base, theirs, mine });
}

/**
 * @param {any} merged
 * @param {string[]} path
 * @param {unknown} value
 */
function setPath(merged, path, value) {
  if (path.length === 0) return;
  assign(merged, path, present(value));
}

/**
 * @param {any} merged
 * @param {string} pkg
 */
function removePackage(merged, pkg) {
  const apps = merged?.rules?.apps;
  if (!Array.isArray(apps)) return;
  merged.rules.apps = apps.filter((row) => row?.package !== pkg);
}

/**
 * Put a row back where it belongs, or take it out. Undefined means "this rule is not in
 * the document", which is different from a rule with an empty budget.
 *
 * @param {any} merged
 * @param {string} pkg
 * @param {Record<string, unknown> | undefined} row
 */
function setPackage(merged, pkg, row) {
  if (row === undefined) removePackage(merged, pkg);
  else putPackage(merged, row);
}

/**
 * @param {any} merged
 * @param {Record<string, unknown>} row
 */
function putPackage(merged, row) {
  if (!isObject(merged.rules)) merged.rules = {};
  const apps = Array.isArray(merged.rules.apps) ? merged.rules.apps : [];
  const index = apps.findIndex(
    (/** @type {any} */ entry) => entry?.package === row.package,
  );
  const copy = clone(row);
  if (index >= 0) apps[index] = copy;
  else apps.push(copy);
  merged.rules.apps = apps;
}

/**
 * Apply the parent's choices to a merge result.
 *
 * `choices[i]` is `"theirs"` or anything else for `"mine"`, matched to `conflicts[i]` by
 * position — the page and this function walk the same three documents in the same order,
 * so a position is a stable name and a path never has to be parsed out of a form field.
 *
 * @param {any} base
 * @param {any} theirs
 * @param {any} mine
 * @param {ReadonlyArray<string>} choices
 * @returns {{body: any, conflicts: PolicyConflict[], resolved: number}}
 */
export function resolvePolicyMerge(base, theirs, mine, choices) {
  const { merged, conflicts } = threeWayPolicyMerge(base, theirs, mine);
  let resolved = 0;
  conflicts.forEach((conflict, index) => {
    const choice = String(choices[index] ?? "mine");
    const value = choice === "theirs" ? conflict.theirs : conflict.mine;
    if (conflict.path.length >= 2 && conflict.path[0] === "rules" && conflict.path[1] === "apps"
      && conflict.path.length === 3) {
      setPackage(merged, conflict.path[2], /** @type {any} */ (value));
    } else {
      setPath(merged, conflict.path, value);
    }
    resolved += 1;
  });
  return { body: merged, conflicts, resolved };
}
