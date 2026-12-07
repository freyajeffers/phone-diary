// @ts-check
// Reading a posted form, and comparing two policies.

/** @param {any} c @param {string} name */
export function formValue(c, name) {
  const body = c.get("formBody");
  return body?.get(name) ?? "";
}

/**
 * JSON with object keys sorted, so two structurally equal policies compare equal
 * regardless of the order the editor happened to build them in.
 *
 * @param {any} value
 * @returns {string}
 */
export function stableStringify(value) {
  if (value === null || typeof value !== "object") return JSON.stringify(value);
  if (Array.isArray(value)) return `[${value.map(stableStringify).join(",")}]`;
  const keys = Object.keys(value).sort();
  return `{${keys.map((k) => `${JSON.stringify(k)}:${stableStringify(value[k])}`).join(",")}}`;
}
