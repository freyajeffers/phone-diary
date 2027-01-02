// @ts-check
// Deleting a family, and the receipt that says what was deleted.

import { t, tp } from "../i18n/index.js";
import { absoluteTime, escapeHtml, isoDateTime, timeUntil } from "../lib/format.js";
import { DANGER_FALLBACK_WORDS, dangerConfirmationName } from "../lib/portal-controls.js";

/**
 * The words for each counter in a receipt.
 *
 * A receipt is read by a parent and, if it comes to it, by someone else entirely. A raw
 * column name answers neither reader, so each count is named in the same voice as the
 * rest of the portal; anything the receipt grows later without a name here still prints,
 * under its own key, rather than being silently dropped.
 */
const COUNT_LABEL_KEYS = /** @type {Record<string, string>} */ ({
  devices: "deletion.count.devices",
  device_events: "deletion.count.device_events",
  archived_device_events: "deletion.count.archived_device_events",
  event_embeddings: "deletion.count.event_embeddings",
  family_memberships: "deletion.count.family_memberships",
  permission_consents: "deletion.count.permission_consents",
  policies: "deletion.count.policies",
  policy_revisions: "deletion.count.policy_revisions",
  policy_acknowledgements: "deletion.count.policy_acknowledgements",
  commands: "deletion.count.commands",
  time_requests: "deletion.count.time_requests",
  usage_buckets: "deletion.count.usage_buckets",
  family_invites: "deletion.count.family_invites",
  push_endpoints: "deletion.count.push_endpoints",
  restore_authorizations: "deletion.count.restore_authorizations",
  enrollment_sessions: "deletion.count.enrollment_sessions",
  device_attestations: "deletion.count.device_attestations",
  device_breakglass_keys: "deletion.count.device_breakglass_keys",
  family_home: "deletion.count.family_home",
  alerts: "deletion.count.alerts",
  audit_log: "deletion.count.audit_log",
});

/**
 * The counters in a human order, with anything unlisted appended alphabetically.
 *
 * `counts` is a jsonb object, so its own key order is by length and then by byte — useful
 * to a machine and meaningless to a reader. The order below is the order a family's
 * records actually accumulate in.
 *
 * @param {Record<string, unknown>} counts
 */
function orderedCounts(counts) {
  const known = Object.keys(COUNT_LABEL_KEYS).filter((key) => Object.hasOwn(counts, key));
  const rest = Object.keys(counts)
    .filter((key) => !Object.hasOwn(COUNT_LABEL_KEYS, key))
    .sort();
  return [...known, ...rest].map((key) => [key, counts[key]]);
}

/**
 * The 72-hour cooling-off notice, visible to every member (W12-02G).
 *
 * A child whose family is being deleted should know it was scheduled and when — without the
 * owner's receipt code or any ability to cancel. The deadline and the witness receipt are
 * public family facts; the same digest the chain recorded at request time is printed here so
 * both halves can check it against the audit entry.
 *
 * @param {{status?: any}|null} input
 */
export function deletionScheduleBanner({ status = null } = {}) {
  if (!status || String(status.state ?? "") !== "pending_deletion") return "";
  const executeAfter = status.execute_after ? isoDateTime(status.execute_after) : "";
  const when = executeAfter
    ? `<time datetime="${executeAfter}">${escapeHtml(absoluteTime(status.execute_after))}</time>`
    : t("deletion.cooling.whenExpires");
  const until = executeAfter ? timeUntil(status.execute_after) : "";
  const digest = String(status.witness_digest ?? "");
  const witness = /^[0-9a-f]{64}$/.test(digest)
    ? ` <span class="meta">${escapeHtml(t("deletion.cooling.witness", { digest: digest.slice(0, 16) }))}</span>`
    : "";
  return `<section class="panel" id="deletion-cooling" aria-live="polite">
  <h2>${t("deletion.cooling.title")}</h2>
  <p>${t("deletion.cooling.before", { when, until })}${witness}</p>
</section>`;
}

/**
 * Deleting the family itself.
 *
 * This is the only control in the product that erases the portal's copy of everything, so
 * it is last on the page, closed by default, and confirmed by typing the family's name —
 * not a word, because two households can be told apart only by the name they chose.
 *
 * Owner-only: a parent can run the household, but a deletion no other parent can undo is
 * the owner's decision. The server enforces the same rule; hiding the form is what keeps
 * the page from offering a button that would be refused.
 *
 * Since KB-S0-1B1 a deletion is a 72-hour notice rather than an erasure, so the panel has
 * three shapes instead of two: the form that starts one, the notice itself, and the receipt
 * once it has run.
 *
 * @param {{
 *   family: any,
 *   csrf: string,
 *   isOwner: boolean,
 *   isParent?: boolean,
 *   status?: any,
 *   receiptCode?: string,
 *   deletionState?: string,
 * }} opts
 */
