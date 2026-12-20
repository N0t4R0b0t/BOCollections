# End-to-end tests (Playwright, web only)

Golden paths that need neither a camera nor AI: register, create a collection, add items
manually, find them in the catalogue with filters, open detail, collection settings, wishlist
add/remove, logout/login (theme and stored server URL survive logout).

Not covered (follow-up): the scan-session review/approve flow. It needs a seeded draft, which
needs a stub mode for vision/lookup in production code.

## Run locally

```bash
docker compose up -d                       # Postgres :5433, Redis :6380, RabbitMQ :5672
cd e2e && npm ci && npx playwright install --with-deps chromium
# Dev workspace example: infra on host.docker.internal, throwaway DB created and dropped for you
E2E_PG_CONTAINER=bocollections-postgres-1 E2E_CREATE_DB=1 bash scripts/run-local.sh
```

`scripts/run-local.sh` builds the jar and the frontend (skip with `E2E_SKIP_BUILD=1`), starts the
backend on :18081 with no Spring profile, a random `JWT_SECRET` and no vision endpoints or API
keys, starts `vite preview` on :5191 (proxying `/api`, see `vite.preview.config.mjs`), runs the
suite, and stops everything. Other options: `E2E_INFRA_HOST` (default `host.docker.internal`),
`E2E_DB_NAME` (default `collections_e2e`, never use your dev `collections` DB locally),
`E2E_REDIS_PORT`. Extra args go to `playwright test`. Logs land in `e2e/.run/`.

CI runs the same script in the `e2e` job (infra from `docker compose` on localhost) and uploads the
HTML report, traces and failure screenshots as the `e2e-report` artifact.

## Selector notes

Form `<label>`s are not associated with their inputs and the catalogue/collection `<select>`s have
no accessible name, so those tests locate fields by label-sibling structure (`formField`) or by
placeholder/option text. Adding `htmlFor`/`aria-label` in the frontend would let them use
`getByLabel`.
