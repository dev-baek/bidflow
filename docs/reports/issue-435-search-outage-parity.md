# [#435] 후보 Search 중단 중 거래와 복구 후 원본 대조

- 기준: #457 병합 후 `main`의 `f01c882`, 별도 로컬 Docker 프로젝트. PostgreSQL·Kafka·Redis·SeaweedFS·OpenSearch와 Auction `local,e2e`를 사용했다.
- 판정: 후보 재생 없이 거래가 끝났고, 재생 후 후보는 원본과 일치했다. **기존 검색은 Kafka 지연 0이어도 원본과 달랐고, 원본 재색인 후에만 일치했다.** 웹 라우팅 전환, 지속 구독, AWS는 검증하지 않았다.

## 거래 중단 여부

유찰 E2E 1건으로 만든 기존 상품 1개를 먼저 스냅샷에 담고 후보를 초기화했다. 그 뒤 후보 명령이 종료된 상태에서 Auction과 기존 검색만 유지하고, 기존 Playwright 거래 시나리오 5건을 한 워커로 실행했다. 후보 재시작 전까지 후보 문서 수는 1건이었다.

| 정지 구간 Playwright 시나리오 | 결과 |
| --- | --- |
| 입찰 없는 유찰 | 통과 |
| 자동 입찰, 마감 5분 연장, 낙찰 확정 후 추가 입찰 거절 | 통과 |
| WebSocket 연결 복구 및 현재가 갱신 | 통과 |
| 실제 사진 출품 → OpenSearch 검색 → 상세 → 입찰·결과 | 통과 |
| 직접 입찰 재시도·같은 키 요청 100회 및 후속 입찰 | 통과 |

읽기 전용 PostgreSQL 트랜잭션에서 원본은 상품·경매 9건(진행 1, 종료 8), 종료 원장은 낙찰 4·유찰 4였다. 입찰 원장 승인 8·거절 1과 요청 상태가 일치했고, 낙찰 결과의 최종가와 Auction 현재가 불일치는 0건이었다. 마지막 직접 입찰 경매는 승인 3건, 현재가 14,000원, 경매 기간 20분으로 연장되지 않았다. Outbox는 경매 종료 8·연장 1·검색 상태 25건 등을 발행했고 미발행은 0건이었다. 세 DLT 모두 끝 오프셋이 0이었다.

## 복구와 비교 오프셋

낙찰된 상품 하나의 공개 버전 1 이벤트를 이미 종료 이벤트가 발행된 뒤 같은 키로 두 번 보냈다. 직후 새 변경을 만들지 않고 파티션별 비교 시점을 확보했다. 다음 위치가 아래와 같았다.

| 파티션 | 초기 커밋 | 정지 구간 종료 시 로그 끝 | 구버전 중복 투입 후 비교점 | 복구 후 커밋 / 지연 |
| --- | ---: | ---: | ---: | ---: |
| 0 | 0 | 5 | 5 | 5 / 0 |
| 1 | 0 | 11 | 13 | 13 / 0 |
| 2 | 2 | 9 | 9 | 9 / 0 |

후보와 원본의 상품 ID 집합은 같았고(누락·추가 0), 노출은 1건이었다. 공개 상품의 제목·카테고리·경매 ID·현재가·상태·마감·사진 존재 여부를 대조했다. 비노출 상품은 노출 여부와 검색 버전을 대조했다. 후보의 상품별 검색 버전과 저장된 외부 버전(`searchVersion + 1`)도 모두 일치했다. 이미 종료된 상품은 구버전 이벤트를 다시 받아도 노출되지 않았다.

기존 색인도 9건이고 기존 소비 그룹 6개 파티션의 지연은 0이었지만, 진행 상품 1건의 상태와 현재가가 달랐다(기존 10,000원, 원본 14,000원). 기존 소비자는 일반 `BidAccepted`로 원본을 다시 색인하지 않는 것으로 설명된다. 격리 환경의 기존 색인을 원본으로 재색인한 뒤에는 차이가 0건이었고, 기존 검색 API에서 진행 상품의 현재가 14,000원을 확인했다. 대조 전후 원본 NDJSON이 바이트 단위로 같고 SHA-256·토픽 ID·파티션별 비교 오프셋도 바뀌지 않았다.

## 재현 절차

