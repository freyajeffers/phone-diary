// @ts-check
// Commands to the phone, and the answer to a child's ask.

import { publicBaseUrl } from "../auth.js";
import { config } from "../env.js";
import {
  DANGER_FALLBACK_WORDS,
  DAY_OVERRIDE_TTL_SECONDS,
  UNENROLL_CONFIRMATION,
  dangerConfirmationName,
  dayOverridePayload,
  formErrorPath,
  pauseTtlSeconds,
  typedConfirmationMatches,
} from "../lib/portal-controls.js";
import { requestManualSync, latestRevision } from "../lib/queries.js";
import { FLASH_KEYS, flashPath, timeRequestReturnTarget } from "../lib/ux-helpers.js";
import { errorPage } from "../views.js";
import { deviceInFamily } from "./device.js";
import { formValue } from "./form-values.js";
import { familyLayout, html } from "./page-frame.js";
import { getCookie } from "hono/cookie";
import { randomUUID } from "node:crypto";

/**
 * Gets a device-bound offboarding authorization from the signing function. The
 * command UUID is created here and then reused for the queue RPC; neither side can
 * silently retarget an authorization to another command.
 *
 * @param {any} session
 * @param {string} deviceId
 * @param {string} commandId
 * @param {string} kind
 * @param {number} ttlSeconds
 */
export async function signUnenrollment(session, deviceId, commandId, kind, ttlSeconds) {
  const response = await fetch(`${config.functionsUrl}/sign-policy`, {
    method: "POST",
    headers: {
      apikey: config.anonKey,
      Authorization: `Bearer ${session.access_token}`,
      "content-type": "application/json",
    },
    body: JSON.stringify({
      operation: "unenroll_device_owner",
      device_id: deviceId,
      command_id: commandId,
      kind,
      ttl_seconds: ttlSeconds,
    }),
  });
  let body = null;
  try {
    body = await response.json();
  } catch {
    // Keep the parent-facing error generic; the function response is not a UI contract.
  }
  if (!response.ok || !body || typeof body !== "object") {
    throw new Error(`signing function returned HTTP ${response.status}`);
  }
  for (const field of ["key_id", "canonical", "signature", "sha256"]) {
    if (typeof body[field] !== "string" || body[field].length === 0) {
      throw new Error("signing function returned an incomplete authorization");
    }
  }
  return {
    key_id: body.key_id,
    canonical: body.canonical,
    signature: body.signature,
    sha256: body.sha256,
  };
}

export async function postDeviceSync(c) {
  /** @type {any} */
  const client = c.get("client");
  /** @type {any} */
  const family = c.get("family");
  const deviceId = c.req.param("deviceId");
  const back = `/f/${family.id}/devices/${deviceId}`;
  if (!(await deviceInFamily(client, family, deviceId))) return c.redirect(back, 303);
  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    return c.redirect(formErrorPath(back, "sync-request-expired"), 303);
  }

  try {
    await requestManualSync(client, deviceId);
  } catch (error) {
    console.error("portal: manual sync request failed:", String(error));
    return c.redirect(`${back}?error=sync-request-failed`, 303);
  }
  return c.redirect(`${back}?ok=sync-requested`, 303);
}

