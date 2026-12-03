# [#465] 격리 로컬 검색 전환과 롤백

- 기준: #466이 병합된 `main`의 `5b344de`. 별도 Compose 프로젝트 `bidflow-465-ydfrtu`에서 PostgreSQL·Kafka·Redis·SeaweedFS·OpenSearch를 실행했다. 기존 개발 컨테이너와 AWS는 사용하지 않았다.
- 판정: 동일한 공개 검색 URL을 후보로 전환할 수 있었다. 후보 Search를 중지하면 이전 검색으로 자동 폴백하지 않았고, 기존 색인을 원본으로 재색인하고 일치 여부를 확인한 뒤에만 경로를 복구했다.

## 검사 범위

조회 URL은 모든 단계에서 `GET /api/v1/listings/search?q=cutover465&sort=PRICE_ASC&size=1`이었다. 테스트 상품이 두 건 이상이면 다음 페이지 커서를 실제로 발급받아 재사용했다. 상세와 입찰 API는 같은 Auction 주소를 사용했다.

| 단계 | 관측 결과 |
| --- | --- |
| 기존 경로 | 200 및 자체 커서로 두 번째 페이지 조회. 실제 이미지가 있는 상품 2개로 만든 후보 색인은 원본 2행과 일치. |
| 후보 전환 | 같은 URL에서 200 및 후보 커서 발급. 기존 커서는 400 `INVALID_SEARCH_QUERY`. |
| 후보 프로세스 중지 | 검색 503 `SEARCH_UNAVAILABLE`·자동 폴백 없음. 상세 200, 새 상품 등록 201, 직접 입찰 202 및 기존 상품의 상세 현재가 12,000원 확인. |
| 기존 소비 재개·검색 보류 | `unavailable`에서 검색 503 유지. Auction의 기존 검색 그룹을 재개하고 `reindex`로 원본 3행을 반영한 뒤 대조. |
| 기존 경로 복원 | 같은 URL에서 200, 후보 커서는 400, 기존 경로에서 새로 받은 커서로 다음 페이지 조회. |

후보 전환 중 실제 Kafka 그룹 구성원은 `search-projection`만 **0명**이었다. `realtime-projection`, `auction-finalization`, `bid-settlement`는 각각 1명이었다. 기존 검색 그룹의 지연은 `listing-event` 1건과 `bid-event` 1건이었고, `unavailable / true`에서 재개한 뒤 6개 파티션의 지연이 모두 0이 됐다. Outbox 미발행은 0건이었고, 3개 실패 토픽(DLT)의 9개 파티션 모두 끝 오프셋이 0이었다.

**지연이 0이어도 기존 색인의 현재가는 10,000원, 원본은 12,000원이었다.** 기존 검색 소비자는 마감 연장이 없는 일반 입찰로 색인을 갱신하지 않는다. 검색을 503으로 보류한 채 원본 3행을 재색인한 후 불일치가 0건이었다. 재색인 전후 원본 NDJSON과 매니페스트는 바이트 단위로 같았고, 복원한 공개 검색에서도 12,000원이 표시됐다.

## 재현 방법

1. 별도 Compose 프로젝트와 포트를 지정해 local Search 의존성을 시작한다. 아래 명령은 **이 검증 전용 프로젝트**를 생성한다.

```sh
export COMPOSE_PROJECT_NAME=bidflow-465-ydfrtu
export POSTGRES_PORT=26432 KAFKA_PORT=29095 REDIS_PORT=26379
export OBJECT_STORAGE_PORT=28333 OPENSEARCH_PORT=29200
docker compose --env-file /dev/null -f infra/local/compose.yaml --profile search up -d --wait
sh scripts/provision-kafka-topics.sh
BIDFLOW_OPENSEARCH_ENDPOINT=http://127.0.0.1:29200 sh scripts/provision-opensearch-index.sh
./backend/gradlew -p backend :runtime:bootJar :search-runtime:bootJar
```

2. 새 로컬 환경에서 Auction을 `local,e2e`로 시작한다. `POST /api/internal/e2e/clock`에 `{"instant":"2025-01-01T12:00:00Z"}`를 보내 검증 시간을 설정한다. 기존 [사진 fixture](../../apps/web/e2e-fixtures/auction-camera.jpg)를 presign PUT으로 업로드해 `cutover465 item 1`(시작가 10,000원), `cutover465 item 2`(20,000원)를 등록한다. 두 경매는 `2030-01-01T11:50:00Z` 시작, `2030-01-01T12:40:00Z` 마감으로 설정했다. Outbox 발행이 끝나면 기존 커서를 받고 후보를 준비한다.

