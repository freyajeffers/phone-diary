import test from "node:test";
import assert from "node:assert/strict";
import { layout } from "../src/views/frame.js";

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

test("language and theme switchers are zero-JS custom dropdowns with direct links and no submit buttons", () => {
  const page = layout({ title: "Home", email: "parent@example.com", body: "<h1>Home</h1>" });
  assert.match(page, /<details class="picker-menu language-picker">/);
  assert.match(page, /<a href="\/language\?set=en" data-active="true">/);
  assert.match(page, /<a href="\/language\?set=es">/);
  assert.match(page, /<details class="picker-menu theme-picker">/);
  assert.match(page, /<a href="\/theme\?set=system">/);
  assert.match(page, /<a href="\/theme\?set=dark">/);
  assert.doesNotMatch(page, /class="theme-group"/);
  assert.doesNotMatch(page, /Change language/);
  assert.doesNotMatch(page, /<noscript>/);
});
