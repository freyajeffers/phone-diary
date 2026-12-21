# 11 — Activity search, retention, and statistics (§22)

A plan for adopting the parts of [ActivityTrace](https://f-droid.org/en/packages/com.activitytrace/)
(GPL-3.0-only, `com.activitytrace`) that fit a parent–child product, and the
parts that do not.

ActivityTrace is a private, searchable memory of one person's own phone: no
Internet permission, no account, on-device SQLCipher, FTS5 search across
notifications, screen text, and indexed files. Phone Diary is a different shape of
product — two parties, a server, and a parent who is not the person being
recorded. Copying a feature across that boundary is a design decision, not a port.

> **Status:** partly implemented. Search (§22.3), retention and blocks (§22.4), screen text, the consented structural `pd.screen_snapshot.v1` preview path (§22.2a), statistics, export, demo mode, and theme are implemented in the v0.31.1 codebase. This document was first written as a proposal and has been corrected where the repository already disagreed with it.

---

## 22.0 Feature-by-feature

| ActivityTrace | Phone Diary | Why |
|---|---|---|
| One searchable timeline | **Adopt** §22.3 | Implemented through the portal search surface and the audited search RPCs. |
| Natural-language queries (`yesterday`, `last week`) | **Adopt** §22.3 | Postgres can express this; it is a parser, not a model. |
| Filters `in:app`, `type:notification`, prefix match | **Adopt** §22.3 | Maps onto columns and `to_tsquery(...:*)`. |
| Ranked results with highlighting | **Adopt** §22.3 | `ts_rank_cd` + `ts_headline`. |
| Retention 7–90 days | **Adopt** §22.4 | We have `retention_expires_at` and a purge job already. |
| Block individual apps | **Adopt** §22.4 | A parent list, enforced at ingest and again by the purge job. |
| Statistics dashboard | **Adopt** §22.5 | Usage buckets already exist; this is a view. |
| Export JSON/CSV | **Adopt** §22.6 | Portability, and it is the parent's own data. |
| Theme (light/dark/OLED) | **Adopt** §22.7 | CSS and `prefers-color-scheme`. No new capture. |
| Demo mode | **Adapt** §22.8 | Portal demo family, read-only, rather than an on-device demo DB. |
| Encrypted backup/restore | **Adapt** §22.6 | Server is the system of record; what needs protecting is the export. |
| Screen content capture | **Already implemented** §22.2 | Shipped consent-gated with a password guard; the plan originally claimed otherwise. |
| **File indexing (documents, PDFs, images)** | **Reject** §22.9 | Reads a child's documents. Out of scope by our own boundary. |
| No network permission | **Reject as an option** | Our architecture is the network. The equivalent promise is "no third party", not "no server". |

---

## 22.1 What we keep from ActivityTrace's posture

Its strongest property is not a feature, it is a stance: *privacy isn't a promise,
it's an architecture*. Three things carry over unchanged:

1. **Never capture password fields.** `AccessibilityNodeInfo.isPassword` is checked
   before any text is read, and an app in the block list is skipped before any
   node is traversed. This applies to the guard service that already runs.
2. **Encryption at rest where data rests.** Our server is Postgres with RLS; the
   device keeps a wrapped key in the Keystore (`DeviceKeyVault`). Any new local
   cache must use it, not plain SQLite.
3. **Say what is collected, in the product.** The portal already shows collection
   requirements and consent gaps (§14.9). Any feature added here appears in that
   same list, or it does not ship.

---

## 22.2 Screen content — what actually ships

This section was written as a proposal and was wrong: screen text capture is
already implemented. Recording what exists is more useful than arguing about
whether it should, so here is the implementation as code, including the limits it
enforces rather than promises.

| Guarantee | Where it is enforced |
|---|---|
| Off unless the policy requires `screen_text` | `captureScreenText` returns unless `policy.requiredCategories()` contains it |
| The child's consent, not the parent's | `consentCategory = "screen_text"` on the event; the server strips text without a consent row |
| Password fields are never read | `gatherText` returns at any node where `node.isPassword` is true — before its text is copied, so it cannot leak downstream |
| A blocked app is never traversed | `ScreenText.isBlocked` is checked before the tree walk, from the family's block list |
| At most 2 KB per capture | `ScreenText.DEFAULT_LIMIT`, re-applied on read by the server |
| At most one capture per app per interval | `rules.capture.screen_text_seconds`, 10 s default, policy-settable (5–600) |
| Depth bounded | Traversal stops at depth 25 |
| Nothing sparse is stored | A capture that normalises to empty is dropped rather than stored as an empty row |
| Shown back verbatim | The portal renders the captured text in the timeline, untruncated by summarising |

The one deliberate divergence from a notification: the payload key is
`screen_text`, not `text`, because ingest strips a key named `text` when
notification-text consent is absent — which had silently deleted every capture.

**What remains open** is not whether to build it but whether to keep it: the
retention floor for screen text (it is the most sensitive category, and 7 days is
the product floor). The second question — whether the child should see, in their
own app, a log of what was captured — is now answered yes, and built:

| Question | Answer as implemented |
|---|---|
| What does the child see? | A receipt on the paired screen: today's counts in plain words ("4 notifications today"), and a list of the last 30 with a time and the app |
| Does it duplicate the diary on the device? | No. `CaptureLog` stores `{at, type, label}` only — never notification text, never captured screen words, never coordinates |
| How does it stay current? | The screen re-reads every five seconds; a receipt that refreshes only when tapped shows the state before the last thing recorded |
| How long is it kept? | 14 days or 300 entries, whichever comes first, on the child's own storage |
| Where is it written? | Inside `EventStore.append`, the single funnel every capture path already goes through, so a new collector cannot forget it |
| What if writing fails? | The capture still succeeds, and the failure is logged (`PD_RECEIPT`) rather than leaving a silently empty log |

A receipt is the honest shape for this: the diary already holds the content, and a
second copy of every message on the child's phone — the device a friend borrows — would
be the opposite of the feature it claims to be.

### 22.2a Structural screen snapshots (v0.31.1)

When `screen_text` is enabled by policy and child consent, the phone may attach a
`pd.screen_snapshot.v1` monochrome schematic derived from accessibility bounds. This is
not a pixel screenshot: password nodes are masked, IME/system windows contain no child
nodes, and WebView/custom-rendered content degrades to text-only or hatched placeholders.
The snapshot is peeled from the durable event at ingest into Class C
`public.screen_snapshots`, capped at 32,768 bytes, with a 72-hour default expiry and a
seven-day hard cap. Parent reads use `rpc_read_screen_snapshot_v1` and append a
`READ_SENSITIVE_DATA` audit row; the child uses the current-device RPCs and cannot read a
parent's snapshot. The portal route is zero-JS and renders the same JSONB snapshot as an
external-CSS SVG; `CaptureLog` remains metadata-only.

On the child's own phone the paired screen opens the same two views the portal gives the
parent: the schematic, and the verbatim raw JSON with `screen_text`. Both live only inside
the secure dialog (`SecureDialogWindow` + `secureDialogProperties`), expiry hides a
snapshot rather than showing it stale, and nothing from either view is written to
`CaptureLog` or `CaptureLogActivity`.

## 22.3 Search

Server-side, because the diary is server-side. Postgres full-text is not FTS5, but
it covers the same queries.

```sql
-- Generated, so it cannot drift from the payload
alter table public.device_events
  add column search_text text
  generated always as (
    coalesce(payload ->> 'title', '') || ' ' ||
    coalesce(payload ->> 'text', '') || ' ' ||
    coalesce(payload ->> 'label', '') || ' ' ||
    coalesce(payload ->> 'package_name', payload ->> 'package', '')
  ) stored;

alter table public.device_events
  add column search_vector tsvector
  generated always as (to_tsvector('english', search_text)) stored;

create index device_events_search_idx
  on public.device_events using gin (search_vector);
```

Query language, parsed in the portal (not in SQL — SQL should not contain a
parser):

| Input | Becomes |
|---|---|
| `tracking number` | `to_tsquery('english', 'tracking & number:*')` |
| `in:signal` | `payload->>'package_name' = 'org.thoughtcrime.securesms'` (resolved through `device_apps`, so `in:signal` works on a label) |
| `type:notification` | `event_type = 'NOTIFICATION_POSTED'` |
| `yesterday` | `observed_at >= date_trunc('day', now()) - interval '1 day'` and `< date_trunc('day', now())` |
| `last week` | 7-day window ending at the start of today |
| `whats` | prefix match finds WhatsApp (`:*`) |

```sql
create or replace function public.rpc_search_events_v1(
  p_device uuid, p_query text default null, p_package text default null,
  p_type text default null, p_from timestamptz default null,
  p_to timestamptz default null, p_limit int default 50, p_offset int default 0
) returns jsonb
```

Returns rows plus `total` (a separate `count(*)`, so the portal can say "50 of 312
matches" — ActivityTrace shipped a bug in exactly this spot in 0.11.0, where
statistics counted only the first page).

Ranking: `ts_rank_cd(search_vector, query) * 0.7 + recency * 0.3`, with recency as
a half-life over 7 days. Deterministic and explainable; no embeddings.

Portal: a search box on the diary page, results with `ts_headline` highlighting,
filters as chips. Empty state offers the three example queries from the docs.

---

## 22.4 Retention and per-app blocking

We already expire events (`retention_expires_at`, purge job). Two additions:

```sql
-- Per-device retention, per category; clamped to what the docs promise
create table public.retention_settings (
  device_id uuid primary key references public.devices (id) on delete cascade,
  default_days int not null default 7 check (default_days between 1 and 90),
  per_category jsonb not null default '{}'::jsonb
);

-- Apps never captured, enforced at ingest and re-checked by the purge job
create table public.app_capture_blocks (
  device_id uuid not null references public.devices (id) on delete cascade,
  package_name text not null,
  blocked_by uuid not null references public.users (id),
  created_at timestamptz not null default now(),
  primary key (device_id, package_name)
);
```

Enforcement order matters: **the block is applied at ingest**, before the row is
stored, so a blocked app's content never reaches the database (and therefore never
reaches a backup, an export, or a support request). The purge job is the second
line, not the first.

