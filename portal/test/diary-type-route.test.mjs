import assert from "node:assert/strict";
import test from "node:test";

process.env.PORTAL_SUPABASE_URL = process.env.PORTAL_SUPABASE_URL || "http://127.0.0.1:54321";
process.env.PORTAL_SUPABASE_ANON_KEY = process.env.PORTAL_SUPABASE_ANON_KEY || "test-anon-key";

const { Hono } = await import("hono");
const { getDeviceDiary } = await import("../src/routes/device-data.js");

const FAMILY = "family-1";
const DEVICE = "device-1";
const DIARY = `/f/${FAMILY}/devices/${DEVICE}/diary`;

// KB-FILTER-01: the `?type=` route parameter. The route resolves the word
// through the same alias map the search box's `type:` clause uses, and the
// resolved filter is applied DB-side (the RPC's p_types/p_has_snapshot) rather
// than by filtering rows in JavaScript — so these tests assert on the RPC
// arguments the route actually sends, and on the timeline the response draws,
// not on a reimplementation of the filter in the test.

// A seed of events of every kind the filters can name. The fake RPC applies the
// route's p_types/p_has_snapshot arguments to this seed, the way the SQL does:
// p_types is IN-list equality, p_has_snapshot narrows on the live snapshot flag.
const SEED = [
  { event_type: "CALL_LOG", label: "Parent", observed_at: "2026-12-06T18:00:00Z", has_snapshot: false, text: "Call recorded" },
  { event_type: "SMS_TEXT", label: "Parent", observed_at: "2026-12-06T17:30:00Z", has_snapshot: false, text: "Dinner at seven" },
  { event_type: "SMS_METADATA", label: "Parent", observed_at: "2026-12-06T17:00:00Z", has_snapshot: false, text: "SMS metadata (no text captured)" },
  { event_type: "SCREEN_TEXT", label: "Chat", observed_at: "2026-12-06T16:30:00Z", has_snapshot: true, event_id: "e-snap-1", text: "Chat is open" },
  { event_type: "SCREEN_TEXT", label: "Study", observed_at: "2026-12-06T16:00:00Z", has_snapshot: false, event_id: "e-snap-0", text: "Homework page" },
  { event_type: "SCREEN_OFF", label: "Phone", observed_at: "2026-12-06T15:30:00Z", has_snapshot: false, text: "" },
  { event_type: "SCREEN_ON", label: "Phone", observed_at: "2026-12-06T15:29:00Z", has_snapshot: false, text: "" },
  { event_type: "UNLOCK", label: "Phone", observed_at: "2026-12-06T15:28:00Z", has_snapshot: false, text: "" },
  { event_type: "LOCK", label: "Phone", observed_at: "2026-12-06T15:00:00Z", has_snapshot: false, text: "" },
  { event_type: "APP_FOREGROUND_STARTED", label: "Chrome", observed_at: "2026-12-06T14:30:00Z", has_snapshot: false, text: "" },
  { event_type: "NOTIFICATION_POSTED", label: "Chat", observed_at: "2026-12-06T14:00:00Z", has_snapshot: false, text: "New message" },
  { event_type: "LOCATION_SAMPLE", label: "Phone", observed_at: "2026-12-06T13:30:00Z", has_snapshot: false, text: "" },
  { event_type: "FILE_INVENTORY", label: "Phone", observed_at: "2026-12-06T13:00:00Z", has_snapshot: false, text: "" },
  { event_type: "BOOT", label: "Phone", observed_at: "2026-12-06T12:00:00Z", has_snapshot: false, text: "" },
];

/**
 * The diary as the route's fake database: one client whose RPCs filter SEED the
 * way the migrated SQL does, recording every call so the assertions can read
 * exactly what the route asked the database for.
 */
