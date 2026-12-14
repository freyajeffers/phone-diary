// @ts-check
/**
 * The custody rules the portal can read without a database, and the two shapes the
 * co-signing forms carry.
 *
 * Why these live here rather than in the route: the page, the POST that registers a key,
 * the co-sign step and the tests all have to agree about when a second signature is
 * required and what counts as one, and "agree" is only true if it is one function. Every
 * sentence below is about a decision, not about markup.
 */

import { sasForCanonical } from "../../../supabase/functions/sign-policy/operation-sas.mjs";

/** The floor the plan asks for, in one place: two keys from two different people. */
export const REQUIRED_PARENT_KEYS = 2;
export const REQUIRED_PARENT_HOLDERS = 2;

/**
 * What the custody page says about a household.
 *
 * `holders` rather than `active` decides the latch: two keys in one person's pocket are one
 * person, and 2-of-2 is about people. The page still names the key count separately,
 * because "you have two keys and they are both yours" is the sentence a parent needs.
 *
 * @param {{keys?: any[], latched?: boolean, split_custody_latched?: boolean}|null} listing
 * @returns {{active: number, holders: number, latched: boolean, ready: boolean,
 *            missingKeys: number, missingHolders: number, myKeys: any[]}}
 */
export function custodyStanding(listing) {
  const keys = Array.isArray(listing?.keys) ? listing.keys : [];
  const active = keys.filter((key) => key && key.status === "active");
  const holders = new Set(active.map((key) => String(key.user_id ?? ""))).size;
  return {
    active: active.length,
    holders,
    latched: listing?.split_custody_latched === true,
    // "Ready" is the household's own ability to satisfy its gate, which is a different
    // question from "is the latch set": a household can be latched and have lost a key.
    ready: holders >= REQUIRED_PARENT_HOLDERS,
    missingKeys: Math.max(0, REQUIRED_PARENT_KEYS - active.length),
    missingHolders: Math.max(0, REQUIRED_PARENT_HOLDERS - holders),
    myKeys: active.filter((key) => key.mine === true),
  };
}

/**
 * Whether this household's policy, unenroll, reset and delete have to be co-signed.
 *
 * One function, called by every page that needs to know, so a rule cannot be true on the
 * policy page and false on the deletion page.
 *
 * The field is `split_custody_latched`, which is what `rpc_list_parent_keys_v1` answers:
 * it is `pd_custody_enforced()` — the one-way latch column *or* two parents holding active
 * keys — rather than the column alone, because a household whose second parent has just
 * registered its key is already unable to act alone. Reading a `latched` field that does
 * not exist would make every gate below silently false, which is the failure mode this
 * whole card exists to prevent.
 *
 * @param {{split_custody_latched?: boolean, latched?: boolean}|null|undefined} custody
 */
export function coSignRequired(custody) {
  if (!custody) return false;
  if (typeof custody.split_custody_latched === "boolean") return custody.split_custody_latched;
  return custody.latched === true;
}

/**
 * Whether this member may change the household's keys.
 *
 * The registry itself is readable by every member — the plan asks for that, and "which keys
 * protect this household" is not a secret from the adults in it — but a key may only be
 * added or retired by an owner or a parent. The database refuses the rest anyway; saying so
 * on the page means a viewer is not handed a form that can only produce an error.
 *
 * @param {{role?: string}|null|undefined} family
 */
export function canManageKeys(family) {
  const role = String(family?.role ?? "");
  return role === "owner" || role === "parent";
}

/**
 * A sentence for the page when a key cannot be registered, keyed rather than written.
 *
 * @param {string} error
 * @returns {string}
 */
export function keyProblemSentence(error) {
  switch (String(error ?? "")) {
    case "pem_required":
      return "Paste the public key from the key card. It starts with -----BEGIN PUBLIC KEY-----.";
    case "pem_invalid":
      return "That is not a public key. A key card's key is one block of text beginning with -----BEGIN PUBLIC KEY-----.";
    case "credential_required":
    case "credential_malformed":
      return "That browser did not finish creating the key. Try again, or use an offline key card instead.";
    case "credential_challenge_mismatch":
      return "That key was created for a different ceremony, so nothing was registered. Reload the page and try again.";
    case "credential_origin":
    case "credential_rp_id":
      return "That key was created for a different site, so it cannot stand for this household.";
    case "credential_user_verification":
      return "That authenticator did not verify you (a fingerprint, a face or a PIN). A key without that is not a second signature.";
    case "credential_unsupported_algorithm":
      return "That authenticator made a key this household cannot use. An offline key card will work.";
    case "credential_id_mismatch":
      return "The key and its credential id disagreed, so nothing was registered.";
    case "step_up_required":
      return "Confirm it is you with a passkey first: this household is in split custody.";
    case "not_allowed":
      return "Only an owner or a parent can add or retire a custody key.";
    default:
      return "That key was not registered. Nothing changed.";
  }
}

/**
 * The co-signature a posted form carries, in the shape `sign-policy` verifies.
 *
 * Both paths end here: the browser's WebAuthn assertion (four fields filled by the page's
 * script) and the offline key card (one signature the parent pasted). A form with none of
 * them answers null — which is "no second signature", and every caller treats that as a
 * refusal when the household is latched.
 *
 * @param {(name: string) => string} value reads a form field
 * @returns {{parent_key_id: string, scheme: string, signature_b64: string,
 *            authenticator_data_b64url?: string, client_data_json_b64url?: string} | null}
 */
