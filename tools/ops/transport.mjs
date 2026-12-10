// @ts-check
// Two transports for one alert: an authenticated ntfy topic, and a TLS SMTP fallback.
//
// Both builders are pure functions returning exactly what goes on the wire, so the
// message format is testable without a network and the network path is a thin driver
// over the format (portal/test/alert-transport.test.mjs runs both: the ntfy request
// against a real local HTTP server and the SMTP session against a real TLS server that
// speaks SMTP).
//
// What is deliberately absent: any HTML part, any attachment, and any field a caller
// could fill with a diary line. An alert is a code, a number and a runbook id.

import { connect as tlsConnect } from "node:tls";
import { randomBytes } from "node:crypto";

/**
 * @param {unknown} value
 * @param {string} [fallback]
 * @returns {string}
 */
function headerSafe(value, fallback = "") {
  const text = String(value ?? "").replace(/[\r\n]+/g, " ").trim();
  return text || fallback;
}

/**
 * The HTTP request ntfy needs, as data. `POST {base}/{topic}` with the message in the
 * body and the presentation in headers is ntfy's documented publish shape; JSON would
 * also work and would make the message a value a caller could nest objects in.
 *
 * @param {{baseUrl: string, topic: string, token?: string, title: string,
 *   message: string, priority?: string, tags?: string[]}} options
 * @returns {{url: string, method: string, headers: Record<string, string>, body: string}}
 */
export function ntfyRequest({ baseUrl, topic, token, title, message, priority = "default", tags = [] }) {
  const base = String(baseUrl ?? "").replace(/\/+$/, "");
  const name = String(topic ?? "").replace(/^\/+/, "");
  if (!base) throw new Error("ntfy: baseUrl is required");
  if (!name) throw new Error("ntfy: topic is required");

  const headers = /** @type {Record<string, string>} */ ({
    Title: headerSafe(title, "Phone Diary alert"),
    Priority: ["min", "low", "default", "high", "urgent"].includes(priority) ? priority : "default",
  });
  if (tags.length > 0) headers.Tags = tags.map((tag) => headerSafe(tag)).join(",");
  if (token) headers.Authorization = `Bearer ${token}`;

  return {
    url: `${base}/${name}`,
    method: "POST",
    headers,
    body: headerSafe(message, title),
  };
}

/**
 * @param {{url: string, method: string, headers: Record<string, string>, body: string}} request
 * @param {{fetchImpl?: typeof fetch, timeoutMs?: number}} [options]
 * @returns {Promise<{ok: boolean, status: number}>}
 */
export async function sendNtfy(request, { fetchImpl = fetch, timeoutMs = 10_000 } = {}) {
  const response = await fetchImpl(request.url, {
    method: request.method,
    headers: request.headers,
    body: request.body,
    signal: AbortSignal.timeout(timeoutMs),
  });
  // ntfy answers 200 with a JSON envelope; anything outside 2xx is a delivery failure
  // the caller must see, not a warning to log and forget.
  return { ok: response.ok, status: response.status };
}

/**
 * Dot-stuffing per RFC 5321 §4.5.2: a line that begins with "." gains another one, and
 * the terminating "." gets its own line. Without this a body line of "." ends the DATA
 * section and truncates the message — an alert that silently loses its runbook line.
 * @param {string} text
 */
export function dotStuff(text) {
  return String(text)
    .replace(/\r\n/g, "\n")
    .split("\n")
    .map((line) => (line.startsWith(".") ? `.${line}` : line))
    .join("\r\n");
}

/**
 * An RFC 5322 message with CRLF line endings and no MIME structure: the body is UTF-8
 * text sent 8BITMIME, which every mail server that offers TLS also offers.
 *
 * @param {{from: string, to: string, subject: string, body: string,
 *   date?: Date, messageId?: string}} options
 * @returns {string}
 */
export function smtpMessage({ from, to, subject, body, date = new Date(), messageId }) {
  const id = messageId ?? `<${randomBytes(12).toString("hex")}@phone-diary.local>`;
  const headers = [
    `From: ${headerSafe(from)}`,
    `To: ${headerSafe(to)}`,
    `Subject: ${headerSafe(subject, "Phone Diary alert")}`,
    `Date: ${date.toUTCString()}`,
    `Message-ID: ${headerSafe(id)}`,
    "MIME-Version: 1.0",
    'Content-Type: text/plain; charset="utf-8"',
    "Content-Transfer-Encoding: 8bit",
    "Auto-Submitted: auto-generated",
    "X-Phone-Diary-Alert: 1",
  ];
  return `${headers.join("\r\n")}\r\n\r\n${dotStuff(body)}`;
}

/**
 * The SMTP conversation as data: each step says what to send (null for the server's
 * greeting), which reply codes are acceptable, and whether it only applies after a
 * 334 (the second half of `AUTH PLAIN` when the server does not accept an initial
 * response).
 *
 * @param {{ehloName: string, user: string, pass: string, from: string, to: string,
 *   message: string, auth?: boolean}} options
 * @returns {Array<{send: string|null, expect: string[], after334?: boolean}>}
 */
