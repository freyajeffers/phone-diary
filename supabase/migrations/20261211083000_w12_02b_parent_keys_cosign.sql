-- ---------------------------------------------------------------------------
-- W12-02B — the parent key registry and 2-of-2 co-signing.
--
-- `R6-04` asks for three things that are one thing: a household in split custody must
-- not be able to publish a policy, unenroll a phone's Device Owner, or delete the
-- household on the strength of one parent's session. The registry of parent keys already
-- exists (`family_parent_keys`, KB-S0-1A1) and so does its immutability guard; what did
-- not exist was a way to *register* a key, a challenge a key could sign over, and a
-- publication path that refuses to move without one.
--
-- What is here, in order:
--
--   1. The registry learns its two schemes: a hardware WebAuthn credential
--      (`webauthn_es256`) and an offline Ed25519 recovery key (`ed25519`), each parent
--      allowed one active key of each kind.
--   2. The registration / listing / retirement RPCs, and the ceiling that makes the
--      latch safe: the last two keys of a latched household cannot be retired away.
--   3. `challenge_b64url` on the existing canonical RPCs — `base64url(sha256(canonical))`,
--      the exact value a WebAuthn `clientDataJSON.challenge` must carry.
--   4. `family_action_challenges`: the row a destructive action's co-signature names,
--      so a signature is bound to one prepared action rather than to "a deletion,
--      somewhere".
--   5. Fail-closed enforcement at the point each action is actually taken:
--      `pd_publish_policy_cosigned` for PUBLISH_POLICY, a trigger on `deletion_approvals`
--      for DELETE_FAMILY, and a trigger on `commands` for UNENROLL_DEVICE_OWNER /
--      RESET_DEVICE.
--
-- What Postgres can and cannot check, said once so the rest of the file can be read
-- correctly: PostgreSQL has no Ed25519 and no ECDSA-P256 verifier (this repository has
-- said so since 20261201130000). So the *mathematics* of a co-signature is verified in
-- `sign-policy` (the only component with WebCrypto), and the phone re-verifies it against
-- its own pinned key (KB-W12-02C). What the database does here is the part it can do
-- exactly: bind the co-signature to the bytes being authorised, require it to name an
-- *active* key of this household, refuse it when it is missing, and record it where the
-- delivery path returns it. A database check that only looked at shape would be theatre;
-- the `challenge_b64url` comparison below is a real check, because the challenge is
-- `base64url(sha256(canonical))` and the canonical text is in the database's hands.
-- ---------------------------------------------------------------------------

-- ---------------------------------------------------------------------------
-- 1. The registry gains the two schemes it has to hold
-- ---------------------------------------------------------------------------
alter table public.family_parent_keys
  add column if not exists scheme text not null default 'ed25519',
  add column if not exists rp_id text,
  add column if not exists credential_id_b64url text,
  add column if not exists label text;

alter table public.family_parent_keys
  drop constraint if exists family_parent_keys_scheme_check;
alter table public.family_parent_keys
  add constraint family_parent_keys_scheme_check
  check (scheme in ('webauthn_es256', 'ed25519'));

-- A WebAuthn key is identified by (rp_id, credential_id); an offline key has neither.
-- Enforced rather than assumed, because `sign-policy` branches on the scheme to decide
-- what to verify, and a `webauthn_es256` row with no credential would be unverifiable
-- while looking perfectly valid.
alter table public.family_parent_keys
  drop constraint if exists family_parent_keys_webauthn_shape;
alter table public.family_parent_keys
  add constraint family_parent_keys_webauthn_shape check (
    (scheme = 'webauthn_es256' and rp_id is not null and credential_id_b64url is not null)
    or (scheme = 'ed25519' and rp_id is null and credential_id_b64url is null)
  );

alter table public.family_parent_keys
  drop constraint if exists family_parent_keys_label_check;
alter table public.family_parent_keys
  add constraint family_parent_keys_label_check
  check (label is null or (length(label) between 1 and 60));

-- No shape constraint on `key_fingerprint`: it is an opaque identity string. This
-- migration's own RPCs compute it as hex sha256, but rows registered before W12-02B (and
-- the fixtures other suites hold) use other spellings, and a shape rule here would refuse
-- to add a column to a table it cannot rewrite.

comment on column public.family_parent_keys.key_fingerprint is
  'The public identifier of a parent key (the plan calls it parent_key_id): hex sha256 of '
  'the SubjectPublicKeyInfo PEM exactly as registered. Immutable, like the rest of the key '
  'material.';

comment on column public.family_parent_keys.scheme is
  'webauthn_es256 = a hardware credential asserted by the browser; ed25519 = the printable '
  'offline recovery key signed by tools/signing/cosign-offline.mjs.';

-- One active key *of each kind* per parent, rather than one key per parent: the plan asks
-- for "primary hardware passkey + printable offline recovery card", and a household whose
-- hardware key is in a drawer needs the recovery key to be a second active key rather
-- than a replacement for the first. The earlier index allowed only one row per person and
-- would have forced the recovery card to be a retirement, which is the opposite of what a
-- recovery card is.
drop index if exists public.family_parent_keys_one_active;
create unique index if not exists family_parent_keys_one_active_per_scheme
  on public.family_parent_keys (family_id, user_id, scheme) where status = 'active';

create unique index if not exists family_parent_keys_credential
  on public.family_parent_keys (family_id, credential_id_b64url)
  where credential_id_b64url is not null;

-- ---------------------------------------------------------------------------
-- 2. Small helpers: base64url, the key list, and the one custody predicate
-- ---------------------------------------------------------------------------

-- base64 (which PostgreSQL has) to base64url without padding (which WebAuthn wants).
-- One definition, because a challenge computed two ways is a challenge that never matches.
create or replace function public.pd_b64url(p_bytes bytea)
returns text
language sql
immutable
as $$
  select rtrim(translate(encode(p_bytes, 'base64'), '+/', '-_'), '=');
$$;

-- The inverse, for the value a caller hands back. Malformed input answers null rather
-- than raising: a caller that mangles a challenge should be refused with a sentence, not
-- with a 22P02 from inside a trigger.
create or replace function public.pd_b64url_bytes(p_text text)
returns bytea
language plpgsql
immutable
as $$
declare
  v_normal text;
begin
  if p_text is null or p_text !~ '^[A-Za-z0-9_-]+$' then
    return null;
  end if;
  v_normal := translate(p_text, '-_', '+/');
  v_normal := v_normal || repeat('=', (4 - (length(v_normal) % 4)) % 4);
  return decode(v_normal, 'base64');
exception
  when others then
    return null;
end;
$$;

