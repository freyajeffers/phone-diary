// @ts-check
import { serveRenders } from "./serve.mjs";

// Compose's deterministic fixture service serves the real Portal renderers and stylesheet
// over the isolated a11y network. It deliberately does not need Supabase: accessibility is
// checking the server-rendered Portal surface, while the local database-backed routes have
// their own integration gate.
const host = process.env.A11Y_HOST ?? "0.0.0.0";
const port = Number(process.env.A11Y_PORT ?? 8091);
const site = await serveRenders({ host, port });
console.log(`Portal a11y fixture listening on ${site.origin}`);

let closing = false;
async function close() {
  if (closing) return;
  closing = true;
  await site.close();
  process.exit(0);
}

process.once("SIGINT", close);
process.once("SIGTERM", close);
