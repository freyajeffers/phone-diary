// @ts-check
/**
 * The numbers a policy form can get wrong, and the sentence that says so.
 *
 * A published policy is a document the phone obeys (`CapturePolicy.fromPolicyBody`), so a
 * capture interval outside its range is not a cosmetic problem: the phone falls back to
 * its own default and the parent's page says the policy was saved. The ranges lived in
 * two places — the advanced editor wrote `min`/`max` into its inputs, and `index.js`
 * re-checked the posted value mid-route — and a check that disagrees with the input it
 * validates is a silent drop with extra steps. They live here once, as data, so the form
 * and the check cannot drift apart, and the sentences a parent reads are written down
 * beside the numbers that produce them.
 *
 * The ranges are the phone's: `guard/CapturePolicy.kt` refuses the same bounds, so a
 * value that passes here is one the device will actually use.
 *
 * Pure: a form-shaped value in, values and problems out. No request, no clock, no database.
 */

/**
 * The four capture intervals the limits page edits.
 *
 * `field` is the input name the form posts, `key` the policy key it writes, `min`/`max`
 * the range the phone accepts, and `unit` the thing those numbers count — the unit is in
 * the sentence because "between 15 and 240" without one is a riddle.
 *
 * @type {ReadonlyArray<{field: string, key: string, label: string, min: number, max: number, unit: string}>}
 */
export const CAPTURE_INTERVAL_FIELDS = Object.freeze([
  { field: "capture_screen_text", key: "screen_text_seconds", label: "Screen text interval", min: 5, max: 600, unit: "seconds" },
  { field: "capture_app_open", key: "app_open_seconds", label: "App open interval", min: 1, max: 3600, unit: "seconds" },
  { field: "capture_usage_reseed", key: "usage_reseed_seconds", label: "Usage re-read interval", min: 60, max: 3600, unit: "seconds" },
  { field: "capture_sync", key: "sync_minutes", label: "Check-in interval", min: 15, max: 240, unit: "minutes" },
]);

/**
 * Location is typed in minutes because that is how a parent thinks about it, and stored
 * in seconds because that is what the device reads (`location_seconds`, 60–86400 there;
 * 1–1440 minutes here).
 *
 * @type {{field: string, key: string, label: string, min: number, max: number, scale: number}}
 */
export const LOCATION_INTERVAL_FIELD = Object.freeze({
  field: "capture_location_minutes",
  key: "location_seconds",
  label: "Location interval",
  min: 1,
  max: 1440,
  scale: 60,
});

/**
 * One thing the form got wrong, named by the input it came from so a page can put the
 * sentence beside that field instead of at the top of the form. `key` is the policy key
 * the field writes, when there is one: an app-row problem has a field but no single key.
 *
 * @typedef {{field: string, key?: string, message: string}} PolicyFieldProblem
 */

/**
 * Read the capture intervals a form posted.
 *
 * A blank or missing field is not a problem: the advanced editor saves one section at a
 * time, so a limits-only page does not carry the collection fields and must not blank
 * them — the policy keeps whatever it already had. A field that *is* present and is out
 * of range is a problem, and no value is written for it: half-applied edits are how a
 * policy ends up with an interval nobody chose.
 *
 * @param {{get?: (name: string) => unknown} | null | undefined} form
 * @param {{fields?: ReadonlyArray<{field: string, key: string, label: string, min: number, max: number, unit: string}>}} [options]
 * @returns {{values: Record<string, number>, problems: PolicyFieldProblem[]}}
 */
export function readCaptureIntervals(form, { fields = CAPTURE_INTERVAL_FIELDS } = {}) {
  /** @type {Record<string, number>} */
  const values = {};
  /** @type {PolicyFieldProblem[]} */
  const problems = [];

  for (const item of fields) {
    const raw = readField(form, item.field);
    if (raw === "") continue;
    const value = Number(raw);
    if (!Number.isFinite(value) || value < item.min || value > item.max) {
      problems.push({
        field: item.field,
        key: item.key,
        message: `${item.label} must be between ${item.min} and ${item.max} ${item.unit}`,
      });
      continue;
    }
    values[item.key] = Math.round(value);
  }

  return { values, problems };
}

/**
 * Read the location interval, which the form keeps in minutes and the policy keeps in
 * seconds.
 *
 * @param {{get?: (name: string) => unknown} | null | undefined} form
 * @returns {{seconds: number | null, problem: PolicyFieldProblem | null}}
 */
