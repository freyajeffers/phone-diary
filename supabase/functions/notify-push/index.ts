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
//   * This function is internal and holds no table privileges. It reaches the
//     database through the service role, and can only call two RPCs:
//     job_push_due_v1 (what to wake) and job_push_outcome_v1 (what happened).
//     Service_role was deliberately not exempted from the grant floor in
//     migration 0004, so the function works through that narrow door rather
//     than around it.
//
// Who may call it, and how the call is made, are both data-safety decisions:
//
//   * the caller presents either the platform's service key or the host
//     timer's `NOTIFY_PUSH_WEBHOOK_SECRET`, compared in constant time
//     (R12-CR-06). The flush runs from systemd since KB-S0-1A3 took the
//     service-role key out of Vault, so the host holds one capability that can
//     do nothing but wake phones.
//   * the PostgREST call is a local `fetch` (R10-SC-04), not a module fetched
//     from a CDN at request time. Nothing that runs beside the service key is
//     downloaded while the function is serving.
//   * a database error is reported as a status, never as `error.message`: the
//     message names tables, constraints and sometimes values, and the caller is
//     a host timer whose logs are less protected than this function.

import { corsHeaders, handleCors } from "../_shared/cors.js";
import { readBoundedBody } from "../_shared/request-body.js";
import { deliverWake } from "../_shared/deliver.js";
import { createRestClient } from "../_shared/postgrest.js";
import { pushCallerAllowed } from "./auth.js";
import { classifyPushOutcome, preflightTarget } from "./dispatch.js";
import { drainScreenshotDeletions } from "./screenshots.js";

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

  // Two callers: the platform's own service key, and the host timer's webhook
  // secret (see ./auth.js for why the second exists).
  if (!pushCallerAllowed(req.headers.get("Authorization"), {
    serviceKey,
    webhookSecret: Deno.env.get("NOTIFY_PUSH_WEBHOOK_SECRET"),
  })) {
    return json(req, { error: "unauthorized" }, 401);
  }

  const read = await readBoundedBody(req);
  if (!read.ok) return json(req, { error: read.error }, read.status);

  let body: { device_ids?: unknown } = {};
  try {
    if (read.text.trim().length > 0) body = JSON.parse(read.text);
  } catch {
    return json(req, { error: "invalid_json" }, 400);
  }

  // The service key is the caller here, so it is both the API key and the
  // bearer token PostgREST uses to pick the role.
  const db = createRestClient({
    url,
    apiKey: serviceKey,
    authorization: `Bearer ${serviceKey}`,
  });

  const due = await db.rpc("job_push_due_v1");
  if (due.error) return json(req, { error: "query_failed" }, 500);

  let targets = (due.data ?? []) as Due[];

  // An explicit list narrows the due set; it never widens it, so a caller
  // cannot make the function notify a device that has nothing waiting.
  if (Array.isArray(body.device_ids)) {
    const only = new Set(body.device_ids.filter((d): d is string => typeof d === "string"));
    targets = targets.filter((t) => only.has(t.device_id));
  }

  const isScheduledFlush = !Array.isArray(body.device_ids);
  if (targets.length === 0) {
    const screenshots = isScheduledFlush
      ? await drainScreenshotDeletions({ db, storageBaseUrl: url, serviceKey })
      : { claimed: 0, deleted: 0, failed: 0 };
    return json(req, {
      sent: 0,
      failed: 0,
      skipped: 0,
      reason: "nothing_pending",
      screenshots_deleted: screenshots.deleted,
    });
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
    // endpoint's failure budget. deliverWake repeats the check (and adds the
    // resolved-address check) before it makes a request.
    const preflight = preflightTarget(t.endpoint);
    const result = preflight.ok
      ? await deliverWake({
        endpoint: t.endpoint,
        authSecret: t.auth_secret,
        p256dh: t.p256dh,
        auth: t.auth,
      })
      : { ok: false, status: 0, detail: preflight.detail };

    const outcome = await db.rpc("job_push_outcome_v1", {
      p_device: t.device_id,
      p_ok: result.ok,
      p_detail: result.detail,
    });
    const classified = classifyPushOutcome({
      deviceId: t.device_id,
      delivery: result,
      outcome: outcome.data as { status?: string } | null,
      outcomeError: outcome.error,
    });
    sent += classified.sent;
    failed += classified.failed;
    persistenceFailed += classified.persistenceFailed;
    if (classified.error) errors.push(classified.error);
  }

  const screenshots = isScheduledFlush
    ? await drainScreenshotDeletions({ db, storageBaseUrl: url, serviceKey })
    : { claimed: 0, deleted: 0, failed: 0 };

  return json(
    req,
    {
      sent,
      failed,
      persistence_failed: persistenceFailed,
      skipped: 0,
      errors,
      screenshots_deleted: screenshots.deleted,
    },
    persistenceFailed > 0 ? 500 : 200,
  );
});
