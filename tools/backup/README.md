# Encrypted database backups

`run-backup.sh` dumps the database in custom format with `pg_dump`, encrypts it
with `age`, writes it atomically with mode 0600, and prunes artifacts older than
30 days **only after** a new non-empty artifact exists. `verify-restore.sh`
decrypts the newest artifact into a throwaway Postgres container and compares
`families`/`devices`/`audit_log` row counts with the live source.

No credentials, recipient, or identity belong in Git.

## Install (production)

```sh
# One-time: dedicated account and an owner-only config file
useradd --system --home-dir /nonexistent --shell /usr/sbin/nologin phone-diary
install -d -o phone-diary -g phone-diary -m 0700 /etc/phone-diary /var/backups/phone-diary
install -m 0750 tools/backup/run-backup.sh /usr/local/bin/run-backup.sh
install -m 0750 tools/backup/verify-restore.sh /usr/local/bin/verify-restore.sh
install -m 0644 deploy/systemd/pd-backup.service deploy/systemd/pd-backup.timer /etc/systemd/system/
systemctl daemon-reload
systemctl enable --now pd-backup.timer
```

`/etc/phone-diary/backup.env` is created by the operator with mode 0600 and at
least these variables (values deliberately not shown):

| Variable | Purpose |
| :-- | :-- |
| `BACKUP_DIR` | Directory holding encrypted artifacts; must match `ReadWritePaths` in the unit |
| `BACKUP_AGE_PUBLIC_KEY` | age recipient used for encryption |
| `BACKUP_IDENTITY_FILE` | path to the age identity used by the restore drill |
| `PGHOST`, `PGPORT`, `PGUSER`, `PGDATABASE`, `PGPASSWORD` | database connection |
| `DB_CONTAINER` | optional: run `pg_dump`/`psql` inside this Docker container instead of on the host |
| `RESTORE_IMAGE` | optional: defaults to `public.ecr.aws/supabase/postgres:17.12.0.000` |
| `RESTORE_DB_USER` | optional: superuser used by `pg_restore`; defaults to `supabase_admin` for the Supabase image |

If `BACKUP_DIR` differs from `/var/backups/phone-diary`, update `ReadWritePaths`
in the unit too — `ProtectSystem=strict` will otherwise block writes.

`age` and PostgreSQL client binaries must exist on the backup host. If the host
has no clients, set `DB_CONTAINER` to the database container; `age` is still
required on the host.

## Restore drill

```sh
/etc/phone-diary/backup.env  # supplies BACKUP_IDENTITY_FILE
sudo -u phone-diary /usr/local/bin/verify-restore.sh
```

Nothing is written to the production database. The throwaway container is
removed even on failure. Run the drill after the first backup and regularly
thereafter: an untested backup is not a backup.
