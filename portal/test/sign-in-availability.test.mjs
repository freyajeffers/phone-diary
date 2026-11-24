import assert from "node:assert/strict";
import { test } from "node:test";

import { signInPage } from "../src/views.js";

// The deployed portal has no mail service yet. Saying "check your email" there is a
// promise the product cannot keep: the message is accepted, nothing is sent, and the
// parent waits. The page has to state what actually works.
test("email sign-in is offered by default", () => {
  const html = signInPage({ csrf: "t" });
  assert.match(html, /Email me a link/);
  assert.match(html, /Send the link/);
  assert.doesNotMatch(html, /not available on this portal yet/);
});

test("when the portal cannot send mail, it says so instead of offering a form", () => {
  const html = signInPage({ csrf: "t", emailSignIn: false });
  assert.doesNotMatch(html, /name="email"/, "no field that cannot work");
  assert.doesNotMatch(html, /Send the link/);
  assert.match(html, /Email sign-in is not available on this portal yet/);
  assert.match(html, /Continue with Google/, "and names the route that does work");
});

test("the lede stops promising a link it cannot send", () => {
  const html = signInPage({ csrf: "t", emailSignIn: false });
  assert.doesNotMatch(html, /Use a link/);
  assert.match(html, /Use your Google account or a passkey/);
});
