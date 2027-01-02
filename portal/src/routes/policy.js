// @ts-check
// The policy editor: simple, advanced, and the POST that saves either.

import { config } from "../env.js";
import { capturePolicyEdit } from "../lib/capture-policy.js";
import {
  BEDTIME_WINDOW,
  UPDATE_MODE_WINDOWED,
  UPDATE_WINDOW,
  clockMinutes,
  editorRequiredCategories,
  managedDevicePolicyFromEditorFields,
  readAppBudget,
  readDailyWindow,
  withApprovedPackage,
} from "../lib/policy-editor.js";
import {
  policyProblemsSentence,
  policySignFailureMessage,
  readCaptureIntervals,
  readLocationInterval,
} from "../lib/policy-errors.js";
import { resolvePolicyMerge, threeWayPolicyMerge } from "../lib/policy-merge.js";
import { blockingFindings, lintPolicyChange } from "../lib/policy-linter.js";
import { applyTrustPreset } from "../lib/trust-presets.js";
import { envelopeVersionOf, publishRequest } from "../lib/policy-envelope.js";
import { digestMatches, requestPolicySignature } from "../lib/policy-signing.js";
import { coSignRequired, cosignConsequence, operationSas, readCarriedBody, readCosignature } from "../lib/custody.js";
import { formErrorPath } from "../lib/portal-controls.js";
import { FLASH_KEYS, flashPath } from "../lib/ux-helpers.js";
import {
  applyCaptureBlocks,
  reconcileFailureRedirect,
  reconcileSuccessRedirect,
} from "../lib/capture-reconcile.js";
import {
  deviceApps,
  getDevice,
  getPolicy,
  latestAcknowledgement,
  latestRevision,
  parentKeys,
  revisionBody,
  usagePackages,
} from "../lib/queries.js";
import {
  advancedPolicyPage,
  coSignPage,
  errorPage,
  formErrorSentence,
  policyMergePage,
  policyPage,
} from "../views.js";
import { deviceInFamily } from "./device.js";
import { formValue, stableStringify } from "./form-values.js";
import { familyLayout, html } from "./page-frame.js";
import { ensureCsrf } from "./session-cookie.js";

// ---------------------------------------------------------------------------
// Policy
// ---------------------------------------------------------------------------
export async function getPolicyPage(c) {
  const client = c.get("client");
  const session = c.get("session");
  const family = c.get("family");
  const csrf = ensureCsrf(c);
  const device = await getDevice(client, c.req.param("deviceId"));

  if (!device || device.family_id !== family.id) {
    return html(c, familyLayout(c, { title: "Not found", email: session.email, body: errorPage({}) }), 404);
  }

  const [policy, revision, installedApps, ack, usedPackages] = await Promise.all([
    getPolicy(client, device.id),
    latestRevision(client, device.id),
    deviceApps(client, device.id),
    latestAcknowledgement(client, device.id),
    usagePackages(client, device.id),
  ]);

  // The redirect carries ?ok=published. Keep a short confirmation that names the revision,
  // while the page's policy line explains whether the phone has confirmed it. The unchanged
  // case needs its own sentence because no revision line changes in that case.
  const ok = c.req.query("ok");
  const flash = ok === "published"
    ? `Saved as revision ${revision?.revision ?? policy?.current_revision ?? "unknown"}. The phone picks this up on its next check-in.`
    : ok === "unchanged"
      ? "Nothing changed, so no new revision was published."
      : "";

  return html(
    c,
    familyLayout(c, {
      title: `Policy · ${device.nickname}`,
      email: session.email,
      familyId: family.id,
      body: policyPage({
        usageOnlyApps: usedPackages,
        device, policy, revision, family, email: session.email, csrf, installedApps, ack, flash,
        error: formErrorSentence(c.req.query("error")),
        q: c.req.query("q") ?? "",
      }),
    }),
  );
}

// A trust level is a preview, never a publish. The rung pre-fills the advanced editor and
// lists what it would change; the parent reads it and presses the ordinary Publish button,
// so the signature, the revision lock and the safety linter all still run.
export async function postPolicyPreset(c) {
  const client = c.get("client");
  const session = c.get("session");
  const family = c.get("family");
  const deviceId = c.req.param("deviceId");
  const back = `/f/${family.id}/devices/${deviceId}/policy/advanced`;

  const device = await getDevice(client, deviceId);
  if (!device || device.family_id !== family.id) {
    return html(c, familyLayout(c, { title: "Not found", email: session.email, body: errorPage({}) }), 404);
  }
  // The token is checked once, by the global csrfGuard in routes/middleware.js; a second
  // comparison here is the copy that drifts from it.

  const [policy, revision, ack] = await Promise.all([
    getPolicy(client, deviceId),
    latestRevision(client, deviceId),
    latestAcknowledgement(client, deviceId),
  ]);
  const preview = applyTrustPreset(revision?.body ?? {}, String(formValue(c, "level") ?? ""));
  if (!preview) {
    return c.redirect(`${back}?error=${encodeURIComponent("That is not a trust level this portal knows.")}`, 303);
  }

  return html(
    c,
    familyLayout(c, {
      title: "Policy",
      email: session.email,
      familyId: family.id,
      body: advancedPolicyPage({
        device,
        policy,
        revision,
        family,
        email: session.email,
        csrf: ensureCsrf(c),
        ack,
        draftBody: preview.body,
        preset: preview,
      }),
    }),
    200,
  );
}

