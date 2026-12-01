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
// calls rpc_publish_policy_v1 with it, so publication stays auditable in SQL.

import { createClient } from "https://esm.sh/@supabase/supabase-js@2.119.2";

import { corsHeaders, handleCors } from "../_shared/cors.js";

function json(req: Request, body: unknown, status = 200): Response {
  const headers = corsHeaders(req);
  headers.set("Content-Type", "application/json");
  return new Response(JSON.stringify(body), { status, headers });
}

// Returns a plain ArrayBuffer: importKey expects BufferSource, and a
// Uint8Array<ArrayBufferLike> does not satisfy that overload under strict TS.
function b64ToBytes(b64: string): ArrayBuffer {
  const bin = atob(b64.replace(/\s+/g, ""));
  const buf = new ArrayBuffer(bin.length);
  const view = new Uint8Array(buf);
  for (let i = 0; i < bin.length; i++) view[i] = bin.charCodeAt(i);
  return buf;
}

function bytesToB64(buf: ArrayBuffer): string {
  const bytes = new Uint8Array(buf);
  let s = "";
  for (let i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i]);
  return btoa(s);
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

  let payload: {
    device_id?: string;
    body?: unknown;
    operation?: string;
    command_id?: string;
    kind?: string;
    ttl_seconds?: number;
  };
  try {
    payload = await req.json();
  } catch {
    return json(req, { error: "invalid_json" }, 400);
  }

  const deviceId = payload.device_id;
  if (!deviceId || typeof deviceId !== "string") {
    return json(req, { error: "device_id_required" }, 400);
  }
  if (payload.operation !== "unenroll_device_owner" && (payload.body === undefined || payload.body === null)) {
    return json(req, { error: "body_required" }, 400);
  }
  if (payload.operation === "unenroll_device_owner") {
    const validCommandId = typeof payload.command_id === "string"
      && /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i.test(payload.command_id);
    const validKind = payload.kind === "unenroll_device_owner" || payload.kind === "UNENROLL_DEVICE_OWNER";
    if (!validCommandId || !validKind || !Number.isInteger(payload.ttl_seconds)
        || (payload.ttl_seconds as number) < 60 || (payload.ttl_seconds as number) > 86400) {
      return json(req, { error: "invalid_unenrollment_request" }, 400);
    }
  }

  // Caller-scoped client: RLS and require_family_role decide permission.
  const supabase = createClient(url, anonKey, {
    global: { headers: { Authorization: auth } },
    auth: { persistSession: false },
  });

  const { data: canonical, error: canonError } = payload.operation === "unenroll_device_owner"
    ? await supabase.rpc(
      "rpc_prepare_unenroll_v1",
      {
        p_device: deviceId,
        p_command_id: payload.command_id,
        p_kind: payload.kind,
        p_ttl_seconds: payload.ttl_seconds,
      },
    )
    : await supabase.rpc(
      "rpc_policy_canonical_v1",
      { p_device: deviceId, p_body: payload.body },
    );

  if (canonError) {
    const status = canonError.code === "PT404" || canonError.code === "PT403" ? 403 : 400;
    return json(req, { error: "not_authorized", code: canonError.code, message: canonError.message }, status);
  }

  const canonicalText = (canonical as { canonical: string }).canonical;
  if (typeof canonicalText !== "string" || canonicalText.length === 0) {
    return json(req, { error: "canonical_form_unavailable" }, 500);
  }
  if (payload.operation === "unenroll_device_owner"
      && (canonical as { policy_key_id?: string }).policy_key_id !== keyId) {
    return json(req, { error: "signing_key_mismatch" }, 503);
  }

  let signature: string;
  try {
    const key = await crypto.subtle.importKey(
      "pkcs8",
      b64ToBytes(pkcs8),
      { name: "Ed25519" },
      false,
      ["sign"],
    );
    const sig = await crypto.subtle.sign(
      { name: "Ed25519" },
      key,
      new TextEncoder().encode(canonicalText),
    );
    signature = bytesToB64(sig);
  } catch (_e) {
    return json(req, { error: "signing_failed" }, 500);
  }

  return json(req, {
    key_id: keyId,
    algorithm: "Ed25519",
    sha256: (canonical as { sha256: string }).sha256,
    canonical: canonicalText,
    signature,
  });
});
