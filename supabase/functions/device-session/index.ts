// device-session — hardware-key session recovery for enrolled Android devices.
//
// Verifies a domain-separated signature produced by the phone's enrolled
// ECDSA-P256 (Android Keystore) or legacy Ed25519 key against devices.public_key_pem,
// enforces replay protection via rpc_claim_device_session_nonce_v1, lazily binds a
// synthetic RFC 2606 @device.invalid email to the device's existing auth.users row,
// and mints a fresh GoTrue session (managed ES256) without sending any email.

import { handleCors, jsonResponse } from "../_shared/cors.js";
import { readBoundedBody } from "../_shared/request-body.js";
import { canonicalMessage, verifyDeviceSignature } from "./crypto.mjs";

const MAX_SKEW_SECONDS = 300;
const MAX_BODY_BYTES = 4096;

Deno.serve(async (req: Request): Promise<Response> => {
  const preflight = handleCors(req);
  if (preflight) return preflight;
  if (req.method !== "POST") return jsonResponse(req, { error: "METHOD_NOT_ALLOWED" }, 405);

  const supabaseUrl = Deno.env.get("SUPABASE_URL");
  const serviceKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY");
  const anonKey = Deno.env.get("SUPABASE_ANON_KEY");
  if (!supabaseUrl || !serviceKey || !anonKey) {
    return jsonResponse(req, { error: "SERVER_MISCONFIGURED" }, 500);
  }

  const bodyResult = await readBoundedBody(req, MAX_BODY_BYTES);
  if (!bodyResult.ok) {
    return jsonResponse(req, { error: bodyResult.error }, bodyResult.status);
  }

  let payload: Record<string, unknown>;
  try {
    payload = JSON.parse(bodyResult.text);
  } catch {
    return jsonResponse(req, { error: "INVALID_JSON" }, 400);
  }

  const deviceId = typeof payload.device_id === "string" ? payload.device_id.trim() : "";
  const installId = typeof payload.install_id === "string" ? payload.install_id.trim() : "";
  const nonce = typeof payload.nonce === "string" ? payload.nonce.trim() : "";
  const signatureB64 = typeof payload.signature_b64 === "string" ? payload.signature_b64.trim() : "";
  const ts = typeof payload.ts === "number" ? payload.ts : Number(payload.ts);

  if (!deviceId || !installId || !nonce || !signatureB64 || !Number.isFinite(ts)) {
    return jsonResponse(req, { error: "MISSING_FIELDS" }, 400);
  }

  const nowSec = Math.floor(Date.now() / 1000);
  if (Math.abs(nowSec - ts) > MAX_SKEW_SECONDS) {
    return jsonResponse(req, { error: "CLOCK_SKEW" }, 401);
  }

  // 1. Atomically verify active device + install_id + single-use nonce.
  const claimResp = await fetch(`${supabaseUrl}/rest/v1/rpc/rpc_claim_device_session_nonce_v1`, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      apikey: serviceKey,
      Authorization: `Bearer ${serviceKey}`,
    },
    body: JSON.stringify({
      p_device_id: deviceId,
      p_install_id: installId,
      p_nonce: nonce,
      p_ttl_seconds: MAX_SKEW_SECONDS * 2,
    }),
  });

  if (!claimResp.ok) {
    const errText = await claimResp.text();
    if (errText.includes("DEVICE_REVOKED")) {
      return jsonResponse(req, { error: "DEVICE_REVOKED" }, 403);
    }
    if (errText.includes("NONCE_REPLAYED")) {
      return jsonResponse(req, { error: "NONCE_REPLAYED" }, 409);
    }
    if (errText.includes("INVALID_NONCE")) {
      return jsonResponse(req, { error: "INVALID_NONCE" }, 400);
    }
    return jsonResponse(req, { error: "CLAIM_FAILED" }, 502);
  }

  const rows = await claimResp.json();
  const device = Array.isArray(rows) ? rows[0] : rows;
  if (!device?.user_id || !device?.public_key_pem) {
    return jsonResponse(req, { error: "DEVICE_REVOKED" }, 403);
  }

  // 2. Verify hardware/device signature against devices.public_key_pem.
  const verified = await verifyDeviceSignature({
    publicKeyPem: device.public_key_pem,
    algorithm: device.device_key_algorithm ?? "Ed25519",
    messageBytes: canonicalMessage(deviceId, installId, ts, nonce),
    signatureB64,
  }).catch(() => false);

  if (!verified) {
    return jsonResponse(req, { error: "INVALID_SIGNATURE" }, 401);
  }

  // 3. Lazily attach synthetic @device.invalid email to the device's existing user_id.
  const syntheticEmail = `device-${String(device.user_id).toLowerCase()}@device.invalid`;
  const userResp = await fetch(`${supabaseUrl}/auth/v1/admin/users/${device.user_id}`, {
    headers: { apikey: serviceKey, Authorization: `Bearer ${serviceKey}` },
  });
  if (!userResp.ok) {
    return jsonResponse(req, { error: "AUTH_LOOKUP_FAILED" }, 502);
  }
  const authUser = await userResp.json();

  if (authUser.email !== syntheticEmail) {
    const upgradeResp = await fetch(`${supabaseUrl}/auth/v1/admin/users/${device.user_id}`, {
      method: "PUT",
      headers: {
        "Content-Type": "application/json",
        apikey: serviceKey,
        Authorization: `Bearer ${serviceKey}`,
      },
      body: JSON.stringify({ email: syntheticEmail, email_confirm: true }),
    });
    if (!upgradeResp.ok) {
      return jsonResponse(req, { error: "AUTH_UPGRADE_FAILED" }, 502);
    }
  }

  // 4. Mint a fresh GoTrue session server-side without sending any email.
  const linkResp = await fetch(`${supabaseUrl}/auth/v1/admin/generate_link`, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      apikey: serviceKey,
      Authorization: `Bearer ${serviceKey}`,
    },
    body: JSON.stringify({ type: "magiclink", email: syntheticEmail }),
  });
  if (!linkResp.ok) {
    return jsonResponse(req, { error: "LINK_MINT_FAILED" }, 502);
  }
  const linkData = await linkResp.json();
  const hashedToken = linkData.hashed_token ?? linkData.properties?.hashed_token;
  if (!hashedToken) {
    return jsonResponse(req, { error: "MISSING_TOKEN_HASH" }, 502);
  }

  const verifyResp = await fetch(`${supabaseUrl}/auth/v1/verify`, {
    method: "POST",
    headers: { "Content-Type": "application/json", apikey: anonKey },
    body: JSON.stringify({ type: "magiclink", token_hash: hashedToken }),
  });
  if (!verifyResp.ok) {
    return jsonResponse(req, { error: "VERIFY_FAILED" }, verifyResp.status === 429 ? 429 : 502);
  }

  const session = await verifyResp.json();
  return jsonResponse(req, session, 200);
});
