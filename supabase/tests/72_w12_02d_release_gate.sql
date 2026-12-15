-- Phase 25B step 4: the parent-pinned release gate is a closed, checked shape (KB-W12-02D).
--
-- The phone refuses to install anything a latched household has not pinned, and it fails
-- closed on a gate it cannot read. That makes the publish-time validator the place a typo has
-- to be caught: a gate the validator let through but the phone could not honour would show a
-- parent a published pin while the phone quietly stopped updating — the worst of both
-- answers. So these assertions are about the codes the portal renders beside the field, and
-- about the two directions the shape can go wrong: too loose and too strict.
begin;
create extension if not exists pgtap with schema extensions;
select extensions.plan(17);

-- The gate the portal writes, exactly as the portal writes it.
select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"auto_update":{"enabled":true,"release_gate":{
      "mode":"parent_pinned",
      "allowed_apk_sha256":"abababababababababababababababababababababababababababababababab",
      "allowed_version_code":2026120801,
      "allowed_signer_sha256":"4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723",
      "expires_at":"2026-12-21T16:00:00Z"}}}}'::jsonb
  ), '[]'::jsonb, 'a complete parent_pinned gate is a valid document');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"auto_update":{"enabled":true,"release_gate":{
      "mode":"parent_pinned",
      "allowed_apk_sha256":"abababababababababababababababababababababababababababababababab",
      "allowed_version_code":2026120801,
      "allowed_signer_sha256":"4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723",
      "expires_at":"2026-12-21T16:00:00Z",
      "git_tag":"v0.28.0","rekor_log_index":148291044}}}}'::jsonb
  ), '[]'::jsonb, 'the optional provenance fields are accepted when they are the right shape');

-- Backward compatibility is the other half of "additive": every policy written before this
-- migration has to stay publishable, including the bare-boolean form.
select extensions.is(
  public.policy_device_owner_issues('{"device_owner":{"auto_update":true}}'::jsonb),
  '[]'::jsonb, 'a bare boolean auto_update carries no gate and is still valid');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"auto_update":{"enabled":true,"curated_pkgs":["com.jeffers.pantrycraft"]}}}'::jsonb
  ), '[]'::jsonb, 'an auto_update object without a gate is still valid');

-- A gate that is not an object at all.
select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"auto_update":{"release_gate":"parent_pinned"}}}'::jsonb
  ) -> 0 ->> 'code', 'NOT_OBJECT', 'a gate that is not an object is refused');

-- An unknown mode: a future shape is a new client, not a half-working typo.
select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"auto_update":{"release_gate":{"mode":"server_pinned","allowed_apk_sha256":"abababababababababababababababababababababababababababababababab","allowed_version_code":2026120801,"allowed_signer_sha256":"4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723","expires_at":"2026-12-21T16:00:00Z"}}}}'::jsonb
  ) -> 0 ->> 'code', 'UNKNOWN_RELEASE_GATE_MODE', 'a gate mode this build does not implement is refused');

-- Uppercase hex: the phone compares the digest as text, so an uppercase pin would never
-- match. Refusing it at publish time is the difference between a refusal a parent can see
-- and an update that never happens.
select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"auto_update":{"release_gate":{"mode":"parent_pinned","allowed_apk_sha256":"ABABABABABABABABABABABABABABABABABABABABABABABABABABABABABABABAB","allowed_version_code":2026120801,"allowed_signer_sha256":"4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723","expires_at":"2026-12-21T16:00:00Z"}}}}'::jsonb
  ) -> 0 ->> 'code', 'INVALID_SHA256', 'an uppercase APK digest is refused rather than published as a pin that cannot match');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"auto_update":{"release_gate":{"mode":"parent_pinned","allowed_apk_sha256":"abababababababababababababababababababababababababababababababab","allowed_version_code":2026120801,"allowed_signer_sha256":"not-a-digest","expires_at":"2026-12-21T16:00:00Z"}}}}'::jsonb
  ) -> 0 ->> 'code', 'INVALID_SHA256', 'a signer that is not a SHA-256 digest is refused');

