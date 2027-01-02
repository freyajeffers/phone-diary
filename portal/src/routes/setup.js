// @ts-check
// Guided post-pairing policy setup wizard routes.
//
// Three zero-JS POST steps carried in hidden inputs, ending in the shared policy
// signing/co-signing/publish pipeline (`publishPolicyDocument`).

import { readCarriedBody } from "../lib/custody.js";
import { policyProblemsSentence } from "../lib/policy-errors.js";
import { lintPolicyChange } from "../lib/policy-linter.js";
import {
  buildSetupPolicyBody,
  describeSetupChanges,
  parseStep2Form,
  setupPosture,
  starterDraftForPosture,
} from "../lib/setup-wizard.js";
import { FLASH_KEYS, flashPath } from "../lib/ux-helpers.js";
import { deviceApps, getDevice, getPolicy, latestRevision } from "../lib/queries.js";
import { errorPage, formErrorSentence, setupWizardPage } from "../views.js";
import { deviceInFamily } from "./device.js";
import { formValue } from "./form-values.js";
import { familyLayout, html } from "./page-frame.js";
import { publishPolicyDocument } from "./policy.js";
import { ensureCsrf } from "./session-cookie.js";

/** @param {unknown} value */
function revisionNumber(value) {
  const text = String(value ?? "").trim();
  if (!/^[0-9]{1,9}$/.test(text)) return null;
  return Number(text);
}

/** @param {any} device @param {any} revision */
function isManagedDevice(device, revision) {
  if (String(device?.info?.device_owner ?? "") === "true") return true;
  const body = revision?.body;
  return Boolean(body?.device_owner && typeof body.device_owner === "object" && !Array.isArray(body.device_owner));
}

/** @param {any} c */
export async function getDeviceSetup(c) {
  const client = c.get("client");
  const session = c.get("session");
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

  const [policy, revision, installedApps] = await Promise.all([
    getPolicy(client, device.id),
    latestRevision(client, device.id),
    deviceApps(client, device.id),
  ]);

  const managed = isManagedDevice(device, revision);
  const currentLevel = String(revision?.body?.rules?.trust_level ?? "").trim();
  const initialLevel = setupPosture(currentLevel)?.id ?? "balanced";
  const expectedRevision = revision?.revision ?? policy?.current_revision ?? 0;

  return html(
    c,
    familyLayout(c, {
      title: `Setup · ${device.nickname}`,
      email: session.email,
      familyId: family.id,
      body: setupWizardPage({
        device,
        family,
        csrf: ensureCsrf(c),
        step: 1,
        managed,
        expectedRevision,
        draft: starterDraftForPosture(initialLevel, { installedApps, managed }),
        error: formErrorSentence(c.req.query("error")),
      }),
    }),
  );
}

/** @param {any} c */
export async function postDeviceSetup(c) {
  const client = c.get("client");
  const session = c.get("session");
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

  const form = c.get("formBody");
  const step = String(formValue(c, "step") ?? "1").trim();
  const [policy, revision, installedApps] = await Promise.all([
    getPolicy(client, device.id),
    latestRevision(client, device.id),
    deviceApps(client, device.id),
  ]);

  const managed = isManagedDevice(device, revision);
  const currentBody = revision?.body ?? {};
  const expectedRevision = revisionNumber(formValue(c, "expected_revision")) ?? (revision?.revision ?? policy?.current_revision ?? 0);
  const setupPath = `/f/${family.id}/devices/${device.id}/setup`;

  const renderStep = (opts) =>
    html(
      c,
      familyLayout(c, {
        title: `Setup · ${device.nickname}`,
        email: session.email,
        familyId: family.id,
        body: setupWizardPage({
          device,
          family,
          csrf: ensureCsrf(c),
          managed,
          expectedRevision,
          ...opts,
        }),
      }),
      opts.status ?? 200,
    );

  // Back to Step 1: preserve the selected posture.
  if (step === "back-1") {
    const level = setupPosture(String(formValue(c, "trust_level") ?? ""))?.id ?? "balanced";
    return renderStep({
      step: 1,
      draft: starterDraftForPosture(level, { installedApps, managed }),
    });
  }

  // Step 1 -> Step 2: validate chosen posture and pre-fill bedtime + starter app limits.
  if (step === "1") {
    const chosen = setupPosture(String(formValue(c, "trust_level") ?? ""));
    if (!chosen) {
      return renderStep({
        step: 1,
        status: 400,
        error: "Choose Guided, Balanced, or Autonomous to continue.",
        draft: starterDraftForPosture("balanced", { installedApps, managed }),
      });
    }
    return renderStep({
      step: 2,
      draft: starterDraftForPosture(chosen.id, { installedApps, managed }),
    });
  }

  // Back to Step 2: preserve bedtime and app limits carried from Step 3.
  if (step === "back-2") {
    const { draft } = parseStep2Form(form, { installedApps, managed });
    return renderStep({ step: 2, draft });
  }

  // Step 2 -> Step 3: validate bedtime & app budgets, run linter, render plain-text preview.
  if (step === "2") {
    const { draft, problems } = parseStep2Form(form, { installedApps, managed });
    if (problems.length > 0) {
      return renderStep({
        step: 2,
        status: 400,
        draft,
        problems,
        error: policyProblemsSentence(problems),
      });
    }
    const candidate = buildSetupPolicyBody(currentBody, draft, { managed, installedApps });
    const lint = lintPolicyChange(candidate, currentBody);
    const changes = describeSetupChanges(currentBody, candidate, {
      levelId: draft.trustLevel,
      installedApps,
      managed,
    });
    return renderStep({
      step: 3,
      draft,
      changes,
      lint,
    });
  }

  // Step 3 -> Publish (or co-sign return): delegate to the shared publish pipeline.
  if (step === "publish") {
    const carried = readCarriedBody(formValue(c, "pd_body"));
    let parsed;
    /** @type {any} */
    let draft;
    if (carried.ok) {
      parsed = carried.value;
      const level = setupPosture(String(parsed?.rules?.trust_level ?? ""))?.id ?? "balanced";
      draft = starterDraftForPosture(level, { installedApps, managed });
    } else {
      const parsedStep2 = parseStep2Form(form, { installedApps, managed });
      draft = parsedStep2.draft;
      if (parsedStep2.problems.length > 0) {
        return renderStep({
          step: 2,
          status: 400,
          draft,
          problems: parsedStep2.problems,
          error: policyProblemsSentence(parsedStep2.problems),
        });
      }
      parsed = buildSetupPolicyBody(currentBody, draft, { managed, installedApps });
    }

    const successRedirect = flashPath(`/f/${family.id}`, { notice: FLASH_KEYS.setupPublished });
    return publishPolicyDocument(c, {
      deviceId: device.id,
      body: parsed,
      expectedRevision,
      pagePath: setupPath,
      successRedirect,
      unchangedRedirect: successRedirect,
      section: "setup",
      cosignIntent: { step: "publish" },
      renderError: async ({ error, draftBody, status }) => {
        const previewBody = draftBody ?? parsed;
        const lint = lintPolicyChange(previewBody, currentBody);
        const changes = describeSetupChanges(currentBody, previewBody, {
          levelId: draft.trustLevel,
          installedApps,
          managed,
        });
        return renderStep({
          step: 3,
          status: status ?? 400,
          draft,
          changes,
          lint,
          error,
        });
      },
    });
  }

  // Unknown step: return cleanly to Step 1.
  return renderStep({
    step: 1,
    status: 400,
    error: "That setup step could not be read. Start from Step 1.",
    draft: starterDraftForPosture("balanced", { installedApps, managed }),
  });
}
