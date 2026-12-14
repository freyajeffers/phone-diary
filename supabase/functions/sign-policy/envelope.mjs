// @ts-check
// The signed envelope: domain separation, RFC 8785 canonicalisation, and the
// v1/v2 decision.
//
// Three things live here and nothing else, because they are the three things a
// signature dispute turns on:
//
//   1. **Domain tags.** One server key signs policies, unenrollments and
//      commands. Without a tag in front of the bytes, a signature over one
//      kind is a signature over any other kind whose canonical form happens to
//      match — a policy body is attacker-influenced JSON, so "happens to match"
//      is reachable. Every tag is ASCII, ends in NUL, and no tag is a prefix of
//      another (`PD_POLICY_V1\0` vs `PD_UNENROLL_V1\0` differ at byte 3; the
//      command tag puts the kind *before* the NUL so `PD_CMD_V1|pause\0` cannot
//      equal a longer kind).
//   2. **Canonical bytes.** RFC 8785 (JCS) so that Postgres, Deno, Node and
//      Kotlin can all produce one byte string from one object. JSON.stringify
//      alone is not enough: key order follows insertion order there, and two
//      runtimes inserting in different orders produce two different messages.
//   3. **The version decision.** v2 is emitted only for a device that can
//      verify it. A v1 device that receives v2 bytes rejects the policy and
//      stops applying limits — the failure R10-05 warns about — so capability
//      decides, and a caller cannot ask for a downgrade on a latched device.
//
// Kept free of Deno APIs so the whole contract runs under `node --test`.

export const POLICY_DOMAIN = "PD_POLICY_V1\u0000";
export const UNENROLL_DOMAIN = "PD_UNENROLL_V1\u0000";
export const COMMAND_DOMAIN_PREFIX = "PD_CMD_V1|";
export const COSIGN_DOMAIN_PREFIX = "PD_COSIGN_V1|";

// PostgreSQL accepts any hexadecimal UUID layout, including deterministic test
// fixtures whose version/variant bits are zero. Keep the edge boundary aligned
// with the database's uuid cast rather than imposing an RFC-only restriction.
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const SHA256_RE = /^[0-9a-f]{64}$/;
const KEY_ID_RE = /^[A-Za-z0-9._-]{3,64}$/;
const KIND_RE = /^[A-Za-z][A-Za-z0-9_]{0,63}$/;
/** A command kind is lower_snake and never empty; the tag must not be forgeable. */
const COMMAND_KINDS = new Set([
  "pause", "resume", "bonus_time", "data_request", "deletion", "policy_refresh",
  "reset_device", "check_update", "unenroll_device_owner",
]);

/**
 * The command tag for a kind. The kind is validated against the closed set the
 * database also accepts, so a caller cannot mint a tag outside the vocabulary
 * the device knows.
 *
 * @param {string} kind
 * @returns {string}
 */
export function commandDomain(kind) {
  const normalized = String(kind ?? "").toLowerCase();
  if (!COMMAND_KINDS.has(normalized)) {
    throw new TypeError(`unknown command kind: ${JSON.stringify(kind)}`);
  }
  return `${COMMAND_DOMAIN_PREFIX}${normalized}\u0000`;
}

/**
 * The co-signing challenge of Packet 11/16: `PD_COSIGN_V1|<op>|<sha256>`.
 *
 * No trailing NUL here on purpose — the challenge is a sentence two humans
 * compare on two screens, and the binding fields that follow are fixed-width.
 *
 * @param {string} operation
 * @param {string} canonicalSha256
 * @returns {string}
 */
export function cosignChallenge(operation, canonicalSha256) {
  if (!KIND_RE.test(String(operation ?? ""))) throw new TypeError("invalid cosign operation");
  if (!SHA256_RE.test(String(canonicalSha256 ?? ""))) throw new TypeError("invalid canonical sha256");
  return `${COSIGN_DOMAIN_PREFIX}${operation}|${canonicalSha256}`;
}

// ---------------------------------------------------------------------------
// RFC 8785 JSON Canonicalization Scheme
// ---------------------------------------------------------------------------

/**
 * @param {unknown} value
 * @returns {string}
 */
