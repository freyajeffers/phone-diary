// @ts-check
// Approving the phone's own next build (KB-W12-02D).
//
// The page shows the repository's candidate release and writes a parent-pinned
// `device_owner.auto_update.release_gate` into the signed policy. A latched household goes
// through the same second-parent co-sign step as any other policy publication: the POST
// that carries no signature answers with the co-sign page, and the finished form comes back
// here with the signature and the exact body that was co-signed. Publishing is one signed
// revision, so the pin is exactly as strong as the rest of the policy.

import { config } from "../env.js";
import { canManageKeys, coSignRequired, readCarriedBody, readCosignature } from "../lib/custody.js";
import { publishRequest } from "../lib/policy-envelope.js";
import { policySignFailureMessage } from "../lib/policy-errors.js";
import { requestPolicySignature } from "../lib/policy-signing.js";
import { latestRevision, parentKeys } from "../lib/queries.js";
import { fetchRepositoryIndex } from "../lib/repository-index.js";
import {
  PIN_DEFAULT_DAYS,
  PIN_MAX_DAYS,
  SELF_UPDATE_PACKAGE,
  TRUSTED_SELF_SIGNER_SHA256,
  canCarryPin,
  gateForCandidate,
  indexCandidate,
  pinExpiry,
  pinProblemSentence,
  pinProblems,
  readReleaseGate,
  repositoryProblemSentence,
  updateEnabled,
  withReleaseGate,
} from "../lib/updates.js";
import { coSignPage, errorPage, formErrorSentence, updatesPage } from "../views.js";
import { deviceInFamily } from "./device.js";
import { formValue, stableStringify } from "./form-values.js";
import { familyLayout, html } from "./page-frame.js";
import { ensureCsrf } from "./session-cookie.js";

const REPO_REASON = {
  ok: false,
  reason: "unreachable",
};

/**
 * The current policy revision, its body and the parent-key listing, read once.
 * @param {any} client
 * @param {any} family
 * @param {any} device
 */
async function loadState(client, family, device) {
  const [revision, listing] = await Promise.all([
    latestRevision(client, device.id),
    parentKeys(client, family.id),
  ]);
  const revisionNumber = Number.isInteger(Number(revision?.revision)) ? Number(revision?.revision) : 0;
  return {
    revision,
    listing,
    policyBody: revision?.body && typeof revision.body === "object" ? revision.body : {},
    revisionNumber,
    needsCosign: coSignRequired(listing),
  };
}

/**
 * Read the repository's candidate once, turning every failure into a reason the page says.
 */
async function loadCandidate() {
  let index;
  try {
    index = await fetchRepositoryIndex({});
  } catch {
    return { repository: REPO_REASON, candidate: null };
  }
  if (!index.ok) return { repository: { ok: false, reason: index.reason }, candidate: null };
  return { repository: { ok: true }, candidate: indexCandidate(index.index, SELF_UPDATE_PACKAGE) };
}

/**
 * A revision number from a form, or null when the form did not carry one.
 * @param {unknown} value
 * @returns {number | null}
 */
function revisionNumber(value) {
  const text = String(value ?? "").trim();
  if (!/^[0-9]{1,9}$/.test(text)) return null;
  return Number(text);
}

/** @param {any} c */
export async function getDeviceUpdates(c) {
  const client = c.get("client");
  const session = c.get("session");
  const family = c.get("family");
  const device = await deviceInFamily(client, family, c.req.param("deviceId"));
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

  const state = await loadState(client, family, device);
  const loaded = await loadCandidate();
  const gate = readReleaseGate(state.policyBody);
  const ok = c.req.query("ok");
  const flash =
    ok === "published"
      ? `Update approved. The policy is now revision ${state.revision?.revision ?? state.revisionNumber}, and the phone adopts the pin on its next check-in.`
      : ok === "unchanged"
        ? "This build was already pinned with the same policy, so nothing was published."
        : "";

  return html(
    c,
    familyLayout(c, {
      title: `Updates · ${device.nickname}`,
      email: session.email,
      familyId: family.id,
      current: "updates",
      body: updatesPage({
        family,
        device,
        email: session.email,
        csrf: ensureCsrf(c),
        gate,
        candidate: loaded.candidate,
        repository: loaded.repository,
        policyBody: state.policyBody,
        latched: state.needsCosign,
        canApprove: canManageKeys(family),
        policyRevision: state.revisionNumber,
        flash,
        error: formErrorSentence(c.req.query("error")),
      }),
    }),
  );
}

