#!/usr/bin/env bash
# Builds (unless E2E_SKIP_BUILD=1) and starts the e2e stack — backend jar on :18081 and the Vite
# preview on :5191 — runs the Playwright suite, then tears everything down.
#
# Prerequisites: Postgres, Redis and RabbitMQ reachable (`docker compose up -d` at the repo root).
#
# Environment (defaults suit the Coder dev workspace, where infra is on host.docker.internal):
#   E2E_INFRA_HOST   host of Postgres/Redis/RabbitMQ         (host.docker.internal)
#   E2E_DB_NAME      database to use                         (collections_e2e)
#   E2E_PG_CONTAINER if set and E2E_CREATE_DB=1, the database is created via docker exec
#                    in that container and dropped again at the end
#   E2E_SKIP_BUILD   1 = reuse existing jar and frontend/dist
# Extra arguments are passed to `playwright test`.
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
E2E="$ROOT/e2e"
RUN="$E2E/.run"
INFRA_HOST="${E2E_INFRA_HOST:-host.docker.internal}"
DB_NAME="${E2E_DB_NAME:-collections_e2e}"
BACKEND_PORT=18081
PREVIEW_PORT=5191
PG_CONTAINER="${E2E_PG_CONTAINER:-}"
CREATE_DB="${E2E_CREATE_DB:-0}"

mkdir -p "$RUN"
PIDS=()
cleanup() {
  for pid in "${PIDS[@]}"; do kill "$pid" 2>/dev/null; done
  for pid in "${PIDS[@]}"; do wait "$pid" 2>/dev/null; done
  if [ "$CREATE_DB" = 1 ] && [ -n "$PG_CONTAINER" ]; then
    docker exec "$PG_CONTAINER" psql -U collections -d postgres -c "DROP DATABASE IF EXISTS $DB_NAME WITH (FORCE)" >/dev/null
  fi
}
trap cleanup EXIT INT TERM

if [ "$CREATE_DB" = 1 ] && [ -n "$PG_CONTAINER" ]; then
  docker exec "$PG_CONTAINER" psql -U collections -d postgres -c "DROP DATABASE IF EXISTS $DB_NAME WITH (FORCE)" >/dev/null
  docker exec "$PG_CONTAINER" psql -U collections -d postgres -c "CREATE DATABASE $DB_NAME" >/dev/null || exit 1
fi

if [ "${E2E_SKIP_BUILD:-0}" != 1 ]; then
  (cd "$ROOT/backend" && ./gradlew bootJar --no-daemon -q) || exit 1
  (cd "$ROOT/frontend" && npm ci && npm run build) || exit 1
fi
JAR="$(ls "$ROOT"/backend/build/libs/*.jar | grep -v plain | head -n1)"

# No profile, no vision endpoints and no API keys: nothing can call a paid or external AI API.
JWT_SECRET="$(head -c 48 /dev/urandom | base64 | tr -d '\n=+/')" \
DB_HOST="$INFRA_HOST" DB_NAME="$DB_NAME" REDIS_HOST="$INFRA_HOST" REDIS_PORT="${E2E_REDIS_PORT:-6380}" RABBITMQ_HOST="$INFRA_HOST" \
CORS_ALLOWED_ORIGINS="http://localhost:$PREVIEW_PORT,http://127.0.0.1:$PREVIEW_PORT" \
GEMINI_API_KEY="" ANTHROPIC_API_KEY="" \
  java -jar "$JAR" --server.port=$BACKEND_PORT >"$RUN/backend.log" 2>&1 &
PIDS+=($!)

(cd "$ROOT/frontend" && exec node node_modules/vite/bin/vite.js preview --config "$E2E/vite.preview.config.mjs") >"$RUN/preview.log" 2>&1 &
PIDS+=($!)

wait_for() { # url, seconds
  for _ in $(seq 1 "$2"); do curl -fsS "$1" >/dev/null 2>&1 && return 0; sleep 1; done
  echo "Timed out waiting for $1" >&2; tail -n 40 "$RUN"/*.log >&2; return 1
}
wait_for "http://127.0.0.1:$BACKEND_PORT/api/actuator/health" 120 || exit 1
wait_for "http://127.0.0.1:$PREVIEW_PORT/api/actuator/health" 30 || exit 1

cd "$E2E"
E2E_BASE_URL="http://127.0.0.1:$PREVIEW_PORT" npx playwright test "$@"
STATUS=$?

if grep -qiE "anthropic|generativelanguage|googleapis|api\.openai" "$RUN/backend.log"; then
  echo "WARNING: backend log mentions an external AI provider; inspect $RUN/backend.log" >&2
fi
exit $STATUS
