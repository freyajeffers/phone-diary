// @ts-check
// Deleting a family, and the receipt that says what was deleted.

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
const COUNT_LABELS = /** @type {Record<string, string>} */ ({
  devices: "Phones",
  device_events: "Diary entries",
  archived_device_events: "Older diary entries",
  event_embeddings: "Search vectors",
  family_memberships: "Family members",
  permission_consents: "Consent records",
  policies: "Limit policies",
  policy_revisions: "Policy revisions",
  policy_acknowledgements: "Policy acknowledgements",
  commands: "Queued commands",
  time_requests: "Time requests",
  usage_buckets: "Usage records",
  family_invites: "Invitations",
  push_endpoints: "Push registrations",
  restore_authorizations: "Restore codes",
  enrollment_sessions: "Enrolment sessions",
  device_attestations: "Attestation records",
  device_breakglass_keys: "Break-glass keys",
  family_home: "Home location",
  alerts: "Alerts",
  audit_log: "Audit entries",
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
  const known = Object.keys(COUNT_LABELS).filter((key) => Object.hasOwn(counts, key));
  const rest = Object.keys(counts)
    .filter((key) => !Object.hasOwn(COUNT_LABELS, key))
    .sort();
  return [...known, ...rest].map((key) => [key, counts[key]]);
}

/**
 * Deleting the family itself.
 *
 * This is the only control in the product that erases the portal's copy of everything, so
 * it is last on the page, closed by default, and confirmed by typing the family's name —
 * not a word, because two households can be told apart only by the name they chose.
 *
 * It is honest about what it does and does not do. The portal's rows go; the diary on the
 * phone is that phone's own encrypted copy and stays there until the phone is cleared, so
 * the panel says so rather than letting a parent believe a deletion she cannot see
 * happened on the device too.
 *
 * Owner-only: a parent can run the household, but a deletion no other parent can undo is
 * the owner's decision. The server enforces the same rule; hiding the form is what keeps
 * the page from offering a button that would be refused.
 *
 * Since KB-S0-1B1 a deletion is a 72-hour notice rather than an erasure, so the panel has
 * three shapes instead of two: the form that starts one, the notice itself (deadline, how
 * many parents have agreed, a way to cancel, a way for the other parent to agree), and the
 * receipt once it has run. A parent who is not the owner sees the notice — they are the
 * second signature it may be waiting for — but never the form.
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
    const when = executeAfter
      ? `in ${escapeHtml(timeUntil(status.execute_after))}, on <time datetime="${executeAfter}">${escapeHtml(absoluteTime(status.execute_after))}</time>`
      : "when the notice expires";
    const approvals = Number(status?.approvals ?? 0);
    const required = Number(status?.required_approvals ?? 1);
    const needsAnotherParent = required > approvals;

    const approve =
      isParent && !isOwner && needsAnotherParent
        ? `<form method="post" action="/f/${familyId}/delete/approve" class="stack">
      <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
      <p class="meta">The owner asked for this. A household with two parents needs both of
      them before the records are erased.</p>
      <button type="submit">I agree to this deletion</button>
    </form>`
        : "";

    const cancel = isOwner
      ? `<form method="post" action="/f/${familyId}/delete/cancel" class="stack">
      <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
      <p class="meta">Cancelling leaves the family and its phones exactly as they were.</p>
      <button type="submit" class="secondary">Cancel this deletion</button>
    </form>`
      : "";

    const receipt = code
      ? `<p class="meta">Your receipt address: <code>/deletion-receipt/${escapeHtml(code)}</code>.
  Keep it: it is what proves what was deleted, once it has been.</p>`
      : "";

    return `<section class="panel" id="delete-family" aria-labelledby="delete-family-heading">
  <h2 id="delete-family-heading">This family is scheduled for deletion</h2>
  <p>The records are erased ${when}. The phones keep working until then, so cancelling now
  leaves everything as it was.</p>
  <p class="meta">${approvals} of ${required} ${required === 1 ? "parent has" : "parents have"} agreed.</p>
  ${receipt}
  ${approve}
  ${cancel}
</section>`;
  }

  if (!isOwner) return "";

  if (deletionState === "deleted") {
    const receipt = receiptCode
      ? `<p><a class="button" href="/deletion-receipt/${escapeHtml(receiptCode)}">Open your deletion receipt</a></p>
  <p class="meta">The receipt is also at <code>/deletion-receipt/${escapeHtml(receiptCode)}</code>.
  Keep that address: it is what proves what was deleted, and it is the only way back to it.</p>`
      : `<p class="meta">The receipt appears here when the deletion finishes.</p>`;
    return `<section class="panel" id="delete-family" aria-labelledby="delete-family-heading">
  <h2 id="delete-family-heading">This family has been deleted</h2>
  <p>Nothing new is being recorded, and a new family starts empty.</p>
  ${receipt}
</section>`;
  }

  const word = dangerConfirmationName(family?.name, DANGER_FALLBACK_WORDS.family);
  return `<section class="panel" id="delete-family" aria-labelledby="delete-family-heading">
  <h2 id="delete-family-heading">Delete this family</h2>
  <p>Deleting removes everything the portal holds for this family: the diary, the phones,
  the limits, the consents, the invitations and the audit log. It cannot be undone, and a
  new family starts empty.</p>
  <p class="meta">What is stored on the phone is that phone's own copy. Deleting the family
  stops it syncing and takes it out of the portal, but the phone keeps what it already has
  until you clear the app on the device.</p>
  <details class="danger-action" id="delete-family-action">
    <summary>Delete this family and everything in it</summary>
    <p class="meta">You will be given a signed receipt listing what was deleted. Keep it:
    it is the record that the deletion happened.</p>
    <form method="post" action="/f/${escapeHtml(String(family?.id ?? ""))}/delete" class="stack">
      <input type="hidden" name="csrf" value="${escapeHtml(csrf)}">
      <label for="delete-family-confirm">Type <strong>${escapeHtml(word)}</strong> to confirm</label>
      <input id="delete-family-confirm" name="confirm" autocomplete="off" autocapitalize="none" spellcheck="false" required>
      <button type="submit">Delete this family</button>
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
  const completed = body.completed_at ? absoluteTime(body.completed_at) : "an unrecorded time";
  const completedIso = body.completed_at ? isoDateTime(body.completed_at) : "";

  const rows = orderedCounts(counts)
    .map(
      ([key, value]) =>
        `<tr><th scope="row">${escapeHtml(COUNT_LABELS[key] ?? key)}</th><td>${escapeHtml(String(value))}</td></tr>`,
    )
    .join("");

  const verdict = valid
    ? `<div class="notice ok" role="status">This receipt verifies. Its contents match the signature the server made when it deleted the family.</div>`
    : `<div class="notice bad" role="alert">This receipt does <strong>not</strong> verify${receipt?.reason ? `: ${escapeHtml(String(receipt.reason))}` : ""}. Treat it as unproven.</div>`;

  return `<h1>Deletion receipt</h1>
<p class="lede">A family was deleted on <time datetime="${escapeHtml(completedIso)}">${escapeHtml(completed)}</time>.</p>
${verdict}
<p>This receipt names no one. It records what the server held at the moment of deletion and
what it removed, keyed to a one-way fingerprint of the family rather than to its name or
identifier.</p>

<h2>What was deleted</h2>
<table class="receipt-counts">
  <caption>Rows removed, by kind</caption>
  <thead><tr><th scope="col">Kind</th><th scope="col">Count</th></tr></thead>
  <tbody>${rows}</tbody>
</table>

<h2>The audit chain</h2>
<p>The family's audit log was hash-chained. It held
<strong>${escapeHtml(String(audit.entries ?? 0))}</strong> entries when it closed, and
<strong>${escapeHtml(String(audit.broken ?? 0))}</strong> of them failed verification at that moment.</p>
<p class="meta">Chain head: <code>${escapeHtml(String(audit.head ?? ""))}</code></p>

<h2>Signature</h2>
<p class="meta">Key: ${escapeHtml(String(receipt?.key_id ?? body.key_id ?? ""))} · schema ${escapeHtml(String(receipt?.schema_version ?? body.v ?? ""))}</p>
<p class="meta">Payload SHA-256: <code>${escapeHtml(String(receipt?.payload_sha256 ?? ""))}</code></p>
<p class="meta">Signature: <code>${escapeHtml(String(receipt?.signature ?? ""))}</code></p>

<p><a href="/deletion-receipt/${escapeHtml(code)}?format=json">Download this receipt as JSON</a></p>
<p><a href="/sign-in">Go to the portal</a></p>`;
}
