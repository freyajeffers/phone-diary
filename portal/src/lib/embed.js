/**
 * Local text embeddings.
 *
 * The constraint that shapes this file: a child's notification text must not be
 * sent to a third party. So the model runs on our own host (Ollama), and if it is
 * unavailable the feature degrades to full-text search rather than calling out.
 *
 * A failure here is not a 500. A parent who searched "school assignment" should
 * still get their keyword results, with a note that the semantic half is off.
 *
 * A failure is also remembered. Ollama that is stopped does not answer at all:
 * the connection is refused or hangs until the client gives up, so every diary
 * search paid the full timeout before falling back and a parent waited seconds
 * for a feature that was never going to work. One failure now starts a
 * {@link EMBED_COOLDOWN_MS}-long cooldown during which a call returns at once,
 * which is the difference between a page that renders and a page that hangs.
 */

const EMBED_URL = (process.env.PD_EMBED_URL ?? "http://127.0.0.1:11434").replace(/\/$/, "");
const EMBED_MODEL = process.env.PD_EMBED_MODEL ?? "nomic-embed-text";
const EMBED_TIMEOUT_MS = Number(process.env.PD_EMBED_TIMEOUT_MS ?? 8000);

/** Expected dimension. The column is halfvec(768) — 768 dimensions stored as float16 —
 * and a mismatch must fail loudly rather than be truncated into a wrong direction. */
export const EMBED_DIMENSIONS = 768;

/**
 * How long a caller rendering a page waits for the model.
 *
 * A search box is a request a parent is standing in front of, so the budget is
 * the point at which waiting stops being plausible rather than the point at
 * which the model is slow. `nomic-embed-text` answers a one-line query in
 * milliseconds on a loaded CPU; 2.5 s is the ceiling, and the lexical results
 * are already worth showing.
 */
export const EMBED_SEARCH_TIMEOUT_MS = 2500;

/**
 * How long one failure suppresses further attempts.
 *
 * Long enough that a dead Ollama costs one timeout a minute rather than one per
 * page view, short enough that starting the model is not remembered for the rest
 * of the afternoon.
 */
export const EMBED_COOLDOWN_MS = 60_000;

let available = null;
let checkedAt = 0;
const PROBE_TTL_MS = 60_000;

/** When a failed attempt stops suppressing calls; 0 when nothing has failed. */
let failedUntil = 0;

/**
 * What the last failure costs right now.
 *
 * Exported because "semantic search is off" is a statement the portal makes to a
 * parent, and the useful version of it names how long it has been off and when
 * it will be tried again.
 *
 * @param {number} [now]
 * @returns {{cooling: boolean, failedUntil: number, remainingMs: number}}
 */
export function embedderBackoff(now = Date.now()) {
  return {
    cooling: now < failedUntil,
    failedUntil,
    remainingMs: Math.max(0, failedUntil - now),
  };
}

/** @param {number} [now] */
function coolingDown(now = Date.now()) {
  return now < failedUntil;
}

/**
 * Remember a failed attempt.
 *
 * Any failure counts, not only a timeout: a 5xx from a model that is loading, a
 * connection refused by a stopped service and an abort all mean the same thing to
 * the page — nothing is coming back in time — and a model answering with the
 * wrong width is worse than one that does not answer, because its vectors would
 * be written into a column that cannot hold them.
 *
 * @param {number} [now]
 */
function noteFailure(now = Date.now()) {
  available = false;
  checkedAt = now;
  failedUntil = now + EMBED_COOLDOWN_MS;
}

/**
 * One request to the model, bounded by `timeoutMs`.
 *
 * The abort is the only thing that ends a hung connection: `fetch` has no timeout
 * of its own, so a stopped Ollama otherwise holds the request until the OS gives
 * up. `AbortController` plus a timer turns that into a predictable answer.
 *
 * @param {string[]} input
 * @param {number} timeoutMs
 * @returns {Promise<number[][]|null>} embeddings, or null for any failure
 */
async function requestEmbeddings(input, timeoutMs) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);

  try {
    const response = await fetch(`${EMBED_URL}/api/embed`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ model: EMBED_MODEL, input }),
      signal: controller.signal,
    });

    if (!response.ok) return null;

    const payload = await response.json();
    const embeddings = Array.isArray(payload?.embeddings) ? payload.embeddings : null;
    if (!embeddings || embeddings.length !== input.length) return null;
    if (embeddings.some((e) => e.length !== EMBED_DIMENSIONS)) {
      // A model swap with a different width would otherwise write vectors the
      // column rejects halfway through a batch.
      return null;
    }
    return embeddings;
  } catch {
    return null;
  } finally {
    clearTimeout(timer);
  }
}

/**
 * Embed one text for a page that is being rendered.
 *
 * Short-circuits to null while a previous failure is still cooling down, and caps
 * the wait at {@link EMBED_SEARCH_TIMEOUT_MS}: the caller has a lexical fallback,
 * so the only bad outcome is a parent waiting on a model that is not there.
 *
 * @param {string} text
 * @returns {Promise<number[]|null>}
 */
export async function embed(text) {
  if (coolingDown()) return null;

  const input = [String(text ?? "").slice(0, 4000)];
  const embeddings = await requestEmbeddings(input, EMBED_SEARCH_TIMEOUT_MS);
  if (!embeddings) {
    noteFailure();
    return null;
  }

  available = true;
  checkedAt = Date.now();
  failedUntil = 0;
  return embeddings[0];
}

/**
 * Embed a batch, with the longer budget a background job can afford.
 *
 * Shares the cooldown with {@link embed()}: a batch that found the model down is
 * the same evidence a page render has, and a page should not pay a second timeout
 * to learn it again.
 *
 * @param {string[]} texts @returns {Promise<number[][]|null>}
 */
export async function embedTexts(texts) {
  const input = texts.map((t) => String(t ?? "").slice(0, 4000));
  if (input.length === 0) return [];
  if (coolingDown()) return null;

  const embeddings = await requestEmbeddings(input, EMBED_TIMEOUT_MS);
  if (!embeddings) {
    noteFailure();
    return null;
  }

  available = true;
  checkedAt = Date.now();
  failedUntil = 0;
  return embeddings;
}

/** @param {string} text @returns {Promise<number[]|null>} */
export async function embedOne(text) {
  return embed(text);
}

/**
 * Whether semantic search can be offered right now. Cached so a diary page does
 * not probe Ollama on every render, and re-probed after a minute.
 *
 * A cooldown answers "no" without a probe: a check that itself costs a timeout is
 * not a check a page can afford.
 */
export async function embedderAvailable() {
  if (coolingDown()) return false;
  if (available !== null && Date.now() - checkedAt < PROBE_TTL_MS) return available;
  const probe = await embedTexts(["probe"]);
  return probe !== null;
}

/** pgvector accepts a bracketed literal; PostgREST passes it through as text. */
export function toVectorLiteral(embedding) {
  return `[${embedding.map((v) => Number(v).toFixed(8)).join(",")}]`;
}

export const embedSettings = { url: EMBED_URL, model: EMBED_MODEL };
