// @ts-check
// Reading a posted form, and comparing two policies.

import { fieldOf } from "../lib/body.js";

/**
 * One field of the request's body, whichever encoding it arrived in.
 *
 * A urlencoded form is parsed into `formBody`; a multipart upload into `multipartBody`
 * (both by `parseFormBody` in the request pipeline, both under a byte cap). A route should
 * not have to know which one it got — the sneakernet import is the only multipart form and
 * it reads its passphrase with the same call every other route uses.
 *
 * @param {any} c @param {string} name
 */
export function formValue(c, name) {
  const body = c.get("formBody");
  if (body) return body.get(name) ?? "";
  return fieldOf(c.get("multipartBody"), name);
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