export async function getPolicyAdvanced(c) {
  // The page a parent uses to set a limit now holds only limits. Everything that tunes
  // collection — intervals, categories, location sources, raw JSON — lives here, so a
  // time limit and `usage_reseed_seconds` are not one scroll apart.
  const client = c.get("client");
  const session = c.get("session");
  const family = c.get("family");
  const device = await getDevice(client, c.req.param("deviceId"));

  if (!device || device.family_id !== family.id) {
    return html(c, familyLayout(c, { title: "Not found", email: session.email, body: errorPage({}) }), 404);
  }

  const [policy, revision, ack] = await Promise.all([
    getPolicy(client, device.id),
    latestRevision(client, device.id),
    latestAcknowledgement(client, device.id),
  ]);

  return html(
    c,
    familyLayout(c, {
      title: `Advanced · ${device.nickname}`,
      email: session.email,
      familyId: family.id,
      body: advancedPolicyPage({
        device, policy, revision, family, email: session.email, csrf: ensureCsrf(c), ack,
        error: c.req.query("error") === "invalid" ? "The server rejected that managed-device policy. Check the package names, DNS hostname, account addresses, and required fields." : formErrorSentence(c.req.query("error")),
        flash: c.req.query("ok") === "published"
          ? "Saved. The phone picks this up on its next check-in."
          : c.req.query("ok") === "unchanged"
            ? "Nothing changed, so no new revision was published."
            : "",
      }),
    }),
  );
}

