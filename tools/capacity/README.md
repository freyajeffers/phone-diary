# Capacity measurement

Reproduces the storage numbers in §19.4 against a real PostgreSQL instance. The
measurement, not the arithmetic, is the source of the device ceiling.

## Run

```bash
tools/capacity/run.sh          # 100 devices, the published figure
tools/capacity/run.sh 200      # a second size, to show the growth is linear
```

The script dumps the schema from the running local stack, starts a throwaway
`pgvector/pgvector:pg17`, loads it, applies the per-device payload, and measures. It
regenerates `schema.sql` on every run on purpose: the previous published numbers were
measured against a schema that had since changed, and a committed copy hid that.

`docker` and the local Supabase stack must be running. The container is removed on
success and kept on failure, so a bad statement costs one `psql -f`, not a ten-minute
reload.

## Why the dump needs editing

The script applies four edits before the schema will load anywhere but Supabase. Each
one exists because it failed without it:

- **Extensions first, and in their own schemas.** `pg_dump --schema-only` omits
  `create extension`. This stack keeps `vector` and `pg_trgm` in `public` and `pgcrypto`
  in `extensions`, so the DDL is derived from `pg_extension` rather than assumed —
  creating `public.vector`'s type in `extensions` fails with
  `type public.vector does not exist`.
- **No `CREATE SCHEMA public`.** Already exists in the image; the dump emits it in
  capitals, so a case-sensitive filter misses it.
- **`check_function_bodies = false`.** Functions are emitted before the tables they read.
- **Foreign keys dropped as `ALTER TABLE`/`ADD CONSTRAINT` pairs.** `families.created_by`
  is `NOT NULL` and the load builds a synthetic family graph, so the first insert fails.
  Removing only the second line leaves a dangling `ALTER` that will not parse. They cost
  metadata, not row storage (see Caveats).

RLS policies are removed with a statement-aware filter: they name `auth.uid()`, which
does not exist outside Supabase, and they wrap across lines — deleting just the first
line leaves `FROM public.…` at column 0 and the load dies on a syntax error.

## Measure

`measure.sql` sums `pg_total_relation_size` over the public tables and divides by the
device count:

```
| tables_total | bytes_per_device | ceiling_devices_at_500_mb | alarm_at_70_percent |
```

Not `pg_database_size`: it includes catalog overhead that does not grow with devices, so
dividing it understates the marginal cost and flatters the ceiling.

## What the load represents

Per device, matching §19.4: 2,000 buffered events, 3,600 usage buckets (40 packages × 90
days), 200 audit rows, 20 policy revisions (~1.5 KB bodies), and — added in
`load-additions.sql` — 2,000 embeddings, 40 apps, 2 consents, 20 acknowledgements, 10
commands, 5 time requests, 4 capability reports and a push endpoint.

There is no `daily_summaries` load: the table has never existed in a migration, and
counting it was one of the three reasons the first published ceiling was six times too
high.

Embeddings are one per retained event because that is what `job_unembedded_events_v1`
selects: `event_search_text()` includes `package_name`, so almost every event qualifies
— 13 of 13 in a live sample.

## Re-run when

- a column is added to `device_events`, `usage_buckets` or `event_embeddings`;
- an index is added or removed on a high-row table (the HNSW index alone is ~5 KB per
  embedding row);
- retention changes;
- the tracked-package count changes.

## Caveats

- Foreign keys and RLS policies are omitted: metadata, not row storage.
- Growth is measured at 100 and 200 devices; the per-row costs above are what make it
  linear, and a very large device count would eventually change the index shape.
- `schema.sql` is generated and ignored by git. Regenerate it with the script.