export function readCosignature(value) {
  const keyId = String(value("cosign_key_id") ?? "").trim();
  const scheme = String(value("cosign_scheme") ?? "").trim();
  const signature = String(value("cosign_signature") ?? "").trim();
  if (!keyId || !scheme || !signature) return null;

  if (scheme === "webauthn_es256") {
    const authenticatorData = String(value("cosign_authenticator_data") ?? "").trim();
    const clientData = String(value("cosign_client_data") ?? "").trim();
    if (!authenticatorData || !clientData) return null;
    return {
      parent_key_id: keyId,
      scheme,
      signature_b64: signature,
      authenticator_data_b64url: authenticatorData,
      client_data_json_b64url: clientData,
    };
  }
  return { parent_key_id: keyId, scheme, signature_b64: signature };
}

/**
 * Where a co-sign step should send the parent back to when it cannot proceed.
 *
 * The co-sign page carries the page it belongs to, validated as a same-site path: an open
 * redirect on the one page that asks for a hardware key is exactly the link an attacker
 * wants to hand a parent.
 *
 * @param {unknown} candidate
 * @param {string} fallback
 */
export function cosignReturnPath(candidate, fallback) {
  const value = String(candidate ?? "").trim();
  if (!value.startsWith("/") || value.startsWith("//")) return fallback;
  if (value.includes("\\") || value.includes("\n") || value.includes("\r")) return fallback;
  return value;
}

/**
 * The JSON a co-sign step carries forward between its GET and its POST.
 *
 * The body being published is the parent's work: it is echoed back into a hidden field and
 * published only after the second signature. Parsing it back has to be strict, because it
 * is a document the server will sign and validate — a malformed echo is a stale tab, not a
 * policy.
 *
 * @param {unknown} raw
 * @returns {{ok: true, value: any} | {ok: false}}
 */
export function readCarriedBody(raw) {
  const text = String(raw ?? "").trim();
  if (text === "" || text.length > 200_000) return { ok: false };
  try {
    const parsed = JSON.parse(text);
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) return { ok: false };
    return { ok: true, value: parsed };
  } catch {
    return { ok: false };
  }
}

/**
 * The label a key gets in a list, without asking the parent to invent one.
 *
 * @param {{scheme?: string, label?: string|null, holder?: string|null}} key
 */
export function keyDescription(key) {
  const label = String(key?.label ?? "").trim();
  if (label) return label;
  const holder = String(key?.holder ?? "").trim();
  const kind = key?.scheme === "webauthn_es256" ? "Hardware key" : "Offline key card";
  return holder ? `${kind} · ${holder}` : kind;
}

/**
 * The six Operation SAS words for a co-sign step (`W12-02G`, `R9-PT-06`).
 *
 * Derived, never stored: the same canonical and operation produce the same six words on
 * the co-signing parent's page, on the child's phone and in the offline verifier, because
 * every surface runs the one implementation in
 * `supabase/functions/sign-policy/operation-sas.mjs` (or its WebCrypto copy held to
 * `tools/signing/operation-sas-vectors.json`). The derivation is a 200,000-iteration
 * PBKDF2, so this is deliberately async: a page render pays ~40ms once to make the code
 * expensive to grind rather than a hash anyone can enumerate.
 *
 * Empty on any refusal: a page with no SAS still asks for the signature and still shows
 * the exact bytes, so a derivation problem is a missing confirmation aid, not a reason to
 * refuse a parent her own form — and never an invitation to print a made-up code.
 *
 * @param {string} operation
 * @param {string} canonical
 * @returns {Promise<string[]>} six `NN · word` labels, or []
 */
export async function operationSas(operation, canonical) {
  try {
    const derived = await sasForCanonical({ operation, canonical });
    return derived.ok ? derived.words.map((word) => word.label) : [];
  } catch {
    return [];
  }
}

/**
 * The phrase a parent types before a destructive co-sign unlocks the hardware-key button
 * (`W12-02G`): the household's own name for `delete_family`, and the phone's own nickname
 * for `UNENROLL_DEVICE_OWNER`. Deliberately not the action's name — a rushed "Delete"
 * is exactly the confirmation that proves nothing; typing the thing being acted on is.
 *
 * @param {string} action
 * @param {{name?: string}|null|undefined} family
 * @param {string} deviceNickname
 * @returns {string}
 */
export function cosignConfirmPhrase(action, family, deviceNickname) {
  const verb = String(action ?? "").toLowerCase();
  if (verb === "delete_family") return String(family?.name ?? "").trim();
  if (verb === "unenroll_device_owner") return String(deviceNickname ?? "").trim();
  return "";
}

/**
 * The one-sentence consequence shown beside the typed confirmation, so the sentence the
 * parent is agreeing to is on the page before the fingerprint prompt appears.
 *
 * @param {string} action
 * @returns {string}
 */
export function cosignConsequence(action) {
  switch (String(action ?? "").toLowerCase()) {
    case "delete_family":
      return "Both signatures schedule the whole household for deletion in 72 hours; until then the owner can still cancel it.";
    case "unenroll_device_owner":
      return "Both signatures take Device Owner off this phone, so its management controls stop.";
    case "publish_policy":
      return "Both signatures publish this policy revision to the phone.";
    case "reset_device":
      return "Both signatures reset this phone the next time it checks in.";
    default:
      return "";
  }
}
