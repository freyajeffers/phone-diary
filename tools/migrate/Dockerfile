FROM pgvector/pgvector:pg17

# The SQL suite uses pgTAP and the migrations use pgvector. Keep both in the
# hermetic fallback image instead of relying on host PostgreSQL extensions.
RUN apt-get update \
    && apt-get install -y --no-install-recommends postgresql-17-pgtap \
    && rm -rf /var/lib/apt/lists/*