Ingest already strips notification text without consent; blocking extends that
logic to drop the event entirely with a counted reason (`blocked_app`), so a
parent can see "37 events discarded by your block list" rather than silence.

---

### Retention offloads; it does not delete

Expiry used to delete. It now moves the row to `archived_device_events`, and every
reader unions live and archived through `all_device_events` — search, the diary,
app digests, location. A parent who searches "tracking number" six months later gets
the same answer as on the day it arrived.

The consequences worth stating:

- **Blocking is forward-only.** `rpc_block_app_v1` deletes nothing; it stops future
  capture and reports how many events it retained. Deleting rows out of a
  hash-chained table would have broken chain verification, and "stop recording this"
  is not "forget what you saw".
- **Blocked apps are not offloaded either.** Their events stay in the live table
  until the block is lifted. Retention is the one place where keeping less is the
  safer default, so this is an explicit, visible exception: the job reports
  `retained_for_blocked_apps`.
- **Vectors move with the row.** `event_embeddings` cascades from `device_events`, so
  the embedding is copied into the archive row before the live row goes; semantic
  search keeps working over archived events.
- **A block is not a secret.** The child reads the same list through
  `rpc_capture_policy_v1`, which accepts the `child` role.

## 22.5 Statistics

No new capture. From data we have:

