// What to do with a signature, given the envelope version it was made for.
//
// Two call sites ask the same question — "publish this" and "queue this
// unenrollment" — and both used to assume one shape. Wave S0-2B retired the
// first version, so there is now exactly one acceptable answer: a v2 envelope
// that names the revision it was signed for and carries its signed bytes.
//
// A v1 signature can only come from a signing function older than this portal.
// Publishing it would write a revision the phone refuses outright — the phone
// treats v1 as retired — so the publish would look successful while the child's
// limits never moved. Refusing here turns that mismatch into a visible error
// instead of a silent freeze.
//
// Keeping the decision in one pure module means the two routes cannot disagree
// about it, and `node --test` can exercise it without a server.

/**
 * The version a signature was made for. Anything that is not an explicit v2 is
 * v1: an older function's response has no `envelope_version`, and this is the
 * classifier the two builders below use to refuse it by name.
 *
 * @param {{envelope_version?: unknown} | null | undefined} signed
 * @returns {1 | 2}
 */
export function envelopeVersionOf(signed) {
  return signed?.envelope_version === 2 ? 2 : 1;
}

/**
 * The RPC and arguments that publish one signed body.
 *
 * @param {object} input
 * @param {string} input.deviceId
 * @param {number} input.expectedRevision   what the caller believes the current revision is
 * @param {Record<string, unknown>} input.body
 * @param {any} input.signed
 * @param {Record<string, unknown> | null} [input.cosignature] the other parent's verified
 *   signature (W12-02B). Its presence is what selects the co-signed publish entry point:
 *   the database refuses a latched household's publication without one, and a call that
 *   carries one must go to the RPC that stores it.
 * @returns {{rpc: string, args: Record<string, unknown>, boundRevision: number | null}}
 */
export function publishRequest({ deviceId, expectedRevision, body, signed, cosignature = null }) {
  if (!signed || typeof signed.signature !== "string" || signed.signature.length === 0) {
    throw new Error("publish needs a signed envelope");
  }
  if (typeof signed.key_id !== "string" || signed.key_id.length === 0) {
    throw new Error("publish needs the key id the signature was made with");
  }
  if (envelopeVersionOf(signed) !== 2) {
    throw new Error("the signing function returned a retired v1 envelope");
  }

  const bound = signed.expected_revision;
  if (typeof bound !== "number" || !Number.isInteger(bound) || bound < 0) {
    throw new Error("a v2 envelope must name the revision it was signed for");
  }
  if (typeof expectedRevision !== "number" || !Number.isInteger(expectedRevision) || expectedRevision < 0) {
    throw new Error("a publish must name the form revision");
  }
  if (typeof signed.signed_payload !== "string" || signed.signed_payload.length === 0) {
    throw new Error("a v2 envelope must carry the bytes it signed");
  }
  return {
    // v3 is "v2 plus the other parent's signature": the same binding checks, and the
    // co-signature stored on the revision the phone fetches.
    rpc: cosignature ? "rpc_publish_policy_v3" : "rpc_publish_policy_v2",
    boundRevision: bound,
    args: {
      p_device: deviceId,
      // The RPC checks both the form's optimistic-lock revision and the
      // envelope's signed revision.
      p_expected_revision: expectedRevision,
      p_body: body,
      p_signature: signed.signature,
      p_signing_key_id: signed.key_id,
      p_envelope_version: 2,
      p_signed_payload: signed.signed_payload,
      ...(cosignature ? { p_parent_cosignature: cosignature } : {}),
    },
  };
}

/**
 * The `authorization` object `rpc_issue_command_v1` re-checks before queueing an
 * unenrollment.
 *
 * A v2 authorization names its domain and carries the signed bytes; the database
 * decodes them and compares the bound fields with live state. A v1
 * authorization keeps the canonical object it always sent.
 *
 * @param {any} signed
 * @returns {Record<string, unknown>}
 */
export function unenrollAuthorization(signed) {
  for (const field of ["key_id", "canonical", "signature", "sha256"]) {
    if (!signed || typeof signed[field] !== "string" || signed[field].length === 0) {
      throw new Error("signing function returned an incomplete authorization");
    }
  }
  if (envelopeVersionOf(signed) !== 2) {
    throw new Error("the signing function returned a retired v1 authorization");
  }
  if (typeof signed.signed_payload !== "string" || signed.signed_payload.length === 0) {
    throw new Error("a v2 authorization must carry the bytes it signed");
  }
  if (signed.domain !== "PD_UNENROLL_V1") {
    throw new Error("a v2 authorization must name the unenrollment domain");
  }

  return {
    key_id: signed.key_id,
    canonical: signed.canonical,
    signature: signed.signature,
    sha256: signed.sha256,
    envelope_version: 2,
    domain: signed.domain,
    signed_payload: signed.signed_payload,
    // W12-02C: the exact prepared canonical the parent co-signed, when the signing
    // function returned it. The v2 envelope normalises `expires_at` to milliseconds,
    // so the phone cannot rebuild the microsecond text from the envelope and would
    // fail closed on a co-signed offboarding without these bytes.
    ...(typeof signed.prepared_canonical === "string" && signed.prepared_canonical.length > 0
      ? { prepared_canonical: signed.prepared_canonical }
      : {}),
  };
}

/**
 * The digest a queued command carries as `payload.sha256` (W12-02C).
 *
 * The queue trigger compares that field against the parent co-signature's
 * `challenge_b64url`, which is `base64url(sha256(prepared canonical))` — the bytes a
 * parent's key actually signed. For a v2 unenrollment the authorization's own `sha256`
 * is the hash of the tagged envelope instead, and the envelope normalises `expires_at`
 * to milliseconds, so that value can never equal the challenge. Preferring the signing
 * function's `body_sha256` is what keeps a co-signed offboarding from being refused as
 * "made for a different command"; a v1 (or single-custody) response has no separate body
 * digest, so the authorization's own hash stands.
 *
 * @param {{bodySha256?: unknown, authorization?: {sha256?: unknown} | null} | null | undefined} signed
 * @returns {string}
 */
export function queueDigest(signed) {
  const body = signed?.bodySha256;
  if (typeof body === "string" && body.length > 0) return body;
  const authorization = signed?.authorization?.sha256;
  return typeof authorization === "string" ? authorization : "";
}