-- `base64url(sha256(text))` — the challenge a WebAuthn assertion must echo, and the
-- value `sign-policy` independently recomputes from the same canonical bytes.
create or replace function public.pd_challenge_for(p_text text)
returns text
language sql
immutable
as $$
  select public.pd_b64url(extensions.digest(coalesce(p_text, ''), 'sha256'));
$$;

-- The active keys of a household, as fingerprints. Security definer and revoked from the
-- API roles: it is called from inside other definer functions, never by a client.
create or replace function public.pd_active_parent_key_ids(p_family uuid)
returns text[]
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select coalesce(array_agg(k.key_fingerprint order by k.key_fingerprint), '{}'::text[])
    from public.family_parent_keys k
   where k.family_id = p_family and k.status = 'active';
$$;

revoke all on function public.pd_active_parent_key_ids(uuid) from public, anon, authenticated;

-- "This household needs two keys" — two facts, one answer.
--
-- `families.split_custody_latched` is the one-way column KB-S0-3A2 shipped (it gates
-- passkey enrolment and can never be cleared), and `pd_family_latched()` is the derived
-- "two active keys from two people" test. They are not the same fact and neither is
-- sufficient alone: the column stays true after a key is revoked, and the derived test is
-- true from the moment the second parent registers — before the ceremony has latched
-- anything. Every gate in this file asks this function, so a household cannot be latched
-- for the passkey gate and open for the policy gate.
create or replace function public.pd_custody_enforced(p_family uuid)
returns boolean
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select coalesce(
           (select f.split_custody_latched from public.families f where f.id = p_family),
           false)
      or public.pd_family_latched(p_family);
$$;

comment on function public.pd_custody_enforced(uuid) is
  'True when this household needs two parent keys for a destructive action: either the '
  'one-way latch is set, or two parents have registered active keys.';

revoke all on function public.pd_custody_enforced(uuid) from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- 3. Registration, listing, retirement
-- ---------------------------------------------------------------------------

