// @ts-nocheck
import { corsHeaders, handleCors } from "../_shared/cors.js";
import { readBoundedBody } from "../_shared/request-body.js";
import { createRestClient } from "../_shared/postgrest.js";
import { verifyDeviceSignature } from "./crypto.mjs";

const STATUS = {
  invalid_request: 400,
  invalid_json: 400,
  clock_skew: 401,
  device_revoked: 403,
  nonce_replay: 409,
  signature_invalid: 401,
  auth_rate_limited: 429,
  auth_unavailable: 502,
};
const json = (request, body, status = 200) => {
  const headers = corsHeaders(request);
  headers.set("content-type", "application/json");
  return new Response(JSON.stringify(body), { status, headers });
};
const fail = (request, error) => json(request, { error }, STATUS[error] ?? 400);
const canonical = (installId, nonce, issuedAt) =>
  `device-session\n${installId}\n${nonce}\n${issuedAt}`;

async function authRequest(url, key, path, body, admin = false) {
  try {
    const headers = new Headers();
    headers.set("apikey", key);
    headers.set("authorization", `Bearer ${key}`);
    headers.set("content-type", "application/json");
    const response = await fetch(`${url}/auth/v1/${admin ? "admin/" : ""}${path}`, {
      method: "POST",
      headers,
      body: JSON.stringify(body),
      signal: AbortSignal.timeout(10_000),
    });
    return { status: response.status, data: await response.json().catch(() => null) };
  } catch {
    return { status: 502, data: null };
  }
}
function authFailure(request, response) {
  return fail(request, response.status === 429 ? "auth_rate_limited" : "auth_unavailable");
}

Deno.serve(async (request) => {
  const cors = handleCors(request);
  if (cors) return cors;
  if (request.method !== "POST") return json(request, { error: "method_not_allowed" }, 405);
  const url = Deno.env.get("SUPABASE_URL");
  const key = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY");
  if (!url || !key) return json(request, { error: "server_misconfigured" }, 500);
  const read = await readBoundedBody(request);
  if (!read.ok) return json(request, { error: read.error }, read.status);
  let payload;
  try { payload = JSON.parse(read.text); } catch { return fail(request, "invalid_json"); }

  if (payload.action === "magiclink_generate") {
    const email = String(payload.email ?? "").trim().toLowerCase();
    const redirectTo = String(payload.redirect_to ?? "").trim();
    if (!email || !redirectTo) return fail(request, "invalid_request");
    const response = await authRequest(url, key, "generate_link", {
      type: "magiclink", email, redirect_to: redirectTo,
    }, true);
    if (response.status >= 400 || !response.data?.action_link) return authFailure(request, response);
    return json(request, { action_link: response.data.action_link });
  }
  if (payload.action === "magiclink_verify") {
    const tokenHash = String(payload.token_hash ?? "");
    if (!/^[A-Za-z0-9_-]{16,256}$/.test(tokenHash)) return fail(request, "invalid_request");
    const response = await authRequest(url, key, "verify", { token_hash: tokenHash, type: "magiclink" });
    if (response.status >= 400 || !response.data?.access_token) return authFailure(request, response);
    return json(request, { session: response.data });
  }

  const installId = String(payload.install_id ?? "").trim();
  const nonce = String(payload.nonce ?? "");
  const issuedAt = String(payload.issued_at ?? "");
  const deviceId = String(payload.device_id ?? "");
  const signature = String(payload.signature ?? "");
  if (!/^[A-Za-z0-9._:-]{8,200}$/.test(installId) || !nonce || nonce.length > 512 ||
      !issuedAt || !deviceId || !signature) return fail(request, "invalid_request");
  const issuedMs = Date.parse(issuedAt);
  if (!Number.isFinite(issuedMs) || Math.abs(Date.now() - issuedMs) > 300_000) {
    return fail(request, "clock_skew");
  }

  const rest = createRestClient({ url, authorization: `Bearer ${key}` });
  const claim = await rest.rpc("rpc_claim_device_session_nonce_v1", {
    p_device_id: deviceId, p_install_id: installId, p_nonce: nonce,
  });
  if (claim.error) {
    if (claim.error.code === "PT409" || claim.error.message === "NONCE_REPLAYED") {
      return fail(request, "nonce_replay");
    }
    return fail(request, "device_revoked");
  }
  const row = Array.isArray(claim.data) ? claim.data[0] : claim.data;
  if (!row?.public_key_pem || !row?.device_key_algorithm || !row?.user_id) {
    return fail(request, "device_revoked");
  }
  const valid = await verifyDeviceSignature({
    publicKeySpki: row.public_key_pem,
    canonical: canonical(installId, nonce, issuedAt),
    signature,
    scheme: row.device_key_algorithm,
  });
  if (!valid) return fail(request, "signature_invalid");
  return json(request, {
    ok: true, device_id: deviceId, user_id: row.user_id,
    device_key_algorithm: row.device_key_algorithm,
  });
});
