// What to do with a signature, given the envelope version it was made for.
//
// Two call sites ask the same question — "publish this" and "queue this
// unenrollment" — and both used to assume one shape. With a second envelope
// version there are two, and the difference is not cosmetic:
//
//   * a v1 signature covers the body text, and the row is written from the body
//     the caller sends;
//   * a v2 signature covers an envelope that *names* a revision, a family and a
//     body hash. Publishing it against a different revision is a payload the
//     database refuses, so the revision in the signature is the one to publish,
//     not the one the form happened to carry.
//
// Keeping the decision in one pure module means the two routes cannot disagree
// about it, and `node --test` can exercise both shapes without a server.

/**
 * The version a signature was made for. Anything that is not an explicit v2 is
 * v1: an older function's response has no `envelope_version`, and a v1 device
 * keeps verifying exactly what it always did.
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

  if (envelopeVersionOf(signed) === 2) {
    const bound = signed.expected_revision;
    if (typeof bound !== "number" || !Number.isInteger(bound) || bound < 0) {
      throw new Error("a v2 envelope must name the revision it was signed for");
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
        // The signature binds this revision, so it is the only one that can succeed.
        p_expected_revision: bound,
        p_body: body,
        p_signature: signed.signature,
        p_signing_key_id: signed.key_id,
        p_envelope_version: 2,
        p_signed_payload: signed.signed_payload,
        ...(cosignature ? { p_parent_cosignature: cosignature } : {}),
      },
    };
  }

  return {
    rpc: cosignature ? "rpc_publish_policy_v3" : "rpc_publish_policy_v1",
    boundRevision: null,
    args: {
      p_device: deviceId,
      p_expected_revision: expectedRevision,
      p_body: body,
      p_signature: signed.signature,
      p_signing_key_id: signed.key_id,
      ...(cosignature
        ? { p_envelope_version: 1, p_signed_payload: null, p_parent_cosignature: cosignature }
        : {}),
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

  const authorization = {
    key_id: signed.key_id,
    canonical: signed.canonical,
    signature: signed.signature,
    sha256: signed.sha256,
  };

  if (envelopeVersionOf(signed) === 2) {
    if (typeof signed.signed_payload !== "string" || signed.signed_payload.length === 0) {
      throw new Error("a v2 authorization must carry the bytes it signed");
    }
    if (signed.domain !== "PD_UNENROLL_V1") {
      throw new Error("a v2 authorization must name the unenrollment domain");
    }
    authorization.envelope_version = 2;
    authorization.domain = signed.domain;
    authorization.signed_payload = signed.signed_payload;
  }

  return authorization;
}
