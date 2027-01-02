// @ts-check
// Configuration. Defaults point at the local Supabase stack so `npm start`
// works after `supabase start`, and every value can be overridden by env.

import { execFileSync } from "node:child_process";
import { createHash, randomBytes } from "node:crypto";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { parseAllowedHosts, validatePublicUrl } from "./lib/public-url.js";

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

/** True for localhost/127.0.0.1/[::1] URLs, which can never be reached by a parent. */
/** @param {unknown} value */
export function isLoopbackUrl(value) {
  return /^https?:\/\/(localhost|127\.0\.0\.1|\[::1\])(:\d+)?(\/|$)/i.test(String(value ?? ""));
}

/**
 * A host the portal answers to, folded to the form a comparison can use.
 *
 * A host is a name and optionally a port; the default port of the scheme is the same
 * host written out. Lowercased, trailing dot removed (a fully-qualified name is the same
 * name), and `:443`/`:80` dropped, so `Portal.Example.org:443` and `portal.example.org`
 * are one entry rather than two nobody can keep in step.
 *
 * @param {string} value
 * @returns {string}
 */
export function normaliseHost(value) {
  return String(value ?? "")
    .trim()
    .toLowerCase()
    .replace(/\.$/, "")
    .replace(/:(?:443|80)$/, "");
}

/**
 * The hosts a deployment answers to.
 *
 * `PORTAL_ALLOWED_HOSTS` is the setting: a comma-separated list, because a deployment can
 * legitimately have two names (a bare hostname and its `www`). When it is unset the
 * portal answers to the public URL's own host plus the loopback forms a development
 * instance is reached by — which is a complete list for a local run and *not* a complete
 * list for a public one, which is why a public URL makes the setting mandatory
 * (`assertConfigured`).
 *
 * @param {string[]} extra
 * @returns {string[]}
 */
function allowedHostList(extra) {
  const configured = String(process.env.PORTAL_ALLOWED_HOSTS ?? "")
    .split(",")
    .map(normaliseHost)
    .filter(Boolean);
  const hosts = new Set(configured);
  for (const host of extra) {
    const folded = normaliseHost(host);
    if (folded) hosts.add(folded);
  }
  return [...hosts];
}

const port = Number(process.env.PORT ?? 8090);

// Set when the portal is served through a tunnel: the request's own origin is
// then the proxy's, and auth callbacks must come back to the public name.
const publicUrl = (process.env.PORTAL_PUBLIC_URL ?? "").replace(/\/+$/, "");
const publicAllowedHosts = parseAllowedHosts(process.env.PORTAL_ALLOWED_HOSTS);

// A public URL that names a host a parent could reach says this process is a deployment
// and not somebody's laptop. That distinction is a security boundary, so it is derived
// from the one setting an operator cannot set by accident: a loopback URL is a
// development instance, anything else is public and must therefore be https.
const publiclyServed = Boolean(publicUrl) && !isLoopbackUrl(publicUrl);

// A deployment also *says* it is one. Inferring "this is only a dev box" from a missing
// public URL is a safe default for a laptop and a dangerous one for a service: an operator
// who forgot one line in an environment file would get a public portal with magic links
// built from request headers. `NODE_ENV=production` is the signal a service manager sets
// without being asked, and `PORTAL_ENV` is the same statement in this project's own
// vocabulary; either one makes the whole configuration mandatory.
const deployment =
  String(process.env.NODE_ENV ?? "").trim().toLowerCase() === "production" ||
  String(process.env.PORTAL_ENV ?? "").trim().toLowerCase() === "production";

let publicHost = "";
try {
  publicHost = publicUrl ? new URL(publicUrl).host : "";
} catch {
  // A malformed public URL is caught by assertConfigured, which can say so in a sentence
  // rather than crashing at import with a URL error nobody can act on.
}

/**
 * The key that signs a CSRF token.
 *
 * Not the session key and not the attestation secret: one secret per purpose, so rotating
 * one cannot silently invalidate the other. Without `PORTAL_CSRF_SECRET` a per-process
 * random key is used — every token still verifies within this process, and a restart
 * invalidates nothing that a page reload does not fix. A deployment requires the setting
 * so that open forms survive a restart.
 */
