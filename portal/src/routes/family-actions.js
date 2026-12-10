// @ts-check
// Home address, invite, pairing and removing a phone.

import { config } from "../env.js";
import {
  CONTROL_COOKIE_TTL_SECONDS,
  DANGER_FALLBACK_WORDS,
  INVITE_CREATED_COOKIE,
  dangerConfirmationName,
  encodeInviteCreated,
  formErrorPath,
  inviteCreatedPath,
  typedConfirmationMatches,
} from "../lib/portal-controls.js";
import { clearHome, homeStatus, latestLocation, listDevices, setHome } from "../lib/queries.js";
import { overviewPage } from "../views.js";
import { deviceInFamily } from "./device.js";
import { formValue } from "./form-values.js";
import { familyLayout, html } from "./page-frame.js";
import { ensureCsrf } from "./session-cookie.js";
import { getCookie, setCookie } from "hono/cookie";

// Registered after the family route on purpose: the /f/:familyId middleware loads
// the family into context, and Hono runs handlers in registration order, so a route
// declared above it sees no family at all.
// The family page had the sentence "enter a pairing code" and no way to get one.
/**
 * The declared home, where each phone sits relative to it, and the newest location any
 * phone reported. Shared by the page and the "use the last place" action so both mean
 * the same fix.
 *
 * The status RPC is a location read and records itself (KB-S0-1A3). When that record
 * cannot be written the coordinates are not handed over — but the rest of the overview is
 * ordinary household data, so the page still renders with a sentence in place of the map
 * rather than a 503 for the whole household.
 */
export async function homePicture(client, familyId) {
  let status;
  try {
    status = await homeStatus(client, familyId);
  } catch {
    return {
      home: null,
      homeStatus: { devices: [] },
      newestFix: null,
      homeNotice: "Where everyone is cannot be shown right now: the read could not be recorded.",
    };
  }
  const reported = (status.devices ?? [])
    .filter((d) => d.observed_at)
    .sort((a, b) => new Date(b.observed_at) - new Date(a.observed_at));
  let newestFix = null;
  if (reported.length > 0) {
    const fix = await latestLocation(client, reported[0].device_id);
    if (fix?.available) {
      newestFix = {
        latitude: Number(fix.latitude),
        longitude: Number(fix.longitude),
        accuracy_m: fix.accuracy_m ? Number(fix.accuracy_m) : null,
        observed_at: fix.observed_at,
      };
    }
  }
  return { home: status.home ?? null, homeStatus: status, newestFix };
}

// "Is she home?" The point is the parent's to declare — the server never infers one —
// and the only place offered is a location the phone actually reported, with its age.
export async function postHome(c) {
  const client = c.get("client");
  const family = c.get("family");
  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    return c.redirect(formErrorPath(`/f/${family.id}`), 303);
  }

  let latitude = Number(formValue(c, "latitude"));
  let longitude = Number(formValue(c, "longitude"));
  let fromLocationAt = null;

  if (formValue(c, "source") === "last_seen") {
    const picture = await homePicture(client, family.id);
    if (!picture.newestFix) return c.redirect(`/f/${family.id}?notice=home-no-location`, 303);
    latitude = picture.newestFix.latitude;
    longitude = picture.newestFix.longitude;
    fromLocationAt = picture.newestFix.observed_at;
  }

  const { error } = await setHome(client, family.id, {
    latitude,
    longitude,
    radiusM: Number(formValue(c, "radius_m")) || 150,
    fromLocationAt,
  });
  return c.redirect(`/f/${family.id}?notice=${error ? "home-failed" : "home-set"}`, 303);
}

export async function postHomeClear(c) {
  const client = c.get("client");
  const family = c.get("family");
  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    return c.redirect(formErrorPath(`/f/${family.id}`), 303);
  }
  const { error } = await clearHome(client, family.id);
  return c.redirect(`/f/${family.id}?notice=${error ? "home-failed" : "home-cleared"}`, 303);
}

