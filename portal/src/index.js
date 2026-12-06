// @ts-check
// Parent portal (§13.10). Hono with server-rendered HTML, one process, no
// client framework. Every mutation goes through the same RPC the app uses, so
// the portal is a second client of one API rather than a privileged back door.

import { Hono } from "hono";
import { readFileSync } from "node:fs";
import { randomUUID } from "node:crypto";
import { serve } from "@hono/node-server";
import { getCookie, setCookie, deleteCookie } from "hono/cookie";

import { config, assertConfigured } from "./env.js";
import { healthDetailAllowed, publicHealth, securityHeaders } from "./lib/http-security.js";
import {
  clientFor,
  signInWithPasswordDev,
  cookieAttributes,
  encodeSession,
  newCsrfToken,
  readCookie,
  startPortalSession,
  touchPortalSession,
  endPortalSession,
  readSessionCookie,
  refreshSession,
  sessionExpired,
  safeReturnPath,
  RETURN_TO_COOKIE,
} from "./session.js";
import {
  familyCommands,
  getDevice,
  activityFeed,
  allEvents,
  appDigest,
  deviceStats,
  deviceUsage,
  createRestoreCode,
  requestManualSync,
  searchEvents,
  capturePolicy,
  deviceApps,
  deviceCapabilities,
  latestAcknowledgement,
  latestGuardEvent,
  latestLocation,
  notificationDigest,
  pendingAsksCount,
  pendingTimeRequests,
  getFamily,
  getPolicy,
  homeStatus,
  setHome,
  clearHome,
  latestRevision,
  latestUsageDate,
  listDevices,
  listFamilies,
  recentCommands,
  usageForDate,
  usagePackages,
  usageTotalsByDate,
} from "./lib/queries.js";
import { describeQuery, parseQuery, zeroResultRecovery } from "./lib/search.js";
import { PORTAL_AUTH_JS, PORTAL_REFRESH_JS } from "./assets.js";
import {
  exchangeCode,
  googleAuthorizeUrl,
  publicBaseUrl,
  startMagicLink,
  userFromAccessToken,
  verifyTokenHash,
} from "./auth.js";
import { buildManifest, exportFileName, toCsvFile, toJson } from "./lib/export.js";
import { DEMO } from "./views.js";
import { embed, embedderAvailable, embedSettings, toVectorLiteral } from "./lib/embed.js";
import {
  deviceTimezone,
  familyTimezone,
  parsePageParam,
  parseWindowDays,
  reportDates,
  todayInLocalZone,
} from "./lib/format.js";
import { familyChooserPage } from "./lib/family-chooser.js";
import { magicLinkFailure, callbackErrorKey } from "./lib/magic-link.js";
import {
  CONTROL_COOKIE_TTL_SECONDS,
  DANGER_FALLBACK_WORDS,
  dangerConfirmationName,
  INVITE_CREATED_COOKIE,
  RESTORE_CODE_COOKIE,
  decodeInviteCreated,
  decodeRestoreCode,
  encodeInviteCreated,
  encodeRestoreCode,
  formErrorPath,
  inviteCreatedPath,
  inviteLink,
  inviteToken,
  pauseTtlSeconds,
  restoreCodePath,
  sessionId,
  themeBackTarget,
  typedConfirmationMatches,
  UNENROLL_CONFIRMATION,
} from "./lib/portal-controls.js";
import { signInFlash } from "./lib/sign-in-flash.js";
import { FLASH_KEYS, flashPath, timeRequestReturnTarget } from "./lib/ux-helpers.js";
import { loadPasskeys } from "./lib/passkeys.js";
import { mailLooksBroken, recordMailFailure, recordMailSuccess } from "./lib/mailHealth.js";
import { topApps } from "./lib/usage.js";
import { requestPolicySignature } from "./lib/policy-signing.js";
import {
  policyProblemsSentence,
  policySignFailureMessage,
  readCaptureIntervals,
  readLocationInterval,
} from "./lib/policy-errors.js";
import {
  BEDTIME_WINDOW,
  editorRequiredCategories,
  managedDevicePolicyFromEditorFields,
  readAppBudget,
  readDailyWindow,
} from "./lib/policy-editor.js";
import {
  CSS,
  devicePage,
  deviceLiveFragment,
  statsPage,
  diaryPage,
  errorPage,
  formErrorSentence,
  layout,
  noFamilyPage,
  overviewPage,
  pairingPanel,
  sessionsPage,
  invitePanel,
  joinPage,
  startPage,
  policyPage,
  advancedPolicyPage,
  requestsPage,
  reportsPage,
  fragmentCallbackPage,
  accountPage,
  deviceOwnerPage,
  managedPhonePage,
  familyUnavailablePage,
  familyStateNotice,
  passkeysPage,
  signInPage,
  signOutForm,
  signOutPage,
  SIGN_OUT_SLOT,
  notFoundPage,
  serverErrorPage,
} from "./views.js";

assertConfigured();

const app = new Hono();

// ---------------------------------------------------------------------------
// Security headers (§13.10): no third-party scripts, no framing, no caching of
// documents. Assets keep their own long cache header.
// ---------------------------------------------------------------------------
app.use("*", async (c, next) => {
  await next();
  for (const [name, value] of Object.entries(securityHeaders({
    secureCookies: config.secureCookies,
    supabaseUrl: config.supabaseUrl,
  }))) c.header(name, value);
  if (!c.req.path.startsWith("/assets/")) c.header("Cache-Control", "no-store");
});

/** @param {any} c */
function html(c, body, status = 200) {
  const theme = c.get("theme") ?? "system";
  // Painted here rather than passed to every layout() call: there are two dozen of
  // them, and one that forgot would be a page that ignores the setting.
  const painted =
    theme === "system" ? body : body.replace('<html lang="en">', `<html lang="en" class="theme-${theme}">`);
  // Same reason, for the sign-out form: layout() cannot mint a token, and every one of
  // those layout() calls would have to pass one. A replacement function, not a string,
  // so a token containing "$" can never be read as a substitution pattern.
  const signed =
    painted.includes(SIGN_OUT_SLOT)
      ? painted.replace(SIGN_OUT_SLOT, () => signOutForm(ensureCsrf(c)))
      : painted;
  return c.html(signed, status);
}

/**
 * The frame for a page inside a family: `layout()`, plus the number of asks waiting.
 *
 * The count is read from the request rather than passed by each of the twenty-odd
 * family routes. It belongs to the frame — the same badge appears on every one of them —
 * and the `/f/*` guard has already asked the database once for the whole family, so a
 * route that passed its own would be a route that could disagree with the page beside it.
 * A route that used `layout()` directly would be a page where a waiting child is
 * invisible, which is the defect this badge exists to fix; the header test enforces that
 * no family route does.
 *
 * @param {any} c
 * @param {any} opts
 */
function familyLayout(c, opts) {
  return layout({ ...opts, pendingAsksCount: c.get("pendingAsksCount") ?? 0 });
}

// Read once: the browser needs a client to run WebAuthn, and serving it from our
// own origin keeps a page about a child's activity free of third-party scripts.
const SUPABASE_UMD = readFileSync(
  new URL("../node_modules/@supabase/supabase-js/dist/umd/supabase.js", import.meta.url),
  "utf8",
);

// The themes a `pd_theme` cookie may name. `hc-light` and `hc-dark` are the two the
// stylesheet declares beside the three that were here first; a value outside this set
// falls back to `system`, so a stale or hand-edited cookie can never paint a class the
// stylesheet does not define.
const THEMES = new Set(["system", "light", "dark", "oled", "hc-light", "hc-dark"]);

/**
 * Ensures a CSRF cookie exists and returns its value.
 * @param {any} c
 * @returns {string}
 */
function ensureCsrf(c) {
  /** @type {string} */
  let token = getCookie(c, config.csrfCookie) ?? "";
  if (!token) {
    token = newCsrfToken();
    setCookie(c, config.csrfCookie, token, {
      httpOnly: false, // double-submit: the form must echo it, so the page needs it
      sameSite: "Lax",
      path: "/",
      secure: config.secureCookies,
      maxAge: 60 * 60 * 12,
    });
  }
  return token;
}

/**
 * Whether to offer email sign-in right now: `on` always, `off` never, `auto` until the
 * mailer has answered 429. Auto exists because Supabase exposes no way to ask whether
 * SMTP is configured, and an operator should not have to remember a switch.
 */
function emailSignInOffered() {
  const mode = config.emailSignInMode;
  if (mode === "on") return true;
  if (mode === "off") return false;
  return !mailLooksBroken();
}

/**
 * Sends this browser to sign in, remembering the page it was trying to reach.
 *
 * Every signed-out redirect goes through here rather than spelling out
 * `c.redirect("/sign-in", 303)`: a bookmark to a device page or a link to a report used
 * to sign a parent in and then drop her on `/`, where the page she wanted is not. The
 * path is parked in `pd_return_to` for ten minutes — long enough to read an email, short
 * enough that a stale cookie cannot ambush next month's sign-in — and only
 * `safeReturnPath` may write it, so a crafted URL cannot turn sign-in into an open
 * redirect.
 *
 * @param {any} c
 */
function signInRedirect(c) {
  const url = new URL(c.req.url);
  // Only a GET names a page that can be reopened. A POST to /start/join has no page to
  // return to, and redirecting there would replay a form — or 404, because it is a POST.
  const target = c.req.method === "GET" ? safeReturnPath(`${url.pathname}${url.search}`) : "";
  // "/" is where sign-in lands anyway; a cookie for it would only be noise.
  if (target && target !== "/") {
    // The cookie serializer encodes the value and the reader decodes it, so this is the
    // path itself — encoding it here would be encoded a second time on the wire.
    setCookie(c, RETURN_TO_COOKIE, target, {
      httpOnly: true,
      sameSite: "Lax",
      path: "/",
      secure: config.secureCookies,
      maxAge: 600,
    });
  }
  return c.redirect("/sign-in", 303);
}

/**
 * Reads and clears the page remembered by `signInRedirect`, for use after a successful
 * sign-in. Always answers with somewhere to go: "/" when nothing was remembered, the
 * value was not a safe path, or it is still sitting there after being consumed once.
 *
 * @param {any} c
 * @returns {string}
 */
function consumeReturnTo(c) {
  const stored = getCookie(c, RETURN_TO_COOKIE) ?? "";
  if (stored) deleteCookie(c, RETURN_TO_COOKIE, { path: "/" });
  // getCookie has already decoded the value; `safeReturnPath` decides what it is worth.
  return safeReturnPath(stored) || "/";
}

/** @param {any} c @param {string} name */
function formValue(c, name) {
  const body = c.get("formBody");
  return body?.get(name) ?? "";
}

// Parse urlencoded bodies for POSTs, without pulling in a body parser dependency.
app.use("*", async (c, next) => {
  if (c.req.method === "POST") {
    const type = c.req.header("content-type") ?? "";
    if (type.includes("application/x-www-form-urlencoded")) {
      const text = await c.req.text();
      c.set("formBody", new URLSearchParams(text));
    }
  }
  await next();
});