export function smtpScript({ ehloName, user, pass, from, to, message, auth = true }) {
  /** @type {Array<{send: string|null, expect: string[], after334?: boolean}>} */
  const steps = [
    { send: null, expect: ["220"] },
    { send: `EHLO ${headerSafe(ehloName, "phone-diary")}`, expect: ["250"] },
  ];
  if (auth) {
    const credential = Buffer.from(`\0${user}\0${pass}`).toString("base64");
    steps.push({ send: `AUTH PLAIN ${credential}`, expect: ["235", "334"] });
    steps.push({ send: "", expect: ["235"], after334: true });
  }
  steps.push(
    { send: `MAIL FROM:<${headerSafe(from)}>`, expect: ["250"] },
    { send: `RCPT TO:<${headerSafe(to)}>`, expect: ["250", "251"] },
    { send: "DATA", expect: ["354"] },
    // The message already ends each line with CRLF; the DATA terminator is a line
    // holding a single dot.
    { send: `${message}\r\n.`, expect: ["250"] },
    { send: "QUIT", expect: ["221"] },
  );
  return steps;
}

/**
 * Drives a script over a byte-level connection. `read` resolves with one complete
 * reply (all lines of a multi-line answer) and `write` sends one line.
 *
 * @param {Array<{send: string|null, expect: string[], after334?: boolean}>} script
 * @param {{read: () => Promise<string>, write: (line: string) => void}} io
 * @returns {Promise<string[]>} the reply codes, in order
 */
export async function runSmtpScript(script, io) {
  const codes = [];
  let lastWas334 = false;
  for (const step of script) {
    if (step.after334 && !lastWas334) continue;
    if (step.send !== null) io.write(`${step.send}\r\n`);
    const reply = await io.read();
    const code = String(reply).slice(0, 3);
    if (!step.expect.includes(code)) {
      throw new Error(`smtp: expected ${step.expect.join("/")} but the server answered ${code}`);
    }
    codes.push(code);
    lastWas334 = code === "334";
  }
  return codes;
}

/**
 * @param {{host: string, port?: number, servername?: string, user: string, pass: string,
 *   from: string, to: string, subject: string, body: string, timeoutMs?: number,
 *   date?: Date, ca?: string|string[]}} options
 * @returns {Promise<{ok: boolean, codes: string[]}>}
 */
export async function sendSmtp(options) {
  const { host, port = 465, user, pass, from, to, subject, body } = options;
  const timeoutMs = options.timeoutMs ?? 15_000;
  const message = smtpMessage({ from, to, subject, body, date: options.date });

  return await new Promise((resolve, reject) => {
    const socket = tlsConnect({
      host,
      port,
      servername: options.servername ?? host,
      // A mail server with a self-signed certificate must fail rather than be trusted:
      // the fallback transport is the one that carries alerts about a compromised host.
      // `ca` exists for a relay that uses a private anchor (and for the test that proves
      // the dialogue), never to turn verification off.
      rejectUnauthorized: true,
      ...(options.ca ? { ca: options.ca } : {}),
    });

    let buffer = "";
    /** @type {((reply: string) => void)|null} */
    let pending = null;
    const timer = setTimeout(() => {
      socket.destroy();
      reject(new Error("smtp: timed out"));
    }, timeoutMs);

    /** Takes one complete reply out of the buffer, if there is one. */
    const deliver = () => {
      // A reply is complete when a line matches "NNN " (space). Multi-line replies
      // ("250-...") continue until that terminator.
      const lines = buffer.split("\r\n");
      const complete = lines.findIndex((line) => /^\d{3} /.test(line));
      if (complete === -1) return;
      const reply = lines.slice(0, complete + 1).join("\r\n");
      buffer = lines.slice(complete + 1).join("\r\n");
      const waiter = pending;
      pending = null;
      waiter?.(reply);
    };

    socket.setEncoding("utf8");
    socket.on("data", (chunk) => {
      buffer += chunk;
      deliver();
    });
    socket.on("error", (error) => {
      clearTimeout(timer);
      reject(error);
    });

    const io = {
      write: (/** @type {string} */ line) => socket.write(line),
      read: () =>
        new Promise((/** @type {(reply: string) => void} */ resolveRead) => {
          pending = resolveRead;
          // The greeting usually arrives before this is called; without this the reply
          // would sit in the buffer and the session would deadlock on its first step.
          deliver();
        }),
    };

    socket.on("secureConnect", async () => {
      try {
        const codes = await runSmtpScript(
          smtpScript({ ehloName: host, user, pass, from, to, message }),
          io,
        );
        clearTimeout(timer);
        socket.end();
        resolve({ ok: true, codes });
      } catch (error) {
        clearTimeout(timer);
        socket.destroy();
        reject(error);
      }
    });
  });
}
