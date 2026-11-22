# Capacity measurement

Reproduces the storage numbers in §19.4 and §13.20 against a real PostgreSQL instance. The measurement, not the arithmetic, is the source of the device ceiling.

## Run

```bash
docker run -d --rm --name pdmeasure -e POSTGRES_HOST_AUTH_METHOD=trust \
  -p 55432:5432 postgres:17

# wait for readiness
until docker exec pdmeasure psql -U postgres -tAc 'select 1' >/dev/null 2>&1; do sleep 1; done

docker cp schema.sql pdmeasure:/tmp/schema.sql
docker cp load.sql   pdmeasure:/tmp/load.sql
docker exec pdmeasure psql -U postgres -q -v ON_ERROR_STOP=1 -f /tmp/schema.sql
docker exec pdmeasure psql -U postgres -q -v ON_ERROR_STOP=1 -v devices=100 -f /tmp/load.sql
```

## Measure

```sql
select relname,
       pg_size_pretty(pg_total_relation_size(c.oid)) as total,
       pg_total_relation_size(c.oid) as bytes
from pg_class c join pg_namespace n on n.oid = c.relnamespace
where c.relkind = 'r' and n.nspname = 'public'
order by pg_total_relation_size(c.oid) desc;

select pg_size_pretty(pg_database_size(current_database())) as db_size,
       pg_database_size(current_database()) as db_bytes,
       round(pg_database_size(current_database()) / 100.0) as bytes_per_device;
```

## What the load represents

Per device, matching §19.4: 2,000 buffered events (72 h cap), 3,600 usage buckets (40 packages × 90 days), 400 daily summaries, 200 audit rows, 20 policy revisions with ~1.5 KB bodies.

## Re-run when

- a column is added to `device_events` or `usage_buckets` (hash columns are expensive: two 64-char texts per row);
- an index is added or removed on a high-row table;
- retention changes;
- the tracked-package count changes — this is the dominant input (see the sensitivity table in §13.20).

## Caveats

- Foreign keys are omitted: they cost no row storage but would slow the load.
- RLS policies are omitted; they are metadata, not storage.
- `pg_database_size` includes catalog overhead, so per-device cost falls slightly as the device count rises (3.01 MB at 100, 2.97 MB at 200).