function fakeClient() {
  const rpcCalls = [];
  const client = {
    rpcCalls,
    from() {
      const chain = {
        select: () => chain,
        eq: () => chain,
        maybeSingle: async () => ({
          data: {
            id: DEVICE,
            family_id: FAMILY,
            nickname: "Sam's phone",
            timezone: "America/Los_Angeles",
          },
          error: null,
        }),
      };
      return chain;
    },
    async rpc(name, args) {
      rpcCalls.push({ name, args });
      if (name === "rpc_read_diary_v1") {
        return { data: [], error: null };
      }
      if (name === "rpc_activity_v1") {
        const types = args.p_types ?? null;
        const wantsSnapshot = args.p_has_snapshot === true;
        const rows = SEED.filter(
          (row) =>
            (!types || types.includes(row.event_type)) &&
            (!wantsSnapshot || (row.event_type === "SCREEN_TEXT" && row.has_snapshot)),
        );
        return { data: rows, error: null };
      }
      if (name === "rpc_search_events_v2") {
        const types = args.p_types ?? null;
        const wantsSnapshot = args.p_has_snapshot === true;
        // The query's own words (p_query) and its own type: clause (p_type) are
        // the search box's business; this stub honours them only well enough to
        // keep the composition tests honest about which param did the narrowing.
        const needle = String(args.p_query ?? "").toLowerCase();
        const scalarType = args.p_type ?? null;
        const rows = SEED.filter(
          (row) =>
            (!types || types.includes(row.event_type)) &&
            (!wantsSnapshot || (row.event_type === "SCREEN_TEXT" && row.has_snapshot)) &&
            (!scalarType || row.event_type === scalarType) &&
            (!needle ||
              row.text.toLowerCase().includes(needle) ||
              String(row.label).toLowerCase().includes(needle)),
        ).map((row) => ({
          id: `id-${row.event_type}-${row.observed_at}`,
          event_type: row.event_type,
          label: row.label,
          text: row.text,
          observed_at: row.observed_at,
          score: 1,
        }));
        return { data: { results: rows, total: rows.length, mode: "all" }, error: null };
      }
      if (name === "rpc_device_apps_v1") return { data: [], error: null };
      if (name === "rpc_device_stats_v1") {
        return { data: null, error: { message: "stats unavailable" } };
      }
      return { data: null, error: null };
    },
  };
  return client;
}

function appFor(client) {
  const app = new Hono();
  app.use("*", async (c, next) => {
    c.set("client", client);
    c.set("family", { id: FAMILY, name: "Our family" });
    c.set("session", { email: "parent@example.test", access_token: "session-token" });
    await next();
  });
  app.get("/f/:familyId/devices/:deviceId/diary", getDeviceDiary);
  return app;
}

/** GET the diary with the given query string, against a fresh fake database. */
async function getDiary(query = "") {
  const client = fakeClient();
  const response = await appFor(client).request(`${DIARY}${query}`);
  const body = await response.text();
  return { response, body, client };
}

/** The event types the timeline section of the page actually drew. */
function timelineTypes(html) {
  const labels = {
    call: "CALL_LOG",
    "screen text": "SCREEN_TEXT",
    "SMS text": "SMS_TEXT",
    "SMS metadata": "SMS_METADATA",
    "screen off": "SCREEN_OFF",
    "screen on": "SCREEN_ON",
    unlocked: "UNLOCK",
    locked: "LOCK",
    opened: "APP_FOREGROUND_STARTED",
    notification: "NOTIFICATION_POSTED",
    calllog: "LOCATION_SAMPLE",
  };
  const timeline = html.match(/<ul class="timeline">[\s\S]*?<\/ul>/);
  if (!timeline) return [];
  return [...timeline[0].matchAll(/<span class="meta">([^<]+)<\/span>/g)]
    .map((m) => labels[m[1].trim()] ?? m[1].trim())
    .filter((t) => t !== "·");
}

