// @ts-check
import assert from "node:assert/strict";
import test from "node:test";
import { Hono } from "hono";

import { resolveLocale, resolveTheme } from "../src/routes/middleware.js";
import { getDemo, getLanguage, getPreferences, getTheme } from "../src/routes/public.js";
import { layout, preferencesPage } from "../src/views.js";

function createTestApp() {
  const app = new Hono();
  app.use("*", resolveLocale);
  app.use("*", resolveTheme);
  app.get("/demo", getDemo);
  app.get("/preferences", getPreferences);
  app.get("/theme", getTheme);
  app.get("/language", getLanguage);
  return app;
}

test("GET /preferences returns 200 without authentication and renders language and theme controls", async () => {
  const app = createTestApp();
  const res = await app.request("http://127.0.0.1/preferences?back=%2Fdemo");
  assert.equal(res.status, 200);
  const body = await res.text();
  assert.match(body, /<h1>Preferences<\/h1>/);
  assert.match(body, /<a href="\/demo">&larr; Back<\/a>/);
  assert.match(body, /<form class="prefs-language-form" method="get" action="\/language">/);
  assert.match(body, /<input type="hidden" name="back" value="\/preferences\?back=%2Fdemo">/);
  assert.match(body, /<select id="pref-language" name="set">/);
  assert.match(body, /<button type="submit">Change language<\/button>/);
  for (const id of ["light", "dark", "oled", "system", "hc-light", "hc-dark"]) {
    assert.match(body, new RegExp(`href="/theme\\?set=${id}&amp;back=%2Fpreferences%3Fback%3D%252Fdemo"`));
  }
  assert.match(body, /href="\/theme\?set=system&amp;back=[^"]+" aria-current="true" data-active="true"/);
});

test("GET /preferences highlights active theme and locale from cookies", async () => {
  const app = createTestApp();
  const res = await app.request("http://127.0.0.1/preferences?back=%2Fdemo", {
    headers: { cookie: "pd_theme=hc-dark; pd_locale=es" },
  });
  assert.equal(res.status, 200);
  const body = await res.text();
  assert.match(body, /<html lang="es" dir="ltr" class="theme-hc-dark">/);
  assert.match(body, /<h1>Preferencias<\/h1>/);
  assert.match(body, /<option value="es" selected>Espa/);
  assert.match(body, /href="\/theme\?set=hc-dark&amp;back=[^"]+" aria-current="true" data-active="true"/);
  assert.match(body, /<a href="\/demo">&larr; Volver<\/a>/);
});

test("GET /preferences rejects off-site and self-loop back targets", async () => {
  const app = createTestApp();
  for (const evil of [
    "//evil.example/phish",
    "https://evil.example/phish",
    "/\\evil.example",
    "/preferences",
    "/preferences?back=%2Fdemo",
    "/theme?set=dark",
    "/language?set=es",
  ]) {
    const res = await app.request(`http://127.0.0.1/preferences?back=${encodeURIComponent(evil)}`);
    assert.equal(res.status, 200);
    const body = await res.text();
    assert.match(body, /<p class="back-link"><a href="\/">&larr; Back<\/a><\/p>/, `rejected ${evil}`);
  }
});

test("GET /demo attaches validated back query parameter to the header Preferences link", async () => {
  const app = createTestApp();
  const res = await app.request("http://127.0.0.1/demo");
  assert.equal(res.status, 200);
  const body = await res.text();
  assert.match(body, /<a class="prefs-link" href="\/preferences\?back=%2Fdemo">/);
  assert.doesNotMatch(body, /picker-menu/);
  assert.doesNotMatch(body, /href="\/theme\?set=/);
  assert.doesNotMatch(body, /href="\/language\?set=/);
});

test("switching language or theme from /preferences preserves the originating back target", async () => {
  const app = createTestApp();
  const returnTo = "/preferences?back=%2Fdemo";

  const langRes = await app.request(
    `http://127.0.0.1/language?set=es&back=${encodeURIComponent(returnTo)}`,
  );
  assert.equal(langRes.status, 303);
  assert.equal(langRes.headers.get("location"), returnTo);
  assert.match(langRes.headers.get("set-cookie") ?? "", /pd_locale=es/);

  const themeRes = await app.request(
    `http://127.0.0.1/theme?set=hc-light&back=${encodeURIComponent(returnTo)}`,
  );
  assert.equal(themeRes.status, 303);
  assert.equal(themeRes.headers.get("location"), returnTo);
  assert.match(themeRes.headers.get("set-cookie") ?? "", /pd_theme=hc-light/);
});

test("preferencesPage sanitizes direct untrusted back values", () => {
  const html = preferencesPage({ theme: "light", back: "javascript:alert(1)" });
  assert.match(html, /<p class="back-link"><a href="\/">&larr; Back<\/a><\/p>/);
  assert.doesNotMatch(html, /javascript:/);
});

test("header marks Preferences link with aria-current on the preferences page", () => {
  const page = layout({
    title: "Preferences",
    current: "preferences",
    body: preferencesPage({ theme: "system", back: "/" }),
  });
  assert.match(page, /<a class="prefs-link" href="\/preferences" aria-current="page">/);
});
