// @ts-check
/**
 * The parent's pin on the phone's own updater (KB-W12-02D), as the portal reads and writes it.
 *
 * A Device Owner installs on a family's behalf, so "the repository signed this APK" is a
 * statement about the maintainer's key rather than about this household's consent: whoever
 * holds that key can publish a build the parents never saw, and the phone would install it
 * while its panel said the updater was on. The missing statement is one archive the parents
 * pinned, inside the signed policy (`device_owner.auto_update.release_gate`), with an expiry
 * so an old approval cannot be replayed onto a build published a year later.
 *
 * Everything here is pure: the page, the POST that publishes it and the tests all have to
 * agree about what a valid pin is, and "agree" is only true if it is one function. The phone
 * checks the same fields again (`SelfUpdateReleaseGate`), because a portal is a convenience
 * and the phone's copy of the policy is the one that decides.
 */

/** The package this gate pins: the app itself, never a curated one. */
export const SELF_UPDATE_PACKAGE = "com.jeffers.phonediary";

/**
 * The signer the phone trusts for its own package.
 *
 * Duplicated from `FdroidIndexVerifier.trustedSigners` in the Android build, and a test in
 * `portal/test/updates-release-gate.test.mjs` reads the Kotlin to prove the two strings match.
 * It has to be duplicated rather than fetched — the phone's compiled pin is the authority, and
 * a portal cannot read it out of a binary — and a gate may only ever narrow: pinning a signer
 * other than this one is refused on the phone (`signer_not_trusted`), so a stale copy here
 * breaks the page loudly rather than widening what installs.
 */
export const TRUSTED_SELF_SIGNER_SHA256 = "4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723";

/** The only repository the phone will accept (`SelfUpdatePolicy.repositoryBaseUrl`). */
export const REPOSITORY_URL = "https://fdroid.freyajeffers.rocks/repo/";

/** The only mode this build of the phone implements. */
export const RELEASE_GATE_MODE = "parent_pinned";

/** How long an approval lasts, and the ceiling the page will write. */
export const PIN_DEFAULT_DAYS = 7;
export const PIN_MAX_DAYS = 30;

const SHA256 = /^[0-9a-f]{64}$/;
const GIT_TAG = /^v[0-9]+\.[0-9]+\.[0-9]+$/;
const INSTANT = /^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$/;

/**
 * The `device_owner` block of a policy body, wherever it lives in this document.
 * @param {any} body
 */
function ownerOf(body) {
  return body?.device_owner ?? body?.rules?.device_owner ?? null;
}

/**
 * The pin the signed policy currently carries, or null.
 *
 * Read leniently so the page can show a pin written by a hand-edited raw policy; the strict
 * validation is `pinProblems`, which is what refuses to *write* one.
 *
 * @param {any} body
 * @returns {any|null}
 */
export function readReleaseGate(body) {
  const update = ownerOf(body)?.auto_update;
  if (!update || typeof update !== "object" || Array.isArray(update)) return null;
  const gate = update.release_gate;
  if (!gate || typeof gate !== "object" || Array.isArray(gate)) return null;
  return gate;
}

/**
 * Whether this policy body has an `auto_update` object a pin can be written into.
 *
 * A bare `auto_update: true` is the old boolean spelling: it switches the updater on and has
 * nowhere to put a gate, so the page offers to open the advanced editor instead of composing
 * a body whose `auto_update` shape would silently change.
 *
 * @param {any} body
 */
export function canCarryPin(body) {
  const update = ownerOf(body)?.auto_update;
  return Boolean(update) && typeof update === "object" && !Array.isArray(update);
}

/**
 * Whether the updater is switched on in this body. A pin on a phone whose updater is off is a
 * sentence nobody will read, so the page says so rather than offering the button.
 * @param {any} body
 */
export function updateEnabled(body) {
  const update = ownerOf(body)?.auto_update;
  if (typeof update === "boolean") return update;
  if (update && typeof update === "object") return update.enabled !== false;
  return true;
}

/**
 * `expires_at` in the one spelling the SQL validator and the phone both accept:
 * second precision, UTC, a `Z`.
 *
 * `Date#toISOString` writes milliseconds, which the pattern rejects — that mismatch is the
 * kind of thing that fails only at publish time, so it is cut here.
 *
 * @param {number} nowMillis
 * @param {number} days
 */
export function pinExpiry(nowMillis, days = PIN_DEFAULT_DAYS) {
  const numeric = Number(days);
  const requested = Number.isFinite(numeric) ? numeric : PIN_DEFAULT_DAYS;
  const bounded = Math.min(Math.max(1, Math.trunc(requested)), PIN_MAX_DAYS);
  const at = new Date(Number(nowMillis) + bounded * 24 * 60 * 60 * 1000);
  return `${at.toISOString().slice(0, 19)}Z`;
}