- **Per day:** foreground time (usage buckets), events by type (events).
- **Top apps:** opens per app over 7/30 days (`rpc_app_digest_v1`, already written).
- **Content mix:** notification vs app vs location events.
- **Capture health:** synced in the last 24 h, consent gaps, blocked-app discards.

Charts as inline SVG in the portal — no chart library, no CDN, no third-party
script on a page that shows a child's activity.

---

## 22.6 Export and encrypted backup

Export is a parent action: `GET /f/:family/devices/:device/export?format=json|csv`,
streamed, with a manifest containing row counts and a SHA-256 of the payload so a
parent can verify what they got. Rate-limited and audit-logged (`audit_log`
already exists).

The device is not the system of record, so an on-device backup is not the priority
ActivityTrace's is. What *is* worth encrypting is the export when it sits in cloud
storage: wrap it with AES-256-GCM under a key derived from a passphrase the parent
supplies at download time (`scrypt`), so a link that leaks is not a diary that
leaks.

---

## 22.7 Theme

`prefers-color-scheme` plus an explicit toggle stored in a cookie. An OLED-black
variant is a stylesheet, not a feature.

---

## 22.8 Demo mode

`/demo` renders the portal against a fictional family seeded in memory, read-only,
with a banner. It exists so a parent can see what the diary looks like *before*
installing anything on a child's phone — which is the honest moment to decide
whether they want this product at all.

---

## 22.9 File indexing — rejected

