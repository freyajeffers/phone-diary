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
 * Two jobs, and neither of them is "hold a token":
 *
 *   passkey-signin — WebAuthn is a browser API, so the assertion happens here. The result is
 *                    a session the provider minted; only its refresh token is posted back,
 *                    and the server spends that at GoTrue rather than believing it.
 *   passkey-register — the same, reversed: this page asks the server for a challenge, runs
 *                    the ceremony the browser insists on running, and posts the attestation
 *                    back for the server to forward. No access token is ever fetched here.
 *
 * The OAuth implicit flow that used to be a third job is gone (`R9-PT-02`): tokens in a URL
 * fragment are readable by every script on the page, and a handler that posted them back made
 * page JavaScript the thing that decided who was signed in.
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
  const WEB_AUTHN_FALLBACK = "Adding a passkey needs JavaScript and WebAuthn support. You can still sign in with an email link or your Google account, and a passkey you already have keeps working.";

  const showWebAuthnFallback = (button) => {
    button.disabled = true;
    button.setAttribute("aria-disabled", "true");
    setBusy(false);
    showError(WEB_AUTHN_FALLBACK);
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
    auth: { persistSession: false, detectSessionInUrl: false, flowType: "pkce" },
  });

  // ---------------------------------------------------------------------------
  // WebAuthn plumbing. The server hands out the challenge as base64url, which is what
  // JSON can carry; the browser wants buffers. Both directions are here rather than in a
  // library because they are four lines each and each one is a place a bug becomes a
  // credential in the wrong place.
  // ---------------------------------------------------------------------------
  const toBuffer = (value) => {
    const normal = String(value || "").replace(/-/g, "+").replace(/_/g, "/");
    const padded = normal + "=".repeat((4 - (normal.length % 4)) % 4);
    const binary = atob(padded);
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i += 1) bytes[i] = binary.charCodeAt(i);
    return bytes.buffer;
  };
  const toBase64Url = (buffer) => {
    const bytes = new Uint8Array(buffer);
    let binary = "";
    for (let i = 0; i < bytes.length; i += 1) binary += String.fromCharCode(bytes[i]);
    return btoa(binary).replace(/\\+/g, "-").replace(/\\//g, "_").replace(/=+$/, "");
  };

  /**
   * The server's JSON options, as the dictionary navigator.credentials.create() takes.
   *
   * Native parseCreationOptionsFromJSON does this when the browser has it (Chrome 132+,
   * Safari 18+); the fallback is the same conversion the SDK used to perform.
   */
  const creationOptions = (options) => {
    if (typeof PublicKeyCredential !== "undefined" &&
        typeof PublicKeyCredential.parseCreationOptionsFromJSON === "function") {
      return PublicKeyCredential.parseCreationOptionsFromJSON(options);
    }
    const publicKey = Object.assign({}, options);
    publicKey.challenge = toBuffer(options.challenge);
    publicKey.user = Object.assign({}, options.user, { id: toBuffer(options.user.id) });
    if (Array.isArray(options.excludeCredentials)) {
      publicKey.excludeCredentials = options.excludeCredentials.map((entry) =>
        Object.assign({}, entry, { id: toBuffer(entry.id) }));
    }
    return publicKey;
  };

  /** The attestation, in the JSON shape GoTrue verifies. */
  const attestation = (credential) => {
    if (typeof credential.toJSON === "function") return credential.toJSON();
    return {
      id: credential.id,
      rawId: toBase64Url(credential.rawId),
      type: credential.type,
      response: {
        attestationObject: toBase64Url(credential.response.attestationObject),
        clientDataJSON: toBase64Url(credential.response.clientDataJSON),
        transports: credential.response.getTransports ? credential.response.getTransports() : undefined,
      },
      clientExtensionResults: credential.getClientExtensionResults(),
      authenticatorAttachment: credential.authenticatorAttachment || undefined,
    };
  };

  const actions = {
    "passkey-signin": () => {
      const button = document.getElementById("passkey-signin");
      if (!button) return;
      if (typeof window.PublicKeyCredential !== "function") {
        showWebAuthnFallback(button);
        return;
      }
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
          // Only the refresh token: the server spends it at GoTrue and mints its own
          // access token, so nothing here decides who is signed in.
          const done = await post("/auth/session", { refresh_token: data.session.refresh_token }, cfg.csrf);
          location.replace(await nextPath(done));
        } catch (err) {
          button.disabled = false;
          button.textContent = originalLabel;
          setBusy(false);
          showError(String(err && err.message ? err.message : err));
        }
      });
    },

    // Split custody: assert a passkey the account already has, so the server can mint the
    // five-minute ticket that unlocks adding another one. The assertion is a sign-in for a
    // moment, and the server only mints a ticket if the account it resolves to is the one
    // already signed in — so this cannot be used to switch accounts.
    "passkey-stepup": () => {
      const button = document.getElementById("passkey-stepup");
      if (!button) return;
      button.addEventListener("click", async () => {
        const originalLabel = button.textContent || "Confirm it's you with a passkey";
        button.disabled = true;
        button.textContent = "Waiting for passkey confirmation…";
        setBusy(true, WAITING);
        try {
          const { data, error } = await client().auth.signInWithPasskey();
          if (error || !data?.session) throw new Error(error?.message || "No passkey was used.");
          await post("/account/passkeys/step-up", { refresh_token: data.session.refresh_token }, cfg.csrf);
          location.reload();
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
      if (typeof window.PublicKeyCredential !== "function") {
        showWebAuthnFallback(button);
        return;
      }
      button.addEventListener("click", async () => {
        const originalLabel = button.textContent || "Add a passkey";
        button.disabled = true;
        button.textContent = "Waiting for passkey confirmation…";
        setBusy(true, WAITING);
        try {
          const response = await post("/account/passkeys/registration", {}, cfg.csrf);
          const started = await response.json();
          const credential = await navigator.credentials.create({
            publicKey: creationOptions(started.options),
          });
          if (!credential) throw new Error("No passkey was created.");
          await post("/account/passkeys/registration/verify", {
            challenge_id: started.challenge_id,
            credential: attestation(credential),
          }, cfg.csrf);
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
  let lastScrollAt = 0;

  // Fragment replacement can change the height above a reader's finger. Do not swap the
  // page while a gesture is active, and restore the document position if layout anchoring
  // still moved it when an idle refresh completes.
  document.addEventListener("scroll", () => {
    lastScrollAt = (globalThis.performance?.now?.() ?? Date.now());
  }, { passive: true });
  const recentlyScrolled = () => (globalThis.performance?.now?.() ?? Date.now()) - lastScrollAt < 300;
  const pageScrollY = () => typeof globalThis.scrollY === "number" ? globalThis.scrollY : 0;
  const pageScrollX = () => typeof globalThis.scrollX === "number" ? globalThis.scrollX : 0;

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
    if (recentlyScrolled()) {
      schedule(1000);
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
      if (recentlyScrolled()) {
        schedule(1000);
        return;
      }
      const scrollY = pageScrollY();
      replaceInertFragment(await response.text());
      if (!recentlyScrolled() && Math.abs(pageScrollY() - scrollY) > 1 && typeof globalThis.scrollTo === "function") {
        globalThis.scrollTo({ top: scrollY, left: pageScrollX(), behavior: "auto" });
      }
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

/**
 * The co-signing glue: creating a parent's hardware key, and asserting one over a
 * challenge.
 *
 * The same discipline as `PORTAL_AUTH_JS` and for the same reason (the portal ships
 * `script-src 'self'`): nothing inline, configuration arrives as `application/json`, and
 * the script never receives a token. It is also strictly an enhancement:
 *
 *   * a household's recovery path is an offline Ed25519 key card, and the pages it appears
 *     on render the exact bytes to sign plus a textarea for the signature, so a browser with
 *     scripts off can still complete a co-sign;
 *   * every region this script writes is marked `data-enhance-only` and ships hidden or
 *     empty, which is what `portal/test/zero-js-contract.test.mjs` and the zero-JS parity
 *     gate check.
 *
 * Two jobs, chosen by the config block's `action`:
 *
 *   custody-register — ask the server for a challenge, run `navigator.credentials.create()`,
 *                      and post the attestation back for the server to decode;
 *   cosign           — run `navigator.credentials.get()` over the challenge the page shows,
 *                      and fill in the hidden fields the form posts.
 */
export const PORTAL_COSIGN_JS = `
(() => {
  const configEl = document.getElementById("pd-custody-config") || document.getElementById("pd-cosign-config");
  if (!configEl) return;
  const cfg = JSON.parse(configEl.textContent || "{}");

  const showError = (message) => {
    const box = document.getElementById("pd-custody-error") || document.getElementById("pd-cosign-error");
    if (!box) { console.error(message); return; }
    box.textContent = message;
    box.hidden = false;
  };
  const setBusy = (busy, message) => {
    const panel = document.getElementById("pd-cosign-panel");
    const status = document.getElementById("pd-custody-status") || document.getElementById("pd-cosign-status");
    if (panel) panel.setAttribute("aria-busy", busy ? "true" : "false");
    if (status) status.textContent = busy ? message : "";
  };
  const WAITING = "Waiting for your key. Choose it in your browser's prompt.";

  const toBuffer = (value) => {
    const normal = String(value || "").replace(/-/g, "+").replace(/_/g, "/");
    const padded = normal + "=".repeat((4 - (normal.length % 4)) % 4);
    const binary = atob(padded);
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i += 1) bytes[i] = binary.charCodeAt(i);
    return bytes.buffer;
  };
  const toBase64Url = (buffer) => {
    const bytes = new Uint8Array(buffer);
    let binary = "";
    for (let i = 0; i < bytes.length; i += 1) binary += String.fromCharCode(bytes[i]);
    return btoa(binary).replace(/\\+/g, "-").replace(/\\//g, "_").replace(/=+$/, "");
  };

  const postJson = async (path, body) => {
    const response = await fetch(path, {
      method: "POST",
      headers: { "content-type": "application/json", "x-csrf": cfg.csrf },
      body: JSON.stringify(body),
    });
    const payload = await response.json().catch(() => ({}));
    if (!response.ok) throw new Error(payload.error || "request failed");
    return payload;
  };

  const actions = {
    "custody-register": () => {
      const button = document.getElementById("pd-custody-register");
      if (!button) return;
      button.addEventListener("click", async () => {
        const original = button.textContent || "Create a hardware key";
        button.disabled = true;
        button.textContent = "Waiting for your key…";
        setBusy(true, WAITING);
        try {
          const started = await postJson(cfg.challengeUrl, {});
          const credential = await navigator.credentials.create({
            publicKey: {
              challenge: toBuffer(started.challenge),
              rp: { id: started.rpId, name: "Phone Diary" },
              user: {
                id: toBuffer(cfg.csrf).slice(0, 32),
                name: "parent",
                displayName: "Parent",
              },
              pubKeyCredParams: [{ type: "public-key", alg: -7 }],
              authenticatorSelection: {
                userVerification: "required",
                residentKey: "preferred",
                requireResidentKey: false,
              },
              timeout: 120000,
              attestation: "none",
            },
          });
          if (!credential) throw new Error("No key was created.");
          await postJson(cfg.keysUrl, {
            label: "",
            credential: {
              rawId: toBase64Url(credential.rawId),
              response: {
                attestationObject: toBase64Url(credential.response.attestationObject),
                clientDataJSON: toBase64Url(credential.response.clientDataJSON),
              },
            },
          });
          location.href = cfg.keysUrl + "?notice=key-added";
        } catch (err) {
          button.disabled = false;
          button.textContent = original;
          setBusy(false, "");
          showError(String(err && err.message ? err.message : err));
        }
      });
    },

    cosign: () => {
      const button = document.getElementById("pd-cosign-button");
      if (!button) return;
      const confirmInput = document.getElementById("cosign_confirm");
      const fold = (value) => String(value || "").normalize("NFKC").replace(/\\s+/g, " ").trim().toLowerCase();
      const matchesConfirm = (typed, expected) => {
        const want = fold(expected);
        return want !== "" && fold(typed) === want;
      };
      if (confirmInput && cfg.confirmPhrase) {
        const sync = () => {
          button.disabled = !matchesConfirm(confirmInput.value, cfg.confirmPhrase);
        };
        confirmInput.addEventListener("input", sync);
        sync();
      }
      button.addEventListener("click", async () => {
        if (cfg.confirmPhrase && confirmInput && !matchesConfirm(confirmInput.value, cfg.confirmPhrase)) {
          showError("Type the name exactly as shown before signing.");
          return;
        }
        const keyField = document.getElementById("pd-cosign-key");
        const keyId = keyField ? keyField.value : "";
        if (!keyId) { showError("Choose which of your keys to sign with."); return; }
        const original = button.textContent || "Sign with this key";
        button.disabled = true;
        button.textContent = "Waiting for your key…";
        setBusy(true, WAITING);
        try {
          const assertion = await navigator.credentials.get({
            publicKey: {
              challenge: toBuffer(cfg.challenge),
              rpId: cfg.rpId || undefined,
              userVerification: "required",
              timeout: 120000,
            },
          });
          if (!assertion) throw new Error("No key was used.");
          const fields = {
            cosign_key_id: keyId,
            cosign_scheme: "webauthn_es256",
            cosign_signature: toBase64Url(assertion.response.signature),
            cosign_authenticator_data: toBase64Url(assertion.response.authenticatorData),
            cosign_client_data: toBase64Url(assertion.response.clientDataJSON),
          };
          for (const [name, value] of Object.entries(fields)) {
            const input = document.querySelector('[name="' + name + '"]');
            if (input) input.value = value;
          }
          const select = document.querySelector('select[name="cosign_key_id"]');
          if (select) select.value = keyId;
          // Deliberately left busy: the form is about to submit, and a panel that said
          // "not busy" as it did would announce the opposite of what is happening.
          document.querySelector('form.stack')?.requestSubmit();
        } catch (err) {
          button.disabled = false;
          button.textContent = original;
          setBusy(false, "");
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
 * The recovery code's countdown, as a progressive enhancement.
 *
 * The page already says when the code expires twice without this script: a whole
 * phrase ("in 14 minutes") and an exact `<time>` the browser can read. What a parent
 * watching a code about to lapse cannot do with a static sentence is see it tick, so
 * this rewrites the phrase once a second and stops at zero with the sentence the server
 * would have rendered for an expired code. It writes only into the element carrying
 * `data-expires-at`, which ships with its server-rendered text inside it, so a browser
 * with scripts off loses the ticking and nothing else.
 */
export const PORTAL_COUNTDOWN_JS = `
(() => {
  const nodes = document.querySelectorAll("[data-expires-at]");
  if (nodes.length === 0) return;
  const pad = (n) => String(n).padStart(2, "0");
  const say = (seconds) => {
    if (seconds <= 0) return "expired";
    const m = Math.floor(seconds / 60);
    const s = seconds % 60;
    if (m >= 60) {
      const h = Math.floor(m / 60);
      return h + "h " + pad(m % 60) + "m left";
    }
    return m + "m " + pad(s) + "s left";
  };
  const tick = () => {
    const now = Date.now();
    for (const node of nodes) {
      const deadline = Date.parse(node.getAttribute("data-expires-at") || "");
      if (!Number.isFinite(deadline)) continue;
      const seconds = Math.max(0, Math.round((deadline - now) / 1000));
      const phrase = node.querySelector("[data-countdown]");
      if (!phrase) continue;
      phrase.hidden = false;
      phrase.textContent = " " + say(seconds);
      if (seconds <= 0) {
        node.setAttribute("data-expired", "1");
        // The code is no longer usable: say so and take the controls that would spend it
        // out of the tab order rather than leaving a button that answers an error.
        for (const control of document.querySelectorAll("[data-recovery-form] button, [data-recovery-replace] button")) {
          control.disabled = true;
        }
      }
    }
  };
  tick();
  const timer = setInterval(tick, 1000);
  document.addEventListener("visibilitychange", () => {
    if (document.hidden) clearInterval(timer);
  });
})();
`;

/**
 * One-click copy for the one-time invite link on `/household`.
 *
 * Strictly an enhancement under `script-src 'self'`: without scripts the invite URL is
 * rendered inside `<code class="invite">` and can be selected and copied manually.
 */
export const PORTAL_INVITE_COPY_JS = `
(() => {
  const button = document.querySelector("[data-copy-invite]");
  if (!button) return;
  const panel = button.closest("#invite") || document;
  const code = panel.querySelector("code.invite");
  const status = panel.querySelector("[data-copy-status]");
  const say = (message) => {
    if (!status) return;
    status.hidden = false;
    status.textContent = message;
  };
  button.addEventListener("click", async () => {
    const text = (code && code.textContent ? code.textContent : "").trim();
    if (!text) return;
    try {
      if (navigator.clipboard && typeof navigator.clipboard.writeText === "function") {
        await navigator.clipboard.writeText(text);
        say("Invite link copied.");
        return;
      }
    } catch (_) {
      // Fall through to selection-based copy (e.g. non-HTTPS self-hosted LAN origin).
    }
    try {
      const area = document.createElement("textarea");
      area.value = text;
      area.setAttribute("readonly", "");
      area.className = "sr-only";
      document.body.appendChild(area);
      area.select();
      const ok = typeof document.execCommand === "function" && document.execCommand("copy");
      area.remove();
      if (ok) {
        say("Invite link copied.");
        return;
      }
    } catch (_) {
      // Fall through to manual copy hint.
    }
    say("Copy failed. Select the invite link above and copy it manually.");
  });
})();
`;

/**
 * Client-side JSON policy file import and raw-mode helper for `/policy/advanced`.
 *
 * Strictly an enhancement under `script-src 'self'`: reads a chosen `.json` file into the
 * existing `raw_body` textarea and flips the hidden `mode` input to `"raw"` whenever
 * `raw_body` contains text, so all imported documents flow through `postPolicy`'s existing
 * raw-mode validation, safety linter, signing, optimistic lock, and split-custody co-sign.
 */
export const PORTAL_POLICY_IMPORT_JS = `
(() => {
  const textarea = document.querySelector('textarea[name="raw_body"]');
  if (!textarea) return;
  const form = textarea.form || textarea.closest("form");
  const modeInput = form ? form.querySelector('input[name="mode"]') : null;
  const fileInput = document.querySelector("[data-policy-import-file]");
  const status = document.querySelector("[data-policy-import-status]");

  const say = (message) => {
    if (!status) return;
    status.hidden = false;
    status.textContent = message;
  };

  const syncMode = () => {
    if (!modeInput) return;
    modeInput.value = textarea.value.trim().length > 0 ? "raw" : "editor";
  };

  textarea.addEventListener("input", syncMode);
  if (form) form.addEventListener("submit", syncMode);
  syncMode();

  if (fileInput) {
    fileInput.addEventListener("change", async () => {
      const file = fileInput.files && fileInput.files[0];
      if (!file) return;
      try {
        const text = await file.text();
        const parsed = JSON.parse(text);
        textarea.value = JSON.stringify(parsed, null, 2);
        syncMode();
        const details = textarea.closest("details");
        if (details) details.open = true;
        say("Loaded " + file.name + ". Review and press Publish.");
      } catch (_) {
        say("That file is not valid JSON.");
      }
    });
  }
})();
`;

