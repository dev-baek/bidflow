# Sourced by run-marketplace-activity-e2e.sh after creating its isolated Compose project.
unset AUCTION_OWNER_PASSWORD AUCTION_RUNTIME_PASSWORD CATALOG_OWNER_PASSWORD CATALOG_RUNTIME_PASSWORD
AUCTION_OWNER_PASSWORD=$(openssl rand -hex 24)
AUCTION_RUNTIME_PASSWORD=$(openssl rand -hex 24)
CATALOG_OWNER_PASSWORD=$(openssl rand -hex 24)
CATALOG_RUNTIME_PASSWORD=$(openssl rand -hex 24)
BIDFLOW_CATALOG_CUTOVER_SECRET=$(openssl rand -hex 32)
export BIDFLOW_CATALOG_CUTOVER_SECRET

for topic in auction-creation-command auction-creation-result auction-creation-command.DLT auction-creation-result.DLT; do
  compose exec -T kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:29092 \
    --create --if-not-exists --topic "$topic" --partitions 3 --replication-factor 1 --config retention.ms=604800000
done

(
  export AUCTION_OWNER_PASSWORD AUCTION_RUNTIME_PASSWORD CATALOG_OWNER_PASSWORD CATALOG_RUNTIME_PASSWORD
  compose exec -T -e AUCTION_OWNER_PASSWORD -e AUCTION_RUNTIME_PASSWORD \
    -e CATALOG_OWNER_PASSWORD -e CATALOG_RUNTIME_PASSWORD postgres \
    psql -X -U bidflow -d postgres < infra/local/catalog-db/bootstrap.sql
)

./backend/gradlew -q -p backend :catalog-runtime:printSplitActivityClasspath > "$work/catalog-classpath"
catalog_classpath=$(cat "$work/catalog-classpath")
fixture_class=com.bidflow.catalog.LocalSplitActivityFixture
AUCTION_OWNER_PASSWORD="$AUCTION_OWNER_PASSWORD" CATALOG_OWNER_PASSWORD="$CATALOG_OWNER_PASSWORD" \
  "$java_bin" -cp "$catalog_classpath" "$fixture_class" migrate > "$work/migrate.log" 2>&1
unset AUCTION_OWNER_PASSWORD CATALOG_OWNER_PASSWORD

{
  printf '%s\n' 'set role bidflow_auction_owner;'
  cat infra/local/catalog-db/grant-auction-runtime.sql
  printf '%s\n' \
    "update legacy_listing_write_gate set phase = 'PAUSED';" \
    "update legacy_listing_write_gate set phase = 'RETIRED';"
} | compose exec -T postgres psql -X -U bidflow -d bidflow
{
  printf '%s\n' 'set role bidflow_catalog_owner;'
  cat infra/local/catalog-db/grant-catalog-runtime.sql
} | compose exec -T postgres psql -X -U bidflow -d bidflow_catalog

SPRING_PROFILES_ACTIVE=local-catalog,catalog-creation,catalog-cutover SPRING_FLYWAY_ENABLED=false \
  BIDFLOW_CATALOG_DATABASE_URL=jdbc:postgresql://127.0.0.1:16432/bidflow_catalog \
  BIDFLOW_CATALOG_DATABASE_USER=bidflow_catalog_runtime BIDFLOW_CATALOG_DATABASE_PASSWORD="$CATALOG_RUNTIME_PASSWORD" \
  BIDFLOW_CATALOG_KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:19092 \
  BIDFLOW_CATALOG_STORAGE_ENDPOINT=http://127.0.0.1:18333 BIDFLOW_CATALOG_STORAGE_BUCKET=bidflow-images \
  "$java_bin" -cp "$catalog_classpath" "$fixture_class" --server.address=127.0.0.1 --server.port=18086 \
  --bidflow.catalog.auction-port=18085 > "$work/catalog.log" 2>&1 &
catalog_pid=$!

set --
if [ "$trade" = 1 ]; then
  start_seconds=$(( ($(date +%s) / 60 + 30) * 60 ))
  end_seconds=$((start_seconds + 20 * 60))
  export BIDFLOW_SPLIT_TRADE_START_MS=$((start_seconds * 1000))
  export BIDFLOW_SPLIT_TRADE_END_MS=$((end_seconds * 1000))
  # Before the close so a missing close event would leave the listing visible, within the event's future-skew allowance.
  search_clock=$(node -p "new Date(($end_seconds - 30) * 1000).toISOString()")
  set -- --spring.profiles.active=local-split-e2e --bidflow.search.e2e-clock="$search_clock"
fi
KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:19092 BIDFLOW_SEARCH_ENDPOINT=http://127.0.0.1:19200 \
  "$java_bin" -jar backend/services/search/runtime/build/libs/search-runtime-0.0.1-SNAPSHOT.jar \
  --server.address=127.0.0.1 --server.port=18087 "$@" > "$work/search.log" 2>&1 &
search_pid=$!

export BIDFLOW_DATABASE_USER=bidflow_auction_runtime BIDFLOW_DATABASE_PASSWORD="$AUCTION_RUNTIME_PASSWORD"
unset AUCTION_RUNTIME_PASSWORD CATALOG_RUNTIME_PASSWORD
auction_profiles=local,e2e,catalog-creation,catalog-cutover
search_route=candidate
legacy_consumer=false
flyway_enabled=false
clock_initial=$(date -u +%Y-%m-%dT%H:%M:%SZ)