ActivityTrace indexes documents, PDFs, and images through the Storage Access
Framework. On a child's device that means reading their schoolwork, their photos,
and whatever else they saved — content, not metadata, and content the parent did
not previously have access to.

It also requires `READ_MEDIA_DOCUMENTS` and broad SAF grants, which is a large
permission surface for a feature that serves curiosity rather than safety.

**Rejected.** If a parent needs a file, the phone has a file manager. This is
recorded here so it is not re-proposed as an oversight.

---

## 22.10 Prerequisite: the inventory bug

Observed while building the app list: the device reported **2 apps** (Files,
Settings) on a Waydroid image with a launcher, a keyboard, and dozens of system
packages. Cause: since API 30, `getInstalledPackages` is filtered by package
visibility, and the manifest declares only `HOME` and `InputMethod` intents in
`<queries>`.

Three options:

| Option | Effect | Cost |
|---|---|---|
| `QUERY_ALL_PACKAGES` | Sees everything | Google Play forbids it for most apps — we are F-Droid only, so permitted, but it is a broad grant |
| `<queries>` with a launcher/`ACTION_MAIN` intent | Sees launchable apps, not internals | Correct for our use — limits are written against launchable apps anyway |
| Keep current | Two apps | Feature is useless |

**Recommendation:** `<queries>` with `ACTION_MAIN` + `CATEGORY_LAUNCHER`, and report
only apps the device can actually launch. A limit on an app with no icon is not a
thing a parent can understand, and a full package list is a bigger disclosure than
the feature needs.

### Resolution and the count (measured)

The `<queries>` block was added and the report went from 2 apps to 13. **13 is the whole
list on this image, not a remaining shortfall:** `cmd package query-activities --brief -a
MAIN -c LAUNCHER` returns 13 activities, `pm list packages -3` returns 4 user apps, and
the instrumentation run prints `reported=13 launchable=12` — the twelfth being the one
launcher package that is this app itself.

Two corrections worth keeping, because both cost time:

- An earlier reading of "39 launchable apps" counted the *rows* in
  `query-activities --brief` output (each activity prints four lines: index, flags,
  package, priority). The header line states the truth: `13 activities found`.
- The Phase A gate ("≥ 20 apps reported") therefore cannot be met on Waydroid, which has
  four user-installed apps. It needs a real handset; the Samsung endpoint was offline for
  this run, so the gate stays open with this measurement behind it rather than being
  declared passed.

`AppInventory.collect` now unions `queryIntentActivities(MAIN/LAUNCHER)` with
`getInstalledPackages`, because the two are filtered differently and a package can appear
in one and not the other. On this image they resolve the same set, so the union is a
correctness guard rather than a measured fix — and
`AppInventoryVisibilityTest` asserts the invariant (every package the app can resolve as
launchable must be reported) rather than a number that belongs to a handset.

---

## 22.13 Where embeddings run — decided

Vector search was requested, and the obvious implementation is wrong for this
product: every hosted embedding API is a third party receiving a child's
notification text. That is a disclosure the parent did not agree to and the child
cannot see.

**Decision: embeddings run on our own host, or not at all.**

| Option | Verdict |
|---|---|
| Cloud embedding API (OpenAI, Gemini, Voyage…) | **Rejected.** Sends diary text to a third party. |
| Portal-hosted model (Ollama, `nomic-embed-text`, 768-dim) | **Chosen.** Text stays on the server that already holds it. |
| On-device model (TFLite/ONNX in the APK) | **Viable later.** Strongest privacy — text never leaves the phone — but a 20 MB model, a native dependency, and re-embedding on every model change. Revisit if the server becomes untrusted. |

Implementation as built:

- `event_embeddings` is a separate table keyed by `device_events.id`, because the
  diary is append-only (`APPEND_ONLY` trigger) and an embedding is derived data a
  new model should be able to replace. Writing vectors into `device_events` would
  have meant weakening that trigger.
- `job_unembedded_events_v1` / `job_set_event_embedding_v1` are **pd_embed_worker
  only**. A client that could write a vector could forge ranking. The role cannot
  bypass row level security, owns nothing and holds no table privilege, so the
  functions are its only surface (see `docs/06-security-and-integrity.md` §17.7a).
- `tools/embed-events.mjs` runs the pass: read unembedded text, embed locally,
  store. Safe to run on a timer; it is idempotent.