/**
 * JSON with object keys sorted, so two structurally equal policies compare equal
 * regardless of the order the editor happened to build them in.
 *
 * @param {any} value
 * @returns {string}
 */
function stableStringify(value) {
  if (value === null || typeof value !== "object") return JSON.stringify(value);
  if (Array.isArray(value)) return `[${value.map(stableStringify).join(",")}]`;
  const keys = Object.keys(value).sort();
  return `{${keys.map((k) => `${JSON.stringify(k)}:${stableStringify(value[k])}`).join(",")}}`;
}

/**
 * Issues the session cookie for a freshly signed-in person, after minting the
 * server-side record the cookie will name. Every sign-in path goes through here — the
 * three unrelated ways in (magic link, Google, passkey) each had their own setCookie
 * call, so a session row added to one of them would have silently not existed for the
 * others.
 */
async function issueSessionCookie(c, session) {
  const userAgent = c.req.header("user-agent") ?? "";
  const started = session.sid ? { session } : await startPortalSession(session, userAgent);
  if (started.error) {
    // A portal that cannot record the session must not hand out an unrevocable cookie;
    // say so once, on the sign-in page, rather than failing later at an odd moment.
    throw new Error(`session start failed: ${started.error}`);
  }
  setCookie(c, config.cookieName, encodeSession(started.session), cookieAttributes(started.session));

  // One person, one account. A parent who first signed in by email and then "made it
  // easier" with Google gets a second auth user, lands on an empty portal and thinks the
  // diary is gone — the family is still attached to the first row. This moves it over.
  // Best-effort: a failure here must never block a sign-in that already succeeded.
  try {
    const client = clientFor(started.session);
    const { data, error } = await client.rpc("rpc_claim_same_email_v1");
    if (error) {
      console.warn("claim-same-email failed:", error.message);
    } else if (data?.linked) {
      console.info(`claim-same-email: moved ${data.moved} membership(s) from ${data.from}`);
    }
  } catch (error) {
    console.warn("claim-same-email threw:", error?.message ?? error);
  }

  return started.session;
}

/** Loads and refreshes the session, or returns null. */
async function loadSession(c) {
  let session = readSessionCookie(c.req.raw);
  if (!session) return null;
  if (sessionExpired(session)) {
    const refreshed = await refreshSession(session.refresh_token);
    // An explicit refusal ends the session here. A server that did not answer does not:
    // the cookie is neither new nor proven dead, and signing a parent out over an auth
    // blip is the failure this whole module is written to avoid. Leave it alone and let
    // the next request try the refresh again.
    if (refreshed.status === "refused") {
      deleteCookie(c, config.cookieName, { path: "/" });
      return null;
    }
    if (refreshed.status === "unreachable") return session;
    session = refreshed.session;
    setCookie(c, config.cookieName, encodeSession(session), cookieAttributes(session));
  }
  // The cookie names a row; the row decides. An explicit refusal (revoked, expired,
  // idle, not yours) ends the session here and leaves a sentence for the sign-in page.
  if (!session.sid) {
    // A cookie issued before portal_sessions existed: upgrade it rather than signing
    // everyone out at deploy. If the upgrade fails, the request fails open below.
    const started = await startPortalSession(session, c.req.header("user-agent") ?? "").catch(() => null);
    if (started?.session?.sid) {
      session = started.session;
      setCookie(c, config.cookieName, encodeSession(session), cookieAttributes(session));
    }
  } else {
    const check = await touchPortalSession(session);
    if (!check.ok) {
      await endPortalSession(session);
      deleteCookie(c, config.cookieName, { path: "/" });
      setCookie(c, "pd_signed_out", check.reason ?? "expired", {
        httpOnly: true, sameSite: "Lax", path: "/", secure: config.secureCookies, maxAge: 120,
      });
      return null;
    }
  }
  return session;
}

// ---------------------------------------------------------------------------
// Static asset and health
// ---------------------------------------------------------------------------
app.get("/assets/portal.css", (c) => {
  c.header("Content-Type", "text/css; charset=utf-8");
  // Not `immutable`: this URL has no content hash, so a year-long immutable cache means
  // a returning parent keeps the old stylesheet forever and every CSS change is dead on
  // arrival. Revalidating costs one 304 and is the only correct answer without
  // fingerprinting the filename.
  c.header("Cache-Control", "no-cache");
  return c.body(CSS);
});

/** @param {string} name */
const publicFile = (name) => readFileSync(new URL(`../public/${name}`, import.meta.url));
const FAVICON = publicFile("favicon.svg");
const MANIFEST = publicFile("manifest.webmanifest");
const STATIC_ICONS = new Map([
  ["/favicon.ico", { body: publicFile("favicon.ico"), type: "image/x-icon" }],
  ["/apple-touch-icon.png", { body: publicFile("apple-touch-icon.png"), type: "image/png" }],
  ["/icon-192.png", { body: publicFile("icon-192.png"), type: "image/png" }],
  ["/icon-512.png", { body: publicFile("icon-512.png"), type: "image/png" }],
  ["/icon-512-maskable.png", { body: publicFile("icon-512-maskable.png"), type: "image/png" }],
]);

app.get("/favicon.svg", (c) => {
  c.header("Content-Type", "image/svg+xml; charset=utf-8");
  c.header("Cache-Control", "public, max-age=86400");
  return c.body(FAVICON);
});

app.get("/manifest.webmanifest", (c) => {
  c.header("Content-Type", "application/manifest+json; charset=utf-8");
  c.header("Cache-Control", "public, max-age=3600");
  return c.body(MANIFEST);
});

for (const [path, asset] of STATIC_ICONS) {
  app.get(path, (c) => {
    c.header("Content-Type", asset.type);
    c.header("Cache-Control", "public, max-age=86400");
    return c.body(asset.body);
  });
}

app.get("/health", async (c) => {
  const res = await fetch(`${config.supabaseUrl}/auth/v1/health`, {
    headers: { apikey: config.anonKey },
    signal: AbortSignal.timeout(3000),
  }).catch(() => null);
  // Build and deployment details moved to /health/detail: an unauthenticated
  // scanner has no reason to learn this process's commit or database hostname.
  return c.json(publicHealth(res?.ok ?? false), res?.ok ? 200 : 503);
});

app.get("/health/detail", async (c) => {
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
});

// ---------------------------------------------------------------------------
// Authentication
// ---------------------------------------------------------------------------
app.use("*", async (c, next) => {
  const chosen = getCookie(c, "pd_theme");
  c.set("theme", THEMES.has(chosen) ? chosen : "system");
  await next();
});

/**
 * Theme switching is a link, not a form: it changes nothing but a cookie, and a
 * POST would need CSRF protection for a cosmetic preference.
 *
 * The links carry no `back` — the layout renders them on every page and does not know
 * the path — so the return address comes from `Referer`, and only after it is proven to
 * be a page on this portal. An unvalidated referer here would be an open redirect handed
 * to anyone who can put a link in front of a parent.
 */
app.get("/theme", (c) => {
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
});

app.get("/demo", (c) => {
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
});

// ---------------------------------------------------------------------------
// First run: start a family, or join one
//
// The backend has always had rpc_create_family_v1 / rpc_accept_invite_v1; nothing
// called them. A signed-in account with no family was told to "create one from the
// app" — the app is on the child's phone — and offered no control at all. These two
// routes are that missing door, with the choice stated plainly rather than inferred.
// ---------------------------------------------------------------------------

/** Turns an invite failure into a sentence a parent can act on. */
function inviteErrorSentence(error) {
  const code = String(error?.code ?? "");
  const message = String(error?.message ?? "");
  if (code === "PT410" || message === "EXPIRED") {
    return "That invite has expired. Ask for a fresh one — they last seven days.";
  }
  if (code === "PT409" || message === "CONFLICT_STATE") {
    return "That invite has already been used, or you are already in that family.";
  }
  if (code === "PT404" || message === "NOT_FOUND") {
    return "That invite was not recognised. Check you pasted all of it, and ask for a new link if it still fails.";
  }
  return "That invite could not be accepted. Ask for a new link.";
}

// The sentences a redirect can carry (`?error=` and `?notice=`) live in views.js:
// `index.js` starts a server at import time, so anything a test needs to read has to be
// in a module that can be imported.

app.get("/start", async (c) => {
  const session = await loadSession(c);
  if (!session) return signInRedirect(c);

  const client = clientFor(session);
  const families = await listFamilies(client);
  if (families.length === 1) return c.redirect(`/f/${families[0].id}`, 303);
  if (families.length > 1) return c.redirect("/", 303);

  // A clicked invite link parks its token here until the new parent signs in.
  const pendingToken = getCookie(c, "pd_invite") ?? "";

  return html(
    c,
    layout({
      title: "Set up Phone Diary",
      email: session.email,
      body: startPage({
        csrf: ensureCsrf(c),
        pendingToken,
        error: formErrorSentence(c.req.query("error")),
      }),
    }),
  );
});

app.post("/start/family", async (c) => {
  const session = await loadSession(c);
  if (!session) return signInRedirect(c);
  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    // A stale tab, not an attack: send it back to the form it was working in, with a
    // sentence, instead of a 400 page the browser will re-post on reload.
    return c.redirect(formErrorPath("/start"), 303);
  }

  const name = formValue(c, "name").trim();
  const { data, error } = await clientFor(session).rpc("rpc_create_family_v1", { p_name: name });
  if (error) {
    return html(
      c,
      layout({
        title: "Set up Phone Diary",
        email: session.email,
        body: startPage({
          csrf: ensureCsrf(c),
          error: "Give your household a name of 1 to 80 characters.",
        }),
      }),
      400,
    );
  }

  // created:false means this was a double submit; the redirect is the same either way,
  // which is the point — a second tap must not look like an error.
  return c.redirect(`/f/${data.family_id}?notice=${data.created ? "family-created" : "family-exists"}`, 303);
});

app.post("/start/join", async (c) => {
  const session = await loadSession(c);
  if (!session) return signInRedirect(c);
  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    return c.redirect(formErrorPath("/start"), 303);
  }

  // A pasted link is the common case; take the token off the end of it. An invite link
  // itself is also the only thing a parent can be handed, so a value that is not a token
  // is refused here rather than sent to the backend to fail obscurely.
  const raw = formValue(c, "token").trim();
  const token = inviteToken(raw);
  const client = clientFor(session);
  const { data, error } = token
    ? await client.rpc("rpc_accept_invite_v1", { p_token: token })
    : { data: null, error: { code: "PT404", message: "NOT_FOUND" } };

  if (error) {
    // An account with a family of its own never sees /start again, so its failure has to
    // be shown on the page it came from — otherwise the invite is refused by a page it
    // was never on.
    const families = await listFamilies(client);
    const message = inviteErrorSentence(error);
    const body = families.length > 0
      ? joinPage({ csrf: ensureCsrf(c), token: raw, email: session.email ?? "", error: message })
      : startPage({ csrf: ensureCsrf(c), error: message, pendingToken: raw });
    return html(
      c,
      layout({
        title: families.length > 0 ? "Join a family" : "Set up Phone Diary",
        email: session.email,
        body,
      }),
      400,
    );
  }

  deleteCookie(c, "pd_invite", { path: "/" });
  return c.redirect(`/f/${data.family_id}?notice=joined`, 303);
});