export function readLocationInterval(form) {
  const item = LOCATION_INTERVAL_FIELD;
  const raw = readField(form, item.field);
  if (raw === "") return { seconds: null, problem: null };

  const minutes = Number(raw);
  if (!Number.isFinite(minutes) || minutes < item.min || minutes > item.max) {
    return {
      seconds: null,
      problem: {
        field: item.field,
        key: item.key,
        message: `${item.label} must be between ${item.min} and ${item.max} minutes`,
      },
    };
  }
  return { seconds: Math.round(minutes * item.scale), problem: null };
}

/**
 * The one paragraph a refused publish shows: every problem, once. Two rows asking for the
 * same missing package produce the same sentence twice, and a sentence repeated twice
 * reads like two separate mistakes. A wall of text is cut at a length a page can show
 * without scrolling the form away — the first problems are the ones to fix first anyway.
 *
 * Accepts either a sentence or a `PolicyFieldProblem`: the page that shows each problem
 * beside its field still needs the summary, and asking the route to flatten two shapes
 * into strings is how one of them ends up rendered as `[object Object]`.
 *
 * @param {ReadonlyArray<unknown>} problems
 * @returns {string}
 */
export function policyProblemsSentence(problems) {
  const seen = new Set();
  const kept = [];
  for (const problem of Array.isArray(problems) ? problems : []) {
    const text = problemText(problem);
    if (text === "" || seen.has(text)) continue;
    seen.add(text);
    kept.push(text);
  }

  const sentence = kept.join("; ");
  return sentence.length > MAX_PROBLEM_SENTENCE ? `${sentence.slice(0, MAX_PROBLEM_SENTENCE - 3)}...` : sentence;
}

/**
 * One problem as the words a parent reads.
 *
 * @param {unknown} problem
 * @returns {string}
 */
function problemText(problem) {
  if (problem && typeof problem === "object" && "message" in problem) {
    return String(/** @type {{message?: unknown}} */ (problem).message ?? "").trim();
  }
  return String(problem ?? "").trim();
}

/** Long enough for four intervals and a few app rows; short enough to stay readable. */
const MAX_PROBLEM_SENTENCE = 400;

/**
 * How long a publish waits for the signing function before saying it did not answer.
 *
 * `sign-policy` is an Edge Function in the same project as the portal, so its normal
 * answer is milliseconds; ten seconds is a stopped container or a wedged runtime, not a
 * slow one. Waiting is the worst of the three outcomes — a parent cannot tell a hanging
 * form from a saved policy, and the phone keeps limits she believes she replaced.
 */
export const POLICY_SIGN_TIMEOUT_MS = 10_000;

/**
 * What a failed publish says. `requestPolicySignature` reasons are the keys; the words
 * are here so the editor and the retry page cannot describe the same failure differently.
 *
 * @type {Readonly<Record<string, string>>}
 */
const SIGN_FAILURE_MESSAGES = Object.freeze({
  unavailable: "Policy signing is temporarily unavailable. Nothing was published. Return to the editor and try again.",
  timeout: "Policy signing did not answer within ten seconds. Nothing was published. Return to the editor and try again.",
  rejected: "The policy could not be signed. Nothing was published. Return to the editor and try again.",
});

/**
 * The sentence for a reason that came back from `requestPolicySignature`.
 *
 * A reason nobody wrote a sentence for is treated as a refusal, not as success: the one
 * thing this must never do is tell a parent a policy was published when it was not. The
 * lookup is ownership-checked, so a reason like `constructor` finds no message rather
 * than finding something on `Object.prototype`.
 *
 * @param {string} [reason]
 * @returns {string}
 */
export function policySignFailureMessage(reason) {
  const key = String(reason ?? "").trim();
  return Object.hasOwn(SIGN_FAILURE_MESSAGES, key) ? SIGN_FAILURE_MESSAGES[key] : SIGN_FAILURE_MESSAGES.rejected;
}

/**
 * One form value as text, or `""` when the form did not carry it. Hono's `form.get`
 * returns `null` for a missing field and `""` for a submitted empty one; both mean "the
 * page did not edit this".
 *
 * @param {{get?: (name: string) => unknown} | null | undefined} form
 * @param {string} name
 * @returns {string}
 */
function readField(form, name) {
  const value = typeof form?.get === "function" ? form.get(name) : null;
  if (value === null || value === undefined) return "";
  return String(value).trim();
}
