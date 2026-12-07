// @ts-check
// The policy editor: simple, advanced, and the POST that saves either.

import { config } from "../env.js";
import {
  BEDTIME_WINDOW,
  editorRequiredCategories,
  managedDevicePolicyFromEditorFields,
  readAppBudget,
  readDailyWindow,
} from "../lib/policy-editor.js";
import {
  policyProblemsSentence,
  policySignFailureMessage,
  readCaptureIntervals,
  readLocationInterval,
} from "../lib/policy-errors.js";
import { requestPolicySignature } from "../lib/policy-signing.js";
import { formErrorPath } from "../lib/portal-controls.js";
import {
  deviceApps,
  getDevice,
  getPolicy,
  latestAcknowledgement,
  latestRevision,
  usagePackages,
} from "../lib/queries.js";
import { advancedPolicyPage, errorPage, formErrorSentence, policyPage } from "../views.js";
import { deviceInFamily } from "./device.js";
import { formValue, stableStringify } from "./form-values.js";
import { familyLayout, html } from "./page-frame.js";
import { ensureCsrf } from "./session-cookie.js";
import { getCookie } from "hono/cookie";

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

// The page a parent uses to set a limit now holds only limits. Everything that tunes
// collection — intervals, categories, location sources, raw JSON — lives here, so a
// time limit and `usage_reseed_seconds` are not one scroll apart.
export async function getPolicyAdvanced(c) {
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
  const advanced = section === "advanced" || rawBody.length > 0;
  const pagePath = advanced
    ? `/f/${family.id}/devices/${deviceId}/policy/advanced`
    : `/f/${family.id}/devices/${deviceId}/policy`;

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
      400,
    );
  };

  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    // The same page she posted from, with a fresh token and the expired-form sentence.
    return c.redirect(formErrorPath(pagePath), 303);
  }

  /** @type {any} */
  let parsed;

  if (rawBody.length > 0) {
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
    }

    // Answered before anything is signed or published, and after every field has been
    // read. The old order checked the app rows, stopped on their problems, and only then
    // read the capture fields — so an out-of-range interval never reached this check, was
    // dropped from the policy, and the page said the policy had been saved.
    if (problems.length > 0) {
      return render({ error: policyProblemsSentence(problems), draftBody: parsed, draft: form, problems });
    }
  }

  const signResult = await requestPolicySignature({
    url: `${config.functionsUrl}/sign-policy`,
    headers: {
      apikey: config.anonKey,
      Authorization: `Bearer ${session.access_token}`,
    },
    request: { device_id: deviceId, body: parsed },
  });
  if (!signResult.ok) {
    // One sentence per reason, from policy-errors.js: the same failure described two ways
    // in two places is how "nothing was published" starts reading like "try again and it
    // might have worked". The page it returns to is the form she submitted, re-rendered
    // with the body she posted: a link back to the same URL would reload the stored
    // revision and lose every value she had typed.
    return render({ error: policySignFailureMessage(signResult.reason), draftBody: parsed, draft: form });
  }
  const { signed } = signResult;

  // 2. An unchanged body is not a new revision. Without this an impatient second click
  //    publishes revision N+1 with identical content, and the phone re-applies limits it
  //    already has — which reads to a parent as "it did something" when nothing changed.
  const latest = await latestRevision(client, deviceId);
  if (latest?.body && stableStringify(latest.body) === stableStringify(parsed)) {
    return c.redirect(`${pagePath}?ok=unchanged`, 303);
  }

  // 3. Publish the signed revision. The RPC revalidates and refuses a stale
  //    expected_revision, so a concurrent edit cannot be silently overwritten.
  const policy = await getPolicy(client, deviceId);
  const expected = policy?.current_revision ?? 0;

  const { data, error } = await client.rpc("rpc_publish_policy_v1", {
    p_device: deviceId,
    p_expected_revision: expected,
    p_body: parsed,
    p_signature: signed.signature,
    p_signing_key_id: signed.key_id,
  });

  if (error) {
    const friendly =
      error.code === "PT412"
        ? "Someone else published a policy while you were editing. Reload and try again."
        : error.code === "PT422"
          ? `The server rejected this policy: ${error.details ?? error.message}`
          : error.message;
    // The form comes back with her values: a rejected body is still the body she spent
    // ten minutes writing, and the sentence says which part the server refused.
    return render({ error: friendly, draftBody: parsed, draft: form });
  }

  return c.redirect(`${pagePath}?ok=published`, 303);
}
