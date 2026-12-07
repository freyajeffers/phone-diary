import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";
import { route } from "./source-bundle.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const passkeyRoute = route("/account/passkeys");

test("passkey account route uses the server-side session lifecycle", () => {
  assert.ok(passkeyRoute.length > 0, "passkey route should remain identifiable");
  assert.match(passkeyRoute, /const session = await loadSession\(c\)/);
  assert.doesNotMatch(passkeyRoute, /readSessionCookie\(c\.req\.raw\)/);
  assert.doesNotMatch(passkeyRoute, /session\.user\?\./);
  assert.match(passkeyRoute, /email: session\.email/);
  // Adding or removing a passkey is a mutation: the page must carry the double-submit
  // token, and it must come from the same request that rendered it.
  assert.match(passkeyRoute, /csrf: ensureCsrf\(c\)/);
});