// The invite arrives as a link. Park it, sign in, then /start offers it prefilled —
// so a parent who has no account yet does not lose the token at the sign-in wall.
app.get("/join/:token", async (c) => {
  const token = inviteToken(c.req.param("token"));
  if (!token) {
    return html(
      c,
      layout({
        title: "Invite link",
        body: errorPage({
          message:
            "That invite link is not complete. Ask for a new one — or paste the whole link into the join form.",
        }),
      }),
      400,
    );
  }

  setCookie(c, "pd_invite", token, {
    httpOnly: true,
    sameSite: "Lax",
    path: "/",
    secure: config.secureCookies,
    maxAge: 60 * 60 * 24,
  });
  const session = await loadSession(c);
  if (!session) return signInRedirect(c);

  // A parent who already belongs to a family is sent to that family by /start, so the
  // parked token was never offered again and the link looked like it did nothing. Ask
  // here instead; the button that joins is a POST, because a GET that adds an account to
  // another family is a link anyone can make a parent follow.
  const families = await listFamilies(clientFor(session));
  if (families.length > 0) {
    return html(
      c,
      layout({
        title: "Join a family",
        email: session.email,
        body: joinPage({ csrf: ensureCsrf(c), token, email: session.email ?? "" }),
      }),
    );
  }
  return c.redirect("/start", 303);
});

app.get("/sign-in", (c) => {
  const csrf = ensureCsrf(c);
  // A session ended by the server (revoked, idle, expired) leaves its reason in a
  // two-minute cookie; the sentence is written in `sign-in-flash.js` rather than in a
  // redirect parameter, so the page cannot be made to say anything by editing the URL.
  const signedOutReason = getCookie(c, "pd_signed_out") ?? "";
  if (signedOutReason) deleteCookie(c, "pd_signed_out", { path: "/" });

  // Both query keys are looked up in a static allowlist and an unknown one says nothing.
  // They are URL text: reflecting them would let a link someone else wrote put a sentence
  // of their choosing on the real sign-in page, and the provider's own error text
  // ("Email link is invalid or has expired") came through the same door.
  const flash = signInFlash({
    notice: String(c.req.query("notice") ?? ""),
    error: String(c.req.query("error") ?? ""),
    signedOut: signedOutReason,
  });

  return html(
    c,
    layout({
      title: "Sign in",
      body: signInPage({
        csrf,
        error: flash.error,
        notice: flash.notice,
        passwordLogin: config.devPasswordLogin,
        emailSignIn: emailSignInOffered(),
      }),
    }),
  );
});

/**
 * Magic link. The response is deliberately identical whether or not the address
 * has an account: telling an anonymous visitor "no such user" turns this page into
 * a way to enumerate a family's parents.
 */
app.post("/auth/magic-link", async (c) => {
  const csrf = ensureCsrf(c);
  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    // Back to the form, not a 400 page: the token the next GET issues is the one the
    // retry needs, and a POST response that a reload repeats is a page to avoid.
    return c.redirect(formErrorPath("/sign-in"), 303);
  }

  if (!emailSignInOffered()) {
    // The route stays reachable so an old tab gets a sentence rather than a dead form.
    return html(
      c,
      layout({
        title: "Sign in",
        body: signInPage({
          csrf,
          emailSignIn: false,
          error: "This portal cannot send sign-in email yet. Use Continue with Google.",
        }),
      }),
      503,
    );
  }

  const email = String(formValue(c, "email")).trim();
  if (!email.includes("@")) {
    return html(c, layout({ title: "Sign in", body: signInPage({ csrf, error: "That does not look like an email address." }) }), 400);
  }

  const redirectTo = `${publicBaseUrl(c.req.raw)}/auth/callback`;
  const result = await startMagicLink(email, redirectTo);

  // A provider failure is worth surfacing (SMTP down is the common one); whether the
  // account exists is not.
  //
  // A rate limit is not a bad gateway. The hosted project's built-in SMTP allows only a
  // couple of messages an hour, and the old mapping turned that into a 502 — so
  // Cloudflare showed "Bad gateway" and the parent concluded the site was down. It is a
  // 429 with a sentence, and the sentence names the path that has no email in it.
  const failure = result.error ? magicLinkFailure(result.error) : null;
  const message = failure?.message ?? "";

  // Remember the verdict so the page itself stops offering the form: a parent should not
  // have to discover the mailer is broken by trying twice.
  if (failure?.status === 429) recordMailFailure();
  else if (!result.error) recordMailSuccess();

  return html(
    c,
    layout({
      title: "Sign in",
      body: signInPage({
        csrf,
        error: message,
        notice: result.error ? "" : "Check your email. The link signs you in on this device.",
      }),
    }),
    failure ? failure.status : 200,
  );
});

/**
 * Development-only password sign-in. Absent by default: the route does not exist
 * unless PORTAL_DEV_PASSWORD_LOGIN=1, so production has no password endpoint to
 * defend rather than one that is merely hidden.
 */
app.post("/sign-in", async (c) => {
  if (!config.devPasswordLogin) return c.notFound();

  const csrf = ensureCsrf(c);
  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    return c.redirect(formErrorPath("/sign-in"), 303);
  }

  const email = String(formValue(c, "email")).trim();
  const password = String(formValue(c, "password"));
  const result = await signInWithPasswordDev(email, password);
  if (!result.session) {
    return html(c, layout({ title: "Sign in", body: signInPage({ csrf, passwordLogin: true, error: result.error ?? "Sign-in failed" }) }), 401);
  }

  await issueSessionCookie(c, result.session);
  return c.redirect(consumeReturnTo(c), 303);
});

app.get("/auth/google", async (c) => {
  const redirectTo = `${publicBaseUrl(c.req.raw)}/auth/callback`;
  const result = await googleAuthorizeUrl(redirectTo);
  if (!result.url) {
    return html(
      c,
      layout({ title: "Sign in", body: signInPage({ csrf: ensureCsrf(c), error: `Google sign-in is not configured: ${result.error}` }) }),
      502,
    );
  }
  return c.redirect(result.url, 303);
});

/**
 * Both magic links and OAuth land here. A magic link carries a token hash (it is
 * opened in whatever browser read the mail); OAuth carries a PKCE code.
 */
app.get("/auth/callback", async (c) => {
  const code = String(c.req.query("code") ?? "");
  const tokenHash = String(c.req.query("token_hash") ?? "");
  const type = String(c.req.query("type") ?? "magiclink");
  const errorDescription = String(c.req.query("error_description") ?? c.req.query("error") ?? "");

  // The provider's sentence is logged, not forwarded: it is written for developers and it
  // can carry whatever the provider decided to include. The sign-in page is given a key
  // and reads the sentence it already owns.
  if (errorDescription) {
    console.warn("portal: sign-in callback refused:", errorDescription);
    return c.redirect(`/sign-in?error=${callbackErrorKey(errorDescription)}`, 303);
  }

  if (!code && !tokenHash) {
    // Implicit flow: the tokens are in the fragment, so hand the page to the
    // browser to post them back for verification.
    return html(
      c,
      layout({ title: "Signing in", body: fragmentCallbackPage({ csrf: ensureCsrf(c) }) }),
    );
  }

  const result = code ? await exchangeCode(code) : await verifyTokenHash(tokenHash, type);

  if (!result.session) {
    console.warn("portal: sign-in callback failed:", result.error ?? "");
    return c.redirect(`/sign-in?error=${callbackErrorKey(result.error) || "sign-in-failed"}`, 303);
  }

  await issueSessionCookie(c, result.session);
  // Back to the page that asked her to sign in, if it remembered one.
  return c.redirect(consumeReturnTo(c), 303);
});

/**
 * Turns browser-held tokens into our cookie. Used by passkey sign-in and by the
 * implicit-flow callback; both verify with getUser before anything is trusted.
 */
app.post("/auth/session", async (c) => {
  if (String(c.req.header("x-csrf") ?? "") !== getCookie(c, config.csrfCookie)) {
    return c.json({ error: "csrf" }, 400);
  }

  let body;
  try {
    body = await c.req.json();
  } catch {
    return c.json({ error: "invalid body" }, 400);
  }

  const accessToken = String(body?.access_token ?? "");
  const refreshToken = String(body?.refresh_token ?? "");
  if (!accessToken || !refreshToken) return c.json({ error: "tokens required" }, 400);

  const verified = await userFromAccessToken(accessToken);
  if (!verified.user) return c.json({ error: verified.error }, 401);

  const session = {
    access_token: accessToken,
    refresh_token: refreshToken,
    expires_at: Math.floor(Date.now() / 1000) + 3600,
    user: { id: verified.user.id, email: verified.user.email },
  };
  try {
    await issueSessionCookie(c, session);
  } catch (error) {
    return c.json({ error: String(error?.message ?? error) }, 503);
  }
  // The page navigates after this, so it needs the same destination the server-rendered
  // callback would have used. `consumeReturnTo` is the only source, and it only ever
  // returns a same-origin path.
  return c.json({ ok: true, next: consumeReturnTo(c) });
});

/** The signed-in session, handed to the browser only to register a new passkey. */
app.get("/auth/session/token", (c) => {
  const session = readSessionCookie(c.req.raw);
  if (!session?.access_token) return c.json({ error: "unauthenticated" }, 401);
  if (String(c.req.header("x-csrf") ?? "") !== getCookie(c, config.csrfCookie)) {
    return c.json({ error: "csrf" }, 400);
  }
  return c.json({ access_token: session.access_token, refresh_token: session.refresh_token });
});

app.get("/account/sessions", async (c) => {
  const session = await loadSession(c);
  if (!session) return signInRedirect(c);
  const client = clientFor(session);
  let sessionRows = [];
  let sessionsUnavailable = false;
  try {
    const { data, error } = await client.rpc("rpc_portal_sessions_v1");
    sessionsUnavailable = Boolean(error);
    sessionRows = data?.sessions ?? [];
  } catch (error) {
    console.error("portal: session list failed:", String(error));
    sessionsUnavailable = true;
  }
  return html(
    c,
    layout({
      title: "Where you are signed in",
      email: session.email,
      current: "sessions",
      body: sessionsPage({
        csrf: ensureCsrf(c),
        sessions: sessionRows,
        unavailable: sessionsUnavailable,
        error: formErrorSentence(c.req.query("error")),
        // A key, never a sentence: the words live in one allowlist in views.js, and a
        // URL is something anyone can write.
        notice: c.req.query("notice") ?? "",
        email: session.email,
        currentSessionId: session.sid,
        currentUserAgent: c.req.header("user-agent") ?? "",
      }),
    }),
  );
});

