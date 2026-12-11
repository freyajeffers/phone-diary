// Three small hardenings that each close a way to make the portal do something it did not
// intend: a theme cookie page scripts could write, a family guard that would have blocked the
// way out of a deletion, and outbound calls with no ceiling on how long they wait.
//
// They are together because each is one line of code and one sentence of reason; splitting
// them into three files would be three files that each say "this one line matters".

import assert from "node:assert/strict";
import test from "node:test";
import { Hono } from "hono";

import { config } from "../src/env.js";
import { getTheme } from "../src/routes/public.js";
import { readSource, walkSourceFiles } from "./source-bundle.mjs";

test("the theme cookie is HttpOnly and Secure, like every other cookie", async () => {
  const app = new Hono();
  app.get("/theme", getTheme);
  const res = await app.request("http://127.0.0.1/theme?set=dark", { headers: { accept: "text/html" } });
  assert.equal(res.status, 303);
  const cookie = res.headers.get("set-cookie") ?? "";
  assert.match(cookie, /pd_theme=dark/);
  assert.match(cookie, /HttpOnly/i);
  // `Secure` follows the deployment: an http dev instance may not set it, https must.
  if (config.secureCookies) assert.match(cookie, /Secure/i);
  assert.match(cookie, /SameSite=Lax/i);
});

test("an unknown theme is not stored", async () => {
  const app = new Hono();
  app.get("/theme", getTheme);
  const res = await app.request("http://127.0.0.1/theme?set=neon", { headers: { accept: "text/html" } });
  assert.equal(res.headers.get("set-cookie"), null);
});

test("the family guard has a way out of a deletion", () => {
  // The guard sends every page of a dying family to the family page, which is right for
  // everything except the cancel route: the guard runs first, so without an exception a parent
  // who changed their mind would be redirected away from the button that undoes it.
  const source = readSource("src/routes/middleware.js");
  const guard = source.slice(source.indexOf("export async function familyGuard"));
  assert.match(guard, /delete\/cancel/, "the cancel route must be named as an exception");
});

test("every outbound fetch has a timeout", () => {
  // A fetch with no signal is a request that can hang for as long as the peer likes, on a
  // page a parent is waiting for. The scan is deliberately textual: it has to fail when
  // somebody adds a call and forgets, which is exactly the case a runtime test cannot see.
  /** @type {string[]} */
  const offenders = [];
  for (const path of walkSourceFiles()) {
    // `src/assets.js` is the *browser* bundle: its `fetch` calls run in a page against this
    // origin, where the browser's own network stack and the page's lifetime are the ceiling.
    // `AbortSignal.timeout` is available there too, but a reader of this rule should not have
    // to work out which side of the wire a string literal executes on.
    if (path === "src/assets.js") continue;
    const source = readSource(path);
    let index = source.indexOf("await fetch(");
    while (index !== -1) {
      // The call's own argument object: everything up to the matching `});`.
      const window = source.slice(index, index + 900);
      const end = window.indexOf("});");
      const call = end === -1 ? window : window.slice(0, end);
      if (!/signal\s*:/.test(call)) {
        const line = source.slice(0, index).split("\n").length;
        offenders.push(`${path}:${line}`);
      }
      index = source.indexOf("await fetch(", index + 1);
    }
  }
  assert.deepEqual(offenders, [], `these calls can hang: ${offenders.join(", ")}`);
});
