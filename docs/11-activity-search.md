# 11 — Activity search, retention, and statistics (§22)

A plan for adopting the parts of [ActivityTrace](https://f-droid.org/en/packages/com.activitytrace/)
(GPL-3.0-only, `com.activitytrace`) that fit a parent–child product, and the
parts that do not.

ActivityTrace is a private, searchable memory of one person's own phone: no
Internet permission, no account, on-device SQLCipher, FTS5 search across
notifications, screen text, and indexed files. Phone Diary is a different shape of
product — two parties, a server, and a parent who is not the person being
recorded. Copying a feature across that boundary is a design decision, not a port.

> **Status:** planned, not decided. Nothing here is implemented. The two items that
> need a deliberate answer are §22.2 (screen text) and §22.9 (file indexing).

---

## 22.0 Feature-by-feature

| ActivityTrace | Phone Diary | Why |
|---|---|---|
| One searchable timeline | **Adopt** §22.3 | We already store the events; there is no way to search them. |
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
| **Screen content capture** | **Defer — needs a decision** §22.2 | See below. This is the line. |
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

## 22.2 Screen content — the decision

ActivityTrace can index what is on screen, because the person whose screen it is
turned it on. On a child's device the same capability means the diary records the
text of their messages, their browsing, their arguments, and their mistakes, and
sends it to a server their parent reads.

Our README says: *"transparent, permission-scoped monitoring only. No covert
capture, no hidden recording."* Screen text is not covert in the technical sense —
it needs an Accessibility service, which Android shows to the user — but in
practice a child does not audit their accessibility settings. So the honest
question is not "can we", it is "should a product for 8–12 year olds do this".

**If it ships, then all of the following are preconditions, not options:**

| Requirement | Implementation |
|---|---|
| Off by default, opt-in per family | `rules.collection.required` may include `screen_text`, but a device only captures when consent exists |
| Child's own consent, renewing | `permission_consents` row with `category='screen_text'`, expiring; the app shows a prompt, not a checkbox buried in setup |
| Visible while active | A persistent notification ("Phone Diary is recording screen text") — non-dismissible while capture is on |
| Never password fields | `isPassword` check before any read; unit-tested against a fixture |
| Never in blocked apps | Per-app block list checked before traversal |
| Bounded | Text capped per capture (e.g. 2 KB), one capture per screen change with a debounce, never continuous OCR or screenshots |
| Deletable | Per-event and per-day deletion in the portal; the retention job already expires them |
| Shown back to the child | A local screen in the app listing what was captured — the same view the parent sees |

**Recommendation:** do not ship screen text in the first release. Ship §22.3–§22.7
first; they are uncontroversial and immediately useful. Revisit screen text only
with a lawyer's read on COPPA §312.5 (what counts as consent for a 9-year-old) and
a design that shows the child what was captured.

The cheapest version of the same value — and the one I would build — is
**notification text, already implemented and consent-gated**: most of what a parent
wants ("who is messaging my kid, how late") is in notification content, and it is
already enforceable server-side.

---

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
- `job_unembedded_events_v1` / `job_set_event_embedding_v1` are **service_role
  only**. A client that could write a vector could forge ranking.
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

## 22.11 Phasing

| Phase | Work | Gate |
|---|---|---|
| **A** | Inventory visibility fix; label-based app picker (done, unverified for count) | ≥ 20 apps reported on the test device; portal checkboxes render |
| **B** | Search: generated tsvector, filters, fuzzy, semantic/hybrid via local embeddings, parser, highlighted results | **done** — 10k rows: 30.7 ms, GIN index scan; 22 search assertions incl. the semantic regression |
| **C** | Retention settings, per-app blocks, ingest-side enforcement and discard counts | Blocked app's content is absent from `device_events`, not just hidden |
| **D** | Statistics, export with manifest hash, demo mode, theme | Export verifies; demo writes nothing |
| **E** | Screen text — **only after** §22.2 is decided | Not scheduled |

Each phase ships as its own migration, its own tests, and its own commit; none of
them changes the request path of an existing feature.

---

## 22.12 Open questions

1. **Screen text: yes or no?** §22.2. Everything else here is reversible; this is not.
2. **Retention floor.** The docs promise 7 days; COPPA favours the shortest. Is 7
   the floor, or should the default be lower and the maximum 90?
3. **Blocked-app transparency.** Does the child see the block list? I would say yes —
   a blocked app is a rule about them, not a secret.
4. ~~**Export custody.**~~ **Decided: both.** A parent can export the family's
   diary and a child can export their own. The child's copy is the stronger privacy
   position and it is the same query with a different authorisation check.
5. ~~**Where embeddings run.**~~ **Decided: locally on the portal host** (§22.13).