app.post("/account/sessions/end-all", async (c) => {
  const session = await loadSession(c);
  if (!session) return signInRedirect(c);
  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    // Nothing was ended. The list is the page to say so on, and it is one redirect away.
    return c.redirect(formErrorPath("/account/sessions"), 303);
  }
  await clientFor(session).rpc("rpc_portal_session_end_all_v1").catch(() => {});
  deleteCookie(c, config.cookieName, { path: "/" });
  return c.redirect("/sign-in?notice=signed-out-everywhere", 303);
});

/**
 * End every browser but this one.
 *
 * "Sign out everywhere" costs the browser the parent is reading the list in, so the action
 * they actually want when a laptop is left at work — end that, keep this — had no button:
 * keeping the session meant ending rows one at a time and guessing which browser was
 * which. The RPC takes this request's own session id as the one to keep, so the safe bulk
 * action cannot name a row that is not the caller's.
 */
app.post("/account/sessions/end-others", async (c) => {
  const session = await loadSession(c);
  if (!session) return signInRedirect(c);
  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    return c.redirect(formErrorPath("/account/sessions"), 303);
  }
  // Without a session id there is no "this one" to keep, and passing null would turn the
  // safe action into "sign out everywhere". A cookie that predates portal_sessions is
  // upgraded by loadSession, so this is a damaged-session branch, not the ordinary one.
  if (!session.sid) return c.redirect(formErrorPath("/account/sessions", "session-missing"), 303);

  const { data, error } = await clientFor(session).rpc("rpc_portal_session_end_others_v1", {
    p_session: session.sid,
  });
  if (error) {
    console.error("portal: end other sessions failed:", error.message, "sid=", session.sid);
    return c.redirect(formErrorPath("/account/sessions", "session-others-failed"), 303);
  }
  // The RPC reports how many rows it ended, so a stale page that has nothing left to end
  // says so instead of claiming to have signed out browsers that were already gone.
  const ended = Number(data?.ended ?? 0);
  return c.redirect(`/account/sessions?notice=${ended > 0 ? "sessions-ended" : "sessions-none"}`, 303);
});

/**
 * End one browser, from the list that names it.
 *
 * Before the row's own form existed, "sign out everywhere" was the only way to end a
 * session the parent could see and no longer control — a laptop left at work, a tablet a
 * child borrowed — so the safe action cost every browser including the one she was using.
 * The row's own form ends that one session and leaves the rest alone.
 *
 * The id is checked against the uuid shape before the RPC (a bad one would be a Postgres
 * cast error, not a refusal), and the browser this request is using has no form of its
 * own: a hand-made POST for it lands on the sign-out form, which revokes the row, the
 * tokens and the cookie in the order that matters rather than half of them.
 */
app.post("/account/sessions/:id/end", async (c) => {
  const session = await loadSession(c);
  if (!session) return signInRedirect(c);
  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    return c.redirect(formErrorPath("/account/sessions"), 303);
  }
  const id = sessionId(c.req.param("id"));
  if (!id) return c.redirect(formErrorPath("/account/sessions", "session-missing"), 303);
  if (id === session.sid) return c.redirect("/sign-out", 303);

  const { error } = await clientFor(session).rpc("rpc_portal_session_end_v1", { p_session: id });
  if (error) {
    console.error("portal: end session failed:", error.message, "sid=", id);
    return c.redirect(formErrorPath("/account/sessions", "session-failed"), 303);
  }
  return c.redirect("/account/sessions?notice=session-ended", 303);
});

// ---------------------------------------------------------------------------
// Account: which ways in this person has, and adding the missing one
// ---------------------------------------------------------------------------

app.get("/account", async (c) => {
  const session = await loadSession(c);
  if (!session) return signInRedirect(c);

  const client = clientFor(session);
  const { data } = await client.auth.getUser();
  const identities = data?.user?.identities ?? [];
  const providers = identities.map((i) => i.provider);

  let passkeys = 0;
  try {
    passkeys = (await client.auth.listPasskeys())?.data?.length ?? 0;
  } catch {
    passkeys = 0;
  }

  return html(
    c,
    layout({
      title: "Your account",
      email: session.email,
      current: "account",
      body: accountPage({
        email: session.email ?? "",
        providers,
        // An email identity is what makes a magic link work for this account; a Google
        // account has an address but not necessarily this credential.
        hasEmailIdentity: providers.includes("email"),
        passkeys,
        // Not "check your inbox": GoTrue accepts this call and, when the address is already
        // on the account, sends nothing — and the hosted mailer cannot send at all.
        notice:
          c.req.query("notice") === "email-sent"
            ? "Requested. If a confirmation message arrives, click its link to finish."
            : "",
        // The browser holding this request: /account is where a parent checks that the
        // machine in front of her is the one signed in.
        currentUserAgent: c.req.header("user-agent") ?? "",
      }),
    }),
  );
});

app.get("/account/passkeys", async (c) => {
  const session = await loadSession(c);
  if (!session) return signInRedirect(c);

  const client = clientFor(session);
  const { passkeys, unavailable } = await loadPasskeys(client, session);
  return html(
    c,
    layout({
      title: "Your account",
      email: session.email,
      current: "passkeys",
      body: passkeysPage({ csrf: ensureCsrf(c), email: session.email, passkeys, unavailable }),
    }),
  );
});

// Vendored from our own dependencies: a page that shows a child's activity must
// not load a script from someone else's server.
// Same-origin auth glue for CSP-restricted pages (no inline scripts allowed).
app.get("/assets/portal-auth.js", (c) => {
  c.header("content-type", "text/javascript; charset=utf-8");
  c.header("cache-control", "no-store");
  return c.body(PORTAL_AUTH_JS);
});

app.get("/assets/device-refresh.js", (c) => {
  c.header("content-type", "text/javascript; charset=utf-8");
  c.header("cache-control", "no-store");
  return c.body(PORTAL_REFRESH_JS);
});

app.get("/assets/supabase.js", (c) => {
  c.header("content-type", "text/javascript; charset=utf-8");
  c.header("cache-control", "public, max-age=3600");
  return c.body(SUPABASE_UMD);
});

/**
 * Signing out is a POST, and a GET only asks.
 *
 * It used to end the session on a GET, which meant a browser prefetcher, a link
 * scanner, a bookmark sync, or any page able to include an `<img src="/sign-out">` could
 * sign a parent out with no click. A GET now renders a confirmation carrying the
 * double-submit token; nothing is revoked until the button is pressed.
 *
 * Deliberately reads the cookie instead of loadSession(): a parent reaching for sign-out
 * is often on a stale session, and this route must work when Supabase does not.
 */
app.get("/sign-out", (c) => {
  const session = readSessionCookie(c.req.raw);
  if (!session) return signInRedirect(c);
  return html(
    c,
    layout({
      title: "Sign out",
      email: session.email,
      body: signOutPage({ csrf: ensureCsrf(c), email: session.email ?? "" }),
    }),
  );
});

app.post("/sign-out", async (c) => {
  const session = readSessionCookie(c.req.raw);
  const expected = getCookie(c, config.csrfCookie) ?? "";

  // Checked before anything is revoked: a request that did not come from a page we
  // rendered must not end a session, and a stale tab must keep the session it has
  // rather than losing it to an expired token. ensureCsrf() below hands the retry a
  // token that matches the cookie that is actually here.
  if (!expected || formValue(c, "csrf") !== expected) {
    if (!session) return signInRedirect(c);
    return html(
      c,
      layout({
        title: "Sign out",
        email: session.email,
        body: signOutPage({
          csrf: ensureCsrf(c),
          email: session.email ?? "",
          error: "That form had expired, so nothing was signed out. The button below will work.",
        }),
      }),
      400,
    );
  }

  // The row first, then the tokens, then the cookie: if any later step fails the
  // session is already dead server-side, which is the direction that matters.
  if (session) await endPortalSession(session).catch(() => {});
  // Revoke server-side when we can, then drop the cookie regardless.
  if (session?.access_token) {
    await fetch(`${config.supabaseUrl}/auth/v1/logout`, {
      method: "POST",
      headers: { apikey: config.anonKey, Authorization: `Bearer ${session.access_token}` },
    }).catch(() => {});
  }
  deleteCookie(c, config.cookieName, { path: "/" });
  return c.redirect("/sign-in?notice=signed-out", 303);
});

// ---------------------------------------------------------------------------
// Root: pick a family
// ---------------------------------------------------------------------------
app.get("/", async (c) => {
  const session = await loadSession(c);
  if (!session) return signInRedirect(c);

  const client = clientFor(session);
  const families = await listFamilies(client);

  if (families.length === 0) return c.redirect("/start", 303);
  if (families.length === 1) return c.redirect(`/f/${families[0].id}`, 303);

  return html(
    c,
    layout({
      title: "Families",
      email: session.email,
      body:
        families.length > 1
          ? familyChooserPage(families)
          : noFamilyPage({ families, email: session.email }),
    }),
  );
});

// ---------------------------------------------------------------------------
// Shared guard for /f/... routes
// ---------------------------------------------------------------------------
app.use("/f/*", async (c, next) => {
  const session = await loadSession(c);
  if (!session) return signInRedirect(c);

  const client = clientFor(session);

  // RLS makes an unauthorized family indistinguishable from a missing one, so
  // the portal can render a plain not-found without confirming existence.
  const familyId = c.req.path.split("/")[2];
  const family = familyId ? await getFamily(client, familyId) : null;
  if (!family) {
    // Deleted, or no longer this account's — the two are indistinguishable through RLS and
    // that is deliberate. Give both readings and a way forward, not a dead end.
    return html(
      c,
      layout({
        title: "Family not available",
        email: session.email,
        body: familyUnavailablePage({ email: session.email ?? "", state: "missing" }),
      }),
      404,
    );
  }

  // A family being deleted used to look entirely normal: every page rendered, every button
  // worked, nothing said the records were about to go. Say it once, on the family's own
  // page, and send other routes there rather than letting a parent act on a dying family.
  if (family.deletion_state && family.deletion_state !== "active") {
    if (c.req.path !== `/f/${family.id}`) return c.redirect(`/f/${family.id}`, 303);
  }

  c.set("session", session);
  c.set("client", client);
  c.set("family", family);

  // One count for the whole family, for the badge every family page shows in its header.
  // Asked here rather than by each route because the badge is part of the frame, and a
  // page that forgot would be a page where a child who is waiting is invisible — the
  // defect this number exists to remove. A failure renders the page without the badge:
  // a count is decoration, and decoration must not turn a working page into an error.
  try {
    c.set("pendingAsksCount", await pendingAsksCount(client, family.id));
  } catch {
    c.set("pendingAsksCount", 0);
  }

  await next();
});

