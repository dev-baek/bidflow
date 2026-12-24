#!/bin/sh
set -eu
runner_root=$(cd "$(dirname "$0")/.." && pwd)
cd "${BIDFLOW_SPLIT_E2E_TARGET_DIR:-$runner_root}"

recovery=0
trade=0
bid_regression=0
case "$#:$*" in
  0:) split=0 ;;
  1:--bid-regression) split=0; bid_regression=1 ;;
  1:--split-product-edit) split=1; export POSTGRES_DB=postgres ;;
  1:--split-revision-conflict) split=1; export POSTGRES_DB=postgres BIDFLOW_SPLIT_REVISION_CONFLICT=1 ;;
  1:--split-registration-recovery) split=1; recovery=1; export POSTGRES_DB=postgres ;;
  1:--split-trade) split=1; trade=1; export POSTGRES_DB=postgres ;;
  *) printf '%s\n' "Usage: $0 [--bid-regression | --split-product-edit | --split-registration-recovery | --split-trade | --split-revision-conflict]" >&2; exit 2 ;;
esac

report_dir=${BIDFLOW_SPLIT_E2E_REPORT_DIR:-}
if [ -n "$report_dir" ]; then
  case "${1:-}" in
    --split-product-edit) ;;
    *) printf '%s\n' 'A split E2E report requires --split-product-edit.' >&2; exit 2 ;;
  esac
  report_dir=$(cd "$report_dir" && pwd)
fi

