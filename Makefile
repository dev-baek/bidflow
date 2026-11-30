COMPOSE = docker compose --env-file .env.example -f infra/local/compose.yaml
.DEFAULT_GOAL := help

.PHONY: help setup test test-backend test-web test-scripts build verify verify-integration
help setup test test-backend test-web test-scripts build verify verify-integration:
	sh scripts/verify.sh $@

.PHONY: local-up local-up-search local-up-search-service local-down local-reset local-topics local-search-index load-focused load-distributed failure-redis-stop failure-redis-start failure-opensearch-stop failure-opensearch-start consumer-lag
local-up:
	$(COMPOSE) up -d --wait postgres kafka redis object-storage
	BIDFLOW_EXPECTED_SERVICES=postgres,kafka,redis,object-storage sh scripts/check-local-health.sh
	sh scripts/provision-kafka-topics.sh

local-up-search:
	$(COMPOSE) --profile search up -d --wait
	BIDFLOW_EXPECTED_SERVICES=postgres,kafka,redis,object-storage,opensearch sh scripts/check-local-health.sh
	sh scripts/provision-kafka-topics.sh
	sh scripts/provision-opensearch-index.sh

local-up-search-service:
	$(COMPOSE) --profile search up -d --wait kafka opensearch
	sh scripts/provision-kafka-topics.sh
	$(COMPOSE) --profile search --profile search-service up -d --build --wait search-service

local-topics:
	sh scripts/provision-kafka-topics.sh

local-search-index:
	sh scripts/provision-opensearch-index.sh

load-focused:
	BIDFLOW_LOAD_SCENARIO=focused sh scripts/run-k6-bid-load.sh

load-distributed:
	BIDFLOW_LOAD_SCENARIO=distributed sh scripts/run-k6-bid-load.sh

failure-redis-stop:
	BIDFLOW_FAILURE_TARGET=redis BIDFLOW_FAILURE_ACTION=stop sh scripts/inject-local-failure.sh

failure-redis-start:
	BIDFLOW_FAILURE_TARGET=redis BIDFLOW_FAILURE_ACTION=start sh scripts/inject-local-failure.sh

failure-opensearch-stop:
	BIDFLOW_FAILURE_TARGET=opensearch BIDFLOW_FAILURE_ACTION=stop sh scripts/inject-local-failure.sh

failure-opensearch-start:
	BIDFLOW_FAILURE_TARGET=opensearch BIDFLOW_FAILURE_ACTION=start sh scripts/inject-local-failure.sh

consumer-lag:
	sh scripts/check-kafka-consumer-lag.sh

local-down:
	$(COMPOSE) --profile search --profile search-service down

local-reset:
	sh scripts/reset-local-services.sh
