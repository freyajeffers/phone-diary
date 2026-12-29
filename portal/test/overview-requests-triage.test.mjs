import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";

import { CSS, overviewPage, requestsPage } from "../src/views.js";
import { viewsBundle } from "./source-bundle.mjs";
import { timeRequestReturnTarget } from "../src/lib/ux-helpers.js";

// W02-09: an unanswered ask is the one thing on this portal that is a person waiting.
//
// It can be answered from two pages — the family overview and Requests — and it used to
// be laid out twice: "Give 15 min" and "No" buttons a screen reader hears once per row
// with nothing to tell the rows apart, a duration spoken as "fifteen min", and a
// timestamp that was a relative phrase with no machine-readable value behind it. The
// tests below pin the single renderer both pages now share.

const family = { id: "f1", name: "Winslow household" };
const freya = {
  id: "d1",
  nickname: "Freya phone",
  model: "Pixel 7a",
  policy_state: "active",
  last_seen_at: "2026-12-05T11:00:00.000Z",
};
const milo = { id: "d2", nickname: "Milo", model: "Moto", policy_state: "active", last_seen_at: null };

/** A pending ask shaped the way `pendingTimeRequests` returns one, with a timestamp as
 * Postgres prints it — a space, not a `T`. */
const ask = (extra = {}) => ({
  id: "r1",
  device_id: "d1",
  package_name: "com.google.android.youtube",
  minutes_requested: 15,
  note: "one more video",
  created_at: "2026-12-05 11:55:00+00",
  ...extra,
});

const labels = new Map([["com.google.android.youtube", "YouTube"]]);

const overview = (extra = {}) =>
  overviewPage({
    devices: [freya],
    usage: { d1: { seconds: 600, basis: "today" } },
    family,
    email: "parent@example.com",
    csrf: "csrf",
    ...extra,
  });

const requests = (extra = {}) =>
  requestsPage({
    family,
    commands: [],
    devices: [freya],
    email: "parent@example.com",
    csrf: "csrf",
    ...extra,
  });

/** The section, so a test cannot accidentally assert against a nearby sentence. */
function asksSection(html) {
  return html.match(/<section class="card asks"[^]*?<\/section>/)?.[0] ?? "";
}

/** Return the native controls and their explicit accessible names. */
function triageButtons(section) {
  return [...section.matchAll(/<button\b[^>]*>[\s\S]*?<\/button>/g)].map(([markup]) => {
    const inner = markup.match(/<button\b[^>]*>([\s\S]*?)<\/button>/)[1];
    const hiddenAt = inner.indexOf('<span class="sr-only">');
    const visible = inner.slice(0, hiddenAt === -1 ? inner.length : hiddenAt);
    return {
      markup,
      accessible: markup.match(/\baria-label="([^"]*)"/)?.[1] ?? "",
      visible,
    };
  });
}

test("the overview leads with the ask, above the phones it is about", () => {
  const html = overview({ asks: [ask()], appLabels: labels });
  const asksAt = html.indexOf("1 ask waiting for an answer");
  const cardsAt = html.indexOf('<div class="cards dashboard-grid">');
  assert.ok(asksAt > 0, "the ask is not on the page at all");
  assert.ok(cardsAt > asksAt, "the ask has to come before the family summary");
  assert.match(html, /<section class="card asks" aria-labelledby="asks-waiting">/);
  assert.match(html, /<h2 id="asks-waiting">1 ask waiting for an answer<\/h2>/);
});

