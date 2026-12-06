// @ts-check
// Parent push copy — the only words a parent-facing WebPush alert may carry.
//
// Two kinds of push leave this backend and they are not interchangeable:
//
//   * A device wake to a child's phone is content-free by design. It says
//     {"v":1,"t":"sync"} and nothing else, because the distributor is a third
//     party the family did not choose to trust with content (deliver.js).
//   * A parent alert is read by an adult on a screen she owns. It may name the
//     phone and say what happened, because that is the whole point of it — but
//     it must stay calm, honest about what the server can and cannot know, and
//     point at the one page that can act on it.
//
// This module is the second kind and only the second kind. Keeping it apart
// from the wake marker is deliberate: a single "push payload" helper that
// served both would make it possible for a device wake to inherit a sentence
// about a child, which is the one thing the UnifiedPush design refuses.
//
// The copy rules, enforced by notify-push-copy.test.mjs:
//
//   * Plain sentences, no exclamation marks, no alarm words, no blame. Silence
//     is ambiguous — a phone may be off, out of signal, or missing the app —
//     so the sentence says what arrived (or did not) and names the ambiguity
//     only where it would otherwise read as an accusation.
//   * The deep link is a relative path (`/f/:familyId/requests`,
//     `/f/:familyId/devices/:deviceId`), never an absolute URL. A relative path
//     resolves against the portal origin the parent is already signed in to; an
//     absolute one would let stored data choose a host.
//   * The whole payload fits in 3072 UTF-8 bytes. A WebPush record is 4096
//     bytes, the aes128gcm header and frame take 103, so 3072 keeps a margin
//     and leaves room for a service worker that adds its own fields. A long
//     device name or app label is truncated on a code-point boundary with an
//     ellipsis — never mid-character, never by moving the link.

const encoder = new TextEncoder();

/**
 * UTF-8 budget for one serialized parent push payload (title, body, link, tag).
 * See the header for why 3072 rather than the record's 4096.
 */
export const PARENT_PUSH_BYTE_BUDGET = 3072;

/** Device names come from the parent's own typing; keep them to a glanceable phrase. */
export const MAX_DEVICE_NAME_CHARS = 40;

/** An app label is a noun inside a sentence, not a paragraph. */
export const MAX_APP_LABEL_CHARS = 32;

/**
 * @typedef {"time_request" | "limit_reached" | "device_silent"} AlertKind
 *
 * @typedef {object} ParentAlert
 * @property {AlertKind} kind
 * @property {string} familyId
 * @property {string} [deviceId]   required by limit_reached and device_silent
 * @property {string} [deviceName] the name the parent gave the phone
 * @property {number} [minutes]    required by time_request
 * @property {number} [silentSeconds] required by device_silent
 * @property {string} [appLabel]   optional for time_request, used by limit_reached
 *
 * @typedef {object} ParentPush
 * @property {AlertKind} kind
 * @property {string} title
 * @property {string} body
 * @property {string} url
 * @property {string} tag
 */

/**
 * The whole parent-facing vocabulary. A closed list, not a lookup table with a
 * fallback: copy that is not here cannot be sent, so a new alert kind is a
 * deliberate act with tests rather than a sentence invented at a call site.
 *
 * @type {readonly AlertKind[]}
 */
const ALERT_KINDS = Object.freeze(["time_request", "limit_reached", "device_silent"]);

/**
 * Build the calm copy for one parent-facing alert.
 *
 * The vocabulary is closed: an unknown kind throws rather than falling back to
 * a generic sentence, so no caller can invent copy that skips these rules.
 *
 * @param {ParentAlert} alert
 * @returns {ParentPush}
 */