- The portal embeds the *query* at search time and calls
  `rpc_search_events_v2(..., p_mode => 'semantic' | 'hybrid', p_embedding => …)`.
- If the model is down, the portal falls back to keyword search and **says so** —
  a dead embedder must not look like "nothing matched".

Semantic and hybrid are deliberately different: `semantic` ignores whether the
query's words appear (that is the entire point), while `hybrid` requires a word
match and uses similarity to rank. Conflating them was a real bug here — semantic
search returned nothing whenever the words were absent — now pinned by a test.

**Verified**: three seeded events embedded with the local model; keyword
`assignment` returned nothing, and `mode:semantic` for "school assignment"
returned the "homework is due tomorrow" message first (cosine 0.577 vs 0.460).

## 22.14 Retrieval evaluation and the storage cost of the embeddings — measured

Two numbers decide whether semantic search is worth its price: does it find the right
entry, and what does it cost to keep. Both are measured here rather than estimated,
because both have already been wrong once in this repository's history.

### Retrieval: `tools/eval/search-bench.mjs`

24 fixture events (a synthetic week of a child's diary) and 17 queries, each naming
exactly one target. Eight queries are paraphrases with no word in common with the answer
— "a picture of our pet" for "took a photo of the dog" — because a query whose words
already appear measures nothing a `LIKE` could not. Nine are hybrid (a real word plus a
vector) and two of those have two plausible candidates, so the blend has to choose.

| Metric | Measured | Plan's SLA |
|---|---:|---:|
| MRR@5 | **0.912** | ≥ 0.85 |
| Hit@1 | **0.882** | ≥ 0.75 |
| lexical Hit@1 (same words, no vector) | 0.471 | — comparison only |
| hybrid p95, 2,024 embedded rows (2,000 filler + the fixtures) | **8.9–10.2 ms** (5 runs × 9 queries each time) | < 250 ms |
| `total` covers the rows returned | yes | envelope invariant |

The lexical baseline is the honest half of the report: the vectors nearly double Hit@1,
so the feature is not a synonym table with extra steps. The two misses are real and left
in place — "schoolwork my teacher set me" ranks the classroom entry seventh, and the bare
query `maths` prefers the fractions entry to the revision sheet. A benchmark with no misses
is a benchmark that was tuned to its own answers.

Vectors are recorded in `tools/eval/search-corpus.json` from `nomic-embed-text`, so the
gate runs without Ollama, twice the same. `--record` re-embeds after a deliberate model
change; `--live` embeds at run time and prints the cosine drift against the recorded
vectors (measured: 1.000000, worst case, so the fixture is not stale). The fixtures are
written inside one transaction that rolls back — the benchmark leaves no family behind.
The latency figure moves a little with machine load (8.9–10.2 ms across repeated runs on
the development host), which is why the gate compares it to a 250 ms ceiling rather than
to the previous run's number.

One assertion here found a bug rather than confirming a number: in `semantic` mode the
result list returned every embedded row while `total` counted only the rows whose words
matched, so a page could show ten matches and claim one, and the pager could not reach
them. `rpc_search_events_v2` now uses the same predicate in both places
(`20261209141000_search_total_matches_rows.sql`, pinned by pgTAP `65`), and the benchmark
fails when `total` is smaller than the row count.

Offline behaviour is asserted, not assumed: with the model's port pointed at a closed
socket, `portal/src/lib/embed.js` returns null inside its 2.5 s search budget and the
query runs as words. The alternative — a page that waits — is what the backoff exists to
prevent.

### Storage: autovacuum, fillfactor, and the index verdict

`event_embeddings` is the largest table in the database, and its defaults were written for
a table that grows quietly rather than one that retention empties twice an hour:

| Setting | Value | Why exactly that |
|---|---|---|
| `autovacuum_vacuum_scale_factor` | 0.05 | 20% dead on the largest table is bloat held inside the budget the sweep protects |
| `autovacuum_vacuum_threshold` | 250 | the floor and 5% cross at 5,000 rows: below it the floor dominates, above it the fraction does |
| `autovacuum_analyze_scale_factor` | 0.02 | the planner's row estimate is what decides whether the HNSW index is used at all |
| `fillfactor` (live table only) | 90 | re-embedding is a 1.5 KB in-place update; the archive's updates are a bulk null-out before deletion, so it gets none |

Deleted entries stay in an HNSW graph until vacuum removes them, and past roughly a fifth
dead the graph costs more to traverse than it saves. That is an operator decision, not a
scheduled one: `REINDEX INDEX CONCURRENTLY` cannot run inside a transaction, so it cannot
be called from a function. `embedding_storage_health_v1()` reports rows, bytes, dead ratio,
the configured parameters and a `reindex_recommended` verdict (≥ 20% dead, ≥ 1,000 dead
rows, and no autovacuum in the last hour); `tools/ops/reindex-embeddings.sh` prints it and,
with `--apply`, vacuums and rebuilds both HNSW indexes concurrently.

The budget the table is held to is §19.4's 245 MiB share, overridable with
`app.embedding_budget_bytes`; `embedding_storage_health_v1()` answers `over_budget` from
the measured sizes of the live and archived tables together.

## 22.11 Phasing

| Phase | Work | Gate |
|---|---|---|
| **A** | Inventory visibility fix; label-based app picker | **code done, count environment-limited** — all 13 launchable packages on Waydroid are reported (`reported=13 launchable=12` by instrumentation); ≥ 20 needs a real handset, offline for this run |
| **B** | Search: generated tsvector, filters, fuzzy, semantic/hybrid via local embeddings, parser, highlighted results | **done** — 10k rows: 30.7 ms, GIN index scan; 22 search assertions incl. the semantic regression |
| **C** | Retention settings, per-app blocks, ingest-side enforcement and discard counts | **done** (earlier work) — blocked events are counted as `blocked`, not rejected, and offload keeps history instead of deleting it |
| **D** | Statistics, export with manifest hash, demo mode, theme | **done** — export hash verified against the served bytes (JSON and CSV), demo renders with no session and no writing form, theme cookie incl. OLED |
| **E** | Screen text | **done** (earlier work) — see §22.2 for the guarantees and the two open questions |

Each phase ships as its own migration, its own tests, and its own commit; none of
them changes the request path of an existing feature.

---

## 22.12 Open questions

1. ~~**Screen text.**~~ **Decided and built: the child has a capture log.** The paired
   screen's *"See the list"* reads `CaptureLog` and names each record in the app's own
   words ("Messages", not `com.example.chat`), because a receipt written in package
   names is a receipt written for a developer. Screen text follows the same retention as
   every other category — it has no separate floor.
2. ~~**Retention floor.**~~ **Decided: default 7 days, allowed 1–90.** The default stays
   at a week so the diary is useful on the day it is opened; the minimum is a single day,
   because COPPA favours the shortest retention the purpose allows and a parent choosing
   it should not be overruled; 90 is the ceiling the free tier can carry. Enforced in two
   places, so a bad value cannot persist: `retention_settings.default_days` defaults to 7
   and carries a `CHECK (default_days BETWEEN 1 AND 90)`, and `CapturePolicy.retentionFrom`
   clamps to the same window whatever it is handed — including
   the Int the sync worker writes and the String an older build wrote.
3. ~~**Blocked-app transparency.**~~ **Decided: yes, and built.** The child sees the
   budgets, not only the block list. "Your limits" on the paired phone lists every app
   with a daily budget as *"Instagram — 20 of 30 min left today"*, read from the policy
   the guard enforces and the usage ledger it measures against, refreshed every thirty
   seconds. Three cases are deliberate: a spent budget says *"No time left today"*
   rather than a negative number; a rule for an uninstalled app says *"This limit no
   longer applies — the app was removed"* instead of showing a quota for something that
   is not there; and a phone with no policy shows no section at all, because an empty
   list would read as permission. A rule that first appears as a wall is a trap, and
   the same reasoning that makes recording visible applies to limits.
4. ~~**Export custody.**~~ **Decided: both, and both are built.** The parent's copy
   is `/f/:family/devices/:device/export`. The child's copy is
   `rpc_export_device_events_v1` plus "Save my copy of this diary" in the app: the same
   columns, the same manifest line, and the same SHA-256, written wherever the child
   chooses through the system file picker. Scoped by `current_device_id()`, so a parent
   token gets PT403 rather than anyone else's rows — there is no argument that widens
   it. Verified on the test phone: two rows, hash recomputed from the bytes, and a
   refused export leaves no file at all.
5. ~~**Where embeddings run.**~~ **Decided: locally on the portal host** (§22.13).
