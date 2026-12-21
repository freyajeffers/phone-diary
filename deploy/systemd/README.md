# Embedding pass

`tools/embed-events.mjs` fills `event_embeddings` for events that do not have a
vector yet. Until it runs, an event is keyword-searchable but invisible to
`mode:semantic` — and that is silent, so it must be scheduled.

It is a **system** unit, not a user one (R12-SC-05): the script is root-owned, and the
process runs under `DynamicUser=` with `ProtectSystem=strict` and loopback-only egress. It
presents a `pd_embed_worker` token — a role that cannot bypass row level security, owns
nothing and holds no table privilege — rather than the service-role key it used to demand.

The token is a **systemd credential**, not an environment variable: the unit declares
`LoadCredentialEncrypted=embed-token:/etc/phone-diary/embed.cred`, systemd decrypts it into
a read-only tmpfs at `$CREDENTIALS_DIRECTORY`, and `/etc/phone-diary/embed.env` holds only
the non-secret configuration (URLs, model name). Mint and seal it in one step:

```sh
# The project's JWT secret, from the deployment host's own environment file — never chat.
sudo deploy/systemd/install-embed-worker.sh --dry-run   # what it would install
sudo deploy/systemd/install-embed-worker.sh             # install (idempotent)
sudo env SUPABASE_JWT_SECRET="$(…)" \
  node /usr/local/lib/phone-diary/ops/worker-token.mjs mint --role pd_embed_worker \
  | sudo systemd-creds encrypt --name=embed-token - /etc/phone-diary/embed.cred
sudo chown root:root /etc/phone-diary/embed.cred && sudo chmod 0600 /etc/phone-diary/embed.cred
sudo systemctl enable --now pd-embed.timer
```

`/etc/phone-diary/embed.cred` is written once and never overwritten by a re-run: it holds
the deployed token, which an install script cannot mint (that needs the project's JWT
secret). `systemd-creds encrypt` seals it to this host, so a copy of the file is not a copy
of the credential. On a host with no TPM2 and no `/var/lib/systemd/credential.secret`, the
installer writes the unit with `LoadCredential=` instead (plaintext credential, mode 0600)
and says so; the worker still gets it through the credentials directory rather than its
environment. A wrong-role token is refused by name at start, including the service-role
key.

Run one pass and read what it did before leaving the timer on:

```sh
sudo systemctl start pd-embed.service
journalctl -u pd-embed.service -n 20   # "embedded N/M" or "nothing to embed"
```

The database side is a sandbox, not just a narrow key: `pd_embed_worker` is `NOBYPASSRLS`,
a member of nothing, owns nothing and holds no table privilege (migration
`20261221100000_s0_5a1_embed_role_sandbox.sql`, pgTAP `84_embed_role_sandbox.sql`).

Two things worth keeping:

- `IPAddressAllow=localhost` / `IPAddressDeny=any`: the embedding model is on this host, and
  this unit is one place where "no third party" is enforced by the cgroup rather than
  promised by the script.
- `DynamicUser=yes` with no writable path: the worker cannot edit the code it runs, and there
  is no user account to keep, expire or audit.

The old user unit (`cp deploy/systemd/pd-embed.* ~/.config/systemd/user/`) is no longer the
deployment: `systemctl --user disable --now pd-embed.timer` and remove the copies before
installing this one, or two timers will embed the same rows.

# SLO watchdog

`phone-diary-alerts.timer` runs `tools/ops/alerts.mjs` every 60 s: it scrapes the portal's
loopback `/metrics`, reads the backup sentinel and the backend's job/alert tables with the
service-role key, and sends a page over ntfy (TLS SMTP as the fallback). It writes
`/var/lib/phone-diary/ops-status.json`, which `/metrics` serves, so the portal itself never
holds the service-role key.

```sh
sudo install -D -m 0755 tools/ops/alerts.mjs tools/ops/slo.mjs tools/ops/transport.mjs \
  -t /usr/local/lib/phone-diary/ops/
sudo install -m 0755 tools/ops/alerts.mjs /usr/local/bin/pd-alerts.mjs
sudo install -m 0644 deploy/systemd/phone-diary-alerts.{service,timer} /etc/systemd/system/

sudo install -d -m 0750 -o phone-diary -g phone-diary /var/lib/phone-diary
umask 077
sudo tee /etc/phone-diary/alerts.env >/dev/null <<ENV
PD_SUPABASE_URL=https://<project>.supabase.co
PD_SERVICE_ROLE_KEY=...
PD_PORTAL_BASE=http://127.0.0.1:8090
PD_NTFY_URL=https://ntfy.sh
PD_NTFY_TOPIC=phone-diary-<random>
PD_NTFY_TOKEN=...
# Fallback, used when ntfy fails or is unconfigured. Implicit TLS (465).
PD_SMTP_HOST=smtp.example.net
PD_SMTP_USER=alerts@example.net
PD_SMTP_PASS=...
PD_SMTP_FROM=alerts@example.net
PD_ALERT_EMAIL=operator@example.net
ENV

sudo systemctl daemon-reload
sudo systemctl enable --now phone-diary-alerts.timer
systemctl list-timers phone-diary-alerts.timer
node /usr/local/bin/pd-alerts.mjs --dry-run     # what the next tick would conclude
```

The unit carries `ConditionPathExists=/etc/phone-diary/alerts.env`: an unconfigured host
does not fail every minute. `--dry-run` evaluates and prints without writing a snapshot or
sending anything; `--simulate key=value` is how the drills in
[docs/14-incident-runbooks.md](../../docs/14-incident-runbooks.md) reproduce an outage.

```sh
# journald cap: 200 MB / 14 days, the budget the plan states
sudo install -D -m 0644 deploy/journald/50-phone-diary-caps.conf \
  /etc/systemd/journald.conf.d/50-phone-diary-caps.conf
sudo systemctl restart systemd-journald
journalctl --disk-usage
```

One thing the watchdog cannot tell you: that it has stopped. If
`phone_diary_ops_age_seconds` on `/metrics` grows past a few minutes, the timer is dead —
check `systemctl list-timers` before trusting an absence of alerts.

# Push flush

`tools/push/flush.sh` asks `notify-push` to wake the phones that have a command waiting —
the one-minute tick that used to be a `pg_cron` job calling `pg_net` with a service-role key
read out of Vault. That key is gone (KB-S0-1A3): a credential that bypasses every policy in
the schema does not belong in a table inside it. The host holds a secret that opens exactly
one endpoint, and that endpoint can only send a content-free "sync now".

```sh
mkdir -p ~/.config/phone-diary
umask 077
cat > ~/.config/phone-diary/flush.env <<ENV
PD_SUPABASE_URL=https://<project>.supabase.co
NOTIFY_PUSH_WEBHOOK_SECRET=...
ENV

cp deploy/systemd/pd-flush.{service,timer} ~/.config/systemd/user/
systemctl --user daemon-reload
systemctl --user enable --now pd-flush.timer
```

The same value must be set on the function side (`supabase secrets set
NOTIFY_PUSH_WEBHOOK_SECRET=...`); `notify-push` accepts it alongside the platform's own
service key, so a scheduled invocation from inside Supabase keeps working.

If the timer's secret is unset, the script exits non-zero with a sentence rather than calling
the endpoint unauthenticated — a push that silently stops is a household that stops getting
its commands promptly, which nobody notices.
