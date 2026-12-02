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

  const post = async (path, body, csrf) => {
    const response = await fetch(path, {
      method: "POST",
      headers: { "content-type": "application/json", "x-csrf": csrf },
      body: JSON.stringify(body),
    });
    if (!response.ok) throw new Error(await response.text().catch(() => "request failed"));
    return response;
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
      await post("/auth/session", { access_token: access, refresh_token: refresh }, cfg.csrf);
      location.replace("/");
    },

    "passkey-signin": () => {
      const button = document.getElementById("passkey-signin");
      if (!button) return;
      button.addEventListener("click", async () => {
        try {
          const { data, error } = await client().auth.signInWithPasskey();
          if (error || !data?.session) throw new Error(error?.message || "No passkey was used.");
          await post("/auth/session", {
            access_token: data.session.access_token,
            refresh_token: data.session.refresh_token,
          }, cfg.csrf);
          location.replace("/");
        } catch (err) {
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
          location.reload();
        } catch (err) {
          showError(String(err && err.message ? err.message : err));
          button.disabled = false;
          button.textContent = originalLabel;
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
