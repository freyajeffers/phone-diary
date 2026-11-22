// @ts-check
// Configuration. Defaults point at the local Supabase stack so `npm start`
// works after `supabase start`, and every value can be overridden by env.

export const config = {
  port: Number(process.env.PORT ?? 8090),
  supabaseUrl: process.env.SUPABASE_URL ?? "http://127.0.0.1:54321",
  anonKey: process.env.SUPABASE_ANON_KEY ?? "",
  functionsUrl:
    process.env.FUNCTIONS_URL ??
    `${process.env.SUPABASE_URL ?? "http://127.0.0.1:54321"}/functions/v1`,
  cookieName: "pd_session",
  csrfCookie: "pd_csrf",
  // Secure cookies require https; the local stack is http, so this follows the
  // public URL rather than being hard-coded.
  secureCookies: (process.env.PORTAL_PUBLIC_URL ?? "").startsWith("https://"),
};

export function assertConfigured() {
  if (!config.anonKey) {
    throw new Error(
      "SUPABASE_ANON_KEY is required (npx supabase status -o env | grep ANON_KEY)",
    );
  }
}
