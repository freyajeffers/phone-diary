// @ts-check
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";
import { Hono } from "hono";

import { config } from "../src/env.js";
import { runWithLocale } from "../src/i18n/index.js";
import { LOCALE_COOKIE } from "../src/i18n/locale.js";
import { resolveLocale, resolveTheme } from "../src/routes/middleware.js";
import { getPrivacy, getSecurity } from "../src/routes/public.js";
import { encodeSession } from "../src/session.js";
import { accountPage, layout, privacyPage, securityPage, signInPage } from "../src/views.js";

const BANNED_JARGON = [
  /\bADV-\d+\b/,
  /\bECDSA\s+P-256\b/i,
  /\bEd25519\b/i,
  /\bWITNESS_ABSENT\b/,
  /\bRELEASE_UNREPORTED\b/,
  /\bWORM\b/,
  /\bPBKDF2\b/i,
  /\bSPKI\b/,
  /\bwebauthn_es256\b/i,
  /\bREAD_SENSITIVE_DATA\b/,
  /\bUNENROLL_DEVICE_OWNER\b/,
  /\bDELETE_FAMILY\b/,
  /\bRESET_DEVICE\b/,
  /\bapp\.breakglass_kek\b/,
];

function makeTrustApp() {
  const app = new Hono();
  app.use("*", resolveLocale);
  app.use("*", resolveTheme);
  app.get("/security", getSecurity);
  app.get("/privacy", getPrivacy);
  return app;
}

test("index.js registers GET /security and GET /privacy before familyGuard", () => {
  const source = readFileSync(new URL("../src/index.js", import.meta.url), "utf8");
  const securityPos = source.indexOf('app.get("/security", getSecurity)');
  const privacyPos = source.indexOf('app.get("/privacy", getPrivacy)');
  const familyGuardPos = source.indexOf('app.use("/f/*", familyGuard)');
  assert.ok(securityPos > 0, "GET /security must be registered in portal/src/index.js");
  assert.ok(privacyPos > 0, "GET /privacy must be registered in portal/src/index.js");
  assert.ok(familyGuardPos > 0, "familyGuard must exist in portal/src/index.js");
  assert.ok(securityPos < familyGuardPos, "GET /security must be registered before familyGuard");
  assert.ok(privacyPos < familyGuardPos, "GET /privacy must be registered before familyGuard");
});

test("GET /security and GET /privacy return 200 for anonymous and authenticated requests in en and es", async () => {
  const app = makeTrustApp();
  const validSession = encodeSession({
    access_token: "test-access",
    refresh_token: "test-refresh",
    expires_at: Math.floor(Date.now() / 1000) + 3600,
    started_at: Math.floor(Date.now() / 1000),
    email: "parent@example.test",
    sid: "00000000-0000-4000-8000-000000000001",
  });

  for (const locale of ["en", "es"]) {
    for (const [path, expectedHeading] of [
      ["/privacy", locale === "en" ? "Privacy notice" : "Aviso de privacidad"],
      ["/security", locale === "en" ? "Security protections and honest limits" : "Protecciones de seguridad y límites honestos"],
    ]) {
      // Anonymous request with locale and theme cookies
      const anonRes = await app.request(path, {
        headers: {
          Cookie: `${LOCALE_COOKIE}=${locale}; pd_theme=dark`,
        },
      });
      assert.equal(anonRes.status, 200, `${path} (${locale}, anon) should return 200`);
      const anonHtml = await anonRes.text();
      assert.match(anonHtml, new RegExp(`<html lang="${locale}"[^>]*class="theme-dark"`));
      assert.ok(anonHtml.includes(`<h1>${expectedHeading}</h1>`), `${path} (${locale}) should render localized heading`);
      assert.doesNotMatch(anonHtml, /<script\b/i, `${path} must render without scripts`);
      assert.doesNotMatch(anonHtml, /parent@example\.test/);

      // Authenticated request
      const authRes = await app.request(path, {
        headers: {
          Cookie: `${LOCALE_COOKIE}=${locale}; pd_theme=hc-light; ${config.cookieName}=${validSession}`,
        },
      });
      assert.equal(authRes.status, 200, `${path} (${locale}, auth) should return 200`);
      const authHtml = await authRes.text();
      assert.match(authHtml, new RegExp(`<html lang="${locale}"[^>]*class="theme-hc-light"`));
      assert.ok(authHtml.includes("parent@example.test"), `${path} (${locale}, auth) should show signed-in email`);
      assert.match(authHtml, /href="\/"/, `${path} (${locale}, auth) should link back to family home`);
    }
  }
});

test("footer, sign-in page, and account page all link to /security and /privacy", () => {
  for (const locale of ["en", "es"]) {
    runWithLocale(locale, () => {
      const frameHtml = layout({ title: "Test", body: "<h1>Test</h1>" });
      const footerMatch = frameHtml.match(/<footer>([\s\S]*?)<\/footer>/);
      assert.ok(footerMatch, "footer must render");
      assert.match(footerMatch[1], /href="\/privacy"/);
      assert.match(footerMatch[1], /href="\/security"/);

      const activePrivacyFooter = layout({ title: "Privacy", current: "privacy", body: "<h1>Privacy</h1>" });
      assert.match(activePrivacyFooter, /<a href="\/privacy" aria-current="page">/);

      const activeSecurityFooter = layout({ title: "Security", current: "security", body: "<h1>Security</h1>" });
      assert.match(activeSecurityFooter, /<a href="\/security" aria-current="page">/);

      const signInHtml = signInPage({ csrf: "tok" });
      assert.match(signInHtml, /href="\/privacy"/);
      assert.match(signInHtml, /href="\/security"/);

      const accountHtml = accountPage({ email: "parent@example.test", providers: ["google"] });
      assert.match(accountHtml, /href="\/privacy"/);
      assert.match(accountHtml, /href="\/security"/);
    });
  }
});

test("portal disclosure copy omits raw technical threat codes, jargon, and deployment metadata", () => {
  for (const locale of ["en", "es"]) {
    const pages = runWithLocale(locale, () => [privacyPage(), securityPage()]);
    for (const html of pages) {
      for (const pattern of BANNED_JARGON) {
        assert.doesNotMatch(html, pattern, `banned technical token ${pattern} appeared in ${locale} disclosure`);
      }
      assert.doesNotMatch(html, /supabase\.co|localhost|127\.0\.0\.1/i, "no internal hostnames may appear");
      if (config.commit && config.commit !== "unknown") {
        assert.ok(!html.includes(config.commit), "commit hash must not appear in public disclosure");
      }
    }
  }
});