export async function postDeviceCommands(c) {
  /** @type {any} */
  const client = c.get("client");
  /** @type {any} */
  const session = c.get("session");
  /** @type {any} */
  const family = c.get("family");
  const deviceId = c.req.param("deviceId");

  const device = await deviceInFamily(client, family, deviceId);
  if (!device) {
    return html(
      c,
      familyLayout(c, {
        title: "Not found",
        email: session.email,
        body: errorPage({ message: "That device is not part of this family." }),
      }),
      404,
    );
  }

  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    return c.redirect(formErrorPath(`/f/${family.id}/devices/${deviceId}`), 303);
  }

  const kind = String(formValue(c, "kind"));
  const minutes = Number(formValue(c, "minutes") || 15);
  const ttlSeconds = 600;

  // A pause is a length of time, and the phone ends it at the command's own
  // `expires_at` (`CommandApplier.applyPause`), so the TTL *is* the pause. The presets
  // (and their clamp to what `rpc_issue_command_v1` accepts) live in portal-controls.js;
  // no `minutes` goes in the payload because the device does not read one there, and a
  // field that looks authoritative but is ignored is worse than no field.
  const pauseSeconds = pauseTtlSeconds(formValue(c, "pause_minutes") || formValue(c, "minutes"));

  // Erasing a phone is the one command that cannot be undone from here, so it asks
  // the parent to type the phone's own name. A stray click should not destroy a diary,
  // and a word true of every handset cannot catch the wrong one.
  const resetName = dangerConfirmationName(device.nickname, DANGER_FALLBACK_WORDS.reset);
  if (kind === "reset_device" && !typedConfirmationMatches(formValue(c, "confirm"), resetName)) {
    return c.redirect(`/f/${family.id}/devices/${deviceId}?error=confirm-reset`, 303);
  }

  const isUnenrollment = kind === "unenroll_device_owner";
  if (isUnenrollment) {
    if (String(device.info?.device_owner ?? "") !== "true") {
      return c.redirect(`/f/${family.id}/devices/${deviceId}?error=This+phone+is+not+managed`, 303);
    }
    if (String(formValue(c, "confirmation")).trim().toUpperCase() !== UNENROLL_CONFIRMATION) {
      return c.redirect(`/f/${family.id}/devices/${deviceId}?error=Type+UNENROLL+to+confirm`, 303);
    }
  }

  // A snow day is a word, not a number: `snow_day` or `sick_day`, and anything else is
  // refused here rather than queued as a command the phone would reject on arrival.
  const dayOverride = kind === "day_override" ? dayOverridePayload(formValue(c, "day")) : null;
  if (kind === "day_override" && dayOverride === null) {
    return c.redirect(
      formErrorPath(`/f/${family.id}/devices/${deviceId}/calendar`, "day-override-unknown"),
      303,
    );
  }

  if (dayOverride) {
    // The control is only drawn on a phone with a managed-device block, so the route has
    // to agree: a command queued for a phone with no school schedule would be delivered,
    // acknowledged, and change nothing on screen — a success message covering a no-op.
    const revision = await latestRevision(client, deviceId);
    const owner = revision?.body?.device_owner ?? revision?.body?.rules?.device_owner ?? null;
    if (!owner || typeof owner !== "object") {
      return c.redirect(
        formErrorPath(`/f/${family.id}/devices/${deviceId}/calendar`, "day-override-no-policy"),
        303,
      );
    }
  }

  /** @type {Record<string, any>} */
  let rpcArgs = {
    p_device: deviceId,
    p_kind: kind,
    p_payload: kind === "bonus_time" ? { minutes } : dayOverride ?? {},
    p_ttl_seconds: isUnenrollment
      ? ttlSeconds
      : dayOverride
        ? DAY_OVERRIDE_TTL_SECONDS
        : kind === "pause"
          ? pauseSeconds
          : 3600,
  };

  try {
    if (isUnenrollment) {
      const commandId = randomUUID();
      const authorization = await signUnenrollment(
        session,
        deviceId,
        commandId,
        kind,
        ttlSeconds,
      );
      rpcArgs = {
        ...rpcArgs,
        p_payload: { authorization },
        p_command_id: commandId,
      };
    }
  } catch (err) {
    console.error("portal: unenrollment signing failed:", err.message);
    return html(
      c,
      familyLayout(c, {
        title: "Command failed",
        email: session.email,
        familyId: family.id,
        body: errorPage({
          heading: "Could not prepare offboarding",
          message: "The phone was not changed. Try again after checking that the phone is still managed.",
          actionHref: `/f/${family.id}/devices/${deviceId}`,
          actionLabel: "Try again",
        }),
      }),
      400,
    );
  }

  const { error } = await client.rpc("rpc_issue_command_v1", rpcArgs);

  if (error) {
    console.error("portal: command RPC failed:", error.message);
    return html(
      c,
      familyLayout(c, {
        title: "Command failed",
        email: session.email,
        familyId: family.id,
        body: errorPage({
          heading: "Could not send command",
          message: "The command could not be sent to the phone. Go back and try again.",
          actionHref: `/f/${family.id}/devices/${deviceId}`,
          actionLabel: "Try again",
        }),
      }),
      400,
    );
  }

  return c.redirect(
    flashPath(dayOverride ? `/f/${family.id}/devices/${deviceId}/calendar` : `/f/${family.id}/devices/${deviceId}`, {
      notice: FLASH_KEYS.commandSent,
    }),
    303,
  );
}

// ---------------------------------------------------------------------------
// Answering a child's request for more time
// ---------------------------------------------------------------------------
export async function postTimeRequest(c) {
  const client = c.get("client");
  const session = c.get("session");
  /** @type {any} */
  const family = c.get("family");
  const requestId = c.req.param("requestId");

  // The same ask is answered from two pages — the phone's own page and Requests — and a
  // parent who answered it on one of them was sent to the family overview, which shows
  // neither the request nor what happened to it. The form says where it came from; the
  // path is checked against this origin and against the two pages that can carry the
  // answer, and the confirmation rides back with it.
  const target = timeRequestReturnTarget({
    returnTo: String(formValue(c, "return_to") ?? ""),
    referer: c.req.header("referer") ?? "",
    familyId: family.id,
    baseUrl: publicBaseUrl(c.req.raw),
  });

  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    // Back to the page she answered from, with the expired-form sentence, rather than to
    // Requests: the request is still listed there and she can answer it again.
    return c.redirect(formErrorPath(target), 303);
  }
  // Three shapes reach this route and all three mean the same thing. The queue's quick
  // answers name the minutes they grant (`grant=15|30`, or `asked` for the child's own
  // number); the phone's own page posts a number in `minutes` beside `decision=approve`;
  // and an old bookmark or a harness posts that same pair. `grant` wins when it is there,
  // because it is the control the parent pressed and the two cannot both be right.
  const grant = String(formValue(c, "grant") ?? "");
  const approve = grant !== "" || String(formValue(c, "decision")) === "approve";
  // `Number("")` is 0, and a grant of zero minutes is a validation failure — so a missing
  // number has to stay missing. The RPC then falls back to the amount the child asked for,
  // which is the one thing this route cannot know.
  const posted = formValue(c, "minutes");
  const asked = posted === "" || posted === undefined ? Number.NaN : Number(posted);
  const minutes = grant === "" || grant === "asked" ? asked : Number(grant);

  const { error } = await client.rpc("rpc_resolve_time_request_v1", {
    p_request: requestId,
    p_approve: approve,
    p_minutes: approve && Number.isFinite(minutes) ? minutes : null,
  });

  if (error) {
    console.error("portal: time-request RPC failed:", error.message);
    return html(
      c,
      familyLayout(c, {
        title: "Could not answer",
        email: session.email,
        familyId: family.id,
        body: errorPage({
          heading: "Could not answer this request",
          message: "The request could not be updated. Return to the page you answered it on and try again.",
          actionHref: target,
          actionLabel: "Try again",
        }),
      }),
      400,
    );
  }

  return c.redirect(
    flashPath(target, { notice: approve ? FLASH_KEYS.timeRequestApproved : FLASH_KEYS.timeRequestDenied }),
    303,
  );
}
