import assert from "node:assert/strict";
import test from "node:test";

import { describeQuery, parseQuery } from "../src/lib/search.js";

// W02-11, part one: a resolved app filter is recorded the way it is read back.
//
// `parseQuery` wrote the resolved label under the needle the parent typed
// (`resolved[needle]`) and `describeQuery` looked it up under the package name,
// so the lookup missed every time and every `in:` clause printed
// "in com.example.chat" — a string nobody typed and no parent recognises.
//
// The tests below pin both halves: the map is keyed by the typed text (case
// kept, one entry per filter), the label of the package that actually narrowed
// the query is kept beside it, and `in:`/`app:` answer the same question in the
// same order.

const installed = [
  { package: "com.signal.messenger", label: "Signal Messenger" },
  { package: "com.example.chat", label: "Chat" },
  { package: "com.signalapp", label: "Signal" },
];

test("an in: filter records its resolution under the word the parent typed", () => {
  const parsed = parseQuery("in:chat", installed);

  assert.equal(parsed.package, "com.example.chat");
  assert.equal(parsed.packageLabel, "Chat");
  // The key is the typed needle — and the typed case, because that is the text
  // the parent's own query holds and the page shows back.
  assert.deepEqual(parsed.resolved, { chat: "Chat" });
  assert.equal(describeQuery(parsed), "in Chat");
  assert.doesNotMatch(describeQuery(parsed), /com\.example\.chat/);
});

test("the typed spelling is the key, not a lowercased rewrite of it", () => {
  const parsed = parseQuery("in:Chat", installed);

  assert.deepEqual(parsed.resolved, { Chat: "Chat" });
  assert.equal(Object.hasOwn(parsed.resolved, "chat"), false);
});

test("a package name resolves to the app's label as well as to itself", () => {
  const parsed = parseQuery("in:com.example.chat", installed);

  assert.equal(parsed.package, "com.example.chat");
  assert.equal(parsed.resolved["com.example.chat"], "Chat");
  assert.equal(describeQuery(parsed), "in Chat");
});

test("a partial label still resolves, and says the label rather than the fragment", () => {
  const parsed = parseQuery("in:cha", installed);

  assert.equal(parsed.package, "com.example.chat");
  assert.deepEqual(parsed.resolved, { cha: "Chat" });
  assert.equal(describeQuery(parsed), "in Chat");
});

test("app: is the same question as in:, in the same order of answers", () => {
  // "Signal Messenger" sits first in the inventory and contains "signal"; an exact
  // label ("Signal") has to win anyway, or two spellings of one filter would pick
  // two different phones. This is a negative control: the old app: branch skipped
  // the exact-label step and would have chosen Signal Messenger here.
  const viaApp = parseQuery("app:signal", installed);
  const viaIn = parseQuery("in:signal", installed);

  assert.equal(viaApp.package, "com.signalapp");
  assert.equal(viaApp.package, viaIn.package);
  assert.deepEqual(viaApp.resolved, { signal: "Signal" });
});

test("two app filters each keep their own entry and the last one narrows the query", () => {
  const parsed = parseQuery("in:chat in:signal", installed);

  assert.deepEqual(parsed.resolved, { chat: "Chat", signal: "Signal" });
  assert.equal(parsed.package, "com.signalapp");
  assert.equal(parsed.packageLabel, "Signal");
  assert.equal(describeQuery(parsed), "in Signal");
});

test("an unknown app is reported as unknown and resolves nothing", () => {
  const parsed = parseQuery("in:nosuchapp", installed);

  assert.equal(parsed.package, null);
  assert.equal(parsed.packageLabel, null);
  assert.deepEqual(parsed.resolved, {});
  assert.deepEqual(parsed.unknown, ["in:nosuchapp"]);
  assert.equal(describeQuery(parsed), "");

  // A package literally named `constructor` must print as a name, not as the
  // function every object inherits.
  const built = { ...parsed, package: "constructor", packageLabel: null };
  assert.equal(describeQuery(built), "in constructor");
});

test("resolving an app does not rewrite the words that were searched for", () => {
  const parsed = parseQuery("in:chat homework", installed);

  assert.deepEqual(parsed.terms, ["homework"]);
  assert.equal(describeQuery(parsed), "“homework” · in Chat");
});
