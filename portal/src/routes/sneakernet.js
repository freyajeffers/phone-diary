// @ts-check
// The offline bundle: a parent carries a policy out to a phone with no signal, and carries
// the phone's unsent diary back.
//
// Neither direction trusts the file. A bundle is encrypted with a passphrase the parent
// types here and on the phone, so the carrier learns nothing, and the policy direction is
// verified by the phone against the same Ed25519 envelope the network path serves. What
// this file owns is the shaping: the exact bytes of the policy, and turning a decrypted
// events document into the batch the import RPC accepts.

import {
  importableEvents,
  openBundle,
  policyBundleBody,
  readBundle,
  sealBundle,
  KIND_EVENTS,
  MAX_BYTES,
} from "../lib/sneakernet.js";
import { FLASH_KEYS, flashPath } from "../lib/ux-helpers.js";
import { deviceInFamily } from "./device.js";
import { formValue } from "./form-values.js";

/** Refusal codes this route can produce, each with a sentence on the device page. */
export const BUNDLE_ERRORS = Object.freeze({
  passphrase: "bundle-passphrase",
  noPolicy: "bundle-no-policy",
  notABundle: "bundle-not-bundle",
  wrongDevice: "bundle-wrong-device",
  importFailed: "bundle-import-failed",
});

/**
 * Writes the phone's latest signed policy into a downloadable bundle.
 *
 * The passphrase is used once and never stored; the file is produced from the revision the
 * server already holds, so a bundle cannot differ from what the phone would fetch.
 */
export async function postSneakernetPolicy(c) {
  const client = c.get("client");
  const family = c.get("family");
  const deviceId = c.req.param("deviceId");
  const back = `/f/${family.id}/devices/${deviceId}/settings`;

  if (!(await deviceInFamily(client, family, deviceId))) return c.redirect(back, 303);

  const passphrase = String(formValue(c, "passphrase") ?? "");
  if (passphrase.length < 12) return c.redirect(flashPath(back, { error: BUNDLE_ERRORS.passphrase }), 303);

  const { data: policy, error } = await client.rpc("rpc_sneakernet_policy_v1", { p_device: deviceId });
  if (error) return c.redirect(flashPath(back, { error: BUNDLE_ERRORS.noPolicy }), 303);
  if (!policy || Number(policy.revision) === 0 || typeof policy.signature !== "string") {
    return c.redirect(flashPath(back, { error: BUNDLE_ERRORS.noPolicy }), 303);
  }

  const plaintext = policyBundleBody({
    policy,
    // The envelope's own shape travels with it: a v2 signature covers the tagged bytes in
    // signed_payload, not `canonical`, so a bundle without these two could not be verified
    // by the phone at all.
    envelopeVersion: policy.envelope_version ?? 1,
    signedPayload: policy.signed_payload ?? null,
    familyId: family.id,
    deviceId,
    createdAt: new Date().toISOString(),
  });
  const container = await sealBundle({ plaintext, passphrase });

  return c.body(new Uint8Array(container), 200, {
    "Content-Type": "application/octet-stream",
    "Content-Disposition": `attachment; filename="phone-diary-policy-${policy.revision}.pdsn"`,
    "Content-Length": String(container.length),
  });
}

/**
 * Reads a bundle carried off an offline phone and imports its events.
 *
 * A file is not a more trustworthy transport than the network: the device it names must be
 * this family's, and the RPC behind this route applies the same consent gate, capture
 * blocks, location coarsening and hourly budget the phone's own upload gets.
 */
export async function postSneakernetEvents(c) {
  const client = c.get("client");
  const family = c.get("family");
  const deviceId = c.req.param("deviceId");
  const back = `/f/${family.id}/devices/${deviceId}/settings`;

  const device = await deviceInFamily(client, family, deviceId);
  if (!device) return c.redirect(back, 303);

  const contentType = c.req.header("content-type") ?? "";
  if (!contentType.includes("multipart/form-data")) {
    return c.redirect(flashPath(back, { error: BUNDLE_ERRORS.notABundle }), 303);
  }
  // Parsed by `parseFormBody` in the request pipeline, from bytes that were counted
  // against a hard cap (lib/body.js). `c.req.parseBody()` here would buffer the upload
  // first and only then let this route look at `file.size`, which is not a cap at all.
  const form = c.get("multipartBody");
  if (!form) return c.redirect(flashPath(back, { error: BUNDLE_ERRORS.notABundle }), 303);

  const passphrase = formValue(c, "passphrase");
  if (passphrase.length < 12) return c.redirect(flashPath(back, { error: BUNDLE_ERRORS.passphrase }), 303);

  // A `FormData` is read by name, not by property: `form.bundle` is `undefined` on one, and
  // an `undefined` here used to read as "no file attached" rather than as a bug.
  const uploaded = form.get("bundle");
  if (!uploaded || typeof uploaded === "string" || typeof uploaded.arrayBuffer !== "function") {
    return c.redirect(flashPath(back, { error: BUNDLE_ERRORS.notABundle }), 303);
  }
  if (Number(uploaded.size) > MAX_BYTES) {
    return c.redirect(flashPath(back, { error: BUNDLE_ERRORS.notABundle }), 303);
  }

  const container = Buffer.from(await uploaded.arrayBuffer());
  let body;
  try {
    body = readBundle(await openBundle({ container, passphrase }));
  } catch {
    // A wrong passphrase and a damaged file are the same refusal to the person holding
    // it; the sentence offers the two things that fix it without naming which happened.
    return c.redirect(flashPath(back, { error: BUNDLE_ERRORS.notABundle }), 303);
  }
  if (body.kind !== KIND_EVENTS) return c.redirect(flashPath(back, { error: BUNDLE_ERRORS.notABundle }), 303);
  if (String(body.device_id ?? "") !== deviceId || String(body.family_id ?? "") !== family.id) {
    return c.redirect(flashPath(back, { error: BUNDLE_ERRORS.wrongDevice }), 303);
  }

  // The proof the import requires (KB-S0-1B1 / R12-PG-01).
  //
  // It binds the batch to this phone's registered key fingerprint and to the version of the
  // envelope the bundle was written in. A signature is carried through when the bundle has
  // one; the database records it and the Ed25519 check is not SQL's to make, which is why
  // the proof is required on every import rather than treated as optional evidence.
  const events = importableEvents(body.events);
  const proof = {
    device_key_fingerprint: device.key_fingerprint,
    event_count: events.length,
    envelope_version: Number(body.envelope_version ?? 1),
    signature: typeof body.signature === "string" ? body.signature : null,
  };

  const { error } = await client.rpc("rpc_import_sneakernet_events_v1", {
    p_device: deviceId,
    p_batch: events,
    p_proof: proof,
  });
  if (error) return c.redirect(flashPath(back, { error: BUNDLE_ERRORS.importFailed }), 303);

  return c.redirect(flashPath(back, { notice: FLASH_KEYS.bundleImported }), 303);
}
