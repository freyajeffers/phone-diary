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
// Two envelope versions (R9-CR-01, R10-05):
//
//   * **v1** — the body text Postgres produced, signed directly. What every
//     deployed phone knows how to verify.
//   * **v2** — a domain tag, then the RFC 8785 canonical form of an envelope
//     binding device, family, revision, body hash, signing key and issue time.
//     Emitted only for a phone that advertised `envelope_v2` (or a family whose
//     split custody is latched), because a v1 phone that receives v2 bytes
//     refuses the policy and stops applying limits.
//
// The version is chosen here and nowhere else: `ENFORCE_ENVELOPE_V2_ONLY`
// (Wave S0-2B) retires v1, and a caller cannot ask for a downgrade on a capable
// device or an upgrade on an incapable one.

import { corsHeaders, handleCors } from "../_shared/cors.js";
import { createRestClient } from "../_shared/postgrest.js";
import { classifyCanonicalError } from "./contract.js";
import { signCanonical } from "./crypto.mjs";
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
  const enforceV2Only = Deno.env.get("ENFORCE_ENVELOPE_V2_ONLY") === "true";

  if (!url || !anonKey) return json(req, { error: "server_misconfigured" }, 500);
  if (!keyId || !pkcs8) {
    // fail closed and loudly: an unsigned policy must never look publishable
    return json(req, { error: "signing_key_unavailable" }, 503);
  }

  let payload: unknown;
  try {
    payload = await req.json();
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
    enforceV2Only,
    requested: request.envelope_version,
    advertisedV2: signing.envelope_v2 === true,
    custodyLatched: signing.split_custody_latched === true,
  });
  if (selected.error) return json(req, { error: selected.error }, selected.status);
  const envelopeVersion = selected.version;

  let canonicalText: string;
  let signedText: string;
  let bodySha256: string;
  let domain: string | null = null;
  let expectedRevision: number | null = null;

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
    const current = Number.isInteger(signing.current_revision) ? Number(signing.current_revision) : 0;

    if (envelopeVersion === 2) {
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
      signedText = canonicalText;
    }
  } else {
    const prepared = await rest.rpc("rpc_prepare_unenroll_v1", {
      p_device: request.device_id,
      p_command_id: request.command_id,
      p_kind: request.kind,
      p_ttl_seconds: request.ttl_seconds,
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
    bodySha256 = String(authorization.sha256 ?? "");
    if (envelopeVersion === 2) {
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
    } else {
      signedText = canonicalText;
    }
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
    signed_payload: signedText,
    signature,
  });
});