export function familyDeletionPanel({
  family,
  csrf,
  isOwner,
  isParent = false,
  status = null,
  receiptCode = "",
  deletionState = "active",
}) {
  const familyId = escapeHtml(String(family?.id ?? ""));

  if (deletionState === "pending_deletion") {
    const code = receiptCode || status?.receipt_code || "";
    const executeAfter = status?.execute_after ? isoDateTime(status.execute_after) : "";
    const until = executeAfter ? timeUntil(status.execute_after) : "";
    // timeUntil already speaks as a complete phrase ("in 2 days"). The literal "in " in
    // front of it read "erased in in 2 days"; only a future countdown fits this sentence.
    const when = executeAfter && until.startsWith("in ")
      ? t("deletion.pending.whenCountdown", {
          until: escapeHtml(until),
          time: `<time datetime="${executeAfter}">${escapeHtml(absoluteTime(status.execute_after))}</time>`,
        })
      : t("deletion.cooling.whenExpires");
    const approvals = Number(status?.approvals ?? 0);
    const required = Number(status?.required_approvals ?? 1);
    const needsAnotherParent = required > approvals;

    const approve =
      isParent && !isOwner && needsAnotherParent
        ? `<form method="post" action="/f/${familyId}/delete/approve" class="stack">
      <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
      <p class="meta">${t("body.w11b.pages-deletion.1")}</p>
      <button type="submit">${t("body.w11b.pages-deletion.2")}</button>
    </form>`
        : "";

    const cancel = isOwner
      ? `<form method="post" action="/f/${familyId}/delete/cancel" class="stack">
      <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
      <p class="meta">${t("body.w11b.pages-deletion.3")}</p>
      <button type="submit" class="secondary">${t("deletion.pending.cancelButton")}</button>
    </form>`
      : "";

    const receipt = code
      ? `<p class="meta">${t("deletion.pending.receiptAddress", { path: `<code>/deletion-receipt/${escapeHtml(code)}</code>` })}</p>`
      : "";
    const witnessDigest = String(status?.witness_digest ?? "");
    const witnessLine = /^[0-9a-f]{64}$/.test(witnessDigest)
      ? `<p class="meta">${escapeHtml(t("deletion.cooling.witness", { digest: witnessDigest.slice(0, 16) }))}</p>`
      : "";

    return `<section class="panel" id="delete-family" aria-labelledby="delete-family-heading">
  <h2 id="delete-family-heading">${t("body.w11b.pages-deletion.5")}</h2>
  <p>${t("deletion.pending.erasedBody", { when })}</p>
  <p class="meta">${tp("deletion.pending.approvals", required, { approvals: String(approvals), required: String(required) })}</p>
  ${receipt}
  ${witnessLine}
  ${approve}
  ${cancel}
</section>`;
  }

  if (!isOwner) return "";

  if (deletionState === "deleted") {
    const receipt = receiptCode
      ? `<p><a class="button" href="/deletion-receipt/${escapeHtml(receiptCode)}">${t("body.w11b.pages-deletion.6")}</a></p>
  <p class="meta">${t("deletion.deleted.receiptAddress", { path: `<code>/deletion-receipt/${escapeHtml(receiptCode)}</code>` })}</p>`
      : `<p class="meta">${t("body.w11b.pages-deletion.9")}</p>`;
    return `<section class="panel" id="delete-family" aria-labelledby="delete-family-heading">
  <h2 id="delete-family-heading">${t("body.w11b.pages-deletion.10")}</h2>
  <p>${t("body.w11b.pages-deletion.11")}</p>
  ${receipt}
</section>`;
  }

  const word = dangerConfirmationName(family?.name, DANGER_FALLBACK_WORDS.family);
  return `<section class="panel" id="delete-family" aria-labelledby="delete-family-heading">
  <h2 id="delete-family-heading">${t("deletion.active.heading")}</h2>
  <p>${t("body.w11b.pages-deletion.12")}</p>
  <p class="meta">${t("body.w11b.pages-deletion.13")}</p>
  <details class="danger-action" id="delete-family-action">
    <summary>${t("body.w11b.pages-deletion.14")}</summary>
    <p class="meta">${t("body.w11b.pages-deletion.15")}</p>
    <form method="post" action="/f/${escapeHtml(String(family?.id ?? ""))}/delete" class="stack">
      <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
      <label for="delete-family-confirm">${t("deletion.active.typeToConfirm", { word: `<strong>${escapeHtml(word)}</strong>` })}</label>
      <input id="delete-family-confirm" name="confirm" autocomplete="off" autocapitalize="none" spellcheck="false" required>
      <button type="submit">${t("deletion.active.heading")}</button>
    </form>
  </details>
</section>`;
}

