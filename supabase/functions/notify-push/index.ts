// notify-push — UnifiedPush wake-ups (replaces the planned notify-fcm).
//
// Design points that matter more than the code:
//
//   * The payload carries NO child data. It says "sync now" and nothing else,
//     so the distributor — a third party the family did not choose to trust
//     with content — sees traffic metadata only. Commands and policy are
//     fetched by the device from Postgres, where the signature is verified.
//   * Push is an accelerator. Every command stays fetchable through
//     rpc_sync_v1, so a missing distributor, a dead endpoint, or a blocked
//     distributor degrades latency and nothing else.
//   * This function is internal and holds no table privileges. It authenticates
//     with the service-role key and can only call two RPCs: job_push_due_v1
//     (what to wake) and job_push_outcome_v1 (what happened). Service_role was
//     deliberately not exempted from the grant floor in migration 0004, so the
//     function works through that narrow door rather than around it.

import { createClient } from "https://esm.sh/@supabase/supabase-js@2.119.2";
import { deliverWake } from "../_shared/deliver.js";

const CORS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, content-type, apikey",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
};

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json", ...CORS },
  });
}

type Due = {
  device_id: string;
  distributor: string;
  endpoint: string;
  auth_secret: string | null;
  p256dh: string | null;
  auth: string | null;
};

Deno.serve(async (req: Request): Promise<Response> => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: CORS });
  if (req.method !== "POST") return json({ error: "method_not_allowed" }, 405);

  const serviceKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY");
  const url = Deno.env.get("SUPABASE_URL");
  if (!serviceKey || !url) return json({ error: "server_misconfigured" }, 500);

  if ((req.headers.get("Authorization") ?? "") !== `Bearer ${serviceKey}`) {
    return json({ error: "unauthorized" }, 401);
  }

  let body: { device_ids?: unknown } = {};
  try {
    const text = await req.text();
    if (text.trim().length > 0) body = JSON.parse(text);
  } catch {
    return json({ error: "invalid_json" }, 400);
  }

  const admin = createClient(url, serviceKey, { auth: { persistSession: false } });

  const { data: due, error } = await admin.rpc("job_push_due_v1");
  if (error) return json({ error: "query_failed", detail: error.message }, 500);

  let targets = (due ?? []) as Due[];

  // An explicit list narrows the due set; it never widens it, so a caller
  // cannot make the function notify a device that has nothing waiting.
  if (Array.isArray(body.device_ids)) {
    const only = new Set(body.device_ids.filter((d): d is string => typeof d === "string"));
    targets = targets.filter((t) => only.has(t.device_id));
  }

  if (targets.length === 0) {
    return json({ sent: 0, failed: 0, skipped: 0, reason: "nothing_pending" });
  }

  let sent = 0;
  let failed = 0;
  const errors: Array<{ device_id: string; status: number; detail: string; disabled: boolean }> = [];

  for (const t of targets) {
    const result = await deliverWake({
      endpoint: t.endpoint,
      authSecret: t.auth_secret,
      p256dh: t.p256dh,
      auth: t.auth,
    });

    const { data: outcome } = await admin.rpc("job_push_outcome_v1", {
      p_device: t.device_id,
      p_ok: result.ok,
      p_detail: result.detail,
    });

    if (result.ok) {
      sent++;
    } else {
      failed++;
      errors.push({
        device_id: t.device_id,
        status: result.status,
        detail: result.detail,
        disabled: (outcome as { status?: string } | null)?.status === "disabled",
      });
    }
  }

  return json({ sent, failed, skipped: 0, errors });
});