export function canonicalize(value) {
  if (value === null) return "null";

  switch (typeof value) {
    case "boolean":
      return value ? "true" : "false";
    case "number":
      if (!Number.isFinite(value)) throw new TypeError("JCS: non-finite number");
      // ES6 number serialization is what RFC 8785 §3.2.2.3 mandates, and it is
      // exactly what JSON.stringify emits for a finite double.
      return JSON.stringify(value);
    case "string":
      return JSON.stringify(value);
    case "object":
      break;
    default:
      throw new TypeError(`JCS: unsupported type ${typeof value}`);
  }

  if (Array.isArray(value)) {
    const items = value.map((item) => {
      if (item === undefined) throw new TypeError("JCS: undefined in array");
      return canonicalize(item);
    });
    return `[${items.join(",")}]`;
  }

  if (Object.getPrototypeOf(value) !== Object.prototype && Object.getPrototypeOf(value) !== null) {
    // A Date or a class instance serialises as "{}" under JSON.stringify, which
    // is a silent data loss in a signed message.
    throw new TypeError("JCS: only plain objects are canonical");
  }

  const record = /** @type {Record<string, unknown>} */ (value);
  const parts = [];
  for (const key of Object.keys(record).sort()) {
    const item = record[key];
    // JSON.stringify drops undefined members; doing the same keeps the bytes
    // equal to the JSON a runtime would have produced for the same object.
    if (item === undefined) continue;
    parts.push(`${JSON.stringify(key)}:${canonicalize(item)}`);
  }
  return `{${parts.join(",")}}`;
}

// ---------------------------------------------------------------------------
// Envelopes
// ---------------------------------------------------------------------------

/** @param {string} value @param {RegExp} pattern @param {string} name */
function requireMatch(value, pattern, name) {
  const text = String(value ?? "");
  if (!pattern.test(text)) throw new TypeError(`invalid ${name}`);
  return text;
}

/**
 * A UTC instant, strictly RFC 3339 with milliseconds and a `Z`.
 *
 * `Date.toISOString()` is exactly that, but it is only reached for a real
 * instant: a caller-supplied string that only looks like one would otherwise
 * end up in signed bytes and in a Postgres column that parses it differently.
 *
 * @param {string | Date} value
 * @returns {string}
 */
export function strictUtcTimestamp(value) {
  const date = value instanceof Date ? value : new Date(String(value));
  if (Number.isNaN(date.getTime())) throw new TypeError("invalid RFC 3339 timestamp");
  return date.toISOString().replace(/(\.\d{3})Z$/, "$1Z");
}

/**
 * A timestamp exactly as Postgres handed it to us, normalised to UTC `Z`.
 *
 * Postgres renders a timestamptz with microseconds and a numeric offset
 * (`2026-12-10T03:04:05.123456+00:00`). JavaScript truncates past milliseconds,
 * which is under a millisecond of drift — far inside every window the server
 * checks — and it makes the value comparable as an instant rather than as text.
 *
 * @param {string} value
 * @returns {string}
 */
export function normalizeUtcTimestamp(value) {
  const text = String(value ?? "");
  const match = /^(\d{4}-\d{2}-\d{2})T(\d{2}:\d{2}:\d{2})(\.\d+)?(Z|[+-]\d{2}:\d{2})$/.exec(text);
  if (!match) throw new TypeError("invalid timestamp from the database");
  const [, day, clock, fraction = "", zone] = match;
  const millis = `.${(fraction.replace(".", "") + "000").slice(0, 3)}`;
  const base = `${day}T${clock}${millis}Z`;
  if (zone === "Z" || zone === "+00:00") return base;
  // A non-UTC zone is shifted, never relabelled: the instant is what matters.
  const date = new Date(`${day}T${clock}${fraction}${zone}`);
  if (Number.isNaN(date.getTime())) throw new TypeError("invalid timestamp offset");
  return date.toISOString();
}

/**
 * The v2 policy envelope. The body itself is not carried: its SHA-256 is, over
 * the exact bytes the device receives (`body::text`), and the device recomputes
 * that hash from the policy it is about to apply. Binding the hash binds the
 * body without doubling every envelope.
 *
 * @param {object} input
 * @param {string} input.deviceId
 * @param {string} input.familyId
 * @param {number} input.policyVersion
 * @param {string} input.bodySha256
 * @param {string | Date} input.issuedAt
 * @param {string} input.signingKeyId
 */
export function policyEnvelope({ deviceId, familyId, policyVersion, bodySha256, issuedAt, signingKeyId }) {
  if (!Number.isInteger(policyVersion) || policyVersion < 1) throw new TypeError("invalid policy version");
  return {
    body_sha256: requireMatch(bodySha256, SHA256_RE, "body sha256"),
    device_id: requireMatch(deviceId, UUID_RE, "device id"),
    envelope_version: 2,
    family_id: requireMatch(familyId, UUID_RE, "family id"),
    issued_at: strictUtcTimestamp(issuedAt),
    policy_version: policyVersion,
    signing_key_id: requireMatch(signingKeyId, KEY_ID_RE, "signing key id"),
  };
}

