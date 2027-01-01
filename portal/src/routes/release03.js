// @ts-check
// Release 0.3: the family pause, consented capture, and the trust ladder.
//
// Four rules the routes keep, in the order they matter:
//
//   1. The database is the authority. The gate, the five-minute window, the thirty-second
//      ceiling, the graduation door and the role check all live in RPCs; a route never
//      re-implements one, because a second copy is a second answer.
//   2. A mutation is a POST that redirects and says what happened. Rendering a write's
//      result is a page a reload repeats, and a repeated pause is a second audit entry.
//   3. A playback link is minted only after the audited RPC has answered. The URL lives
//      sixty seconds; the audit row lives as long as the family does.
//   4. A refusal comes back as a sentence on the page the form was drawn on. A 400 page
//      loses the controls, which is the worst moment to take them away.

import { publicBaseUrl } from "../auth.js";
import { config } from "../env.js";
import {
  canControlRelease,
  formatFallbackPausePartial,
  formatFallbackPauseStarted,
  graduationFilename,
  mediaKind,
  parsePauseCounts,
  pauseSeconds,
  storageObjectUrl,
} from "../lib/release03.js";
import { FLASH_KEYS, flashPath, returnToTarget } from "../lib/ux-helpers.js";
import {
  deviceMediaArtifacts,
  deviceMediaRequests,
  familyRole,
  listDevices,
  releaseOverview,
  trustLevelHistory,
} from "../lib/queries.js";
import { noticeSentence } from "../views/copy.js";
import { release03Page } from "../views.js";
import { formValue } from "./form-values.js";
import { deviceInFamily } from "./device.js";
import { familyLayout, html } from "./page-frame.js";
import { ensureCsrf } from "./session-cookie.js";

/**
 * The sentences a refused Release 0.3 action comes back with. Kept beside the routes
 * because each one is a different answer to a different question, and a single "that did
 * not work" is how a parent learns to press the button twice.
 *
 * @param {string} key
 */
function releaseErrorSentence(key) {
  switch (key) {
    case "session":
      return "That form expired, so nothing was changed. Try again.";
    case FLASH_KEYS.releaseGated:
      return "Release 0.3 is switched off until both approvals are on file. Nothing was changed.";
    case FLASH_KEYS.releaseGraduated:
      return "That phone has graduated. It is not asked for media and it is not paused.";
    case FLASH_KEYS.pauseExisting:
      return "A pause is already running. End it before starting another.";
    case FLASH_KEYS.mediaPending:
      return "One ask is already waiting on that phone. Let it lapse or be answered first.";
    case FLASH_KEYS.releaseConflict:
      return "That is not a change this phone can make from where it is. Nothing was recorded.";
    case FLASH_KEYS.releaseForbidden:
      return "Only an owner or a parent can do that.";
    case FLASH_KEYS.releaseInvalid:
      return "That value is not one this page sends. Nothing was changed.";
    case FLASH_KEYS.mediaUnavailable:
      return "The capture could not be opened just now. Private storage may not be connected yet.";
    case FLASH_KEYS.graduationUnavailable:
      return "The graduation manifest could not be built just now. Try again.";
    case FLASH_KEYS.pauseFallbackPartial:
      return "Only some active phones received the pause command. Retry the remaining phones individually.";
    case FLASH_KEYS.pauseFallbackEmpty:
      return "No active phones were found to pause.";
    default:
      return "That did not go through. Nothing was changed.";
  }
}


/**
 * Run an RPC that must not fail silently.
 *
 * supabase-js resolves with `{ data, error }` and does not reject, so a bare `await
 * client.rpc(...)` inside a try/catch reports success for every refusal the database makes —
 * a closed gate, an already-running pause, a second ask. That is the one failure mode this
 * surface cannot afford: a parent told "paused" while nothing is paused. The error is thrown
 * here so the route's single `catch` is the only thing that decides what a parent reads.
 *
 * @param {any} client @param {string} name @param {Record<string, unknown>} params
 */
async function callRpc(client, name, params) {
  const { data, error } = await client.rpc(name, params);
  if (error) throw error;
  return data;
}

/**
 * Where a refused action returns to. Every form on the release page posts to it, so one
 * function is the only place a redirect target is spelled.
 *
 * @param {any} c
 */
