// sign-policy — signs a canonical policy body with the server's Ed25519 key.
//
// Why this is an Edge Function at all: Postgres has no Ed25519 primitive, so
// the private key has to live somewhere else. This is one of exactly two
// functions in the design (the other is notify-push, which delivers content-free
// UnifiedPush wake-ups).
//
// Trust model (§19.3):
//   * the caller is authenticated, and authorization is decided by Postgres —
//     rpc_policy_canonical_v1 requires owner/parent on the device's family
//   * the canonical bytes come *from Postgres*, not from this function, so the
//     thing that gets signed is byte-identical to the thing that gets hashed
//   * the device verifies the signature against the pinned public key; this
//     function is never in the device's trust path
//
// The function does not publish. It returns a signature, and the caller then
// calls rpc_publish_policy_v1 (or _v2) with it, so publication stays auditable
// in SQL.
//
// Envelope version (R9-CR-01, R10-05, Wave S0-2B):
//
//   * **v1** — the body text Postgres produced, signed directly. Retired: the
//     fleet cutover proved every active phone advertises `envelope_v2` before
//     this function stopped emitting it (see
//     `20261213180000_s0_2b_envelope_v2_cutover.sql`), so no branch here
//     produces v1 any more.
//   * **v2** — a domain tag, then the RFC 8785 canonical form of an envelope
//     binding device, family, revision, body hash, signing key and issue time.
//     The only version this function emits.
//
// The version is chosen here and nowhere else, and it is not a preference: a
// caller cannot ask for a downgrade, and a phone that never advertised
// `envelope_v2` is refused rather than handed bytes it would reject. The
// `ENFORCE_ENVELOPE_V2_ONLY` switch that used to gate the cutover is gone with
// the v1 path it guarded — a deploy variable that could bring a retired signing
// path back is the downgrade the envelope version exists to prevent.

import { corsHeaders, handleCors } from "../_shared/cors.js";
import { createRestClient } from "../_shared/postgrest.js";
import { readBoundedBody } from "../_shared/request-body.js";
import { classifyCanonicalError } from "./contract.js";
import { cosignatureForStorage, verifyParentCosignature } from "./cosign.mjs";
import { signCanonical, textToB64 } from "./crypto.mjs";
import {
  POLICY_DOMAIN,
  UNENROLL_DOMAIN,
  envelopeText,
  policyEnvelope,
  selectEnvelopeVersion,
  unenrollEnvelope,
} from "./envelope.mjs";
import { parseSignRequest } from "./operations.js";

function json(req: Request, body: unknown, status = 200): Response {
  const headers = corsHeaders(req);
  headers.set("Content-Type", "application/json");
  return new Response(JSON.stringify(body), { status, headers });
}

async function sha256Hex(text: string): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  return [...new Uint8Array(digest)].map((byte) => byte.toString(16).padStart(2, "0")).join("");
}

/** The tag without its NUL, for callers that want a name rather than bytes. */
function domainName(domain: string): string {
  return domain.replace(/\u0000$/, "");
}

/**
 * The origins a parent's WebAuthn assertion may come from.
 *
 * Read from configuration, never from the request: an assertion carries its own `origin`,
 * and the only safe question to ask of it is "is this one of the origins this deployment
 * serves". `PARENT_COSIGN_ORIGINS` is the list; `PORTAL_PUBLIC_URL`'s origin is added
 * because a deployment that names its own public URL has already said where the portal is.
 */
function allowedCosignOrigins(): string[] {
  const origins = new Set<string>();
  const configured = (Deno.env.get("PARENT_COSIGN_ORIGINS") ?? "").split(",");
  for (const entry of configured) {
    const value = entry.trim();
    if (value) origins.add(value.replace(/\/+$/, ""));
  }
  const publicUrl = Deno.env.get("PORTAL_PUBLIC_URL") ?? "";
  if (publicUrl) {
    try {
      origins.add(new URL(publicUrl).origin);
    } catch {
      // A malformed public URL is a deployment problem the startup check owns; here it
      // simply adds nothing.
    }
  }
  return [...origins];
}

/**
 * Verify the other parent's signature over `canonical`, or refuse.
 *
 * Two calls, in this order and for this reason:
 *
 *   1. `rpc_parent_key_v1` reads the *active* key for this household. The request names a
 *      key id; the database decides whether that key is still a parent's, and a retired
 *      key answers PT409 rather than verifying.
 *   2. the maths, in `cosign.mjs`, against that key.
 *
 * The key is never taken from the request, which is the whole difference between "a parent
 * signed this" and "the caller says a parent signed this".
 *
 * @returns {Promise<{ok: true, stored: Record<string, unknown>}
 *                   | {ok: false, status: number, error: string}>}
 */
