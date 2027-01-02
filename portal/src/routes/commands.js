// @ts-check
// Commands to the phone, and the answer to a child's ask.

import { publicBaseUrl } from "../auth.js";
import { config } from "../env.js";
import {
  DANGER_FALLBACK_WORDS,
  DEFAULT_OVERRIDE_MINUTES,
  MAX_OVERRIDE_MINUTES,
  MIN_OVERRIDE_MINUTES,
  DAY_OVERRIDE_TTL_SECONDS,
  UNENROLL_CONFIRMATION,
  commandPayload,
  commandTtlSeconds,
  dangerConfirmationName,
  dayOverridePayload,
  formErrorPath,
  pauseTtlSeconds,
  typedConfirmationMatches,
} from "../lib/portal-controls.js";
import { requestManualSync, latestRevision, parentKeys } from "../lib/queries.js";
import {
  coSignRequired,
  cosignConsequence,
  cosignConfirmPhrase,
  operationSas,
  readCosignature,
} from "../lib/custody.js";
import { queueDigest, unenrollAuthorization } from "../lib/policy-envelope.js";
import { FLASH_KEYS, flashPath, returnToTarget, timeRequestReturnTarget } from "../lib/ux-helpers.js";
import { coSignPage, errorPage } from "../views.js";
import { deviceInFamily } from "./device.js";
import { formValue } from "./form-values.js";
import { familyLayout, html } from "./page-frame.js";
import { ensureCsrf } from "./session-cookie.js";
import { randomUUID } from "node:crypto";

/**
 * The one page a refused command shows: the phone did not change, and the way back is the
 * device it belongs to. Extracted because the offboarding path now has three refusals (no
 * preparation, a failed signature, a refused queue) and three copies of the same paragraph
 * is how one of them drifts into saying something else.
 *
 * @param {any} c
 * @param {any} family
 * @param {any} session
 * @param {string} deviceId
 * @param {string} heading
 * @param {string} message
 */
function renderCommandError(c, family, session, deviceId, heading, message) {
  return html(
    c,
    familyLayout(c, {
      title: "Command failed",
      email: session.email,
      familyId: family.id,
      body: errorPage({
        heading,
        message,
        actionHref: `/f/${family.id}/devices/${deviceId}`,
        actionLabel: "Try again",
      }),
    }),
    400,
  );
}

/**
 * Gets a device-bound offboarding authorization from the signing function. The
 * command UUID is created here and then reused for the queue RPC; neither side can
 * silently retarget an authorization to another command.
 *
 * In split custody the other parent's signature travels with the request (the function
 * verifies it before its own key touches anything) and `expiresAt` is the value the
 * prepared canonical named, so the server rebuilds the exact bytes that were co-signed
 * rather than stamping a fresh expiry.
 *
 * @param {any} session
 * @param {string} deviceId
 * @param {string} commandId
 * @param {string} kind
 * @param {number} ttlSeconds
 * @param {Record<string, unknown> | null} [parentCosignature]
 * @param {string | null} [expiresAt]
 */
export async function signUnenrollment(
  session,
  deviceId,
  commandId,
  kind,
  ttlSeconds,
  parentCosignature = null,
  expiresAt = null,
) {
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
      ...(parentCosignature ? { parent_cosignature: parentCosignature } : {}),
      ...(expiresAt ? { expires_at: expiresAt } : {}),
    }),
    // A signing function that accepts the connection and then says nothing must not hold a
    // parent's page open: this is one step of a command she is waiting on, and a timeout is
    // reported as a failed command rather than as a hung request.
    signal: AbortSignal.timeout(8000),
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
  // Both shapes end up here: a v1 canonical object, or a v2 envelope that names
  // its domain and carries the signed bytes. The database accepts either and
  // refuses a payload whose bound fields disagree with live state.
  //
  // The co-signature that comes back is the one the *function verified*, with its
  // `challenge_b64url` filled in — not the one the form posted, which is the same
  // signature but without the binding the queue's trigger checks.
  return {
    authorization: unenrollAuthorization(body),
    parentCosignature: body.parent_cosignature ?? null,
    // The digest of the prepared canonical the parent signed. For v2 the authorization's
    // own `sha256` is the hash of the tagged envelope (what the queue RPC checks), while
    // this is the digest the co-signature's challenge names (W12-02C).
    bodySha256: typeof body.body_sha256 === "string" ? body.body_sha256 : "",
  };
}

