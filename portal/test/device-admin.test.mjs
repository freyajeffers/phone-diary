import assert from "node:assert/strict";
import test from "node:test";

import { deviceCapabilities } from "../src/lib/queries.js";
import { deviceLiveFragment, devicePage } from "../src/views.js";

// The device-admin fact on the phone page.
//
// The bug this file exists for: the page showed whether limits would hold, and nothing
// about removal deterrence, so a phone with no active admin read as "the limits are
// off" when only the protection against uninstalling was gone. The two are decided by
// different Android machinery: an admin component makes Android ask before removal, and
// the accessibility service is what enforces a time limit. A sentence that borrows the
// second to describe the first is a warning the parent cannot act on.
//
// The other half of the contract is silence: a phone older than the one that reports
// `device_admin` has no row, and a row that is not one of the three states is not a
// state to render. Either way the page must not imply an answer.

const base = (overrides = {}) => ({
  device: {
    id: "d1",
    nickname: "Freya phone",
    model: "Pixel 7a",
    policy_state: "active",
    last_seen_at: new Date().toISOString(),
    timezone: "America/Los_Angeles",
  },
  policy: { id: "p1", current_revision: 1, status: "active" },
  revision: {
    revision: 1,
    body: { rules: { apps: [], exceptions: [] } },
    published_at: new Date().toISOString(),
    signing_key_id: "local-dev-1",
  },
  usageRows: [],
  commands: [],
  family: { id: "f1", name: "Household" },
  email: "parent@example.com",
  csrf: "csrf",
  capabilities: [],
  required: [],
  ...overrides,
});

const withLimits = (overrides = {}) =>
  base({
    revision: {
      revision: 1,
      body: { rules: { apps: [{ package: "com.android.chrome", daily_budget_seconds: 60 }], exceptions: [] } },
      published_at: new Date().toISOString(),
      signing_key_id: "local-dev-1",
    },
    ...overrides,
  });

const factsOf = (html) => {
  const start = html.indexOf('<dl class="facts">');
  assert.notEqual(start, -1, "the facts list should be rendered");
  return html.slice(start, html.indexOf("</dl>", start));
};

const SECTION_24_4 =
  "Android will ask before Phone Diary can be removed or switched off.";

// A literal regex keeps the escaping in one place; building one with
// new RegExp(..., "\\.") is what the static analyzer flags as incomplete
// string escaping, and the sentence has no other special characters.
const SECTION_24_4_RE =
  /Android will ask before Phone Diary can be removed or switched off\./;

const adminRow = (state, payload = null) => ({
  capability: "device_admin",
  state,
  checked_at: new Date().toISOString(),
  payload,
});

const deactivatedPayload = {
  isDeviceOwner: false,
  adminActive: false,
  hasPublishedPolicy: true,
  deactivatedAt: new Date(Date.now() - 3 * 3600 * 1000).toISOString(),
};

test("the admin state is rendered next to the guard state with the §24.4 wording", () => {
  const html = devicePage(
    base({
      capabilities: [
        { capability: "accessibility", state: "granted" },
        adminRow("active"),
      ],
    }),
  );

  const facts = factsOf(html);
  assert.match(facts, /Will a limit hold\?/, "the guard fact must be there");
  assert.match(facts, SECTION_24_4_RE, "the §24.4 sentence must be there");
  assert.match(facts, /Removal protection/, "the fact needs its own label, not a paragraph in the guard row");

  // "Next to" is a position in the same list, after the guard, not merely somewhere on
  // the page: the two facts are read as a pair.
  assert.ok(
    facts.indexOf("Will a limit hold?") < facts.indexOf(SECTION_24_4),
    "the admin fact must follow the guard fact in the same list",
  );
  // And it is its own row, not a sentence appended to the guard's answer.
  const guardEnd = facts.indexOf("</dd>", facts.indexOf("Will a limit hold?"));
  assert.ok(guardEnd < facts.indexOf(SECTION_24_4), "the sentence must not be inside the guard's <dd>");
});

test("an old phone with no device_admin row shows no admin state and no implied one", () => {
  const html = devicePage(
    base({
      capabilities: [
        { capability: "accessibility", state: "granted" },
        { capability: "location", state: "granted" },
      ],
    }),
  );

  assert.doesNotMatch(html, /Removal protection/);
  assert.doesNotMatch(html, /will (not )?ask before Phone Diary/i, "no row means no state, not an inferred one");
  assert.doesNotMatch(html, /device owner/i);
  // The guard is still rendered, from its own source, and is untouched by the absence.
  assert.match(factsOf(html), /Will a limit hold\?/);
  assert.match(factsOf(html), /not managed|managed phone/);
});

test("an unrecognised admin state is not rendered as a state", () => {
  const html = devicePage(base({ capabilities: [adminRow("something-new")] }));
  assert.doesNotMatch(html, /will (not )?ask before Phone Diary/i);
  assert.doesNotMatch(html, /Removal protection/);
});

test("the 'limits unenforced' wording never appears when only removal deterrence is off", () => {
  // A limited app with the accessibility service on: the limits are genuinely enforced,
  // and the only thing missing is deterrence against removal.
  const html = devicePage(
    withLimits({
      capabilities: [
        { capability: "accessibility", state: "granted" },
        adminRow("inactive", deactivatedPayload),
      ],
    }),
  );

  assert.doesNotMatch(html, /limits (are|is) not being enforced/i);
  assert.doesNotMatch(html, /limits unenforced/i);
  // The sentence that is true here is about removal, and it says so in those words.
  assert.match(html, /Android will not ask before Phone Diary is removed or switched off\./);
  assert.match(html, /Switched off/, "the deactivation time the phone reported should reach the page");

  // Control: the same page with the service off does earn the warning, so the guard is
  // about the state and not about a blanket ban on the sentence.
  const enforced = devicePage(
    withLimits({
      capabilities: [
        { capability: "accessibility", state: "denied" },
        adminRow("inactive", deactivatedPayload),
      ],
    }),
  );
  assert.match(enforced, /limits are not being enforced/i);
});

test("a device owner is not described as an active admin", () => {
  const html = devicePage(base({ capabilities: [adminRow("owner")] }));

  assert.match(html, /Phone Diary is the device owner/);
  assert.match(html, /This is not an active admin/);
  assert.doesNotMatch(html, /will (not )?ask before Phone Diary/i, "an owner is blocked, not asked about");
  assert.match(factsOf(html), /Removal protection/);
});

test("the live refresh fragment carries the same state as the page", () => {
  const fragment = deviceLiveFragment({
    device: base().device,
    family: base().family,
    capabilities: [{ capability: "accessibility", state: "granted" }, adminRow("active")],
  });

  assert.match(fragment, SECTION_24_4_RE);
  // The fragment replaces the whole summary, so the fact cannot be page-only.
  assert.match(fragment, /id="device-live-summary"/);
});

test("the device-admin row is selected from the database", async () => {
  let selected = "";
  const client = {
    from() {
      return {
        select(columns) {
          selected = columns;
          return {
            eq() {
              return Promise.resolve({
                data: [adminRow("active", deactivatedPayload)],
                error: null,
              });
            },
          };
        },
      };
    },
  };

  const rows = await deviceCapabilities(client, "d1");
  assert.match(selected, /payload/, "the deactivation time must reach the page");
  assert.equal(rows.length, 1);
  assert.equal(rows[0].state, "active");
});