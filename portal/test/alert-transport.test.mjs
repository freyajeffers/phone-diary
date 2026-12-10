// The two transports an alert can leave by (W09-04): an authenticated ntfy publish, and
// the TLS SMTP fallback.
//
// Both are exercised over a real socket, not a mock: an HTTP server that records what
// arrived, and a TLS server with an openssl-minted certificate that speaks enough SMTP to
// complete a session. A transport that is unit-tested only against a fake is a transport
// nobody has seen work.

import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { mkdtempSync, readFileSync } from "node:fs";
import { createServer as createHttpServer } from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { createServer as createTlsServer } from "node:tls";

import {
  dotStuff,
  ntfyRequest,
  runSmtpScript,
  sendNtfy,
  sendSmtp,
  smtpMessage,
  smtpScript,
} from "../../tools/ops/transport.mjs";

test("the ntfy publish is a POST with the message in the body and a safe title", () => {
  const request = ntfyRequest({
    baseUrl: "https://ntfy.example.test/",
    topic: "/phone-diary",
    token: "tk_test",
    title: "PD-ALERT-BACKUP-STALE open\nsecond line",
    message: "Backup age: 51.4 h.\nRunbook: RB-04.",
    priority: "urgent",
    tags: ["rotating_light"],
  });
  assert.equal(request.url, "https://ntfy.example.test/phone-diary");
  assert.equal(request.method, "POST");
  assert.equal(request.headers.Title, "PD-ALERT-BACKUP-STALE open second line");
  assert.equal(request.headers.Priority, "urgent");
  assert.equal(request.headers.Tags, "rotating_light");
  assert.equal(request.headers.Authorization, "Bearer tk_test");
  assert.match(request.body, /Runbook: RB-04\./);

  // A missing topic is a configuration mistake, and a publish to "" would go somewhere
  // else entirely.
  assert.throws(() => ntfyRequest({ baseUrl: "https://x.test", topic: "", title: "t", message: "m" }));
});

test("sendNtfy reports the server's answer instead of assuming success", async () => {
  /** @type {{method?: string, headers?: any, body?: string}[]} */
  const seen = [];
  let status = 200;
  const server = createHttpServer((request, response) => {
    let body = "";
    request.setEncoding("utf8");
    request.on("data", (chunk) => {
      body += chunk;
    });
    request.on("end", () => {
      seen.push({ method: request.method, headers: request.headers, body });
      response.writeHead(status, { "content-type": "application/json" });
      response.end("{}");
    });
  });
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const port = /** @type {any} */ (server.address()).port;

  try {
    const request = ntfyRequest({
      baseUrl: `http://127.0.0.1:${port}`,
      topic: "pd",
      token: "tk_test",
      title: "PD-ALERT-SUPABASE-DOWN open",
      message: "Supabase answers its health probe.",
      tags: ["warning"],
    });
    assert.deepEqual(await sendNtfy(request), { ok: true, status: 200 });
    assert.equal(seen.length, 1);
    assert.equal(seen[0].method, "POST");
    assert.match(String(seen[0].headers?.title), /PD-ALERT-SUPABASE-DOWN/);
    assert.match(String(seen[0].body), /Supabase answers its health probe\./);

    status = 403;
    assert.deepEqual(await sendNtfy(request), { ok: false, status: 403 });
  } finally {
    await new Promise((resolve) => server.close(resolve));
  }
});

test("the SMTP message is CRLF, dot-stuffed, and cannot be header-injected", () => {
  const message = smtpMessage({
    from: "alerts@phone-diary.test",
    to: "parent@example.test",
    subject: "PD-ALERT-DB-PRESSURE open\r\nBcc: attacker@example.test",
    body: "Database share: 88%.\n.\nRunbook: RB-01.",
    date: new Date("2026-12-09T20:00:00Z"),
    messageId: "<fixed@phone-diary.local>",
  });

  assert.match(message, /^From: alerts@phone-diary\.test\r\n/m);
  assert.match(message, /^Subject: PD-ALERT-DB-PRESSURE open Bcc: attacker@example\.test\r\n/m);
  assert.equal(message.includes("\r\nBcc:"), false, "a header cannot be added through the subject");
  assert.equal(message.includes("\n") && !message.includes("\r\n"), false);
  // Dot-stuffing: the body's own "." became "..", so it cannot end DATA early.
  assert.match(message, /\r\n\.\.\r\n/);
  assert.equal(dotStuff(".\n"), "..\r\n");
});

