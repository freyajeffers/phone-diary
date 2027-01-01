// @ts-check
// Re-running the projection reconcile after a policy publish.
//
// A published policy is authoritative: it is what the phone obeys, and the device page
// renders from it. `app_capture_blocks` is only a projection of that policy, and the
// portal has to push the newest signed revision into it after every publish. If that
// push fails, the publish still happened — a page that flashes "capture failed" would
// tell the parent nothing changed and send them to retry a block that is already live.
// So the apply gets its own outcome: a green confirmation carrying the counts when it
// lands, and a warning that names the published policy and offers a retry when it does
// not. Neither path can be mistaken for a failed publish.

import { FLASH_KEYS, flashPath } from "./ux-helpers.js";

/**
 * The redirect target for a reconcile that could not run.
 *
 * @param {string} back the device page to return to
 * @returns {string}
 */
export function reconcileFailureRedirect(back) {
  // The notice is a warning, not an error: the capture setting itself is fine, the
  // projection is what is behind. The page renders a retry form beside the list.
  return flashPath(back, {
    notice: FLASH_KEYS.captureReconcileFailed,
    query: { "reconcile-failed": "1" },
  });
}

/**
 * The redirect target for a reconcile that ran, carrying the RPC's counts and revision.
 *
 * @param {string} back the device page to return to
 * @param {{policy_revision?: number, applied?: number, added?: number, removed?: number}} [data]
 * @returns {string}
 */
export function reconcileSuccessRedirect(back, data = {}) {
  const number = (value) => (Number.isSafeInteger(value) ? String(value) : "");
  return flashPath(back, {
    notice: FLASH_KEYS.captureReconciled,
    query: {
      reconciled: "1",
      revision: number(data.policy_revision),
      applied: number(data.applied),
      added: number(data.added),
      removed: number(data.removed),
    },
  });
}

/**
 * Call `rpc_apply_capture_blocks_v1` for one device.
 *
 * @param {any} client the portal's Supabase client
 * @param {string} deviceId
 * @returns {Promise<{ok: true, data: any} | {ok: false, reason: "rpc" | "no-policy"}>}
 */
export async function applyCaptureBlocks(client, deviceId) {
  const applied = await client.rpc("rpc_apply_capture_blocks_v1", { p_device: deviceId });
  if (applied?.error) {
    console.error("portal: capture block projection failed:", applied.error.message);
    return { ok: false, reason: "rpc" };
  }
  const data = applied.data ?? {};
  // The RPC answers this (rather than raising) when the device has no signed policy at
  // all. After a publish that cannot happen; if it does, the projection is not the
  // thing to blame and the page says the policy is still authoritative.
  if (data?.reason === "no-signed-policy") return { ok: false, reason: "no-policy" };
  return { ok: true, data };
}