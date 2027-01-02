import test from "node:test";
import assert from "node:assert/strict";
import { layout } from "../src/views/frame.js";
import { runWithLocale } from "../src/i18n/index.js";

test("brand title links to dashboard when signed in and sign-in when signed out", () => {
  const signedOut = layout({ title: "Sign in", body: "<h1>Sign in</h1>" });
  assert.match(signedOut, /<a class="brand-link" href="\/sign-in"><strong>Phone Diary<\/strong><\/a>/);

  const signedIn = layout({ title: "Home", email: "parent@example.com", body: "<h1>Home</h1>" });
  assert.match(signedIn, /<a class="brand-link" href="\/"><strong>Phone Diary<\/strong><\/a>/);
});

test("account pages render a navigation dropdown menu", () => {
  const account = layout({
    title: "Account",
    email: "parent@example.com",
    current: "account",
    body: "<h1>Account</h1>",
  });
  assert.match(account, /<details class="nav-drawer">/);
  assert.match(account, /href="\/account"/);
  assert.match(account, /href="\/account\/passkeys"/);
  assert.match(account, /href="\/account\/sessions"/);
});

test("language and theme switchers are consolidated into one zero-JS Display & language popover", () => {
  const page = layout({ title: "Home", email: "parent@example.com", body: "<h1>Home</h1>" });
  assert.match(page, /<details class="prefs-menu">/);
  assert.match(page, /<summary>Display & language<\/summary>/);
  assert.match(page, /<form class="prefs-language" method="get" action="\/language">/);
  assert.match(page, /<select id="pd-language" name="set">/);
  assert.match(page, /<option value="en" selected>English<\/option>/);
  assert.match(page, /<option value="es">Español<\/option>/);
  assert.match(page, /<button type="submit" class="prefs-submit">Change language<\/button>/);
  for (const name of ["light", "dark", "oled", "system", "hc-light", "hc-dark"]) {
    assert.match(page, new RegExp(`<a href="/theme\\?set=${name}">`));
  }
  assert.match(page, />Contrast light<\/a>/);
  assert.match(page, />Contrast dark<\/a>/);
  assert.doesNotMatch(page, /class="theme-group"/);
  assert.doesNotMatch(page, /class="picker-menu language-picker"/);
  assert.doesNotMatch(page, /class="picker-menu theme-picker"/);
  assert.doesNotMatch(page, /<noscript>/);

  const spanish = runWithLocale("es", () => layout({ title: "Inicio", body: "<h1>Inicio</h1>" }));
  assert.match(spanish, /<summary>Pantalla e idioma<\/summary>/);
  assert.match(spanish, /<option value="es" selected>Español<\/option>/);
  assert.match(spanish, /<button type="submit" class="prefs-submit">Cambiar idioma<\/button>/);
  assert.match(spanish, />Contraste claro<\/a>/);
  assert.match(spanish, />Contraste oscuro<\/a>/);
});