export function parentPushCopy(alert) {
  if (!alert || typeof alert !== "object") {
    throw new Error("parent alert must be an object");
  }
  // Kind first: an unknown vocabulary entry is a programming error and should
  // say so even if the ids beside it are also wrong.
  if (!ALERT_KINDS.includes(alert.kind)) {
    throw new Error(`unknown parent alert kind: ${String(alert.kind)}`);
  }

  const familyId = pathSegment(alert.familyId, "family id");
  const name = displayText(alert.deviceName, MAX_DEVICE_NAME_CHARS, "the phone");

  switch (alert.kind) {
    case "time_request": {
      const minutes = wholeMinutes(alert.minutes);
      const app = displayText(alert.appLabel, MAX_APP_LABEL_CHARS, "");
      const of = app ? ` of ${app}` : "";
      const unit = minutes === 1 ? "minute" : "minutes";
      return {
        kind: alert.kind,
        title: "A phone asked for more time",
        body: sentence(`${name} asked for ${minutes} more ${unit}${of}.`),
        url: `/f/${familyId}/requests`,
        tag: "pd-time-request",
      };
    }

    case "limit_reached": {
      const app = displayText(alert.appLabel, MAX_APP_LABEL_CHARS, "an app");
      return {
        kind: alert.kind,
        title: "A daily limit was reached",
        body: sentence(`${name} reached today's limit for ${app}.`),
        url: deviceLink(familyId, alert.deviceId),
        tag: "pd-limit-reached",
      };
    }

    case "device_silent": {
      const seconds = silentSeconds(alert.silentSeconds);
      return {
        kind: alert.kind,
        title: "A phone has not checked in",
        // "Nothing has arrived" rather than "the phone stopped": the server
        // cannot tell a dead battery from a removed app, and the sentence
        // should not sound like an accusation.
        body: `Nothing has arrived from ${name} for ${calmDuration(seconds)}.`,
        url: deviceLink(familyId, alert.deviceId),
        tag: "pd-device-silent",
      };
    }

    default:
      throw new Error(`unknown parent alert kind: ${String(alert.kind)}`);
  }
}

/**
 * Copy plus the exact bytes to hand to WebPush, already inside the budget.
 *
 * `payload` is the UTF-8 JSON a distributor or service worker receives; `copy`
 * is the same object before encoding, with a truncated sentence if it did not
 * fit. Nothing about the link or the tag is ever shortened.
 *
 * @param {ParentAlert} alert
 * @returns {{copy: ParentPush, payload: Uint8Array, bytes: number, truncated: boolean}}
 */
export function encodeParentPush(alert) {
  const fitted = fitParentPush(parentPushCopy(alert));
  return {
    copy: fitted.copy,
    payload: encoder.encode(JSON.stringify(fitted.copy)),
    bytes: fitted.bytes,
    truncated: fitted.truncated,
  };
}

/**
 * Hold a finished copy to the byte budget.
 *
 * The alert builders cap names and labels, so in normal use this returns the
 * copy untouched — it exists so the promise in the header is enforced on the
 * bytes rather than assumed from those caps. Exported because a test needs to
 * hand it a payload no builder would produce, and because a future caller that
 * assembles copy from a translated catalogue must pass through it too.
 *
 * @param {ParentPush} copy
 * @returns {{copy: ParentPush, bytes: number, truncated: boolean}}
 */
export function fitParentPush(copy) {
  /** @type {Partial<ParentPush>} */
  let payload = { ...copy };
  let bytes = jsonBytes(payload);
  if (bytes <= PARENT_PUSH_BYTE_BUDGET) {
    return { copy: /** @type {ParentPush} */ (payload), bytes, truncated: false };
  }

  let truncated = false;
  // Body before title: the title is the one line a notification shade always
  // shows, and it is already short enough that only a pathological name
  // reaches it.
  for (const field of /** @type {const} */ (["body", "title"])) {
    while (bytes > PARENT_PUSH_BYTE_BUDGET) {
      const current = String(payload[field] ?? "");
      const fieldBytes = byteLength(current);
      if (fieldBytes === 0) break;

      const over = bytes - PARENT_PUSH_BYTE_BUDGET;
      const next = truncateUtf8(current, Math.max(fieldBytes - over - 1, 0));
      payload = { ...payload, [field]: next === current ? "" : next };
      bytes = jsonBytes(payload);
      truncated = true;
    }
  }

  if (bytes > PARENT_PUSH_BYTE_BUDGET) {
    throw new Error(`parent push copy cannot fit ${PARENT_PUSH_BYTE_BUDGET} bytes`);
  }
  return { copy: /** @type {ParentPush} */ (payload), bytes, truncated };
}

