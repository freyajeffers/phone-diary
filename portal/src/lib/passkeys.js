/**
 * Load the current account's passkeys through the Auth JS passkey namespace.
 * Provider errors are intentionally reduced to an unavailable flag for the page.
 * @param {any} client
 * @param {{access_token: string, refresh_token?: string}} session
 */
export async function loadPasskeys(client, session) {
  try {
    const sessionResult = await client.auth.setSession({
      access_token: session.access_token,
      refresh_token: session.refresh_token,
    });
    if (sessionResult?.error) return { passkeys: [], unavailable: true };
    const result = await client.auth.passkey.list();
    if (result?.error || !Array.isArray(result?.data)) {
      return { passkeys: [], unavailable: true };
    }
    return { passkeys: result.data, unavailable: false };
  } catch {
    return { passkeys: [], unavailable: true };
  }
}
