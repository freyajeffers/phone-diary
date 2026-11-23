-- Capacity measurement for §19.4.
--
-- Sums per-table totals instead of using pg_database_size: the database size includes
-- catalog overhead that does not grow with devices, so dividing it by the device count
-- understates the marginal cost and makes the ceiling look better than it is.
--
-- Run: psql -v devices=100 -f measure.sql

\pset border 2

select relname,
       pg_size_pretty(pg_total_relation_size(c.oid)) as total,
       pg_total_relation_size(c.oid) as bytes,
       round(100.0 * pg_total_relation_size(c.oid)
             / nullif(sum(pg_total_relation_size(c.oid)) over (), 0), 1) as pct
from pg_class c
join pg_namespace n on n.oid = c.relnamespace
where c.relkind = 'r' and n.nspname = 'public'
order by pg_total_relation_size(c.oid) desc;

with t as (
  select sum(pg_total_relation_size(c.oid))::numeric as total
  from pg_class c
  join pg_namespace n on n.oid = c.relnamespace
  where c.relkind = 'r' and n.nspname = 'public'
), dev as (select :devices::numeric as n)
select
  pg_size_pretty(t.total::bigint) as tables_total,
  round(t.total / dev.n) as bytes_per_device,
  round(500 * 1024 * 1024 / (t.total / dev.n)) as ceiling_devices_at_500_mb,
  round(500 * 1024 * 1024 * 0.7 / (t.total / dev.n)) as alarm_at_70_percent
from t, dev;