-- The version code is the one field the platform bounds, and a zero or negative pin would
-- name a build no APK can have.
select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"auto_update":{"release_gate":{"mode":"parent_pinned","allowed_apk_sha256":"abababababababababababababababababababababababababababababababab","allowed_version_code":0,"allowed_signer_sha256":"4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723","expires_at":"2026-12-21T16:00:00Z"}}}}'::jsonb
  ) -> 0 ->> 'code', 'INVALID_VERSION_CODE', 'a zero version code is refused');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"auto_update":{"release_gate":{"mode":"parent_pinned","allowed_apk_sha256":"abababababababababababababababababababababababababababababababab","allowed_version_code":"2026120801","allowed_signer_sha256":"4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723","expires_at":"2026-12-21T16:00:00Z"}}}}'::jsonb
  ) -> 0 ->> 'code', 'INVALID_VERSION_CODE', 'a quoted version code is refused rather than coerced');

-- The expiry is what stops an old approval being replayed onto a build published later, and
-- the phone reads it with `Instant.parse`, so a local-time or sloppy stamp is a pin that
-- cannot be honoured.
select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"auto_update":{"release_gate":{"mode":"parent_pinned","allowed_apk_sha256":"abababababababababababababababababababababababababababababababab","allowed_version_code":2026120801,"allowed_signer_sha256":"4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723","expires_at":"2026-12-21 16:00:00"}}}}'::jsonb
  ) -> 0 ->> 'code', 'INVALID_TIMESTAMP', 'an expiry without a Z and a T is refused');

-- A field nobody reads is a parent believing she set something. `additionalProperties: false`
-- in the schema says the gate is closed, and this is the same rule at publish time.
select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"auto_update":{"release_gate":{"mode":"parent_pinned","allowed_apk_sha256":"abababababababababababababababababababababababababababababababab","allowed_version_code":2026120801,"allowed_signer_sha256":"4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723","expires_at":"2026-12-21T16:00:00Z","note":"trust me"}}}}'::jsonb
  ) -> 0 ->> 'code', 'UNKNOWN_PROPERTY', 'an unknown field inside the gate is refused');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"auto_update":{"release_gate":{"mode":"parent_pinned","allowed_apk_sha256":"abababababababababababababababababababababababababababababababab","allowed_version_code":2026120801,"allowed_signer_sha256":"4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723","expires_at":"2026-12-21T16:00:00Z","git_tag":"0.28.0"}}}}'::jsonb
  ) -> 0 ->> 'code', 'INVALID_GIT_TAG', 'a tag that is not v-prefixed semver is refused');

-- A missing required field is a refusal with a stable code, not a null that slips through.
select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"auto_update":{"release_gate":{"mode":"parent_pinned","allowed_version_code":2026120801,"allowed_signer_sha256":"4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723","expires_at":"2026-12-21T16:00:00Z"}}}}'::jsonb
  ) -> 0 ->> 'code', 'INVALID_SHA256', 'a gate without the APK digest is refused');

-- The block has to survive company: a gate alongside the guardrails and the camera switch
-- must not have disturbed what was validated before it, and every issue must be reported
-- rather than the first one only.
select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"auto_update":{"enabled":true,"release_gate":{"mode":"parent_pinned","allowed_apk_sha256":"abababababababababababababababababababababababababababababababab","allowed_version_code":2026120801,"allowed_signer_sha256":"4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723","expires_at":"2026-12-21T16:00:00Z"}},"camera":{"disabled_during_bedtime":true},"os_update":{"mode":"freeze"},"lock_debugging":true}}'::jsonb
  ), '[]'::jsonb, 'the gate composes with the camera switch, the guardrails and the locks');

select extensions.is(
  jsonb_array_length(
    public.policy_device_owner_issues(
      '{"device_owner":{"auto_update":{"release_gate":{"mode":"nope","allowed_apk_sha256":"x","allowed_version_code":0,"allowed_signer_sha256":"y","expires_at":"soon"}}}}'::jsonb
    )
  ), 5, 'a gate with five bad fields reports five issues, so the parent fixes them in one pass');

-- And the publish path actually asks: `rpc_validate_policy_v1` is what the portal calls, and
-- it reaches this function. Asserted structurally rather than by republishing a policy,
-- because the claim being made is about the wiring, and a redefinition of the RPC that
-- dropped the call is exactly the regression worth catching.
select extensions.ok(
  position(
    'policy_device_owner_issues' in
      pg_get_functiondef('public.rpc_validate_policy_v1(uuid, jsonb)'::regprocedure)
  ) > 0,
  'rpc_validate_policy_v1 asks the device-owner validator, so a bad gate is refused at publish'
);

select * from extensions.finish();
rollback;