/**
 * The relative page a parent alert opens. Exported so a caller can test the
 * link it is about to store without building copy first.
 *
 * @param {string} familyId
 * @param {AlertKind} kind
 * @param {string} [deviceId]
 * @returns {string}
 */
export function parentDeepLink(familyId, kind, deviceId) {
  const family = pathSegment(familyId, "family id");
  switch (kind) {
    case "time_request":
      return `/f/${family}/requests`;
    case "limit_reached":
    case "device_silent":
      return deviceLink(family, deviceId);
    default:
      throw new Error(`unknown parent alert kind: ${String(kind)}`);
  }
}

/**
 * Shorten a string to at most `maxBytes` UTF-8 bytes, on a code-point
 * boundary, ending in an ellipsis when anything was removed.
 *
 * Text that already fits is returned untouched, so this is safe to call from a
 * loop that is only shrinking the one field that overflowed.
 *
 * @param {string} text
 * @param {number} maxBytes
 * @param {string} [ellipsis]
 * @returns {string}
 */
export function truncateUtf8(text, maxBytes, ellipsis = "…") {
  if (byteLength(text) <= maxBytes) return text;
  const ellipsisBytes = byteLength(ellipsis);
  const room = maxBytes - ellipsisBytes;
  if (room < 0) return "";

  let used = 0;
  let out = "";
  // for..of walks code points, so a surrogate pair is kept or dropped whole.
  for (const ch of text) {
    const size = byteLength(ch);
    if (used + size > room) break;
    out += ch;
    used += size;
  }
  return `${out.trimEnd()}${ellipsis}`;
}

/**
 * Capitalise the first code point of a sentence. Device names are inserted at
 * the start of two of the three bodies, and a name may be a fallback like
 * "the phone"; the rest of the name is left exactly as the parent typed it.
 *
 * @param {string} text
 * @returns {string}
 */
function sentence(text) {
  const chars = Array.from(text);
  if (chars.length === 0) return text;
  return `${chars[0].toUpperCase()}${chars.slice(1).join("")}`;
}

/**
 * @param {string} familyId
 * @param {string | undefined} deviceId
 * @returns {string}
 */
function deviceLink(familyId, deviceId) {
  return `/f/${familyId}/devices/${pathSegment(deviceId, "device id")}`;
}

/**
 * Identifiers are path segments, so they are held to the alphabet identifiers
 * actually use. This is what stops a stored value from walking out of `/f/`.
 *
 * @param {unknown} value
 * @param {string} label
 * @returns {string}
 */
function pathSegment(value, label) {
  const text = typeof value === "string" ? value.trim() : "";
  if (!/^[A-Za-z0-9_-]{1,64}$/.test(text)) {
    throw new Error(`${label} must be a plain identifier`);
  }
  return text;
}

/**
 * A person-readable phrase for the phone, taken from data the parent typed.
 * Control characters and bidi overrides cannot reach a notification shade;
 * quotes and backslashes are dropped so the sentence's UTF-8 length is its
 * length inside the JSON too (nothing gets escaped into extra bytes).
 *
 * @param {unknown} value
 * @param {number} maxChars
 * @param {string} fallback
 * @returns {string}
 */
