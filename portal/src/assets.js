// @ts-check
/**
 * The portal's browser-side auth glue.
 *
 * Lives in its own file because the portal ships a strict CSP (`script-src 'self'`):
 * inline handlers would be blocked, and weakening that policy for a page that shows
 * a child's activity is not a trade worth making. Configuration arrives as a JSON
 * block (`type="application/json"`), which is data — never executed — so no secret
 * or client value ever has to be interpolated into code.
 *
 * Three jobs:
 *   fragment  — OAuth implicit flow puts tokens in the URL fragment, which the
 *               server never receives; post them back for verification.
 *   passkey-signin — WebAuthn is a browser API; the SDK runs here and the resulting
 *               tokens go through the same verification endpoint.
 *   passkey-register — add a passkey to the signed-in account.
 */
export const PORTAL_AUTH_JS = `
(() => {
  const configEl = document.getElementById("pd-auth-config");
  if (!configEl) return;
  const cfg = JSON.parse(configEl.textContent || "{}");

  const showError = (message) => {
    const box = document.getElementById("pd-auth-error") || document.getElementById("passkey-error");
    if (!box) { console.error(message); return; }
    box.textContent = message;
    box.hidden = false;
  };

  // WebAuthn takes as long as the person takes. The browser is waiting for a fingerprint,
  // a face, or a security key, which is often several seconds and sometimes in another
  // window — and a disabled button is not re-announced, so the label change alone reaches
  // only the people looking at it. The region says aria-busy and a live line says what is
  // being waited for, and both are put back however the ceremony ends.
  //
  // The error is written after the region is no longer busy: an aria-busy region holds its
  // changes back, so an alert raised inside one waits for a change that may never come.
  const setBusy = (busy, message) => {
    const panel = document.getElementById("passkey-panel");
    const status = document.getElementById("passkey-status");
    if (panel) panel.setAttribute("aria-busy", busy ? "true" : "false");
    if (status) status.textContent = busy ? message : "";
  };
  const WAITING = "Waiting for passkey confirmation. Choose the passkey in your browser's prompt.";

  const post = async (path, body, csrf) => {
    const response = await fetch(path, {
      method: "POST",
      headers: { "content-type": "application/json", "x-csrf": csrf },
      body: JSON.stringify(body),
    });
    if (!response.ok) throw new Error(await response.text().catch(() => "request failed"));
    return response;
  };

  // Where to go after the session is issued. The server remembers the page that asked
  // for sign-in (it was about to redirect there anyway) and hands it back as a relative
  // path it has already validated; anything else falls back to the portal home, so a bug
  // in either half cannot become a redirect off the site.
  const nextPath = async (response) => {
    try {
      const body = await response.json();
      const next = body && typeof body.next === "string" ? body.next : "";
      return next.charAt(0) === "/" && next.charAt(1) !== "/" ? next : "/";
    } catch (err) {
      return "/";
    }
  };

  const client = () => window.supabase.createClient(cfg.supabaseUrl, cfg.anonKey, {
    auth: { persistSession: false, detectSessionInUrl: false },
  });

  const actions = {
    // Tokens in the fragment: clear them from the URL first, then exchange.
    fragment: async () => {
      const params = new URLSearchParams(location.hash.slice(1));
      const access = params.get("access_token");
      const refresh = params.get("refresh_token");
      if (!access || !refresh) {
        showError("That sign-in link did not include a session.");
        return;
      }
      history.replaceState(null, "", "/auth/callback");
      const done = await post("/auth/session", { access_token: access, refresh_token: refresh }, cfg.csrf);
      location.replace(await nextPath(done));
    },

    "passkey-signin": () => {
      const button = document.getElementById("passkey-signin");
      if (!button) return;
      button.addEventListener("click", async () => {
        // Nothing used to change while the browser waited, so a click that had worked
        // looked exactly like one that had not.
        const originalLabel = button.textContent || "Sign in with a passkey";
        button.disabled = true;
        button.textContent = "Waiting for passkey confirmation…";
        setBusy(true, WAITING);
        try {
          const { data, error } = await client().auth.signInWithPasskey();
          if (error || !data?.session) throw new Error(error?.message || "No passkey was used.");
          const done = await post("/auth/session", {
            access_token: data.session.access_token,
            refresh_token: data.session.refresh_token,
          }, cfg.csrf);
          location.replace(await nextPath(done));
        } catch (err) {
          button.disabled = false;
          button.textContent = originalLabel;
          setBusy(false);
          showError(String(err && err.message ? err.message : err));
        }
      });
    },

    "passkey-register": () => {
      const button = document.getElementById("passkey-register");
      if (!button) return;
      button.addEventListener("click", async () => {
        const originalLabel = button.textContent || "Add a passkey";
        button.disabled = true;
        button.textContent = "Waiting for passkey confirmation…";
        setBusy(true, WAITING);
        try {
          const bootstrap = await fetch("/auth/session/token", { headers: { "x-csrf": cfg.csrf } });
          if (!bootstrap.ok) throw new Error("Sign in again before adding a passkey.");
          const { access_token, refresh_token } = await bootstrap.json();

          const supabase = client();
          await supabase.auth.setSession({ access_token, refresh_token });
          const { error } = await supabase.auth.registerPasskey({
            friendlyName: navigator.platform || "This device",
          });
          if (error) throw new Error(error.message);
          // Deliberately still busy: the page is about to be replaced by the list this
          // passkey now appears in, and a panel that says "not busy" as it reloads would
          // announce the opposite of what is happening.
          location.reload();
        } catch (err) {
          button.disabled = false;
          button.textContent = originalLabel;
          setBusy(false);
          showError(String(err && err.message ? err.message : err));
        }
      });
    },
  };

  const run = actions[cfg.action];
  if (!run) return;
  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", run);
  } else {
    run();
  }
})();
`;

