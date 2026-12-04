# [#477] Catalog 접수에서 Auction 생성 결과까지

2026-12-04, 별도 Compose 프로젝트 `bidflow-477-flow`에서 PostgreSQL·Kafka·Redis·SeaweedFS와 두 서비스의 Boot JAR를 사용했다. 데이터베이스는 `bidflow`와 `bidflow_catalog`로 분리했다. 기존 개발 환경, AWS 및 공개 등록 라우팅은 변경하지 않았다.

## 결과

| 조건 | 확인 결과 |
| --- | --- |
| Auction 중단 중 접수 | 사진 업로드와 상품 접수 성공, HTTP `202 PENDING`, 경매 링크 없음. |
| Catalog 중단 중 Auction 처리 | 결과가 Kafka에 남았다. Catalog 재시작 후 동일 키 조회가 `CREATED`로 수렴했고 경매 상세는 `200`이었다. |
| 요청·결과 재전달 | 응답이 동일했고 경매·결정·결과 Outbox는 각각 한 건이었다. |
| 잘못된 요청 및 모순된 결과 | 두 DLT에 원본 키·본문이 각각 한 건씩 기록됐다. 이미 `CREATED`인 접수는 변경되지 않았다. |
| 늦은 첫 요청 | `REJECTED / START_TIME_PASSED`, 응답에 경매 ID 없음. 총 결정 2건, 실제 경매 1건, 공개 Catalog 상품 1건. 거절은 DLT에 추가되지 않았다. |

## 재현 절차

1. [Catalog 독립 실행 사양](../specs/issue-412-catalog-boundary.md#470-독립-catalog-실행과-발행-확인)을 따라 새 Compose 프로젝트를 만든다. 기준 실행의 로컬 포트는 PostgreSQL `26433`, Kafka `29096`, Redis `26380`, SeaweedFS `28334`, Catalog `28082`, Auction `28083`이다. Catalog 전용 로컬 역할과 DB를 만들고, 기존 Auction용 로컬 DB도 유지한다.
2. `COMPOSE_PROJECT_NAME=bidflow-477-flow sh scripts/provision-kafka-topics.sh`로 거래 토픽을 준비한다. 아래 토픽 준비 명령의 프로젝트도 격리 프로젝트여야 한다.

```sh
export COMPOSE_PROJECT_NAME=bidflow-477-flow
for topic in auction-creation-command auction-creation-result auction-creation-command.DLT auction-creation-result.DLT; do
  docker compose --env-file /dev/null -f infra/local/compose.yaml exec -T kafka \
    /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:29092 \
    --create --if-not-exists --topic "$topic" --partitions 3 --replication-factor 1
done
./backend/gradlew -p backend :runtime:bootJar :catalog-runtime:bootJar
```

3. `local-catalog,catalog-creation`으로 Catalog만 실행한다. presign PUT으로 사진을 올리고 상품을 접수한다. HTTP `202 PENDING`과 Kafka 생성 요청을 확인한다. Catalog를 멈추고 `local,catalog-creation`으로 Auction을 시작한다. 결과 이벤트가 발행된 뒤 Catalog를 다시 시작하고, 같은 판매자·키의 `GET /api/v1/me/listing-registration`에서 결과를 조회한다.
4. 같은 키·본문의 Kafka 생성 요청과 결과를 그대로 다시 보내고, 하나의 경매·결정·결과 Outbox와 같은 접수 상태가 남는지 확인한다. 격리 브로커에만 JSON이 아닌 요청과 `CREATED`와 모순되는 `REJECTED` 결과를 보낸다. 각각의 DLT를 읽어 원본 키·본문과 비교한다.
5. 늦은 첫 요청은 서버 시계를 바꾸지 않고 재현한다. 격리 Catalog 발행 주기를 10분(`bidflow.catalog.outbox.interval-ms=600000`)으로 늦춰 두 번째 접수를 만든 뒤, 발행 전에 Catalog를 정지한다. 이 테스트 행의 `acceptedAt`과 Outbox 발생 시간을 실제 시각 30분 전으로 바꾸고, 시작은 접수 10분 후·마감은 접수 40분 후로 둔다. **이 SQL은 격리 테스트 데이터에만 적용한다.** ID·상품·가격은 바꾸지 않는다. Catalog를 정상 주기로 다시 실행해 늦은 최초 요청의 최종 결과를 확인한다.

운영 인증 적용, DB 간 접근 권한 거부 검증, 기존 상품 데이터 이관과 사진 라우팅 전환은 이 실행 범위 밖이다.
