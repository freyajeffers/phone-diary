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
