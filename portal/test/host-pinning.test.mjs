// @ts-check
// Host pinning, and the startup that refuses to be insecure.
//
// Every URL this portal emails or redirects to — a magic link, an OAuth callback, an invite
// — used to be derivable from request headers when the deployment had no public URL. A
// cacheable redirect or a poisoned `Host` is enough to send a parent to somebody else's copy
// of the sign-in page, and the invite link she forwards is then that copy's address.
//
// Two halves, and both are pinned here: a deployment states its public URL (and the startup
// fails closed without one), and a request addressed to a hostname this portal does not
// serve is refused with 421 before any handler reads it.
//
// `assertConfigured` is exercised in a child process because the configuration is read once,
// at import: a test that set `process.env` after importing `env.js` would be testing the
// import order, not the rule.

import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import test from "node:test";

import { config, isLoopbackUrl, normaliseHost } from "../src/env.js";
import { hostAllowed, hostVerdict } from "../src/routes/middleware.js";

const PORTAL = fileURLToPath(new URL("..", import.meta.url));
// The loopback entries in the allowlist are derived from the port this process listens on,
// which is the point: a development instance answers as `127.0.0.1:<its own port>`.
const LOOPBACK = `127.0.0.1:${config.port}`;

/**
 * Runs `assertConfigured()` in a fresh process with exactly the environment given.
 *
 * @param {Record<string, string>} env
 * @returns {{ok: boolean, message: string}}
 */
function configure(env) {
  const result = spawnSync(
    process.execPath,
    [
      "-e",
      "import('./src/env.js').then((m) => { m.assertConfigured(); console.log('CONFIGURED'); })" +
        "  .catch((error) => { console.log('REFUSED ' + error.message); });",
    ],
    {
      cwd: PORTAL,
      encoding: "utf8",
      env: {
        // The minimum a process needs to start at all, plus the anon key every case needs.
        PATH: process.env.PATH ?? "",
        HOME: process.env.HOME ?? "",
        SUPABASE_ANON_KEY: "anon-key-for-this-test",
        PORTAL_COMMIT: "test",
        ...env,
      },
    },
  );
  const out = String(result.stdout ?? "").trim();
  return { ok: out.includes("CONFIGURED"), message: out };
}

test("a public deployment states its URL, its host list, its CSRF key and its session key", () => {
  const configured = configure({
    PORTAL_PUBLIC_URL: "https://portal.example.org",
    PORTAL_ALLOWED_HOSTS: "portal.example.org",
    PORTAL_CSRF_SECRET: "s".repeat(44),
    PORTAL_SESSION_SECRET: "k".repeat(44),
  });
  assert.equal(configured.ok, true, configured.message);
});

test("a public URL with no allowed-hosts list is refused, and says which setting", () => {
  const refused = configure({
    PORTAL_PUBLIC_URL: "https://portal.example.org",
    PORTAL_CSRF_SECRET: "s".repeat(44),
  });
  assert.equal(refused.ok, false);
  assert.match(refused.message, /PORTAL_ALLOWED_HOSTS is required/);
});

