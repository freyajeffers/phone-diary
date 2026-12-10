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