-- Register a parent's key.
--
-- The fingerprint is computed here from the PEM as it will be stored, never accepted from
-- the caller: a client that could name its own key id could register one public key and
-- later claim a signature came from another. CRLF is folded and a trailing newline is
-- enforced for the same reason — the same PEM pasted twice from two editors has to hash
-- the same.
--
-- A second registration of the same PEM is the same key, not a conflict: `existing` says
-- so in the answer, and nothing is written.
create or replace function public.rpc_register_parent_key_v1(
  p_family uuid,
  p_public_key_pem text,
  p_scheme text default 'ed25519',
  p_rp_id text default null,
  p_credential_id_b64url text default null,
  p_label text default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid := public.ensure_user();
  v_pem text;
  v_fingerprint text;
  v_label text;
  v_row public.family_parent_keys;
  v_existing public.family_parent_keys;
begin
  perform public.require_family_role(p_family, array['owner', 'parent']);

  if p_scheme not in ('webauthn_es256', 'ed25519') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unknown key scheme';
  end if;

  if p_public_key_pem is null then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'public key required';
  end if;

  v_pem := replace(btrim(p_public_key_pem), E'\r\n', E'\n');
  if length(v_pem) < 100 or length(v_pem) > 4096 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'a public key is between 100 and 4096 characters of PEM';
  end if;
  -- Only SubjectPublicKeyInfo. The portal and the offline tool both export that shape,
  -- and accepting PKCS#1 or a certificate here would mean three parsers downstream.
  if v_pem not like '-----BEGIN PUBLIC KEY-----%'
     or v_pem not like '%-----END PUBLIC KEY-----' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'a public key must be SubjectPublicKeyInfo PEM';
  end if;
  -- The body has to be base64: a truncated paste is the failure this catches, and it is
  -- the common one.
  if translate(substr(v_pem, 27, length(v_pem) - 51), E' \n', '') !~ '^[A-Za-z0-9+/=]+$' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'the public key body is not base64';
  end if;
  v_pem := v_pem || E'\n';

  if p_scheme = 'webauthn_es256' then
    if p_rp_id is null or p_rp_id !~ '^[a-z0-9]([a-z0-9.-]*[a-z0-9])?$' or length(p_rp_id) > 253 then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'a WebAuthn key needs the relying party id it was created for';
    end if;
    if p_credential_id_b64url is null
       or length(p_credential_id_b64url) not between 8 and 2048
       or p_credential_id_b64url !~ '^[A-Za-z0-9_-]+$' then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'a WebAuthn key needs its base64url credential id';
    end if;
  else
    if p_rp_id is not null or p_credential_id_b64url is not null then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'an offline key has no relying party or credential id';
    end if;
  end if;

  v_label := nullif(btrim(coalesce(p_label, '')), '');
  if v_label is not null and length(v_label) > 60 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'a key label is at most 60 characters';
  end if;

  v_fingerprint := encode(extensions.digest(v_pem, 'sha256'), 'hex');

  select * into v_existing
    from public.family_parent_keys k
   where k.family_id = p_family and k.key_fingerprint = v_fingerprint;
  if found then
    return jsonb_build_object(
      'parent_key_id', v_existing.key_fingerprint,
      'scheme', v_existing.scheme,
      'status', v_existing.status,
      'existing', true,
      'split_custody_latched', public.pd_custody_enforced(p_family));
  end if;

  insert into public.family_parent_keys (
    family_id, user_id, key_fingerprint, public_key_pem, scheme, rp_id,
    credential_id_b64url, label, status)
  values (
    p_family, v_user, v_fingerprint, v_pem, p_scheme,
    case when p_scheme = 'webauthn_es256' then p_rp_id end,
    case when p_scheme = 'webauthn_es256' then p_credential_id_b64url end,
    v_label, 'active')
  returning * into v_row;

  -- The ceremony's other half: the moment a household has two keys from two people it is
  -- in split custody, and the column that gates passkey enrolment is set here and only
  -- here. One-way (the 20261209180000 trigger refuses `true -> false`), so a later
  -- retirement cannot quietly reopen the household.
  if not coalesce((select f.split_custody_latched from public.families f where f.id = p_family), false)
     and public.pd_family_latched(p_family) then
    update public.families set split_custody_latched = true where id = p_family;
  end if;

  perform public.append_audit(
    p_family, 'user', v_user, 'REGISTER_PARENT_KEY', 'family', p_family,
    jsonb_build_object('parent_key_id', v_fingerprint, 'scheme', p_scheme));

  return jsonb_build_object(
    'parent_key_id', v_row.key_fingerprint,
    'scheme', v_row.scheme,
    'status', v_row.status,
    'existing', false,
    'split_custody_latched', public.pd_custody_enforced(p_family));
end;
$$;

revoke all on function public.rpc_register_parent_key_v1(uuid, text, text, text, text, text)
  from public, anon;
grant execute on function public.rpc_register_parent_key_v1(uuid, text, text, text, text, text)
  to authenticated;

-- What a family member may see about the household's keys: who holds one, of what kind,
-- and whether it is still active. The PEM is deliberately absent — nobody needs it to
-- co-sign (the verification happens on the server and on the phone), and a page that
-- handed out public keys would be telling a visitor which of two parents is the weak link.
create or replace function public.rpc_list_parent_keys_v1(p_family uuid)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid := public.ensure_user();
  v_keys jsonb;
  v_mine jsonb;
begin
  if not public.is_family_member(p_family) then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  select coalesce(jsonb_agg(jsonb_build_object(
           'parent_key_id', k.key_fingerprint,
           'scheme', k.scheme,
           'label', k.label,
           'status', k.status,
           'user_id', k.user_id,
           'holder', coalesce(u.display_name, ''),
           'mine', k.user_id = v_user,
           'created_at', k.created_at,
           'retired_at', k.retired_at)
         order by k.created_at, k.scheme), '[]'::jsonb)
    into v_keys
    from public.family_parent_keys k
    left join public.users u on u.id = k.user_id
   where k.family_id = p_family;

  select coalesce(jsonb_agg(jsonb_build_object('parent_key_id', k.key_fingerprint,
                                               'scheme', k.scheme, 'label', k.label)), '[]'::jsonb)
    into v_mine
    from public.family_parent_keys k
   where k.family_id = p_family and k.user_id = v_user and k.status = 'active';

  return jsonb_build_object(
    'family_id', p_family,
    'keys', v_keys,
    'my_keys', v_mine,
    'active_key_count', (select count(*) from public.family_parent_keys k
                          where k.family_id = p_family and k.status = 'active'),
    'active_holder_count', (select count(distinct k.user_id) from public.family_parent_keys k
                             where k.family_id = p_family and k.status = 'active'),
    'required_key_count', 2,
    'required_holder_count', 2,
    'split_custody_latched', public.pd_custody_enforced(p_family),
    'latched_column', coalesce((select f.split_custody_latched from public.families f
                                 where f.id = p_family), false),
    'can_co_sign', exists (select 1 from public.family_parent_keys k
                            where k.family_id = p_family and k.user_id = v_user
                              and k.status = 'active'));
end;
$$;

revoke all on function public.rpc_list_parent_keys_v1(uuid) from public, anon;
grant execute on function public.rpc_list_parent_keys_v1(uuid) to authenticated;

-- Retire (or revoke) a key — one way, like `signing_keys`.
--
-- The ceiling is the point of this function. Once a household is in split custody, the
-- two keys *are* its ability to act: retiring the second one would leave a latched
-- household that cannot satisfy its own gate, which is exactly the stranded state
-- KB-S0-3A2 said the ceremony could not produce. So the last two holders are refused
-- here, with a sentence that says why, while an unlatched household may retire freely.
create or replace function public.rpc_set_parent_key_status_v1(
  p_family uuid,
  p_parent_key_id text,
  p_status text
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid := public.ensure_user();
  v_row public.family_parent_keys;
  v_remaining integer;
  v_is_owner boolean;
begin
  if p_status not in ('retired', 'revoked') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'a key is retired or revoked, never active again';
  end if;

  -- Scoped by household as well as by key: one parent may hold the same key in two
  -- households (a recovery card does not expire when a household does), so a fingerprint
  -- alone does not name a row.
  if not public.is_family_member(p_family) then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  select * into v_row from public.family_parent_keys k
   where k.family_id = p_family
     and k.key_fingerprint = p_parent_key_id
   for update;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  -- Your own key, or the household owner acting for someone who has gone. A co-parent
  -- cannot retire the other parent's key: that is the attack this whole card exists to
  -- stop, and it would look exactly like an ordinary form submission.
  v_is_owner := public.has_family_role(v_row.family_id, array['owner']);
  if v_row.user_id <> v_user and not v_is_owner then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'only the key holder or the household owner may retire a key';
  end if;

  if v_row.status <> 'active' then
    return jsonb_build_object('parent_key_id', v_row.key_fingerprint,
                              'status', v_row.status, 'changed', false);
  end if;

  if public.pd_custody_enforced(v_row.family_id) then
    select count(distinct k.user_id) into v_remaining
      from public.family_parent_keys k
     where k.family_id = v_row.family_id
       and k.status = 'active'
       and k.id <> v_row.id;
    if v_remaining < 2 then
      raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
        detail = 'split custody needs two parents holding keys; this is the second-to-last';
    end if;
  end if;

  update public.family_parent_keys
     set status = p_status,
         retired_at = case when p_status = 'retired' then now() else retired_at end
   where id = v_row.id
  returning * into v_row;

  perform public.append_audit(
    v_row.family_id, 'user', v_user,
    case when p_status = 'revoked' then 'REVOKE_PARENT_KEY' else 'RETIRE_PARENT_KEY' end,
    'family', v_row.family_id,
    jsonb_build_object('parent_key_id', v_row.key_fingerprint, 'scheme', v_row.scheme));

  return jsonb_build_object('parent_key_id', v_row.key_fingerprint, 'status', v_row.status,
                            'changed', true);
end;
$$;

revoke all on function public.rpc_set_parent_key_status_v1(uuid, text, text) from public, anon;
grant execute on function public.rpc_set_parent_key_status_v1(uuid, text, text) to authenticated;

-- The public half of one key, for `sign-policy` to verify against.
--
-- Callable by owner/parent only, active rows only: a retired key that could still be read
-- by name would let a verifier be handed a key the household has already disowned. The
-- function is the *only* way to read `public_key_pem`, which the table's RLS keeps away
-- from every API role.
create or replace function public.rpc_parent_key_v1(p_family uuid, p_parent_key_id text)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_row public.family_parent_keys;
begin
  perform public.require_family_role(p_family, array['owner', 'parent']);

  select * into v_row from public.family_parent_keys k
   where k.family_id = p_family and k.key_fingerprint = p_parent_key_id;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  if v_row.status <> 'active' then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'that parent key is no longer active';
  end if;

  return jsonb_build_object(
    'parent_key_id', v_row.key_fingerprint,
    'scheme', v_row.scheme,
    'public_key_pem', v_row.public_key_pem,
    'rp_id', v_row.rp_id,
    'credential_id_b64url', v_row.credential_id_b64url,
    'user_id', v_row.user_id,
    'label', v_row.label);
end;
$$;

revoke all on function public.rpc_parent_key_v1(uuid, text) from public, anon;
grant execute on function public.rpc_parent_key_v1(uuid, text) to authenticated;

-- ---------------------------------------------------------------------------
-- 4. The canonical RPCs gain the challenge a parent's key signs
-- ---------------------------------------------------------------------------
-- Rebuilt from their newest definitions (20261122015557 for the policy canonical,
-- 20261202110000 for the unenrollment preparation) with the added keys. Additive on the
-- wire: `sign-policy` reads `canonical` and `sha256` exactly as before, and a caller that
-- does not co-sign sees four keys it can ignore.
create or replace function public.rpc_policy_canonical_v1(p_device uuid, p_body jsonb)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_canonical text := p_body::text;
  v_latched boolean;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  v_latched := public.pd_custody_enforced(v_family);

  return jsonb_build_object(
    'canonical', v_canonical,
    'sha256', encode(extensions.digest(v_canonical, 'sha256'), 'hex'),
    'challenge_b64url', public.pd_challenge_for(v_canonical),
    'split_custody_latched', v_latched,
    'required_parent_key_ids',
      case when v_latched then to_jsonb(public.pd_active_parent_key_ids(v_family))
           else '[]'::jsonb end);
end;
$$;

revoke all on function public.rpc_policy_canonical_v1(uuid, jsonb) from public, anon;
grant execute on function public.rpc_policy_canonical_v1(uuid, jsonb) to authenticated;

-- `p_expires_at` exists for one reason: a co-signature has to be made over bytes the parent
-- can see *before* the server signs anything, and the canonical this function returns
-- carries `expires_at`. A value stamped at preparation time and again at signing time is
-- two different messages a few milliseconds apart, so a WebAuthn challenge over the first
-- could never match the second. The caller therefore names the expiry once, and it is
-- clamped: not in the past, and not beyond the lifetime it asked for (plus a minute of
-- transit slack). A caller that names nothing gets the old behaviour exactly.
create or replace function public.rpc_prepare_unenroll_v1(
  p_device uuid,
  p_command_id uuid,
  p_kind text default 'unenroll_device_owner',
  p_ttl_seconds integer default 600,
  p_expires_at timestamptz default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_key_fingerprint text;
  v_state text;
  v_revision integer;
  v_policy_key_id text;
  v_expires timestamptz;
  v_canonical text;
  v_latched boolean;
begin
  if p_kind not in ('unenroll_device_owner', 'UNENROLL_DEVICE_OWNER') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unsupported offboarding kind';
  end if;
  if p_command_id is null then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'command id required';
  end if;
  if p_ttl_seconds not between 60 and 86400 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'ttl must be between 60 and 86400 seconds';
  end if;

  select d.family_id, d.key_fingerprint, d.enrollment_state
    into v_family, v_key_fingerprint, v_state
  from public.devices d
  where d.id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  if v_state <> 'active' then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'device is not active';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  select pr.revision, pr.signing_key_id
    into v_revision, v_policy_key_id
  from public.policy_revisions pr
  where pr.device_id = p_device
  order by pr.revision desc
  limit 1;
  if v_revision is null or v_policy_key_id is null then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'device has no pinned policy';
  end if;

  v_expires := clock_timestamp() + make_interval(secs => p_ttl_seconds);
  if p_expires_at is not null then
    if p_expires_at <= clock_timestamp() then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'the expiry has already passed';
    end if;
    if p_expires_at > clock_timestamp() + make_interval(secs => p_ttl_seconds + 60) then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'the expiry is beyond the lifetime this command asked for';
    end if;
    v_expires := p_expires_at;
  end if;

  v_canonical := jsonb_build_object(
    'command_id', p_command_id,
    'device_id', p_device,
    'device_key_fingerprint', v_key_fingerprint,
    -- Rendered in UTC with a fixed format rather than left to the session's TimeZone: the
    -- parent's signature is over this exact text, made in one request and verified in
    -- another, and a canonical that renders differently on two connections is a signature
    -- that never matches. Under UTC (what PostgREST sets) this is byte-identical to the
    -- earlier jsonb rendering.
    'expires_at', to_char(v_expires at time zone 'utc', 'YYYY-MM-DD"T"HH24:MI:SS.US"+00:00"'),
    'kind', p_kind,
    'policy_key_id', v_policy_key_id,
    'policy_revision', v_revision
  )::text;
  v_latched := public.pd_custody_enforced(v_family);

  return jsonb_build_object(
    'canonical', v_canonical,
    'command_id', p_command_id,
    'device_id', p_device,
    'device_key_fingerprint', v_key_fingerprint,
    'expires_at', v_expires,
    'kind', p_kind,
    'policy_key_id', v_policy_key_id,
    'policy_revision', v_revision,
    'sha256', encode(extensions.digest(v_canonical, 'sha256'), 'hex'),
    'challenge_b64url', public.pd_challenge_for(v_canonical),
    'split_custody_latched', v_latched,
    'required_parent_key_ids',
      case when v_latched then to_jsonb(public.pd_active_parent_key_ids(v_family))
           else '[]'::jsonb end);
end;
$$;

revoke all on function public.rpc_prepare_unenroll_v1(uuid, uuid, text, integer, timestamptz) from public, anon;
grant execute on function public.rpc_prepare_unenroll_v1(uuid, uuid, text, integer, timestamptz) to authenticated;

-- The old four-argument body would shadow the new one for a four-argument call, and two
-- bodies that must agree is exactly how a canonical form drifts. Dropped after its
-- replacement exists, so no caller is ever without a function.
drop function if exists public.rpc_prepare_unenroll_v1(uuid, uuid, text, integer);

-- What the signing function needs: the household, the active policy key, and whether this
-- publication has to carry a parent's signature.
create or replace function public.rpc_signing_context_v1(p_device uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_revision integer;
  v_key text;
  v_latched boolean;
begin
  select d.family_id into v_family from public.devices d where d.id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  select coalesce((select p.current_revision from public.policies p where p.device_id = p_device), 0)
    into v_revision;
  select k.key_id into v_key from public.signing_keys k where k.status = 'active' limit 1;
  v_latched := public.pd_custody_enforced(v_family);

  return jsonb_build_object(
    'family_id', v_family,
    'signing_key_id', v_key,
    'current_revision', v_revision,
    'envelope_v2', exists (
      select 1 from public.device_capabilities c
       where c.device_id = p_device
         and c.capability = 'envelope_v2'
         and c.state = 'granted'
    ),
    'split_custody_latched', v_latched,
    'required_parent_key_ids',
      case when v_latched then to_jsonb(public.pd_active_parent_key_ids(v_family))
           else '[]'::jsonb end
  );
end;
$$;

revoke all on function public.rpc_signing_context_v1(uuid) from public, anon;
grant execute on function public.rpc_signing_context_v1(uuid) to authenticated;

-- ---------------------------------------------------------------------------
-- 5. A prepared destructive action, and the co-signature that names it
-- ---------------------------------------------------------------------------
-- A co-signature over "the deletion, please" is worth nothing: it can be moved to any
-- other deletion. So DELETE_FAMILY gets a row that is prepared first, the canonical names
-- that row's id, and the signature therefore names one action taken by one household at
-- one time.
create table if not exists public.family_action_challenges (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  action text not null check (action in ('delete_family', 'reset_device')),
  requested_by uuid not null references public.users(id) on delete cascade,
  target_device uuid references public.devices(id) on delete cascade,
  -- what the action is *about*: the deletion job's hashed intent, or the device id hash.
  subject_sha256 text not null check (subject_sha256 ~ '^[0-9a-f]{64}$'),
  canonical text not null check (length(canonical) between 2 and 20000),
  sha256 text not null check (sha256 ~ '^[0-9a-f]{64}$'),
  expires_at timestamptz not null,
  cosigned_by uuid references public.users(id) on delete set null,
  cosigned_at timestamptz,
  cosignature jsonb,
  consumed_at timestamptz,
  created_at timestamptz not null default now()
);

create index if not exists family_action_challenges_live
  on public.family_action_challenges (family_id, action, expires_at desc);

alter table public.family_action_challenges enable row level security;
revoke all on public.family_action_challenges from public, anon, authenticated;

comment on table public.family_action_challenges is
  'One prepared destructive action. The canonical names the row, so a parent co-signature '
  'is bound to this family, this action and this target rather than to a verb.';

-- Only one thing may change on a prepared challenge besides its signature and its
-- consumption: nothing. The canonical and its hash are what the signature covers.
create or replace function public.pd_guard_action_challenge()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
begin
  if (to_jsonb(new) - array['cosigned_by', 'cosigned_at', 'cosignature', 'consumed_at'])
     <> (to_jsonb(old) - array['cosigned_by', 'cosigned_at', 'cosignature', 'consumed_at']) then
    raise exception using errcode = 'PT403', message = 'IMMUTABLE_COLUMNS',
      detail = 'a prepared action cannot be edited; prepare another one';
  end if;
  return new;
end;
$$;

drop trigger if exists family_action_challenges_immutable on public.family_action_challenges;
create trigger family_action_challenges_immutable
  before update on public.family_action_challenges
  for each row execute function public.pd_guard_action_challenge();

drop trigger if exists family_action_challenges_delete_guard on public.family_action_challenges;
create trigger family_action_challenges_delete_guard
  before delete on public.family_action_challenges
  for each row execute function public.guard_tenant_delete();

-- Prepare one.
--
-- `delete_family` binds the household's live deletion job — its `intent_sha256` is the
-- value an approval is already bound to, so a co-signed challenge and a deletion approval
-- are provably about the same erasure. `reset_device` binds the device.
create or replace function public.rpc_prepare_destructive_action_v1(
  p_family uuid,
  p_action text,
  p_target_device uuid default null,
  p_ttl_seconds integer default 900
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid := public.ensure_user();
  v_id uuid := gen_random_uuid();
  v_expires timestamptz;
  v_subject text;
  v_canonical text;
  v_latched boolean;
begin
  perform public.require_family_role(p_family, array['owner', 'parent']);

  if p_action not in ('delete_family', 'reset_device') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unknown destructive action';
  end if;
  if p_ttl_seconds not between 60 and 3600 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'a challenge lives between one minute and one hour';
  end if;

  if p_action = 'delete_family' then
    if p_target_device is not null then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'deleting a household has no device target';
    end if;
    select j.intent_sha256 into v_subject
      from public.deletion_jobs j
     where j.family_id = p_family and j.state in ('queued', 'running')
     order by j.requested_at desc
     limit 1;
    if v_subject is null then
      raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
        detail = 'request the deletion first, then co-sign it';
    end if;
  else
    if p_target_device is null then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'a device reset names its device';
    end if;
    if not exists (select 1 from public.devices d
                    where d.id = p_target_device and d.family_id = p_family) then
      raise exception using errcode = 'PT404', message = 'NOT_FOUND';
    end if;
    v_subject := encode(extensions.digest(p_target_device::text, 'sha256'), 'hex');
  end if;

  v_expires := clock_timestamp() + make_interval(secs => p_ttl_seconds);
  v_canonical := jsonb_build_object(
    'action', p_action,
    'challenge_id', v_id,
    'expires_at', v_expires,
    'family_id', p_family,
    'requested_by', v_user,
    'subject_sha256', v_subject,
    'target_device', p_target_device
  )::text;
  v_latched := public.pd_custody_enforced(p_family);

  insert into public.family_action_challenges (
    id, family_id, action, requested_by, target_device, subject_sha256,
    canonical, sha256, expires_at)
  values (
    v_id, p_family, p_action, v_user, p_target_device, v_subject,
    v_canonical, encode(extensions.digest(v_canonical, 'sha256'), 'hex'), v_expires);

  return jsonb_build_object(
    'challenge_id', v_id,
    'action', p_action,
    'subject_sha256', v_subject,
    'canonical', v_canonical,
    'sha256', encode(extensions.digest(v_canonical, 'sha256'), 'hex'),
    'challenge_b64url', public.pd_challenge_for(v_canonical),
    'expires_at', v_expires,
    'split_custody_latched', v_latched,
    'required_parent_key_ids',
      case when v_latched then to_jsonb(public.pd_active_parent_key_ids(p_family))
           else '[]'::jsonb end);
end;
$$;

revoke all on function public.rpc_prepare_destructive_action_v1(uuid, text, uuid, integer)
  from public, anon;
grant execute on function public.rpc_prepare_destructive_action_v1(uuid, text, uuid, integer)
  to authenticated;

-- What `sign-policy` reads before it verifies a destructive co-signature: the canonical
-- bytes to verify against, and who prepared them (a co-signature must come from the *other*
-- parent, so "who asked" is part of the check rather than a detail).
create or replace function public.rpc_action_challenge_v1(p_challenge uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_row public.family_action_challenges;
begin
  select * into v_row from public.family_action_challenges c where c.id = p_challenge;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_row.family_id, array['owner', 'parent']);

  return jsonb_build_object(
    'challenge_id', v_row.id,
    'family_id', v_row.family_id,
    'action', v_row.action,
    'requested_by', v_row.requested_by,
    'target_device', v_row.target_device,
    'subject_sha256', v_row.subject_sha256,
    'canonical', v_row.canonical,
    'sha256', v_row.sha256,
    'challenge_b64url', public.pd_challenge_for(v_row.canonical),
    'expires_at', v_row.expires_at,
    'expired', v_row.expires_at <= clock_timestamp(),
    'consumed_at', v_row.consumed_at,
    'cosigned_by', v_row.cosigned_by,
    'split_custody_latched', public.pd_custody_enforced(v_row.family_id),
    'required_parent_key_ids',
      to_jsonb(public.pd_active_parent_key_ids(v_row.family_id)));
end;
$$;

revoke all on function public.rpc_action_challenge_v1(uuid) from public, anon;
grant execute on function public.rpc_action_challenge_v1(uuid) to authenticated;

-- Record a co-signature that `sign-policy` has already verified.
--
-- The caller must be a *different* parent from the one who prepared the action, and must
-- hold an active key of this household. That is the 2 of 2: the maths was checked in the
-- Edge Function against the key named here, and the fact that it was checked is recorded
-- where the action's own trigger can consume it.
create or replace function public.rpc_record_action_cosignature_v1(
  p_challenge uuid,
  p_parent_key_id text,
  p_scheme text,
  p_signature_b64 text,
  p_authenticator_data_b64url text default null,
  p_client_data_json_b64url text default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_user uuid := public.ensure_user();
  v_row public.family_action_challenges;
  v_latched boolean;
begin
  select * into v_row from public.family_action_challenges c
   where c.id = p_challenge
   for update;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  if not public.is_family_member(v_row.family_id) then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  if v_row.consumed_at is not null then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'that action has already been taken';
  end if;
  if v_row.expires_at <= clock_timestamp() then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'that challenge has expired';
  end if;
  if v_row.cosigned_at is not null then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'that action is already co-signed';
  end if;

  v_latched := public.pd_custody_enforced(v_row.family_id);
  if not v_latched then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'this household is not in split custody';
  end if;
  if v_row.requested_by = v_user then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'the second signature has to come from the other parent';
  end if;
  if not exists (select 1 from public.family_parent_keys k
                  where k.family_id = v_row.family_id
                    and k.user_id = v_user
                    and k.key_fingerprint = p_parent_key_id
                    and k.status = 'active'
                    and k.scheme = p_scheme) then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'this key is not an active custody key of the household';
  end if;
  if p_signature_b64 is null
     or length(p_signature_b64) not between 16 and 4096
     or p_signature_b64 !~ '^[A-Za-z0-9_+/=-]+$' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'a co-signature is required';
  end if;

  update public.family_action_challenges
     set cosigned_by = v_user,
         cosigned_at = clock_timestamp(),
         cosignature = jsonb_build_object(
           'parent_key_id', p_parent_key_id,
           'scheme', p_scheme,
           'signature_b64', p_signature_b64,
           'authenticator_data_b64url', p_authenticator_data_b64url,
           'client_data_json_b64url', p_client_data_json_b64url,
           'challenge_b64url', public.pd_challenge_for(v_row.canonical))
   where id = v_row.id;

  perform public.append_audit(
    v_row.family_id, 'user', v_user, 'PARENT_COSIGNED_ACTION', 'family', v_row.family_id,
    jsonb_build_object('action', v_row.action, 'challenge', v_row.id,
                       'parent_key_id', p_parent_key_id, 'scheme', p_scheme));

  return jsonb_build_object('challenge_id', v_row.id, 'cosigned_by', v_user,
                            'action', v_row.action);
end;
$$;

revoke all on function public.rpc_record_action_cosignature_v1(uuid, text, text, text, text, text)
  from public, anon;
grant execute on function public.rpc_record_action_cosignature_v1(uuid, text, text, text, text, text)
  to authenticated;

-- The consumption helper every trigger below shares: find a live, cosigned challenge for
-- exactly this family, action and subject, and burn it. Answers the challenge id, or null.
create or replace function public.pd_take_action_challenge(
  p_family uuid,
  p_action text,
  p_subject_sha256 text
)
returns uuid
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_id uuid;
begin
  select c.id into v_id
    from public.family_action_challenges c
   where c.family_id = p_family
     and c.action = p_action
     and c.subject_sha256 = p_subject_sha256
     and c.cosigned_at is not null
     and c.consumed_at is null
     and c.expires_at > clock_timestamp()
   order by c.cosigned_at desc
   limit 1
   for update;

  if v_id is null then
    return null;
  end if;

  update public.family_action_challenges
     set consumed_at = clock_timestamp()
   where id = v_id;

  return v_id;
end;
$$;

revoke all on function public.pd_take_action_challenge(uuid, text, text)
  from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- 6. PUBLISH_POLICY: a latched household cannot publish without a co-signature
-- ---------------------------------------------------------------------------
alter table public.policy_revisions
  add column if not exists parent_cosignature jsonb;

comment on column public.policy_revisions.parent_cosignature is
  'The other parent''s 2-of-2 signature over this revision''s canonical body. NULL only in '
  'a household that is not in split custody; rpc_fetch_policy_v1 returns it beside the '
  'server signature so the phone can verify both.';

-- The check both publish paths share.
--
-- `p_cosignature` is the object `sign-policy` returned after verifying it:
-- `{parent_key_id, scheme, signature_b64, challenge_b64url, authenticator_data_b64url?,
-- client_data_json_b64url?}`. The challenge comparison is the real one: this function
-- recomputes `base64url(sha256(body text))` itself, so a co-signature made for a different
-- revision cannot be replayed onto this one — which is the failure a shape-only check
-- would wave through.
create or replace function public.pd_policy_cosignature_gate(
  p_family uuid,
  p_body jsonb,
  p_cosignature jsonb
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_key text;
  v_scheme text;
  v_expected text := public.pd_challenge_for(p_body::text);
begin
  if p_cosignature is null or jsonb_typeof(p_cosignature) <> 'object' then
    if public.pd_custody_enforced(p_family) then
      raise exception using errcode = 'PT403', message = 'PARENT_COSIGNATURE_REQUIRED',
        detail = 'this household is in split custody: a policy needs both parents';
    end if;
    return null;
  end if;

  v_key := p_cosignature ->> 'parent_key_id';
  v_scheme := p_cosignature ->> 'scheme';
  if v_key is null or v_scheme is null then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'a co-signature names the key and the scheme that made it';
  end if;
  if not exists (select 1 from public.family_parent_keys k
                  where k.family_id = p_family
                    and k.key_fingerprint = v_key
                    and k.scheme = v_scheme
                    and k.status = 'active') then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'that is not an active custody key of this household';
  end if;
  if coalesce(p_cosignature ->> 'challenge_b64url', '') <> v_expected then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'the co-signature was made for a different policy';
  end if;
  if coalesce(length(p_cosignature ->> 'signature_b64'), 0) < 16 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'a co-signature is required';
  end if;

  return p_cosignature;
end;
$$;

revoke all on function public.pd_policy_cosignature_gate(uuid, jsonb, jsonb)
  from public, anon, authenticated;

-- The 7-argument body survives unchanged in signature and now delegates, because pgTAP 64
-- holds an ACL assertion against that exact signature and a caller that has not been
-- taught about custody keeps calling it. It simply has no co-signature to offer.
-- (Declared after the 8-argument body it delegates to: a `language sql` body is resolved
-- at creation, not at call.)

create or replace function public.pd_publish_policy_cosigned(
  p_device uuid,
  p_expected_revision integer,
  p_body jsonb,
  p_signature text,
  p_signing_key_id text,
  p_envelope_version integer,
  p_signed_payload text,
  p_parent_cosignature jsonb
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_user uuid;
  v_policy uuid;
  v_current integer;
  v_revision integer;
  v_hash text;
  v_check jsonb;
  v_cosign jsonb;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  v_user := public.ensure_user();
  perform public.require_family_role(v_family, array['owner', 'parent']);

  if p_signature is null or length(p_signature) < 16 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'signature required';
  end if;

  -- The server cannot verify Ed25519 here (no primitive in Postgres); the
  -- device is the enforcement point. What the server can do is refuse keys it
  -- has never registered or has since retired.
  if p_signing_key_id is null or not exists (
       select 1 from public.signing_keys
        where key_id = p_signing_key_id and status = 'active'
     ) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unknown or inactive signing key';
  end if;

  v_cosign := public.pd_policy_cosignature_gate(v_family, p_body, p_parent_cosignature);

  v_check := public.rpc_validate_policy_v1(p_device, p_body);
  if not (v_check ->> 'valid')::boolean then
    raise exception using errcode = 'PT422', message = 'POLICY_INVALID',
      detail = v_check::text;
  end if;

  -- Serialize concurrent publishes for this device.
  select id, current_revision into v_policy, v_current
  from public.policies
  where device_id = p_device
  for update;

  if not found then
    insert into public.policies (family_id, device_id, created_by)
    values (v_family, p_device, v_user)
    returning id, current_revision into v_policy, v_current;
  end if;

  if v_current <> p_expected_revision then
    raise exception using errcode = 'PT412', message = 'STALE_REVISION',
      detail = v_current::text;
  end if;

  v_revision := v_current + 1;
  v_hash := encode(extensions.digest(p_body::text, 'sha256'), 'hex');

  insert into public.policy_revisions (
    policy_id, family_id, device_id, revision, body, envelope,
    body_sha256, signature, signing_key_id, published_by,
    envelope_version, signed_payload, parent_cosignature
  ) values (
    v_policy, v_family, p_device, v_revision, p_body,
    jsonb_build_object(
      'policy_id', v_policy,
      'device_id', p_device,
      'revision', v_revision,
      'body_sha256', v_hash,
      'signature', p_signature,
      'key_id', p_signing_key_id,
      'issued_at', now(),
      'envelope_version', p_envelope_version
    ) || case
      when p_envelope_version = 2
        then jsonb_build_object('signed_payload', p_signed_payload)
      else '{}'::jsonb
    end
    || case
      when v_cosign is null then '{}'::jsonb
      else jsonb_build_object('parent_cosignature', v_cosign)
    end,
    v_hash, p_signature, p_signing_key_id, v_user,
    p_envelope_version::smallint, p_signed_payload, v_cosign
  );

  update public.policies
     set current_revision = v_revision,
         status = 'published',
         updated_at = now()
   where id = v_policy;

  perform public.append_audit(
    v_family, 'user', v_user, 'PUBLISH_POLICY', 'device', p_device,
    jsonb_build_object('revision', v_revision, 'sha256', v_hash,
                       'key_id', p_signing_key_id,
                       'envelope_version', p_envelope_version,
                       'parent_key_id', v_cosign ->> 'parent_key_id'));

  return jsonb_build_object(
    'revision', v_revision, 'sha256', v_hash, 'envelope_version', p_envelope_version,
    'parent_cosigned', v_cosign is not null);
end;
$$;

revoke all on function public.pd_publish_policy_cosigned(uuid, integer, jsonb, text, text, integer, text, jsonb)
  from public, anon, authenticated;

-- The 7-argument delegator, unchanged in signature and now custody-aware through the
-- delegated body. Declared after its callee because a `language sql` body is resolved when
-- the function is created.
create or replace function public.pd_publish_policy(
  p_device uuid,
  p_expected_revision integer,
  p_body jsonb,
  p_signature text,
  p_signing_key_id text,
  p_envelope_version integer,
  p_signed_payload text
)
returns jsonb
language sql
security definer
set search_path = public, pg_temp
as $$
  select public.pd_publish_policy_cosigned(
    p_device, p_expected_revision, p_body, p_signature, p_signing_key_id,
    p_envelope_version, p_signed_payload, null::jsonb);
$$;

revoke all on function public.pd_publish_policy(uuid, integer, jsonb, text, text, integer, text)
  from public, anon, authenticated;

-- The co-signed entry point. A new arity rather than a changed one: `rpc_publish_policy_v2`
-- is the wire contract the portal and the harnesses already call, and an overload with a
-- default argument would make a 7-argument call ambiguous.
create or replace function public.rpc_publish_policy_v3(
  p_device uuid,
  p_expected_revision integer,
  p_body jsonb,
  p_signature text,
  p_signing_key_id text,
  p_envelope_version integer,
  p_signed_payload text,
  p_parent_cosignature jsonb
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_current integer;
  v_hash text;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  if p_envelope_version = 2 then
    if p_signed_payload is null or length(p_signed_payload) < 32 then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = 'a v2 publication carries the bytes that were signed';
    end if;
    select coalesce((select p.current_revision from public.policies p
                      where p.device_id = p_device), 0)
      into v_current;
    v_hash := encode(extensions.digest(p_body::text, 'sha256'), 'hex');
    -- The same binding rule the v2 entry point applies: a signature made for another
    -- revision is refused rather than stored.
    if p_expected_revision <> v_current then
      raise exception using errcode = 'PT412', message = 'STALE_REVISION',
        detail = v_current::text;
    end if;
  end if;

  return public.pd_publish_policy_cosigned(
    p_device, p_expected_revision, p_body, p_signature, p_signing_key_id,
    p_envelope_version, p_signed_payload, p_parent_cosignature);
end;
$$;

revoke all on function public.rpc_publish_policy_v3(uuid, integer, jsonb, text, text, integer, text, jsonb)
  from public, anon;
grant execute on function public.rpc_publish_policy_v3(uuid, integer, jsonb, text, text, integer, text, jsonb)
  to authenticated;

-- Delivery: the phone has to receive the parent's signature to verify it, so the fetch
-- returns it beside the server signature it already returned.
create or replace function public.rpc_fetch_policy_v1()
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  r record;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  select pr.revision, pr.envelope, pr.body_sha256, pr.body,
         pr.signing_key_id, sk.public_key_pem,
         pr.envelope_version, pr.signed_payload, pr.parent_cosignature
    into r
  from public.policy_revisions pr
  left join public.signing_keys sk on sk.key_id = pr.signing_key_id
  where pr.device_id = v_device
  order by pr.revision desc
  limit 1;

  if not found then
    return jsonb_build_object('revision', 0, 'envelope', null);
  end if;

  return jsonb_build_object(
    'revision', r.revision,
    -- the policy itself, so the phone can parse and hash what it applies
    'canonical', r.body::text,
    'sha256', r.body_sha256,
    'key_id', r.signing_key_id,
    'signing_key', r.public_key_pem,
    'envelope', r.envelope,
    -- v2: base64 of the exact bytes the signature covers. A v1 phone ignores
    -- both fields and verifies `canonical` as before.
    'envelope_version', r.envelope_version,
    'signed_payload', r.signed_payload,
    -- W12-02B: the other parent's signature over this revision, or null in a household
    -- that is not in split custody. A phone that has latched refuses to apply a policy
    -- whose value is missing (KB-W12-02C).
    'parent_cosignature', r.parent_cosignature
  );
end;
$$;

revoke all on function public.rpc_fetch_policy_v1() from public, anon;
grant execute on function public.rpc_fetch_policy_v1() to authenticated;

-- ---------------------------------------------------------------------------
-- 7. DELETE_FAMILY: an approval in a latched household needs a co-signed challenge
-- ---------------------------------------------------------------------------
-- The approval mechanism (a 72-hour notice, one approval per parent, both bound to the
-- job's `intent_sha256`) already exists from KB-S0-1B1. What it was missing is the
-- hardware half: an approval could be given from any signed-in browser. The trigger below
-- is additive on purpose — `rpc_approve_family_deletion_v1` is a long function that three
-- other cards also touch, and a rule enforced at the row that must exist is harder to
-- route around than a check inside one caller.
create or replace function public.pd_deletion_approval_needs_cosign()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_intent text;
  v_taken uuid;
begin
  select j.family_id, j.intent_sha256 into v_family, v_intent
    from public.deletion_jobs j where j.id = new.job_id;
  if v_family is null then
    return new;
  end if;
  if not public.pd_custody_enforced(v_family) then
    return new;
  end if;

  v_taken := public.pd_take_action_challenge(v_family, 'delete_family', v_intent);
  if v_taken is null then
    raise exception using errcode = 'PT403', message = 'PARENT_COSIGNATURE_REQUIRED',
      detail = 'this household is in split custody: approve the deletion with your parent key';
  end if;

  return new;
end;
$$;

drop trigger if exists deletion_approvals_require_cosign on public.deletion_approvals;
create trigger deletion_approvals_require_cosign
  before insert on public.deletion_approvals
  for each row execute function public.pd_deletion_approval_needs_cosign();

-- ---------------------------------------------------------------------------
-- 8. UNENROLL_DEVICE_OWNER and RESET_DEVICE: the queued command carries both signatures
-- ---------------------------------------------------------------------------
-- These two are not table-row approvals; they are commands a phone executes, and the phone
-- is the verifier (KB-W12-02C re-verifies the parent signature against its pinned key
-- before it tears anything down). What the database enforces here is that a latched
-- household cannot even *queue* one without a co-signature whose challenge is the exact
-- digest of the authorization being queued — a binding it can check, because the payload
-- carries the same `sha256` the challenge was derived from.
create or replace function public.pd_command_requires_cosign()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_latched boolean;
  v_cosign jsonb;
  v_challenge_hex text;
begin
  if new.kind not in ('unenroll_device_owner', 'UNENROLL_DEVICE_OWNER', 'reset_device') then
    return new;
  end if;

  v_latched := public.pd_custody_enforced(new.family_id);
  if not v_latched then
    return new;
  end if;

  -- A reset has no signed authorization to bind a signature to — the command's payload is
  -- empty in the product — so its co-signature normally names a *prepared action*:
  -- `rpc_prepare_destructive_action_v1('reset_device', device)` writes the canonical, the
  -- parent signs it, and this trigger consumes the row. Without this arm a latched household
  -- could never reset a phone, and a reset is the recovery path for a lost or compromised
  -- handset. A payload that carries its own bound co-signature is still accepted below, and
  -- is checked there, so the digest comparison stays the one definition of "for this
  -- command".
  if new.kind = 'reset_device' and (new.payload -> 'parent_cosignature') is null then
    if public.pd_take_action_challenge(
         new.family_id, 'reset_device',
         encode(extensions.digest(new.device_id::text, 'sha256'), 'hex')) is not null then
      return new;
    end if;
    raise exception using errcode = 'PT403', message = 'PARENT_COSIGNATURE_REQUIRED',
      detail = 'this household is in split custody: co-sign the reset with a parent key first';
  end if;

  v_cosign := new.payload -> 'parent_cosignature';
  if v_cosign is null or jsonb_typeof(v_cosign) <> 'object' then
    raise exception using errcode = 'PT403', message = 'PARENT_COSIGNATURE_REQUIRED',
      detail = 'this household is in split custody: both parents must sign this command';
  end if;

  -- The co-signature must name an active key of this household.
  if not exists (select 1 from public.family_parent_keys k
                  where k.family_id = new.family_id
                    and k.key_fingerprint = coalesce(v_cosign ->> 'parent_key_id', '')
                    and k.scheme = coalesce(v_cosign ->> 'scheme', '')
                    and k.status = 'active') then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'that is not an active custody key of this household';
  end if;

  -- ... and it must be over *this* authorization: the challenge is
  -- base64url(sha256(canonical)) and the payload carries sha256(canonical) in hex.
  v_challenge_hex := encode(public.pd_b64url_bytes(v_cosign ->> 'challenge_b64url'), 'hex');
  if v_challenge_hex is null or v_challenge_hex <> coalesce(new.payload ->> 'sha256', '') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'the co-signature was made for a different command';
  end if;

  return new;
end;
$$;

drop trigger if exists commands_require_cosign on public.commands;
create trigger commands_require_cosign
  before insert on public.commands
  for each row execute function public.pd_command_requires_cosign();

alter table public.commands enable always trigger commands_require_cosign;
