// @ts-check
// Health, theme and the demo.

import { publicBaseUrl } from "../auth.js";
import { config } from "../env.js";
import { t } from "../i18n/index.js";
import { LOCALE_COOKIE, USER_LOCALES, matchLocale } from "../i18n/locale.js";
import { healthDetailAllowed, publicHealth } from "../lib/http-security.js";
import { metrics, readBackupStatus, readOpsStatus } from "../lib/metrics.js";
import { themeBackTarget } from "../lib/portal-controls.js";
import { DEMO, devicePage, layout, preferencesPage, statsPage } from "../views.js";
import { THEMES, html } from "./page-frame.js";
import { loadSession } from "./session-cookie.js";
import { setCookie } from "hono/cookie";

/**
 * The loopback guard /health/detail and /metrics share: a real loopback peer, no
 * proxy headers, or the bearer token. A tunnel connection arrives from loopback too,
 * which is why `CF-Connecting-IP` is refused rather than trusted.
 * @param {import("hono").Context} c
 */
function loopbackAllowed(c) {
  return healthDetailAllowed({
    remoteIp: c.env?.incoming?.socket?.remoteAddress ?? null,
    cfConnectingIp: c.req.header("cf-connecting-ip") ?? null,
    xForwardedFor: c.req.header("x-forwarded-for") ?? null,
    xRealIp: c.req.header("x-real-ip") ?? null,
    forwarded: c.req.header("forwarded") ?? null,
    xForwardedHost: c.req.header("x-forwarded-host") ?? null,
    xForwardedProto: c.req.header("x-forwarded-proto") ?? null,
  });
}

export async function getHealth(c) {
  if (!loopbackAllowed(c)) return c.json({ error: "not_found" }, 404);
  const res = await fetch(`${config.supabaseUrl}/auth/v1/health`, {
    headers: { apikey: config.anonKey },
    signal: AbortSignal.timeout(3000),
  }).catch(() => null);
  // Build and deployment details moved to /health/detail: an unauthenticated
  // scanner has no reason to learn this process's commit or database hostname.
  return c.json(publicHealth(res?.ok ?? false), res?.ok ? 200 : 503);
}

export async function getHealthDetail(c) {
  if (!loopbackAllowed(c)) return c.json({ error: "not_found" }, 404);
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
 * OpenMetrics for a local scraper. Same guard as /health/detail: the deployment's
 * route mix, latency and backup age are operational facts, not public ones.
 * @param {import("hono").Context} c
 */
export async function getMetrics(c) {
  if (!loopbackAllowed(c)) return c.json({ error: "not_found" }, 404);

  const started = process.hrtime.bigint();
  const res = await fetch(`${config.supabaseUrl}/auth/v1/health`, {
    headers: { apikey: config.anonKey },
    signal: AbortSignal.timeout(3000),
  }).catch(() => null);
  metrics.recordSupabase({
    up: Boolean(res?.ok),
    rttSeconds: Number(process.hrtime.bigint() - started) / 1e9,
  });
  metrics.recordBackup(readBackupStatus(config.backupStatusPath));
  metrics.recordOps(readOpsStatus(config.opsStatusPath));

  return c.body(metrics.render(), 200, {
    "Content-Type": "application/openmetrics-text; version=1.0.0; charset=utf-8",
    "Cache-Control": "no-store",
  });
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
    // `HttpOnly` and `Secure` like every other cookie this portal sets. The value is read by
    // the server on the next request (`resolveTheme`) and echoed by nothing — a cookie that
    // page JavaScript can read for no reason is a cookie page JavaScript can *write* for no
    // reason, and a theme is not worth a second input on what a page looks like.
    setCookie(c, "pd_theme", wanted, {
      path: "/",
      maxAge: 60 * 60 * 24 * 365,
      sameSite: "Lax",
      httpOnly: true,
      secure: config.secureCookies,
    });
  }
  return c.redirect(target, 303);
}

/**
 * The language switcher's destination: store the reader's choice, then return them to the
 * page they were on.
 *
 * A GET, like the theme links: this stores a preference, not a fact, and a prefetcher that
 * flips it is harmless where one that ended a session was not. Only the locales people may
 * choose are accepted — `en-XA` and `ar-XB` are pseudo-locales used by the verification
 * gates, and offering one as a preference would leave a reader with accented English and no
 * way to understand why. The return path is validated by the same helper the theme link
 * uses, so `?back=https://elsewhere` cannot turn this into an open redirect.
 */
/** @param {import("hono").Context} c */
export function getLanguage(c) {
  const wanted = matchLocale(c.req.query("set") ?? "");
  const target = themeBackTarget({
    back: String(c.req.query("back") ?? ""),
    referer: c.req.header("referer") ?? "",
    baseUrl: publicBaseUrl(c.req.raw),
  });
  // The switcher is a form on every page; a return target of `/language` would redirect
  // to itself forever, so it falls back to the portal home.
  const back = target.split(/[?#]/, 1)[0] === "/language" ? "/" : target;

  if (wanted && USER_LOCALES.includes(wanted)) {
    setCookie(c, LOCALE_COOKIE, wanted, {
      path: "/",
      maxAge: 60 * 60 * 24 * 365,
      sameSite: "Lax",
      httpOnly: true,
      secure: config.secureCookies,
    });
  }
  return c.redirect(back, 303);
}

/**
 * Dedicated display preferences page: language and colour theme.
 *
 * Public on purpose: visitors on `/demo` and `/sign-in` need language and high-contrast
 * options just as much as signed-in parents. When a session is present, the header keeps
 * the parent's navigation and sign-out control.
 *
 * @param {import("hono").Context} c
 */
export async function getPreferences(c) {
  let session = null;
  try {
    session = await loadSession(c);
  } catch {
    session = null;
  }
  const candidate = themeBackTarget({
    back: String(c.req.query("back") ?? ""),
    referer: c.req.header("referer") ?? "",
    baseUrl: publicBaseUrl(c.req.raw),
  });
  const candidatePath = candidate.split(/[?#]/, 1)[0];
  const back =
    candidatePath === "/preferences" || candidatePath === "/language" || candidatePath === "/theme"
      ? "/"
      : candidate;

  return html(
    c,
    layout({
      title: t("preferences.title"),
      email: session?.email ?? "",
      current: "preferences",
      body: preferencesPage({
        theme: c.get("theme") ?? "system",
        back,
      }),
    }),
  );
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