// The join half of the first screen needs someone able to send an invite; until now
// nothing in the product could, so "join a family" pointed at nothing.
//
// The link is not rendered in this response. A POST that renders a page is a page a
// reload will POST again — issuing a second invite and cancelling the first while the
// parent is still copying it — and the overview needs device usage it does not have here,
// so it rendered every phone as having no data. Issue, park the token in a one-time
// cookie, and redirect: the GET is the page.
export async function postInvite(c) {
  const client = c.get("client");
  /** @type {any} */
  const family = c.get("family");
  const back = `/f/${family.id}`;

  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    return c.redirect(formErrorPath(back), 303);
  }

  const { data, error } = await client.rpc("rpc_create_invite_v1", {
    p_family: family.id,
    p_role: "parent",
  });

  if (error || !data?.token) {
    return c.redirect(`${back}?notice=invite-failed`, 303);
  }

  const path = inviteCreatedPath(family.id);
  if (path) {
    setCookie(c, INVITE_CREATED_COOKIE, encodeInviteCreated({ token: data.token, expiresAt: data.expires_at }), {
      httpOnly: true,
      sameSite: "Lax",
      path,
      secure: config.secureCookies,
      maxAge: CONTROL_COOKIE_TTL_SECONDS,
    });
  }
  return c.redirect(back, 303);
}

// Removing a phone, as opposed to resetting it: see views.removeSection for why both
// exist. The typed name is checked here, not only in the form, because a disabled button
// is not a validation — and it is this phone's name rather than a fixed word, so a parent
// who scrolled to the wrong handset cannot confirm by typing a word that fits them all.
export async function postDeviceRemove(c) {
  const client = c.get("client");
  const session = c.get("session");
  const family = c.get("family");
  const deviceId = c.req.param("deviceId");

  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    return c.redirect(formErrorPath(`/f/${family.id}/devices/${deviceId}`), 303);
  }

  const device = await deviceInFamily(client, family, deviceId);
  if (!device) return c.redirect(`/f/${family.id}/devices/${deviceId}?error=missing`, 303);

  const expected = dangerConfirmationName(device.nickname, DANGER_FALLBACK_WORDS.remove);
  if (!typedConfirmationMatches(formValue(c, "confirm"), expected)) {
    return c.redirect(`/f/${family.id}/devices/${deviceId}?error=confirm-name`, 303);
  }

  const { error } = await client.rpc("rpc_revoke_device_v1", { p_device: deviceId });
  if (error) {
    const code = String(error.code ?? "");
    const message = code === "PT409" ? "already" : code === "PT404" ? "missing" : "failed";
    return c.redirect(`/f/${family.id}/devices/${deviceId}?error=${message}`, 303);
  }

  return c.redirect(`/f/${family.id}?notice=device-removed`, 303);
}

export async function postPairingCode(c) {
  const client = c.get("client");
  const session = c.get("session");
  const family = c.get("family");
  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    // This used to render the overview from the POST with an empty device list — a 400
    // page that dropped every phone the family has, and that a reload would re-post.
    return c.redirect(formErrorPath(`/f/${family.id}`), 303);
  }

  const { data, error } = await client.rpc("rpc_create_pairing_code_v1", { p_family: family.id });

  if (error) {
    const devices = await listDevices(client, family.id);
    return html(
      c,
      familyLayout(c, {
        title: family.name,
        email: session.email,
        familyId: family.id,
        current: "overview",
        body: overviewPage({
          devices, usage: {}, family, email: session.email, csrf: ensureCsrf(c),
          pairingError: "A code could not be issued just now. Try again.",
        }),
      }),
    );
  }

  // Redirect after issuing, and carry the code in a cookie the page reads once. It used to
  // be rendered in the POST response, so a browser reload repeated the POST — issuing a
  // *new* code and silently cancelling the one the parent had just read out to her child.
  // httpOnly, two minutes, cleared by the GET: a reload then says "shown once" instead.
  setCookie(c, "pd_pair_code", `${data.code}|${data.expires_at}`, {
    httpOnly: true,
    sameSite: "Lax",
    path: "/",
    secure: config.secureCookies,
    maxAge: 120,
  });
  return c.redirect(`/f/${family.id}?notice=code-issued`, 303);
}
