// @ts-check
// Parent-facing call-log route. The RPC is both authorization and audit boundary.

import { callLog } from "../lib/queries.js";
import { parsePageParam } from "../lib/format.js";
import { callsPage, errorPage } from "../views.js";
import { denialPage, isForbidden, isNotFound } from "../lib/access.js";
import { deviceInFamily } from "./device.js";
import { deviceNotFound, familyLayout, html } from "./page-frame.js";

export const CALLS_PAGE_SIZE = 25;

/** @param {any} c */
export async function getCalls(c) {
  const client = c.get("client");
  const session = c.get("session");
  const family = c.get("family");
  const deviceId = c.req.param("deviceId");
  const device = await deviceInFamily(client, family, deviceId);
  if (!device) {
    return html(c, familyLayout(c, {
      title: "Not found",
      email: session.email,
      familyId: family.id,
      body: errorPage({ message: "That device is not part of this family." }),
    }), 404);
  }

  const page = parsePageParam(c.req.query("page"));
  const offset = (page - 1) * CALLS_PAGE_SIZE;
  let payload;
  try {
    payload = await callLog(client, device.id, CALLS_PAGE_SIZE, offset);
  } catch (error) {
    // The call-log RPC is owner/parent-only and audited, so a viewer gets a 403 that says
    // so rather than a 503 that looks like an outage; a device outside the family is a 404;
    // and the database's FORBIDDEN never becomes the body.
    if (isForbidden(error)) return denialPage(c, { reason: "calls", family, device, current: "calls" });
    if (isNotFound(error)) {
      return html(c, familyLayout(c, { title: "Not found", email: session.email, body: errorPage({ message: "That device is not part of this family." }) }), 404);
    }
    console.error("portal: call log unavailable:", String(error));
    return html(c, familyLayout(c, {
      title: `Call log · ${device.nickname}`,
      email: session.email,
      familyId: family.id,
      body: errorPage({ message: "The call log is temporarily unavailable." }),
    }), 503);
  }

  return html(c, familyLayout(c, {
    title: `Call log · ${device.nickname}`,
    email: session.email,
    familyId: family.id,
    current: "diary",
    body: callsPage({
      device,
      family,
      rows: Array.isArray(payload?.results) ? payload.results : [],
      total: Number(payload?.total ?? 0),
      page,
      pageSize: CALLS_PAGE_SIZE,
    }),
  }));
}
