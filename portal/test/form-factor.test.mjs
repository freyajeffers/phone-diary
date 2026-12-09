import assert from "node:assert/strict";
import test from "node:test";

import { formFactorFact, deviceSummaryFacts } from "../src/views/device-summary.js";

// W10-02: a parent has to be able to tell "this phone cannot make calls" from
// "somebody switched the calls permission off", and "this is one person's phone" from
// "three people share this tablet and the limits cover one of them".
//
// The facts themselves come from the phone (`devices.info`), validated upstream against a
// closed vocabulary. What this file pins is the copy: that only a reported word produces a
// sentence, that an unrecognised word produces nothing rather than something wrong, and that
// the extra fact disappears entirely on an older client so the three familiar facts stay
// three.

const deviceWith = (info) => ({
  id: "d1",
  nickname: "Freya phone",
  model: "Pixel 7a",
  policy_state: "active",
  last_seen_at: new Date().toISOString(),
  timezone: "America/Los_Angeles",
  info,
});

test("a Wi-Fi tablet says the silence is the hardware", () => {
  const fact = formFactorFact(deviceWith({ form_factor: "tablet", telephony_capabilities: "none" }));
  assert.equal(fact.label, "Tablet");
  assert.match(fact.detail, /no SIM/);
  assert.match(fact.detail, /not a setting/);
});

test("a phone with a SIM says so, and does not call itself a tablet", () => {
  const fact = formFactorFact(
    deviceWith({ form_factor: "phone", telephony_capabilities: "voice_sms_data" }),
  );
  assert.equal(fact.label, "Phone");
  assert.match(fact.detail, /place calls/);
  assert.doesNotMatch(fact.detail, /two columns/);
});

test("a shared tablet warns that the limits cover one profile", () => {
  const fact = formFactorFact(
    deviceWith({
      form_factor: "tablet",
      telephony_capabilities: "none",
      multi_user_posture: "primary_of_many",
    }),
  );
  assert.match(fact.detail, /no SIM/);
  assert.match(fact.detail, /More than one person can sign in/);
  assert.match(fact.detail, /not to the others/);
});

test("a secondary profile warns that limits do not follow the main user", () => {
  const fact = formFactorFact(
    deviceWith({ form_factor: "tablet", telephony_capabilities: "none", multi_user_posture: "secondary_user" }),
  );
  assert.match(fact.detail, /secondary profile/);
  assert.match(fact.detail, /do not follow/);
});

test("a work profile says the limits stay inside it", () => {
  const fact = formFactorFact(
    deviceWith({ form_factor: "phone", telephony_capabilities: "voice_sms", multi_user_posture: "managed_profile" }),
  );
  assert.match(fact.detail, /work profile/);
});

test("an unrecognised form factor renders nothing at all", () => {
  assert.equal(formFactorFact(deviceWith({ form_factor: "phablet" })), null);
  assert.equal(formFactorFact(deviceWith({ form_factor: "unknown" })), null);
  assert.equal(formFactorFact(deviceWith({})), null);
  assert.equal(formFactorFact({}), null);
  assert.equal(formFactorFact(null), null);
});

test("an older client keeps the three facts it always had", () => {
  const html = deviceSummaryFacts(deviceWith({}), { id: "f1", name: "Household" });
  assert.doesNotMatch(html, /What it runs on/);
  assert.match(html, /Last check-in/);
  assert.match(html, /Its own time zone/);
  assert.match(html, /Will a limit hold\?/);
});

test("a reported form factor adds a fourth fact, labelled and escaped", () => {
  const html = deviceSummaryFacts(
    deviceWith({ form_factor: "tablet", telephony_capabilities: "none" }),
    { id: "f1", name: "Household" },
  );
  assert.match(html, /<dt>What it runs on<\/dt>/);
  assert.match(html, /<dd>Tablet<br>/);
  // The sentence is the phone's own words rendered as text, never as markup.
  assert.doesNotMatch(html, /<script/);
});

test("the demo family gets no fourth fact either", () => {
  // The demo device carries no `info`, so the summary stays the shape the demo page pins.
  const html = deviceSummaryFacts({ id: "d1", model: "Demo phone" }, { id: "demo-family" }, true);
  assert.doesNotMatch(html, /What it runs on/);
});
