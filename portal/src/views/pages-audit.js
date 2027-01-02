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
import { deletionScheduleBanner } from "./pages-deletion.js";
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


/**
 * How old the newest witness checkpoint is, from the UTC stamp the checkpoint was hashed
 * over. Postgres prints six fractional digits; `Date.parse` reads three, so the rest is
 * dropped rather than letting an unparseable stamp read as "fresh".
 *
 * @param {Record<string, any>} checkpoint
 * @param {number} [nowMs]
 * @returns {number | null}
 */
function checkpointAgeMs(checkpoint, nowMs = Date.now()) {
  const raw = String(checkpoint?.stamp ?? checkpoint?.created_text ?? "").trim();
  const normal = raw.includes("T") && raw.endsWith("Z") ? raw : raw.replace(" ", "T").replace(/\+00$/, "Z");
  const iso = normal.replace(/(\.\d{3})\d+/, "$1");
  const ms = Date.parse(iso);
  return Number.isFinite(ms) ? Math.max(0, nowMs - ms) : null;
}

/** @param {number | null} ageMs */
function ageWords(ageMs) {
  if (ageMs === null) return t("audit.witness.ageDays", { count: "?" });
  if (ageMs < 60_000) return t("audit.witness.ageNow");
  if (ageMs < 3_600_000) return t("audit.witness.ageMinutes", { count: String(Math.floor(ageMs / 60_000)) });
  if (ageMs < 86_400_000) return t("audit.witness.ageHours", { count: String(Math.floor(ageMs / 3_600_000)) });
  return t("audit.witness.ageDays", { count: String(Math.floor(ageMs / 86_400_000)) });
}

/** The Rekor log index attached to the newest checkpoint, when one exists. */
function rekorIndex(bundle, checkpoint) {
  const direct = checkpoint?.rekor_log_index ?? checkpoint?.rekor?.log_index;
  if (direct !== undefined && direct !== null && /^\d+$/.test(String(direct))) return String(direct);
  const anchors = Array.isArray(bundle?.rekor_anchors) ? bundle.rekor_anchors : [];
  for (const anchor of anchors) {
    const index = anchor?.log_index;
    if (index !== undefined && index !== null && /^\d+$/.test(String(index))) return String(index);
  }
  return "";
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

  const ageMs = lastCheckpoint ? checkpointAgeMs(lastCheckpoint) : null;
  const stale = ageMs !== null && ageMs > 3 * 60 * 60 * 1000;
  const witness = escapeHtml(
    lastCheckpoint
      ? t(stale ? "audit.facts.witnessAgoStale" : "audit.facts.witnessAgo", {
          when: String(lastCheckpoint.created_text ?? ""),
          age: ageWords(ageMs),
        })
      : t("audit.facts.noWitness"),
  );
  const witnessHash = lastCheckpoint ? shortHash(lastCheckpoint.checkpoint_sha256) : "";
  const rekor = rekorIndex(bundle, lastCheckpoint);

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
    <dd>${witness}${witnessHash ? ` · <code class="break">${escapeHtml(witnessHash)}</code>` : ""}</dd>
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
<p class="meta">${
  rekor
    ? `<a href="https://search.sigstore.dev/?logIndex=${escapeHtml(rekor)}" rel="noopener noreferrer">${t("audit.rekor.link")}</a> — logIndex ${escapeHtml(rekor)}.`
    : t("audit.rekor.none")
}</p>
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
 * @param {{family: Record<string, any>, role: string, bundle: Record<string, any>, deletion?: any}} args
 */
export function integrityPage({ family, role, bundle, deletion = null }) {
  const familyId = String(family.id);
  const roleWords = role === "viewer" ? t("audit.roleViewer") : t("audit.roleOther", { role });

  return `<h1>${t("audit.title")} · ${escapeHtml(family.name)}</h1>
<p class="lede">${t("audit.lede")}</p>
<p class="meta">${escapeHtml(roleWords)}</p>
${deletionScheduleBanner({ status: deletion })}
${factsSection(bundle, familyId)}

${sensitiveReadsSection(bundle)}

<h2>${t("audit.check.heading")}</h2>
<ol>
  <li><a href="/f/${escapeHtml(familyId)}/audit/verify-bundle">${t("audit.devices.downloadLink")}</a> — ${t("audit.check.step1")}</li>
  <li><a href="/verify.html">${t("audit.check.browserLink")}</a> — ${t("audit.check.browserStep")}</li>
  <li>${t("audit.check.browserSummary")}</li>
</ol>
<p class="meta"><a href="/verify-offline.html" download="verify.html">${t("audit.check.offlineLink")}</a> — ${t("audit.check.offlineHint")}</p>
<details>
  <summary>${t("audit.check.cliSummary")}</summary>
  <p>${t("audit.check.step2")}</p>
  <pre class="command" tabindex="0"><code>${escapeHtml("node tools/verify-family-chain.mjs bundle.json")}</code></pre>
  <p>${t("audit.check.step2After")}</p>
  <p>${t("audit.check.step3")}</p>
</details>

<div class="notice">
  <p><strong>${t("audit.limits.heading")}.</strong> ${t("audit.limits.body")}</p>
</div>`;
}