function csrfKey() {
  const secret = String(process.env.PORTAL_CSRF_SECRET ?? "").trim();
  if (secret) return createHash("sha256").update(`pd-csrf-v1|${secret}`).digest();
  return randomBytes(32);
}

/**
 * The secret the portal's own cookies are sealed with.
 *
 * Separate from `PORTAL_CSRF_SECRET` for the same reason that one is separate from the
 * attestation secret: one secret per purpose, so rotating one cannot silently invalidate
 * another. A deployment must state it — a per-process random key would sign every parent
 * out on every restart, and a service manager restarts things.
 */
function sessionSecret() {
  return String(process.env.PORTAL_SESSION_SECRET ?? "").trim();
}

/** @type {Map<string, Buffer>} */
const cookieKeys = new Map();

/**
 * The key for one sealed cookie purpose.
 *
 * Purpose-separated by construction: the label goes into the derivation, so a cookie
 * sealed for the session cannot be opened as a step-up ticket even though both come from
 * the same secret. A development instance without `PORTAL_SESSION_SECRET` gets a
 * per-process random key per purpose — every cookie it issues verifies for the life of the
 * process, and a restart signs its parents out, which is exactly what a laptop should do.
 *
 * @param {string} purpose
 * @returns {Buffer}
 */
export function cookieKey(purpose) {
  const cached = cookieKeys.get(purpose);
  if (cached) return cached;
  const secret = sessionSecret();
  const key = secret
    ? createHash("sha256").update(`pd-${purpose}-v1|${secret}`).digest()
    : randomBytes(32);
  cookieKeys.set(purpose, key);
  return key;
}

/**
 * Parses `OTEL_EXPORTER_OTLP_HEADERS` / `OTEL_EXPORTER_OTLP_TRACES_HEADERS`
 * (`key=value,key2=value2`, with percent-decoded values per the OpenTelemetry spec).
 * Invalid header names or control characters are dropped silently.
 *
 * @param {unknown} raw
 * @returns {Record<string, string>}
 */