1. [로컬 Playwright 실행 기준](issue-099-playwright-e2e.md)에 따라 별도 Compose 프로젝트와 테스트 Clock이 있는 Auction·Vite를 준비한다. 이번 실행은 격리 포트 Kafka 19092, PostgreSQL 25432, Redis 16379, SeaweedFS 18333, OpenSearch 19200, Auction 18080을 사용했다. 기존 개발 환경은 사용하지 않는다.
2. 기준 브라우저 시나리오에서 `--grep '공개 유찰'`만 실행해 초기 상품을 만든다. 모든 Outbox가 발행된 뒤 아래 명령으로 후보를 준비한다. 첫 재생 명령이 끝난 다음에는 복구 시점까지 후보 명령을 실행하지 않는다.

```sh
snapshot_parent=$(mktemp -d)
./backend/gradlew -p backend :runtime:exportSearchSnapshot --args="19092 25432 $snapshot_parent/bootstrap"
./backend/gradlew -p backend :search-runtime:importSearchCandidate --args="19200 $snapshot_parent/bootstrap $snapshot_parent/candidate"
./backend/gradlew -p backend :search-runtime:replaySearchCandidate --args="init 19092 19200 $snapshot_parent/bootstrap $snapshot_parent/candidate"
```

3. 기존 `listing-registration.spec.ts`의 임시 사본에서 거래 시나리오의 `2030-01-01`만 과거 날짜 `2025-01-01`으로 바꾸고 `registerAuction()` 시작 시 `page.clock.setFixedTime(new Date("2025-01-01T12:00:00Z"))`을 적용했다. 이 변경은 앱의 UTC 입력 검증과 Replay의 미래 시각 검증 양쪽에 일관된 테스트 시간을 제공한다. 원본 테스트와 애플리케이션 코드는 바꾸지 않았다.

```sh
BIDFLOW_E2E_BASE_URL=http://localhost:5173 BIDFLOW_E2E_API_BASE_URL=http://127.0.0.1:18080 BIDFLOW_E2E_SEARCH=1 \
  npm --prefix apps/web run test:e2e -- search435-local.spec.ts --workers 1 --grep '공개 유찰|자동 입찰로 확정|WebSocket 연결을 복구|실제 사진으로 출품'
BIDFLOW_E2E_BASE_URL=http://localhost:5173 BIDFLOW_E2E_API_BASE_URL=http://127.0.0.1:18080 BIDFLOW_E2E_SEARCH=1 \
  npm --prefix apps/web run test:e2e -- search435-local.spec.ts --workers 1 --grep '직접 입찰 재시도는'
```

4. 쓰기 요청을 끝내고 원장과 Outbox를 읽기 전용으로 확인한다. 격리 Kafka에서만 구버전 메시지를 중복 투입하고, 비교용 원본 스냅샷을 만든 다음 재생한다. `kafka-consumer-groups.sh --describe --group bidflow-search-candidate-<UUID>`로 커밋과 비교 오프셋을 대조한다.

```sh
./backend/gradlew -p backend :runtime:exportSearchSnapshot --args="19092 25432 $snapshot_parent/before"
./backend/gradlew -p backend :search-runtime:replaySearchCandidate --args="resume 19092 19200 $snapshot_parent/bootstrap $snapshot_parent/candidate"
```

5. 후보 읽기 별칭과 `bidflow-products-read`를 각각 새로고침한 뒤 `_search?track_total_hits=true&version=true`의 상품 맵을 원본 NDJSON과 비교한다. 응답이 모든 행을 포함하고 샤드 실패가 없는지 먼저 확인한다. 시각의 UTC 소수점 자리 차이만 정규화하고, 기존 검색의 사진 경로는 존재 여부로만 비교한다. 차이가 있으면 격리 Auction의 `POST /api/internal/search/reindex?pageSize=100`으로 기존 색인을 갱신해 재대조한다. 원본 스냅샷을 한 번 더 읽어 SHA-256과 비교 오프셋이 유지됐는지 확인한다.

이 결과는 [#436 경로 전환·롤백](https://github.com/dev-baek/bidflow/issues/436)의 로컬 전제다. 롤백 시 기존 색인의 최신성이 검증되기 전까지는 기존 검색을 다시 활성화하지 않는다.