umask 077
work=$(mktemp -d "${TMPDIR:-/tmp}/bidflow-activity.XXXXXX")
export COMPOSE_PROJECT_NAME="bidflow-activity-$(date +%s)-$$"
export POSTGRES_PORT=16432 REDIS_PORT=16379 KAFKA_PORT=19092 OBJECT_STORAGE_PORT=18333 OPENSEARCH_PORT=19200
fixture_pid=
runtime_pid=
catalog_pid=
search_pid=
browser_pid=
phase=infrastructure
compose() { docker compose --env-file .env.example -f infra/local/compose.yaml --profile search "$@"; }
cleanup() {
  result=$?
  trap - EXIT INT TERM
  for pid in "$runtime_pid" "$catalog_pid" "$search_pid" "$fixture_pid" "$browser_pid"; do
    if [ -n "$pid" ]; then kill "$pid" 2>/dev/null || :; fi
  done
  for pid in "$runtime_pid" "$catalog_pid" "$search_pid" "$fixture_pid" "$browser_pid"; do
    if [ -n "$pid" ]; then wait "$pid" 2>/dev/null || :; fi
  done
  cleanup_status=passed
  if ! compose down --volumes >/dev/null 2>&1; then
    cleanup_status=failed
    if [ -n "$report_dir" ]; then result=1; fi
  fi
  for file in "$work/localhost.key" "$work/localhost.crt"; do
    if [ -f "$file" ]; then unlink "$file"; fi
  done
  if [ -n "$report_dir" ]; then
    status=failed
    if [ "$result" -eq 0 ]; then status=passed; fi
    printf 'Result: %s\nLast phase: %s\nCompose cleanup: %s\n' \
      "$status" "$phase" "$cleanup_status" >"$report_dir/run.txt"
  fi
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
phase=build
if [ "$split" = 1 ]; then
  ./backend/gradlew -p backend :runtime:bootJar :search-runtime:bootJar
else
  BIDFLOW_OPENSEARCH_ENDPOINT=http://127.0.0.1:19200 sh scripts/provision-opensearch-index.sh
  ./backend/gradlew -p backend :runtime:bootJar
fi
phase=fixture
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
auction_profiles=local,e2e
search_route=legacy
legacy_consumer=true
flyway_enabled=true
clock_initial=2030-01-01T12:00:00Z
if [ "$split" = 1 ]; then
  . ./scripts/start-split-product-edit-fixture.sh
fi

start_auction() {
  SPRING_KAFKA_LISTENER_AUTO_STARTUP="$1" SPRING_PROFILES_ACTIVE="$auction_profiles" \
  BIDFLOW_DATABASE_URL=jdbc:postgresql://127.0.0.1:16432/bidflow \
  BIDFLOW_REDIS_PORT=16379 BIDFLOW_KAFKA_BOOTSTRAP_SERVERS=localhost:19092 \
  BIDFLOW_STORAGE_ENDPOINT=http://127.0.0.1:18333 \
  BIDFLOW_OPENSEARCH_ENDPOINT=http://127.0.0.1:19200 \
  BIDFLOW_SEARCH_MODE=local BIDFLOW_SEARCH_ROUTE="$search_route" BIDFLOW_SEARCH_CANDIDATE_PORT=18087 \
  BIDFLOW_SEARCH_LEGACY_CONSUMER_ENABLED="$legacy_consumer" SPRING_FLYWAY_ENABLED="$flyway_enabled" \
  BIDFLOW_REALTIME_ALLOWED_ORIGIN_PATTERNS=http://localhost:15700 \
  BIDFLOW_MEMBERS_REQUIRE_PROFILE=true AWS_EC2_METADATA_DISABLED=true \
  "$java_bin" -jar backend/services/auction/runtime/build/libs/runtime-0.0.1-SNAPSHOT.jar \
  --server.address=127.0.0.1 --server.port=18085 \
  --bidflow.catalog.registration-port=18086 --bidflow.catalog.images-port=18086 \
  --bidflow.e2e.clock-initial="$clock_initial" \
  --bidflow.cognito.issuer-uri=http://127.0.0.1:18204 --bidflow.cognito.client-id=browserTest \
  >"$work/$2.log" 2>&1 &
  runtime_pid=$!
}

wait_ready() {
  port=$1
  pid=$2
  attempt=0
  until curl -fsS "http://127.0.0.1:$port/actuator/health/readiness" >/dev/null 2>&1; do
    kill -0 "$pid"
    attempt=$((attempt + 1))
    if [ "$attempt" -ge 60 ]; then exit 1; fi
    sleep 1
  done
}
if [ "$recovery" = 1 ]; then
  start_auction false runtime
else
  start_auction true runtime
fi
phase=readiness
wait_ready 18085 "$runtime_pid"
if [ "$split" = 1 ]; then
  wait_ready 18086 "$catalog_pid"
  wait_ready 18087 "$search_pid"
  if [ "$trade" = 1 ]; then
    set -- --grep 'two accounts publish, bookmark, bid, and see only their own closing activity'
  else
    set -- --grep 'product details and photos across split services'
  fi
elif [ "$bid_regression" = 1 ]; then
  set -- --grep 'Cognito bid regression'
else
  set --
fi
run_browser() (
  cd apps/web
  export BIDFLOW_ACTIVITY_E2E=1 BIDFLOW_SPLIT_PRODUCT_EDIT="$((split - recovery - trade))"
  export BIDFLOW_BID_REGRESSION="$bid_regression"
  if [ -n "$report_dir" ]; then
    export BIDFLOW_SPLIT_E2E_REPORT_DIR="$report_dir"
    set -- "$@" --reporter "$runner_root/apps/web/e2e-fixtures/split-e2e-reporter.ts"
  fi
  exec node node_modules/@playwright/test/cli.js test --config playwright.activity.config.ts "$@"
)

if [ "$recovery" = 0 ]; then
  phase=browser
  run_browser "$@"
  if [ -n "$report_dir" ]; then test -s "$report_dir/browser.txt"; fi
  phase=completed
  exit
fi

wait_signal() {
  attempt=0
  until [ -f "$work/$1" ]; do
    kill -0 "$browser_pid" 2>/dev/null || return 1
    attempt=$((attempt + 1))
    if [ "$attempt" -ge 90 ]; then
      printf '%s\n' "Timed out waiting for browser signal: $1" >&2
      return 1
    fi
    sleep 1
  done
}
auction_count() {
  compose exec -T postgres psql -XAt -v ON_ERROR_STOP=1 -U bidflow -d bidflow \
    -c 'select count(*) from auction'
}
require_auction_count() {
  count=$(auction_count)
  if [ "$count" != "$1" ]; then
    printf '%s\n' "Expected $1 auctions in the isolated DB; found $count." >&2
    return 1
  fi
}

export BIDFLOW_SPLIT_RECOVERY_DIR="$work"
run_browser --grep 'seller recovers the same split registration' &
browser_pid=$!
wait_signal stop-auction
require_auction_count 0
kill "$runtime_pid"
wait "$runtime_pid" || :
runtime_pid=
wait_signal restart-auction
clock_initial=$(date -u +%Y-%m-%dT%H:%M:%SZ)
start_auction true runtime-restarted
wait_ready 18085 "$runtime_pid"
wait "$browser_pid"
browser_pid=
require_auction_count 1
