// @ts-check
// The phone's offline parent code, as the device page and its result page draw it.

import { t } from "../i18n/index.js";
import { BREAKGLASS_SCOPES, breakGlassScopeLabel, breakGlassSecondsLeft } from "../lib/breakglass.js";
import { escapeHtml } from "../lib/format.js";

/**
 * The disclosure on the device page.
 *
 * Collapsed, because the ordinary way to lift a block is a tap on the phone and this is
 * the exception for when the server is unreachable. When the phone has not registered a
 * seed the section says so and offers nothing: a form whose submission would always fail
 * is worse than an honest wait.
 *
 * @param {any} opts
 */
export function breakGlassSection({ device, family, csrf, status, error = "", readOnly = false }) {
  const registered = Boolean(status?.registered);
  // The RPC always sends created_at with a registered row; a missing one is a shape this
  // page does not know, and a dangling "registered on ." would be worse than silence.
  const since = status?.created_at ? String(status.created_at).slice(0, 10) : "";

  if (readOnly) {
    return `<details class="panel">
  <summary>Offline parent code</summary>
  <p class="meta">${t("body.breakglass.1")}</p>
</details>`;
  }

  const form = `<form class="row" method="post" action="/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}/breakglass">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <label for="breakglass_scope">${t("body.breakglass.2")}</label>
  <select id="breakglass_scope" name="scope">
    ${BREAKGLASS_SCOPES.map(
      (scope) => `<option value="${escapeHtml(scope.id)}">${escapeHtml(scope.label)}</option>`,
    ).join("\n    ")}
  </select>
  <button type="submit">Get a code</button>
</form>
<p class="meta">${t("body.breakglass.3")}</p>`;

  return `<details class="panel" id="breakglass">
  <summary>Offline parent code</summary>
  ${error ? `<div class="notice bad" role="alert"><p>${escapeHtml(error)}</p></div>` : ""}
  ${
    registered
      ? `<p>${t("body.breakglass.4")}</p>
${form}
${since ? `<p class="meta">The phone registered its code on ${escapeHtml(since)}.</p>` : ""}`
      : `<p class="meta">${t("body.breakglass.5")}</p>`
  }
</details>`;
}

/**
 * The page a derived code lands on.
 *
 * The digits are the whole point, so they are the first thing on the page and the only
 * thing in a large face. Everything else answers the two questions that follow: what did
 * I just ask for, and how long do I have to say it out loud.
 *
 * `layout()` supplies the single `<main>` and the navigation; this is body content.
 *
 * @param {any} opts
 */
export function breakglassPage({ device, family, csrf, scope, code, expiresAt, digits = 8, error = "" }) {
  const label = breakGlassScopeLabel(scope) || scope;
  const left = breakGlassSecondsLeft(expiresAt);

  return `<p class="meta"><a href="/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}">← Back to ${escapeHtml(device.nickname ?? "this phone")}</a></p>
<h1>Parent code for ${escapeHtml(device.nickname ?? "this phone")}</h1>
${
  error
    ? `<div class="notice bad" role="alert"><p>${escapeHtml(error)}</p></div>`
    : `<p>For: <strong>${escapeHtml(label)}</strong></p>
<p class="breakglass-code" aria-label="Parent code, ${escapeHtml(String(digits))} digits">${escapeHtml(String(code ?? ""))}</p>
<p class="meta">Expires in about ${escapeHtml(String(left))} seconds. Read it to whoever is holding the phone;
it is checked there, so the phone does not need the internet.</p>`
}
<form class="row" method="post" action="/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}/breakglass">
  <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
  <input type="hidden" name="scope" value="${escapeHtml(scope)}">
  <button type="submit" class="secondary">Get a fresh code</button>
</form>
<p class="meta">${t("body.breakglass.6")}</p>`;
}
