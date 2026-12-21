-- 20261221153104 — the verification bundle carries the signed inventory digest
--
-- 20261221010000 gave a device inventory proof two messages: the batch hash the
-- server received (batch_sha256) and the canonical inventory digest the phone
-- actually signed (signed_payload_sha256). rpc_verification_bundle_v1 exported
-- only the first, so an offline verifier checked every device signature over
-- batch_sha256. For a signed inventory proof that is the wrong message: the
-- signature is over the canonical digest of the trimmed rows, and a legitimate
-- report therefore read as PROOF_SIGNATURE_INVALID in every family bundle.
--
-- The export now carries the signed message (and the algorithm the key uses),
-- so a verifier can check the signature the phone really made, while the batch
-- hash stays beside it as opaque evidence of what the server received.
begin;

-- Rebuilt from its newest definition (20261215120000_r6_audit_hash_v2_clock_skew.sql)
-- with one change: three columns added to each Link 3 proof object.
do $migration$
declare
  v_source text;
  v_old text := $old$
           'proof_signature', p.proof_signature,
           'proof_kind', p.proof_kind,
           'received_text', p.received_at::text$old$;
  v_new text := $new$
           'proof_signature', p.proof_signature,
           'proof_kind', p.proof_kind,
           'signed_payload_sha256', p.signed_payload_sha256,
           'algorithm', p.proof_algorithm,
           'cycle_id', p.cycle_id,
           'received_text', p.received_at::text$new$;
begin
  select pg_get_functiondef(p.oid)
    into v_source
  from pg_proc p
  join pg_namespace n on n.oid = p.pronamespace
  where n.nspname = 'public' and p.proname = 'rpc_verification_bundle_v1'
  order by p.oid desc
  limit 1;

  if v_source is null then
    raise exception 'rpc_verification_bundle_v1 is missing';
  end if;
  if strpos(v_source, v_old) = 0 then
    raise exception 'the Link 3 export block no longer matches the expected shape';
  end if;
  execute replace(v_source, v_old, v_new);
end
$migration$;

commit;
