# #505 Catalog 전환과 독립 Search의 연속성

2026-12-04, `8091f85`의 Auction·Catalog·Search Boot JAR와 별도 Compose 프로젝트 `bidflow-505-search`에서 실행했다. Search의 HTTP 포트는 28081, 공개 Auction은 28083, OpenSearch는 29200이었다.

| 단계 | 확인 결과 |
| --- | --- |
| 이관 기준점 | 레거시 경매의 공개 문서 `searchVersion=1`이 사진 이관 후에도 유지됐다. 유한 후보와 상시 Search의 문서 전체 및 외부 버전(`2`)이 일치했다. |
| Search 중단 | 동일 공개 검색 URL은 `503 SEARCH_UNAVAILABLE`, 경매 상세는 `200`. 직접 입찰 `202` 이후 거래 원장의 현재가는 12,000원이 됐고 정지한 검색 문서는 버전 `1` 그대로였다. |
| 동일 그룹 재시작 | 문서는 버전 `2`(외부 `3`)와 12,000원으로 수렴했다. 공개 검색도 같은 가격을 반환했다. |
| 마감 | 기존 경매는 `ENDED`, 낙찰 원장 1건이었다. 검색 문서는 버전 `3`(외부 `4`) 및 `searchable=false`였고 공개 검색에서 빠졌다. |
| 신규 Catalog 등록 | 분리 모드에서 `202 → CREATED`로 수렴한 신규 상품이 같은 공개 검색 URL에 버전 `1`로 나타났다. 기존 종료 상품은 계속 비노출이었다. |

Auction DB의 최종 상품별 버전은 `1,3`, 레거시 등록·승인 입찰·낙찰 결과는 각각 1건이었다. 상시 그룹의 두 데이터 파티션은 끝 오프셋과 커밋 오프셋이 각각 `1=1`, `3=3`이었다. 나머지는 끝 오프셋이 0인 빈 파티션이라 커밋·lag가 `-`였다. 최초 자동 집계가 빈 파티션에도 숫자 lag를 요구해 종료 코드 1을 냈다. 저장한 같은 실행의 출력을 다시 판정해 **4개 레코드의 미처리 없음**을 확인했다. 거래·검색 실험은 재실행하지 않았고 컨테이너와 볼륨을 정리했다.

## 재현 절차

1. 새 격리 Compose 프로젝트에서 PostgreSQL·Kafka·Redis·SeaweedFS·OpenSearch를 실행한다. [DB 역할 리허설](../../infra/local/catalog-db/README.md)과 [Kafka 준비 절차](issue-477-catalog-kafka-convergence.md#재현-절차)를 따른다. Search는 PostgreSQL과 연결하지 않고 `KAFKA_BOOTSTRAP_SERVERS`, `BIDFLOW_SEARCH_ENDPOINT`만 설정한다. 공개 검색은 Auction의 `BIDFLOW_SEARCH_ROUTE=candidate`로 Search 프로세스에 보내고, Auction의 `BIDFLOW_SEARCH_LEGACY_CONSUMER_ENABLED=false`로 구 색인 소비를 끈다.
2. 격리 Auction의 E2E 시계를 실제 시각의 한 시간 전으로 지정한 뒤 사진 있는 레거시 상품을 등록한다. 사진 전환은 [#504 절차](../../infra/local/catalog-db/README.md#사진-읽기-전환-504)대로 한다. 등록을 `PAUSED`로 멈추고, 고정 테스트 시각은 경매 시작 전으로 유지하며 외부 요청 없이 Outbox를 비운 뒤 기준점을 만든다.
3. Search Boot JAR를 `local-candidate` **없이** 기동한다. 새 격리 브로커의 전체 이력에서 `search-service-v1` 그룹이 반영한 문서와, 기존 `exportSearchSnapshot → importSearchCandidate → replaySearchCandidate init`로 만든 독립 후보의 문서·외부 버전을 대조한다. 후보는 대조용이므로 공개 라우팅이나 상시 소비에 쓰지 않는다.
4. Search 프로세스만 멈춘다. 같은 공개 검색 URL은 `503`, 경매 상세는 `200`이어야 한다. E2E 시각을 시작 직후로 옮겨 직접 입찰을 접수하고 Auction의 확정 현재가와 정지한 기존 검색 문서를 대조한다. 같은 인덱스·그룹으로 Search를 다시 시작해 최신 버전까지 따라잡는지 확인한다.
5. E2E 시각을 마감 이후로 옮겨 종료 결과와 검색의 비노출 문서를 확인한다. 이후 제어 시계를 끄고 [#502 분리 등록 모드](../../infra/local/catalog-db/README.md#분리-등록-리허설-502)로 새 상품을 접수한다. 같은 공개 검색 URL에서 기존 종료 상품은 숨겨지고, 새 Catalog 상품은 경매 생성 이후 나타나는지 확인한다. DB의 원장·검색 버전과 상시 Kafka 그룹의 지연을 대조한다.

## 검증 한계

상시 소비자는 생성 시점부터 이력이 보존된 격리 브로커로 시작했다. 유한 후보 색인은 상시 소비로 승격하지 않았다. 이 검증은 Kafka 보존 기간 밖으로 사라진 이력을 상시 그룹에서 복원하는 절차, AWS, 성능, 실서비스 트래픽 전환을 증명하지 않는다.