export function parseOtlpHeaders(raw) {
  /** @type {Record<string, string>} */
  const headers = {};
  const text = String(raw ?? "").trim();
  if (!text) return headers;
  for (const part of text.split(",")) {
    const trimmed = part.trim();
    if (!trimmed) continue;
    const eq = trimmed.indexOf("=");
    if (eq <= 0) continue;
    const key = trimmed.slice(0, eq).trim();
    if (!/^[!#$%&'*+\-.^_`|~0-9A-Za-z]+$/.test(key)) continue;
    const rawValue = trimmed.slice(eq + 1).trim();
    let value = rawValue;
    try {
      value = decodeURIComponent(rawValue);
    } catch {
      // Keep raw value when not valid percent-encoding (e.g. literal `%` in a token).
    }
    if (/[\r\n\u0000]/.test(value)) continue;
    headers[key] = value;
  }
  return headers;
}

/**
 * Extracts a safe, bounded `service.name` from `OTEL_SERVICE_NAME` or
 * `OTEL_RESOURCE_ATTRIBUTES`, defaulting to `"phone-diary-portal"`.
 *
 * @param {Record<string, string | undefined>} env
 * @returns {string}
 */
function parseOtlpServiceName(env) {
  const direct = String(env.OTEL_SERVICE_NAME ?? "").trim();
  let candidate = direct;
  if (!candidate) {
    const resourceAttrs = parseOtlpHeaders(env.OTEL_RESOURCE_ATTRIBUTES);
    candidate = String(resourceAttrs["service.name"] ?? "").trim();
  }
  return /^[A-Za-z0-9._-]{1,64}$/.test(candidate) ? candidate : "phone-diary-portal";
}

/**
 * Parses standard OpenTelemetry OTLP trace export configuration.
 *
 * There is intentionally NO default endpoint: when neither
 * `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT` nor `OTEL_EXPORTER_OTLP_ENDPOINT` is set,
 * tracing stays disabled (no-op, no network calls, no startup error).
 *
 * @param {Record<string, string | undefined>} [env]
 * @returns {{
 *   enabled: boolean,
 *   endpoint: string,
 *   headers: Record<string, string>,
 *   serviceName: string,
 *   timeoutMs: number,
 *   protocol: string,
 *   error: string,
 * }}
 */
export function parseOtlpConfig(env = process.env) {
  const serviceName = parseOtlpServiceName(env);
  const rawTimeout = env.OTEL_EXPORTER_OTLP_TRACES_TIMEOUT ?? env.OTEL_EXPORTER_OTLP_TIMEOUT;
  const parsedTimeout = rawTimeout === undefined || rawTimeout === "" ? 10_000 : Number(rawTimeout);
  const timeoutMs = Number.isFinite(parsedTimeout)
    ? Math.min(Math.max(Math.round(parsedTimeout), 100), 60_000)
    : 10_000;

  const sdkDisabled = String(env.OTEL_SDK_DISABLED ?? "").trim().toLowerCase() === "true";
  const tracesExporter = String(env.OTEL_TRACES_EXPORTER ?? "").trim().toLowerCase();
  const rawTracesEndpoint = String(env.OTEL_EXPORTER_OTLP_TRACES_ENDPOINT ?? "").trim();
  const rawBaseEndpoint = String(env.OTEL_EXPORTER_OTLP_ENDPOINT ?? "").trim();

  if (sdkDisabled || tracesExporter === "none" || (!rawTracesEndpoint && !rawBaseEndpoint)) {
    return {
      enabled: false,
      endpoint: "",
      headers: {},
      serviceName,
      timeoutMs,
      protocol: "http/json",
      error: "",
    };
  }

  const protocol =
    String(env.OTEL_EXPORTER_OTLP_TRACES_PROTOCOL ?? env.OTEL_EXPORTER_OTLP_PROTOCOL ?? "http/json")
      .trim()
      .toLowerCase() || "http/json";
  if (protocol !== "http/json") {
    return {
      enabled: false,
      endpoint: "",
      headers: {},
      serviceName,
      timeoutMs,
      protocol,
      error:
        "OTEL_EXPORTER_OTLP_TRACES_PROTOCOL / OTEL_EXPORTER_OTLP_PROTOCOL must be http/json",
    };
  }

  /** @type {URL} */
  let parsedUrl;
  try {
    parsedUrl = new URL(rawTracesEndpoint || rawBaseEndpoint);
  } catch {
    return {
      enabled: false,
      endpoint: "",
      headers: {},
      serviceName,
      timeoutMs,
      protocol: "http/json",
      error:
        "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT / OTEL_EXPORTER_OTLP_ENDPOINT must be a valid http(s) URL",
    };
  }

  if (
    (parsedUrl.protocol !== "http:" && parsedUrl.protocol !== "https:") ||
    parsedUrl.username ||
    parsedUrl.password
  ) {
    return {
      enabled: false,
      endpoint: "",
      headers: {},
      serviceName,
      timeoutMs,
      protocol: "http/json",
      error:
        "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT / OTEL_EXPORTER_OTLP_ENDPOINT must be an http(s) URL without embedded credentials",
    };
  }

  // Per the OTLP/HTTP spec, OTEL_EXPORTER_OTLP_TRACES_ENDPOINT is used verbatim, while
  // OTEL_EXPORTER_OTLP_ENDPOINT is a base URL to which `/v1/traces` is appended.
  if (!rawTracesEndpoint) {
    const cleanPath = parsedUrl.pathname.replace(/\/+$/, "");
    parsedUrl.pathname = cleanPath.endsWith("/v1/traces") ? cleanPath : `${cleanPath}/v1/traces`;
  }

  // Merge base headers and trace-specific headers case-insensitively (trace-specific wins).
  const baseHeaders = parseOtlpHeaders(env.OTEL_EXPORTER_OTLP_HEADERS);
  const traceHeaders = parseOtlpHeaders(env.OTEL_EXPORTER_OTLP_TRACES_HEADERS);
  /** @type {Map<string, [string, string]>} */
  const merged = new Map();
  for (const [k, v] of Object.entries(baseHeaders)) merged.set(k.toLowerCase(), [k, v]);
  for (const [k, v] of Object.entries(traceHeaders)) merged.set(k.toLowerCase(), [k, v]);
  /** @type {Record<string, string>} */
  const headers = {};
  for (const [, [k, v]] of merged) headers[k] = v;

  return {
    enabled: true,
    endpoint: parsedUrl.toString(),
    headers,
    serviceName,
    timeoutMs,
    protocol: "http/json",
    error: "",
  };
}

const startedAt = new Date();

export const config = {
  port,
  supabaseUrl: process.env.SUPABASE_URL ?? "http://127.0.0.1:54321",
  anonKey: process.env.SUPABASE_ANON_KEY ?? "",
  functionsUrl:
    process.env.FUNCTIONS_URL ??
    `${process.env.SUPABASE_URL ?? "http://127.0.0.1:54321"}/functions/v1`,
  publicUrl,
  /** Exact URL host pins supplied by the operator; empty means no public URL can validate. */
  publicAllowedHosts,
  /** True when `publicUrl` names a host a parent could reach. See `assertConfigured`. */
  publiclyServed,
  /** The hosts a request's `Host` (and every forwarded host) must name. */
  allowedHosts: allowedHostList([
    publicHost,
    `127.0.0.1:${port}`,
    `localhost:${port}`,
    `[::1]:${port}`,
    "127.0.0.1",
    "localhost",
    "[::1]",
  ]),
  /** Whether the operator stated the allowlist, as opposed to it being derived. */
  allowedHostsConfigured: Boolean(String(process.env.PORTAL_ALLOWED_HOSTS ?? "").trim()),
  // Password sign-in exists only for local testing, and only when asked for:
  // production must not offer a credential that can be phished or reused.
  devPasswordLogin: process.env.PORTAL_DEV_PASSWORD_LOGIN === "1",
  /**
   * Whether a Cloudflare proxy sits in front of this process.
   *
   * It decides one thing: whether `cf-connecting-ip` may be believed as the caller's address
   * for rate limiting. Behind the tunnel the socket is loopback for every request, so the
   * header is the only source of a real address; without the tunnel a direct caller could
   * forge it and pick their own bucket. The operator states which world they are in.
   */
  trustCfProxy: process.env.PORTAL_TRUST_CF_PROXY === "1",
  // Scoped to the backend, not just the host: cookies ignore ports, so a session minted
  // by a local portal on :8090 was sent to a hosted instance on :8091 and every query
  // failed PGRST301 ("no suitable key was found to decode the JWT"), which the page
  // reported as an unexplained 500. Two instances, two cookies. Assigned below, once
  // `authCookieName` (which needs `secureCookies`) is defined.
  cookieName: "",
  csrfCookie: "",
  // Signing key for CSRF tokens. Never logged, never echoed into a page.
  csrfSecret: String(process.env.PORTAL_CSRF_SECRET ?? "").trim(),
  csrfKey: csrfKey(),
  /**
   * The secret the session, OAuth-flow and step-up cookies are sealed with. Kept as the
   * raw string (per-purpose keys come from `cookieKey()`), and reported to `assertConfigured`
   * so a public deployment cannot run with a key that dies on restart.
   */
  sessionSecret: sessionSecret(),
  /** The key `session.js` seals `__Host-pd_session` with. */
  sessionKey: cookieKey("session"),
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
  secureCookies: publicUrl.startsWith("https://"),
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
  // Direct OTLP/HTTP JSON trace export. Intentionally has NO default endpoint: unset means
  // completely disabled (no-op, no network calls, no startup errors).
  otlp: parseOtlpConfig(process.env),
  version: readVersion(),
  commit: readCommit(),
  startedAt,
};

/**
 * The session cookie's name, per deployment.
 *
 * `__Host-` is a browser-enforced promise: the cookie is Secure, its path is `/`, and no
 * other host can set or overwrite it — not a sibling subdomain, not a compromised
 * `*.example.org` neighbour. It is only legal on a secure origin, so a development
 * instance on http keeps the bare name; the prefix follows the scheme rather than being
 * asserted everywhere and silently dropped by the browser.
 *
 * The hash suffix is the backend: cookies ignore ports, so two portals on one host (a dev
 * instance and the deployment) would otherwise share one cookie jar and each would answer
 * the other's token with "no suitable key" (PGRST301).
 *
 * @param {string} base
 * @param {boolean} [secure]
 * @returns {string}
 */
export function authCookieName(base, secure = config.secureCookies) {
  return secure ? `__Host-${base}` : base;
}

/** The session cookie's name, scoped to this backend. */
export function sessionCookieName() {
  return authCookieName(
    "pd_session_" +
      createHash("sha256")
        .update(process.env.PORTAL_SUPABASE_URL ?? process.env.SUPABASE_URL ?? "local")
        .digest("hex")
        .slice(0, 8),
  );
}

/**
 * Refuses to start a deployment that cannot be secure.
 *
 * Fail closed, and fail loudly: every problem is collected before the throw, so an
 * operator fixes one list rather than one message per restart. A development instance
 * (loopback public URL, or none) is exempt on purpose — the whole point of the defaults is
 * that `PORT=8091 ./run.sh` works after `supabase start`.
 */
export function assertConfigured() {
  /** @type {string[]} */
  const problems = [];
  if (!config.anonKey) {
    problems.push("SUPABASE_ANON_KEY is required (npx supabase status -o env | grep ANON_KEY)");
  }
  if (config.publicUrl) {
    const validPublicUrl = validatePublicUrl(config.publicUrl, {
      allowedHosts: config.publicAllowedHosts,
      allowedSchemes: config.publiclyServed ? ["https"] : ["http", "https"],
    });
    if (!validPublicUrl) {
      problems.push(
        "PORTAL_PUBLIC_URL is invalid or not pinned by PORTAL_ALLOWED_HOSTS (exact host, allowed scheme and port required)",
      );
    }
  }
  if (deployment && !config.publicUrl) {
    problems.push(
      "PORTAL_PUBLIC_URL is required when NODE_ENV=production (or PORTAL_ENV=production): " +
        "without it every magic link, OAuth callback and invite is built from request headers",
    );
  }
  if (deployment && config.publicUrl && !config.publiclyServed) {
    problems.push(
      `PORTAL_PUBLIC_URL must name the host parents use, not a loopback one (got ${config.publicUrl})`,
    );
  }
  if (config.publiclyServed || deployment) {
    if (!config.publicUrl.startsWith("https://")) {
      problems.push(
        `PORTAL_PUBLIC_URL must be https:// when it names a public host (got ${config.publicUrl})`,
      );
    }
    if (!config.allowedHostsConfigured) {
      problems.push(
        "PORTAL_ALLOWED_HOSTS is required when PORTAL_PUBLIC_URL names a public host " +
          "(comma-separated host[:port], e.g. portal.example.org)",
      );
    }
    if (!config.csrfSecret) {
      problems.push(
        "PORTAL_CSRF_SECRET is required when PORTAL_PUBLIC_URL names a public host " +
          "(32+ random bytes, base64: openssl rand -base64 32). Without it every restart " +
          "invalidates the forms parents have open.",
      );
    }
    if (!config.sessionSecret) {
      problems.push(
        "PORTAL_SESSION_SECRET is required when PORTAL_PUBLIC_URL names a public host " +
          "(32+ random bytes, base64: openssl rand -base64 32). Without it the session, " +
          "OAuth and step-up cookies are sealed with a key that dies with the process, " +
          "so every restart signs every parent out.",
      );
    }
  }
  if (config.otlp?.error) {
    problems.push(config.otlp.error);
  }
  if (problems.length) {
    throw new Error(`portal configuration is incomplete:\n  - ${problems.join("\n  - ")}`);
  }
}

// The cookie names are computed once, after the rules that decide them exist. Kept as
// plain properties because every `getCookie`/`deleteCookie` call names them and a function
// call per cookie would hide the one place the naming rule lives.
config.cookieName = sessionCookieName();
config.csrfCookie = authCookieName("pd_csrf");