// ---------------------------------------------------------------------------
// Overview
// ---------------------------------------------------------------------------
app.get("/f/:familyId", async (c) => {
  const client = c.get("client");
  const session = c.get("session");
  /** @type {any} */
  const family = c.get("family");
  const csrf = ensureCsrf(c);

  /** @type {any[]} */
  const devices = await listDevices(client, family.id);

  // A child who asked for more time is waiting on this page too: the same pending rows
  // the Requests page lists, collected per device because the query is device-scoped.
  // The overview is where a parent looks first, so the ask cannot be one click away.
  const askGroups = await Promise.all(
    devices.map(async (d) => (await pendingTimeRequests(client, d.id)).map((a) => ({ ...a, device_id: d.id }))),
  );
  const asks = askGroups.flat();

  // When each phone last said its limit switch was turned off. The banner can then give a
  // time instead of only a state — "not enforced" is today, "switched off 2h ago" is a fact.
  const guardEntries = await Promise.all(
    devices.map(async (d) => [d.id, await latestGuardEvent(client, d.id)]),
  );
  const guardByDevice = Object.fromEntries(guardEntries);

  /** @type {Map<string, string>} */
  const appLabels = new Map();

  // One RPC per device, each carrying its own basis. Summing buckets here would let the
  // page print a figure it cannot justify — the defect this replaced.
  /** @type {Record<string, any>} */
  const usage = {};
  /** @type {Record<string, Array<{package: string, label: string, seconds: number}>>} */
  const topByDevice = {};
  for (const device of devices) {
    const forDevice = await deviceUsage(client, device.id);
    usage[device.id] = forDevice;

    // Asked for the same day the headline figure is about, so the two lines cannot
    // disagree; summed buckets here would be the defect that figure replaced.
    let labels = {};
    try {
      labels = Object.fromEntries(
        (await deviceApps(client, device.id)).map((a) => [a.package_name, a.label]),
      );
    } catch {
      labels = {};
    }
    // "org.lineageos.jelly" is not an app name a parent can recognise, and the ask list
    // needs the same labels the "most used" line just resolved.
    for (const [pkg, label] of Object.entries(labels)) appLabels.set(pkg, label);
    const rows = forDevice.local_day
      ? await usageForDate(client, device.id, forDevice.local_day)
      : [];
    topByDevice[device.id] = topApps(rows, { labels });
  }

  return html(
    c,
    familyLayout(c, {
      title: family.name,
      email: session.email,
      familyId: family.id,
      current: "overview",
      body: overviewPage({
        devices, usage, topByDevice, family, email: session.email, csrf,
        asks, appLabels,
        familyState: family.deletion_state ?? "active",
        guardByDevice,
        // "Alert the parent" means the overview, not one page deeper: a limit that is not
        // being enforced is the one thing a parent must not have to go looking for.
        guardOff: await (async () => {
          const off = [];
          for (const d of devices) {
            const caps = await deviceCapabilities(client, d.id);
            const accessibility = caps.find((cap) => cap.capability === "accessibility");
            // Two sources, because either can lag. The capability row is written on sync and
            // said "granted" for minutes after the service was disabled; the transition event
            // is written the moment the watchdog notices. A parent should learn about a
            // switch that is off from whichever noticed first.
            const reportedOff = accessibility && accessibility.state !== "granted";
            const eventOff = guardByDevice[d.id]?.event_type === "GUARD_DISABLED";
            if (reportedOff || eventOff) {
              off.push({ id: d.id, nickname: d.nickname, checkedAt: accessibility?.checked_at });
            }
          }
          return off;
        })(),
        // A code issued by the POST arrives once, via a cookie, and is cleared as it is read.
        ...(() => {
          const issued = getCookie(c, "pd_pair_code");
          if (!issued) return { pairingCode: "", pairingExpiresAt: "" };
          const [code, expiresAt] = issued.split("|");
          deleteCookie(c, "pd_pair_code", { path: "/" });
          return { pairingCode: code ?? "", pairingExpiresAt: expiresAt ?? "" };
        })(),
        // An invite link is a bearer credential: the POST parks the token in a one-time
        // cookie scoped to this family's page, this page reads it once and expires it, and
        // the bar never sees it. Rebuilt from the current public base rather than stored as
        // a URL, so a portal that moved cannot hand out a link to where it used to be.
        ...(() => {
          const raw = getCookie(c, INVITE_CREATED_COOKIE);
          if (!raw) return { inviteLink: "", inviteExpiresAt: "" };
          const path = inviteCreatedPath(family.id);
          if (path) deleteCookie(c, INVITE_CREATED_COOKIE, { path });
          const issued = decodeInviteCreated(raw);
          if (!issued) return { inviteLink: "", inviteExpiresAt: "" };
          return {
            inviteLink: inviteLink(publicBaseUrl(c.req.raw), issued.token),
            inviteExpiresAt: issued.expiresAt,
          };
        })(),
        notice: c.req.query("notice") ?? "",
        error: formErrorSentence(c.req.query("error")),
        ...(await homePicture(client, family.id, devices)),
      }),
    }),
  );
});

// Registered after the family route on purpose: the /f/:familyId middleware loads
// the family into context, and Hono runs handlers in registration order, so a route
// declared above it sees no family at all.
// The family page had the sentence "enter a pairing code" and no way to get one.
/**
 * The declared home, where each phone sits relative to it, and the newest location any
 * phone reported. Shared by the page and the "use the last place" action so both mean
 * the same fix.
 */
async function homePicture(client, familyId) {
  const status = await homeStatus(client, familyId);
  const reported = (status.devices ?? [])
    .filter((d) => d.observed_at)
    .sort((a, b) => new Date(b.observed_at) - new Date(a.observed_at));
  let newestFix = null;
  if (reported.length > 0) {
    const fix = await latestLocation(client, reported[0].device_id);
    if (fix?.available) {
      newestFix = {
        latitude: Number(fix.latitude),
        longitude: Number(fix.longitude),
        accuracy_m: fix.accuracy_m ? Number(fix.accuracy_m) : null,
        observed_at: fix.observed_at,
      };
    }
  }
  return { home: status.home ?? null, homeStatus: status, newestFix };
}

// "Is she home?" The point is the parent's to declare — the server never infers one —
// and the only place offered is a location the phone actually reported, with its age.
app.post("/f/:familyId/home", async (c) => {
  const client = c.get("client");
  const family = c.get("family");
  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    return c.redirect(formErrorPath(`/f/${family.id}`), 303);
  }

  let latitude = Number(formValue(c, "latitude"));
  let longitude = Number(formValue(c, "longitude"));
  let fromLocationAt = null;

  if (formValue(c, "source") === "last_seen") {
    const picture = await homePicture(client, family.id);
    if (!picture.newestFix) return c.redirect(`/f/${family.id}?notice=home-no-location`, 303);
    latitude = picture.newestFix.latitude;
    longitude = picture.newestFix.longitude;
    fromLocationAt = picture.newestFix.observed_at;
  }

  const { error } = await setHome(client, family.id, {
    latitude,
    longitude,
    radiusM: Number(formValue(c, "radius_m")) || 150,
    fromLocationAt,
  });
  return c.redirect(`/f/${family.id}?notice=${error ? "home-failed" : "home-set"}`, 303);
});

app.post("/f/:familyId/home/clear", async (c) => {
  const client = c.get("client");
  const family = c.get("family");
  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    return c.redirect(formErrorPath(`/f/${family.id}`), 303);
  }
  const { error } = await clearHome(client, family.id);
  return c.redirect(`/f/${family.id}?notice=${error ? "home-failed" : "home-cleared"}`, 303);
});

// The join half of the first screen needs someone able to send an invite; until now
// nothing in the product could, so "join a family" pointed at nothing.
//
// The link is not rendered in this response. A POST that renders a page is a page a
// reload will POST again — issuing a second invite and cancelling the first while the
// parent is still copying it — and the overview needs device usage it does not have here,
// so it rendered every phone as having no data. Issue, park the token in a one-time
// cookie, and redirect: the GET is the page.
app.post("/f/:familyId/invite", async (c) => {
  const client = c.get("client");
  /** @type {any} */
  const family = c.get("family");
  const back = `/f/${family.id}`;

  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    return c.redirect(formErrorPath(back), 303);
  }

  const { data, error } = await client.rpc("rpc_create_invite_v1", {
    p_family: family.id,
    p_role: "parent",
  });

  if (error || !data?.token) {
    return c.redirect(`${back}?notice=invite-failed`, 303);
  }

  const path = inviteCreatedPath(family.id);
  if (path) {
    setCookie(c, INVITE_CREATED_COOKIE, encodeInviteCreated({ token: data.token, expiresAt: data.expires_at }), {
      httpOnly: true,
      sameSite: "Lax",
      path,
      secure: config.secureCookies,
      maxAge: CONTROL_COOKIE_TTL_SECONDS,
    });
  }
  return c.redirect(back, 303);
});

// Removing a phone, as opposed to resetting it: see views.removeSection for why both
// exist. The typed name is checked here, not only in the form, because a disabled button
// is not a validation — and it is this phone's name rather than a fixed word, so a parent
// who scrolled to the wrong handset cannot confirm by typing a word that fits them all.
app.post("/f/:familyId/devices/:deviceId/remove", async (c) => {
  const client = c.get("client");
  const session = c.get("session");
  const family = c.get("family");
  const deviceId = c.req.param("deviceId");

  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    return c.redirect(formErrorPath(`/f/${family.id}/devices/${deviceId}`), 303);
  }

  const device = await deviceInFamily(client, family, deviceId);
  if (!device) return c.redirect(`/f/${family.id}/devices/${deviceId}?error=missing`, 303);

  const expected = dangerConfirmationName(device.nickname, DANGER_FALLBACK_WORDS.remove);
  if (!typedConfirmationMatches(formValue(c, "confirm"), expected)) {
    return c.redirect(`/f/${family.id}/devices/${deviceId}?error=confirm-name`, 303);
  }

  const { error } = await client.rpc("rpc_revoke_device_v1", { p_device: deviceId });
  if (error) {
    const code = String(error.code ?? "");
    const message = code === "PT409" ? "already" : code === "PT404" ? "missing" : "failed";
    return c.redirect(`/f/${family.id}/devices/${deviceId}?error=${message}`, 303);
  }

  return c.redirect(`/f/${family.id}?notice=device-removed`, 303);
});