function releasePath(c) {
  return `/f/${c.get("family").id}/autonomy`;
}

/**
 * The SQLSTATE-to-flash-key map. The database speaks in codes because a phone also reads
 * them; the page speaks in sentences because a parent does.
 *
 * @param {any} error
 * @returns {string}
 */
function releaseFailure(error) {
  const code = String(error?.code ?? "");
  const message = String(error?.message ?? "");
  if (code.includes("PT503") || message.includes("FEATURE_DISABLED")) return FLASH_KEYS.releaseGated;
  if (message.includes("DEVICE_GRADUATED")) return FLASH_KEYS.releaseGraduated;
  if (message.includes("FAMILY_ALREADY_PAUSED")) return FLASH_KEYS.pauseExisting;
  if (message.includes("MEDIA_REQUEST_PENDING")) return FLASH_KEYS.mediaPending;
  if (message.includes("CONFLICT_STATE")) return FLASH_KEYS.releaseConflict;
  if (code.includes("PT403")) return FLASH_KEYS.releaseForbidden;
  if (code.includes("PT400")) return FLASH_KEYS.releaseInvalid;
  return FLASH_KEYS.releaseFailed;
}

/** @param {any} c */
export async function getReleasePage(c) {
  const client = c.get("client");
  const session = c.get("session");
  /** @type {any} */
  const family = c.get("family");

  const overview = await releaseOverview(client, family.id).catch(() => ({
    gate: { legal: false, storage: false, enabled: false },
    role: "",
    pause: null,
    devices: [],
  }));

  // The overview RPC returns the level; the page also shows when it changed and what is
  // waiting, both of which are ordinary RLS reads as the signed-in parent.
  const devices = await Promise.all(
    overview.devices.map(async (/** @type {any} */ device) => {
      const [requests, artifacts, history] = await Promise.all([
        deviceMediaRequests(client, device.id),
        deviceMediaArtifacts(client, device.id),
        trustLevelHistory(client, device.id),
      ]);
      return { ...device, requests, artifacts, history };
    }),
  );

  const errorParam = c.req.query("error") ?? "";
  const noticeParam = c.req.query("notice") ?? "";
  const counts = parsePauseCounts(c.req.query("paused"), c.req.query("total"));
  const noticeText =
    noticeParam === FLASH_KEYS.pauseFallbackStarted && counts
      ? formatFallbackPauseStarted(counts.paused, counts.total)
      : noticeParam
        ? noticeSentence(noticeParam)
        : "";
  const errorText =
    errorParam === FLASH_KEYS.pauseFallbackPartial && counts
      ? formatFallbackPausePartial(counts.paused, counts.total)
      : errorParam
        ? releaseErrorSentence(errorParam)
        : "";

  return html(
    c,
    familyLayout(c, {
      title: `Pause and autonomy · ${family.name}`,
      email: session.email,
      familyId: family.id,
      current: "",
      body: release03Page({
        family,
        email: session.email,
        csrf: ensureCsrf(c),
        role: overview.role,
        gate: overview.gate,
        pause: overview.pause,
        devices,
        fallbackEnabled: config.familyPauseFallback,
        notice: noticeText,
        error: errorText,
      }),
    }),
  );
}

/**
 * Resolves the post-redirect destination for Family Pause forms, allowing either the
 * autonomy page or the family overview when submitted from the overview pause bar.
 *
 * @param {any} c
 * @param {string} familyId
 * @returns {string}
 */
