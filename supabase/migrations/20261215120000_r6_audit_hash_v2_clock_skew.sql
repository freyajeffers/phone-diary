-- 20261215120000 — Rounds 3–6 hardening: a versioned audit hash, server-anchored
-- retention with a skew answer, and battery evidence on the device row.
--
-- Three findings from the Rounds 3–6 consolidation (reference/
-- R3-R6-AUDIT-CONSOLIDATION-AND-API33-BASELINE.md), each one a case where the database was the
-- half of the control that was missing:
--
--   R6-06  append_audit hashed neither `actor_type` nor `target_type`, so an entry could be
--          rewritten from a parent to the phone — or retargeted to another device — and the
--          chain still verified. New rows are hash_version 2 and cover every identity column
--          the row carries; rows written before this migration keep version 1 and the old
--          formula, because the history has to stay verifiable.
--   R6-07  `retention_expires_at` was `observed_at + days`, so the phone's own clock chose
--          when its history disappeared. The anchor is the server's `now()`, and every sync
--          answer says how far the batch's observed times sat from the server's clock.
--   R4-02  `devices.info` gains `battery_unrestricted` and `standby_bucket`, so the silence
--          watchdog and the portal can tell an OEM battery manager from a switched-off phone.
--
-- Every function below is rebuilt from the newest definition in this repository, not from an
-- older copy: a hand-retyped body once silently dropped a guard a later migration had added,
-- and pgTAP 13/48 is what caught it.

-- ---------------------------------------------------------------------------
-- 1. A versioned audit hash (R6-06)
-- ---------------------------------------------------------------------------
alter table public.audit_log
  add column if not exists hash_version smallint not null default 1;

alter table public.audit_log
  drop constraint if exists audit_log_hash_version_known;

alter table public.audit_log
  add constraint audit_log_hash_version_known check (hash_version in (1, 2));

comment on column public.audit_log.hash_version is
  'Which formula produced entry_hash: 1 = the historical prev|action|actor|target|detail|created payload, 2 = the same chain link plus actor_type and target_type behind a v2 tag (R6-06).';



-- append_audit writes version 2 from here on. The seven-argument signature is unchanged, so
-- every existing caller keeps working and nothing has to be re-plumbed.

create or replace function public.append_audit(
  p_family uuid,
  p_actor_type text,
  p_actor uuid,
  p_action text,
  p_target_type text default null,
  p_target uuid default null,
  p_detail jsonb default '{}'::jsonb
)
returns text
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_prev text;
  v_seq bigint;
  v_hash text;
  v_payload text;
  v_created timestamptz := clock_timestamp();
  v_headers jsonb := '{}'::jsonb;
  v_request_id text;
  v_ip text;
  v_ip_hash bytea;
begin
  -- PostgREST/Supabase supplies request.headers as JSON. A malformed or absent
  -- setting must not make a server-side audit append fail closed.
  begin
    v_headers := coalesce(
      nullif(current_setting('request.headers', true), '')::jsonb,
      '{}'::jsonb
    );
  exception when others then
    v_headers := '{}'::jsonb;
  end;

  v_request_id := left(coalesce(
    nullif(trim(v_headers ->> 'x-request-id'), ''),
    nullif(trim(v_headers ->> 'cf-ray'), '')
  ), 255);

  -- Prefer the ingress-provided client address. For a forwarded list, retain
  -- only the first address before hashing; the raw value is never persisted.
  v_ip := split_part(coalesce(
    nullif(trim(v_headers ->> 'cf-connecting-ip'), ''),
    nullif(trim(v_headers ->> 'x-real-ip'), ''),
    nullif(trim(v_headers ->> 'x-forwarded-for'), '')
  ), ',', 1);
  v_ip := nullif(trim(v_ip), '');
  if v_ip is not null then
    v_ip_hash := extensions.digest(v_ip, 'sha256');
  end if;

  select head_hash, seq into v_prev, v_seq
  from public.family_chain
  where family_id = p_family
  for update;

  if not found then
    v_prev := repeat('0', 64);
    v_seq := 0;
    insert into public.family_chain (family_id, seq, head_hash)
    values (p_family, 0, v_prev)
    on conflict (family_id) do nothing;
  end if;

  -- Do not add request metadata to this payload: historical entries must remain
  -- verifiable with the original chain formula.
  -- v2 (R6-06): the historical formula carries neither `actor_type` nor `target_type`, so
  -- an entry rewritten from 'user' to 'device' — or retargeted from one device to another —
  -- kept a valid hash. v2 hashes every identity column the row carries, in a fixed order,
  -- behind a version tag so the two formulas can never be mistaken for one another. Rows
  -- written before this migration keep hash_version = 1 and the old formula, because a chain
  -- that cannot verify its own history is not evidence of anything.
  v_payload := 'v2|' || v_prev || '|' || coalesce(p_actor_type, '')
            || '|' || coalesce(p_actor::text, '') || '|' || p_action
            || '|' || coalesce(p_target_type, '')
            || '|' || coalesce(p_target::text, '') || '|' || p_detail::text
            || '|' || v_created::text;
  v_hash := encode(extensions.digest(v_payload, 'sha256'), 'hex');

  insert into public.audit_log (
    family_id, actor_type, actor_id, action, target_type, target_id,
    request_id, ip_hash, detail, prev_hash, entry_hash, created_at, hash_version
  ) values (
    p_family, p_actor_type, p_actor, p_action, p_target_type, p_target,
    v_request_id, v_ip_hash, p_detail, v_prev, v_hash, v_created, 2
  );

  update public.family_chain
     set seq = v_seq + 1, head_hash = v_hash, updated_at = clock_timestamp()
   where family_id = p_family;

  return v_hash;
