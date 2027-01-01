-- Managed Chromium domain allowlists and blocklists in device_owner.browser_policy.
begin;
create extension if not exists pgtap with schema extensions;
select extensions.plan(10);

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"browser_policy":{"enabled":true,"url_allowlist":["khanacademy.org","sub.school.edu"],"url_blocklist":["*","video.example.com"]}}}'::jsonb
  ),
  '[]'::jsonb,
  'valid domain allowlist and blocklist entries (including wildcard *) are accepted'
);

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"browser_policy":{"enabled":true,"url_allowlist":[],"url_blocklist":[]}}}'::jsonb
  ),
  '[]'::jsonb,
  'empty domain allowlist and blocklist arrays are accepted'
);

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"browser_policy":{"url_allowlist":"school.edu"}}}'::jsonb
  ) -> 0 ->> 'code',
  'NOT_ARRAY',
  'a non-array url_allowlist is rejected with NOT_ARRAY'
);

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"browser_policy":{"url_blocklist":{"domain":"video.example.com"}}}}'::jsonb
  ) -> 0 ->> 'code',
  'NOT_ARRAY',
  'a non-array url_blocklist is rejected with NOT_ARRAY'
);

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"browser_policy":{"url_allowlist":["https://school.edu"]}}}'::jsonb
  ) -> 0 ->> 'code',
  'INVALID_DOMAIN',
  'a URL with a scheme is rejected with INVALID_DOMAIN'
);

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"browser_policy":{"url_blocklist":["example.com/watch"]}}}'::jsonb
  ) -> 0 ->> 'code',
  'INVALID_DOMAIN',
  'a domain with a path is rejected with INVALID_DOMAIN'
);

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"browser_policy":{"url_blocklist":["192.168.1.1"]}}}'::jsonb
  ) -> 0 ->> 'code',
  'INVALID_DOMAIN',
  'a raw IPv4 address is rejected with INVALID_DOMAIN'
);

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"browser_policy":{"url_allowlist":[123]}}}'::jsonb
  ) -> 0 ->> 'code',
  'INVALID_DOMAIN',
  'a non-string domain entry is rejected with INVALID_DOMAIN'
);

select extensions.is(
  public.policy_device_owner_issues(
    jsonb_build_object(
      'device_owner',
      jsonb_build_object(
        'browser_policy',
        jsonb_build_object(
          'url_blocklist',
          (select jsonb_agg('site' || g || '.example.com') from generate_series(1, 101) as g)
        )
      )
    )
  ) -> 0 ->> 'code',
  'TOO_MANY',
  'a url_blocklist exceeding 100 entries is rejected with TOO_MANY'
);

select extensions.is(
  public.policy_device_owner_issues(
    jsonb_build_object(
      'device_owner',
      jsonb_build_object(
        'browser_policy',
        jsonb_build_object(
          'url_allowlist',
          (select jsonb_agg('site' || g || '.example.com') from generate_series(1, 100) as g)
        )
      )
    )
  ),
  '[]'::jsonb,
  'a url_allowlist with exactly 100 entries is accepted'
);

select * from extensions.finish();
rollback;
