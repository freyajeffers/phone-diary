-- 20261214190000 — W12-02F: the verification bundle any family member can export
--
-- What this is for
-- ----------------
-- `tools/verify-family-chain.mjs` proves five links from a single JSON file. This
-- migration is the only sanctioned way to produce that file: a security-definer RPC
-- that every member of a household (owner, parent, *and* viewer — the child) may call,
-- and nobody else may. A viewer is a first-class reader here on purpose: the whole
-- point of split custody is that the child can check the same chain the parent checks.
--
-- Why not let the portal read the tables directly: `audit_log`, `all_device_events`,
-- `device_sync_proofs`, `policy_revisions`, `witness_checkpoints` and `signing_keys`
-- have no API-role SELECT grant (Class D reads are audited; the rest are internal).
-- Handing the portal a service-role client for a read would make every bundle export
-- unaudited and untraceable. One RPC keeps the RLS boundary where it is.
--
-- The exact-text rule
-- -------------------
-- Postgres hashed the chain over its *own* renderings: `detail::text`,
-- `created_at::text`, `payload::text`. Those are not reproducible from JSON in a
-- browser or in Node with confidence (jsonb key order, timestamptz TimeZone). So the
-- bundle carries the rendered text beside the structured value, and the offline
-- verifier recomputes every hash over exactly the bytes the server says it hashed.
-- The session TimeZone is pinned to UTC for the duration of the call so the export does
-- not depend on who asked.
--
-- A bundle cannot prove itself against a server that rewrites everything and recomputes
-- every hash: that is what the pin file in `tools/verify-family-chain.mjs --pin` is for,
-- and the witness chain in link 5 is the server-side half of the same argument.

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
           'entry_hash', k.entry_hash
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
    'witness', jsonb_build_object(
      'total_checkpoints', v_witness_total,
      'truncated', v_witness_total > 10000,
      'checkpoints', v_witness
    )
  );
end;
$$;

revoke all on function public.rpc_verification_bundle_v1(uuid, integer, integer)
  from public, anon, authenticated;
grant execute on function public.rpc_verification_bundle_v1(uuid, integer, integer)
  to authenticated;

comment on function public.rpc_verification_bundle_v1(uuid, integer, integer) is
  'Exports everything an offline verifier needs to check the five links (audit chain, '
  'device chains, batch proofs, dual-signed policies, witness checkpoints) for one family. '
  'Any member may call it — owner, parent, or viewer — and nobody else. Text renderings '
  'are exported beside the structured values because Postgres hashed its own renderings.';
