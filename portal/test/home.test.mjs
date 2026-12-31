import assert from "node:assert/strict";
import test from "node:test";
import { Window } from "happy-dom";

import { homeAnswer, homePanel } from "../src/views.js";

// The defect this file exists for: the card answered `distance <= radius + accuracy`.
// A coarsened position is a ~1 km grid reported with a correspondingly huge accuracy, so
// the slack swallowed the radius and every coarsened fix read "At home" — the most
// reassuring possible answer, produced by the least reliable possible datum. An accuracy
// wider than the circle was likewise treated as evidence of being inside it.

const home = 150;

test("inside the circle is home", () => {
  const answer = homeAnswer({ distance_m: 40, accuracy_m: 12, precision: "exact", radius_m: home });
  assert.equal(answer.kind, "home");
});

test("outside the circle is away, with the distance kept", () => {
  const answer = homeAnswer({ distance_m: 900, accuracy_m: 15, precision: "exact", radius_m: home });
  assert.equal(answer.kind, "away");
  assert.equal(answer.distance_m, 900);
});

test("a coarsened fix cannot tell, and must not read as home", () => {
  // Exactly the old failure: a ~1 km grid inside 150 m + 1000 m of slack.
  const answer = homeAnswer({ distance_m: 300, accuracy_m: 1000, precision: "approximate", radius_m: home });
  assert.equal(answer.kind, "cannot-tell");
  assert.equal(answer.reason, "coarse");
});

test("an accuracy wider than the circle cannot tell, even when the distance is inside", () => {
  const answer = homeAnswer({ distance_m: 60, accuracy_m: 400, precision: "exact", radius_m: home });
  assert.equal(answer.kind, "cannot-tell");
  assert.equal(answer.reason, "imprecise");
});

test("a fix with no accuracy is still usable, because exactness is the stronger claim", () => {
  const answer = homeAnswer({ distance_m: 30, accuracy_m: null, precision: "exact", radius_m: home });
  assert.equal(answer.kind, "home");
});

test("no distance is unknown rather than away", () => {
  assert.equal(homeAnswer({ distance_m: null, accuracy_m: 10, radius_m: home }).kind, "unknown");
  assert.equal(homeAnswer({ distance_m: undefined, accuracy_m: 10, radius_m: home }).kind, "unknown");
});

test("a larger circle admits what a small one refuses", () => {
  const far = { distance_m: 700, accuracy_m: 800, precision: "exact", radius_m: 1000 };
  assert.equal(homeAnswer(far).kind, "home");
  assert.equal(homeAnswer({ ...far, radius_m: 150 }).kind, "cannot-tell");
});

// Withdrawing home deletes the only place the family ever declared, so it is a disclosure
// and not a button under the sentence saying home is set. The properties worth pinning:
// it starts closed, the only submit that reaches the clear route is inside it, the form
// carries the token that route checks, and something before the button says what stays.
const withHome = () =>
  homePanel({
    csrf: "csrf-token",
    familyId: "f1",
    home: { latitude: 39.5, longitude: -119.8, radius_m: 150, set_at: "2026-12-06T10:00:00Z" },
    newestFix: null,
  });

test("forgetting home is a closed confirmation, not a button beside the sentence", () => {
  const html = withHome();
  assert.match(html, /<details class="confirm">\s*<summary>Forget where home is<\/summary>/);
  assert.doesNotMatch(html, /<details class="confirm"[^>]*\sopen/, "a disclosure that starts open is a button");
  assert.equal(html.split("home/clear").length - 1, 1, "one form reaches the clear route");
  assert.ok(
    html.indexOf("home/clear") > html.indexOf('<details class="confirm">'),
    "the clear form is inside the disclosure",
  );
  assert.match(html, /<input type="hidden" name="csrf" value="csrf-token">/);
});

test("the Clear Home summary names a native disclosure and toggles open and closed", () => {
  const window = new Window();
  // The renderer output is trusted fixture markup; this DOM mount exercises native details
  // behavior without introducing a browser or treating user input as HTML.
  window.document.body.innerHTML = withHome();
  const details = window.document.querySelector("details.confirm");
  assert.ok(details, "Clear Home is wrapped in a details disclosure");
  const summary = details.firstElementChild;
  assert.equal(summary?.localName, "summary", "the disclosure is named by its summary");
  assert.equal(summary?.textContent?.trim(), "Forget where home is", "the summary is the accessible name");
  assert.ok(summary, "the summary is present before exercising native toggling");
  assert.equal(details.open, false, "the disclosure starts closed");

  summary.click();
  assert.equal(details.open, true, "the native summary opens the disclosure");
  assert.equal(details.hasAttribute("open"), true, "opening sets the native open state");

  summary.click();
  assert.equal(details.open, false, "the native summary closes the disclosure");
  assert.equal(details.hasAttribute("open"), false, "closing removes the native open state");
});

test("the confirmation says what goes and what stays before it offers the button", () => {
  const html = withHome();
  const disclosure = html.slice(html.indexOf('<details class="confirm">'));
  const explanation = disclosure.indexOf('class="meta"');
  const button = disclosure.indexOf("<button");
  assert.ok(explanation > -1 && button > explanation, "the consequence comes before the control");
  // "Forget" sounds like it erases the diary. It does not, and the sentence says so.
  assert.match(disclosure, /diary/i);
});

test("the home panel talks about a child without a gender assumption", () => {
  // "whether the child is home" is a sentence about someone else's family. The panel that
  // withdraws the only place a family ever declared is not the place to guess a pronoun.
  const html = withHome();
  assert.doesNotMatch(html, /\b(she|her|hers)\b/i);
  assert.match(html, /whether your\s+child is home/);
});

test("when home was set is a timestamp, not only a phrase", () => {
  assert.match(withHome(), /<time datetime="2026-12-06T10:00:00\.000Z" title="[^"]+ UTC">/);
});