test("?type=CALL_LOG and ?type=calls return only CALL_LOG rows in the timeline and search", async () => {
  for (const token of ["CALL_LOG", "calls"]) {
    const { response, body, client } = await getDiary(`?type=${token}`);
    assert.equal(response.status, 200, `${token} renders the diary`);

    // The route asked the database for CALL_LOG only, on every read it makes.
    for (const call of client.rpcCalls) {
      if (call.name === "rpc_activity_v1" || call.name === "rpc_search_events_v2") {
        assert.deepEqual(call.args.p_types, ["CALL_LOG"], `${token}: ${call.name} narrows to CALL_LOG`);
      }
    }
    const activity = client.rpcCalls.find((call) => call.name === "rpc_activity_v1");
    assert.equal(activity.args.p_has_snapshot, null);

    // The drawn timeline holds exactly the CALL_LOG row from the seed, and no other.
    // The timeline speaks in the diary's words ("call", not the collector's constant).
    const types = timelineTypes(body);
    assert.deepEqual(types, ["CALL_LOG"], `${token}: timeline shows only calls`);
    assert.match(body, /<strong>Parent<\/strong> <span class="meta">call<\/span>/);
    assert.doesNotMatch(body, /Dinner at seven/);

    // The Calls chip is the active one, whatever spelling the URL used.
    assert.match(body, /class="type-chip active" aria-current="true"[^>]*>Calls<\/a>/);

    // And the search narrows the same way on the same request.
    const searched = await getDiary(`?q=call&type=${token}`);
    const search = searched.client.rpcCalls.find((call) => call.name === "rpc_search_events_v2");
    assert.ok(search, `${token}: a search runs`);
    assert.deepEqual(search.args.p_types, ["CALL_LOG"], `${token}: search narrows to CALL_LOG`);
    const resultTypes = [...searched.body.matchAll(/Call recorded/g)].length;
    assert.ok(resultTypes > 0, `${token}: search results contain the call row`);
    assert.doesNotMatch(searched.body, /SMS metadata \(no text captured\)/);
  }
});

test("?type=snapshot returns only snapshot-bearing SCREEN_TEXT events", async () => {
  const { response, body, client } = await getDiary("?type=snapshot");
  assert.equal(response.status, 200);

  const activity = client.rpcCalls.find((call) => call.name === "rpc_activity_v1");
  assert.deepEqual(activity.args.p_types, ["SCREEN_TEXT"]);
  assert.equal(activity.args.p_has_snapshot, true, "the snapshot word narrows on the live flag");

  // The seed's two SCREEN_TEXT rows differ only in the flag: one is drawn, the other is not.
  const types = timelineTypes(body);
  assert.deepEqual(types, ["SCREEN_TEXT"]);
  assert.match(body, /Chat is open/);
  assert.doesNotMatch(body, /Homework page/);

  // A search on the same request narrows the same way.
  const searched = await getDiary("?q=chat&type=snapshot");
  const search = searched.client.rpcCalls.find((call) => call.name === "rpc_search_events_v2");
  assert.deepEqual(search.args.p_types, ["SCREEN_TEXT"]);
  assert.equal(search.args.p_has_snapshot, true);

  // The Snapshots chip is active — a different filter from Screen Text.
  assert.match(body, /aria-current="true"[^>]*>Snapshots<\/a>/);
  assert.doesNotMatch(body, /aria-current="true"[^>]*>Screen Text<\/a>/);
});

test("?type=lock matches the four lock/screen event types", async () => {
  const { response, body, client } = await getDiary("?type=lock");
  assert.equal(response.status, 200);

  const expected = ["SCREEN_OFF", "SCREEN_ON", "UNLOCK", "LOCK"];
  const activity = client.rpcCalls.find((call) => call.name === "rpc_activity_v1");
  assert.deepEqual([...activity.args.p_types].sort(), [...expected].sort());
  assert.equal(activity.args.p_has_snapshot, null);

  const types = timelineTypes(body);
  assert.deepEqual(types.sort(), expected.sort(), "the timeline holds only the four states");
  assert.doesNotMatch(body, /Call recorded/);
  assert.doesNotMatch(body, /Dinner at seven/);
  assert.doesNotMatch(body, /Chat is open/);
});

test("an absent, empty or unknown type leaves the response unfiltered", async () => {
  for (const query of ["", "?type=", "?type=unicorn", "?type=" + encodeURIComponent("<script>")]) {
    const { response, body, client } = await getDiary(query);
    assert.equal(response.status, 200, `${query || "no query"} renders the diary`);

    // The reads the route makes carry no type narrowing at all.
    for (const call of client.rpcCalls) {
      if (call.name === "rpc_activity_v1" || call.name === "rpc_search_events_v2") {
        assert.equal(call.args.p_types, null, `${query}: ${call.name} is unfiltered`);
        assert.equal(call.args.p_has_snapshot, null, `${query}: ${call.name} has no snapshot flag`);
      }
    }

    // The timeline is the whole seed, and no chip claims to be active.
    assert.equal(timelineTypes(body).length, SEED.length, `${query}: every seed row is drawn`);
    const typeChips = body.match(/<ul class="type-chips"[^>]*>[\s\S]*?<\/ul>/)?.[0] ?? "";
    assert.ok(typeChips, `${query}: the type-chips list renders`);
    assert.doesNotMatch(typeChips, /aria-current="true"/);
    assert.doesNotMatch(body, /Clear filter/);
  }
});

