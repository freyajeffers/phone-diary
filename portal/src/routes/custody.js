// @ts-check
/**
 * Custody: the parent key registry, and the step where a second parent's key authorises
 * something one parent must not do alone.
 *
 * Three routes and a POST, and the interesting decisions are all about *state*:
 *
 *   * a hardware registration spans two requests (the browser needs a challenge before it
 *     can create a credential), so the challenge is sealed into a five-minute
 *     `SameSite=Strict` cookie bound to the account. A challenge held in page memory would be
 *     a challenge a crafted POST could claim to be answering;
 *   * adding or retiring a key in a latched household needs the same five-minute passkey
 *     step-up that passkey enrolment does (`lib/step-up.js`), because the mailbox that signs
 *     a parent in must not be enough to change who can co-sign;
 *   * the destructive co-sign POST sends the material to `sign-policy` for verification and
 *     never decides anything itself: this route's job is to hand over exactly the bytes the
 *     page showed.
 */

import { config } from "../env.js";
import { cookieKey, authCookieName } from "../env.js";
import { publicBaseUrl } from "../auth.js";
import { accountCustody, parentKeys } from "../lib/queries.js";
import { openPayload, sealPayload } from "../lib/session-seal.js";
import { coSignRequired, custodyStanding, canManageKeys, keyProblemSentence, readCosignature, cosignReturnPath, operationSas, cosignConfirmPhrase, cosignConsequence } from "../lib/custody.js";
import { typedConfirmationMatches } from "../lib/portal-controls.js";
import { readBodyLimited, MAX_JSON_BYTES } from "../lib/body.js";
import { readWebauthnRegistration } from "../lib/webauthn-key.js";
import { requestPolicySignature } from "../lib/policy-signing.js";
import { formErrorPath } from "../lib/portal-controls.js";
import { STEP_UP_COOKIE, STEP_UP_TTL_SECONDS, openStepUp, passkeyEnrolmentDecision } from "../lib/step-up.js";
import { coSignPage, custodyPage } from "../views.js";
import { html } from "./page-frame.js";
import { familyLayout } from "./page-frame.js";
import { ensureCsrf } from "./session-cookie.js";
import { formValue } from "./form-values.js";
import { logger } from "../lib/logging.js";
import { getCookie, setCookie, deleteCookie } from "hono/cookie";

/** Where a browser's registration challenge lives between its two requests. */
export const CHALLENGE_COOKIE = authCookieName("pd_key_challenge");
const CHALLENGE_TTL_SECONDS = 300;
const CHALLENGE_AAD = `keychallenge|${CHALLENGE_COOKIE}`;

/**
 * A random challenge, base64url: 32 bytes of SHA-256's own entropy source.
 *
 * @returns {string}
 */