/**
 * The device page's live refresh — a progressive enhancement, never a dependency.
 *
 * The page it runs on is complete without it: every fact, table and form is rendered by
 * the server, and this script's whole job is to replace regions that already have content
 * with a newer copy of themselves from `/live`. Three rules keep it on that side of the
 * line, and `portal/test/zero-js-contract.test.mjs` and the browser gate in
 * `portal/test/nojs/` fail the build if any of them drifts:
 *
 *   1. Opt-in. The script does nothing at all unless the document carries a
 *      `[data-refresh-url]` marker, which the server renders only for a page it also gives
 *      the script tag (`views/live-refresh.js` produces both from one URL).
 *   2. No content of its own. It writes to exactly one element — the status region marked
 *      `[data-refresh-status][data-enhance-only]`, which the server ships hidden and empty
 *      — and everything else it touches comes from the fetched fragment.
 *   3. No claim the page cannot keep. With no script, the markup carries a `<noscript>`
 *      sentence pointing at reload; the "live updates are on" sentence is written here,
 *      by the code that then does it.
 *
 * The session remains in the HttpOnly cookie; this asset never receives a token.
 */
export const PORTAL_REFRESH_JS = `
(() => {
  const initial = document.querySelector("[data-refresh-url]");
  if (!initial) return;
  const status = document.querySelector("[data-refresh-status]");
  const intervalMs = 15000;
  let timer = null;
  let busy = false;
  let stopped = false;
  let failures = 0;

  const say = (message) => {
    if (!status) return;
    // The server ships this region hidden: with no script there is nothing true to put in
    // it, and the page carries a <noscript> sentence instead. The first thing this script
    // does with it is unhide it, so the claim that updates are on is made by the code that
    // is about to update something.
    status.hidden = false;
    status.textContent = message;
  };

  const schedule = (delay = intervalMs) => {
    if (stopped) return;
    clearTimeout(timer);
    timer = setTimeout(refresh, delay);
  };

  // A <details> keeps its open state on the node, not in its markup, so replacing the
  // fragment shut every panel the parent had opened. Identify each one by stable id,
  // an explicit key, or the summary it is labelled with, and reopen the same ones
  // before the swap takes the old nodes away.
  const detailsLabel = (node, index) => {
    const summary = node.querySelector(":scope > summary");
    const text = summary && summary.textContent ? summary.textContent.replace(/\\s+/g, " ").trim() : "";
    return node.id || node.getAttribute("data-details-key") || text || \`#\${index}\`;
  };

  const openDetails = (root) => {
    const labels = new Set();
    const nodes = root.querySelectorAll("details");
    for (let index = 0; index < nodes.length; index += 1) {
      if (nodes[index].open) labels.add(detailsLabel(nodes[index], index));
    }
    return labels;
  };

  const restoreOpenDetails = (next, labels) => {
    if (labels.size === 0) return;
    const nodes = next.querySelectorAll("details");
    for (let index = 0; index < nodes.length; index += 1) {
      if (labels.has(detailsLabel(nodes[index], index))) nodes[index].open = true;
    }
  };

  const replaceInertFragment = (markup) => {
    const parsed = new DOMParser().parseFromString(markup, "text/html");
    for (const current of document.querySelectorAll("[data-refresh-target]")) {
      if (current.contains(document.activeElement)) continue;
      const id = current.getAttribute("data-refresh-target");
      const next = parsed.querySelector(\`[data-refresh-target="\${CSS.escape(id)}"]\`);
      if (!next) continue;
      restoreOpenDetails(next, openDetails(current));
      current.replaceWith(next);
    }
  };

  // An expired session is answered with a 303 to /sign-in. Left alone, fetch follows
  // that silently and hands back a 200 carrying the sign-in page, so the 401/403 guard
  // below never fires and the banner claims a refresh that never happened.
  // redirect: "manual" turns the redirect into an opaque response (status 0, type
  // "opaqueredirect") instead of following it; a server whose redirect is visible
  // rather than opaque is caught by the status list. Neither carries a fragment to
  // paint, so the only correct move is to stop rather than keep claiming freshness.
  const REDIRECT_STATUSES = [301, 302, 303, 307, 308];
  const isRedirect = (response) =>
    response.type === "opaqueredirect" || REDIRECT_STATUSES.includes(response.status);

  const refresh = async () => {
    if (busy || stopped || document.hidden) {
      schedule();
      return;
    }
    busy = true;
    try {
      const root = document.querySelector("[data-refresh-url]");
      const url = root?.getAttribute("data-refresh-url");
      if (!url) {
        stopped = true;
        return;
      }
      const response = await fetch(url, {
        credentials: "same-origin",
        headers: { accept: "text/html" },
        cache: "no-store",
        redirect: "manual",
      });
      if (isRedirect(response)) {
        stopped = true;
        say("Your session expired or the page has moved on; reload to sign in again.");
        return;
      }
      if (response.status === 401 || response.status === 403) {
        stopped = true;
        say("Your session expired; reload this page to sign in again.");
        return;
      }
      if (!response.ok) throw new Error(\`refresh \${response.status}\`);
      replaceInertFragment(await response.text());
      failures = 0;
      say(\`Updated just now at \${new Date().toLocaleTimeString()}.\`);
    } catch (_) {
      failures += 1;
      say(failures >= 3 ? "Unable to refresh; reload to retry." : "Refresh delayed; will retry.");
    } finally {
      busy = false;
      if (!stopped) schedule(Math.min(intervalMs * 4, intervalMs * 2 ** failures));
    }
  };

  document.addEventListener("visibilitychange", () => {
    if (!document.hidden) schedule(0);
  });
  // Only now does the page claim to be live: the marker was found, the status region has
  // been unhidden, and the first refresh is about to be scheduled.
  say(\`Live updates are on while this page is visible; it refreshes every \${intervalMs / 1000} seconds.\`);
  schedule(intervalMs);
})();
`;