/** @param {any} c */
export async function postDeviceUpdates(c) {
  const client = c.get("client");
  const session = c.get("session");
  const family = c.get("family");
  const device = await deviceInFamily(client, family, c.req.param("deviceId"));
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
  if (!canManageKeys(family)) {
    return html(
      c,
      familyLayout(c, {
        title: "Not allowed",
        email: session.email,
        familyId: family.id,
        body: errorPage({ message: "Only an owner or a parent can approve an update for this phone." }),
      }),
      403,
    );
  }

  const state = await loadState(client, family, device);
  const coSignature = state.needsCosign
    ? readCosignature((name) => String(formValue(c, name) ?? ""))
    : null;
  const path = `/f/${family.id}/devices/${device.id}/updates`;

  /**
   * Render the page with a refusal, keeping whatever the parent was looking at.
   * @param {{status?: number, error?: string, problems?: string[], gate?: any,
   *          candidate?: any, repository?: any, body?: any}} [opts]
   */
  const render = async (opts = {}) => {
    const loaded =
      opts.candidate !== undefined || opts.repository !== undefined
        ? { candidate: opts.candidate ?? null, repository: opts.repository ?? { ok: false, reason: "unreachable" } }
        : await loadCandidate();
    const body = opts.body ?? state.policyBody;
    return html(
      c,
      familyLayout(c, {
        title: `Updates · ${device.nickname}`,
        email: session.email,
        familyId: family.id,
        body: updatesPage({
          family,
          device,
          email: session.email,
          csrf: ensureCsrf(c),
          gate: opts.gate !== undefined ? opts.gate : readReleaseGate(body),
          candidate: loaded.candidate,
          repository: loaded.repository,
          policyBody: body,
          latched: state.needsCosign,
          canApprove: true,
          policyRevision: state.revisionNumber,
          error: opts.error ?? "",
          problems: opts.problems ?? [],
        }),
      }),
      opts.status ?? 400,
    );
  };

  const expectedRevision = revisionNumber(formValue(c, "expected_revision"));
  if (expectedRevision !== null && expectedRevision !== state.revisionNumber) {
    return render({
      status: 409,
      error: "Somebody else published a policy change while you were approving this build. Reload the page and approve again.",
    });
  }

  // Two shapes: the first POST builds the pin from the candidate, and the second arrives
  // from the co-sign page carrying the exact body that was co-signed. Rebuilding the body
  // on the second POST would stamp a new expiry and invalidate the signature.
  const carried = readCarriedBody(formValue(c, "pd_body"));
  let body;
  let gate;
  if (carried.ok) {
    body = carried.value;
    gate = readReleaseGate(body);
    if (!gate) {
      return render({
        error: "That approval could not be read, so nothing was published. Reload this page and try again.",
        body: state.policyBody,
      });
    }
  } else {
    const loaded = await loadCandidate();
    if (!loaded.repository.ok) {
      return render({
        error: repositoryProblemSentence(/** @type {{ok: false, reason: string}} */ (loaded.repository).reason),
        repository: loaded.repository,
        candidate: null,
      });
    }
    const candidate = loaded.candidate;
    if (!candidate) {
      return render({
        error: "The repository does not list a candidate release for Phone Diary right now.",
        repository: loaded.repository,
        candidate: null,
      });
    }
    if (
      candidate.signerDigests.length !== 1 ||
      candidate.signerDigests[0].toLowerCase() !== TRUSTED_SELF_SIGNER_SHA256
    ) {
      return render({
        error: "The repository's candidate is not signed by the key this build trusts, so it cannot be pinned.",
        repository: loaded.repository,
        candidate,
      });
    }
    if (!canCarryPin(state.policyBody)) {
      return render({
        error: "This phone's policy has no automatic-update object to store a pin in yet. Save the advanced policy page once, then come back.",
        repository: loaded.repository,
        candidate,
      });
    }
    if (!updateEnabled(state.policyBody)) {
      return render({
        error: "Automatic updates are switched off in this phone's policy, so a pin would never be used.",
        repository: loaded.repository,
        candidate,
      });
    }
    const rawDays = String(formValue(c, "days") ?? "").trim();
    const days = rawDays === "" ? PIN_DEFAULT_DAYS : Number(rawDays);
    if (!Number.isInteger(days) || days < 1 || days > PIN_MAX_DAYS) {
      return render({
        error: `Choose an approval length between 1 and ${PIN_MAX_DAYS} days.`,
        repository: loaded.repository,
        candidate,
      });
    }
    gate = gateForCandidate({
      versionCode: candidate.versionCode,
      sha256: candidate.sha256,
      signerSha256: TRUSTED_SELF_SIGNER_SHA256,
      expiresAt: pinExpiry(Date.now(), days),
      gitTag: `v${candidate.versionName}`,
    });
    const problems = pinProblems(gate, Date.now());
    if (problems.length > 0) {
      return render({
        problems,
        gate,
        repository: loaded.repository,
        candidate,
      });
    }
    try {
      body = withReleaseGate(state.policyBody, gate);
    } catch {
      return render({
        error: "This phone's policy has no automatic-update object to store a pin in yet.",
        repository: loaded.repository,
        candidate,
      });
    }
  }

  const problems = pinProblems(gate, Date.now());
  if (problems.length > 0) {
    return render({ problems, gate, body });
  }
  if (stableStringify(body) === stableStringify(state.policyBody)) {
    return c.redirect(`${path}?ok=unchanged`, 303);
  }

  // Split custody: the other parent's key has to sign this publish's exact body. The body
  // travels through the co-sign page in a hidden field because the parent has already
  // approved it; retyping a policy to co-sign it would be the defect.
  if (state.needsCosign && !coSignature) {
    const canonical = await client.rpc("rpc_policy_canonical_v1", {
      p_device: device.id,
      p_body: body,
    });
    if (canonical.error) {
      return render({
        error: "The server could not prepare that policy for co-signing. Reload the page and try again.",
        gate,
        body,
      });
    }
    const mine = (state.listing.keys ?? []).filter((/** @type {any} */ key) => key.mine === true && key.status === "active");
    return html(
      c,
      familyLayout(c, {
        title: "Co-sign · update approval",
        email: session.email,
        familyId: family.id,
        body: coSignPage({
          family,
          csrf: ensureCsrf(c),
          action: "publish_policy",
          title: "Co-sign this update approval",
          summary: "Pinning this update needs the other parent's key as well as yours.",
          challenge: String(canonical.data?.challenge_b64url ?? ""),
          sha256: String(canonical.data?.sha256 ?? ""),
          offline: String(canonical.data?.canonical ?? ""),
          keys: mine,
          returnPath: path,
          postPath: path,
          intent: {
            pd_body: JSON.stringify(body),
            expected_revision: String(state.revisionNumber),
          },
        }),
      }),
      200,
    );
  }

  const signResult = await requestPolicySignature({
    url: `${config.functionsUrl}/sign-policy`,
    headers: {
      apikey: config.anonKey,
      Authorization: `Bearer ${session.access_token}`,
    },
    request: {
      device_id: device.id,
      body,
      ...(coSignature ? { parent_cosignature: coSignature } : {}),
    },
  });
  if (!signResult.ok) {
    return render({
      error: policySignFailureMessage(signResult.reason),
      gate,
      body,
    });
  }

  let request;
  try {
    request = publishRequest({
      deviceId: device.id,
      expectedRevision: signResult.signed?.expected_revision ?? state.revisionNumber,
      body,
      signed: signResult.signed,
      cosignature: coSignature,
    });
  } catch {
    return render({
      error: "The policy could not be signed in a form this portal understands, so nothing was published. The signing service may need updating.",
      gate,
      body,
    });
  }

  const published = await client.rpc(request.rpc, request.args);
  if (published.error) {
    if (published.error.code === "PT412") {
      return render({
        status: 409,
        error: "Somebody else published while you were approving this build. Reload the page and approve again.",
        gate,
        body,
      });
    }
    const friendly =
      published.error.code === "PT422"
        ? `The server rejected this policy: ${published.error.details ?? published.error.message}`
        : published.error.message;
    return render({ error: friendly, gate, body });
  }

  return c.redirect(`${path}?ok=published`, 303);
}