test("the type param composes with q: both narrow, and neither replaces the other", async () => {
  const { response, body, client } = await getDiary("?q=call&type=lock");
  assert.equal(response.status, 200);

  const search = client.rpcCalls.find((call) => call.name === "rpc_search_events_v2");
  assert.ok(search, "the words run a search");
  // The words are the query's own filter, the type is the page's: both travel.
  assert.equal(search.args.p_query, "call");
  assert.deepEqual(search.args.p_types, ["SCREEN_OFF", "SCREEN_ON", "UNLOCK", "LOCK"]);
  assert.equal(search.args.p_type, null, "the type word is not rewritten into the query's own clause");

  // The lock filter and the word "call" share no seed row, so nothing matched —
  // and the page still renders, with the filter visible in its recovery links.
  assert.match(body, /No matches/);
  assert.match(body, /href="[^"]*\/diary\?q=call">Clear filter</);

  // The chip row keeps the words when changing the filter.
  assert.match(body, /href="[^"]*\/diary\?q=call&amp;type=calls">Calls</);

  // And a search whose results do exist composes too: "call" plus CALL_LOG.
  const narrowed = await getDiary("?q=call&type=calls");
  const narrowSearch = narrowed.client.rpcCalls.find((call) => call.name === "rpc_search_events_v2");
  assert.equal(narrowSearch.args.p_query, "call");
  assert.deepEqual(narrowSearch.args.p_types, ["CALL_LOG"]);
  assert.match(narrowed.body, /Call recorded/);
  assert.doesNotMatch(narrowed.body, /SMS metadata/);
});

test("the search box's own type: word still works beside the route's ?type=", async () => {
  // `type:CALL_LOG` in the words is the query's clause (scalar p_type);
  // `?type=sms` is the page's filter (p_types). A parent can use both.
  const { client } = await getDiary("?q=type%3ACALL_LOG&type=sms");
  const search = client.rpcCalls.find((call) => call.name === "rpc_search_events_v2");
  assert.ok(search);
  assert.equal(search.args.p_type, "CALL_LOG", "the typed clause stays scalar");
  assert.deepEqual(search.args.p_types, ["SMS_MESSAGE", "SMS_METADATA", "SMS_TEXT", "MMS_MESSAGE", "MMS_METADATA"], "the route filter narrows beside it");
  // The seed holds no row that is both, so the page says so honestly.
});

test("the filter carries through the pager when a search outgrows one page", async () => {
  // Clear filter drops the type and keeps the words — the whole point of the link.
  const { body } = await getDiary("?q=call&type=calls&page=1");
  assert.match(body, /href="[^"]*\/diary\?q=call">Clear filter</);
  // The pager is drawn from the same filter the route resolved, so page links
  // keep both the words and the type.
  const paged = await getDiary("?q=call&type=calls&page=2");
  assert.match(paged.body, /rel="prev" href="[^"]*\/diary\?q=call&amp;type=calls"/);
});

test("a hostile type token renders the unfiltered diary, not an error and not itself", async () => {
  const { response, body } = await getDiary(`?type=${encodeURIComponent("<script>alert(1)</script>")}`);
  assert.equal(response.status, 200);
  assert.doesNotMatch(body, /<script>alert/);
  assert.doesNotMatch(body, /&lt;script&gt;alert/);
  // The row is still there, offering every word, with no chip active.
  const typeChips = body.match(/<ul class="type-chips" aria-label="Filter by event type">[\s\S]*?<\/ul>/)?.[0] ?? "";
  assert.ok(typeChips, "the type-chips row renders");
  assert.doesNotMatch(typeChips, /aria-current="true"/);
});