function familyPauseReturnTarget(c, familyId) {
  const fallback = `/f/${familyId}/autonomy`;
  const rawReturnTo = String(formValue(c, "return_to") ?? "").trim();
  if (!rawReturnTo) return fallback;
  const candidate = returnToTarget({
    returnTo: rawReturnTo,
    fallback,
    baseUrl: publicBaseUrl(c.req.raw),
  });
  const path = candidate.split(/[?#]/, 1)[0];
  if (path === `/f/${familyId}` || path === fallback) return candidate;
  return fallback;
}

/** A pause of the whole family, in one RPC and one transaction (or opt-in per-device fallback). */
/** @param {any} c */
export async function postFamilyPause(c) {
  const client = c.get("client");
  const session = c.get("session");
  const family = c.get("family");
  const back = familyPauseReturnTarget(c, family.id);

  const seconds = pauseSeconds(formValue(c, "minutes"));
  if (seconds === null) {
    return c.redirect(flashPath(back, { error: FLASH_KEYS.releaseInvalid }), 303);
  }

  try {
    await callRpc(client, "rpc_issue_family_pause_v1", {
      p_family: family.id,
      p_ttl_seconds: seconds,
      p_reason: String(formValue(c, "reason") ?? "").trim(),
    });
  } catch (error) {
    const failure = releaseFailure(error);
    if (failure !== FLASH_KEYS.releaseGated || !config.familyPauseFallback) {
      return c.redirect(flashPath(back, { error: failure }), 303);
    }

    // Opt-in non-atomic fallback: keep release03_gate() and public.release_signoffs
    // untouched in Postgres, and fan out per-device pause commands via rpc_issue_command_v1.
    try {
      const role = await familyRole(client, family.id, session?.user_id ?? "");
      if (!canControlRelease(role)) {
        return c.redirect(flashPath(back, { error: FLASH_KEYS.releaseForbidden }), 303);
      }
      const devices = (await listDevices(client, family.id)).filter(
        (/** @type {any} */ d) => String(d?.enrollment_state ?? "") !== "revoked",
      );
      if (devices.length === 0) {
        return c.redirect(flashPath(back, { error: FLASH_KEYS.pauseFallbackEmpty }), 303);
      }

      let succeeded = 0;
      for (const device of devices) {
        try {
          await callRpc(client, "rpc_issue_command_v1", {
            p_device: device.id,
            p_kind: "pause",
            p_payload: {},
            p_ttl_seconds: seconds,
          });
          succeeded += 1;
        } catch {
          // Track partial failures so the parent is told how many phones received the pause.
        }
      }

      if (succeeded === 0) {
        return c.redirect(flashPath(back, { error: FLASH_KEYS.releaseFailed }), 303);
      }
      if (succeeded < devices.length) {
        return c.redirect(
          flashPath(back, {
            error: FLASH_KEYS.pauseFallbackPartial,
            query: { paused: String(succeeded), total: String(devices.length) },
          }),
          303,
        );
      }
      return c.redirect(
        flashPath(back, {
          notice: FLASH_KEYS.pauseFallbackStarted,
          query: { paused: String(succeeded), total: String(devices.length) },
        }),
        303,
      );
    } catch {
      return c.redirect(flashPath(back, { error: FLASH_KEYS.releaseFailed }), 303);
    }
  }
  return c.redirect(flashPath(back, { notice: FLASH_KEYS.pauseStarted }), 303);
}

/** @param {any} c */
export async function postEndFamilyPause(c) {
  const client = c.get("client");
  const family = c.get("family");
  const back = releasePath(c);

  try {
    await callRpc(client, "rpc_end_family_pause_v1", { p_family: family.id });
  } catch (error) {
    return c.redirect(flashPath(back, { error: releaseFailure(error) }), 303);
  }
  return c.redirect(flashPath(back, { notice: FLASH_KEYS.pauseEnded }), 303);
}

/** @param {any} c */
export async function postMediaRequest(c) {
  const client = c.get("client");
  const family = c.get("family");
  const deviceId = c.req.param("deviceId");
  const back = releasePath(c);

  if (!(await deviceInFamily(client, family, deviceId))) {
    return c.redirect(flashPath(back, { error: FLASH_KEYS.releaseInvalid }), 303);
  }

  const kind = String(formValue(c, "kind") ?? "").trim();
  if (!mediaKind(kind)) {
    return c.redirect(flashPath(back, { error: FLASH_KEYS.releaseInvalid }), 303);
  }

  try {
    await callRpc(client, "rpc_request_media_v1", { p_device: deviceId, p_kind: kind });
  } catch (error) {
    return c.redirect(flashPath(back, { error: releaseFailure(error) }), 303);
  }
  return c.redirect(flashPath(back, { notice: FLASH_KEYS.mediaRequested }), 303);
}

/**
 * Mint a sixty-second signed URL after the audited read. Storage is the one dependency this
 * page cannot fake: when the bucket policy or the storage service is missing, the parent is
 * told plainly instead of being sent to a URL that 404s.
 */
/** @param {any} c */
export async function getMediaPlayback(c) {
  const client = c.get("client");
  const session = c.get("session");
  const family = c.get("family");
  const deviceId = c.req.param("deviceId");
  const artifactId = c.req.param("artifactId");

  // The route's own family check. The RPC would refuse another household's artifact anyway,
  // but a page that names a device has to resolve that device inside this family first, or a
  // parent in two households sees one family's phone under the other's navigation.
  if (!(await deviceInFamily(client, family, deviceId))) return c.notFound();

  let object;
  try {
    const { data, error } = await client.rpc("rpc_media_playback_v1", { p_artifact: artifactId });
    if (error) throw error;
    object = data;
  } catch {
    return c.redirect(flashPath(releasePath(c), { error: FLASH_KEYS.mediaUnavailable }), 303);
  }

  if (!object?.bucket || !object?.path) {
    return c.redirect(flashPath(releasePath(c), { error: FLASH_KEYS.mediaUnavailable }), 303);
  }

  const url = storageObjectUrl(config.supabaseUrl, object.bucket, object.path);
  let signed = "";
  try {
    const response = await fetch(url, {
      method: "POST",
      headers: {
        apikey: config.anonKey,
        Authorization: `Bearer ${session.access_token}`,
        "content-type": "application/json",
      },
      body: JSON.stringify({ expiresIn: object.signed_url_ttl_seconds ?? 60 }),
      signal: AbortSignal.timeout(8000),
    });
    const body = await response.json().catch(() => null);
    if (response.ok && body && typeof body.signedURL === "string") {
      signed = `${config.supabaseUrl}/storage/v1${body.signedURL}`;
    }
  } catch {
    signed = "";
  }

  if (!signed) {
    return c.redirect(flashPath(releasePath(c), { error: FLASH_KEYS.mediaUnavailable }), 303);
  }

  return c.redirect(signed, 303);
}

/** @param {any} c */
export async function postTrustLevel(c) {
  const client = c.get("client");
  const family = c.get("family");
  const deviceId = c.req.param("deviceId");
  const back = releasePath(c);

  if (!(await deviceInFamily(client, family, deviceId))) {
    return c.redirect(flashPath(back, { error: FLASH_KEYS.releaseInvalid }), 303);
  }

  const level = String(formValue(c, "level") ?? "").trim();
  try {
    await callRpc(client, "rpc_record_trust_level_v1", {
      p_device: deviceId,
      p_level: level,
      p_note: "",
    });
  } catch (error) {
    return c.redirect(flashPath(back, { error: releaseFailure(error) }), 303);
  }
  return c.redirect(flashPath(back, { notice: FLASH_KEYS.trustRecorded }), 303);
}

/**
 * The manifest a graduation hands over, as a download. It is generated per request and
 * never stored: a stale copy of "what the phone was asked to do" is worse than none, and
 * the RPC's own audit entry is the record that it was asked for.
 */
/** @param {any} c */
export async function getGraduationManifest(c) {
  const client = c.get("client");
  const family = c.get("family");
  const deviceId = c.req.param("deviceId");

  if (!(await deviceInFamily(client, family, deviceId))) return c.notFound();

  let data;
  try {
    const response = await client.rpc("rpc_graduation_manifest_v1", { p_device: deviceId });
    if (response.error) throw response.error;
    data = response.data;
  } catch {
    return c.redirect(flashPath(releasePath(c), { error: FLASH_KEYS.graduationUnavailable }), 303);
  }

  const nickname = String(data?.documents?.unenroll_report?.nickname ?? "phone");
  const filename = graduationFilename(nickname);
  const body = JSON.stringify(
    {
      manifest: data?.manifest ?? null,
      documents: data?.documents ?? null,
      manifest_sha256: data?.manifest_sha256 ?? null,
    },
    null,
    2,
  );

  c.header("content-type", "application/json; charset=utf-8");
  c.header("content-disposition", `attachment; filename="${filename}"`);
  c.header("cache-control", "no-store");
  return c.body(body);
}
