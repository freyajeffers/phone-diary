// @ts-check
// Zero-touch provisioning: the page that makes a square, and the two forms that spend or
// withdraw it.

import { config } from "../env.js";
import { validatePublicUrl } from "../lib/public-url.js";
import { formErrorPath } from "../lib/portal-controls.js";
import { listDevices } from "../lib/queries.js";
import {
  PROVISION_TTL_SECONDS,
  dpcConfigured,
  provisioningNickname,
  provisioningQrSvg,
  zeroTouchPayload,
} from "../lib/provision-qr.js";
import { deviceInFamily } from "./device.js";
import { formValue } from "./form-values.js";
import { familyLayout, html } from "./page-frame.js";
import { ensureCsrf } from "./session-cookie.js";
import { formErrorSentence, provisionPage } from "../views.js";

/** True when the deployment has the two values only the release pipeline knows. */
function zeroTouchConfigured() {
  // One rule, shared with the payload builder: a value this says yes to is one the square
  // can be drawn from, so the page can never offer a form whose token is undeliverable.
  return dpcConfigured({
    downloadUrl: config.dpcDownloadUrl,
    signerChecksum: config.dpcSignerChecksum,
  });
}

/**
 * The origin a QR should name: the public name when set, the request's own otherwise.
 *
 * @param {any} c
 */
function portalOrigin(c) {
  if (
    config.publicUrl &&
    validatePublicUrl(config.publicUrl, {
      allowedHosts: config.publicAllowedHosts,
      allowedSchemes: config.publiclyServed ? ["https"] : ["http", "https"],
    })
  ) return config.publicUrl;
  try {
    const origin = new URL(c.req.url).origin;
    return validatePublicUrl(origin, {
      allowedHosts: config.allowedHosts,
      allowedSchemes: ["http", "https"],
    })
      ? origin
      : "";
  } catch {
    return "";
  }
}

/**
 * The page with no square, or with one just made.
 *
 * @param {any} c
 * @param {any} [options]
 */
async function render(c, options = {}) {
  const client = c.get("client");
  const family = c.get("family");
  const session = c.get("session");
  const devices = (await listDevices(client, family.id)) ?? [];
  return html(
    c,
    familyLayout(c, {
      title: "Set up a fully managed phone",
      email: session.email,
      familyId: family.id,
      current: "overview",
      body: provisionPage({
        familyId: family.id,
        csrf: ensureCsrf(c),
        devices: devices.map((/** @type {any} */ device) => ({ id: device.id, nickname: device.nickname })),
        unconfigured: !zeroTouchConfigured(),
        ...options,
      }),
    }),
  );
}

/**
 * The notice a redirect carries back, looked up by key rather than echoed.
 */
const NOTICES = Object.freeze({
  withdrawn: "That square has been withdrawn. A phone that scans it now will not pair.",
});

/** @param {any} c */
export async function getProvisionQr(c) {
  const key = c.req.query("notice");
  // A stale token is answered the way every other form in this portal answers one: the page
  // comes back with the sentence on it, rather than a 400 that loses the square or the half
  // typed name. `?error=session` is the key `formErrorPath` writes.
  const errorKey = c.req.query("error");
  return render(c, {
    notice: key && Object.hasOwn(NOTICES, key) ? NOTICES[key] : "",
    error: errorKey ? formErrorSentence(errorKey) : "",
  });
}

/**
 * Issues a token and renders the square.
 *
 * Rendered rather than redirected, deliberately: the token is a credential, and a
 * credential in a URL lands in history, in a `Referer`, and in whatever the browser syncs.
 * The POST's response carries it to the screen and nowhere else, under the portal's
 * blanket `no-store`.
 *
 * A refusal — a blank name, a phone from another household, a database that is not
 * answering — keeps the form on screen with the reason. That is the page the parent is
 * looking at, and a redirect would make them find it again.
 */
/** @param {any} c */
export async function postProvisionQr(c) {
  const client = c.get("client");
  const family = c.get("family");

  // Before anything is issued. A token created for a square that cannot be drawn is a
  // redeemable credential sitting in `provisioning_tokens` until it expires, visible to
  // nobody — and the page below already says which two values an operator has to set.
  if (!zeroTouchConfigured()) {
    return render(c);
  }

  const nickname = provisioningNickname(formValue(c, "nickname"));
  if (!nickname) {
    return render(c, { error: "Give this phone a name of 1 to 60 characters.", nickname: formValue(c, "nickname") });
  }

  const replaces = formValue(c, "replaces");
  if (replaces) {
    // The RPC checks this too; doing it here means a wrong id is a sentence, not a 404 page.
    const device = await deviceInFamily(client, family, replaces);
    if (!device) {
      return render(c, { error: "That phone is not part of this family.", nickname });
    }
  }

  const { data, error } = await client.rpc("rpc_create_provisioning_token_v1", {
    p_family: family.id,
    p_nickname: nickname,
    p_ttl_seconds: PROVISION_TTL_SECONDS,
    p_replaces_device: replaces || null,
  });
  if (error) {
    return render(c, { error: "A square could not be made just now. Try again.", nickname });
  }

  const payload = zeroTouchPayload({
    portalUrl: portalOrigin(c),
    supabaseUrl: config.supabaseUrl,
    token: data?.token,
    nickname,
    downloadUrl: config.dpcDownloadUrl,
    signerChecksum: config.dpcSignerChecksum,
    leaveAllSystemAppsEnabled: config.dpcLeaveSystemApps,
  });
  const qr = provisioningQrSvg(payload);
  if (!qr) {
    // A square that cannot be drawn is not a square: the token has already been issued, so
    // say what to do rather than showing an empty frame.
    return render(c, {
      error: "That square could not be drawn. Check the portal's address and backend, then try again.",
      nickname,
    });
  }

  return render(c, {
    token: data.token,
    tokenId: data.id,
    expiresAt: data.expires_at,
    qr,
    nickname,
  });
}

/** @param {any} c */
export async function postProvisionQrRevoke(c) {
  const family = c.get("family");
  const client = c.get("client");

  const tokenId = formValue(c, "token_id");
  if (!/^[0-9a-f-]{36}$/i.test(tokenId)) {
    return render(c, { error: "That square is no longer on this page." });
  }

  const { error } = await client.rpc("rpc_revoke_provisioning_token_v1", { p_token_id: tokenId });
  if (error) {
    // 409 means it was already spent: the phone is paired, which is the outcome the parent
    // wanted, so this is not an error worth alarming them with.
    const code = String(error.code ?? "");
    return render(c, {
      error: code === "PT409" ? "That square was already used, so there is nothing to withdraw." : "That square could not be withdrawn. Try again.",
    });
  }
  return c.redirect(`/f/${encodeURIComponent(family.id)}/devices/provision-qr?notice=withdrawn`, 303);
}
