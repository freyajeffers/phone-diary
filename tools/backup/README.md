# Encrypted backups, the vault, and the restore drill

Three scripts, one contract: everything needed to rebuild this deployment is
encrypted off-host, and the rebuild is exercised rather than assumed.

| Script | Writes | Runs |
| :-- | :-- | :-- |
| `run-backup.sh` | `pd-<stamp>.dump.age` — the database, custom-format, age-encrypted, mode 0600 | nightly, `pd-backup.timer` |
| `backup-secrets.sh` | `pd-keys-<stamp>.tar.age` — the operator's vault directory: policy-signing key, break-glass KEK, deletion-receipt key | nightly, after the dump |
| `verify-restore.sh` | nothing | after the first backup, then whenever |
| `dr-drill.sh` | nothing | quarterly, and before any migration that touches many rows |

`verify-restore.sh` proves the dump restores with matching counts.
`dr-drill.sh` proves the *deployment* recovers — chain, RLS, keys, portal — and
fails when it takes longer than the recovery objective.

## How the drill verifies an artifact

`verify-restore.sh` reads the artifact exactly once. Its bytes are teed into a
parallel `sha256sum` while the same stream feeds `age -d | pg_restore`, so the
digest is taken over the bytes that were actually restored: a flipped byte, a
truncation or a short read fails the drill instead of restoring a different
database. Nothing is buffered and nothing is written to disk in plaintext, so
memory is flat regardless of how large the diary has grown.

The digest it compares against is the one the backup recorded, in order of
preference: the `.sha256` sidecar beside the artifact, the `.manifest.json`
shipped with it, or `/var/lib/phone-diary/backup-status.json`. An artifact with
none of them is refused unless `PD_ALLOW_UNVERIFIED_ARTIFACT=1` says so out loud.

| Exit | Meaning |
| :-- | :-- |
| `0` | verified, restored, counts match |
| `1` | could not run, or decryption/restore/count comparison failed |
| `65` | SHA-256 mismatch: the artifact was corrupted or truncated after the backup (the message names it and both digests) |

`PD_RESTORE_DRY_STREAM=1 tools/backup/verify-restore.sh <artifact>` verifies the
digest and stops before starting a container — no docker, no age identity, no
restore. It is the cheap check to run on a workstation or in CI, and it is what
the fixture tests use.

No credentials, recipient, identity, or passphrase belong in Git.

## Install (production)

