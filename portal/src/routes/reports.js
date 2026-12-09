// @ts-check
// Requests waiting for an answer, and the usage reports.

import { config } from "../env.js";
import { familyTimezone, parseWindowDays, reportDates } from "../lib/format.js";
import { formErrorPath } from "../lib/portal-controls.js";
import {
  acknowledgeAlert,
  familyAlerts,
  familyCommands,
  familyDailySummaries,
  deviceApps,
  latestContext,
  listDevices,
  pendingTimeRequests,
  usageTotalsByDate,
} from "../lib/queries.js";
import { FLASH_KEYS, flashPath } from "../lib/ux-helpers.js";
import { formErrorSentence, reportsPage, requestsPage } from "../views.js";
import { formValue } from "./form-values.js";
import { familyLayout, html } from "./page-frame.js";
import { ensureCsrf } from "./session-cookie.js";
import { getCookie } from "hono/cookie";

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

/**
 * The per-date totals the reports table has always taken, derived from the summarized
 * days.
 *
 * A degraded day is left out rather than entered as zero: the table's own rule is that an
 * absent cell means "no report", and a zero is a claim the phone did not make.
 *
 * @param {any} deviceDays one entry from `rpc_family_daily_summaries_v1` → `devices`
 * @returns {Record<string, number>}
 */
export function totalsFromSummary(deviceDays) {
  /** @type {Record<string, number>} */
  const totals = {};
  for (const day of deviceDays?.days ?? []) {
    if (day?.completeness === "degraded") continue;
    totals[String(day.local_date)] = Number(day.total_foreground_seconds ?? 0);
  }
  return totals;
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

  // The summarized days, once for the whole family. A failure is not fatal: an older
  // server without the RPC, or one bad night, must still render a page from the buckets
  // this portal could read before summaries existed. What it must not do is show a blank
  // table and call it a quiet week.
  let summaryData = null;
  try {
    summaryData = await familyDailySummaries(client, family.id, days);
  } catch (error) {
    console.error("portal: daily summaries unavailable:", String(error));
  }

  // Alerts and context are courtesies beside the numbers: a failure costs their sections,
  // not the report.
  const [alertData, contexts] = await Promise.all([
    familyAlerts(client, family.id).catch((error) => {
      console.error("portal: alerts unavailable:", String(error));
      return { open: [], closed: [] };
    }),
    Promise.all(devices.map(async (d) => [d.id, await latestContext(client, d.id)])),
  ]);

  const summaries = new Map(
    (summaryData?.devices ?? []).map((d) => [String(d.device_id), d]),
  );

  /** @type {Map<string, Record<string, number>>} */
  const totals = new Map();
  for (const device of devices) {
    if (summaryData) {
      totals.set(device.id, totalsFromSummary(summaries.get(device.id)));
    } else {
      totals.set(device.id, await usageTotalsByDate(client, device.id, dates));
    }
  }

  return html(
    c,
    familyLayout(c, {
      title: "Reports",
      email: session.email,
      familyId: family.id,
      current: "reports",
      body: reportsPage({
        family,
        devices,
        totals,
        dates,
        days,
        email: session.email,
        csrf,
        summaries,
        alerts: alertData.open,
        closedAlerts: alertData.closed,
        contexts: new Map(contexts),
        error: formErrorSentence(c.req.query("error")),
        notice: c.req.query("notice") ?? "",
      }),
    }),
  );
}

/**
 * Acknowledge one alert.
 *
 * It comes back to the reports page, which is where the queue lives, with a sentence that
 * says what happened. Acknowledging is a record that a parent saw the alert; it changes
 * nothing on the phone, and the page says so beside the button.
 */
export async function postAlertAck(c) {
  const client = c.get("client");
  /** @type {any} */
  const family = c.get("family");
  const back = `/f/${family.id}/reports`;

  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    return c.redirect(formErrorPath(back, "alert-expired"), 303);
  }

  try {
    await acknowledgeAlert(client, String(c.req.param("alertId")));
  } catch (error) {
    console.error("portal: acknowledging an alert failed:", String(error));
    return c.redirect(formErrorPath(back, "alert-failed"), 303);
  }

  return c.redirect(flashPath(back, { notice: FLASH_KEYS.alertAcknowledged }), 303);
}
