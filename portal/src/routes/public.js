// @ts-check
// Health, theme and the demo.

import { publicBaseUrl } from "../auth.js";
import { config } from "../env.js";
import { healthDetailAllowed, publicHealth } from "../lib/http-security.js";
import { themeBackTarget } from "../lib/portal-controls.js";
import { DEMO, devicePage, layout, statsPage } from "../views.js";
import { THEMES, html } from "./page-frame.js";
import { setCookie } from "hono/cookie";

export async function getHealth(c) {
  const res = await fetch(`${config.supabaseUrl}/auth/v1/health`, {
    headers: { apikey: config.anonKey },
    signal: AbortSignal.timeout(3000),
  }).catch(() => null);
  // Build and deployment details moved to /health/detail: an unauthenticated
  // scanner has no reason to learn this process's commit or database hostname.
  return c.json(publicHealth(res?.ok ?? false), res?.ok ? 200 : 503);
}

export async function getHealthDetail(c) {
  const allowed = healthDetailAllowed({
    remoteIp: c.env?.incoming?.socket?.remoteAddress ?? null,
    cfConnectingIp: c.req.header("cf-connecting-ip") ?? null,
    authorization: c.req.header("authorization") ?? null,
    token: process.env.PORTAL_HEALTH_TOKEN ?? "",
  });
  if (!allowed) return c.json({ error: "not_found" }, 404);
  const res = await fetch(`${config.supabaseUrl}/auth/v1/health`, {
    headers: { apikey: config.anonKey },
    signal: AbortSignal.timeout(3000),
  }).catch(() => null);
  return c.json(
    {
      status: res?.ok ? "ok" : "degraded",
      version: config.version,
      commit: config.commit,
      started_at: config.startedAt.toISOString(),
      uptime_seconds: Math.round(process.uptime()),
      supabase: res?.status ?? 0,
      target: (() => {
        try {
          return new URL(config.supabaseUrl).hostname;
        } catch {
          return "invalid";
        }
      })(),
    },
    res?.ok ? 200 : 503,
  );
}

/**
 * Theme switching is a link, not a form: it changes nothing but a cookie, and a
 * POST would need CSRF protection for a cosmetic preference.
 *
 * The links carry no `back` — the layout renders them on every page and does not know
 * the path — so the return address comes from `Referer`, and only after it is proven to
 * be a page on this portal. An unvalidated referer here would be an open redirect handed
 * to anyone who can put a link in front of a parent.
 */
export function getTheme(c) {
  const wanted = String(c.req.query("set") ?? "system");
  const target = themeBackTarget({
    back: String(c.req.query("back") ?? ""),
    referer: c.req.header("referer") ?? "",
    baseUrl: publicBaseUrl(c.req.raw),
  });

  if (THEMES.has(wanted)) {
    setCookie(c, "pd_theme", wanted, { path: "/", maxAge: 60 * 60 * 24 * 365, sameSite: "Lax" });
  }
  return c.redirect(target, 303);
}

export function getDemo(c) {
  return html(
    c,
    layout({
      title: "Demo",
      // Invented names and numbers in a search result would look like a page about a real
      // child. This one is for a parent deciding whether to install anything at all.
      noindex: true,
      body: `<div class="notice" role="note">
  <p><strong>A demo with invented data.</strong></p>
  <p>Everything on this page is illustrative — the household, the phone, the apps and every
  number. Nothing here is recorded, nothing here is written anywhere, and no account is
  involved. In your own family these controls would work:
  <a href="/sign-in">sign in and set one up</a>.</p>
</div>
${devicePage({
        device: DEMO.device,
        policy: { current_revision: 3, state: "active" },
        revision: { body: { rules: { apps: [{ package: "com.example.chat", daily_budget_seconds: 3600 }] } } },
        usageRows: DEMO.top_apps.map((a) => ({ package_name: a.package, foreground_seconds: a.seconds })),
        commands: [],
        family: DEMO.family,
        email: "",
        csrf: "",
        readOnly: true,
        location: {
          available: true, latitude: 39.53, longitude: -119.81, accuracy_m: 14,
          provider: "gps", precision: "coarse", observed_at: new Date(Date.now() - 20 * 60 * 1000).toISOString(),
        },
        demo: true,
      })}
${statsPage({ device: DEMO.device, stats: {
        daily: DEMO.days, mix: DEMO.mix, top_apps: DEMO.top_apps, health: DEMO.health,
        timezone: DEMO.device.timezone,
      }, family: DEMO.family, email: "", days: 5, demo: true, screenTime: DEMO.screenTime })}`,
    }),
  );
}