export async function postPolicy(c) {
  const client = c.get("client");
  const session = c.get("session");
  const family = c.get("family");
  const deviceId = c.req.param("deviceId");

  if (!(await deviceInFamily(client, family, deviceId))) {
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

  /**
   * Two ways in: the structured editor (the normal path) and the raw JSON box
   * (for anything the editor does not model). The raw box wins when filled,
   * because a parent who pasted a document meant it.
   */
  const form = c.get("formBody");
  const rawBody = String(formValue(c, "raw_body") ?? "").trim();

  // Which half of the policy this form edits, read before anything is validated or the
  // token is checked: every refusal has to go back to the page the parent was using. A
  // limits-only form re-rendered as the advanced editor (or the reverse) is a page she
  // never opened, and a CSRF bounce to /policy drops an advanced edit on the floor.
  // The raw box only exists on the advanced page, so a raw publish is an advanced edit.
  const section = String(formValue(c, "section") ?? "").trim();
  const rawMode = String(formValue(c, "mode") ?? "").trim() === "raw";
  const advanced = section === "advanced" || rawMode;
  const pagePath = advanced
    ? `/f/${family.id}/devices/${deviceId}/policy/advanced`
    : `/f/${family.id}/devices/${deviceId}/policy`;
  if (rawBody.length > 0 && !rawMode) {
    return c.redirect(`${pagePath}?error=raw-mode-required`, 303);
  }

  const render = async (opts) => {
    const [device, policy, revision, installedApps, usedPackages, ack] = await Promise.all([
      getDevice(client, deviceId),
      getPolicy(client, deviceId),
      latestRevision(client, deviceId),
      deviceApps(client, deviceId),
      usagePackages(client, c.req.param("deviceId")),
      latestAcknowledgement(client, deviceId),
    ]);
    const shared = { device, policy, revision, family, email: session.email, csrf: ensureCsrf(c), ack, ...opts };
    const body = advanced
      ? advancedPolicyPage(shared)
      : policyPage({ ...shared, installedApps, usageOnlyApps: usedPackages });
    return html(
      c,
      familyLayout(c, { title: "Policy", email: session.email, familyId: family.id, body }),
      opts.status ?? 400,
    );
  };

  /**
   * Sign-then-publish, with the two answers a caller has to tell apart: published, or
   * "somebody else got there first" (PT412), which is not a failure but a merge.
   *
   * @param {{client: any, deviceId: string, body: any, expected: number, signed: any}} attempt
   * @returns {Promise<{ok?: true, stale?: boolean, current?: number, error?: any}>}
   */
  const publishSigned = async ({ client: db, deviceId: target, body, expected, signed }) => {
    // The signature names the revision it was made for, so that is the revision to publish.
    // Wave S0-2B left only that shape: a v1 answer means the signing function is older than
    // this portal, and writing it would store a revision no phone applies. Say so on the page
    // rather than throwing a 500 over a parent's publish.
    let request;
    try {
      request = publishRequest({ deviceId: target, expectedRevision: expected, body, signed, cosignature });
    } catch (error) {
      console.error("portal: publish could not be built:", String(error));
      return {
        error: {
          code: "PT500",
          message: "The policy could not be signed in a form this portal understands, so nothing was published. The signing service may need updating.",
        },
      };
    }
    const { data, error } = await db.rpc(request.rpc, request.args);

    if (!error) {
      // The revision number and body digest are the publish result the follow-up reconcile
      // is named after: the projection must point at the revision the phone was just held
      // to, not at whatever the form was drawn from.
      return { ok: true, revision: data?.revision ?? null, sha256: data?.sha256 ?? null };
    }

    if (error.code === "PT412") {
      // The RPC names the revision that landed in its detail; a server that does not is
      // asked for the current one rather than guessed at.
      const named = revisionNumber(error.details);
      const current = named ?? ((await getPolicy(db, target))?.current_revision ?? expected + 1);
      return { stale: true, current };
    }
    return { error };
  };

  /**
   * The three documents behind a 409, merged the same way the page shows them.
   *
   * The caller needs the merged body as well as the conflict list: when the two edits do
   * not collide, the publish has to carry theirs plus the edit, not the stale body this
   * request started from, or a co-parent's non-conflicting change would be dropped.
   *
   * @param {{mine: any, baseRevision: number, theirsRevision: number}} state
   */
  const mergeState = async ({ mine, baseRevision, theirsRevision }) => {
    const [device, baseBody, theirBody] = await Promise.all([
      getDevice(client, deviceId),
      baseRevision > 0 ? revisionBody(client, deviceId, baseRevision) : Promise.resolve({}),
      revisionBody(client, deviceId, theirsRevision),
    ]);
    const merged = threeWayPolicyMerge(baseBody ?? {}, theirBody ?? {}, mine);
    return { device, merged: merged.merged, conflicts: merged.conflicts };
  };

  /**
   * The 409 page: base, theirs, mine, and only the fields both of them changed.
   *
   * Returns null when nothing actually collided — the two edits agree, or one is a subset
   * of the other — because a conflict page with no rows is a dead end. The caller then
   * retries the publish on the revision that landed instead.
   *
   * A capture click re-submits this form to /capture with the action and package it came
   * from, so the parent can resolve the collision and still land back on the phone's page
   * with the block applied and projected.
   *
   * @param {{mine: any, baseRevision: number, theirsRevision: number, error?: string, formAction?: string, hidden?: Record<string, string>}} state
   */
  const renderMerge = async ({ mine, baseRevision, theirsRevision, error = "", formAction, hidden }) => {
    const { device, conflicts } = await mergeState({ mine, baseRevision, theirsRevision });
    if (conflicts.length === 0) return null;

    return html(
      c,
      familyLayout(c, {
        title: `Merge · ${device?.nickname ?? "policy"}`,
        email: session.email,
        familyId: family.id,
        body: policyMergePage({
          device,
          family,
          csrf: ensureCsrf(c),
          conflicts,
          baseRevision,
          theirsRevision,
          mineJson: JSON.stringify(mine),
          section,
          error,
          action: formAction,
          hidden,
        }),
      }),
      409,
    );
  };

  /**
   * A revision number from a form, or null when the form did not carry one.
   *
   * @param {unknown} value
   * @returns {number | null}
   */
  const revisionNumber = (value) => {
    const text = String(value ?? "").trim();
    if (!/^[0-9]{1,9}$/.test(text)) return null;
    return Number(text);
  };

  // The revision this form was drawn from. The portal used to re-read the current
  // revision here, which meant `rpc_publish_policy_v1`'s optimistic lock could never fire
  // from the portal at all: a co-parent's publish was silently overwritten. A form that
  // does not carry the field (an old bookmark, a harness) keeps the old behaviour.
  const expectedRevision = revisionNumber(formValue(c, "expected_revision"));
  const captureAction = ["block", "unblock"].includes(String(formValue(c, "action") ?? ""))
    ? /** @type {"block"|"unblock"} */ (String(formValue(c, "action")))
    : null;
  const captureBack = `/f/${family.id}/devices/${deviceId}`;

  /**
   * Answer a capture edit. A form gets the phone's page with its usual flash; a caller
   * that asked for JSON gets the publish result — the new revision number and body digest
   * — so its own reconcile step names the revision that was actually stored rather than
   * re-reading whatever won the race.
   */
  const captureResponse = (revision, sha256, applied, unchanged) => {
    const wantsJson = String(c.req.header("accept") ?? "").includes("application/json")
      || String(formValue(c, "format") ?? "") === "json";
    if (wantsJson) {
      return c.json({ ok: true, unchanged, revision: revision ?? null, sha256: sha256 ?? null, applied: applied ?? null });
    }
    return c.redirect(flashPath(captureBack, { notice: FLASH_KEYS.captureSaved }), 303);
  };

  // -------------------------------------------------------------------------
  // Split custody (W12-02B): is a second parent's key required, and is one here?
  // -------------------------------------------------------------------------
  // Read once, before any branch, because three of them need the answer: the merge submit,
  // every signing call, and the co-sign step itself. A `const` declared where it is used
  // rather than where it is needed is a `ReferenceError` waiting for the first co-parent —
  // and it was, until this moved.
  //
  // The listing also fails closed: a database error arrives as "latched", which costs an
  // unlatchable household one reload rather than silently dropping a required signature.
  const custody = await parentKeys(client, family.id);
  const needsCosign = coSignRequired(custody);
  // A signature on a form for a household that does not need one is ignored rather than
  // published against: the co-signed entry point exists for latched households, and using
  // it here would write a `parent_cosignature` a phone would then have to un-expect.
  const cosignature = needsCosign
    ? readCosignature((name) => String(formValue(c, name) ?? ""))
    : null;

  // -------------------------------------------------------------------------
  // A merge submit: the three documents and the choices made between them
  // -------------------------------------------------------------------------
  // The form posts the body it was showing (not the editor's fields), the two revisions it
  // was built from, and one radio per conflict. The conflicts are recomputed here from the
  // same three documents, in the same order, so a position in `merge_0…n` is a stable name
  // for a field and no path is ever parsed back out of a form key.
  if (String(formValue(c, "mode")) === "merge") {
    /** @type {any} */
    let mine;
    try {
      mine = JSON.parse(String(formValue(c, "merge_mine") ?? ""));
    } catch {
      return render({ error: "That merge form could not be read, so nothing was published. Reload the page and try again." });
    }

    const baseRevision = revisionNumber(formValue(c, "merge_base"));
    let theirsRevision = revisionNumber(formValue(c, "merge_theirs"));
    if (baseRevision === null || theirsRevision === null) {
      return render({
        error: "That merge form expired, so nothing was published. Reload the policy page and try again.",
        draftBody: mine,
        draft: form,
      });
    }

    /** @type {string[]} */
    const choices = [];
    for (let index = 0; index < 200; index += 1) {
      const value = String(formValue(c, `merge_${index}`) ?? "").trim();
      if (value === "") break;
      choices.push(value === "theirs" ? "theirs" : "mine");
    }

    const base = (baseRevision > 0 ? await revisionBody(client, deviceId, baseRevision) : {}) ?? {};
    const theirs = (await revisionBody(client, deviceId, theirsRevision)) ?? {};
    const { body: merged } = resolvePolicyMerge(base, theirs, mine, choices);

    const latest = await latestRevision(client, deviceId);
    if (latest?.body && stableStringify(latest.body) === stableStringify(merged)) {
      return c.redirect(`${pagePath}?ok=unchanged`, 303);
    }

    const mergeSign = await requestPolicySignature({
      url: `${config.functionsUrl}/sign-policy`,
      headers: {
        apikey: config.anonKey,
        Authorization: `Bearer ${session.access_token}`,
      },
      request: { device_id: deviceId, body: merged, ...(cosignature ? { parent_cosignature: cosignature } : {}) },
    });
    if (!mergeSign.ok) {
      return render({
        error: policySignFailureMessage(mergeSign.reason),
        draftBody: merged,
        draft: form,
      });
    }

    let mergeResult = await publishSigned({
      client,
      deviceId,
      body: merged,
      expected: theirsRevision,
      signed: mergeSign.signed,
    });
    if (mergeResult.stale) {
      const page = await renderMerge({
        mine: merged,
        baseRevision: theirsRevision,
        theirsRevision: /** @type {number} */ (mergeResult.current),
        error: "Somebody else published while you were merging, so this is the difference now.",
      });
      if (page) return page;
      let retrySigned = mergeSign.signed;
      if (envelopeVersionOf(retrySigned) === 2) {
        retrySigned = await signBody(merged);
        if (!retrySigned) {
          return render({
            error: policySignFailureMessage("unavailable"),
            draftBody: merged,
            draft: form,
          });
        }
      }
      mergeResult = await publishSigned({
        client,
        deviceId,
        body: merged,
        expected: /** @type {number} */ (mergeResult.current),
        signed: retrySigned,
      });
    }
    if (mergeResult.error) {
      return render({
        error: mergeResult.error.code === "PT422"
          ? `The server rejected the merged policy: ${mergeResult.error.details ?? mergeResult.error.message}`
          : mergeResult.error.message,
        draftBody: merged,
        draft: form,
      });
    }

    if (captureAction) {
      // The merge form carried the action and package it came from, so the merged policy
      // still has to be projected before the parent sees the phone's page.
      const applied = await client.rpc("rpc_apply_capture_blocks_v1", { p_device: deviceId });
      if (applied?.error) {
        console.error("portal: capture block projection failed:", applied.error.message);
        return c.redirect(flashPath(captureBack, { error: FLASH_KEYS.captureFailed }), 303);
      }
      return c.redirect(flashPath(captureBack, { notice: FLASH_KEYS.captureSaved }), 303);
    }

    return c.redirect(`${pagePath}?ok=published`, 303);
  }

  /** @type {any} */
  let parsed;

  const carried = readCarriedBody(formValue(c, "pd_body"));
  if (captureAction) {
    const current = (await latestRevision(client, deviceId))?.body ?? {};
    try {
      parsed = capturePolicyEdit(current, captureAction, String(formValue(c, "package") ?? ""));
    } catch {
      return c.redirect(flashPath(captureBack, { error: FLASH_KEYS.captureFailed }), 303);
    }
  } else if (carried.ok) {
    parsed = carried.value;
  } else if (rawBody.length > 0) {
    try {
      parsed = JSON.parse(rawBody);
    } catch (err) {
      // The text she pasted goes back into the box: a JSON syntax error is fixed by
      // editing the text, and retyping the document is not an editing strategy.
      return render({ error: `That is not valid JSON: ${String(err).slice(0, 120)}`, draft: form });
    }
  } else {
    const current = (await latestRevision(client, deviceId))?.body ?? {};
    const exceptions = Array.isArray(current?.rules?.exceptions)
      ? [...current.rules.exceptions]
      : [];

    // Emergency calling is not optional; a policy without it is refused by the
    // server, so the editor adds it rather than letting a parent publish
    // something that will be rejected.
    if (!exceptions.some((e) => e && e.kind === "emergency_calling")) {
      exceptions.push({ kind: "emergency_calling" });
    }

    // Which half of the policy this form is editing, from the `section` read above. A
    // page that edits limits must not blank the collection requirements, and the advanced
    // page must not reset limits to an empty list — either would silently loosen a rule
    // the parent never touched. No `section` means the old combined editor (harnesses and
    // bookmarks still post it).
    const editsApps = section !== "advanced";
    const editsCollection = section !== "limits";

    const required = editorRequiredCategories(form, current, editsCollection);

    const packages = (form?.getAll("app_package") ?? []).map((p) => String(p).trim());
    const minutes = form?.getAll("app_minutes") ?? [];
    const apps = editsApps && Array.isArray(current?.rules?.apps) ? [] : [...(Array.isArray(current?.rules?.apps) ? current.rules.apps : [])];
    /** @type {import("./lib/policy-errors.js").PolicyFieldProblem[]} */
    const problems = [];

    // Ticked apps from the phone's own list. The package name is taken from the
    // server's inventory, never from the form, so a tampered key cannot inject a
    // package the parent was not shown.
    const reported = editsApps ? await deviceApps(client, deviceId) : [];
    for (const app of reported) {
      if (app.removed) continue;
      const key = String(app.package).replace(/[^A-Za-z0-9]/g, "_");
      if (!form?.get(`pick_${key}`)) continue;

      // The row posts one of the presets (15, 30, 60, unlimited, blocked) or `exact`
      // beside its number box; an older form posts the number itself, and all three
      // shapes have to keep publishing. `unlimited` is a ticked row that carries no
      // rule at all — storing 1440 minutes instead would count and enforce a limit the
      // parent just said she does not want.
      const budget = readAppBudget(form, key);
      if (budget.limit === "invalid") {
        problems.push({ field: `minutes_${key}`, message: `minutes for ${app.package} must be between 0 and 1440` });
        continue;
      }
      if (budget.limit === "unlimited") continue;
      apps.push({ package: app.package, daily_budget_seconds: Math.round(budget.minutes * 60) });
    }

    packages.forEach((pkg, index) => {
      if (!editsApps) return; // the advanced page has no per-app rows
      if (pkg.length === 0) return; // blank row means "not used"
      if (!/^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$/.test(pkg)) {
        problems.push({ field: "", message: `${pkg} is not a valid package name` });
        return;
      }
      const value = Number(minutes[index]);
      if (!Number.isFinite(value) || value < 0 || value > 1440) {
        problems.push({ field: "", message: `minutes for ${pkg} must be between 0 and 1440` });
        return;
      }
      // A manual row replaces the ticked value for the same package.
      const existing = apps.findIndex((a) => a.package === pkg);
      const rule = { package: pkg, daily_budget_seconds: Math.round(value * 60) };
      if (existing >= 0) apps[existing] = rule;
      else apps.push(rule);
    });

    // A limit for an app this phone has not reported cannot be ticked, so it would
    // silently disappear on every publish. Carry it forward: a parent who limited an app
    // before a reinstall should not have to notice its absence.
    if (editsApps) {
      const reportedPackages = new Set(reported.map((a) => a.package));
      for (const prior of Array.isArray(current?.rules?.apps) ? current.rules.apps : []) {
        const pkg = prior?.package;
        if (!pkg || reportedPackages.has(pkg) || apps.some((a) => a.package === pkg)) continue;
        apps.push(prior);
      }
    }

    // Every value the form carried is range-checked here as well as on the server: a bad
    // number should be a form error that names the field, not a publish the phone will
    // refuse. The ranges come from `policy-errors.js`, which is the same list the editor
    // renders, so the input and the check cannot disagree.
    const capture = { ...(current?.rules?.capture ?? {}) };
    if (editsCollection) {
      const intervals = readCaptureIntervals(form);
      Object.assign(capture, intervals.values);
      problems.push(...intervals.problems);

      // Location is entered in minutes because that is how a parent thinks about it,
      // and stored in seconds because that is what the device reads.
      const location = readLocationInterval(form);
      if (location.problem) problems.push(location.problem);
      if (location.seconds !== null) capture.location_seconds = location.seconds;

      /** @type {unknown[]} */
      const providerValues = form?.getAll("location_provider") ?? [];
      const providers = providerValues.map((value) => String(value).trim()).filter(Boolean);
      if (providers.length > 0) {
        capture.location_providers = providers;
      }
    }

    // The document this form describes, built *before* the refusal check: the page that
    // shows a problem has to show the rest of the form as she filled it in. `problems`
    // still wins — nothing is signed or published while one is outstanding — but the
    // draft is what the page renders, and a refused interval is not in it, which is why
    // the input itself reads from the posted body.
    parsed = {
      ...current,
      rules: {
        ...(current?.rules ?? {}),
        capture,
        apps,
        exceptions,
        // An empty selection means "this policy requires nothing", which is
        // different from omitting the key: the portal can then say so plainly.
        collection: { required },
      },
    };
    parsed = managedDevicePolicyFromEditorFields(parsed, form);

    // A bedtime is two clock times the phone compares against its own clock, and the one
    // pair that cannot mean anything is both the same: zero minutes, or a whole day, and
    // Android has to pick one, so the managed block drops the window. 21:00 → 07:00 is not
    // that — crossing midnight is the normal bedtime, and refusing it would make the only
    // case a bedtime exists for unsettable — so the wrap is accepted and only the
    // degenerate window is refused, beside the field it came from. Checked only when the
    // managed block is being written: a parent who has unticked "use managed-device
    // controls" is not saving a bedtime at all.
    if (String(formValue(c, "managed_device_owner") ?? "").trim()) {
      const bedtime = readDailyWindow(/** @type {any} */ (form), BEDTIME_WINDOW);
      problems.push(...bedtime.problems);

      // A windowed update policy needs a window the platform can express: two clock times,
      // both on the half hour, that differ. Android accepts nothing else, and a phone that
      // silently fell back to its own 02:00-04:00 would install at hours nobody chose.
      const updateMode = String(formValue(c, "device_owner_os_update_mode") ?? "").trim();
      if (updateMode === UPDATE_MODE_WINDOWED) {
        const update = readDailyWindow(/** @type {any} */ (form), UPDATE_WINDOW);
        problems.push(...update.problems);
        if (update.problems.length === 0 && update.window === null) {
          problems.push({
            field: UPDATE_WINDOW.startField,
            message: "An overnight update window needs a start time, like 02:00",
          });
        }
        if (update.window) {
          for (const [field, value] of [
            [UPDATE_WINDOW.startField, update.window.start],
            [UPDATE_WINDOW.endField, update.window.end],
          ]) {
            const minutes = clockMinutes(value);
            if (minutes === null || minutes % 30 !== 0) {
              problems.push({
                field,
                message: "The update window starts and ends on the half hour, like 02:00 or 02:30",
              });
            }
          }
        }
      }

      const staleDays = String(formValue(c, "device_owner_os_update_stale_days") ?? "").trim();
      if (staleDays !== "") {
        const days = Number(staleDays);
        if (!Number.isFinite(days) || days < 1 || days > 90) {
          problems.push({
            field: "device_owner_os_update_stale_days",
            message: "The patch reminder is between 1 and 90 days",
          });
        }
      }
    }

    // Answered before anything is signed or published, and after every field has been
    // read. The old order checked the app rows, stopped on their problems, and only then
    // read the capture fields — so an out-of-range interval never reached this check, was
    // dropped from the policy, and the page said the policy had been saved.
    if (problems.length > 0) {
      return render({ error: policyProblemsSentence(problems), draftBody: parsed, draft: form, problems });
    }
  }

  /**
   * Sign one body. Called again after a stale publish when the envelope is v2:
   * that signature names the revision it was made for, and the revision it named
   * lost the race — so it cannot be reused on the one that landed.
   *
   * One function for every signing call in this handler, so the co-signature cannot be
   * attached on the retry and forgotten on the first attempt.
   *
   * The answer is checked, not just used (R9-PT-08): the signature names a `key_id`,
   * a `sha256` and the `canonical` bytes it covers. When this portal can compute the
   * canonical form itself, the three have to agree with each other and with that form;
   * otherwise the signature is over something other than the policy being published and
   * is reported as a refusal rather than written.
   *
   * @param {any} body
   */
  const signBody = async (body) => {
    const result = await requestPolicySignature({
      url: `${config.functionsUrl}/sign-policy`,
      headers: {
        apikey: config.anonKey,
        Authorization: `Bearer ${session.access_token}`,
      },
      request: { device_id: deviceId, body, ...(cosignature ? { parent_cosignature: cosignature } : {}) },
    });
    if (!result.ok || !result.fields) return { ok: false, reason: result.reason ?? "rejected" };
    // The canonical form of the body being published, from the same RPC the
    // co-sign page shows. A failed read is not a reason to refuse: the fields
    // are still checked for internal agreement below, and the database
    // re-verifies the digest at publish time anyway.
    const prepared = await client.rpc("rpc_policy_canonical_v1", { p_device: deviceId, p_body: body });
    const submitted = prepared?.error ? "" : String(prepared?.data?.canonical ?? "");
    if (!digestMatches(result.fields, submitted)) {
      return { ok: false, reason: "rejected" };
    }
    return result;
  };
  // A parent who pressed "Approve" on a waiting app is publishing an approval, not a
  // limit: the package joins device_owner.quarantine.approved, and the phone releases the
  // app when this revision is applied. The value comes from the button, so it is checked
  // against the inventory the page drew rather than trusted as a package name.
  const approval = String(formValue(c, "approve") ?? "").trim();
  if (approval !== "") {
    const known = (await deviceApps(client, deviceId)).some((app) => app?.package === approval && app?.quarantined);
    if (!known) {
      return render({
        error: "That app is no longer waiting for approval, so nothing was published. Reload the page and try again.",
        draftBody: parsed,
        draft: form,
      });
    }
    const decision = withApprovedPackage(parsed, approval);
    if (!decision.ok) {
      return render({ error: "This phone has no managed-device block, so there is no app to approve.", draft: form });
    }
    parsed = decision.body;
  }

  // The pre-publish safety linter. A well-formed document can still be a phone nobody can
  // reset, a home screen with nothing on it, or a dialer the child cannot reach — so the
  // combinations are checked before anything is signed. Only a *new* block stops the
  // publish: a phone already carrying one must stay editable, or the only way out would
  // be the editor that refuses to save.
  const inForce = await latestRevision(client, deviceId);
  const safety = lintPolicyChange(parsed, inForce?.body ?? null);
  const introduced = blockingFindings(safety);
  if (introduced.length > 0) {
    return render({
      error:
        introduced.length === 1
          ? `Nothing was published: ${introduced[0].sentence}`
          : `Nothing was published. ${introduced.length} settings would leave the phone unable to recover.`,
      draftBody: parsed,
      draft: form,
    });
  }

  // A body that changed while this form was open is not signed first.
  //
  // `rpc_publish_policy_v2` refuses a stale `expected_revision` anyway, but only after
  // the server has signed: the parent would then get a signature over a revision that
  // can never be published, and the useful page (the merge, or the unchanged
  // confirmation) would be replaced by a conflict error. Reading the latest revision
  // here means every signing call below is made against the revision that is still
  // current (R9-PT-08).
  const latest = await latestRevision(client, deviceId);
  if (latest?.body && stableStringify(latest.body) === stableStringify(parsed)) {
    if (captureAction) {
      // Nothing to publish: the click describes the policy the phone already has. Reconcile
      // the projection anyway so a row lost out-of-band cannot leave the page and the phone
      // disagreeing. A failed reconcile is its own warning with a retry: nothing was
      // republished, so it must not read as a failed capture.
      const applied = await applyCaptureBlocks(client, deviceId);
      return c.redirect(
        applied.ok
          ? reconcileSuccessRedirect(captureBack, applied.data)
          : reconcileFailureRedirect(captureBack),
        303,
      );
    }
    return c.redirect(`${pagePath}?ok=unchanged`, 303);
  }

  // The first signature, made *with* the other parent's when the household is in split
  // custody: `sign-policy` verifies the co-signature and refuses to sign without it, so a
  // publish that omitted it here would come back as a refusal the parent could not act on.
  const signResult = await signBody(parsed);
  if (!signResult.ok || !("signed" in signResult) || !signResult.signed) {
    // One sentence per reason, from policy-errors.js: the same failure described two ways
    // in two places is how "nothing was published" starts reading like "try again and it
    // might have worked". The page it returns to is the form she submitted, re-rendered
    // with the body she posted: a link back to the same URL would reload the stored
    // revision and lose every value she had typed.
    return render({ error: policySignFailureMessage(signResult.reason), draftBody: parsed, draft: form });
  }
  const { signed } = signResult;

  // 2. The unchanged check has already run above, before the first signature.

  // 3. Split custody: the other parent's key has to sign the same body (W12-02B).
  //
  //    Two shapes, one rule. A form that carries a signature publishes; a form that
  //    carries none is answered with the co-sign step, which shows the exact bytes and
  //    offers both a hardware key and an offline key card. The body travels in a hidden
  //    field, because the parent has already written it and retyping a policy to co-sign it
  //    would be the defect, not the safeguard.
  //
  //    `custody` and `cosignature` are read at the top of this handler, so the same answer
  //    reaches the merge submit and every signing call.
  if (needsCosign && !cosignature) {
    const canonical = await client.rpc("rpc_policy_canonical_v1", {
      p_device: deviceId,
      p_body: parsed,
    });
    if (canonical.error) {
      return render({ error: "The server could not prepare that policy for co-signing. Reload the page and try again.", draftBody: parsed, draft: form });
    }
    const listing = custody;
    const mine = (listing.keys ?? []).filter((key) => key.mine === true && key.status === "active");
    const policyCanonical = String(canonical.data?.canonical ?? "");
    return html(
      c,
      familyLayout(c, {
        title: "Co-sign · policy",
        email: session.email,
        familyId: family.id,
        body: coSignPage({
          family,
          csrf: ensureCsrf(c),
          action: "publish_policy",
          title: "Co-sign this policy",
          summary: "Publishing it needs the other parent's key as well as yours.",
          challenge: String(canonical.data?.challenge_b64url ?? ""),
          sha256: String(canonical.data?.sha256 ?? ""),
          offline: policyCanonical,
          keys: mine,
          returnPath: pagePath,
          // The second signature authorises *this publish*, so the finished form goes back
          // to the policy page and the publish happens there, carrying the same body.
          postPath: pagePath,
          sas: await operationSas("publish_policy", policyCanonical),
          consequence: cosignConsequence("publish_policy"),
          intent: {
            pd_body: JSON.stringify(parsed),
            expected_revision: String(expectedRevision ?? ""),
            section,
          },
        }),
      }),
    );
  }

  // 4. Publish the signed revision. The RPC revalidates and refuses a stale
  //    expected_revision, so a concurrent edit cannot be silently overwritten.
  const policy = await getPolicy(client, deviceId);
  const current = policy?.current_revision ?? 0;
  const expected = expectedRevision ?? current;

  let result = await publishSigned({ client, deviceId, body: parsed, expected, signed });

  if (result.stale) {
    if (captureAction) {
      // A capture click changes one policy field. Re-base it on the revision the form drew
      // from and merge it with whatever landed; a real collision is answered with the 409
      // page rather than published over, and a non-conflicting edit keeps both.
      const pkg = String(formValue(c, "package") ?? "");
      const captureBase = expected > 0 ? ((await revisionBody(client, deviceId, expected)) ?? {}) : {};
      const state = await mergeState({
        mine: capturePolicyEdit(captureBase, captureAction, pkg),
        baseRevision: expected,
        theirsRevision: /** @type {number} */ (result.current),
      });
      if (state.conflicts.length > 0) {
        return renderMerge({
          mine: capturePolicyEdit(captureBase, captureAction, pkg),
          baseRevision: expected,
          theirsRevision: /** @type {number} */ (result.current),
          error: "Somebody else published a policy while you were changing the capture block list, so this is the difference now.",
          formAction: `${captureBack}/capture`,
          hidden: { action: captureAction, package: pkg, expected_revision: String(expected) },
        });
      }
      parsed = state.merged;
      // Re-sign the merged body through the same custody path as every other publish
      // (the co-signature included), and check the answer over that body before publishing.
      const retrySigned = await signBody(state.merged);
      if (!retrySigned.ok || !retrySigned.signed) {
        return c.redirect(flashPath(captureBack, { error: FLASH_KEYS.captureFailed }), 303);
      }
      result = await publishSigned({
        client,
        deviceId,
        body: state.merged,
        expected: /** @type {number} */ (result.current),
        signed: retrySigned.signed,
      });
    } else {
      // Both edits survive: the page shows what collided and what was already merged, and
      // publishing from it makes the next revision. Re-rendering the editor instead (with a
      // sentence asking her to reload) would throw her work away, which is the defect this
      // replaces.
      const state = await mergeState({
        mine: parsed,
        baseRevision: expected,
        theirsRevision: /** @type {number} */ (result.current),
      });
      if (state.conflicts.length > 0) {
        return renderMerge({
          mine: parsed,
          baseRevision: expected,
          theirsRevision: /** @type {number} */ (result.current),
        });
      }

      // Nothing collided: publish the merged body, not the stale submitted one, so a
      // co-parent's non-conflicting edit is carried into the new revision. The signature
      // is over that body and is re-made for the revision that won.
      const retrySigned = await signBody(state.merged);
      if (!retrySigned.ok || !retrySigned.signed) {
        return render({
          error: policySignFailureMessage(retrySigned.reason ?? "unavailable"),
          draftBody: parsed,
          draft: form,
        });
      }
      result = await publishSigned({
        client,
        deviceId,
        body: state.merged,
        expected: /** @type {number} */ (result.current),
        signed: retrySigned.signed,
      });
    }
  }

  if (result.error) {
    const friendly =
      result.error.code === "PT422"
        ? `The server rejected this policy: ${result.error.details ?? result.error.message}`
        : result.error.message;
    // The form comes back with her values: a rejected body is still the body she spent
    // ten minutes writing, and the sentence says which part the server refused.
    return captureAction
      ? c.redirect(flashPath(captureBack, { error: FLASH_KEYS.captureFailed }), 303)
      : render({ error: friendly, draftBody: parsed, draft: form });
  }

  if (captureAction) {
    if (result.stale) {
      return c.redirect(flashPath(captureBack, { error: FLASH_KEYS.captureFailed }), 303);
    }
    // The publish above is authoritative and already landed. Only the projection is
    // allowed to fail here, and it gets its own outcome: a warning that names the live
    // policy and a retry, never a sentence that says nothing changed.
    const applied = await applyCaptureBlocks(client, deviceId);
    return c.redirect(
      applied.ok
        ? reconcileSuccessRedirect(captureBack, applied.data)
        : reconcileFailureRedirect(captureBack),
      303,
    );
  }
  return c.redirect(`${pagePath}?ok=published`, 303);
}

/**
 * Shared sign-and-publish pipeline for policy-writing routes outside the main editor
 * (such as the post-pairing setup wizard).
 *
 * Enforces the same pre-publish safety linter, canonical digest check, 2-of-2 split-custody
 * co-signing handoff (`coSignRequired`), and `expected_revision` optimistic lock as
 * `postPolicy`, while letting the caller supply its own error renderer, co-sign return
 * target, and success redirect.
 *
 * @param {any} c Hono context
 * @param {{
 *   deviceId: string,
 *   body: any,
 *   expectedRevision: number | null,
 *   pagePath: string,
 *   successRedirect: string,
 *   unchangedRedirect?: string,
 *   section: string,
 *   cosignIntent?: Record<string, string>,
 *   renderError: (opts: {error: string, draftBody?: any, status?: number}) => Promise<Response>
 * }} opts
 */
export async function publishPolicyDocument(c, {
  deviceId,
  body,
  expectedRevision,
  pagePath,
  successRedirect,
  unchangedRedirect = successRedirect,
  section,
  cosignIntent = {},
  renderError,
}) {
  const client = c.get("client");
  const session = c.get("session");
  const family = c.get("family");

  const revisionNumber = (value) => {
    const text = String(value ?? "").trim();
    if (!/^[0-9]{1,9}$/.test(text)) return null;
    return Number(text);
  };

  const custody = await parentKeys(client, family.id);
  const needsCosign = coSignRequired(custody);
  const cosignature = needsCosign
    ? readCosignature((name) => String(formValue(c, name) ?? ""))
    : null;

  const inForce = await latestRevision(client, deviceId);
  const safety = lintPolicyChange(body, inForce?.body ?? null);
  const introduced = blockingFindings(safety);
  if (introduced.length > 0) {
    return renderError({
      error:
        introduced.length === 1
          ? `Nothing was published: ${introduced[0].sentence}`
          : `Nothing was published. ${introduced.length} settings would leave the phone unable to recover.`,
      draftBody: body,
      status: 400,
    });
  }

  if (inForce?.body && stableStringify(inForce.body) === stableStringify(body)) {
    return c.redirect(unchangedRedirect, 303);
  }

  const signBody = async (candidate) => {
    const result = await requestPolicySignature({
      url: `${config.functionsUrl}/sign-policy`,
      headers: {
        apikey: config.anonKey,
        Authorization: `Bearer ${session.access_token}`,
      },
      request: {
        device_id: deviceId,
        body: candidate,
        ...(cosignature ? { parent_cosignature: cosignature } : {}),
      },
    });
    if (!result.ok || !result.fields) return { ok: false, reason: result.reason ?? "rejected" };
    const prepared = await client.rpc("rpc_policy_canonical_v1", { p_device: deviceId, p_body: candidate });
    const submitted = prepared?.error ? "" : String(prepared?.data?.canonical ?? "");
    if (!digestMatches(result.fields, submitted)) {
      return { ok: false, reason: "rejected" };
    }
    return result;
  };

  if (needsCosign && !cosignature) {
    const canonical = await client.rpc("rpc_policy_canonical_v1", {
      p_device: deviceId,
      p_body: body,
    });
    if (canonical.error) {
      return renderError({
        error: "The server could not prepare that policy for co-signing. Reload the page and try again.",
        draftBody: body,
        status: 400,
      });
    }
    const mine = (custody.keys ?? []).filter((key) => key.mine === true && key.status === "active");
    const policyCanonical = String(canonical.data?.canonical ?? "");
    return html(
      c,
      familyLayout(c, {
        title: "Co-sign · policy",
        email: session.email,
        familyId: family.id,
        body: coSignPage({
          family,
          csrf: ensureCsrf(c),
          action: "publish_policy",
          title: "Co-sign this policy",
          summary: "Publishing it needs the other parent's key as well as yours.",
          challenge: String(canonical.data?.challenge_b64url ?? ""),
          sha256: String(canonical.data?.sha256 ?? ""),
          offline: policyCanonical,
          keys: mine,
          returnPath: pagePath,
          postPath: pagePath,
          sas: await operationSas("publish_policy", policyCanonical),
          consequence: cosignConsequence("publish_policy"),
          intent: {
            pd_body: JSON.stringify(body),
            expected_revision: String(expectedRevision ?? ""),
            section,
            ...cosignIntent,
          },
        }),
      }),
    );
  }

  const signResult = await signBody(body);
  if (!signResult.ok || !("signed" in signResult) || !signResult.signed) {
    return renderError({ error: policySignFailureMessage(signResult.reason), draftBody: body, status: 400 });
  }

  const publishSigned = async ({ targetBody, expected, signed }) => {
    let request;
    try {
      request = publishRequest({ deviceId, expectedRevision: expected, body: targetBody, signed, cosignature });
    } catch (error) {
      console.error("portal: publish could not be built:", String(error));
      return {
        error: {
          code: "PT500",
          message: "The policy could not be signed in a form this portal understands, so nothing was published. The signing service may need updating.",
        },
      };
    }
    const { data, error } = await client.rpc(request.rpc, request.args);
    if (!error) {
      return { ok: true, revision: data?.revision ?? null, sha256: data?.sha256 ?? null };
    }
    if (error.code === "PT412") {
      const named = revisionNumber(error.details);
      const current = named ?? ((await getPolicy(client, deviceId))?.current_revision ?? expected + 1);
      return { stale: true, current };
    }
    return { error };
  };

  const policy = await getPolicy(client, deviceId);
  const current = policy?.current_revision ?? 0;
  const expected = expectedRevision ?? current;

  let result = await publishSigned({ targetBody: body, expected, signed: signResult.signed });
  if (result.stale) {
    const theirsRevision = /** @type {number} */ (result.current);
    const [device, baseBody, theirBody] = await Promise.all([
      getDevice(client, deviceId),
      expected > 0 ? revisionBody(client, deviceId, expected) : Promise.resolve({}),
      revisionBody(client, deviceId, theirsRevision),
    ]);
    const merged = threeWayPolicyMerge(baseBody ?? {}, theirBody ?? {}, body);
    if (merged.conflicts.length > 0) {
      return html(
        c,
        familyLayout(c, {
          title: `Merge · ${device?.nickname ?? "policy"}`,
          email: session.email,
          familyId: family.id,
          body: policyMergePage({
            device,
            family,
            csrf: ensureCsrf(c),
            conflicts: merged.conflicts,
            baseRevision: expected,
            theirsRevision,
            mineJson: JSON.stringify(body),
            section,
            action: `/f/${family.id}/devices/${deviceId}/policy`,
          }),
        }),
        409,
      );
    }
    const retrySigned = await signBody(merged.merged);
    if (!retrySigned.ok || !retrySigned.signed) {
      return renderError({
        error: policySignFailureMessage(retrySigned.reason ?? "unavailable"),
        draftBody: body,
        status: 400,
      });
    }
    result = await publishSigned({
      targetBody: merged.merged,
      expected: theirsRevision,
      signed: retrySigned.signed,
    });
  }

  if (result.error) {
    const friendly =
      result.error.code === "PT422"
        ? `The server rejected this policy: ${result.error.details ?? result.error.message}`
        : result.error.message;
    return renderError({ error: friendly, draftBody: body, status: 400 });
  }

  return c.redirect(successRedirect, 303);
}