app.post("/f/:familyId/pairing-code", async (c) => {
  const client = c.get("client");
  const session = c.get("session");
  const family = c.get("family");
  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    // This used to render the overview from the POST with an empty device list — a 400
    // page that dropped every phone the family has, and that a reload would re-post.
    return c.redirect(formErrorPath(`/f/${family.id}`), 303);
  }

  const { data, error } = await client.rpc("rpc_create_pairing_code_v1", { p_family: family.id });

  if (error) {
    const devices = await listDevices(client, family.id);
    return html(
      c,
      familyLayout(c, {
        title: family.name,
        email: session.email,
        familyId: family.id,
        current: "overview",
        body: overviewPage({
          devices, usage: {}, family, email: session.email, csrf: ensureCsrf(c),
          pairingError: "A code could not be issued just now. Try again.",
        }),
      }),
    );
  }

  // Redirect after issuing, and carry the code in a cookie the page reads once. It used to
  // be rendered in the POST response, so a browser reload repeated the POST — issuing a
  // *new* code and silently cancelling the one the parent had just read out to her child.
  // httpOnly, two minutes, cleared by the GET: a reload then says "shown once" instead.
  setCookie(c, "pd_pair_code", `${data.code}|${data.expires_at}`, {
    httpOnly: true,
    sameSite: "Lax",
    path: "/",
    secure: config.secureCookies,
    maxAge: 120,
  });
  return c.redirect(`/f/${family.id}?notice=code-issued`, 303);
});

app.get("/f/:familyId/devices/:deviceId/managed", async (c) => {
  const session = c.get("session");
  const family = c.get("family");
  // The family in this path is what the page speaks for. A parent can belong to more than
  // one household, and row-level security then lets her read a phone in either — so
  // reading the device by id alone renders the other household's phone under this one's
  // name and navigation. The device has to be this family's, or it is not here.
  const device = await deviceInFamily(c.get("client"), family, c.req.param("deviceId"));
  if (!device) return html(c, familyLayout(c, { title: "Not found", email: session.email, body: errorPage({ message: "That device is not part of this family." }) }), 404);

  return html(
    c,
    familyLayout(c, {
      title: "Fully managed",
      email: session.email,
      familyId: family.id,
      current: "overview",
      body: managedPhonePage({ device, family, email: session.email }),
    }),
  );
});

app.get("/f/:familyId/devices/:deviceId/live", async (c) => {
  /** @type {any} */
  const client = c.get("client");
  /** @type {any} */
  const family = c.get("family");
  const deviceId = c.req.param("deviceId");
  const device = await deviceInFamily(client, family, deviceId);
  if (!device) return c.notFound();

  const deviceZone = deviceTimezone(device);
  const todayHere = todayInLocalZone(undefined, deviceZone);
  /** @type {any[]} */
  let usageRows = [];
  let usageDate = todayHere;
  let usageStatus = "available";
  /** @type {any} */
  let usage = null;
  /** @type {any[]} */
  let commands = [];
  /** @type {any[]} */
  let installedApps = [];
  try {
    usageRows = await usageForDate(client, device.id, todayHere);
    if (usageRows.length === 0) {
      const lastDay = await latestUsageDate(client, device.id);
      if (lastDay && lastDay !== todayHere) {
        usageRows = await usageForDate(client, device.id, lastDay);
        usageDate = lastDay;
      }
    }
    usageStatus = usageRows.length === 0 ? "empty" : "available";
    usage = await deviceUsage(client, device.id);
    commands = await recentCommands(client, device.id);
    installedApps = await deviceApps(client, device.id);
  } catch (error) {
    console.error("portal: live device refresh failed:", String(error));
    c.header("Cache-Control", "no-store");
    return c.body("live data unavailable", 503);
  }

  c.header("content-type", "text/html; charset=utf-8");
  c.header("Cache-Control", "no-store");
  c.header("X-Content-Type-Options", "nosniff");
  return c.body(
    deviceLiveFragment({
      device,
      family,
      usageRows,
      usageDate,
      usageIsToday: usageDate === todayHere,
      usageStatus,
      usage,
      commands,
      installedApps,
      refreshUrl: `/f/${family.id}/devices/${device.id}/live`,
    }),
  );
});

app.get("/f/:familyId/devices/:deviceId", async (c) => {
  const client = c.get("client");
  const session = c.get("session");
  /** @type {any} */
  const family = c.get("family");
  const csrf = ensureCsrf(c);

  const device = await getDevice(client, c.req.param("deviceId"));
  if (!device || device.family_id !== family.id) {
    return html(c, familyLayout(c, { title: "Not found", email: session.email, body: errorPage({}) }), 404);
  }

  // Issued by the POST into a two-minute cookie scoped to this device's page: read once,
  // then expired. The query string is deliberately not consulted — a code in the URL is
  // the leak this replaces.
  const restoreCode = (() => {
    const raw = getCookie(c, RESTORE_CODE_COOKIE);
    if (!raw) return null;
    const path = restoreCodePath(family.id, device.id);
    if (path) deleteCookie(c, RESTORE_CODE_COOKIE, { path });
    return decodeRestoreCode(raw);
  })();

  // "Today" means today where the phone is, not where the server is. A phone that has
  // not synced since its midnight has nothing for today; show its last reported day and
  // say which day it is, rather than an empty table that reads as "nothing happened".
  const deviceZone = deviceTimezone(device);
  const todayHere = todayInLocalZone(undefined, deviceZone);
  let usageRows = await usageForDate(client, device.id, todayHere);
  let usageDate = todayHere;
  if (usageRows.length === 0) {
    const lastDay = await latestUsageDate(client, device.id);
    if (lastDay && lastDay !== todayHere) {
      usageRows = await usageForDate(client, device.id, lastDay);
      usageDate = lastDay;
    }
  }

  const [policy, revision, commands, ack, timeRequests, collectionGapResult, location, capture, installedApps, capabilities] =
    await Promise.all([
    getPolicy(client, device.id),
    latestRevision(client, device.id),
    recentCommands(client, device.id),
    latestAcknowledgement(client, device.id),
    pendingTimeRequests(client, device.id),
    client
      .rpc("device_collection_gaps", { p_device: device.id })
      .then((r) => ({ data: r.data ?? null, unavailable: Boolean(r.error) || r.data == null }))
      .catch(() => ({ data: null, unavailable: true })),
    latestLocation(client, device.id),
    capturePolicy(client, device.id),
    deviceApps(client, device.id),
    deviceCapabilities(client, device.id),
  ]);

  const usageBasis = await deviceUsage(client, device.id);

  return html(
    c,
    familyLayout(c, {
      title: device.nickname,
      email: session.email,
      familyId: family.id,
      current: "overview",
      scripts: '<script src="/assets/device-refresh.js" defer></script>',
      body: devicePage({
        device,
        liveRefreshUrl: `/f/${family.id}/devices/${device.id}/live`,
        policy,
        revision,
        error: formErrorSentence(c.req.query("error")),
        usageRows,
        usageDate,
        usageIsToday: usageDate === todayHere,
        // The view filters these against the phone's reported app list and renders the
        // remainder as rows marked "not in the phone's app list". Without them the page
        // has no row — and no anchor — for an app the family card links to, which is the
        // one thing a parent who just noticed 40 minutes of Chrome came here to limit.
        usageOnlyApps: usageRows.map((r) => r.package_name),
      usage: usageBasis,
        commands,
        ack,
        timeRequests,
        collectionGaps: collectionGapResult.data,
        collectionGapsUnavailable: collectionGapResult.unavailable,
        location,
        restoreCode,
        capture,
        installedApps,
        capabilities,
        required: collectionGapResult.data?.required ?? [],
        family,
        email: session.email,
        csrf,
        // `?notice=` is the flash a POST writes (`flashPath`); `?ok=` is what the older
        // redirects still carry, kept so a bookmark or a stale tab lands on its sentence
        // instead of a page that says nothing.
        notice: c.req.query("notice") || (c.req.query("ok") === "command" ? FLASH_KEYS.commandSent : ""),
        flash:
          c.req.query("ok") === "sync-requested"
            ? "Sync requested. Waiting for the phone to check in; this page will update automatically."
            : "",
      }),
    }),
  );
});

// ---------------------------------------------------------------------------
// Device routes act only on a device that belongs to the family in the path.
// RLS would reject a foreign device anyway; this makes the answer a plain 404
// instead of an error page with a stack trace.
// ---------------------------------------------------------------------------
async function deviceInFamily(client, family, deviceId) {
  const device = await getDevice(client, deviceId);
  return device && device.family_id === family.id ? device : null;
}

// ---------------------------------------------------------------------------
// Diary: what was recorded
// ---------------------------------------------------------------------------
// The one operation that makes "time limits" more than a suggestion, and the place a parent
// finds out what it costs before doing it.
app.get("/f/:familyId/devices/:deviceId/owner", async (c) => {
  const client = c.get("client");
  const session = c.get("session");
  const family = c.get("family");
  // Same rule as every other device route: the phone has to belong to the family in the
  // path, or this asks a parent to factory-reset a phone that is not hers to manage.
  const device = await deviceInFamily(client, family, c.req.param("deviceId"));
  if (!device) return c.notFound();

  return html(
    c,
    familyLayout(c, {
      title: `Managed phone · ${device.nickname}`,
      email: session.email,
      familyId: family.id,
      current: "overview",
      body: deviceOwnerPage({
        device,
        family,
        email: session.email,
        isOwner: String(device.info?.device_owner ?? "") === "true",
      }),
    }),
  );
});

/** How many diary entries one page holds. */
const DIARY_PAGE_SIZE = 25;

/**
 * The most rows one diary render asks the digest for.
 *
 * `rpc_notification_digest_v1` takes a row count, not an offset, so page N is
 * "fetch N pages and drop the first N−1". That makes the page number a request
 * size, and a hand-edited `?page=100000` a request for two and a half million
 * rows.
 *
 * The ceiling is the RPC's own: it rejects `p_limit > 500`, so asking for more
 * turns a page into a 500. Five hundred rows is twenty pages of the twenty-five
 * this route renders; past that the page is simply empty and offers the way back.
 */
const DIARY_PAGE_MAX_ROWS = 500;

