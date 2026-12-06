import assert from "node:assert/strict";
import test from "node:test";

import {
  ERROR_QUERY_KEY,
  FLASH_KEYS,
  NOTICE_QUERY_KEY,
  flashPath,
  returnToTarget,
  timeRequestReturnTarget,
} from "../src/lib/ux-helpers.js";

const BASE = "https://portal.example.org";

/* -------------------------------------------------------------------------- */
/* Where a POST comes back to                                                  */
/* -------------------------------------------------------------------------- */

test("the form's own return path wins when it is a page on this origin", () => {
  assert.equal(returnToTarget({ returnTo: "/f/f1/requests", fallback: "/f/f1" }), "/f/f1/requests");
  assert.equal(returnToTarget({ returnTo: "/f/f1/devices/d1?tab=usage", fallback: "/f/f1" }), "/f/f1/devices/d1?tab=usage");
});

test("a return path that leaves this portal is not a return path", () => {
  for (const hostile of ["https://evil.example/f/f1", "//evil.example/f/f1", "/\\evil.example", "javascript:alert(1)"]) {
    assert.equal(returnToTarget({ returnTo: hostile, fallback: "/f/f1" }), "/f/f1", `${hostile} must not be followed`);
  }
});

test("the referer is the fallback for a form that carries no return field", () => {
  assert.equal(
    returnToTarget({ referer: `${BASE}/f/f1/devices/d1?tab=usage`, baseUrl: BASE, fallback: "/f/f1" }),
    "/f/f1/devices/d1?tab=usage",
  );
});

test("a referer from somewhere else is ignored, not followed", () => {
  assert.equal(returnToTarget({ referer: "https://evil.example/f/f1", baseUrl: BASE, fallback: "/f/f1" }), "/f/f1");
  assert.equal(returnToTarget({ referer: "file:///etc/passwd", baseUrl: BASE, fallback: "/f/f1" }), "/f/f1");
  assert.equal(returnToTarget({ referer: "javascript:alert(1)", baseUrl: BASE, fallback: "/f/f1" }), "/f/f1");
});

test("with nothing usable the control's own page is the destination", () => {
  assert.equal(returnToTarget({ fallback: "/f/f1" }), "/f/f1");
  assert.equal(returnToTarget({ fallback: "https://evil.example" }), "/", "a fallback has to be a path too");
  assert.equal(returnToTarget(), "/");
});

/* -------------------------------------------------------------------------- */
/* Answering a time request                                                    */
/* -------------------------------------------------------------------------- */

test("an answer returns to the page it was given on", () => {
  assert.equal(timeRequestReturnTarget({ returnTo: "/f/f1/requests", familyId: "f1" }), "/f/f1/requests");
  assert.equal(timeRequestReturnTarget({ returnTo: "/f/f1/devices/d1", familyId: "f1" }), "/f/f1/devices/d1");
  // The list's filters survive the round trip, so the answer lands on the list she left.
  assert.equal(timeRequestReturnTarget({ returnTo: "/f/f1/requests?status=pending", familyId: "f1" }), "/f/f1/requests?status=pending");
});

test("only the pages that can answer a request are destinations for one", () => {
  // The overview leads with the asks and says what happened to one, so an answer given
  // there comes back there. Any other page of this portal still goes to Requests, which
  // can always explain what happened.
  assert.equal(timeRequestReturnTarget({ returnTo: "/f/f1", familyId: "f1" }), "/f/f1");
  assert.equal(timeRequestReturnTarget({ returnTo: "/f/f1/reports", familyId: "f1" }), "/f/f1/requests");
  assert.equal(timeRequestReturnTarget({ returnTo: "/account", familyId: "f1" }), "/f/f1/requests");
  // Matched exactly, never by prefix: /f/f10 is another family, and a sub-path of
  // Requests is not one of the pages that can answer.
  assert.equal(timeRequestReturnTarget({ returnTo: "/f/f10", familyId: "f1" }), "/f/f1/requests");
  assert.equal(timeRequestReturnTarget({ returnTo: "/f/f1/requests/all", familyId: "f1" }), "/f/f1/requests");
});

test("another family's page is not a destination, even on this origin", () => {
  // A parent can belong to two households; an answer given here must not surface there.
  assert.equal(timeRequestReturnTarget({ returnTo: "/f/f2/requests", familyId: "f1" }), "/f/f1/requests");
  assert.equal(timeRequestReturnTarget({ returnTo: "/f/f2/devices/d1", familyId: "f1" }), "/f/f1/requests");
});

test("without a family there is nowhere to return to", () => {
  assert.equal(timeRequestReturnTarget({ returnTo: "/f/f1/requests", familyId: "" }), "/");
  assert.equal(timeRequestReturnTarget({ returnTo: "/f/f1/requests", familyId: "../../etc" }), "/");
});

/* -------------------------------------------------------------------------- */
/* The flash that comes back with it                                           */
/* -------------------------------------------------------------------------- */

test("a redirect carries one flash, and it is the one that happened", () => {
  assert.equal(flashPath("/f/f1/devices/d1", { notice: FLASH_KEYS.commandSent }), "/f/f1/devices/d1?notice=command-sent");
  assert.equal(flashPath("/f/f1/devices/d1", { error: "session" }), "/f/f1/devices/d1?error=session");
});

test("an old flash is replaced, never stacked", () => {
  // `?notice=command-sent&error=session` renders a confirmation beside the alert that
  // says nothing happened; whichever she reads first is the one she believes.
  assert.equal(
    flashPath("/f/f1/devices/d1?notice=command-sent", { error: "session" }),
    "/f/f1/devices/d1?error=session",
  );
  assert.equal(flashPath("/f/f1/requests?error=session", { notice: FLASH_KEYS.timeRequestApproved }), "/f/f1/requests?notice=time-request-approved");
});

test("a failure wins when a caller passes both", () => {
  assert.equal(
    flashPath("/f/f1", { notice: FLASH_KEYS.captureSaved, error: "session" }),
    "/f/f1?error=session",
  );
});

test("the rest of the query is kept", () => {
  assert.equal(flashPath("/f/f1/requests?days=7&status=pending", { notice: "capture-saved" }), "/f/f1/requests?days=7&status=pending&notice=capture-saved");
  assert.equal(flashPath("/f/f1#top", { notice: "capture-saved" }), "/f/f1?notice=capture-saved#top", "an anchor survives");
});

test("a flash key that is not a key is dropped, not reflected", () => {
  assert.equal(flashPath("/f/f1", { notice: "\"><script>alert(1)</script>" }), "/f/f1");
  assert.equal(flashPath("/f/f1", { notice: "Two Words" }), "/f/f1");
  assert.equal(flashPath("/f/f1?notice=stale", {}), "/f/f1", "clearing an old flash is a valid thing to ask for");
});

test("a redirect target that leaves the portal is not a target", () => {
  assert.equal(flashPath("//evil.example/f/f1", { notice: "capture-saved" }), "/");
  assert.equal(flashPath("", { notice: "capture-saved" }), "/");
});

test("the flash keys are the lowercase URL shape a lookup table expects", () => {
  for (const [name, key] of Object.entries(FLASH_KEYS)) {
    assert.match(key, /^[a-z0-9-]{1,32}$/, `${name} is not a flash key`);
  }
  assert.equal(NOTICE_QUERY_KEY, "notice");
  assert.equal(ERROR_QUERY_KEY, "error");
});
