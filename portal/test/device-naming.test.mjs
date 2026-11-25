import assert from "node:assert/strict";
import test from "node:test";

import { overviewPage } from "../src/views.js";

// A child may rename her own phone; what the parent must not have to infer is whose word
// "old phone" is. The card says so, and only when the phone is the one that renamed it.
const family = { id: "f1", name: "Household" };

const render = (nicknameSetBy) =>
  overviewPage({
    devices: [{
      id: "d1",
      nickname: "Maddie phone",
      nickname_set_by: nicknameSetBy,
      model: "Pixel 7a",
      policy_state: "active",
      last_seen_at: new Date().toISOString(),
    }],
    usage: { d1: { seconds: 600, basis: "today" } },
    topByDevice: { d1: [] },
    family,
    email: "p@example.com",
    csrf: "t",
  });

test("a name the child chose is marked as theirs", () => {
  const html = render("child");
  assert.match(html, /Maddie phone/);
  assert.match(html, /named by the phone/);
});

test("a name the parent chose is not marked", () => {
  assert.doesNotMatch(render("parent"), /named by the phone/);
});

test("the enrolment default is not marked either", () => {
  assert.doesNotMatch(render(null), /named by the phone/);
});