async function verifyCosignature(
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  rest: any,
  options: {
    familyId: string;
    canonical: string;
    cosignature: Record<string, unknown> | null;
    latched: boolean;
  },
): Promise<
  { ok: true; stored: Record<string, unknown> } | { ok: false; status: number; error: string }
> {
  if (!options.cosignature) {
    // Fail closed. The database refuses this too; refusing here means a latched household
    // does not get a signature it cannot use, and the caller gets the reason rather than a
    // PT403 from a later call.
    if (options.latched) return { ok: false, status: 403, error: "parent_cosignature_required" };
    return { ok: false, status: 400, error: "parent_cosignature_missing" };
  }

  const keyId = String(options.cosignature.parent_key_id ?? "");
  const key = await rest.rpc("rpc_parent_key_v1", {
    p_family: options.familyId,
    p_parent_key_id: keyId,
  });
  if (key.error) {
    const failure = classifyCanonicalError(key.error);
    return { ok: false, status: failure.status, error: failure.error };
  }

  const verified = await verifyParentCosignature({
    cosignature: options.cosignature,
    key: key.data,
    canonical: options.canonical,
    allowedOrigins: allowedCosignOrigins(),
    expectedRpId: String(key.data?.rp_id ?? ""),
  });
  if (!verified.ok) return { ok: false, status: 403, error: verified.error };

  return { ok: true, stored: cosignatureForStorage(verified.cosignature, verified.challenge) };
}