/**
 * The v2 unenrollment envelope. It keeps every field the v1 canonical object
 * carries — the queue RPC re-checks them against live state — and adds the
 * family and the version, so the tag is not the only thing separating it from a
 * policy signature.
 *
 * @param {object} input
 * @param {string} input.commandId
 * @param {string} input.deviceId
 * @param {string} input.deviceKeyFingerprint
 * @param {string} input.expiresAt
 * @param {string} input.familyId
 * @param {string} input.kind
 * @param {string} input.policyKeyId
 * @param {number} input.policyRevision
 */
export function unenrollEnvelope({
  commandId,
  deviceId,
  deviceKeyFingerprint,
  expiresAt,
  familyId,
  kind,
  policyKeyId,
  policyRevision,
}) {
  if (!Number.isInteger(policyRevision) || policyRevision < 1) {
    throw new TypeError("invalid policy revision");
  }
  const normalizedKind = String(kind ?? "").toLowerCase();
  if (normalizedKind !== "unenroll_device_owner") throw new TypeError("invalid unenroll kind");
  return {
    command_id: requireMatch(commandId, UUID_RE, "command id"),
    device_id: requireMatch(deviceId, UUID_RE, "device id"),
    device_key_fingerprint: String(deviceKeyFingerprint ?? ""),
    envelope_version: 2,
    expires_at: normalizeUtcTimestamp(expiresAt),
    family_id: requireMatch(familyId, UUID_RE, "family id"),
    kind: normalizedKind,
    policy_key_id: requireMatch(policyKeyId, KEY_ID_RE, "policy key id"),
    policy_revision: policyRevision,
  };
}

/**
 * The exact text that is signed: the domain tag followed by the canonical form
 * of the envelope. `envelopeBytes` is the same string as UTF-8; this form is
 * used where a caller needs the characters (hashing, storing, tests).
 *
 * @param {string} domain
 * @param {object} envelope
 * @returns {string}
 */
export function envelopeText(domain, envelope) {
  if (typeof domain !== "string" || !domain.endsWith("\u0000")) {
    throw new TypeError("a domain tag must end with NUL");
  }
  return `${domain}${canonicalize(envelope)}`;
}

/**
 * The exact bytes that are signed: the domain tag followed by the canonical
 * form of the envelope, UTF-8.
 *
 * @param {string} domain
 * @param {object} envelope
 * @returns {Uint8Array}
 */
export function envelopeBytes(domain, envelope) {
  return new TextEncoder().encode(envelopeText(domain, envelope));
}

/**
 * Split signed bytes back into their tag and envelope. Used by the database
 * side of the contract (and by its tests) to prove that what was stored is what
 * was signed.
 *
 * @param {string} signedPayload
 * @returns {{domain: string, envelope: Record<string, unknown>}}
 */
export function splitEnvelope(signedPayload) {
  const text = String(signedPayload ?? "");
  const nul = text.indexOf("\u0000");
  if (nul < 0) throw new TypeError("signed payload has no domain tag");
  const domain = text.slice(0, nul + 1);
  const envelope = JSON.parse(text.slice(nul + 1));
  if (envelope === null || typeof envelope !== "object" || Array.isArray(envelope)) {
    throw new TypeError("signed payload envelope is not an object");
  }
  return { domain, envelope };
}

// ---------------------------------------------------------------------------
// v1 / v2 decision
// ---------------------------------------------------------------------------

/**
 * Which envelope version may be emitted, or why none may be.
 *
 * Wave S0-2B retired `envelope_version = 1`. The order of the rules is the
 * security property:
 *
 *   * a request that names v1 is refused by name. The version is not a
 *     preference a caller may keep using after the fleet moved;
 *   * an incapable device is refused rather than handed v2. Handing it over
 *     would be a silent policy outage — the phone would refuse bytes it cannot
 *     verify and keep its previous limits — which is the failure the rollout
 *     order exists to prevent;
 *   * everything else is v2. There is no branch that produces v1 any more,
 *     because the switch that used to guard one is gone: a configuration value
 *     that can bring a retired signing path back is the same downgrade the
 *     envelope version exists to prevent, one mistyped deployment away.
 *
 * @param {object} [input]
 * @param {number | null} [input.requested]
 * @param {boolean} [input.advertisedV2]
 * @param {boolean} [input.custodyLatched]
 * @returns {{version: 2, error?: undefined} | {error: string, status: number, version?: undefined}}
 */
export function selectEnvelopeVersion({
  requested = null,
  advertisedV2 = false,
  custodyLatched = false,
} = {}) {
  if (requested !== null && requested !== undefined && requested !== 1 && requested !== 2) {
    return { error: "invalid_envelope_version", status: 400 };
  }
  if (requested === 1) return { error: "envelope_v1_retired", status: 409 };

  const capable = advertisedV2 === true || custodyLatched === true;
  if (!capable) return { error: "envelope_v2_not_advertised", status: 409 };
  return { version: 2 };
}
