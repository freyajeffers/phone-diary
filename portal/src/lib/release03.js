// @ts-check
// Release 0.3 vocabulary: the capture kinds, the pause lengths, and the state names a
// parent reads back.
//
// Everything here is a value or a sentence, never a fetch. The page, the routes and the
// tests share this module so that "forty-five minutes" is spelled once and a state the
// database cannot produce is not invented by a renderer.

/**
 * The four things a parent may ask for. A screenshot is listed separately from a photo
 * because it is a different consent on the phone (MediaProjection, not CameraX) and a
 * parent who asked for "a photo of the homework" should not silently receive a screen.
 */
export const MEDIA_KINDS = Object.freeze([
  { id: "photo", label: "Photo", sentence: "One still picture from the camera." },
  { id: "screenshot", label: "Screenshot", sentence: "One picture of the screen, shown on the phone while it is taken." },
  { id: "audio", label: "Audio", sentence: "Up to thirty seconds of sound from the microphone." },
  { id: "video", label: "Video", sentence: "Up to thirty seconds from the camera." },
]);

/**
 * The pause lengths offered as chips. The database accepts anything from one minute to
 * twenty-four hours; these four are the ones a family actually reaches for, and the
 * ceiling is the same 24 hours the migration enforces.
 */
export const PAUSE_CHOICES = Object.freeze([
  { minutes: 15, label: "15 minutes" },
  { minutes: 30, label: "30 minutes" },
  { minutes: 60, label: "1 hour" },
  { minutes: 1440, label: "Until tomorrow" },
]);

export const MAX_PAUSE_SECONDS = 86400;
export const MIN_PAUSE_SECONDS = 60;

/** @param {string} id */
export function mediaKind(id) {
  return MEDIA_KINDS.find((kind) => kind.id === String(id ?? "")) ?? null;
}

/**
 * The seconds a pause chip means, or null when the number is not a pause this server would
 * accept. Returning null rather than a coerced number is the point: `Number("abc")` is NaN
 * and `NaN <= 86400` is false, but `Number("")` is 0, which a careless check would read as
 * "a zero-length pause" and the function would happily send.
 *
 * @param {unknown} minutes
 * @returns {number | null}
 */
export function pauseSeconds(minutes) {
  const raw = String(minutes ?? "").trim();
  if (!/^\d{1,5}$/.test(raw)) return null;
  const value = Number(raw) * 60;
  if (value < MIN_PAUSE_SECONDS || value > MAX_PAUSE_SECONDS) return null;
  return value;
}

/**
 * What a stored request state means to a parent. The vocabulary is closed: a state the
 * database cannot store renders as "unknown" rather than as an empty pill.
 *
 * @param {string} state
 * @returns {{label: string, tone: "ok" | "warn" | "bad" | ""}}
 */
export function mediaStateLabel(state) {
  switch (state) {
    case "pending":
      return { label: "Waiting for the phone", tone: "warn" };
    case "accepted":
      return { label: "The child said yes", tone: "ok" };
    case "completed":
      return { label: "Captured", tone: "ok" };
    case "declined":
      return { label: "The child said no", tone: "" };
    case "permission_denied":
      return { label: "Android refused the permission", tone: "bad" };
    case "expired":
      return { label: "No answer in five minutes", tone: "" };
    default:
      return { label: "unknown", tone: "" };
  }
}

/**
 * Who may press the controls. A viewer sees the page — a pause is not a diary entry — but
 * every control is absent rather than disabled, because a button that can only produce an
 * error teaches a parent to distrust the page.
 *
 * @param {string} role
 */
export function canControlRelease(role) {
  return role === "owner" || role === "parent";
}

/**
 * The sign-offs that are still missing, as the words a banner can use. Both are required;
 * naming only the first would send an operator to a review that unlocks half a feature.
 *
 * @param {{legal?: boolean, storage?: boolean}} gate
 * @returns {string[]}
 */
export function missingSignoffs(gate) {
  /** @type {string[]} */
  const missing = [];
  if (!gate?.legal) missing.push("the California COPPA/CCPA legal review (WP-D4)");
  if (!gate?.storage) missing.push("proof that the media buckets are private (WP-C18)");
  return missing;
}

/**
 * The storage object a signed URL is minted for. Kept here, not in the route, so the test
 * can prove a path is never built twice in two shapes.
 *
 * @param {string} bucket
 * @param {string} path
 */
export function storageObjectUrl(supabaseUrl, bucket, path) {
  const base = String(supabaseUrl ?? "").replace(/\/+$/, "");
  const safePath = String(path ?? "")
    .split("/")
    // "." and ".." are the two segments that can leave the directory they were written in.
    // A path this server builds never contains them; a path a caller passes might.
    .filter((part) => part.length > 0 && part !== "." && part !== "..")
    .map((part) => encodeURIComponent(part))
    .join("/");
  return `${base}/storage/v1/object/sign/${encodeURIComponent(String(bucket ?? ""))}/${safePath}`;
}

/**
 * The manifest a graduation hands over, as a filename. A JSON file that arrives as
 * "download.json" is a file the parent cannot tell apart from the last one.
 *
 * @param {string} nickname
 * @param {Date} [when]
 */
export function graduationFilename(nickname, when = new Date()) {
  const stem = String(nickname ?? "phone")
    .normalize("NFD")
    .replace(/[\u0300-\u036f]/g, "")
    .replace(/[^A-Za-z0-9]+/g, "-")
    .replace(/^-+|-+$/g, "")
    .slice(0, 40)
    .replace(/-+$/, "") || "phone";
  const stamp = when.toISOString().slice(0, 10);
  return `graduation-${stem}-${stamp}.json`;
}

/**
 * Parses strictly validated non-negative integer counts carried in a fallback pause
 * redirect (`?paused=2&total=3`). Rejects anything malformed or out of range so query
 * parameters from outside can never inject arbitrary text into a status banner.
 *
 * @param {unknown} pausedRaw
 * @param {unknown} totalRaw
 * @returns {{paused: number, total: number} | null}
 */
export function parsePauseCounts(pausedRaw, totalRaw) {
  const pText = String(pausedRaw ?? "").trim();
  const tText = String(totalRaw ?? "").trim();
  if (!/^\d{1,4}$/.test(pText) || !/^\d{1,4}$/.test(tText)) return null;
  const paused = Number(pText);
  const total = Number(tText);
  if (!Number.isInteger(paused) || !Number.isInteger(total) || total < 1 || paused < 0 || paused > total) {
    return null;
  }
  return { paused, total };
}

/**
 * Sentence shown when a non-atomic fallback Family Pause queued pause commands for every
 * active phone in the family.
 *
 * @param {number} paused
 * @param {number} total
 * @returns {string}
 */
export function formatFallbackPauseStarted(paused, total) {
  const unit = total === 1 ? "active phone" : "active phones";
  return `Pause command queued for ${paused} of ${total} ${unit}. Each phone applies it on its next check-in and ends the pause on its own clock.`;
}

/**
 * Sentence shown when a non-atomic fallback Family Pause succeeded on some phones and
 * failed on one or more others. Reports exact counts rather than claiming atomic success.
 *
 * @param {number} paused
 * @param {number} total
 * @returns {string}
 */
export function formatFallbackPausePartial(paused, total) {
  const unit = total === 1 ? "active phone" : "active phones";
  return `Pause command queued for ${paused} of ${total} ${unit}. One or more phones could not be paused; retry them individually from their phone cards.`;
}