```sh
export BIDFLOW_DATABASE_URL=jdbc:postgresql://127.0.0.1:26432/bidflow
export BIDFLOW_KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:29095 BIDFLOW_REDIS_PORT=26379
export BIDFLOW_STORAGE_ENDPOINT=http://127.0.0.1:28333
export BIDFLOW_OPENSEARCH_ENDPOINT=http://127.0.0.1:29200
export BIDFLOW_SEARCH_MODE=local BIDFLOW_SEARCH_CANDIDATE_PORT=28081
# Auction은 각 단계에서 이전 프로세스를 정상 종료하고 28080으로 재기동한다.
SPRING_PROFILES_ACTIVE=local,e2e BIDFLOW_SEARCH_ROUTE=legacy BIDFLOW_SEARCH_LEGACY_CONSUMER_ENABLED=true \
  java -jar backend/runtime/build/libs/runtime-0.0.1-SNAPSHOT.jar --server.address=127.0.0.1 --server.port=28080
```

```sh
artifact_dir=$(mktemp -d)
./backend/gradlew -p backend :runtime:exportSearchSnapshot --args="29095 26432 $artifact_dir/bootstrap"
./backend/gradlew -p backend :search-runtime:importSearchCandidate --args="29200 $artifact_dir/bootstrap $artifact_dir/candidate"
./backend/gradlew -p backend :search-runtime:replaySearchCandidate --args="init 29095 29200 $artifact_dir/bootstrap $artifact_dir/candidate"
SPRING_PROFILES_ACTIVE=local-candidate BIDFLOW_SEARCH_ENDPOINT=http://127.0.0.1:29200 \
  BIDFLOW_SEARCH_CANDIDATE_DIRECTORY="$artifact_dir/candidate" \
  java -jar backend/search-runtime/build/libs/search-runtime-0.0.1-SNAPSHOT.jar --server.port=28081
```

3. 준비 상태가 200이면 Auction을 `candidate / false`로 기동한다. 공개 URL과 후보 직접 응답을 비교하고 양쪽 커서의 동작을 확인한다. 후보 프로세스만 멈춘 후 동일 검색 URL의 503, 상세의 200을 확인한다. Auction 검증 시간을 `2030-01-01T11:55:00Z`로 옮기고 상품 1건 추가와 12,000원 직접 입찰이 반영되는지 확인한다. 초기 재생은 이 거래를 만들기 전에 끝냈다.
4. Auction을 `unavailable / true`로 기동한다. 쓰기를 멈추고 Outbox 미발행 0을 확인한다. `exportSearchSnapshot`으로 새 원본 스냅샷을 확보한다. 격리된 `POST /api/internal/search/reindex?pageSize=100`을 로컬 테스트 계정으로 실행한다. 기존 색인 `bidflow-products-read`의 전체 검색 결과를 원본과 대조한다.
5. 대조 시 샤드 실패 0을 먼저 확인한 뒤, 상품 ID 집합·경매 ID·제목·카테고리·노출 여부·현재가·상태·시작과 마감·사진 존재 여부를 비교한다. 후보의 경우 추가로 `searchVersion`과 외부 버전(`searchVersion + 1`)을 확인한다. 원본을 다시 내보내기 해 재색인 전후 NDJSON과 매니페스트가 같은지 확인한다. 검색 503을 마지막으로 확인한 후 `legacy / true`로 복귀해 후보 커서 400과 기존 경로 200을 확인한다.

```sh
docker compose --env-file /dev/null -f infra/local/compose.yaml exec -T kafka \
  /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server localhost:29092 --describe --state \
  --group search-projection --group realtime-projection --group auction-finalization --group bid-settlement
curl -sS -o /dev/null -w '%{http_code}\n' 'http://127.0.0.1:28080/api/v1/listings/search?q=cutover465&sort=PRICE_ASC&size=1'
curl -fsS -X POST -H 'X-Actor-Id: cutover-seller' 'http://127.0.0.1:28080/api/internal/search/reindex?pageSize=100'
```

이 검증은 짧은 로컬 전환·복구 실험이다. 후보는 최초 재생에서 확보한 Kafka 경계까지만 검증했다. 지속 구독, AWS 배포, 후보 장애 중 데이터 자동 전환은 검증하지 않았다.