function freshChallenge() {
  const bytes = new Uint8Array(32);
  crypto.getRandomValues(bytes);
  let binary = "";
  for (let index = 0; index < bytes.length; index += 1) binary += String.fromCharCode(bytes[index]);
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

/**
 * @param {any} c
 * @param {string} familyId
 * @param {{error?: string, notice?: string}} flash
 */
async function renderCustody(c, familyId, flash = {}) {
  const client = c.get("client");
  const session = c.get("session");
  const family = c.get("family");
  const listing = await parentKeys(client, familyId);
  const ticket = openStepUp(getCookie(c, STEP_UP_COOKIE) ?? "", { userId: session.user_id });
  const rp = new URL(publicBaseUrl(c.req.raw));

  return html(
    c,
    familyLayout(c, {
      title: "Custody keys",
      email: session.email,
      familyId,
      body: custodyPage({
        family,
        csrf: ensureCsrf(c),
        listing: { ...listing, isOwner: String(family.role ?? "") === "owner" },
        standing: custodyStanding(listing),
        rpId: rp.hostname,
        canManage: canManageKeys(family),
        stepUpSecondsLeft: ticket
          ? Math.max(0, STEP_UP_TTL_SECONDS - (Math.floor(Date.now() / 1000) - ticket.at))
          : 0,
        error: flash.error ?? "",
        notice: flash.notice ?? "",
      }),
    }),
  );
}

export async function getCustodyKeys(c) {
  const notice = c.req.query("notice") === "key-added"
    ? "Key registered. It shows in the list above."
    : c.req.query("notice") === "key-retired"
      ? "Key retired. A retired key cannot co-sign anything."
      : "";
  const rawError = c.req.query("error");
  return renderCustody(c, c.req.param("familyId"), {
    // A clean visit has no `error` in the URL. Passing "" through keyProblemSentence
    // used to fall to its default sentence, so the page greeted every parent with a red
    // "That key was not registered. Nothing changed." on a successful load.
    error: rawError ? keyProblemSentence(rawError) : "",
    notice,
  });
}

/**
 * The gate every key change passes: a step-up in a latched household, nothing in an open
 * one.
 *
 * @param {any} c
 * @param {any} session
 */
async function keyChangeGate(c, session) {
  const custody = await accountCustody(c.get("client"));
  const ticket = openStepUp(getCookie(c, STEP_UP_COOKIE) ?? "", { userId: session.user_id });
  return passkeyEnrolmentDecision({ latched: custody.latched, stepUpAt: ticket?.at ?? null });
}

/**
 * Issue a registration challenge for the browser.
 *
 * The relying party is this deployment's own hostname, taken from the request rather than
 * from the page: a caller that could name its own `rp.id` could have a credential created
 * for a name this portal does not serve.
 */
export async function postCustodyKeyChallenge(c) {
  const session = c.get("session");
  if (!session) return c.json({ error: "unauthenticated" }, 401);
  if (!canManageKeys(c.get("family"))) return c.json({ error: "forbidden" }, 403);

  const gate = await keyChangeGate(c, session);
  if (!gate.allowed) return c.json({ error: gate.reason }, 403);

  const challenge = freshChallenge();
  setCookie(c, CHALLENGE_COOKIE, sealPayload(
    { userId: session.user_id, challenge, at: Math.floor(Date.now() / 1000) },
    cookieKey("keychallenge"),
    CHALLENGE_AAD,
  ), {
    httpOnly: true,
    sameSite: "Strict",
    path: "/",
    maxAge: CHALLENGE_TTL_SECONDS,
    secure: config.secureCookies,
  });

  return c.json({ challenge, rpId: new URL(publicBaseUrl(c.req.raw)).hostname });
}

/**
 * Register a key: the browser's attestation, or a pasted key card.
 *
 * @param {any} c
 */
export async function postCustodyKey(c) {
  const client = c.get("client");
  const session = c.get("session");
  const familyId = c.req.param("familyId");

  if (!canManageKeys(c.get("family"))) {
    return c.redirect(formErrorPath(`/f/${familyId}/custody/keys`, "not_allowed"), 303);
  }

  const gate = await keyChangeGate(c, session);
  if (!gate.allowed) {
    const path = formErrorPath(`/f/${familyId}/custody/keys`, "step_up_required");
    return c.redirect(path, 303);
  }

  // The two shapes are distinguished by their content type, not by a form field: a page
  // that could choose its own parser is a page that could pick the weaker one.
  const contentType = c.req.header("content-type") ?? "";
  if (contentType.includes("application/json")) {
    let body;
    try {
      body = JSON.parse((await readBodyLimited(c.req.raw, MAX_JSON_BYTES)).toString("utf8"));
    } catch (error) {
      if (error instanceof Error && error.name === "BodyTooLargeError") throw error;
      return c.json({ error: "credential_malformed" }, 400);
    }

    const sealed = openPayload(getCookie(c, CHALLENGE_COOKIE) ?? "", cookieKey("keychallenge"), CHALLENGE_AAD);
    deleteCookie(c, CHALLENGE_COOKIE, { path: "/", secure: config.secureCookies });
    if (!sealed || sealed.userId !== session.user_id
      || Math.floor(Date.now() / 1000) - Number(sealed.at ?? 0) > CHALLENGE_TTL_SECONDS) {
      return c.json({ error: "credential_challenge_mismatch" }, 409);
    }

    const rp = new URL(publicBaseUrl(c.req.raw));
    const read = await readWebauthnRegistration({
      credential: body?.credential,
      challenge: String(sealed.challenge ?? ""),
      rpId: rp.hostname,
      origin: rp.origin,
    });
    if (!read.ok) return c.json({ error: read.error }, 400);

    const registered = await client.rpc("rpc_register_parent_key_v1", {
      p_family: familyId,
      p_public_key_pem: read.publicKeyPem,
      p_scheme: "webauthn_es256",
      p_rp_id: read.rpId,
      p_credential_id_b64url: read.credentialIdB64url,
      p_label: String(body?.label ?? "").slice(0, 60) || null,
    });
    if (registered.error) {
      console.warn("portal: parent key registration failed:", registered.error.message);
      return c.json({ error: "key_rejected" }, 400);
    }
    return c.json({ ok: true, parent_key_id: registered.data?.parent_key_id ?? "" });
  }

  const pem = String(formValue(c, "public_key_pem") ?? "").trim();
  if (!pem) return c.redirect(formErrorPath(`/f/${familyId}/custody/keys`, "pem_required"), 303);
  if (!pem.startsWith("-----BEGIN PUBLIC KEY-----") || !pem.includes("-----END PUBLIC KEY-----")) {
    return c.redirect(formErrorPath(`/f/${familyId}/custody/keys`, "pem_invalid"), 303);
  }

  const registered = await client.rpc("rpc_register_parent_key_v1", {
    p_family: familyId,
    p_public_key_pem: pem,
    p_scheme: "ed25519",
    p_rp_id: null,
    p_credential_id_b64url: null,
    p_label: String(formValue(c, "label") ?? "").slice(0, 60) || null,
  });
  if (registered.error) {
    console.warn("portal: parent key registration failed:", registered.error.message);
    return c.redirect(formErrorPath(`/f/${familyId}/custody/keys`, "key_rejected"), 303);
  }
  return c.redirect(`/f/${familyId}/custody/keys?notice=key-added`, 303);
}

/**
 * Retire a key. One way: the RPC refuses the second-to-last of a latched household, and
 * nothing here re-implements that ceiling.
 *
 * @param {any} c
 */
export async function postCustodyKeyRetire(c) {
  const client = c.get("client");
  const familyId = c.req.param("familyId");
  const keyId = decodeURIComponent(c.req.param("keyId") ?? "");

  if (!canManageKeys(c.get("family"))) {
    return c.redirect(formErrorPath(`/f/${familyId}/custody/keys`, "not_allowed"), 303);
  }

  const result = await client.rpc("rpc_set_parent_key_status_v1", {
    p_family: familyId,
    p_parent_key_id: keyId,
    p_status: "retired",
  });
  if (result.error) {
    console.warn("portal: parent key retirement failed:", result.error.message);
    return c.redirect(formErrorPath(`/f/${familyId}/custody/keys`, "retire_failed"), 303);
  }
  return c.redirect(`/f/${familyId}/custody/keys?notice=key-retired`, 303);
}

/**
 * Map `rpc_prepare_destructive_action_v1` errors to a closed set of allowlisted keys.
 * Raw database/PostgREST `details` and `message` strings are never reflected into HTML.
 *
 * @param {any} error
 * @returns {string}
 */
export function cosignPrepareFailure(error) {
  const code = String(error?.code ?? "");
  const message = String(error?.message ?? "");
  if (code.includes("PT409") || message.includes("CONFLICT_STATE")) return "not_requested";
  if (code.includes("PT404") || message.includes("NOT_FOUND")) return "device_not_found";
  if (code.includes("PT403") || message.includes("FORBIDDEN")) return "forbidden";
  if (code.includes("PT400") || message.includes("VALIDATION_FAILED")) return "invalid_action";
  return "prepare_failed";
}

/**
 * Plain-language sentences for refused destructive-action co-sign preparation.
 *
 * @param {string} key
 * @param {string} [action]
 * @returns {string}
 */
export function cosignPrepareErrorSentence(key, action = "") {
  switch (key) {
    case "not_requested":
      return action === "delete_family"
        ? "Request the family deletion first, then return here to add the second signature."
        : "Request the action first, then return here to add the second signature.";
    case "device_not_found":
      return "That phone could not be found in this household. Return to the family overview and choose the phone again.";
    case "forbidden":
      return "Only an owner or a parent can co-sign this action.";
    case "invalid_action":
      return "This co-sign request is missing required details. Start again from the family overview.";
    default:
      return "This action could not be prepared for co-signing right now. Return to the family overview and try again.";
  }
}

/**
 * The co-sign step for a destructive action.
 *
 * GET prepares a challenge (`rpc_prepare_destructive_action_v1`) so the page shows exact
 * bytes; POST hands the posted assertion to `sign-policy`, which verifies the maths and
 * records it. Neither route decides whether the action may happen — the ledger's own
 * trigger consumes the record, and `sign-policy` refuses a signature it cannot verify.
 *
 * @param {any} c
 */
export async function getCoSignAction(c) {
  const client = c.get("client");
  const family = c.get("family");
  const session = c.get("session");
  const action = String(c.req.query("action") ?? "").trim();
  if (action !== "delete_family" && action !== "reset_device") {
    return c.redirect(`/f/${family.id}`, 303);
  }

  const deviceId = String(c.req.query("device") ?? "").trim();
  const prepared = await client.rpc("rpc_prepare_destructive_action_v1", {
    p_family: family.id,
    p_action: action,
    p_target_device: deviceId || null,
  });
  if (prepared.error) {
    const failureKey = cosignPrepareFailure(prepared.error);
    logger.log({
      level: "warn",
      event: "request_error",
      method: "GET",
      route: "/f/:familyId/custody/cosign",
      status: 409,
      principal: "session",
      error_class: `cosign_prepare_${failureKey}`,
    });
    return html(
      c,
      familyLayout(c, {
        title: "Cannot co-sign yet",
        email: session.email,
        familyId: family.id,
        body: coSignPage({
          family,
          csrf: ensureCsrf(c),
          action,
          title: "Cannot co-sign yet",
          summary: cosignPrepareErrorSentence(failureKey, action),
          challenge: "",
          sha256: "",
          offline: "",
          keys: [],
          returnPath: `/f/${family.id}`,
          intent: {},
          error: "There is nothing to co-sign yet. Request the action first, then come back to this page.",
          latched: false,
        }),
      }),
      409,
    );
  }

  const listing = await parentKeys(client, family.id);
  const mine = (listing.keys ?? []).filter((/** @type {any} */ key) => key.mine === true && key.status === "active");
  const standing = custodyStanding(listing);
  const data = prepared.data ?? {};
  const returnPath = cosignReturnPath(c.req.query("return"), `/f/${family.id}`);
  const canonical = String(data.canonical ?? "");
  const confirmPhrase = cosignConfirmPhrase(action, family, "");

  return html(
    c,
    familyLayout(c, {
      title: action === "delete_family" ? "Co-sign the deletion" : "Co-sign the reset",
      email: session.email,
      familyId: family.id,
      body: coSignPage({
        family,
        csrf: ensureCsrf(c),
        action,
        title: action === "delete_family" ? "Co-sign the deletion" : "Co-sign the reset",
        summary: action === "delete_family"
          ? "Deleting this household needs the other parent's key as well as the request."
          : "Resetting this phone needs the other parent's key as well as the request.",
        challengeId: String(data.challenge_id ?? ""),
        challenge: String(data.challenge_b64url ?? ""),
        sha256: String(data.sha256 ?? ""),
        offline: canonical,
        keys: mine,
        returnPath,
        sas: await operationSas(action, canonical),
        confirmPhrase,
        consequence: cosignConsequence(action),
        intent: {},
        latched: standing.latched,
      }),
    }),
  );
}

/**
 * Finish a destructive co-sign: verify through `sign-policy`, then back to the page it came
 * from.
 *
 * @param {any} c
 */
export async function postCoSignAction(c) {
  const family = c.get("family");
  const session = c.get("session");
  const action = String(formValue(c, "pd_action") ?? "").trim();
  const challengeId = String(formValue(c, "pd_challenge_id") ?? "").trim();
  const returnPath = cosignReturnPath(formValue(c, "pd_return"), `/f/${family.id}`);

  // A destructive co-sign also requires the typed name (W12-02G): a rushed fingerprint
  // prompt cannot be undone, while a typed household name is one deliberate step before it.
  const expected = cosignConfirmPhrase(action, family, "");
  if (expected !== "" && !typedConfirmationMatches(formValue(c, "cosign_confirm"), expected)) {
    return c.redirect(formErrorPath(returnPath, "confirm-cosign"), 303);
  }

  const cosignature = readCosignature((name) => String(formValue(c, name) ?? ""));
  if (!cosignature || !challengeId) {
    return c.redirect(formErrorPath(returnPath, "cosign-required"), 303);
  }

  const signed = await requestPolicySignature({
    url: `${config.functionsUrl}/sign-policy`,
    headers: { apikey: config.anonKey, Authorization: `Bearer ${session.access_token}` },
    request: {
      operation: "cosign_action",
      challenge_id: challengeId,
      parent_cosignature: cosignature,
    },
  });
  if (!signed.ok) {
    console.warn("portal: co-sign rejected:", signed.reason, action);
    return c.redirect(formErrorPath(returnPath, "cosign-rejected"), 303);
  }
  return c.redirect(`${returnPath}${returnPath.includes("?") ? "&" : "?"}notice=cosigned`, 303);
}