```sh
# One-time: dedicated account and owner-only directories
useradd --system --home-dir /nonexistent --shell /usr/sbin/nologin phone-diary
install -d -o phone-diary -g phone-diary -m 0700 /etc/phone-diary /var/backups/phone-diary
install -d -o root -g phone-diary -m 0750 /etc/phone-diary/vault
install -m 0750 tools/backup/run-backup.sh /usr/local/bin/run-backup.sh
install -m 0750 tools/backup/backup-secrets.sh /usr/local/bin/backup-secrets.sh
# verify-restore.sh sources integrity.sh from its own directory, so both go together.
install -m 0750 tools/backup/integrity.sh /usr/local/bin/integrity.sh
install -m 0750 tools/backup/verify-restore.sh /usr/local/bin/verify-restore.sh
install -m 0750 tools/backup/dr-drill.sh /usr/local/bin/dr-drill.sh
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
| `BACKUP_SECRETS_DIR` | the vault directory `backup-secrets.sh` archives |
| `PGHOST`, `PGPORT`, `PGUSER`, `PGDATABASE`, `PGPASSWORD` | database connection |
| `DB_CONTAINER` | optional: run `pg_dump`/`psql` inside this Docker container instead of on the host |
| `RESTORE_IMAGE` | optional: defaults to `public.ecr.aws/supabase/postgres:17.12.0.000` |
| `RESTORE_DB_USER` | optional: superuser used by `pg_restore`; detected (`supabase_admin` else `postgres`) when unset |
| `RTO_SECONDS` | optional: recovery objective for the drill, default 1800 |
| `DRILL_SECRETS_DIR` | optional: read the vault directly instead of decrypting the newest keys archive |
| `DRILL_PORTAL` | optional: `1` makes the drill boot the portal (needs `DRILL_SUPABASE_URL`, or `DRILL_START_API=1` to have the drill start PostgREST against the restored database) |
| `BACKUP_WORM_ENDPOINT` / `BACKUP_WORM_BUCKET` | optional: parent-owned S3/R2 bucket with Object Lock Compliance mode; setting the endpoint (or `BACKUP_WORM_LOCAL_DIR`) enables off-host shipping |
| `BACKUP_WORM_REGION` | optional: `auto` for R2, the real region for S3 |
| `BACKUP_WORM_ACCESS_KEY` / `BACKUP_WORM_SECRET_KEY` | write-only (`s3:PutObject` only) credentials for the WORM bucket |
| `BACKUP_WORM_LOCAL_DIR` | local mirror for tests / a parent's own mirror; not Object Lock |
| `BACKUP_WORM_PUT_SCRIPT` | optional: path to `worm_put.mjs`, default `/usr/local/lib/phone-diary/worm_put.mjs` |

When WORM shipping is configured, every successful backup uploads `backups/pd-<stamp>.dump.age`,
its `.sha256` sidecar and a `backups/pd-<stamp>.dump.age.manifest.json` carrying the aggregate
`family_chain` head digest (families, max seq, one zero-PII digest over every head) **before**
the 30-day local prune. A failed upload fails the run and leaves all local backups untouched.
The local `.sha256` sidecar is also written for `verify-restore.sh`. Install the helper beside
the script:

```sh
install -m 0640 tools/witness/worm_put.mjs /usr/local/lib/phone-diary/worm_put.mjs
```

If `BACKUP_DIR` differs from `/var/backups/phone-diary`, update `ReadWritePaths`
in the unit too — `ProtectSystem=strict` will otherwise block writes.

`age` and PostgreSQL client binaries must exist on the backup host. If the host
has no clients, set `DB_CONTAINER` to the database container; `age` is still
required on the host.

## The vault

The vault is a directory the database dump cannot contain, because none of it is
in the database:

| File (default name) | Why the restore needs it |
| :-- | :-- |
| `policy-signing.pem` (`DRILL_SIGNING_KEY`) | the Ed25519 private key; `signing_keys` holds only the public half, and a phone refuses a policy it cannot verify |
| `breakglass.kek` (`DRILL_BREAKGLASS_KEK_FILE`) | the passphrase behind `app.breakglass_kek`; without it the sealed seeds in `device_breakglass_keys` cannot be opened and offline lift stops working |
| `deletion-receipt.key` | the HMAC key behind `app.deletion_receipt_key`; without it a stored family-deletion receipt answers 503 |

An empty directory is refused rather than archived: "the backup succeeded" and
"the key was never there" must not be the same message. Archives are pruned
after a year, not after 30 days — a phone still accepts a key that was active
when it was built.

## The drill

```sh
# Validate configuration and read the plan; starts nothing.
tools/backup/dr-drill.sh --dry-run

# Rehearse the whole recovery.
sudo -u phone-diary /usr/local/bin/dr-drill.sh

# Include the portal boot and the RTO measurement. With DRILL_START_API=1 the
# drill stands PostgREST up in front of the restored database itself, so the
# portal can serve a page without the operator building a stack first.
DRILL_PORTAL=1 DRILL_START_API=1 sudo -u phone-diary /usr/local/bin/dr-drill.sh
```

Nothing is written to the production database, which is only ever read for the
count comparison and, when `DRILL_SECRETS_DIR` is set, not at all. The throwaway
container is removed on every path unless `DRILL_KEEP=1`, and a dry run never
invokes docker at all — `tools/backup/test_dr_drill.py` asserts that with a
docker that records being called.

The drill is a report you can act on when it fails:

| Stage | Failure means |
| :-- | :-- |
| `counts` | the artifact is not the night you think it is |
| `audit chain` | the restore is lossy, or the chain was broken before it |
| `row-level security` | a parent can see another family's phones — stop and fix before serving |
| `vault` | the offline key is not the key the phones pinned, or the KEK does not open the seeds |
| `portal` | the application cannot serve the recovered database |
| `verdict` | recovery took longer than `RTO_SECONDS` |