test("a public URL that is not https is refused", () => {
  const refused = configure({
    PORTAL_PUBLIC_URL: "http://portal.example.org",
    PORTAL_ALLOWED_HOSTS: "portal.example.org",
    PORTAL_CSRF_SECRET: "s".repeat(44),
  });
  assert.equal(refused.ok, false);
  assert.match(refused.message, /must be https:\/\//);
});

test("a malformed or host-mismatched public URL is refused at startup", () => {
  for (const publicUrl of ["https://evil.example.org", "https://[broken"]) {
    const refused = configure({
      PORTAL_PUBLIC_URL: publicUrl,
      PORTAL_ALLOWED_HOSTS: "portal.example.org",
      PORTAL_CSRF_SECRET: "s".repeat(44),
      PORTAL_SESSION_SECRET: "k".repeat(44),
    });
    assert.equal(refused.ok, false, publicUrl);
    assert.match(refused.message, /PORTAL_PUBLIC_URL is invalid or not pinned/);
  }
});
test("a public URL with no CSRF key is refused: forms would die on every restart", () => {
  const refused = configure({
    PORTAL_PUBLIC_URL: "https://portal.example.org",
    PORTAL_ALLOWED_HOSTS: "portal.example.org",
    PORTAL_SESSION_SECRET: "k".repeat(44),
  });
  assert.equal(refused.ok, false);
  assert.match(refused.message, /PORTAL_CSRF_SECRET is required/);
});

test("a public URL with no session key is refused: every restart would sign everyone out", () => {
  // The session cookie is sealed with a key derived from this secret. A per-process random
  // key is right for a laptop and wrong for a service — and a service is restarted by its
  // manager without anybody deciding to sign the whole household out.
  const refused = configure({
    PORTAL_PUBLIC_URL: "https://portal.example.org",
    PORTAL_ALLOWED_HOSTS: "portal.example.org",
    PORTAL_CSRF_SECRET: "s".repeat(44),
  });
  assert.equal(refused.ok, false);
  assert.match(refused.message, /PORTAL_SESSION_SECRET is required/);
});

test("every problem is reported at once, not one per restart", () => {
  const refused = configure({ PORTAL_PUBLIC_URL: "https://portal.example.org" });
  assert.equal(refused.ok, false);
  assert.match(refused.message, /PORTAL_ALLOWED_HOSTS is required/);
  assert.match(refused.message, /PORTAL_CSRF_SECRET is required/);
  assert.match(refused.message, /PORTAL_SESSION_SECRET is required/);
});

test("a development instance still starts with nothing configured", () => {
  // The whole point of the defaults: `PORT=8091 ./run.sh` after `supabase start`.
  assert.equal(configure({}).ok, true);
  assert.equal(
    configure({
      PORT: "8091",
      PORTAL_PUBLIC_URL: "http://127.0.0.1:8091",
      PORTAL_ALLOWED_HOSTS: "127.0.0.1:8091",
    }).ok,
    true,
  );
});

test("a deployment that states no public URL is refused, even on loopback", () => {
  // Inferring "this is only a dev box" from a missing public URL is safe on a laptop and
  // dangerous for a service: the operator who forgot one line would get a public portal
  // whose links come from request headers.
  const missing = configure({ NODE_ENV: "production" });
  assert.equal(missing.ok, false);
  assert.match(missing.message, /PORTAL_PUBLIC_URL is required/);

  const loopback = configure({
    NODE_ENV: "production",
    PORTAL_PUBLIC_URL: "http://127.0.0.1:8090",
    PORTAL_ALLOWED_HOSTS: "127.0.0.1",
    PORTAL_CSRF_SECRET: "s".repeat(44),
  });
  assert.equal(loopback.ok, false);
  assert.match(loopback.message, /must name the host parents use/);

  // `PORTAL_ENV` is the same statement in this project's own vocabulary.
  assert.equal(configure({ PORTAL_ENV: "production" }).ok, false);
});

test("hosts are folded before they are compared", () => {
  // A fully-qualified name, a case difference and the default port are the same host; if
  // they were not, an operator would have to write every spelling into the list.
  assert.equal(normaliseHost("Portal.Example.ORG."), "portal.example.org");
  assert.equal(normaliseHost("portal.example.org:443"), "portal.example.org");
  assert.equal(normaliseHost("portal.example.org:80"), "portal.example.org");
  assert.equal(normaliseHost("127.0.0.1:8091"), "127.0.0.1:8091");
  assert.equal(normaliseHost("   "), "");
  // Not 443 or 80: a non-default port is part of the host.
  assert.equal(normaliseHost("portal.example.org:8090"), "portal.example.org:8090");
});

test("the loopback forms are recognised as development", () => {
  for (const url of ["http://127.0.0.1:8091", "https://localhost:8443/auth", "http://[::1]:8090"]) {
    assert.equal(isLoopbackUrl(url), true, url);
  }
  for (const url of ["https://portal.example.org", "https://localhost.example.org", "", null]) {
    assert.equal(isLoopbackUrl(url), false, String(url));
  }
});

/** @param {{host?: string, xfh?: string, xfp?: string}} headers */
function request(headers) {
  const raw = new Headers();
  if (headers.host !== undefined) raw.set("host", headers.host);
  if (headers.xfh) raw.set("x-forwarded-host", headers.xfh);
  if (headers.xfp) raw.set("x-forwarded-proto", headers.xfp);
  return new Request("http://portal.invalid/", { headers: raw });
}

test("a request addressed to a hostname this portal does not serve is refused", () => {
  // The tests run in the loopback configuration, which is what `config` holds here.
  assert.deepEqual(hostVerdict(request({ host: LOOPBACK })), { ok: true });
  assert.deepEqual(hostVerdict(request({ host: "127.0.0.1" })), { ok: true }, "a terse host is the same host");
  assert.deepEqual(hostVerdict(request({ host: `localhost:${config.port}` })), { ok: true });

  const refused = hostVerdict(request({ host: "portal.attacker.example" }));
  assert.equal(refused.ok, false);
  assert.equal(refused.status, 421, "421 is the status that means 'not this hostname'");
  assert.match(refused.sentence, /does not answer for that address/);
});

test("a request that names no host at all is refused", () => {
  // HTTP/1.0 and a hand-written request can omit it; there is nothing to pin the answer to.
  const refused = hostVerdict(request({}));
  assert.equal(refused.ok, false);
  assert.equal(refused.status, 400);
});

test("a forwarded host must also be one this portal serves", () => {
  assert.deepEqual(hostVerdict(request({ host: LOOPBACK, xfh: LOOPBACK })), { ok: true });
  // A chain can name several; one entry nobody configured is a request that arrived through
  // something unexpected.
  const refused = hostVerdict(request({ host: LOOPBACK, xfh: `${LOOPBACK}, evil.example` }));
  assert.equal(refused.ok, false);
  assert.equal(refused.status, 421);
});

test("a forwarded protocol has to be one a browser can follow", () => {
  assert.deepEqual(hostVerdict(request({ host: LOOPBACK, xfp: "https" })), { ok: true });
  assert.deepEqual(hostVerdict(request({ host: LOOPBACK, xfp: "https, http" })), { ok: true });
  const refused = hostVerdict(request({ host: LOOPBACK, xfp: "file" }));
  assert.equal(refused.ok, false);
  assert.equal(refused.status, 400);
});

test("the allowlist is what the process was configured with, not what a request claims", () => {
  // `hostAllowed` reads the derived allowlist; nothing here takes a host from a header and
  // adds it. That is the property a poisoned `Host` would need to break.
  assert.equal(hostAllowed(LOOPBACK), true);
  assert.equal(hostAllowed(`localhost:${config.port}`), true);
  assert.equal(hostAllowed(`127.0.0.1:${config.port + 1}`), false, "another port is another server");
  assert.equal(hostAllowed("evil.example"), false);
  assert.equal(hostAllowed(""), false);
});