function displayText(value, maxChars, fallback) {
  const raw = typeof value === "string" ? value : "";
  const cleaned = dropLoneSurrogates(
    raw
      .normalize("NFC")
      .replace(/[\u0000-\u001f\u007f-\u009f\u2028\u2029\u202a-\u202e\u2066-\u2069]/g, " ")
      .replace(/["\\]/g, "")
      .replace(/\s+/g, " ")
      .trim(),
  );
  const shortened = truncateChars(cleaned, maxChars);
  return shortened || fallback;
}

/**
 * @param {string} text
 * @returns {string}
 */
function dropLoneSurrogates(text) {
  let out = "";
  for (const ch of text) {
    const point = ch.codePointAt(0) ?? 0;
    // for..of yields a valid pair as one two-unit string; a lone surrogate
    // arrives here as a single unit and has nowhere to go.
    if (point >= 0xd800 && point <= 0xdfff) continue;
    out += ch;
  }
  return out;
}

/**
 * @param {string} text
 * @param {number} maxChars
 * @returns {string}
 */
function truncateChars(text, maxChars) {
  const chars = Array.from(text);
  if (chars.length <= maxChars) return text;
  return `${chars.slice(0, Math.max(maxChars - 1, 0)).join("").trimEnd()}…`;
}

/**
 * @param {unknown} value
 * @returns {number}
 */
function wholeMinutes(value) {
  if (typeof value !== "number" || !Number.isInteger(value) || value < 1 || value > 1440) {
    throw new Error("minutes must be a whole number between 1 and 1440");
  }
  return value;
}

/**
 * A phone that has been quiet for minutes is not news. An hour is the floor
 * because that is the point at which "silent" stops being normal polling.
 *
 * @param {unknown} value
 * @returns {number}
 */
function silentSeconds(value) {
  if (typeof value !== "number" || !Number.isFinite(value) || value < 3600 || value > 365 * 86400) {
    throw new Error("silentSeconds must be between one hour and one year");
  }
  return Math.floor(value);
}

/**
 * @param {number} seconds
 * @returns {string}
 */
function calmDuration(seconds) {
  if (seconds < 7200) return "an hour";
  if (seconds < 86400) return `${Math.floor(seconds / 3600)} hours`;
  if (seconds < 172800) return "a day";
  return `${Math.floor(seconds / 86400)} days`;
}

/**
 * Shrink the sentence — never the link, never the tag — until the serialized
 * payload fits. Measured rather than estimated: the budget is over the exact
 * bytes that will be sent, so escaping can never push a payload over it.
 *
 * @param {ParentPush} copy
 * @returns {{payload: Partial<ParentPush>, bytes: number, truncated: boolean}}
 */
function fitToBudget(copy) {
  /** @type {Partial<ParentPush>} */
  let payload = { ...copy };
  let bytes = jsonBytes(payload);
  if (bytes <= PARENT_PUSH_BYTE_BUDGET) {
    return { payload, bytes, truncated: false };
  }

  let truncated = false;
  // Body before title: the title is the one line a notification shade always
  // shows, and it is already short enough that only a pathological name
  // reaches it.
  for (const field of /** @type {const} */ (["body", "title"])) {
    while (bytes > PARENT_PUSH_BYTE_BUDGET) {
      const current = String(payload[field] ?? "");
      const fieldBytes = byteLength(current);
      if (fieldBytes === 0) break;

      const over = bytes - PARENT_PUSH_BYTE_BUDGET;
      const next = truncateUtf8(current, Math.max(fieldBytes - over - 1, 0));
      payload = { ...payload, [field]: next === current ? "" : next };
      bytes = jsonBytes(payload);
      truncated = true;
    }
  }

  if (bytes > PARENT_PUSH_BYTE_BUDGET) {
    throw new Error(`parent push copy cannot fit ${PARENT_PUSH_BYTE_BUDGET} bytes`);
  }
  return { payload, bytes, truncated };
}

/**
 * @param {unknown} value
 * @returns {number}
 */
function jsonBytes(value) {
  return byteLength(JSON.stringify(value));
}

/**
 * @param {string} text
 * @returns {number}
 */
function byteLength(text) {
  return encoder.encode(text).length;
}