test("the SMTP script skips the 334 follow-up when the server accepts the initial response", async () => {
  const message = "Subject: x\r\n\r\nbody\r\n.";
  const script = smtpScript({
    ehloName: "relay.test",
    user: "alerts",
    pass: "secret",
    from: "a@b.test",
    to: "c@d.test",
    message,
  });

  /** @type {string[]} */
  const written = [];
  const replies = ["220 hello", "250 ok", "235 authenticated", "250 ok", "250 ok", "354 go", "250 queued", "221 bye"];
  let index = 0;
  const codes = await runSmtpScript(script, {
    write: (line) => written.push(line),
    read: async () => replies[index++] ?? "500 unexpected",
  });

  assert.deepEqual(codes, ["220", "250", "235", "250", "250", "354", "250", "221"]);
  assert.equal(written.some((line) => line.startsWith("AUTH PLAIN ")), true);
  assert.equal(written.filter((line) => line === "\r\n").length, 0, "the 334 branch did not run");

  // The 334 branch: a server that wants the credential in a second step.
  written.length = 0;
  index = 0;
  const challenge = ["220 hello", "250 ok", "334 ", "235 authenticated", "250 ok", "250 ok", "354 go", "250 queued", "221 bye"];
  const second = await runSmtpScript(script, {
    write: (line) => written.push(line),
    read: async () => challenge[index++] ?? "500 unexpected",
  });
  assert.deepEqual(second, ["220", "250", "334", "235", "250", "250", "354", "250", "221"]);
  assert.equal(written.filter((line) => line === "\r\n").length, 1);

  // A refusal is an error, not a warning.
  await assert.rejects(
    runSmtpScript(script, { write: () => {}, read: async () => "535 bad credentials" }),
    /smtp: expected/,
  );
});

test("sendSmtp completes a real TLS session against a certificate it was given", async () => {
  const dir = mkdtempSync(join(tmpdir(), "pd-smtp-"));
  execFileSync("openssl", [
    "req",
    "-x509",
    "-newkey",
    "rsa:2048",
    "-nodes",
    "-keyout",
    join(dir, "key.pem"),
    "-out",
    join(dir, "cert.pem"),
    "-days",
    "1",
    "-subj",
    "/CN=127.0.0.1",
    "-addext",
    "subjectAltName=IP:127.0.0.1",
  ]);

  /** @type {string[]} */
  const commands = [];
  let body = "";
  let inData = false;

  const server = createTlsServer(
    { key: readFileSync(join(dir, "key.pem")), cert: readFileSync(join(dir, "cert.pem")) },
    (socket) => {
      socket.setEncoding("utf8");
      let buffer = "";
      socket.write("220 relay.test ESMTP\r\n");
      socket.on("data", (chunk) => {
        buffer += chunk;
        if (inData) {
          const end = buffer.indexOf("\r\n.\r\n");
          if (end === -1) return;
          body = buffer.slice(0, end);
          buffer = buffer.slice(end + 5);
          inData = false;
          socket.write("250 2.0.0 queued\r\n");
        }
        let at = buffer.indexOf("\r\n");
        while (at !== -1) {
          const line = buffer.slice(0, at);
          buffer = buffer.slice(at + 2);
          commands.push(line);
          if (line.startsWith("EHLO")) socket.write("250-relay.test\r\n250 8BITMIME\r\n");
          else if (line.startsWith("AUTH PLAIN")) socket.write("235 2.7.0 authenticated\r\n");
          else if (line.startsWith("MAIL FROM")) socket.write("250 2.1.0 ok\r\n");
          else if (line.startsWith("RCPT TO")) socket.write("250 2.1.5 ok\r\n");
          else if (line === "DATA") {
            inData = true;
            socket.write("354 end with .\r\n");
          } else if (line === "QUIT") {
            socket.write("221 2.0.0 bye\r\n");
            socket.end();
          }
          at = buffer.indexOf("\r\n");
        }
      });
    },
  );

  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const port = /** @type {any} */ (server.address()).port;

  try {
    const result = await sendSmtp({
      host: "127.0.0.1",
      port,
      user: "alerts",
      pass: "secret",
      from: "alerts@phone-diary.test",
      to: "parent@example.test",
      subject: "PD-ALERT-BACKUP-STALE open",
      body: "Backup age: 51.4 h.\nRunbook: RB-04.",
      ca: readFileSync(join(dir, "cert.pem")),
      timeoutMs: 5000,
    });
    assert.equal(result.ok, true);
    assert.deepEqual(result.codes, ["220", "250", "235", "250", "250", "354", "250", "221"]);
    assert.equal(commands.some((line) => line.startsWith("MAIL FROM:<alerts@phone-diary.test>")), true);
    assert.equal(commands.some((line) => line.startsWith("RCPT TO:<parent@example.test>")), true);
    assert.match(body, /Subject: PD-ALERT-BACKUP-STALE open/);
    assert.match(body, /Runbook: RB-04\./);
  } finally {
    await new Promise((resolve) => server.close(resolve));
  }
});
