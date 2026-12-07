// @ts-check
// Requests waiting for an answer, and the usage reports.

import { familyTimezone, parseWindowDays, reportDates } from "../lib/format.js";
import {
  deviceApps,
  familyCommands,
  listDevices,
  pendingTimeRequests,
  usageTotalsByDate,
} from "../lib/queries.js";
import { formErrorSentence, reportsPage, requestsPage } from "../views.js";
import { familyLayout, html } from "./page-frame.js";
import { ensureCsrf } from "./session-cookie.js";

// ---------------------------------------------------------------------------
// Requests and reports
// ---------------------------------------------------------------------------
export async function getRequests(c) {
  const client = c.get("client");
  const session = c.get("session");
  const family = c.get("family");
  const csrf = ensureCsrf(c);

  const [commands, devices] = await Promise.all([
    familyCommands(client, family.id),
    listDevices(client, family.id),
  ]);

  // Collected per device because the query is device-scoped; families are small, and a
  // family-wide view would be a second definition of "pending" to keep in step.
  const askGroups = await Promise.all(
    devices.map(async (d) => ({
      asks: (await pendingTimeRequests(client, d.id)).map((a) => ({ ...a, device_id: d.id })),
      apps: await deviceApps(client, d.id),
    })),
  );
  const asks = askGroups.flatMap((g) => g.asks);
  // "org.lineageos.jelly" is not an app name a parent can recognise.
  const appLabels = new Map(askGroups.flatMap((g) => g.apps).map((a) => [a.package_name, a.label]));

  return html(
    c,
    familyLayout(c, {
      title: "Requests",
      email: session.email,
      familyId: family.id,
      current: "requests",
      body: requestsPage({
        family, commands, devices, email: session.email, csrf, asks, appLabels,
        error: formErrorSentence(c.req.query("error")),
        notice: c.req.query("notice") ?? "",
      }),
    }),
  );
}

export async function getReports(c) {
  const client = c.get("client");
  const session = c.get("session");
  const family = c.get("family");
  const csrf = ensureCsrf(c);

  const devices = await listDevices(client, family.id);
  // The columns are `usage_buckets.local_date` values — dates on the phone's calendar,
  // not the server's. `toISOString().slice(0, 10)` is the UTC date, so at 16:02 Pacific
  // "today" was already tomorrow: the newest column asked for a day the phone had not
  // reported, the day it had reported fell off the table, and a working phone looked
  // silent. The axis now comes from the family's own zone, and its length from the
  // `?days=` the parent chose (7/14/30/90; anything else is the 7-day default).
  const days = parseWindowDays(c.req.query("days"));
  const dates = reportDates(days, familyTimezone(devices));

  /** @type {Map<string, Record<string, number>>} */
  const totals = new Map();
  for (const device of devices) {
    totals.set(device.id, await usageTotalsByDate(client, device.id, dates));
  }

  return html(
    c,
    familyLayout(c, {
      title: "Reports",
      email: session.email,
      familyId: family.id,
      current: "reports",
      body: reportsPage({ family, devices, totals, dates, days, email: session.email, csrf }),
    }),
  );
}