test("a timestamp is a <time datetime>, not a phrase a machine cannot read", () => {
  const section = asksSection(overview({ asks: [ask()], appLabels: labels }));
  assert.match(section, /<time datetime="2026-12-05T11:55:00.000Z" title="[^"]+ UTC">/);
  // The stored column is a Postgres timestamp with a space in it; printing it verbatim
  // makes the browser drop the attribute, which is worse than no element at all.
  assert.doesNotMatch(section, /datetime="2026-12-05 11:55/);
});

test("the amount is written as a duration, in words, not as an abbreviation", () => {
  const section = asksSection(overview({ asks: [ask()], appLabels: labels }));
  assert.match(section, /<td data-label="Asked for">15 minutes<\/td>/);
  // 90 minutes is the shape that used to read "90 min"; the same helper says the hours.
  const longer = asksSection(overview({ asks: [ask({ minutes_requested: 90 })], appLabels: labels }));
  assert.match(longer, /<td data-label="Asked for">1 hour 30 minutes<\/td>/);
});

test("every answer has a unique per-app approve or deny accessible name", () => {
  const expected = [
    "+15m: Approve 15 more minutes for YouTube on Freya phone",
    "+30m: Approve 30 more minutes for YouTube on Freya phone",
    "Decline: Deny the request for YouTube on Freya phone",
    "+15m: Approve 15 more minutes for Chrome on Milo",
    "+30m: Approve 30 more minutes for Chrome on Milo",
    "Decline: Deny the request for Chrome on Milo",
  ];
  const pages = {
    overview: overview({ asks: [ask(), ask({ id: "r2", device_id: "d2", package_name: "com.android.chrome" })], devices: [freya, milo], appLabels: labels }),
    requests: requests({ asks: [ask(), ask({ id: "r2", device_id: "d2", package_name: "com.android.chrome" })], devices: [freya, milo], appLabels: labels }),
  };
  for (const [page, html] of Object.entries(pages)) {
    const section = asksSection(html);
    const controls = triageButtons(section);
    assert.deepEqual(controls.map(({ accessible }) => accessible), expected, `${page} labels identify each app and action`);
    assert.equal(new Set(controls.map(({ accessible }) => accessible)).size, controls.length, `${page} labels must be unique`);
    for (const { accessible, visible, markup } of controls) {
      assert.ok(accessible.startsWith(visible), `${page}: the visible label is not in "${accessible}"`);
      assert.match(accessible, /\b(?:Approve|Deny)\b/);
      assert.match(accessible, /(?:YouTube|Chrome) on (?:Freya phone|Milo)/);
      assert.match(markup, /<button type="submit"/, `${page}: answers stay native keyboard-submit controls`);
    }
    // The second ask's app has no friendly label stored, so it falls back to the package's
    // last segment rather than showing "com.android.chrome" raw.
    assert.match(section, /Approve 15 more minutes for Chrome on Milo/);
  }
});

test("what is written on the button is the start of what is spoken", () => {
  // WCAG 2.5.3: a speech-input user says the words she can see, so the explicit accessible
  // name must contain them rather than replace them with something else. The hidden text is
  // also kept in sync as a fallback for user agents that do not expose aria-label.
  const section = asksSection(overview({ asks: [ask()], appLabels: labels }));
  const buttons = [...section.matchAll(/<button[^>]*>([^]*?)<\/button>/g)];
  assert.equal(buttons.length, 3, "a quarter hour, half an hour, and a no");
  for (const [, inner] of buttons) {
    const visible = inner.replace(/<span class="sr-only">[^]*?<\/span>/, "").replaceAll("&#39;", "'");
    let stripped = inner;
    for (let previous = ""; previous !== stripped; ) {
      previous = stripped;
      stripped = stripped.replace(/<[^>]*>/g, "");
    }
    const spoken = stripped.replaceAll("&#39;", "'");
    assert.ok(spoken.startsWith(visible), `"${visible}" is not how "${spoken}" begins`);
  }
});

test("the ask says who said what, when, and what it is asking for", () => {
  const section = asksSection(overview({ asks: [ask()], appLabels: labels }));
  assert.match(section, /<td data-label="Phone">Freya phone<\/td>/);
  assert.match(section, /<td data-label="App" title="com\.google\.android\.youtube">YouTube<\/td>/);
  // The reason is a chip now, not a paragraph in a cell: it is what the ask is about as
  // much as the app is, so it is drawn as one label beside it.
  assert.match(section, /<td data-label="They said" class="meta"><span class="pill reason">one more video<\/span><\/td>/);
  assert.match(section, /<th scope="col">Asked for<\/th>/);
  // Every cell carries the heading it belongs to, because on a phone the table becomes a
  // card and the header row is gone.
  for (const label of ["Phone", "App", "Asked for", "They said", "When", "Answer"]) {
    assert.match(section, new RegExp(`data-label="${label}"`), `the ${label} cell has no mobile label`);
  }
});

test("an ask with no note is a dash, not an empty cell that reads as a mistake", () => {
  const section = asksSection(overview({ asks: [ask({ note: null })], appLabels: labels }));
  assert.match(section, /<td data-label="They said" class="meta"><span class="meta">—<\/span><\/td>/);
});

test("the two answers a parent gives are one click each, and the ask's own size is never lost", () => {
  // The phone asks for fifteen (`BLOCK_REQUEST_MINUTES`), so the preset that matches the
  // ask and the one that doubles it are the two a parent actually presses.
  const quarterHour = asksSection(overview({ asks: [ask()], appLabels: labels }));
  assert.match(
    quarterHour,
    /name="grant" value="15" aria-label="\+15m: Approve 15 more minutes for YouTube on Freya phone">\+15m<span class="sr-only">: Approve 15 more minutes for YouTube on Freya phone<\/span><\/button>/,
  );
  assert.match(
    quarterHour,
    /name="grant" value="30" aria-label="\+30m: Approve 30 more minutes for YouTube on Freya phone">\+30m<span class="sr-only">: Approve 30 more minutes for YouTube on Freya phone<\/span><\/button>/,
  );
  assert.doesNotMatch(quarterHour, /value="asked"/, "fifteen is already one of the presets");

  // An hour is not, so the ask gets a button of its own: a request for an hour has to be
  // answerable at an hour rather than only at half of it.
  const hour = asksSection(overview({ asks: [ask({ minutes_requested: 60 })], appLabels: labels }));
  assert.match(
    hour,
    /name="grant" value="asked" aria-label="Approve 1 hour for YouTube on Freya phone">Approve 1 hour<span class="sr-only"> for YouTube on Freya phone<\/span><\/button>/,
  );
  assert.match(hour, /name="grant" value="15" aria-label="\+15m: Approve 15 more minutes for YouTube on Freya phone">\+15m/);
  assert.match(hour, /name="grant" value="30" aria-label="\+30m: Approve 30 more minutes for YouTube on Freya phone">\+30m/);
});

test("every grant is a number rpc_resolve_time_request_v1 accepts", () => {
  for (const requested of [5, 15, 30, 45, 120]) {
    const section = asksSection(overview({ asks: [ask({ minutes_requested: requested })], appLabels: labels }));
    const values = [...section.matchAll(/name="grant" value="([^"]*)"/g)].map((match) => match[1]);
    assert.deepEqual(values.slice(0, 2), ["15", "30"], `the presets come first for ${requested}`);
    assert.equal(
      values.includes("asked"),
      requested !== 15 && requested !== 30,
      `an ask for ${requested} minutes got the wrong set of answers`,
    );
    for (const value of values) {
      const minutes = value === "asked" ? requested : Number(value);
      assert.ok(minutes >= 5 && minutes <= 120, `${value} is outside the RPC's 5..120 window`);
    }
  }
});

test("the ask that has waited longest is answered first", () => {
  const older = ask({ id: "old", created_at: "2026-12-05 09:00:00+00" });
  const newer = ask({ id: "new", created_at: "2026-12-05 11:55:00+00" });
  // The overview flattens one list per phone, so the order the query returns is not the
  // order a parent reads: the queue sorts its own rows.
  const section = asksSection(overview({ asks: [newer, older], appLabels: labels }));
  assert.ok(
    section.indexOf("time-requests/old") < section.indexOf("time-requests/new"),
    "the newest ask is at the top",
  );

  // A row whose timestamp cannot be read is not evidence of being first.
  const broken = asksSection(overview({ asks: [ask({ id: "bad", created_at: "" }), older], appLabels: labels }));
  assert.ok(broken.indexOf("time-requests/old") < broken.indexOf("time-requests/bad"));
});

test("the reason chip wraps instead of widening the queue", () => {
  const rule = /\.pill\.reason \{[^}]*\}/.exec(CSS);
  assert.ok(rule, "the stylesheet has no .pill.reason");
  assert.match(rule[0], /white-space: normal/, "a 200-character note must not be one unbreakable line");
  assert.match(rule[0], /max-width: 24rem/);
});

