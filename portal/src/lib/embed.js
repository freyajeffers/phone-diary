/**
 * Local text embeddings.
 *
 * The constraint that shapes this file: a child's notification text must not be
 * sent to a third party. So the model runs on our own host (Ollama), and if it is
 * unavailable the feature degrades to full-text search rather than calling out.
 *
 * A failure here is not a 500. A parent who searched "school assignment" should
 * still get their keyword results, with a note that the semantic half is off.
 */

const EMBED_URL = (process.env.PD_EMBED_URL ?? "http://127.0.0.1:11434").replace(/\/$/, "");
const EMBED_MODEL = process.env.PD_EMBED_MODEL ?? "nomic-embed-text";
const EMBED_TIMEOUT_MS = Number(process.env.PD_EMBED_TIMEOUT_MS ?? 8000);

/** Expected dimension. The column is halfvec(768) — 768 dimensions stored as float16 —
 * and a mismatch must fail loudly rather than be truncated into a wrong direction. */
export const EMBED_DIMENSIONS = 768;

let available = null;
let checkedAt = 0;
const PROBE_TTL_MS = 60_000;

/** @param {string[]} texts @returns {Promise<number[][]|null>} */
export async function embedTexts(texts) {
  const input = texts.map((t) => String(t ?? "").slice(0, 4000));
  if (input.length === 0) return [];

  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), EMBED_TIMEOUT_MS);

  try {
    const response = await fetch(`${EMBED_URL}/api/embed`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ model: EMBED_MODEL, input }),
      signal: controller.signal,
    });

    if (!response.ok) {
      available = false;
      return null;
    }

    const payload = await response.json();
    const embeddings = Array.isArray(payload?.embeddings) ? payload.embeddings : null;
    if (!embeddings || embeddings.length !== input.length) {
      available = false;
      return null;
    }
    if (embeddings.some((e) => e.length !== EMBED_DIMENSIONS)) {
      // A model swap with a different width would otherwise write vectors the
      // column rejects halfway through a batch.
      available = false;
      return null;
    }

    available = true;
    checkedAt = Date.now();
    return embeddings;
  } catch {
    available = false;
    return null;
  } finally {
    clearTimeout(timer);
  }
}

/** @param {string} text @returns {Promise<number[]|null>} */
export async function embedOne(text) {
  const result = await embedTexts([text]);
  return result ? result[0] : null;
}

/**
 * Whether semantic search can be offered right now. Cached so a diary page does
 * not probe Ollama on every render, and re-probed after a minute.
 */
export async function embedderAvailable() {
  if (available !== null && Date.now() - checkedAt < PROBE_TTL_MS) return available;
  const probe = await embedTexts(["probe"]);
  return probe !== null;
}

/** pgvector accepts a bracketed literal; PostgREST passes it through as text. */
export function toVectorLiteral(embedding) {
  return `[${embedding.map((v) => Number(v).toFixed(8)).join(",")}]`;
}

export const embedSettings = { url: EMBED_URL, model: EMBED_MODEL };
