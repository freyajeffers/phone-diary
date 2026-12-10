# Embedding pass

`tools/embed-events.mjs` fills `event_embeddings` for events that do not have a
vector yet. Until it runs, an event is keyword-searchable but invisible to
`mode:semantic` — and that is silent, so it must be scheduled.

```sh
mkdir -p ~/.config/phone-diary
umask 077
cat > ~/.config/phone-diary/embed.env <<ENV
PD_SUPABASE_URL=http://127.0.0.1:54321
SUPABASE_SERVICE_ROLE_KEY=...
PD_EMBED_URL=http://127.0.0.1:11434
PD_EMBED_MODEL=nomic-embed-text
ENV

cp deploy/systemd/pd-embed.{service,timer} ~/.config/systemd/user/
systemctl --user daemon-reload
systemctl --user enable --now pd-embed.timer
```

Two things worth keeping:

- `IPAddressAllow=localhost` / `IPAddressDeny=any`: the embedding model is on this
  host, and this unit is one place where "no third party" can be enforced rather
  than promised.
- The service role key is the reason this is a separate unit and not the portal:
  writing a vector is back-office work, and a client that can write one can forge
  ranking.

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