test("both pages carry the same landmark and the same rules", () => {
  const onOverview = asksSection(overview({ asks: [ask()], appLabels: labels }));
  const onRequests = asksSection(requests({ asks: [ask()], appLabels: labels }));
  assert.ok(onOverview.length > 0, "the overview renders no ask section");
  assert.equal(
    onOverview.replace(/name="return_to" value="[^"]*"/, ""),
    onRequests.replace(/name="return_to" value="[^"]*"/, ""),
    "the two pages must not drift into two different ask layouts",
  );
});

test("each answer form says which page it was answered on", () => {
  const fromOverview = asksSection(overview({ asks: [ask()], appLabels: labels }));
  const fromRequests = asksSection(requests({ asks: [ask()], appLabels: labels }));

  assert.match(fromOverview, /name="csrf" value="csrf"/);
  assert.match(fromOverview, /name="return_to" value="\/f\/f1"/);
  assert.match(fromRequests, /name="return_to" value="\/f\/f1\/requests"/);
  assert.match(fromOverview, /<form method="post" action="\/f\/f1\/time-requests\/r1">/);
  assert.match(fromOverview, /name="minutes" value="15"/);
});

test("the overview's own return_to is a destination the server accepts", () => {
  // The rendered value, not a literal written in the test: the form and the validator
  // have to agree, or answering from the overview silently lands on Requests.
  const section = asksSection(overview({ asks: [ask()], appLabels: labels }));
  const returnTo = section
    .match(/name="return_to" value="([^"]*)"/)[1]
    .replaceAll("&quot;", '"')
    .replaceAll("&#39;", "'");
  assert.equal(timeRequestReturnTarget({ returnTo, familyId: "f1" }), "/f/f1");
});

