# The database the migration chain is proven on.
#
# Stock PostgreSQL 17 with the two extensions the chain genuinely needs:
#
#   pgvector  — event_embeddings and archived_device_events have vector/halfvec
#               columns; without it the chain stops at the search migration.
#   pgtap     — supabase/tests/*.sql is pgTAP, and the acceptance gate for every
#               migration is that the suite passes on a database built from the
#               migrations alone.
#
# Everything else the schema touches is optional by construction: pg_cron and
# pg_net are created inside guarded blocks that skip when the extension is not
# installed, and pgcrypto/pg_trgm ship with the server. That is what makes the
# same migrations runnable here and on a hosted platform.
#
# Pinned by tag rather than digest on purpose: the point is to follow the
# PostgreSQL minor that production runs, and the tag is where that is recorded.
FROM pgvector/pgvector:pg17

RUN apt-get update \
    && apt-get install -y --no-install-recommends postgresql-17-pgtap \
    && rm -rf /var/lib/apt/lists/*
