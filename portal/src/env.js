// @ts-check
// Configuration. Defaults point at the local Supabase stack so `npm start`
// works after `supabase start`, and every value can be overridden by env.

import { execFileSync } from "node:child_process";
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
  cookieName: "pd_session",
  csrfCookie: "pd_csrf",
  // Secure cookies require https; the local stack is http, so this follows the
  // public URL rather than being hard-coded.
  secureCookies: (process.env.PORTAL_PUBLIC_URL ?? "").startsWith("https://"),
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