test("one ask is a sentence and several are counted", () => {
  assert.match(overview({ asks: [ask()], appLabels: labels }), /1 ask waiting for an answer/);
  assert.match(
    overview({ asks: [ask(), ask({ id: "r2" })], appLabels: labels }),
    /2 asks waiting for an answer/,
  );
});

test("no asks means no section, not an empty one that says zero", () => {
  for (const html of [overview(), requests()]) {
    assert.doesNotMatch(html, /asks-waiting/);
    assert.doesNotMatch(html, /ask waiting for an answer/);
  }
});

test("nothing the phone sends can become markup in the ask row", () => {
  const html = overview({
    asks: [ask({ note: '</td><script>alert(1)</script>', package_name: 'x"><img src=x>' })],
    appLabels: new Map([["x\"><img src=x>", "<b>YouTube</b>"]]),
  });
  const section = asksSection(html);
  assert.doesNotMatch(section, /<script>alert/);
  assert.doesNotMatch(section, /<img src=x>/);
  assert.match(section, /&lt;b&gt;YouTube&lt;\/b&gt;/);
});

test("a nickname with a quote cannot break the label it is spoken in", () => {
  const named = { ...freya, nickname: 'Freya "the" phone' };
  const section = asksSection(overview({ devices: [named], asks: [ask()], appLabels: labels }));
  assert.match(section, /aria-label="\+15m: Approve 15 more minutes for YouTube on Freya &quot;the&quot; phone"/);
  assert.match(section, /<span class="sr-only">: Approve 15 more minutes for YouTube on Freya &quot;the&quot; phone<\/span>/);
  assert.doesNotMatch(section, /on Freya "the" phone<\/span>/);
});

test("answering needs no script, and a fragment swap cannot take an ask away", () => {
  const section = asksSection(overview({ asks: [ask()], appLabels: labels }));
  assert.doesNotMatch(section, /<script/);
  // The 15-second live fragment replaces anything carrying data-refresh-target. An ask
  // inside one would vanish from the page while it was still waiting for an answer.
  assert.doesNotMatch(section, /data-refresh-target/);

  // And this change must not have cost the device page its two live hooks.
  const source = viewsBundle();
  assert.match(source, /data-refresh-target="device-live-summary"/);
  assert.match(source, /data-refresh-target="device-live-commands"/);
});

test("a command's issued time is machine-readable too", () => {
  const html = requests({
    commands: [{ device_id: "d1", kind: "pause", state: "queued", issued_at: "2026-12-06 18:00:00+00" }],
  });
  assert.match(html, /<time datetime="2026-12-06T18:00:00\.000Z" title="[^"]+ UTC">/);
  assert.doesNotMatch(html, /datetime="2026-12-06 18:00/, "a Postgres timestamp is not a datetime value");
  // The commands table restates its headers on a phone like every other table here.
  for (const label of ["Device", "Command", "State", "Issued"]) {
    assert.match(html, new RegExp(`<th scope="col">${label}</th>`));
    assert.match(html, new RegExp(`data-label="${label}"`));
  }
});