app.get("/f/:familyId/devices/:deviceId/diary", async (c) => {
  const client = c.get("client");
  const session = c.get("session");
  const family = c.get("family");
  const csrf = ensureCsrf(c);

  const device = await deviceInFamily(client, family, c.req.param("deviceId"));
  if (!device) {
    return html(
      c,
      familyLayout(c, { title: "Not found", email: session.email, body: errorPage({ message: "That device is not part of this family." }) }),
      404,
    );
  }

  // The query is parsed here, not in SQL: "in:signal" needs the app list to become
  // a package name, and "yesterday" needs the device's timezone.
  const rawQuery = String(c.req.query("q") ?? "").trim();
  const page = parsePageParam(c.req.query("page"));
  const searching = rawQuery.length > 0;

  // One list, one page number. While a search is running the page number belongs to
  // the results, because those are what the parent is reading; the entries below are
  // then the first window and grow no pager of their own, rather than answering a
  // page number nobody aimed at them.
  const entriesPage = searching ? 1 : page;
  const digestLimit = Math.min(entriesPage * DIARY_PAGE_SIZE + 1, DIARY_PAGE_MAX_ROWS);

  // The seven-day shape above the list. It is a separate read because the activity feed is
  // the last hundred events, not a week: grouping those by day would show a quiet Tuesday
  // whenever Monday was busy enough to fill the window. A failing stats RPC costs the strip
  // and not the diary, which is the record — so the page still renders.
  const [digest, activity, installed, weekStats] = await Promise.all([
    notificationDigest(client, device.id, digestLimit),
    activityFeed(client, device.id, 100),
    deviceApps(client, device.id),
    deviceStats(client, device.id, 7).catch(() => null),
  ]);
  // reportDates() walks back from today, and a chart is read left to right: the oldest day
  // is the leftmost bar, exactly as the screen-time chart reverses its own list.
  const week = weekStats
    ? [...reportDates(7, deviceTimezone(device))].reverse().map((date) => {
        const row = (weekStats.daily ?? []).find((day) => String(day.local_date) === date);
        return { date, events: Number(row?.events ?? 0) };
      })
    : [];
  const entries = digest.slice((entriesPage - 1) * DIARY_PAGE_SIZE, entriesPage * DIARY_PAGE_SIZE);

  const parsed = parseQuery(rawQuery, installed.filter((a) => !a.removed), deviceTimezone(device));

  /** @type {null | {q: string, results: any[], total: number, described: string, unknown: string[], mode: string, degraded: boolean, page: number, pageSize: number, filters: {token: string, label: string, q: string}[], recovery: {label: string, q: string}[]}} */
  let search = null;
  if (searching) {
    // Semantic search needs the query embedded, locally. If the model is not
    // answering, fall back to keywords and say so — a dead embedder must not look
    // like "nothing matched".
    const wantsSemantic = parsed.mode === "semantic" || parsed.mode === "hybrid";
    let embedding = null;
    let degraded = false;

    if (wantsSemantic) {
      const vector = await embed(parsed.terms.join(" ") || rawQuery);
      if (vector) embedding = toVectorLiteral(vector);
      else degraded = true;
    }

    const mode = wantsSemantic && embedding ? parsed.mode : parsed.mode === "semantic" ? "all" : parsed.mode;

    const found = await searchEvents(client, device.id, {
      query: parsed.terms.join(" ").trim() || null,
      package: parsed.package,
      type: parsed.type,
      channel: parsed.channel,
      hasText: parsed.hasText,
      negate: parsed.negate,
      mode,
      embedding,
      from: parsed.from,
      to: parsed.to,
      limit: DIARY_PAGE_SIZE,
      offset: (page - 1) * DIARY_PAGE_SIZE,
    });
    search = {
      q: rawQuery,
      results: found.results,
      total: found.total,
      described: describeQuery(parsed),
      unknown: parsed.unknown,
      mode: found.mode,
      degraded,
      page,
      pageSize: DIARY_PAGE_SIZE,
      // The filters the query is narrowed by, each with the tokens it was spelled with,
      // so the page can offer a chip that removes exactly one of them.
      filters: parsed.filters,
      // Offered only when nothing matched, and only by the view that knows where the
      // diary lives. A degraded semantic search already ran as words, so it is not
      // offered "search by words" as though that were a different answer.
      recovery: zeroResultRecovery(rawQuery, parsed, { degraded }),
    };
  }

  return html(
    c,
    familyLayout(c, {
      title: `Diary · ${device.nickname}`,
      email: session.email,
      familyId: family.id,
      body: diaryPage({
        device,
        entries,
        activity,
        week,
        search,
        page,
        // The same zone the query was parsed in, so the badge cannot claim a different
        // clock from the one "yesterday" was measured against.
        timeZone: deviceTimezone(device),
        entriesHasNext: !searching && digest.length > entriesPage * DIARY_PAGE_SIZE,
        family,
        email: session.email,
        csrf,
      }),
    }),
  );
});

// ---------------------------------------------------------------------------
// Retention and capture blocks
// ---------------------------------------------------------------------------
app.post("/f/:familyId/devices/:deviceId/capture", async (c) => {
  const client = c.get("client");
  const family = c.get("family");
  const deviceId = c.req.param("deviceId");
  const back = `/f/${family.id}/devices/${deviceId}`;

  if (!(await deviceInFamily(client, family, deviceId))) {
    return c.redirect(back, 303);
  }
  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    return c.redirect(formErrorPath(back), 303);
  }

  const action = String(formValue(c, "action") ?? "");
  let result;

  if (action === "retention") {
    result = await client.rpc("rpc_set_retention_v1", {
      p_device: deviceId,
      p_days: Number(formValue(c, "days")),
    });
  } else if (action === "block") {
    result = await client.rpc("rpc_block_app_v1", {
      p_device: deviceId,
      p_package: String(formValue(c, "package") ?? ""),
    });
  } else if (action === "unblock") {
    result = await client.rpc("rpc_unblock_app_v1", {
      p_device: deviceId,
      p_package: String(formValue(c, "package") ?? ""),
    });
  } else {
    return c.redirect(back, 303);
  }

  if (result?.error) {
    // Back to the phone's page with its own sentence. A capture toggle used to answer a
    // refused RPC with a 400 page: the parent lost the page, the controls, and any way
    // to tell which of the three toggles had failed.
    console.error("portal: capture settings RPC failed:", result.error.message);
    return c.redirect(flashPath(back, { error: FLASH_KEYS.captureFailed }), 303);
  }

  return c.redirect(flashPath(back, { notice: FLASH_KEYS.captureSaved }), 303);
});

// ---------------------------------------------------------------------------
// Statistics and export
// ---------------------------------------------------------------------------
app.get("/f/:familyId/devices/:deviceId/stats", async (c) => {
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

  const days = Math.min(Math.max(Number(c.req.query("days") ?? 7) || 7, 1), 90);
  // The charts compare against what the parent allowed, so the page reads the policy it
  // published: the revision, not the acknowledgement — a phone that has not picked the
  // policy up yet is still held to the limits the parent set, and the page says so on the
  // device's own page.
  const [stats, revision] = await Promise.all([
    deviceStats(client, device.id, days),
    latestRevision(client, device.id),
  ]);

  // The screen-time chart's series. `rpc_device_stats_v1` counts events; a day's foreground
  // minutes live in `usage_buckets`, one row per app, on the phone's own calendar day. The
  // dates come from reportDates() in the phone's zone for the same reason the reports page
  // uses them: `toISOString().slice(0, 10)` is the UTC date, and at 16:02 Pacific "today"
  // is already tomorrow. A date the phone never reported has no key here, which is how the
  // chart tells "no report" from "zero minutes" instead of drawing both as an empty day.
  const dates = reportDates(days, deviceTimezone(device));
  const totals = await usageTotalsByDate(client, device.id, dates);
  const screenTime = [...dates].reverse().map((date) => ({
    date,
    seconds: Object.hasOwn(totals, date) ? totals[date] : null,
    reported: Object.hasOwn(totals, date),
  }));

  return html(
    c,
    familyLayout(c, {
      title: `Stats · ${device.nickname}`,
      email: session.email,
      familyId: family.id,
      current: "stats",
      body: statsPage({ device, stats, family, email: session.email, days, screenTime, revision }),
    }),
  );
});

/**
 * The whole diary as a file, with a manifest.
 *
 * Authorisation is the family check, which is the same rule the diary page uses:
 * whoever may read the diary on screen may take a copy of it. The child's own copy
 * comes from the device (it holds its own session); this route is the parent's.
 */
app.get("/f/:familyId/devices/:deviceId/export", async (c) => {
  const client = c.get("client");
  const family = c.get("family");

  const device = await deviceInFamily(client, family, c.req.param("deviceId"));
  if (!device) {
    return c.json({ error: "NOT_FOUND" }, 404);
  }

  const format = c.req.query("format") === "csv" ? "csv" : "json";
  const rows = await allEvents(client, device.id);
  // toCsvFile carries the UTF-8 byte-order mark: the mark is part of the file, so it is
  // part of the hash the manifest publishes.
  const body = format === "csv" ? toCsvFile(rows) : toJson(rows);
  const manifest = buildManifest({ device, rows, format, body });

  // A manifest-only request is how a parent checks a file they already have.
  if (c.req.query("manifest") === "1") {
    return c.json(manifest);
  }

  // The body is served byte-for-byte as hashed: no envelope, no comment header.
  // A manifest that does not describe the file a parent actually holds is a
  // decoration, and `sha256sum` would disagree with the header.
  const payload = body;

  c.header("content-type", format === "csv" ? "text/csv; charset=utf-8" : "application/json; charset=utf-8");
  c.header("content-disposition", `attachment; filename="${exportFileName(device, format)}"`);
  c.header("x-manifest-rows", String(manifest.rows));
  c.header("x-manifest-sha256", manifest.sha256);
  c.header("cache-control", "no-store");

  return c.body(payload);
});

// ---------------------------------------------------------------------------
// Commands
// ---------------------------------------------------------------------------
/**
 * A restore code is short-lived and shown once. It used to be returned in the redirect
 * (`?restore=<code>`), which put a live credential in the Location header, in the
 * browser's address bar, and in the history of whatever device the parent used — and a
 * restore code is enough to take a phone's diary back. It now travels in a two-minute
 * `HttpOnly` cookie scoped to this one device's page, which expires it as it reads it:
 * a page reload shows nothing, and nothing is left in the database for later.
 */
app.post("/f/:familyId/devices/:deviceId/restore-code", async (c) => {
  const client = c.get("client");
  /** @type {any} */
  const family = c.get("family");

  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    // The restore form lives on the device page; the overview is where this used to go,
    // which said nothing at all.
    return c.redirect(formErrorPath(`/f/${family.id}/devices/${c.req.param("deviceId")}`), 303);
  }

  const device = await deviceInFamily(client, family, c.req.param("deviceId"));
  if (!device) return c.notFound();

  const path = restoreCodePath(family.id, device.id);
  if (!path) return c.notFound();

  try {
    const issued = await createRestoreCode(client, family.id, device.id);
    setCookie(c, RESTORE_CODE_COOKIE, encodeRestoreCode(issued), {
      httpOnly: true,
      sameSite: "Lax",
      path,
      secure: config.secureCookies,
      maxAge: CONTROL_COOKIE_TTL_SECONDS,
    });
    return c.redirect(`/f/${family.id}/devices/${device.id}`, 303);
  } catch (err) {
    return c.redirect(`/f/${family.id}/devices/${device.id}?error=${encodeURIComponent(String(err.message).slice(0, 80))}`, 303);
  }
});

/**
 * Gets a device-bound offboarding authorization from the signing function. The
 * command UUID is created here and then reused for the queue RPC; neither side can
 * silently retarget an authorization to another command.
 *
 * @param {any} session
 * @param {string} deviceId
 * @param {string} commandId
 * @param {string} kind
 * @param {number} ttlSeconds
 */