/**
 * The release gate for one candidate release.
 *
 * @param {{versionCode: number, sha256: string, signerSha256?: string, expiresAt: string,
 *   gitTag?: string|null, rekorLogIndex?: number|null}} input
 */
export function gateForCandidate(input) {
  /** @type {any} */
  const gate = {
    mode: RELEASE_GATE_MODE,
    allowed_apk_sha256: String(input.sha256 ?? "").toLowerCase(),
    allowed_version_code: Number(input.versionCode),
    allowed_signer_sha256: String(input.signerSha256 ?? TRUSTED_SELF_SIGNER_SHA256).toLowerCase(),
    expires_at: String(input.expiresAt ?? ""),
  };
  const tag = String(input.gitTag ?? "").trim();
  if (tag && GIT_TAG.test(tag)) gate.git_tag = tag;
  const index = Number(input.rekorLogIndex);
  if (Number.isInteger(index) && index >= 0) gate.rekor_log_index = index;
  return gate;
}

/**
 * A copy of the policy body carrying this pin.
 *
 * Pure copy-on-write: the editor's other fields are carried over untouched, because this form
 * changes one setting. The gate is replaced rather than merged, so a field the parent did not
 * approve this time cannot survive from an earlier pin.
 *
 * @param {any} body
 * @param {any} gate
 */
export function withReleaseGate(body, gate) {
  const base = body && typeof body === "object" && !Array.isArray(body) ? structuredClone(body) : {};
  const owner = ownerOf(base);
  if (!owner || typeof owner !== "object") {
    throw new Error("policy has no managed-device block to pin into");
  }
  if (!owner.auto_update || typeof owner.auto_update !== "object" || Array.isArray(owner.auto_update)) {
    throw new Error("auto_update is not an object");
  }
  owner.auto_update = { ...owner.auto_update, release_gate: gate };
  return base;
}

/**
 * Every reason this gate would be refused at publish time or on the phone, as codes.
 *
 * The same rules as `policy_device_owner_issues` in the release-gate migration and as the
 * phone's `SelfUpdateReleaseGates.parse`. Checked here so the page can say why before a
 * signature is spent, and so a test can pin all three implementations to one rule set.
 *
 * @param {any} gate
 * @param {number} nowMillis
 * @returns {string[]}
 */
export function pinProblems(gate, nowMillis) {
  /** @type {string[]} */
  const problems = [];
  if (!gate || typeof gate !== "object" || Array.isArray(gate)) return ["not_object"];
  if (gate.mode !== RELEASE_GATE_MODE) problems.push("unknown_mode");
  for (const field of ["allowed_apk_sha256", "allowed_signer_sha256"]) {
    if (typeof gate[field] !== "string" || !SHA256.test(gate[field])) problems.push(`invalid_${field}`);
  }
  const code = gate.allowed_version_code;
  if (!Number.isInteger(code) || code < 1 || code > 2147483647) problems.push("invalid_allowed_version_code");
  if (typeof gate.expires_at !== "string" || !INSTANT.test(gate.expires_at)) {
    problems.push("invalid_expires_at");
  } else if (Date.parse(gate.expires_at) <= Number(nowMillis)) {
    // The phone refuses an expired pin anyway; saying so here is what stops a parent
    // publishing an approval that installs nothing.
    problems.push("expired");
  }
  if (gate.git_tag !== undefined && (typeof gate.git_tag !== "string" || !GIT_TAG.test(gate.git_tag))) {
    problems.push("invalid_git_tag");
  }
  if (
    gate.rekor_log_index !== undefined &&
    (!Number.isInteger(gate.rekor_log_index) || gate.rekor_log_index < 0)
  ) {
    problems.push("invalid_rekor_log_index");
  }
  const allowed = new Set([
    "mode",
    "allowed_apk_sha256",
    "allowed_version_code",
    "allowed_signer_sha256",
    "git_tag",
    "rekor_log_index",
    "expires_at",
  ]);
  for (const key of Object.keys(gate)) {
    if (!allowed.has(key)) problems.push("unknown_property");
  }
  return problems;
}

/**
 * The newest version of one package in an F-Droid v2 index, as the index describes it.
 *
 * Reads only the fields the pin needs (`versionCode`, `sha256`, the signer digests) and
 * ignores everything else. This is a *display* path: the index is not
 * signature-verified here — the phone verifies `entry.jar` against its own pinned
 * repository key before it downloads anything — so a candidate shown on this page is
 * "what the repository advertises", and the parent's pin is what the phone will hold
 * the archive to.
 *
 * @param {any} index the parsed `index-v2.json`
 * @param {string} packageName
 * @returns {{versionCode: number, versionName: string, sha256: string, size: number,
 *   signerDigests: string[], fileName: string}|null}
 */
