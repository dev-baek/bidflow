#!/bin/sh
set -eu
cd "$(dirname "$0")/.."

umask 077
work=$(mktemp -d "${TMPDIR:-/tmp}/bidflow-activity.XXXXXX")
export COMPOSE_PROJECT_NAME="bidflow-activity-$(date +%s)-$$"
export POSTGRES_PORT=16432 REDIS_PORT=16379 KAFKA_PORT=19092 OBJECT_STORAGE_PORT=18333 OPENSEARCH_PORT=19200
fixture_pid=
runtime_pid=
compose() { docker compose --env-file .env.example -f infra/local/compose.yaml --profile search "$@"; }
cleanup() {
  result=$?
  trap - EXIT INT TERM
  if [ -n "$runtime_pid" ]; then kill "$runtime_pid" 2>/dev/null || :; fi
  if [ -n "$fixture_pid" ]; then kill "$fixture_pid" 2>/dev/null || :; fi
  if [ -n "$runtime_pid" ]; then wait "$runtime_pid" 2>/dev/null || :; fi
  if [ -n "$fixture_pid" ]; then wait "$fixture_pid" 2>/dev/null || :; fi
  compose down --volumes >/dev/null 2>&1 || :
  for file in "$work/localhost.key" "$work/localhost.crt"; do
    if [ -f "$file" ]; then unlink "$file"; fi
  done
  if [ "$result" -ne 0 ]; then
    printf '%s\n' "Activity verification failed. Logs: $work" >&2
  fi
  exit "$result"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

compose up -d --wait postgres kafka redis object-storage opensearch
sh scripts/provision-kafka-topics.sh
BIDFLOW_OPENSEARCH_ENDPOINT=http://127.0.0.1:19200 sh scripts/provision-opensearch-index.sh
./backend/gradlew -p backend :runtime:bootJar
openssl req -x509 -newkey rsa:2048 -nodes -days 1 \
  -keyout "$work/localhost.key" -out "$work/localhost.crt" \
  -subj /CN=localhost -addext 'subjectAltName=DNS:localhost,IP:127.0.0.1' >"$work/tls.log" 2>&1

node apps/web/e2e-fixtures/activity-local.mjs "$work/localhost.crt" "$work/localhost.key" >"$work/fixture.log" 2>&1 &
fixture_pid=$!
for attempt in 1 2 3 4 5 6 7 8 9 10; do
  if curl -fsS http://127.0.0.1:18204/jwks >/dev/null 2>&1; then break; fi
  sleep 1
done
kill -0 "$fixture_pid"
curl -fsS http://127.0.0.1:18204/jwks >/dev/null

java_bin=java
if [ -n "${JAVA_HOME:-}" ]; then java_bin="$JAVA_HOME/bin/java"; fi
SPRING_PROFILES_ACTIVE=local,e2e \
  BIDFLOW_DATABASE_URL=jdbc:postgresql://127.0.0.1:16432/bidflow \
  BIDFLOW_REDIS_PORT=16379 BIDFLOW_KAFKA_BOOTSTRAP_SERVERS=localhost:19092 \
  BIDFLOW_STORAGE_ENDPOINT=http://127.0.0.1:18333 \
  BIDFLOW_OPENSEARCH_ENDPOINT=http://127.0.0.1:19200 \
  BIDFLOW_SEARCH_MODE=local BIDFLOW_SEARCH_ROUTE=legacy \
  BIDFLOW_REALTIME_ALLOWED_ORIGIN_PATTERNS=http://localhost:15700 \
  BIDFLOW_MEMBERS_REQUIRE_PROFILE=true AWS_EC2_METADATA_DISABLED=true \
  "$java_bin" -jar backend/services/auction/runtime/build/libs/runtime-0.0.1-SNAPSHOT.jar \
  --server.address=127.0.0.1 --server.port=18085 \
  --bidflow.cognito.issuer-uri=http://127.0.0.1:18204 --bidflow.cognito.client-id=browserTest \
  >"$work/runtime.log" 2>&1 &
runtime_pid=$!

attempt=0
until curl -fsS http://127.0.0.1:18085/actuator/health/readiness >/dev/null 2>&1; do
  kill -0 "$runtime_pid"
  attempt=$((attempt + 1))
  if [ "$attempt" -ge 60 ]; then exit 1; fi
  sleep 1
done
(
  cd apps/web
  BIDFLOW_ACTIVITY_E2E=1 npm exec -- playwright test --config playwright.activity.config.ts
)
