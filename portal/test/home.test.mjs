import assert from "node:assert/strict";
import test from "node:test";

import { homeAnswer } from "../src/views.js";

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