Deno.serve(async (req: Request): Promise<Response> => {
  const corsResponse = handleCors(req);
  if (corsResponse) return corsResponse;
  if (req.method !== "POST") return json(req, { error: "method_not_allowed" }, 405);

  const auth = req.headers.get("Authorization");
  if (!auth?.startsWith("Bearer ")) return json(req, { error: "unauthorized" }, 401);

  const url = Deno.env.get("SUPABASE_URL");
  const anonKey = Deno.env.get("SUPABASE_ANON_KEY");
  const keyId = Deno.env.get("POLICY_SIGNING_KEY_ID");
  const pkcs8 = Deno.env.get("POLICY_SIGNING_KEY_PKCS8");

  if (!url || !anonKey) return json(req, { error: "server_misconfigured" }, 500);
  if (!keyId || !pkcs8) {
    // fail closed and loudly: an unsigned policy must never look publishable
    return json(req, { error: "signing_key_unavailable" }, 503);
  }

  const read = await readBoundedBody(req);
  if (!read.ok) return json(req, { error: read.error }, read.status);

  let payload: unknown;
  try {
    payload = JSON.parse(read.text);
  } catch {
    return json(req, { error: "invalid_json" }, 400);
  }

  const parsed = parseSignRequest(payload);
  if (!parsed.ok) return json(req, { error: parsed.error }, parsed.status);
  const request = parsed.value;

  // Caller-scoped client: RLS and require_family_role decide permission. The
  // user's token is forwarded unchanged; this function has no privilege of its
  // own beyond the signing key.
  const rest = createRestClient({ url, apiKey: anonKey, authorization: auth });

  // -------------------------------------------------------------------------
  // cosign_action — verify a prepared action, sign nothing
  // -------------------------------------------------------------------------
  // DELETE_FAMILY and RESET_DEVICE have no envelope: the thing a parent authorises is a
  // row in `family_action_challenges`, and the action's own trigger consumes the record
  // this branch writes. Signing a blob nobody checks would be the theatre version of this.
  if (request.operation === "cosign_action") {
    const challenge = await rest.rpc("rpc_action_challenge_v1", { p_challenge: request.challenge_id });
    if (challenge.error) {
      const failure = classifyCanonicalError(challenge.error);
      return json(req, { error: failure.error }, failure.status);
    }
    const prepared = challenge.data as {
      challenge_id?: string;
      family_id?: string;
      action?: string;
      canonical?: string;
      expires_at?: string;
      expired?: boolean;
      consumed_at?: string | null;
      cosigned_by?: string | null;
    };
    if (typeof prepared.canonical !== "string" || prepared.canonical.length === 0) {
      return json(req, { error: "canonical_form_unavailable" }, 500);
    }
    if (prepared.expired === true) return json(req, { error: "challenge_expired" }, 409);
    if (prepared.consumed_at) return json(req, { error: "challenge_consumed" }, 409);
    if (prepared.cosigned_by) return json(req, { error: "challenge_already_cosigned" }, 409);

    const verified = await verifyCosignature(rest, {
      familyId: String(prepared.family_id ?? ""),
      canonical: prepared.canonical,
      cosignature: request.parent_cosignature,
      // Recording a co-signature for a household that is not in split custody is refused
      // by the database; saying it here too keeps the reason out of a PT409.
      latched: true,
    });
    if (!verified.ok) return json(req, { error: verified.error }, verified.status);

    const recorded = await rest.rpc("rpc_record_action_cosignature_v1", {
      p_challenge: request.challenge_id,
      p_parent_key_id: verified.stored.parent_key_id,
      p_scheme: verified.stored.scheme,
      p_signature_b64: verified.stored.signature_b64,
      p_authenticator_data_b64url: verified.stored.authenticator_data_b64url ?? null,
      p_client_data_json_b64url: verified.stored.client_data_json_b64url ?? null,
    });
    if (recorded.error) {
      const failure = classifyCanonicalError(recorded.error);
      return json(req, { error: failure.error }, failure.status);
    }

    return json(req, {
      ok: true,
      challenge_id: request.challenge_id,
      action: prepared.action ?? null,
      parent_cosignature: verified.stored,
    });
  }


  // What the database says about this device: which family it belongs to, which
  // signing key it considers active, whether it advertised v2, and whether the
  // family's custody is latched. Every one of those decisions belongs to
  // Postgres; the function only reads them.
  const context = await rest.rpc("rpc_signing_context_v1", { p_device: request.device_id });
  if (context.error) {
    const failure = classifyCanonicalError(context.error);
    return json(req, { error: failure.error }, failure.status);
  }
  const signing = context.data as {
    family_id?: string;
    signing_key_id?: string | null;
    envelope_v2?: boolean;
    split_custody_latched?: boolean;
    current_revision?: number;
  };

  // R12-CR-08: the key this function holds must be the key the database calls
  // active, on every operation — not only the unenroll path.
  if (signing.signing_key_id !== keyId) {
    return json(req, { error: "signing_key_mismatch" }, 503);
  }
  if (typeof signing.family_id !== "string") {
    return json(req, { error: "canonical_form_unavailable" }, 500);
  }

  const selected = selectEnvelopeVersion({
    requested: request.envelope_version,
    advertisedV2: signing.envelope_v2 === true,
    custodyLatched: signing.split_custody_latched === true,
  });
  if (selected.error) return json(req, { error: selected.error }, selected.status);
  const envelopeVersion = selected.version;

  let canonicalText: string;
  let signedText: string;
  let bodySha256: string;
  // The bytes a parent signs before the server constructs its v2 envelope. Kept so the
  // device receives the exact text its co-signature covers (W12-02C): the envelope
  // normalises `expires_at` to milliseconds, while the prepared canonical keeps the
  // microseconds Postgres rendered, so the envelope alone cannot rebuild it.
  let preparedCanonical: string | null = null;
  let domain: string | null = null;
  let expectedRevision: number | null = null;
  // The bytes a parent's key signs. Always the *body* canonical, in both envelope
  // versions: a parent authorises a policy, not the server's envelope around it, and the
  // database compares its own `base64url(sha256(body))` against what came back.
  let parentCosignature: Record<string, unknown> | null = null;

  if (request.operation === "publish_policy") {
    const canonical = await rest.rpc("rpc_policy_canonical_v1", {
      p_device: request.device_id,
      p_body: request.body,
    });
    if (canonical.error) {
      const failure = classifyCanonicalError(canonical.error);
      return json(req, { error: failure.error }, failure.status);
    }

    const result = canonical.data as { canonical?: string; sha256?: string };
    if (typeof result.canonical !== "string" || result.canonical.length === 0
      || typeof result.sha256 !== "string") {
      return json(req, { error: "canonical_form_unavailable" }, 500);
    }

    canonicalText = result.canonical;
    bodySha256 = result.sha256;

    // 2-of-2, before anything is signed: a latched household's policy does not get a
    // server signature until the other parent's is verified.
    const cosigned = await verifyCosignature(rest, {
      familyId: signing.family_id,
      canonical: result.canonical,
      cosignature: request.parent_cosignature,
      latched: signing.split_custody_latched === true,
    });
    if (cosigned.ok) {
      parentCosignature = cosigned.stored;
    } else if (cosigned.error !== "parent_cosignature_missing") {
      // "Missing" is fine for an unlatched household; every other answer is a refusal.
      return json(req, { error: cosigned.error }, cosigned.status);
    }

    const current = Number.isInteger(signing.current_revision) ? Number(signing.current_revision) : 0;

    // The envelope names the revision it was signed for, so that revision is
    // the only one the publish can succeed against. (v1 left this null and
    // trusted whatever revision the form carried.)
    const envelope = policyEnvelope({
      deviceId: request.device_id,
      familyId: signing.family_id,
      policyVersion: current + 1,
      bodySha256,
      issuedAt: new Date(),
      signingKeyId: keyId,
    });
    domain = POLICY_DOMAIN;
    signedText = envelopeText(POLICY_DOMAIN, envelope);
    expectedRevision = current;
    canonicalText = signedText.slice(POLICY_DOMAIN.length);
  } else {
    const prepared = await rest.rpc("rpc_prepare_unenroll_v1", {
      p_device: request.device_id,
      p_command_id: request.command_id,
      p_kind: request.kind,
      p_ttl_seconds: request.ttl_seconds,
      // The expiry the parent's key signed over, when the browser ceremony had to name one.
      // Null keeps the server-stamped behaviour, which is what a single-custody unenroll and
      // an air-gapped card that signed the second version of the bytes both still use. The
      // text is passed through untouched: the canonical contains it verbatim, and
      // re-rendering even microseconds would change the bytes being verified.
      p_expires_at: request.expires_at ?? null,
    });
    if (prepared.error) {
      const failure = classifyCanonicalError(prepared.error);
      return json(req, { error: failure.error }, failure.status);
    }

    const authorization = prepared.data as {
      canonical?: string;
      sha256?: string;
      policy_key_id?: string;
      policy_revision?: number;
      device_key_fingerprint?: string;
      expires_at?: string;
    };
    if (typeof authorization.canonical !== "string" || authorization.canonical.length === 0) {
      return json(req, { error: "canonical_form_unavailable" }, 500);
    }
    if (authorization.policy_key_id !== keyId) {
      return json(req, { error: "signing_key_mismatch" }, 503);
    }

    canonicalText = authorization.canonical;
    preparedCanonical = authorization.canonical;
    bodySha256 = String(authorization.sha256 ?? "");

    // An unenrollment tears Device Owner off a phone. In split custody that is exactly the
    // action one parent must not be able to take alone, so the same gate applies.
    const cosigned = await verifyCosignature(rest, {
      familyId: signing.family_id,
      canonical: authorization.canonical,
      cosignature: request.parent_cosignature,
      latched: signing.split_custody_latched === true,
    });
    if (cosigned.ok) {
      parentCosignature = cosigned.stored;
    } else if (cosigned.error !== "parent_cosignature_missing") {
      return json(req, { error: cosigned.error }, cosigned.status);
    }
    // An unenrollment carries the same envelope as a policy: the tag says what
    // the signature is for, and the bound fields are what the queue re-checks
    // against live device state.
    const envelope = unenrollEnvelope({
      commandId: request.command_id,
      deviceId: request.device_id,
      deviceKeyFingerprint: String(authorization.device_key_fingerprint ?? ""),
      expiresAt: String(authorization.expires_at ?? ""),
      familyId: signing.family_id,
      kind: request.kind,
      policyKeyId: keyId,
      policyRevision: Number(authorization.policy_revision),
    });
    domain = UNENROLL_DOMAIN;
    signedText = envelopeText(UNENROLL_DOMAIN, envelope);
    canonicalText = signedText.slice(UNENROLL_DOMAIN.length);
  }

  let signature: string;
  try {
    signature = await signCanonical(pkcs8, signedText);
  } catch (_e) {
    return json(req, { error: "signing_failed" }, 500);
  }

  // `sha256` is the hash of the exact bytes that were signed, in both versions,
  // because that is the value the queue RPC and the device recompute. For v1 it
  // equals the body hash the caller already knows.
  const signedSha256 = await sha256Hex(signedText);

  return json(req, {
    key_id: keyId,
    algorithm: "Ed25519",
    envelope_version: envelopeVersion,
    domain: domain === null ? null : domainName(domain),
    sha256: signedSha256,
    body_sha256: bodySha256,
    expected_revision: expectedRevision,
    canonical: canonicalText,
    // PostgreSQL text cannot contain the NUL domain separator. The RPC stores
    // the signed bytes as base64 and decodes them before verification.
    signed_payload: textToB64(signedText),
    signature,
    // The other parent's signature, verified above and returned so the caller publishes
    // with it (rpc_publish_policy_v3 / the command payload). Null when the household is
    // not in split custody, which is what keeps a single-parent publish backward
    // compatible.
    parent_cosignature: parentCosignature,
    prepared_canonical: preparedCanonical,
  });
});
