// @ts-check
// Configuration. Defaults point at the local Supabase stack so `npm start`
// works after `supabase start`, and every value can be overridden by env.

import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

/** Package version, read once at startup rather than per request. */
function readVersion() {
  try {
    const path = fileURLToPath(new URL("../package.json", import.meta.url));
    return JSON.parse(readFileSync(path, "utf8")).version ?? "0.0.0";
  } catch {
    return "0.0.0";
  }
}

/**
 * The commit this process was built from. Prefers an explicit env var because a
 * deployed image usually has no .git directory; falls back to asking git, which
 * is what a local run wants.
 */
function readCommit() {
  if (process.env.PORTAL_COMMIT) return process.env.PORTAL_COMMIT.slice(0, 12);
  try {
    return execFileSync("git", ["rev-parse", "--short=12", "HEAD"], {
      cwd: fileURLToPath(new URL("..", import.meta.url)),
      stdio: ["ignore", "pipe", "ignore"],
    })
      .toString()
      .trim();
  } catch {
    return "unknown";
  }
}

const startedAt = new Date();

export const config = {
  port: Number(process.env.PORT ?? 8090),
  supabaseUrl: process.env.SUPABASE_URL ?? "http://127.0.0.1:54321",
  anonKey: process.env.SUPABASE_ANON_KEY ?? "",
  functionsUrl:
    process.env.FUNCTIONS_URL ??
    `${process.env.SUPABASE_URL ?? "http://127.0.0.1:54321"}/functions/v1`,
  // Set when the portal is served through a tunnel: the request's own origin is
  // then the proxy's, and auth callbacks must come back to the public name.
  publicUrl: (process.env.PORTAL_PUBLIC_URL ?? "").replace(/\/$/, ""),
  // Password sign-in exists only for local testing, and only when asked for:
  // production must not offer a credential that can be phished or reused.
  devPasswordLogin: process.env.PORTAL_DEV_PASSWORD_LOGIN === "1",
  // Scoped to the backend, not just the host: cookies ignore ports, so a session minted
  // by a local portal on :8090 was sent to a hosted instance on :8091 and every query
  // failed PGRST301 ("no suitable key was found to decode the JWT"), which the page
  // reported as an unexplained 500. Two instances, two cookies.
  cookieName: "pd_session_" + createHash("sha256").update(process.env.PORTAL_SUPABASE_URL ?? process.env.SUPABASE_URL ?? "local").digest("hex").slice(0, 8),
  csrfCookie: "pd_csrf",
  // Email sign-in needs a working mailer. Until SMTP is configured, Supabase's built-in
  // service either refuses outright or rate-limits within a couple of messages an hour,
  // and a parent reads "check your email" and waits forever. PORTAL_EMAIL_SIGNIN=off says
  // so on the sign-in page instead.
  // on | off | auto. `auto` attempts the send and hides the form once the mailer has
  // answered 429, because Supabase exposes no way to ask whether SMTP exists.
  emailSignInMode: (() => {
    const raw = (process.env.PORTAL_EMAIL_SIGNIN ?? "auto").trim().toLowerCase();
    return ["on", "off", "auto"].includes(raw) ? raw : "auto";
  })(),
  // Secure cookies require https; the local stack is http, so this follows the
  // public URL rather than being hard-coded.
  secureCookies: (process.env.PORTAL_PUBLIC_URL ?? "").startsWith("https://"),
  // The two values a zero-touch QR cannot invent: where a factory-reset phone downloads
  // this app, and the digest of the certificate that signed it. Both come from the release
  // pipeline (`tools/generate_device_owner_qr.py` prints them, and writes them beside the
  // square it generates). Unset is a real state: the page says zero-touch is not configured
  // instead of drawing a square the setup wizard would ignore.
  dpcDownloadUrl: (process.env.PORTAL_DPC_DOWNLOAD_URL ?? "").trim(),
  dpcSignerChecksum: (process.env.PORTAL_DPC_SIGNER_CHECKSUM ?? "").trim(),
  dpcLeaveSystemApps: process.env.PORTAL_DPC_LEAVE_SYSTEM_APPS === "1",
  // Signs the attestation challenge and verdict tokens (§19.3). Shared with the
  // database-side check that accepts the verdict at enrollment, so both ends must be
  // given the same value. Unset is a real state — /attest answers 503 and a phone enrolls
  // unattested rather than being handed a token nothing can verify.
  attestationSecret: process.env.PORTAL_ATTESTATION_SECRET ?? "",
  // Extra trust anchors, as PEM text, for a deployment that attests phones against its own
  // CA (an MDM fleet, a test harness). Google's two published anchors are always trusted;
  // this only adds, and nothing here can remove them.
  attestationExtraRoots: process.env.PORTAL_ATTESTATION_EXTRA_ROOTS ?? "",
  // SHA-256 digests of the release signing certificate(s) an attested chain must name.
  // This is the same value `tools/generate_device_owner_qr.py` prints and the zero-touch
  // QR carries, in either the `AA:BB:..` hex form or base64url. Unset is a real state:
  // /attest answers 503 instead of accepting an attestation for an APK nobody pinned,
  // because "signed by someone" is the whole question.
  attestationSignerDigests: (process.env.PORTAL_ATTESTATION_SIGNER_SHA256 ?? "")
    .split(/[\s,]+/)
    .map((value) => value.trim())
    .filter((value) => value.length > 0),
  // Google's Key Attestation revocation list. Overridable so a deployment can point at a
  // mirror; the freshness comes from the response's `cache-control`.
  attestationCrlUrl:
    process.env.PORTAL_ATTESTATION_CRL_URL ?? "https://android.googleapis.com/attestation/status",
  attestationCrlTimeoutMs: Number(process.env.PORTAL_ATTESTATION_CRL_TIMEOUT_MS ?? 8000),
  // The single-use challenge store, reached over PostgREST with the anon key.
  attestationStoreUrl: (process.env.PORTAL_ATTESTATION_STORE_URL ?? "").replace(/\/$/, ""),
  // Where the backup unit leaves its completion sentinel. Read by /metrics and by the
  // SLO watchdog; absent is a normal state on a host that has not run a backup yet.
  backupStatusPath: process.env.PD_BACKUP_STATUS ?? "/var/lib/phone-diary/backup-status.json",
  // Where the SLO watchdog leaves what it measured (storage band, job liveness, client
  // counters). /metrics serves it so the portal needs no service-role key of its own.
  opsStatusPath: process.env.PD_OPS_STATUS ?? "/var/lib/phone-diary/ops-status.json",
  version: readVersion(),
  commit: readCommit(),
  startedAt,
};

export function assertConfigured() {
  if (!config.anonKey) {
    throw new Error(
      "SUPABASE_ANON_KEY is required (npx supabase status -o env | grep ANON_KEY)",
    );
  }
}
