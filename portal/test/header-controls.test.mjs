import test from "node:test";
import assert from "node:assert/strict";
import { layout } from "../src/views/frame.js";
import { preferencesPage } from "../src/views/pages-preferences.js";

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

test("header renders a subtle Preferences link and no inline language or theme controls", () => {
  const page = layout({ title: "Home", email: "parent@example.com", body: "<h1>Home</h1>" });
  assert.match(page, /<a class="prefs-link" href="\/preferences">/);
  assert.match(page, />Preferences<\/span>/);
  assert.doesNotMatch(page, /picker-menu/);
  assert.doesNotMatch(page, /language-picker/);
  assert.doesNotMatch(page, /theme-picker/);
  assert.doesNotMatch(page, /class="theme-group"/);
  assert.doesNotMatch(page, /\/language\?set=/);
  assert.doesNotMatch(page, /\/theme\?set=/);
  assert.doesNotMatch(page, /Change language/);
  assert.doesNotMatch(page, /<noscript>/);
});

test("preferences page renders zero-JS language form and all six theme links", () => {
  const page = preferencesPage({ theme: "dark", back: "/demo" });
  assert.match(page, /<form class="prefs-language-form" method="get" action="\/language">/);
  assert.match(page, /<select id="pref-language" name="set">/);
  assert.match(page, /<button type="submit">Change language<\/button>/);
  for (const id of ["light", "dark", "oled", "system", "hc-light", "hc-dark"]) {
    assert.match(page, new RegExp(`href="/theme\\?set=${id}&amp;back=`));
  }
  assert.match(page, /href="\/theme\?set=dark&amp;back=[^"]+" aria-current="true" data-active="true"/);
  assert.match(page, /<p class="back-link"><a href="\/demo">&larr; Back<\/a><\/p>/);
});
