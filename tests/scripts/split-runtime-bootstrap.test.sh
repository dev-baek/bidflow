#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/../.." && pwd)
scratch=$(mktemp -d)
trap 'rm -r -- "$scratch"' EXIT
template="$root/infra/terraform/modules/split_runtime/user-data.sh.tftpl"
export CHECKPOINT_DISABLE=1
export TRACE="$scratch/trace"

render() {
  local service=$1 repository=$1 managed=''
  [[ $service != auction ]] || repository=application
  case "$service" in
    auction) managed='BIDFLOW_CATALOG_AWS_IMAGES_BUCKET = "bidflow-verification-123456789012-images", BIDFLOW_CATALOG_AWS_ORIGIN = "https://catalog.example.test", BIDFLOW_COGNITO_CLIENT_ID = "synthetic-client", BIDFLOW_COGNITO_ISSUER_URI = "https://issuer.example.test", BIDFLOW_SEARCH_AWS_ORIGIN = "https://search.example.test", BIDFLOW_VERIFICATION_WEB_ORIGIN = "https://web.example.test"' ;;
    catalog) managed='BIDFLOW_CATALOG_AWS_AUCTION_ORIGIN = "https://auction.example.test", BIDFLOW_CATALOG_AWS_IMAGES_BUCKET = "bidflow-verification-123456789012-images"' ;;
    search) managed='BIDFLOW_SEARCH_AWS_ENDPOINT = "https://vpc-bidflow-verification-search-demo.ap-northeast-1.es.amazonaws.com"' ;;
  esac
  printf '%s\n' "base64encode(templatefile(\"$template\", { config_base64 = base64encode(jsonencode({
    service = \"$service\", image = \"123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/bidflow-verification-$repository@sha256:$(printf '%064d' 1)\",
    runtime_secret_arn = \"runtime-fixture\", database_secret_arn = \"db-fixture\",
    database_host = \"fixture.demo.ap-northeast-1.rds.amazonaws.com\", database_port = 5432,
    redis_secret_arn = \"redis-fixture\", redis_host = \"redis.example.cache.amazonaws.com\",
    runtime_env = { BIDFLOW_MSK_BOOTSTRAP_SERVERS = \"boot-a.kafka-serverless.ap-northeast-1.amazonaws.com:9098\", $managed }
  })) }))" | tr '\n' ' ' |
    "${TERRAFORM_BIN:-terraform}" -chdir="$scratch" console -no-color |
    jq -er '@base64d' | sed "s|/etc/bidflow|$scratch/bidflow|g" > "$scratch/boot.sh"
  bash -n "$scratch/boot.sh"
}

aws() {
  [[ -z ${AWS_PROFILE+x} && -z ${AWS_ACCESS_KEY_ID+x} && $AWS_SHARED_CREDENTIALS_FILE == /dev/null ]] || return 1
  case "$1:$2" in
    secretsmanager:get-secret-value)
      [[ $7 == --version-stage && $8 == AWSCURRENT ]] || return 1
      printf 'secret:%s\n' "$6" >> "$TRACE"
      case "$6" in
        runtime-fixture) printf '%s' "$RUNTIME_FIXTURE" ;;
        db-fixture) printf '%s' "$DB_FIXTURE" ;;
        redis-fixture) printf '%s' '{"redis_auth_token":"abcdefghijklmnopqrstuvwxyz123456"}' ;;
        *) return 1 ;;
      esac ;;
    ecr:get-login-password) printf '%s\n' fixture-token ;;
    *) return 1 ;;
  esac
}
docker() {
  if [[ $1 == login ]]; then
    read -r token
    [[ $token == fixture-token ]] || return 1
  fi
  printf 'docker:%s\n' "$*" >> "$TRACE"
}
export -f aws docker
export AWS_PROFILE=fixture-do-not-use AWS_ACCESS_KEY_ID=fixture-do-not-use
export RUNTIME_FIXTURE="BIDFLOW_CATALOG_AWS_REGISTRATION_PROOF=$(printf '%064d' 1)
BIDFLOW_CATALOG_AWS_RETIREMENT_PROOF=$(printf '%064d' 2)"

mkdir "$scratch/bidflow"
openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj '/CN=local-fixture' \
  -out "$scratch/bidflow/rds-ca.pem" -keyout "$scratch/ca.key" >/dev/null 2>&1
chmod 0644 "$scratch/bidflow/rds-ca.pem"

env_file="$scratch/bidflow/split-runtime/runtime.env"
for service in auction catalog search; do
  render "$service"
  : > "$TRACE"
  export DB_FIXTURE="{\"username\":\"bidflow_${service}_runtime\",\"password\":\"opaque-fixture\"}"
  bash "$scratch/boot.sh" > "$scratch/log" 2>&1
  grep -q '^docker:run ' "$TRACE"
  grep -Fxq 'SERVER_ADDRESS=0.0.0.0' "$env_file"
  [[ $(stat -f '%Lp' "$env_file" 2>/dev/null || stat -c '%a' "$env_file") == 600 ]]
  if [[ $service == search ]]; then
    if grep -Eq '^secret:|sslrootcert|--mount' "$TRACE" || grep -Eq 'DATABASE_|REDIS_|PROOF=' "$env_file"; then exit 1; fi
  else
    grep -Fxq 'secret:runtime-fixture' "$TRACE"
    grep -Fxq 'secret:db-fixture' "$TRACE"
    grep -Fxq 'SPRING_FLYWAY_ENABLED=false' "$env_file"
    db=bidflow; prefix=BIDFLOW
    if [[ $service == catalog ]]; then db=bidflow_catalog; prefix=BIDFLOW_CATALOG; fi
    grep -Fxq "${prefix}_DATABASE_URL=jdbc:postgresql://fixture.demo.ap-northeast-1.rds.amazonaws.com:5432/$db?sslmode=verify-full&sslrootcert=$scratch/bidflow/rds-ca.pem" "$env_file"
    grep -Fq 'type=bind' "$TRACE"
  fi
  if [[ $service == auction ]]; then grep -Fxq 'secret:redis-fixture' "$TRACE"; elif grep -Fxq 'secret:redis-fixture' "$TRACE"; then exit 1; fi
  if grep -Eq 'opaque-fixture|fixture-token' "$scratch/log"; then exit 1; fi
done

render catalog
export DB_FIXTURE='{"username":"bidflow_catalog_runtime","password":"opaque-fixture"}'
reject() {
  : > "$TRACE"
  if bash "$scratch/boot.sh" > "$scratch/log" 2>&1; then return 1; fi
  if grep -q '^docker:' "$TRACE" || grep -Eq 'opaque-fixture|fixture-token|never-log-me' "$scratch/log"; then return 1; fi
}
RUNTIME_FIXTURE="$RUNTIME_FIXTURE
AWS_PROFILE=never-log-me" reject
RUNTIME_FIXTURE="$RUNTIME_FIXTURE
BIDFLOW_CATALOG_AWS_REGISTRATION_PROOF=$(printf '%064d' 1)" reject
DB_FIXTURE='{"username":"root","password":"never-log-me"}' reject
DB_FIXTURE='{"username":"bidflow_catalog_runtime","password":"never-log-me\nUNSAFE=true"}' reject
DB_FIXTURE='{"username":"bidflow_catalog_runtime","password":"never-log-me","host":"app.example"}' reject
chmod 0600 "$scratch/bidflow/rds-ca.pem"
reject
mv "$scratch/bidflow/rds-ca.pem" "$scratch/ca.pem"
reject
printf 'Split bootstrap fixtures passed.\n'