end;
$$;



-- verify_audit_chain recomputes each entry with the formula its own row names.

create or replace function public.verify_audit_chain(p_family uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  r record;
  v_prev text := repeat('0', 64);
  v_expect text;
  v_broken int := 0;
  v_entries int := 0;
begin
  if current_setting('role', true) = 'authenticated' then
    perform public.require_family_role(p_family, array['owner', 'parent']);
  end if;

  for r in
    select * from public.audit_log
    where family_id = p_family
    order by created_at, id
  loop
    -- The row says which formula wrote it. Recomputing a v2 row with the v1 formula would
    -- report a faithful chain as broken, and the reverse; the tag is the only thing keeping
    -- the two worlds apart.
    if coalesce(r.hash_version, 1) >= 2 then
      v_expect := encode(extensions.digest(
        'v2|' || v_prev || '|' || coalesce(r.actor_type, '')
        || '|' || coalesce(r.actor_id::text, '') || '|' || r.action
        || '|' || coalesce(r.target_type, '')
        || '|' || coalesce(r.target_id::text, '') || '|' || r.detail::text
        || '|' || r.created_at::text, 'sha256'), 'hex');
    else
      v_expect := encode(extensions.digest(
        v_prev || '|' || r.action || '|' || coalesce(r.actor_id::text, '')
        || '|' || coalesce(r.target_id::text, '') || '|' || r.detail::text
        || '|' || r.created_at::text, 'sha256'), 'hex');
    end if;

    if r.prev_hash <> v_prev or r.entry_hash <> v_expect then
      v_broken := v_broken + 1;
    end if;

    v_prev := r.entry_hash;
    v_entries := v_entries + 1;
  end loop;

  return jsonb_build_object('entries', v_entries, 'broken', v_broken);
end;
$$;



-- The verification bundle carries `hash_version` beside each entry, so an offline verifier can
-- choose the formula instead of guessing it.

create or replace function public.rpc_verification_bundle_v1(
  p_family uuid,
  p_max_events integer default 5000,
  p_max_audit integer default 20000
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_role text;
  v_max_events int := greatest(1, least(coalesce(p_max_events, 5000), 20000));
  v_max_audit int := greatest(1, least(coalesce(p_max_audit, 20000), 50000));
  v_chain public.family_chain;
  v_audit jsonb;
  v_audit_total bigint;
  v_devices jsonb;
  v_chains jsonb;
  v_proofs jsonb;
  v_policies jsonb;
  v_parent_keys jsonb;
  v_witness jsonb;
  v_release jsonb;
  v_witness_total bigint;
  v_reads jsonb;
  v_family record;
begin
  -- Any member: the child's right to verify is the same right the parent has.
  perform public.require_family_role(p_family, array['owner', 'parent', 'viewer']);
  v_role := public.family_role_of(p_family);

  -- Timestamps are rendered in UTC. The chain hashes were written by PostgREST
  -- sessions whose database default is UTC; pinning it here makes the export text
  -- independent of the caller's TimeZone.
  perform set_config('TimeZone', 'UTC', true);

  select f.id, f.name, f.deletion_state into v_family
  from public.families f
  where f.id = p_family;

  select * into v_chain from public.family_chain where family_id = p_family;

  -- -------------------------------------------------------------------------
  -- Link 1 — the audit chain
  -- -------------------------------------------------------------------------
  select count(*) into v_audit_total
  from public.audit_log a
  where a.family_id = p_family;

  with kept_rows as (
    select a.*
    from (
      select a.*,
             row_number() over (order by a.created_at desc, a.id desc) as rn
      from public.audit_log a
      where a.family_id = p_family
    ) a
    where a.rn <= v_max_audit
  )
  select coalesce(jsonb_agg(jsonb_build_object(
           'id', k.id,
           'action', k.action,
           'actor_type', k.actor_type,
           'actor_id', k.actor_id,
           'target_type', k.target_type,
           'target_id', k.target_id,
           'detail_text', k.detail::text,
           'created_text', k.created_at::text,
           'created_at', to_char(k.created_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
           'request_id_present', k.request_id is not null,
           'prev_hash', k.prev_hash,
           'entry_hash', k.entry_hash,
           'hash_version', k.hash_version
         ) order by k.created_at, k.id), '[]'::jsonb)
    into v_audit
  from kept_rows k;

  -- The symmetric sensitive-read ledger: the last twenty Class D reads, which the
  -- child's own page renders so "nobody is secretly reading my diary" is checkable
  -- rather than promised. Detail is already scalars only (pd_audit_sensitive_read).
  select coalesce(jsonb_agg(jsonb_build_object(
           'id', r.id,
           'action', r.action,
           'actor_id', r.actor_id,
           'target_id', r.target_id,
           'detail', r.detail,
           'created_at', to_char(r.created_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')
         ) order by r.created_at desc, r.id desc), '[]'::jsonb)
    into v_reads
  from (
    select a.*
    from public.audit_log a
    where a.family_id = p_family
      and a.action = 'READ_SENSITIVE_DATA'
    order by a.created_at desc, a.id desc
    limit 20
  ) r;

  -- -------------------------------------------------------------------------
  -- Devices — public keys and attestation levels (never a private half)
  -- -------------------------------------------------------------------------
  select coalesce(jsonb_agg(jsonb_build_object(
           'id', d.id,
           'nickname', d.nickname,
           'key_fingerprint', d.key_fingerprint,
           'public_key_pem', d.public_key_pem,
           'attestation_level', d.attestation_level,
           'enrollment_state', d.enrollment_state,
           'app_version', d.app_version,
           'apk_sha256', d.info ->> 'apk_sha256',
           'created_at', to_char(d.created_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')
         ) order by d.created_at, d.id), '[]'::jsonb)
    into v_devices
  from public.devices d
  where d.family_id = p_family;

  -- -------------------------------------------------------------------------
  -- Link 2 — per-device event chains (live + archived), newest window per device
  -- -------------------------------------------------------------------------
  with rows as (
    select e.id, e.device_id, e.event_id, e.event_type,
           e.payload::text as payload_text,
           e.prev_hash, e.entry_hash, e.local_seq, e.sync_proof_id,
           e.hash_version, e.received_at, e.received_at::text as received_text,
           -- Ties are broken by event_id, exactly as `chain_device_events()` picks the
           -- predecessor (`order by received_at desc, event_id desc`): a batch inserted in
           -- one statement shares one received_at, so the id tie-break IS the chain order.
           row_number() over (partition by e.device_id order by e.received_at desc, e.event_id desc) as rn
    from public.all_device_events e
    where e.family_id = p_family
  ), totals as (
    select device_id, count(*) as total
    from rows
    group by device_id
  )
  select coalesce(jsonb_agg(g.built order by g.device_id), '[]'::jsonb)
    into v_chains
  from (
    select k.device_id,
           jsonb_build_object(
             'device_id', k.device_id,
             'total_rows', t.total,
             'window', jsonb_build_object(
               'entries', count(*),
               'truncated', t.total > count(*),
               'anchor_prev_hash', (array_agg(k.prev_hash order by k.rn desc))[1],
               'head_hash', (array_agg(k.entry_hash order by k.rn))[1]
             ),
             'rows', jsonb_agg(jsonb_build_object(
               'id', k.id,
               'event_id', k.event_id,
               'event_type', k.event_type,
               'payload_text', k.payload_text,
               'prev_hash', k.prev_hash,
               'entry_hash', k.entry_hash,
               'local_seq', k.local_seq,
               'sync_proof_id', k.sync_proof_id,
               'hash_version', k.hash_version,
               'received_text', k.received_text
             ) order by k.received_at, k.event_id)
           ) as built
    from rows k
    join totals t on t.device_id = k.device_id
    where k.rn <= v_max_events
    group by k.device_id, t.total
  ) g;

  -- -------------------------------------------------------------------------
  -- Link 3 — device-signed batch proofs
  -- -------------------------------------------------------------------------
  select coalesce(jsonb_agg(jsonb_build_object(
           'id', p.id,
           'device_id', p.device_id,
           'batch_sha256', p.batch_sha256,
           'envelope_version', p.envelope_version,
           'local_seq_from', p.local_seq_from,
           'local_seq_to', p.local_seq_to,
           'event_count', p.event_count,
           'key_fingerprint', p.key_fingerprint,
           'proof_signature', p.proof_signature,
           'proof_kind', p.proof_kind,
           'received_text', p.received_at::text
         ) order by p.device_id, p.received_at, p.id), '[]'::jsonb)
    into v_proofs
  from public.device_sync_proofs p
  where p.family_id = p_family;

  -- -------------------------------------------------------------------------
  -- Link 4 — policy revisions with both signatures and the keys that must match them
  -- -------------------------------------------------------------------------
  select coalesce(jsonb_agg(jsonb_build_object(
           'device_id', r.device_id,
           'revision', r.revision,
           'body_text', r.body::text,
           'body_sha256', r.body_sha256,
           'envelope_version', r.envelope_version,
           'signed_payload', r.signed_payload,
           'signature', r.signature,
           'signing_key_id', r.signing_key_id,
           'signing_key_pem', k.public_key_pem,
           'signing_key_status', k.status,
           'parent_cosignature', r.parent_cosignature,
           'published_at', to_char(r.published_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')
         ) order by r.device_id, r.revision), '[]'::jsonb)
    into v_policies
  from public.policy_revisions r
  left join public.signing_keys k on k.key_id = r.signing_key_id
  where r.family_id = p_family;

  select coalesce(jsonb_agg(jsonb_build_object(
           'key_fingerprint', fk.key_fingerprint,
           'public_key_pem', fk.public_key_pem,
           'scheme', fk.scheme,
           'status', fk.status,
           'rp_id', fk.rp_id,
           'credential_id_b64url', fk.credential_id_b64url,
           'user_id', fk.user_id,
           'label', fk.label
         ) order by fk.created_at, fk.key_fingerprint), '[]'::jsonb)
    into v_parent_keys
  from public.family_parent_keys fk
  where fk.family_id = p_family;

  -- -------------------------------------------------------------------------
  -- Link 5 — the witness checkpoint chain
  -- -------------------------------------------------------------------------
  -- `catalog_canonical` is exported because that is the string the checkpoint hash was
  -- computed over: `string_agg(key || '=' || value, '|' order by key)` over
  -- `jsonb_each_text(catalog_digest)`. Rebuilding that in JS from the JSON alone is
  -- possible (Postgres's jsonb text output is deterministic) and the verifier does
  -- rebuild it — requiring the rebuilt text to equal this one catches a divergence
  -- between the two renderings instead of hiding it.
  select count(*) into v_witness_total from public.witness_checkpoints;

  with kept_checkpoints as (
    select w.*
    from (
      select w.*, row_number() over (order by w.seq desc) as rn
      from public.witness_checkpoints w
    ) w
    where w.rn <= 10000
  )
  select coalesce(jsonb_agg(jsonb_build_object(
           'seq', c.seq,
           'checkpoint_sha256', c.checkpoint_sha256,
           'previous_sha256', c.previous_sha256,
           'catalog_digest', c.catalog_digest,
           'catalog_canonical', (
             select coalesce(string_agg(e.key || '=' || e.value, '|' order by e.key), '')
             from jsonb_each_text(c.catalog_digest) e(key, value)
           ),
           'stamp', to_char(c.created_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
           'created_text', c.created_at::text,
           'usage_merkle_root', c.usage_merkle_root,
           'usage_merkle_date', case when c.usage_merkle_date is null then null
                                     else to_char(c.usage_merkle_date, 'YYYY-MM-DD') end
         ) order by c.seq), '[]'::jsonb)
    into v_witness
  from kept_checkpoints c;

  -- -------------------------------------------------------------------------
  -- Link 6 — software parity: the running APK digest against the parent-pinned release gate
  -- -------------------------------------------------------------------------
  -- Both halves are exported, not the verdict: `tools/verify-family-chain.mjs` and
  -- `tools/verify-standalone/verify.html` compare them offline. A phone that never reported a
  -- digest, or a policy with no gate for the app, is a missing fact and the verifiers say so.
  select coalesce(jsonb_agg(jsonb_build_object(
           'device_id', d.id,
           'app_version', d.app_version,
           'apk_sha256', d.info ->> 'apk_sha256',
           'policy_revision', (
             select max(r.revision) from public.policy_revisions r
              where r.family_id = p_family and r.device_id = d.id
           ),
           'pinned_apk_sha256', to_jsonb(public.pd_pinned_apk_hashes(
             d.id, p_family, 'com.jeffers.phonediary'))
         ) order by d.created_at, d.id), '[]'::jsonb)
    into v_release
  from public.devices d
  where d.family_id = p_family;

  return jsonb_build_object(
    'v', 1,
    'kind', 'phone-diary-verification-bundle',
    'generated_at', to_char(now() at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
    'timezone', 'UTC',
    'family', jsonb_build_object(
      'id', v_family.id,
      'name', v_family.name,
      'deletion_state', v_family.deletion_state
    ),
    'role', v_role,
    'limits', jsonb_build_object(
      'max_audit_entries', v_max_audit,
      'max_events_per_device', v_max_events,
      'max_checkpoints', 10000
    ),
    'audit', jsonb_build_object(
      'chain', jsonb_build_object(
        'seq', coalesce(v_chain.seq, 0),
        'head_hash', coalesce(v_chain.head_hash, repeat('0', 64))
      ),
      'total_entries', v_audit_total,
      'truncated', v_audit_total > v_max_audit,
      'entries', v_audit,
      'sensitive_reads', v_reads
    ),
    'devices', v_devices,
    'device_chains', v_chains,
    'sync_proofs', v_proofs,
    'policies', v_policies,
    'parent_keys', v_parent_keys,
    'custody', jsonb_build_object('enforced', public.pd_custody_enforced(p_family)),
    'release', jsonb_build_object(
      'app_package', 'com.jeffers.phonediary',
      'devices', v_release),
    'witness', jsonb_build_object(
      'total_checkpoints', v_witness_total,
      'truncated', v_witness_total > 10000,
      'checkpoints', v_witness
    )
  );
end;
$$;

-- The bundle stays callable by any family member and nobody else.
revoke all on function public.rpc_verification_bundle_v1(uuid, integer, integer)
  from public, anon, authenticated;
grant execute on function public.rpc_verification_bundle_v1(uuid, integer, integer)
  to authenticated;




-- ---------------------------------------------------------------------------
-- 2. Server-anchored retention and the skew answer (R6-07)
-- ---------------------------------------------------------------------------

create or replace function public.ingest_events_for_device(
  p_device uuid,
  p_batch jsonb
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_count int;
  v_accepted int;
  v_blocked int;
  v_recent int;
  v_hourly int;
  v_text_allowed boolean;
  v_location_allowed boolean;
  v_retention_days int;
  v_skew interval;
  v_skew_ahead int := 0;
  v_skew_behind int := 0;
  v_skew_worst int := 0;
begin
  if p_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if jsonb_typeof(p_batch) is distinct from 'array' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'batch must be an array';
  end if;

  -- R8-03: the device is locked for the duration of the batch and must be active. The
  -- lock (not the read) is what orders this insert against a concurrent revoke, and it is
  -- taken before the block list and consent rows are consulted so the answer cannot be a
  -- snapshot of a phone that was already gone. It is also taken before the empty-batch
  -- early return: a revoked phone must not be able to ask a question and get an answer.
  v_family := public.pd_require_active_device(p_device, true);

  v_count := jsonb_array_length(p_batch);
  if v_count = 0 then
    return jsonb_build_object('accepted', 0, 'rejected', 0, 'blocked', 0);
  end if;
  if v_count > 500 then
    raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE',
      detail = 'max 500 events per batch';
  end if;

  -- §19.4 flood quota. Configured rather than hard-coded so a test can prove the refusal
  -- with three rows instead of two thousand, and clamped so a bad setting cannot open the
  -- door or lock the phone out entirely.
  v_hourly := coalesce(nullif(current_setting('app.hourly_event_budget', true), '')::int, 2000);
  v_hourly := greatest(1, least(v_hourly, 100000));

  select count(*) into v_recent
  from public.device_events
  where device_id = p_device
    and received_at > now() - interval '1 hour';

  if v_recent + v_count > v_hourly then
    raise exception using errcode = 'PT429', message = 'RATE_LIMITED',
      detail = format(
        'hourly event budget of %s would be exceeded (%s already received this hour, %s in this batch)',
        v_hourly, v_recent, v_count);
  end if;

  select c.enabled into v_text_allowed
  from public.permission_consents c
  where c.device_id = p_device and c.category = 'notification_text'
  order by c.created_at desc limit 1;
  v_text_allowed := coalesce(v_text_allowed, false);

  select c.enabled into v_location_allowed
  from public.permission_consents c
  where c.device_id = p_device and c.category = 'location_precise'
  order by c.created_at desc limit 1;
  v_location_allowed := coalesce(v_location_allowed, false);

  v_retention_days := coalesce(
    (select default_days from public.retention_settings where device_id = p_device), 7);

  -- How far a client clock may drift before the batch's answer says so (R6-07). Configurable
  -- so a test can prove the report with a one-second budget, and floored so a phone whose NTP
  -- is a moment late does not look like one whose clock is wrong.
  v_skew := make_interval(secs => greatest(1, least(
    coalesce(nullif(current_setting('app.clock_skew_budget_seconds', true), '')::int, 7200),
    604800)));

  -- Counted separately: "rejected" means malformed, "blocked" means the parent
  -- asked for it, and conflating them would hide a working rule in a bug number.
  select count(*) into v_blocked
  from jsonb_to_recordset(p_batch) as x(payload jsonb)
  where exists (
    select 1 from public.app_capture_blocks b
    where b.device_id = p_device
      and b.package_name = coalesce(
            x.payload ->> 'package_name', x.payload ->> 'package'));

  with incoming as (
    select *
    from jsonb_to_recordset(p_batch) as x(
      event_id uuid,
      event_type text,
      schema_version int,
      observed_at timestamptz,
      recorded_at timestamptz,
      timezone text,
      status text,
      source text,
      consent_category text,
      consent_version int,
      policy_revision int,
      payload jsonb
    )
  ), sanitized as (
    select i.*,
           case
             when v_text_allowed or not (coalesce(i.payload, '{}'::jsonb) ? 'text')
               then coalesce(i.payload, '{}'::jsonb)
             else coalesce(i.payload, '{}'::jsonb) - 'text'
           end as p1
    from incoming i
  ), located as (
    select s.*,
           case
             when s.p1 ? 'latitude' and s.p1 ? 'longitude'
               then case
                      when v_location_allowed then
                        s.p1 || jsonb_build_object('precision', 'exact')
                      else
                        s.p1
                          || jsonb_build_object(
                               'latitude', round((s.p1 ->> 'latitude')::numeric, 2),
                               'longitude', round((s.p1 ->> 'longitude')::numeric, 2),
                               'precision', 'coarse')
                    end
             else s.p1
           end as final_payload
    from sanitized s
  ), valid as (
    select l.*,
           exists (
             select 1
             from public.app_capture_blocks b
             where b.device_id = p_device
               and b.package_name = coalesce(
                     l.final_payload ->> 'package_name',
                     l.final_payload ->> 'package')
           ) as is_blocked
    from located l
    where l.event_id is not null
      and l.event_type is not null
      and l.observed_at is not null
      and coalesce(l.schema_version, 1) between 1 and 3
      and l.observed_at > now() - interval '30 days'
      and l.observed_at < now() + interval '5 minutes'
  ), inserted as (
    insert into public.device_events (
      family_id, device_id, event_id, event_type, schema_version,
      observed_at, recorded_at, timezone, status, source,
      consent_category, consent_version, policy_revision, payload,
      retention_expires_at
    )
    select v_family, p_device, l.event_id, l.event_type, coalesce(l.schema_version, 1),
           l.observed_at, coalesce(l.recorded_at, l.observed_at), l.timezone,
           coalesce(l.status, 'observed'), coalesce(l.source, 'device'),
           l.consent_category, l.consent_version, l.policy_revision,
           l.final_payload,
           -- The parent's choice, anchored to the SERVER's clock (R6-07). It used to be
           -- `observed_at + days`, which let a phone that reports a window closing tomorrow
           -- delete its own history today: retention_expires_at was the one field a client
           -- could set to erase evidence. A blocked app is still dropped here rather than
           -- stored and filtered on read: content never written cannot leak through an
           -- export, a backup, or a support request.
           now() + make_interval(days => v_retention_days)
    from valid l
    where not l.is_blocked
    on conflict (device_id, event_id) do nothing
    returning 1
  )
  select count(*) into v_accepted from inserted;

  -- Clock skew (R6-07), counted from the batch that was just offered.
  --
  -- No row is written for this, deliberately. A batch that is hours old is what a phone back
  -- from a dead battery looks like, and a receipt per such batch would manufacture a diary
  -- entry that describes the phone rather than the child — the one place this product refuses
  -- to invent data. The counts travel back in the answer, where the phone and the portal's
  -- sync state can act on them, and the durable control is the retention anchor above: a wrong
  -- clock can no longer shorten how long a row is kept. Telling a backlog apart from a clock
  -- that is simply wrong needs the phone's monotonic `elapsedRealtime` and boot counter, which
  -- is the half of R6-07 that lives on the device.
  with skewed as (
    select count(*) filter (where s.observed_at > now() + v_skew) as ahead,
           count(*) filter (where s.observed_at < now() - v_skew) as behind,
           coalesce(max(abs(extract(epoch from (s.observed_at - now())))::int), 0) as worst
    from jsonb_to_recordset(p_batch) as s(observed_at timestamptz)
    where s.observed_at is not null
  )
  select ahead, behind, worst into v_skew_ahead, v_skew_behind, v_skew_worst
  from skewed;

  update public.devices set last_seen_at = now() where id = p_device;

  return jsonb_build_object(
    'accepted', v_accepted,
    'rejected', greatest(v_count - v_accepted - v_blocked, 0),
    'blocked', v_blocked,
    'notification_text_allowed', v_text_allowed,
    'location_precise_allowed', v_location_allowed,
    'retention_days', v_retention_days,
    'clock_skew', jsonb_build_object(
      'ahead', coalesce(v_skew_ahead, 0),
      'behind', coalesce(v_skew_behind, 0),
      'budget_seconds', extract(epoch from v_skew)::int)
  );
end;
$$;



-- ---------------------------------------------------------------------------
-- 3. Battery evidence on the device row (R4-02)
-- ---------------------------------------------------------------------------

create or replace function public.rpc_update_device_info_v1(p_info jsonb)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_clean jsonb := '{}'::jsonb;
  v_key text;
  v_value text;
  v_posture text;
  v_sent int := 0;
  v_allowed text[] := array[
    'manufacturer', 'model', 'device', 'product', 'brand', 'hardware',
    'sdk_int', 'release', 'security_patch', 'locale', 'timezone',
    'screen_width_px', 'screen_height_px', 'density_dpi', 'abi',
    'app_version', 'install_id', 'device_owner',
    'device_owner_hardening_profile', 'device_owner_affiliation_ids',
    'device_owner_expected_affiliation_id', 'device_owner_affiliation_verified',
    'device_owner_restrictions', 'device_owner_update_outcome',
    'device_owner_update_checked_at', 'device_owner_update_candidate_version',
    'battery_pct',
    -- W10-02: the form-factor snapshot. `attestation_posture` is named here because a
    -- phone does send it — the column has always been in the app's report — but its value
    -- is the server's verdict, never the phone's claim (§7 R12-PG-12).
    'form_factor', 'window_size_class', 'telephony_capabilities',
    'fold_capable', 'freeform_windows', 'multi_user_posture',
    'fold_posture', 'fold_posture_at', 'attestation_posture',
    -- W12-02G: the running APK's SHA-256, so the offline verifier can compare it with the
    -- release gate the policy pinned. Checked as 64 hex digits below; anything else is dropped.
    'apk_sha256',
    -- R4-02: battery-kill and standby evidence. A phone a vendor's battery manager has stopped
    -- waking looks exactly like a dead one to the silence watchdog; these two fields are how a
    -- parent — and the alert reader — can tell the difference.
    'battery_unrestricted', 'standby_bucket'
  ];
  -- The words each of those keys may carry. An empty object means "any bounded text".
  v_vocabulary jsonb := jsonb_build_object(
    'form_factor', '["phone", "tablet", "desktop", "unknown"]'::jsonb,
    'window_size_class', '["compact", "medium", "expanded", "large", "extra_large"]'::jsonb,
    'telephony_capabilities', '["none", "voice_sms", "voice_sms_data"]'::jsonb,
    'fold_capable', '["true", "false"]'::jsonb,
    'freeform_windows', '["true", "false"]'::jsonb,
    'multi_user_posture',
      '["single_user", "primary_of_many", "secondary_user", "managed_profile", "unknown"]'::jsonb,
    'fold_posture',
      '["folded", "unfolded_flat", "tabletop", "book", "not_foldable", "unknown"]'::jsonb,
    'battery_unrestricted', '["true", "false"]'::jsonb,
    'standby_bucket',
      '["active", "working_set", "frequent", "rare", "restricted", "never", "unknown"]'::jsonb
  );
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if jsonb_typeof(p_info) is distinct from 'object' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'info must be an object';
  end if;

  foreach v_key in array v_allowed loop
    v_value := nullif(btrim(p_info ->> v_key), '');
    if v_value is not null then
      -- R12-PG-12: the phone sends this one, and its value is never kept. It is counted
      -- because it is a field the caller reported — the reply's `fields` is about what was
      -- understood, not about what the server already knew — and then replaced below by the
      -- verdict this server recorded.
      if v_key = 'attestation_posture' then
        v_sent := v_sent + 1;
        continue;
      end if;
      -- A percentage is 0..100 and nothing else. A malformed value is dropped rather than
      -- stored, because the silence alert reads this column to decide whether to speak.
      if v_key = 'battery_pct' and v_value !~ '^(100|[0-9]{1,2})$' then
        continue;
      end if;
      -- An epoch that is not digits is not a time. Bounded length as well: this is a
      -- reading of the phone's own clock, not a place to paste a date string.
      if v_key = 'fold_posture_at' and v_value !~ '^[0-9]{1,14}$' then
        continue;
      end if;
      -- The running APK digest is 64 hex digits or it is not a digest. Normalised to lower
      -- case so two copies of the same build compare equal.
      if v_key = 'apk_sha256' then
        if v_value !~ '^[0-9a-fA-F]{64}$' then
          continue;
        end if;
        v_value := lower(v_value);
      end if;
      -- R12-PG-06: a zone the tzdata does not know is dropped here as well as at the
      -- column, so the phone learns from its own write that the value was not kept.
      if v_key = 'timezone' and not public.pd_timezone_exists(v_value) then
        continue;
      end if;
      -- A closed vocabulary is closed: the phone's client and this function agree on the
      -- words, and a future client that invents one gets it dropped, not rendered.
      if v_vocabulary ? v_key then
        if not ((v_vocabulary -> v_key) ? v_value) then
          continue;
        end if;
      end if;
      -- Bound every value: this is metadata, not a place to hide a payload.
      v_clean := v_clean || jsonb_build_object(v_key, left(v_value, 128));
      v_sent := v_sent + 1;
    end if;
  end loop;

  -- R12-PG-12: the posture is the server's verdict, not the phone's claim. A device that
  -- says `strongbox` while the recorded verdict is `unknown` would otherwise put a hardware
  -- trust badge on itself in a parent's page.
  select coalesce(d.attestation_level, 'unknown') into v_posture
  from public.devices d where d.id = v_device;
  v_clean := v_clean || jsonb_build_object('attestation_posture', v_posture);

  if v_clean = '{}'::jsonb or v_clean - 'attestation_posture' = '{}'::jsonb then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'no recognised fields';
  end if;

  update public.devices
     set info = info || v_clean,
         -- Keep the columns the rest of the system reads in step with the bag.
         model = coalesce(nullif(v_clean ->> 'model', ''), model),
         app_version = coalesce(nullif(v_clean ->> 'app_version', ''), app_version),
         os_version = coalesce(nullif(v_clean ->> 'release', ''), os_version),
         timezone = coalesce(nullif(v_clean ->> 'timezone', ''), timezone),
         last_seen_at = now()
   where id = v_device;

  return jsonb_build_object('ok', true, 'fields', v_sent);
end;
$$;



-- The grants the patched function carried are restated beside it: `create or replace` does
-- not reset an ACL, and a migration that forgets one leaves a previous grant in place by
-- accident rather than on purpose.
revoke all on function public.rpc_update_device_info_v1(jsonb) from public, anon;
grant execute on function public.rpc_update_device_info_v1(jsonb) to authenticated;
