// @ts-check
// "Proof & integrity": the page both a parent and a child read.
//
// The bundle is the same file `tools/verify-family-chain.mjs` checks offline, so this page
// shows the facts the verifier will recompute — the head of the audit chain, each phone's
// key fingerprint and attestation level, the signed policy revisions, the witness
// checkpoints — and says plainly what a bundle on its own cannot prove.
//
// Deliberately role-blind: a viewer sees exactly what an owner sees. Split custody is worth
// nothing if the child has to take the parent's word for the chain.
//
// All prose is in the catalogs (`audit.*`): the i18n ratchet in
// `portal/test/i18n-coverage.test.mjs` refuses a new renderer that arrives untranslated.

import { t } from "../i18n/index.js";
import { escapeHtml } from "../lib/format.js";
import { timeElement } from "./primitives.js";

/** @param {string|null|undefined} value @param {number} [length] */
function shortHash(value, length = 12) {
  const text = String(value ?? "");
  if (text.length <= length) return text;
  return `${text.slice(0, length)}…`;
}

/** @param {unknown} value @param {string} fallback */
function words(value, fallback) {
  const text = String(value ?? "").trim();
  return text === "" ? fallback : text;
}

/** @param {Record<string, any>} device */
function attestationWords(device) {
  const level = String(device.attestation_level ?? "unknown");
  if (level === "strongbox") return t("audit.hardware.strongbox");
  if (level === "tee") return t("audit.hardware.tee");
  if (level === "software") return t("audit.hardware.software");
  return t("audit.hardware.unknown");
}

/**
 * @param {Record<string, any>} bundle
 * @param {string} familyId
 */
function factsSection(bundle, familyId) {
  const chain = bundle.audit?.chain ?? {};
  const checkpoints = Array.isArray(bundle.witness?.checkpoints) ? bundle.witness.checkpoints : [];
  const lastCheckpoint = checkpoints[checkpoints.length - 1] ?? null;
  const devices = Array.isArray(bundle.devices) ? bundle.devices : [];
  const policies = Array.isArray(bundle.policies) ? bundle.policies : [];
  const revisions = [...new Set(policies.map((policy) => Number(policy.revision)))].sort((a, b) => a - b);
  const latestRevision = revisions[revisions.length - 1] ?? null;
  const latestPolicy = policies.find((policy) => Number(policy.revision) === latestRevision) ?? null;
  const cosigned = policies.filter((policy) => policy.parent_cosignature).length;
  const enforced = bundle.custody?.enforced === true;

  const witness = escapeHtml(
    lastCheckpoint
      ? t("audit.facts.witness", {
          when: String(lastCheckpoint.created_text ?? ""),
          hash: shortHash(lastCheckpoint.checkpoint_sha256),
        })
      : t("audit.facts.noWitness"),
  );

  const policyWords = latestPolicy
    ? `${t("audit.facts.policies", {
        count: String(revisions.length),
        revision: String(latestRevision),
        key: words(latestPolicy.signing_key_id, "unknown"),
      })}${enforced ? ` ${t("audit.facts.policiesCosigned", { count: String(cosigned) })}` : ""}`
    : t("audit.facts.noPolicy");

  return `<h2>${t("audit.facts.heading")}</h2>
<dl class="facts">
  <div>
    <dt>${t("audit.facts.recordsTerm")}</dt>
    <dd>${escapeHtml(t("audit.facts.records", { count: Number(chain.seq ?? 0).toLocaleString("en-GB"), head: shortHash(chain.head_hash) }))}</dd>
  </div>
  <div>
    <dt>${t("audit.facts.witnessTerm")}</dt>
    <dd>${witness}</dd>
  </div>
  <div>
    <dt>${t("audit.facts.custodyTerm")}</dt>
    <dd>${enforced ? t("audit.facts.custodyOn") : t("audit.facts.custodyOff")}</dd>
  </div>
  <div>
    <dt>${t("audit.facts.policiesTerm")}</dt>
    <dd>${escapeHtml(policyWords)}</dd>
  </div>
</dl>
<h2>${t("audit.devices.heading")}</h2>
${
  devices.length === 0
    ? `<p class="meta">${t("audit.devices.none")}</p>`
    : `<ul class="cards">
${devices
  .map(
    (device) => `  <li class="card">
    <h3>${escapeHtml(words(device.nickname, t("audit.devices.aPhone")))}</h3>
    <p>${escapeHtml(
      t("audit.devices.details", {
        fingerprint: words(device.key_fingerprint, "unknown"),
        level: attestationWords(device),
        state: words(device.enrollment_state, "unknown"),
      }),
    )}</p>
    <p class="meta">${t("audit.devices.enrolled")} ${timeElement(device.created_at)}</p>
  </li>`,
  )
  .join("\n")}
</ul>`
}
<p class="meta"><a href="/f/${escapeHtml(familyId)}/audit/verify-bundle">${t("audit.devices.downloadLink")}</a> ${t("audit.devices.downloadHint")}</p>`;
}

/** @param {Record<string, any>} bundle */
function sensitiveReadsSection(bundle) {
  const reads = Array.isArray(bundle.audit?.sensitive_reads) ? bundle.audit.sensitive_reads : [];
  const devices = new Map((Array.isArray(bundle.devices) ? bundle.devices : []).map((device) => [device.id, device]));
  if (reads.length === 0) {
    return `<h2>${t("audit.reads.heading")}</h2>
<p class="meta">${t("audit.reads.none")}</p>`;
  }
  return `<h2>${t("audit.reads.heading")}</h2>
<p>${t("audit.reads.intro", { count: String(reads.length) })}</p>
<ul class="cards">
${reads
  .slice(0, 5)
  .map((/** @type {Record<string, any>} */ read) => {
    const device = devices.get(read.target_id);
    const category = words(read.detail?.category, "records");
    const rows = Number(read.detail?.rows ?? 0);
    return `  <li class="card">
    <h3>${escapeHtml(category)}</h3>
    <p>${escapeHtml(
      t("audit.reads.rows", {
        count: rows.toLocaleString("en-GB"),
        device: device?.nickname ?? t("audit.devices.aPhone"),
      }),
    )}</p>
    <p class="meta">${timeElement(read.created_at)}</p>
  </li>`;
  })
  .join("\n")}
</ul>`;
}

/**
 * @param {{family: Record<string, any>, role: string, bundle: Record<string, any>}} args
 */
export function integrityPage({ family, role, bundle }) {
  const familyId = String(family.id);
  const roleWords = role === "viewer" ? t("audit.roleViewer") : t("audit.roleOther", { role });

  return `<h1>${t("audit.title")} · ${escapeHtml(family.name)}</h1>
<p class="lede">${t("audit.lede")}</p>
<p class="meta">${escapeHtml(roleWords)}</p>

${factsSection(bundle, familyId)}

${sensitiveReadsSection(bundle)}

<h2>${t("audit.check.heading")}</h2>
<ol>
  <li><a href="/f/${escapeHtml(familyId)}/audit/verify-bundle">${t("audit.devices.downloadLink")}</a> — ${t("audit.check.step1")}</li>
  <li>${t("audit.check.step2")}<pre class="command" tabindex="0"><code>${escapeHtml("node tools/verify-family-chain.mjs bundle.json")}</code></pre>${t("audit.check.step2After")}</li>
  <li>${t("audit.check.step3")}</li>
</ol>

<div class="notice">
  <p><strong>${t("audit.limits.heading")}.</strong> ${t("audit.limits.body")}</p>
</div>`;
}