async function signUnenrollment(session, deviceId, commandId, kind, ttlSeconds) {
  const response = await fetch(`${config.functionsUrl}/sign-policy`, {
    method: "POST",
    headers: {
      apikey: config.anonKey,
      Authorization: `Bearer ${session.access_token}`,
      "content-type": "application/json",
    },
    body: JSON.stringify({
      operation: "unenroll_device_owner",
      device_id: deviceId,
      command_id: commandId,
      kind,
      ttl_seconds: ttlSeconds,
    }),
  });
  let body = null;
  try {
    body = await response.json();
  } catch {
    // Keep the parent-facing error generic; the function response is not a UI contract.
  }
  if (!response.ok || !body || typeof body !== "object") {
    throw new Error(`signing function returned HTTP ${response.status}`);
  }
  for (const field of ["key_id", "canonical", "signature", "sha256"]) {
    if (typeof body[field] !== "string" || body[field].length === 0) {
      throw new Error("signing function returned an incomplete authorization");
    }
  }
  return {
    key_id: body.key_id,
    canonical: body.canonical,
    signature: body.signature,
    sha256: body.sha256,
  };
}

app.post("/f/:familyId/devices/:deviceId/sync", async (c) => {
  /** @type {any} */
  const client = c.get("client");
  /** @type {any} */
  const family = c.get("family");
  const deviceId = c.req.param("deviceId");
  const back = `/f/${family.id}/devices/${deviceId}`;
  if (!(await deviceInFamily(client, family, deviceId))) return c.redirect(back, 303);
  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    return c.redirect(formErrorPath(back, "sync-request-expired"), 303);
  }

  try {
    await requestManualSync(client, deviceId);
  } catch (error) {
    console.error("portal: manual sync request failed:", String(error));
    return c.redirect(`${back}?error=sync-request-failed`, 303);
  }
  return c.redirect(`${back}?ok=sync-requested`, 303);
});

app.post("/f/:familyId/devices/:deviceId/commands", async (c) => {
  /** @type {any} */
  const client = c.get("client");
  /** @type {any} */
  const session = c.get("session");
  /** @type {any} */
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

  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    return c.redirect(formErrorPath(`/f/${family.id}/devices/${deviceId}`), 303);
  }

  const kind = String(formValue(c, "kind"));
  const minutes = Number(formValue(c, "minutes") || 15);
  const ttlSeconds = 600;

  // A pause is a length of time, and the phone ends it at the command's own
  // `expires_at` (`CommandApplier.applyPause`), so the TTL *is* the pause. The presets
  // (and their clamp to what `rpc_issue_command_v1` accepts) live in portal-controls.js;
  // no `minutes` goes in the payload because the device does not read one there, and a
  // field that looks authoritative but is ignored is worse than no field.
  const pauseSeconds = pauseTtlSeconds(formValue(c, "pause_minutes") || formValue(c, "minutes"));

  // Erasing a phone is the one command that cannot be undone from here, so it asks
  // the parent to type the phone's own name. A stray click should not destroy a diary,
  // and a word true of every handset cannot catch the wrong one.
  const resetName = dangerConfirmationName(device.nickname, DANGER_FALLBACK_WORDS.reset);
  if (kind === "reset_device" && !typedConfirmationMatches(formValue(c, "confirm"), resetName)) {
    return c.redirect(`/f/${family.id}/devices/${deviceId}?error=confirm-reset`, 303);
  }

  const isUnenrollment = kind === "unenroll_device_owner";
  if (isUnenrollment) {
    if (String(device.info?.device_owner ?? "") !== "true") {
      return c.redirect(`/f/${family.id}/devices/${deviceId}?error=This+phone+is+not+managed`, 303);
    }
    if (String(formValue(c, "confirmation")).trim().toUpperCase() !== UNENROLL_CONFIRMATION) {
      return c.redirect(`/f/${family.id}/devices/${deviceId}?error=Type+UNENROLL+to+confirm`, 303);
    }
  }

  /** @type {Record<string, any>} */
  let rpcArgs = {
    p_device: deviceId,
    p_kind: kind,
    p_payload: kind === "bonus_time" ? { minutes } : {},
    p_ttl_seconds: isUnenrollment ? ttlSeconds : kind === "pause" ? pauseSeconds : 3600,
  };

  try {
    if (isUnenrollment) {
      const commandId = randomUUID();
      const authorization = await signUnenrollment(
        session,
        deviceId,
        commandId,
        kind,
        ttlSeconds,
      );
      rpcArgs = {
        ...rpcArgs,
        p_payload: { authorization },
        p_command_id: commandId,
      };
    }
  } catch (err) {
    console.error("portal: unenrollment signing failed:", err.message);
    return html(
      c,
      familyLayout(c, {
        title: "Command failed",
        email: session.email,
        familyId: family.id,
        body: errorPage({
          heading: "Could not prepare offboarding",
          message: "The phone was not changed. Try again after checking that the phone is still managed.",
          actionHref: `/f/${family.id}/devices/${deviceId}`,
          actionLabel: "Try again",
        }),
      }),
      400,
    );
  }

  const { error } = await client.rpc("rpc_issue_command_v1", rpcArgs);

  if (error) {
    console.error("portal: command RPC failed:", error.message);
    return html(
      c,
      familyLayout(c, {
        title: "Command failed",
        email: session.email,
        familyId: family.id,
        body: errorPage({
          heading: "Could not send command",
          message: "The command could not be sent to the phone. Go back and try again.",
          actionHref: `/f/${family.id}/devices/${deviceId}`,
          actionLabel: "Try again",
        }),
      }),
      400,
    );
  }

  return c.redirect(flashPath(`/f/${family.id}/devices/${deviceId}`, { notice: FLASH_KEYS.commandSent }), 303);
});

// ---------------------------------------------------------------------------
// Answering a child's request for more time
// ---------------------------------------------------------------------------
app.post("/f/:familyId/time-requests/:requestId", async (c) => {
  const client = c.get("client");
  const session = c.get("session");
  /** @type {any} */
  const family = c.get("family");
  const requestId = c.req.param("requestId");

  // The same ask is answered from two pages — the phone's own page and Requests — and a
  // parent who answered it on one of them was sent to the family overview, which shows
  // neither the request nor what happened to it. The form says where it came from; the
  // path is checked against this origin and against the two pages that can carry the
  // answer, and the confirmation rides back with it.
  const target = timeRequestReturnTarget({
    returnTo: String(formValue(c, "return_to") ?? ""),
    referer: c.req.header("referer") ?? "",
    familyId: family.id,
    baseUrl: publicBaseUrl(c.req.raw),
  });

  if (formValue(c, "csrf") !== getCookie(c, config.csrfCookie)) {
    // Back to the page she answered from, with the expired-form sentence, rather than to
    // Requests: the request is still listed there and she can answer it again.
    return c.redirect(formErrorPath(target), 303);
  }
  // Three shapes reach this route and all three mean the same thing. The queue's quick
  // answers name the minutes they grant (`grant=15|30`, or `asked` for the child's own
  // number); the phone's own page posts a number in `minutes` beside `decision=approve`;
  // and an old bookmark or a harness posts that same pair. `grant` wins when it is there,
  // because it is the control the parent pressed and the two cannot both be right.
  const grant = String(formValue(c, "grant") ?? "");
  const approve = grant !== "" || String(formValue(c, "decision")) === "approve";
  // `Number("")` is 0, and a grant of zero minutes is a validation failure — so a missing
  // number has to stay missing. The RPC then falls back to the amount the child asked for,
  // which is the one thing this route cannot know.
  const posted = formValue(c, "minutes");
  const asked = posted === "" || posted === undefined ? Number.NaN : Number(posted);
  const minutes = grant === "" || grant === "asked" ? asked : Number(grant);

  const { error } = await client.rpc("rpc_resolve_time_request_v1", {
    p_request: requestId,
    p_approve: approve,
    p_minutes: approve && Number.isFinite(minutes) ? minutes : null,
  });

  if (error) {
    console.error("portal: time-request RPC failed:", error.message);
    return html(
      c,
      familyLayout(c, {
        title: "Could not answer",
        email: session.email,
        familyId: family.id,
        body: errorPage({
          heading: "Could not answer this request",
          message: "The request could not be updated. Return to the page you answered it on and try again.",
          actionHref: target,
          actionLabel: "Try again",
        }),
      }),
      400,
    );
  }

  return c.redirect(
    flashPath(target, { notice: approve ? FLASH_KEYS.timeRequestApproved : FLASH_KEYS.timeRequestDenied }),
    303,
  );
});

// ---------------------------------------------------------------------------
// Policy
// ---------------------------------------------------------------------------
app.get("/f/:familyId/devices/:deviceId/policy", async (c) => {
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
});

// The page a parent uses to set a limit now holds only limits. Everything that tunes
// collection — intervals, categories, location sources, raw JSON — lives here, so a
// time limit and `usage_reseed_seconds` are not one scroll apart.
app.get("/f/:familyId/devices/:deviceId/policy/advanced", async (c) => {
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
});

app.post("/f/:familyId/devices/:deviceId/policy", async (c) => {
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
});

// ---------------------------------------------------------------------------
// Requests and reports
// ---------------------------------------------------------------------------
app.get("/f/:familyId/requests", async (c) => {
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
});

app.get("/f/:familyId/reports", async (c) => {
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
});

// ---------------------------------------------------------------------------
app.notFound((c) => {
  // Decoding the cookie is local work and decides one thing: whether "sign in" or
  // "your families" is the sentence that is true for this browser. A 404 must not
  // become a database round-trip, so this deliberately does not load a session — a
  // stale cookie is handled by `/` itself, which refreshes or redirects.
  const session = readSessionCookie(c.req.raw);
  return html(
    c,
    familyLayout(c, {
      title: "Page not found",
      email: session?.email ?? "",
      body: notFoundPage({ signedIn: Boolean(session) }),
    }),
    404,
  );
});

app.onError((err, c) => {
  // A token this instance cannot verify means the cookie came from another
  // installation — two portals on one host share cookies because cookies ignore ports.
  // Sign the browser out and say so, rather than showing an unexplained 500 for a
  // session that will never work here.
  const message = String(err?.message ?? "");
  if (message.includes("PGRST301") || message.includes("No suitable key")) {
    deleteCookie(c, config.cookieName, { path: "/" });
    return c.redirect("/sign-in?notice=session-elsewhere", 303);
  }

  // A reference id makes a user-visible failure traceable to one log line,
  // which is the difference between a report someone can act on and "it broke".
  const requestId = crypto.randomUUID().slice(0, 8);
  console.error(`portal error [${requestId}]:`, err);
  const requestUrl = new URL(c.req.url);
  const session = readSessionCookie(c.req.raw);
  return html(
    c,
    familyLayout(c, {
      title: "Error",
      email: session?.email ?? "",
      body: serverErrorPage({
        requestId,
        retryHref: c.req.method === "GET" ? `${requestUrl.pathname}${requestUrl.search}` : "",
        signedIn: Boolean(session),
      }),
    }),
    500,
  );
});

serve({ fetch: app.fetch, port: config.port, hostname: "127.0.0.1" }, (info) => {
  console.log(`phone-diary portal listening on http://127.0.0.1:${info.port}`);
  console.log(`  supabase:  ${config.supabaseUrl}`);
  console.log(`  functions: ${config.functionsUrl}`);
});
