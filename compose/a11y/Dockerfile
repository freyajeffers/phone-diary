FROM node:22-bookworm-slim@sha256:c88745c2d38bc82ba20d2bdfdb18423b1d2b8968dbcfc6dbae140044ed14b31e

ENV NODE_ENV=development \
    PUPPETEER_SKIP_DOWNLOAD=1 \
    PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1

RUN apt-get update \
    && apt-get install --no-install-recommends --yes chromium ca-certificates \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app/portal
COPY portal/package.json portal/package-lock.json ./
RUN npm ci --ignore-scripts
COPY portal/src ./src
COPY portal/test ./test
COPY portal/public ./public
COPY tools/verify-standalone/verify.html /app/tools/verify-standalone/verify.html
# Portal custody rendering imports this pure, dependency-free shared operation-SAS module.
COPY supabase/functions/sign-policy/operation-sas.mjs /app/supabase/functions/sign-policy/operation-sas.mjs

CMD ["node", "test/a11y/compose-server.mjs"]