export function indexCandidate(index, packageName) {
  const versions = index?.packages?.[packageName]?.versions;
  if (!versions || typeof versions !== "object") return null;
  /** @type {any} */
  let best = null;
  for (const entry of Object.values(versions)) {
    const manifest = entry?.manifest;
    const file = entry?.file;
    if (!manifest || !file) continue;
    const versionCode = Number(manifest.versionCode);
    const sha256 = String(file.sha256 ?? "").toLowerCase();
    const sha = String(manifest.signer?.sha256 ?? "");
    const signers = (Array.isArray(sha) ? sha : [sha])
      .map((value) => String(value).toLowerCase())
      .filter((value) => SHA256.test(value));
    if (!Number.isInteger(versionCode) || versionCode < 1) continue;
    if (!SHA256.test(sha256) || signers.length === 0) continue;
    if (!best || versionCode > best.versionCode) {
      best = {
        versionCode,
        versionName: String(manifest.versionName ?? ""),
        sha256,
        size: Number(file.size ?? 0),
        signerDigests: signers,
        fileName: String(file.name ?? ""),
      };
    }
  }
  return best;
}

/**
 * What the page says about a pin, in values rather than markup.
 * @param {any} gate
 */
export function describeGate(gate) {
  if (!gate) return null;
  return {
    versionCode: Number(gate.allowed_version_code) || 0,
    shortApk: String(gate.allowed_apk_sha256 ?? "").slice(0, 16),
    shortSigner: String(gate.allowed_signer_sha256 ?? "").slice(0, 16),
    expiresAt: String(gate.expires_at ?? ""),
    gitTag: typeof gate.git_tag === "string" ? gate.git_tag : "",
    rekorLogIndex: Number.isInteger(gate.rekor_log_index) ? gate.rekor_log_index : null,
  };
}

/**
 * Whether the candidate the repository offers is the one a given pin names.
 *
 * Used only to tell a parent "this is the build you already pinned" instead of offering a
 * second identical approval. Not an enforcement decision: the phone checks its own copy.
 *
 * @param {any} gate
 * @param {any} candidate
 */
export function gateMatchesCandidate(gate, candidate) {
  if (!gate || !candidate) return false;
  return (
    Number(gate.allowed_version_code) === Number(candidate.versionCode) &&
    String(gate.allowed_apk_sha256 ?? "").toLowerCase() === String(candidate.sha256 ?? "").toLowerCase()
  );
}

/**
 * A sentence for each refusal `pinProblems` can return.
 *
 * The codes are for tests and the validator; a parent reads a sentence that says what to
 * do next. Kept here so the page and the POST render the same words for the same code.
 *
 * @param {string[]} problems
 * @returns {string}
 */
export function pinProblemSentence(problems) {
  const first = Array.isArray(problems) ? String(problems[0] ?? "") : "";
  switch (first) {
    case "not_object":
      return "That approval is not a pin this portal understands.";
    case "unknown_mode":
      return "That approval uses a pin mode this version of the phone does not implement.";
    case "invalid_allowed_apk_sha256":
      return "The APK digest in that approval is not a SHA-256 digest.";
    case "invalid_allowed_signer_sha256":
      return "The signer digest in that approval is not a SHA-256 digest.";
    case "invalid_allowed_version_code":
      return "The version code in that approval is not a valid Android version code.";
    case "invalid_expires_at":
      return "The approval needs an expiry in UTC, like 2026-12-21T16:00:00Z.";
    case "expired":
      return "That approval has already expired. Approve the build again with a fresh expiry.";
    case "invalid_git_tag":
      return "The git tag in that approval is not a v-prefixed version, like v0.29.0.";
    case "invalid_rekor_log_index":
      return "The Rekor log index in that approval is not a non-negative whole number.";
    case "unknown_property":
      return "That approval contains a field the phone does not read, so it was refused rather than published.";
    default:
      return "That approval could not be validated, so nothing was published.";
  }
}

/**
 * Why the repository index could not be shown, as a sentence for a parent.
 * @param {string} reason
 */
export function repositoryProblemSentence(reason) {
  switch (String(reason ?? "")) {
    case "untrusted_repository":
      return "That repository address is not the one this phone trusts, so no candidate was loaded.";
    case "timeout":
      return "The update repository did not answer in time. Reload to try again.";
    case "too_large":
      return "The update repository's index is larger than this portal will read.";
    case "not_json":
      return "The update repository answered with something that is not an index.";
    default:
      return "The update repository could not be read right now. Reload to try again.";
  }
}