export async function postDeviceSync(c) {
  /** @type {any} */
  const client = c.get("client");
  /** @type {any} */
  const family = c.get("family");
  const deviceId = c.req.param("deviceId");
  const back = `/f/${family.id}/devices/${deviceId}`;
  const device = await deviceInFamily(client, family, deviceId);
  if (!device) return c.redirect(back, 303);
  // The page no longer offers this form for a removed phone, but a tab opened
  // before the removal still holds it. rpc_request_sync_v1 refuses a non-active
  // device with PT409, and the generic "try again" sentence would be a lie for an
  // action that can never succeed; say what actually happened and do not call it.
  if (String(device.enrollment_state ?? "") === "revoked") {
    return c.redirect(`${back}?error=already`, 303);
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

  if (kind === "lost_mode" && String(device.info?.device_owner ?? "") !== "true") {
    return c.redirect(`/f/${family.id}/devices/${deviceId}?error=lost-needs-managed`, 303);
  }

  const isUnenrollment = kind === "unenroll_device_owner";
  if (isUnenrollment) {
    if (String(device.info?.device_owner ?? "") !== "true") {
      return c.redirect(`/f/${family.id}/devices/${deviceId}?error=not-managed`, 303);
    }
    if (String(formValue(c, "confirmation")).trim().toUpperCase() !== UNENROLL_CONFIRMATION) {
      return c.redirect(`/f/${family.id}/devices/${deviceId}?error=Type+UNENROLL+to+confirm`, 303);
    }
  }

  // A time-boxed yes for one app. The window is the command's own length on the phone
  // (OverrideWindow), so the TTL and the payload say the same number rather than one of
  // them being decorative. The shape is checked here because the package name is a field a
  // person can edit, not one the page drew.
  const overridePackage = String(formValue(c, "override_package") ?? "").trim();
  const overrideLength = Math.round(Number(formValue(c, "override_minutes") || DEFAULT_OVERRIDE_MINUTES));
  if (kind === "override_allow") {
    const valid = /^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$/.test(overridePackage);
    if (!valid || !Number.isFinite(overrideLength) || overrideLength < MIN_OVERRIDE_MINUTES || overrideLength > MAX_OVERRIDE_MINUTES) {
      return c.redirect(`/f/${family.id}/devices/${deviceId}?error=override-invalid`, 303);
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

  // -------------------------------------------------------------------------
  // Split custody: a latched household unenrolls with both parents' keys
  // -------------------------------------------------------------------------
  // The command is prepared first, then signed, because a co-signature has to be made over
  // bytes the parent can see *before* the server signs anything (W12-02B). `pd_expires_at`
  // is the expiry the prepared canonical named; it comes back on the co-signed POST so the
  // second call rebuilds the identical canonical instead of stamping a new one a few
  // milliseconds later.
  const commandId = isUnenrollment
    ? (String(formValue(c, "pd_command_id") ?? "").trim() || randomUUID())
    : "";
  const back = `/f/${family.id}/devices/${deviceId}`;
  const defaultReturn = dayOverride ? `${back}/calendar` : back;
  const rawReturnTo = String(formValue(c, "return_to") ?? "").trim();
  const validatedReturn = rawReturnTo
    ? returnToTarget({
        returnTo: rawReturnTo,
        fallback: defaultReturn,
        baseUrl: publicBaseUrl(c.req.raw),
      })
    : defaultReturn;
  const familyPrefix = `/f/${family.id}`;
  const redirectTarget =
    validatedReturn === familyPrefix || validatedReturn.startsWith(`${familyPrefix}/`)
      ? validatedReturn
      : defaultReturn;
  const preparedExpiresAt = String(formValue(c, "pd_expires_at") ?? "").trim();
  /** @type {Record<string, unknown> | null} */
  let parentCosignature = null;
  let authorizationSha256 = "";

  if (isUnenrollment) {
    const custody = await parentKeys(client, family.id);
    if (coSignRequired(custody)) {
      parentCosignature = readCosignature((name) => String(formValue(c, name) ?? ""));
      if (!parentCosignature) {
        const prepared = await client.rpc("rpc_prepare_unenroll_v1", {
          p_device: deviceId,
          p_command_id: commandId,
          p_kind: kind,
          p_ttl_seconds: ttlSeconds,
        });
        if (prepared.error || !prepared.data?.canonical) {
          return renderCommandError(
            c,
            family,
            session,
            deviceId,
            "Could not prepare offboarding",
            "The phone was not changed. Try again after checking that the phone is still managed.",
          );
        }
        const mine = (custody.keys ?? []).filter(
          (/** @type {any} */ key) => key.mine === true && key.status === "active",
        );
        const canonical = String(prepared.data.canonical ?? "");
        const confirmPhrase = cosignConfirmPhrase(kind, family, String(device.nickname ?? ""));
        return html(
          c,
          familyLayout(c, {
            title: "Co-sign the offboarding",
            email: session.email,
            familyId: family.id,
            body: coSignPage({
              family,
              csrf: ensureCsrf(c),
              action: kind,
              title: "Co-sign the offboarding",
              summary: "Taking Device Owner off this phone needs the other parent's key as well as the request.",
              challenge: String(prepared.data.challenge_b64url ?? ""),
              sha256: String(prepared.data.sha256 ?? ""),
              offline: canonical,
              keys: mine,
              returnPath: back,
              // The same route that drew this page finishes the command: it re-verifies the
              // UNENROLL confirmation from the carried field and signs with both keys.
              postPath: `${back}/commands`,
              sas: await operationSas("unenroll_device_owner", canonical),
              confirmPhrase,
              consequence: cosignConsequence("unenroll_device_owner"),
              intent: {
                kind,
                confirmation: UNENROLL_CONFIRMATION,
                pd_command_id: commandId,
                pd_expires_at: String(prepared.data.expires_at ?? ""),
              },
            }),
          }),
        );
      }
      // Typed device nickname before the hardware-key signature (W12-02G): the offline
      // key card path posts the same field, and both arrive here on the next request.
      if (!typedConfirmationMatches(formValue(c, "cosign_confirm"), String(device.nickname ?? ""))) {
        return c.redirect(formErrorPath(back, "confirm-cosign"), 303);
      }
    }
  }

  /** @type {Record<string, any>} */
  let rpcArgs = {
    p_device: deviceId,
    p_kind: kind,
    p_payload: dayOverride ?? commandPayload(kind, {
      minutes,
      overridePackage,
      overrideMinutes: overrideLength,
      lost: String(formValue(c, "lost") ?? "") === "on",
    }),
    p_ttl_seconds: dayOverride
      ? DAY_OVERRIDE_TTL_SECONDS
      : commandTtlSeconds(kind, {
          unenrollSeconds: ttlSeconds,
          pauseSeconds,
          overrideMinutes: overrideLength,
        }),
  };

  try {
    if (isUnenrollment) {
      const signedUnenroll = await signUnenrollment(
        session,
        deviceId,
        commandId,
        kind,
        ttlSeconds,
        parentCosignature,
        preparedExpiresAt || null,
      );
      const authorization = signedUnenroll.authorization;
      // The queue trigger compares the parent co-signature's challenge against this digest,
      // and the parent signed the prepared canonical, not the tagged envelope.
      authorizationSha256 = queueDigest(signedUnenroll);
      rpcArgs = {
        ...rpcArgs,
        // Three fields, and the database's own trigger checks all three exist and agree:
        // `authorization` is the server's signature over the canonical, `sha256` is that
        // canonical's digest, and `parent_cosignature.challenge_b64url` has to be the very
        // same digest in base64url — which is what binds the parent's signature to *this*
        // command rather than to "an offboarding, somewhere".
        p_payload: {
          authorization,
          sha256: authorizationSha256,
          ...(signedUnenroll.parentCosignature
            ? { parent_cosignature: signedUnenroll.parentCosignature }
            : {}),
        },
        p_command_id: commandId,
      };
    }
  } catch (err) {
    console.error("portal: unenrollment signing failed:", err.message);
    return renderCommandError(
      c,
      family,
      session,
      deviceId,
      "Could not prepare offboarding",
      "The phone was not changed. Try again after checking that the phone is still managed.",
    );
  }

  const { error } = await client.rpc("rpc_issue_command_v1", rpcArgs);

  if (error) {
    // A latched household's destructive command is refused by the database until a prepared
    // action has been co-signed. Saying "try again" there would be a lie; the parent is sent
    // to the step that is actually missing, and comes back to press the button again.
    if (String(error.message ?? "") === "PARENT_COSIGNATURE_REQUIRED") {
      return c.redirect(
        `/f/${family.id}/custody/cosign?action=${encodeURIComponent(kind)}`
          + `&device=${encodeURIComponent(deviceId)}`
          + `&return=${encodeURIComponent(back)}`,
        303,
      );
    }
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
          actionHref: redirectTarget,
          actionLabel: "Try again",
        }),
      }),
      400,
    );
  }

  return c.redirect(
    flashPath(redirectTarget, {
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
