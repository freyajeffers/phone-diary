-- Capacity measurement schema: subset of §13.2 with the same column types and indexes.
-- Foreign keys omitted deliberately: they add no row storage and would slow the load.
create extension if not exists pgcrypto;

create table families (
  id uuid primary key,
  name text not null,
  timezone text not null default 'America/Los_Angeles'
);

create table devices (
  id uuid primary key,
  family_id uuid not null,
  user_id uuid,
  nickname text not null,
  platform text not null default 'android',
  app_version text,
  os_version text,
  model text,
  public_key_pem text not null,
  key_fingerprint text not null,
  enrollment_state text not null default 'active',
  last_seen_at timestamptz,
  last_policy_revision integer,
  last_sync_seq bigint not null default 0,
  policy_state text not null default 'active',
  revoked_at timestamptz,
  revoked_by uuid,
  created_at timestamptz not null default now()
);
create unique index devices_user_id_key on devices (user_id) where user_id is not null;
create unique index devices_fp_key on devices (family_id, key_fingerprint);

create table device_events (
  id uuid primary key,
  family_id uuid not null,
  device_id uuid not null,
  event_id uuid not null,
  event_type text not null,
  schema_version integer not null,
  observed_at timestamptz not null,
  recorded_at timestamptz not null,
  received_at timestamptz not null default now(),
  timezone text,
  status text not null,
  source text not null,
  consent_category text,
  consent_version integer,
  policy_revision integer,
  payload jsonb not null,
  prev_hash text not null,
  entry_hash text not null,
  retention_expires_at timestamptz not null,
  unique (device_id, event_id)
);
create index device_events_family_time on device_events (family_id, observed_at desc);
create index device_events_retention on device_events (retention_expires_at);

create table usage_buckets (
  id uuid primary key,
  family_id uuid not null,
  device_id uuid not null,
  local_date date not null,
  timezone text not null,
  package_name text not null,
  category text,
  foreground_seconds integer not null,
  source text not null,
  completeness text not null,
  last_sync_at timestamptz,
  unique (device_id, local_date, package_name, source)
);
create index usage_buckets_date on usage_buckets (device_id, local_date);

create table daily_summaries (
  id uuid primary key,
  family_id uuid not null,
  device_id uuid not null,
  local_date date not null,
  timezone text not null,
  total_foreground_seconds integer not null,
  top_apps jsonb not null,
  completeness text not null,
  aggregation_version integer not null,
  computed_at timestamptz not null default now(),
  unique (device_id, local_date, aggregation_version)
);

create table audit_log (
  id uuid primary key,
  family_id uuid,
  actor_type text not null,
  actor_id uuid,
  action text not null,
  target_type text,
  target_id uuid,
  request_id text,
  ip_hash bytea,
  detail jsonb not null default '{}'::jsonb,
  prev_hash text not null,
  entry_hash text not null,
  created_at timestamptz not null default now()
);
create index audit_family_time on audit_log (family_id, created_at desc);

create table policy_revisions (
  id uuid primary key,
  policy_id uuid not null,
  family_id uuid not null,
  device_id uuid not null,
  revision integer not null,
  body jsonb not null,
  envelope jsonb not null,
  body_sha256 text not null,
  signature text not null,
  signing_key_id text not null,
  effective_from timestamptz not null,
  expires_at timestamptz,
  published_by uuid not null,
  published_at timestamptz not null default now(),
  superseded_at timestamptz,
  unique (policy_id, revision)
);
create index policy_rev_device on policy_revisions (device_id, revision desc);

create table jobs (
  id uuid primary key,
  kind text not null,
  payload jsonb not null,
  state text not null default 'queued',
  attempts integer not null default 0,
  run_after timestamptz not null default now(),
  locked_by text,
  locked_until timestamptz,
  last_error_code text
);
