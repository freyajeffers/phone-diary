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
import { pushCallerAllowed } from "./auth.js";
import { classifyPushOutcome, preflightTarget } from "./dispatch.js";

import { corsHeaders, handleCors } from "../_shared/cors.js";

function json(req: Request, body: unknown, status = 200): Response {
  const headers = corsHeaders(req);
  headers.set("Content-Type", "application/json");
  return new Response(JSON.stringify(body), { status, headers });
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
  const corsResponse = handleCors(req);
  if (corsResponse) return corsResponse;
  if (req.method !== "POST") return json(req, { error: "method_not_allowed" }, 405);

  const serviceKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY");
  const url = Deno.env.get("SUPABASE_URL");
  if (!serviceKey || !url) return json(req, { error: "server_misconfigured" }, 500);

  // Two callers: the platform's own service key, and the host timer's webhook secret. The
  // secret exists because the flush moved out of Postgres (KB-S0-1A3) — the database no
  // longer holds a service-role key, so the thing that wakes phones holds one capability
  // instead: permission to ask this function to send a content-free wake.
  if (!pushCallerAllowed(req.headers.get("Authorization"), {
    serviceKey,
    webhookSecret: Deno.env.get("NOTIFY_PUSH_WEBHOOK_SECRET"),
  })) {
    return json(req, { error: "unauthorized" }, 401);
  }

  let body: { device_ids?: unknown } = {};
  try {
    const text = await req.text();
    if (text.trim().length > 0) body = JSON.parse(text);
  } catch {
    return json(req, { error: "invalid_json" }, 400);
  }

  const admin = createClient(url, serviceKey, { auth: { persistSession: false } });

  const { data: due, error } = await admin.rpc("job_push_due_v1");
  if (error) return json(req, { error: "query_failed", detail: error.message }, 500);

  let targets = (due ?? []) as Due[];

  // An explicit list narrows the due set; it never widens it, so a caller
  // cannot make the function notify a device that has nothing waiting.
  if (Array.isArray(body.device_ids)) {
    const only = new Set(body.device_ids.filter((d): d is string => typeof d === "string"));
    targets = targets.filter((t) => only.has(t.device_id));
  }

  if (targets.length === 0) {
    return json(req, { sent: 0, failed: 0, skipped: 0, reason: "nothing_pending" });
  }

  let sent = 0;
  let failed = 0;
  let persistenceFailed = 0;
  const errors: Array<{ device_id: string; status: number; detail: string; disabled: boolean }> = [];

  for (const t of targets) {
    // An endpoint that fails the SSRF policy is refused here, before
    // deliverWake builds headers or performs any WebPush encryption. The
    // refusal is still a delivery attempt as far as the job is concerned, so
    // it is recorded through the same outcome path and counts toward the
    // endpoint's failure budget.
    const preflight = preflightTarget(t.endpoint);
    const result = preflight.ok
      ? await deliverWake({
          endpoint: t.endpoint,
          authSecret: t.auth_secret,
          p256dh: t.p256dh,
          auth: t.auth,
        })
      : { ok: false, status: 0, detail: preflight.detail };

    const { data: outcome, error: outcomeError } = await admin.rpc("job_push_outcome_v1", {
      p_device: t.device_id,
      p_ok: result.ok,
      p_detail: result.detail,
    });
    const classified = classifyPushOutcome({
      deviceId: t.device_id,
      delivery: result,
      outcome: outcome as { status?: string } | null,
      outcomeError,
    });
    sent += classified.sent;
    failed += classified.failed;
    persistenceFailed += classified.persistenceFailed;
    if (classified.error) errors.push(classified.error);
  }

  return json(
    req,
    { sent, failed, persistence_failed: persistenceFailed, skipped: 0, errors },
    persistenceFailed > 0 ? 500 : 200,
  );
});