/**
 * The receipt, on its own page.
 *
 * It lives outside the family frame because the family it describes is gone — there is no
 * navigation to show and no membership to check. The code in the address is the whole
 * credential, and everything on the page is derived from the signed payload: when it
 * completed, what was counted, how long the audit chain was, and whether the signature
 * still verifies.
 *
 * @param {{ receipt: any, code?: string }} opts
 */
export function deletionReceiptPage({ receipt, code = "" }) {
  const body = receipt?.receipt ?? {};
  const counts = /** @type {Record<string, unknown>} */ (
    body.counts && typeof body.counts === "object" ? body.counts : {});
  const audit = /** @type {Record<string, unknown>} */ (
    body.audit && typeof body.audit === "object" ? body.audit : {});
  const valid = receipt?.valid === true;
  const completed = body.completed_at ? absoluteTime(body.completed_at) : t("deletion.receipt.unrecordedTime");
  const completedIso = body.completed_at ? isoDateTime(body.completed_at) : "";

  const rows = orderedCounts(counts)
    .map(
      ([key, value]) =>
        `<tr><th scope="row">${escapeHtml(COUNT_LABEL_KEYS[key] ? t(COUNT_LABEL_KEYS[key]) : key)}</th><td>${escapeHtml(String(value))}</td></tr>`,
    )
    .join("");

  const verdict = valid
    ? `<div class="notice ok" role="status">${t("body.w11b.pages-deletion.16")}</div>`
    : `<div class="notice bad" role="alert">${
        receipt?.reason
          ? t("deletion.receipt.unverifiedWithReason", {
              not: `<strong>${t("deletion.receipt.notEmphasis")}</strong>`,
              reason: escapeHtml(String(receipt.reason)),
            })
          : t("deletion.receipt.unverified", {
              not: `<strong>${t("deletion.receipt.notEmphasis")}</strong>`,
            })
      }</div>`;

  return `<h1>${t("deletion.receipt.heading")}</h1>
<p class="lede">${t("deletion.receipt.completedLede", { time: `<time datetime="${escapeHtml(completedIso)}">${escapeHtml(completed)}</time>` })}</p>
${verdict}
<p>${t("body.w11b.pages-deletion.18")}</p>

<h2>${t("deletion.receipt.whatWasDeleted")}</h2>
<table class="receipt-counts">
  <caption>${t("body.w11b.pages-deletion.19")}</caption>
  <thead><tr><th scope="col">${t("deletion.receipt.colKind")}</th><th scope="col">${t("deletion.receipt.colCount")}</th></tr></thead>
  <tbody>${rows}</tbody>
</table>

<h2>${t("deletion.receipt.auditHeading")}</h2>
<p>${t("deletion.receipt.auditSummary", {
    entries: `<strong>${escapeHtml(String(audit.entries ?? 0))}</strong>`,
    broken: `<strong>${escapeHtml(String(audit.broken ?? 0))}</strong>`,
  })}</p>
<p class="meta">${t("deletion.receipt.chainHead", { head: `<code>${escapeHtml(String(audit.head ?? ""))}</code>` })}</p>

<h2>${t("deletion.receipt.signatureHeading")}</h2>
<p class="meta">${t("deletion.receipt.keySchema", {
    key: escapeHtml(String(receipt?.key_id ?? body.key_id ?? "")),
    schema: escapeHtml(String(receipt?.schema_version ?? body.v ?? "")),
  })}</p>
<p class="meta">${t("deletion.receipt.payloadSha256", { sha256: `<code>${escapeHtml(String(receipt?.payload_sha256 ?? ""))}</code>` })}</p>
<p class="meta">${t("deletion.receipt.signatureValue", { signature: `<code>${escapeHtml(String(receipt?.signature ?? ""))}</code>` })}</p>

<p><a href="/deletion-receipt/${escapeHtml(code)}?format=json">${t("body.w11b.pages-deletion.23")}</a></p>
<p><a href="/sign-in">${t("deletion.receipt.goToPortal")}</a></p>`;
}
