// @ts-check
// Drain expired/orphaned screenshot object deletions via Supabase Storage API.
//
// Runs inside the `notify-push` Edge Function (triggered every minute by the
// existing `deploy/systemd/pd-flush.timer`) so Storage deletion uses the
// function's `SUPABASE_SERVICE_ROLE_KEY` environment variable without keeping
// any service-role credential inside Postgres Vault (KB-S0-1A3).

const VALID_OBJECT_PATH = /^[0-9a-f-]{36}\/[0-9a-f-]{36}\/[0-9a-f-]{36}\.webp$/i;
const DEFAULT_BATCH_LIMIT = 200;
const DELETE_CHUNK_SIZE = 100;

/**
 * Claim due screenshot object paths from `public.screen_screenshot_deletions`,
 * delete them from the `screen-screenshots` Storage bucket, and mark completed
 * paths removed from the queue.
 *
 * Failures are contained and returned as counts so screenshot cleanup never
 * breaks UnifiedPush wake delivery.
 *
 * @param {object} options
 * @param {{ rpc: (name: string, args?: Record<string, unknown>) => Promise<{ data: unknown, error: unknown }> }} options.db
 * @param {string} options.storageBaseUrl
 * @param {string} options.serviceKey
 * @param {typeof fetch} [options.fetchImpl]
 * @param {number} [options.limit]
 * @returns {Promise<{ claimed: number, deleted: number, failed: number }>}
 */
export async function drainScreenshotDeletions({
  db,
  storageBaseUrl,
  serviceKey,
  fetchImpl = fetch,
  limit = DEFAULT_BATCH_LIMIT,
}) {
  const claimed = await db.rpc("job_claim_screenshot_deletions_v1", { p_limit: limit });
  if (claimed.error || !Array.isArray(claimed.data) || claimed.data.length === 0) {
    return { claimed: 0, deleted: 0, failed: claimed.error ? 1 : 0 };
  }

  const paths = claimed.data.filter(
    (entry) => typeof entry === "string" && VALID_OBJECT_PATH.test(entry),
  );
  if (paths.length === 0) {
    return { claimed: 0, deleted: 0, failed: 0 };
  }

  const base = String(storageBaseUrl ?? "").replace(/\/+$/, "");
  const endpoint = `${base}/storage/v1/object/screen-screenshots`;
  /** @type {string[]} */
  const completed = [];
  let failed = 0;

  for (let i = 0; i < paths.length; i += DELETE_CHUNK_SIZE) {
    const chunk = paths.slice(i, i + DELETE_CHUNK_SIZE);
    try {
      const response = await fetchImpl(endpoint, {
        method: "DELETE",
        headers: {
          "content-type": "application/json",
          authorization: `Bearer ${serviceKey}`,
          apikey: serviceKey,
        },
        body: JSON.stringify({ prefixes: chunk }),
      });
      if (response.ok || response.status === 404) {
        completed.push(...chunk);
      } else {
        failed += chunk.length;
      }
    } catch {
      failed += chunk.length;
    }
  }

  if (completed.length > 0) {
    await db.rpc("job_complete_screenshot_deletions_v1", { p_paths: completed });
  }

  return { claimed: paths.length, deleted: completed.length, failed };
}
