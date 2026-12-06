import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";

const here = dirname(fileURLToPath(import.meta.url));
const source = readFileSync(join(here, "../src/index.js"), "utf8");
const start = source.indexOf('app.get("/account/passkeys"');
const end = source.indexOf("// Vendored from our own dependencies", start);
const passkeyRoute = source.slice(start, end);

test("passkey account route uses the server-side session lifecycle", () => {
  assert.ok(start >= 0 && end > start, "passkey route should remain identifiable");
  assert.match(passkeyRoute, /const session = await loadSession\(c\)/);
  assert.doesNotMatch(passkeyRoute, /readSessionCookie\(c\.req\.raw\)/);
  assert.doesNotMatch(passkeyRoute, /session\.user\?\./);
  assert.match(passkeyRoute, /email: session\.email/);
  // Adding or removing a passkey is a mutation: the page must carry the double-submit
  // token, and it must come from the same request that rendered it.
  assert.match(passkeyRoute, /csrf: ensureCsrf\(c\)/);
});
