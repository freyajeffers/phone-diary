// @ts-check
// Importing a school district calendar into the signed policy.
//
// There is no calendar integration here on purpose: no OAuth, no provider account, no
// refresh token to leak. A parent pastes the .ics file their school sent; the portal
// rejects anything it cannot read exactly, embeds the date ranges in the policy document
// and asks sign-policy to sign it, which is the same path every other policy edit takes.

import { config } from "../env.js";
import { parseIcs, storedCalendar } from "../lib/icsParser.js";
import { publishRequest } from "../lib/policy-envelope.js";
import { requestPolicySignature } from "../lib/policy-signing.js";
import { getDevice, getPolicy, latestRevision } from "../lib/queries.js";
import { errorPage, formErrorSentence, schoolCalendarPage } from "../views.js";
import { deviceInFamily } from "./device.js";
import { formValue, stableStringify } from "./form-values.js";
import { familyLayout, html } from "./page-frame.js";
import { ensureCsrf } from "./session-cookie.js";

const SECTION = "calendar";

/** @param {any} c */
function pagePath(c) {
  const family = c.get("family");
  return `/f/${family.id}/devices/${c.req.param("deviceId")}/${SECTION}`;
}

/**
 * The managed-device block a calendar can be written into, or null.
 * @param {any} body
 */
function ownerOf(body) {
  return body?.device_owner ?? body?.rules?.device_owner ?? null;
}

/** @param {any} c */
export async function getSchoolCalendar(c) {
  const client = c.get("client");
  const session = c.get("session");
  const family = c.get("family");
  const device = await getDevice(client, c.req.param("deviceId"));

  if (!device || device.family_id !== family.id) {
    return html(c, familyLayout(c, { title: "Not found", email: session.email, body: errorPage({}) }), 404);
  }

  const revision = await latestRevision(client, device.id);
  const ok = c.req.query("ok");
  const flash = ok === "imported"
    ? "Calendar imported into the signed policy. The phone applies it on its next check-in."
    : ok === "cleared"
      ? "Calendar removed. The next revision carries no school-day exceptions."
      : ok === "unchanged"
        ? "Nothing changed, so no new revision was published."
        : "";

  return html(
    c,
    familyLayout(c, {
      title: `School calendar · ${device.nickname}`,
      email: session.email,
      familyId: family.id,
      body: schoolCalendarPage({
        device,
        family,
        revision,
        email: session.email,
        csrf: ensureCsrf(c),
        flash,
        notice: c.req.query("notice") ?? "",
        error: formErrorSentence(c.req.query("error")),
      }),
    }),
  );
}

/** @param {any} c */
export async function postSchoolCalendar(c) {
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

  const form = c.get("formBody");

  /** @param {{error?: string, problems?: string[], draftIcs?: string, draftEarlyEnd?: string}} opts */
  const render = async (opts) => {
    const [device, revision] = await Promise.all([getDevice(client, deviceId), latestRevision(client, deviceId)]);
    return html(
      c,
      familyLayout(c, {
        title: "School calendar",
        email: session.email,
        familyId: family.id,
        body: schoolCalendarPage({
          device,
          family,
          revision,
          email: session.email,
          csrf: ensureCsrf(c),
          ...opts,
        }),
      }),
      400,
    );
  };

  const action = String(formValue(c, "action") ?? "import").trim();
  const revision = await latestRevision(client, deviceId);
  if (!revision?.body) {
    return render({ error: "This phone has no published policy yet. Publish one from the advanced collection page first." });
  }

  const current = revision.body;
  const owner = ownerOf(current);
  if (!owner || typeof owner !== "object") {
    return render({
      error: "This phone has no managed-device block, so a calendar has nothing to sign into.",
      draftIcs: String(formValue(c, "ics") ?? ""),
      draftEarlyEnd: String(formValue(c, "early_release_end") ?? ""),
    });
  }

  /** @type {any} */
  let nextOwner = { ...owner };
  if (action === "clear") {
    delete nextOwner.calendar;
  } else if (action === "import") {
    const content = String(formValue(c, "ics") ?? "");
    const earlyEnd = String(formValue(c, "early_release_end") ?? "").trim();
    const zone = (await getDevice(client, deviceId))?.timezone || "UTC";
    const result = parseIcs(content, { timeZone: zone });
    if (!result.ok) {
      return render({
        error: "That calendar could not be imported.",
        problems: result.problems,
        draftIcs: content,
        draftEarlyEnd: earlyEnd,
      });
    }
    if (earlyEnd !== "" && !/^([01]\d|2[0-3]):[0-5]\d$/.test(earlyEnd)) {
      return render({
        error: "The early-release time must be a clock time, like 12:30.",
        draftIcs: content,
        draftEarlyEnd: earlyEnd,
      });
    }
    const calendar = { ...result.calendar, early_release_end: earlyEnd === "" ? null : earlyEnd };
    if (calendar.exceptions.length === 0) {
      return render({
        error: "That calendar has no school closures in it, so there is nothing to apply.",
        draftIcs: content,
        draftEarlyEnd: earlyEnd,
      });
    }
    nextOwner = { ...nextOwner, calendar: storedCalendar(calendar) };
  } else {
    return render({ error: "That form did not say what to do with the calendar." });
  }

  const next = { ...current, device_owner: nextOwner };

  if (stableStringify(next) === stableStringify(current)) {
    return c.redirect(`${pagePath(c)}?ok=unchanged`, 303);
  }

  const signResult = await requestPolicySignature({
    url: `${config.functionsUrl}/sign-policy`,
    headers: {
      apikey: config.anonKey,
      Authorization: `Bearer ${session.access_token}`,
    },
    request: { device_id: deviceId, body: next },
  });
  if (!signResult.ok) {
    return render({
      error: signResult.reason === "timeout"
        ? "Signing the policy timed out, so nothing was published. Try again."
        : "The policy could not be signed, so nothing was published. Try again.",
      draftIcs: String(formValue(c, "ics") ?? ""),
      draftEarlyEnd: String(formValue(c, "early_release_end") ?? ""),
    });
  }

  const { signed } = signResult;
  const policy = await getPolicy(client, deviceId);
  const expected = policy?.current_revision ?? 0;
  // The same decision every other policy edit uses. This route used to call
  // `rpc_publish_policy_v1` directly, which wrote a v1 revision while the signing
  // function had already moved to v2 — a revision no phone applies, so the import
  // looked successful and changed nothing.
  let publish;
  try {
    publish = publishRequest({ deviceId, expectedRevision: expected, body: next, signed });
  } catch (error) {
    console.error("portal: school calendar publish could not be built:", String(error));
    return render({
      error: "The policy could not be signed, so nothing was published. Try again.",
      draftIcs: String(formValue(c, "ics") ?? ""),
      draftEarlyEnd: String(formValue(c, "early_release_end") ?? ""),
    });
  }
  const { error } = await client.rpc(publish.rpc, publish.args);
  if (error) {
    return render({
      error: error.code === "PT412"
        ? "Someone else published a policy while this page was open. Reload the page and import again."
        : `The server rejected this policy: ${error.details ?? error.message}`,
      draftIcs: String(formValue(c, "ics") ?? ""),
      draftEarlyEnd: String(formValue(c, "early_release_end") ?? ""),
    });
  }

  return c.redirect(`${pagePath(c)}?ok=${action === "clear" ? "cleared" : "imported"}`, 303);
}
