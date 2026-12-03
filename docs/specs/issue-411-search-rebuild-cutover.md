# [Issue #411] 독립 Search 재구축과 로컬 검색 전환

- 추적: [#411 재구축·전환](https://github.com/dev-baek/bidflow/issues/411), [#407 MSA 전환](https://github.com/dev-baek/bidflow/issues/407).
- 선행 사양: [#408 서비스 경계와 전환 기준](issue-408-msa-transition-adr.md), [#409 검색 상태 이벤트](issue-409-search-state-event.md), [#410 독립 Search와 API 계약](issue-410-independent-search-service.md).

기존 검색을 유지한 채 빈 Search 색인을 PostgreSQL 초기 상태와 Kafka의 후속 변경으로 채운다. 원본과 색인의 내용이 일치하고, Search가 멈춘 동안에도 거래가 계속되는 것을 확인한 뒤에만 로컬 검색 요청을 전환한다. 전환과 되돌리기는 검색 요청의 목적지만 바꾼다. 입찰·정산 원장, 상품 원본, AWS 리소스와 부하 테스트는 범위 밖이다.

## D. 초기 상태와 Kafka 재생 경계

1. 재구축을 시작할 때 `search-state-event`의 토픽 ID, 파티션 집합, 파티션별 로그 끝의 다음 오프셋 `H[p]`를 확보한다. [Kafka ListOffsets](https://kafka.apache.org/39/javadoc/org/apache/kafka/clients/admin/OffsetSpec.html)의 `latest`를 사용한다. 모든 `H[p]`를 확보한 **이후**에 Auction이 PostgreSQL의 첫 스냅샷 조회를 실행한다. DB 스냅샷에 잡힌 변경이 Kafka에 늦게 발행되거나 스냅샷 이후 변경이 재생에 들어와도, 검색 버전으로 최신 상태를 고른다. 발생 시각이나 파티션 간 순서로 판정하지 않는다.
2. Auction 쪽 로컬 내보내기 명령은 하나의 [읽기 전용 `REPEATABLE READ` 트랜잭션](https://www.postgresql.org/docs/17/transaction-iso.html) 안에서 `productId` 순으로 모든 상품을 읽는다. #409와 같은 공개 필드와 실제 `searchVersion`을 내보낸다. 기존 버전 0도 보존한다. 경매가 없거나 종료·취소·비공개인 상품은 `productId`, `searchVersion`, `searchable:false`만 내보낸다. 공개 판정, 최신 경매 선택, 가격·마감·사진 존재 계산은 Outbox와 일치해야 한다. 판매자·구매자 ID, 이미지 경로, 자격 증명은 내보내지 않는다.
3. 내보내기가 완료된 실행만 스키마 버전, 행 수, 파일 체크섬과 `H[p]`를 묶어 등록한다. 후보 색인·별칭·그룹을 실행별로 새로 만들고, 기존 `bidflow-products*`, #410의 기본 별칭, 이미 사용 중인 그룹은 덮어쓰지 않는다. Search가 스냅샷을 가져올 때 Auction DB나 공유 소비 테이블에 접속하지 않는다. 가져오기와 Kafka 소비는 동일한 외부 버전 비교(`searchVersion + 1`, 같거나 낮으면 기존 문서 유지)를 사용한다. 빈 색인에 중복 ID, 허용되지 않은 필드, 잘못된 버전 또는 일치하지 않는 매니페스트가 있으면 실패로 처리한다.
4. 스냅샷 쓰기가 끝난 뒤 후보 그룹이 비활성이고 초기 오프셋이 없는 것을 확인하고, 각 파티션의 **다음 읽을 위치**를 `H[p]`로 설정한다. 그 위치부터 포함해 읽는다. 시작 직전과 전환 전에 토픽 ID·파티션 집합이 같고, 시작 또는 재시작 위치가 각 파티션의 로그 시작과 끝 사이에 있는지 확인한다. [`auto.offset.reset=none`](https://kafka.apache.org/39/generated/consumer_config.html#consumerconfigs_auto.offset.reset)으로 자동 건너뛰기를 막는다. 기존 후보 재시작은 커밋 위치를 사용하고 `H[p]`를 다시 쓰지 않는다. 토픽 변경·보존 범위 이탈·부분 쓰기·검증 실패는 후보 격리 후 새 스냅샷부터 진행한다.

### #448 로컬 내보내기

마이그레이션을 마친 로컬 PostgreSQL과 `search-state-event`가 준비된 로컬 Kafka를 대상으로 한다. 저장소 루트에서 실행한다. 인수는 Kafka 포트, PostgreSQL 포트, **아직 존재하지 않는 저장소 밖 절대 경로**다. 연결 주소는 `127.0.0.1`로 고정하며, PostgreSQL은 `.env.example`의 로컬 예제 설정을 사용한다. 신뢰하는 로컬 Docker 브로커만 사용한다.

```sh
snapshot_parent=$(mktemp -d)
./backend/gradlew -p backend :runtime:exportSearchSnapshot --args="9092 15432 $snapshot_parent/export"
```

- `snapshot.ndjson`: UTF-8 공개 JSON 객체를 한 줄씩 기록한다. 마지막 줄도 LF로 끝난다. 0건은 빈 파일이다.
- `manifest.json`: `schemaVersion`(1), `topic`, Kafka `topicId`, 파티션 번호를 키로 쓰는 `nextOffsets`, `rowCount`, 파일 바이트 전체의 소문자 16진수 `sha256`. 오프셋 조회 전후와 파일 쓰기 후의 토픽 ID·파티션 집합이 일치해야 한다.
- 부분 파일이 남더라도 `manifest.json`이 없으면 가져오지 않는다. 완료 파일은 같은 디렉터리 안에서 원자적으로 공개한다. 실패한 디렉터리를 덮어쓰지 말고 새 경로로 다시 실행한다. #449에서 매니페스트·행·Kafka 보존 범위를 검증한 뒤에만 적재한다.

### #453 새 로컬 후보 적재

위에서 생성한 `snapshot_parent`와 로컬 OpenSearch 포트를 사용한다. 기존 또는 원본 디렉터리 안에 결과를 쓰지 않는다.

```sh
./backend/gradlew -p backend :search-runtime:importSearchCandidate --args="9200 $snapshot_parent/export $snapshot_parent/candidate"
```

- 모든 파일 검증을 통과한 뒤에만 `bidflow-search-candidate-<UUID>-v1`과 같은 접두사의 `-read`·`-write` 별칭을 생성한다. 기존 색인 생성 충돌은 재사용하지 않는다.
- `-write`에 `require_alias=true` 및 [외부 버전](https://docs.opensearch.org/2.19/api-reference/document-apis/index-document/)을 사용한다. 버전 0은 외부 버전 1로 쓰고 비노출 행도 유지한다. 빈 후보를 적재하는 중 버전 충돌은 오류다.
- 쓰기·새로고침·별칭 확인이 끝난 경우에만 `candidate.json`을 공개한다. 해당 파일에는 `schemaVersion`, `candidateId`, `topicId`, `nextOffsets`, `snapshotSha256`, `rowCount`를 담는다. 파일이 없으면 후보를 사용하지 않는다. 실패한 후보는 기존 검색에 연결하지 않고, 다음 시도는 새 경로와 새 후보를 사용한다.
- 적재 성공은 Kafka 재생 준비나 웹 전환을 뜻하지 않는다. 보존 범위·토픽 동일성·새 그룹의 상태는 최초 재생 및 재시작 때 #454에서 검사한다.

### #454 최초 재생과 재시작

동일한 로컬 Kafka·OpenSearch 및 원본/후보 디렉터리를 사용한다. 한 실행이 시작할 때 확보한 Kafka 로그 끝까지만 따라잡는다. 실행 중 새로 들어온 이벤트는 다음 `resume`에서 처리한다.

```sh
./backend/gradlew -p backend :search-runtime:replaySearchCandidate --args="init 9092 9200 $snapshot_parent/export $snapshot_parent/candidate"
./backend/gradlew -p backend :search-runtime:replaySearchCandidate --args="resume 9092 9200 $snapshot_parent/export $snapshot_parent/candidate"
```

- `init`: 후보 ID로만 소비 그룹을 정한다. 초기화 시도 파일을 만든 뒤 비활성·미커밋 그룹의 오프셋을 설정하고, 모든 파티션의 값을 다시 확인한 경우에만 `replay-initialized`를 만든다. 일부만 설정됐거나 초기화 완료를 확인하지 못한 후보는 새 스냅샷부터 다시 준비한다.
- `resume`: 초기화 완료 파일과 Kafka 커밋을 모두 요구한다. 초기 오프셋을 다시 쓰지 않으며, 로그 시작~끝 범위를 벗어나거나 파티션이 누락된 경우 중단한다. 자동 오프셋 재설정과 자동 커밋은 끈다.
- 배치를 끝까지 색인한 뒤에만 오프셋을 커밋한다. 쓰기와 커밋 사이 장애는 중복 재생될 수 있고, 기존 외부 버전 비교가 이전 상태로 돌아가는 것을 막는다. 후보 토픽 ID나 파티션 집합의 변경, 해석할 수 없는 이벤트, 범위 이탈은 건너뛰지 않는다.
- 후보 디렉터리의 잠금은 같은 로컬 실행끼리의 중복을 막는다. 후보 그룹에는 이 명령만 사용하고 결과 디렉터리를 복제해서 같은 그룹을 실행하지 않는다. 완료는 웹 트래픽 전환이나 지속 구독을 뜻하지 않는다.

## I. 거래 연속성과 전환 게이트

- 실행 증거: [#435 로컬 거래 연속성·후보와 원본 대조](../reports/issue-435-search-outage-parity.md).

- 후보 Search 조회는 기존 웹에서 아직 사용하지 않는다. Search만 멈춘 동안 등록, 연장 없는 승인, 마감 연장, 종료·정산을 실제 로컬 요청으로 수행한다. HTTP 결과만으로 통과시키지 않고 Auction 원본·입찰 원장·Outbox의 확정 상태를 확인한다. Search를 재시작한 뒤 중단 중 발생한 이벤트가 반영되고, 중복·역순 이벤트가 가격이나 마감을 되돌리거나 종료 상품을 노출하지 않는지 확인한다.
- 검증 데이터 변경을 멈춘 짧은 로컬 검증 구간에서, 확인할 거래의 Outbox가 Kafka에 발행된 뒤 파티션별 비교 오프셋을 기록한다. 후보 그룹이 비교 오프셋 이상을 커밋하면 색인을 갱신한 뒤 Auction의 검증용 원본 상태와 비교한다. 비교 전후 원본 상품 집합이나 버전이 바뀌면 해당 결과를 버리고 다시 비교한다. 거래 연속성 시험에서는 이 정지 절차를 사용하지 않는다.
- 두 색인의 상품 ID 집합, 검색 노출 여부, 현재가, 마감 시각과 사진 존재 여부를 원본과 대조한다. 후보 문서의 `searchVersion`도 원본과 대조한다(기존 색인에는 이 필드가 없다). 기존 검색 API와 후보 API의 필드·필터·정렬·각자의 커서·400/503 계약도 확인한다. 단순 건수나 Kafka 지연 0은 전환 근거가 아니다. 설명되지 않은 누락·추가·불일치 또는 소비 오류가 한 건이라도 남으면 전환하지 않는다.
- 기존 검색 소비자는 일반 입찰 이벤트만으로 항상 가격을 갱신하지 않는다. 기존 색인이 원본보다 뒤처진 사례는 기록하고, 전환 비교나 되돌리기에 사용하기 전에 Auction 원본으로 최신화한다. 단순 재수신이나 같은 건수로 새 검색의 정확성을 판정하지 않는다.

## I. 로컬 라우팅과 되돌리기

| 단계 | 검색 요청의 목적지 | 소비자 상태 |
|---|---|---|
| 검증 중 | 기존 Auction 검색, 후보 Search는 직접 조회만 | 기존 검색 소비자와 후보 Search가 서로 다른 색인에 반영 |
| 전환 | 기존 공개 URL의 `GET /api/v1/listings/search`만 후보 Search | 기존 검색 소비자만 중지. 입찰·정산 소비자와 Outbox 발행 유지 |
| 되돌리기 | 복구 검증이 끝난 뒤 동일 URL을 기존 검색으로 복원 | 기존 검색 색인을 최신화하고 필요한 소비를 복구. 후보 색인·오프셋은 보존 |

- 기본 경로는 기존 Auction 검색으로 둔다. 로컬에서만 명시적으로 선택한 Search 목적지에 검색 GET을 전달한다. 목적지는 서버 설정으로 고정하고 요청의 URL이나 헤더로 선택하지 않는다. 질의 문자열과 검색 응답 계약은 보존하되 인증 자격 증명과 쿠키를 Search에 전달하지 않는다. 상세·사진·입찰·정산·WebSocket 경로와 CORS는 바꾸지 않는다. Search에 연결할 수 없으면 503을 반환하며, 오래된 기존 색인으로 자동 재시도하지 않는다.
- 독립 색인의 커서는 발급한 색인 세대에 묶는다. 전환 전 기존 커서를 새 색인에 보내거나 되돌리기 후 반대로 보내면 `INVALID_SEARCH_QUERY`로 거절한다. 사용자는 기존 필터로 첫 페이지부터 다시 요청한다. 검증에서는 경로를 바꾸기 전에 발급한 커서로 양방향 모두 확인한다.
- 전환 후 상태 불일치, 준비 상태 실패, 검색 계약 회귀가 있으면 되돌리기를 시작한다. 기존 소비자를 복구하고 필요하면 Auction 원본으로 기존 색인을 다시 만든다. 중지 중 일반 입찰·마감 변경까지 반영됐는지 다시 대조한 뒤에만 기존 경로를 활성화한다. 최신임을 증명하지 못하면 오래된 결과를 돌려주는 대신 검색 503을 유지한다. 기존 색인과 관련 데이터는 검증 종료 전 삭제하지 않는다.

### 로컬 요청 전달 설정(#459)

- `BIDFLOW_SEARCH_ROUTE=legacy`가 기본값이다. `candidate`는 `local`에서만 허용하며, 요청을 `127.0.0.1:${BIDFLOW_SEARCH_CANDIDATE_PORT}`의 동일 검색 경로로 전달한다(기본 포트 8081). 원래 쿼리 문자열을 보내되 인증 헤더, 쿠키, 목적지 헤더는 복사하지 않는다. 웹의 다른 경로에는 적용하지 않는다.
- `BIDFLOW_SEARCH_ROUTE=unavailable`는 복구 검증 전 보류 모드다. 검색만 503을 반환한다. 후보 연결 실패, 리다이렉트, 잘못된 응답, 2초 제한·1 MiB 응답 제한 초과도 503이다. 후보 검색의 쿼리 오류는 기존과 같은 400으로 반환한다. 검증 배포 프로필에서는 두 로컬 설정을 사용하지 못한다.
- 이 설정만으로 전환하지 않는다. [#461](https://github.com/dev-baek/bidflow/issues/461)에서 소비자 전환 및 로컬 롤백을 검증한다.

### 로컬 후보 조회(#460)

적재와 Kafka 재생에 사용한 후보 디렉터리와 같은 OpenSearch 포트를 지정한다. 아래 예시는 OpenSearch 호스트 포트가 `9200`인 경우다.

```sh
SPRING_PROFILES_ACTIVE=local-candidate \
  BIDFLOW_SEARCH_ENDPOINT=http://127.0.0.1:9200 \
  BIDFLOW_SEARCH_CANDIDATE_DIRECTORY="$snapshot_parent/candidate" \
  ./backend/gradlew -p backend :search-runtime:bootRun

curl --fail http://127.0.0.1:8081/actuator/health/readiness
curl --fail http://127.0.0.1:8081/api/v1/listings/search
```

- 로컬 프로필은 후보 읽기 별칭만 조회하고, 기존 색인을 초기화하거나 Kafka 소비를 시작하지 않는다. 기본 실행과 웹 검색 경로는 그대로다.
- 성공적인 `init` 또는 `resume`이 공개한 `replay-ready` 파일과 후보 별칭을 확인한다. 파일이 없거나 별칭이 바뀌면 검색과 readiness는 503을 반환한다. 이전 코드로 재생한 후보는 `resume`을 한 번 성공시켜야 한다. 재생 중·실패한 후보는 조회하지 않으며, 파일은 재생 시작 시점까지만 따라잡았다는 증거다. 지속 구독이나 전환 가능 여부를 보장하지 않는다.
- 기존 검색의 커서 형식은 유지한다. 후보 커서는 발급한 후보 별칭과 쿼리가 같을 때만 사용 가능하다. 다른 후보나 기존 색인에서 받은 커서는 400 `INVALID_SEARCH_QUERY`로 거절한다.

### 기존 검색 소비자 중지와 복구(#464)

- `BIDFLOW_SEARCH_LEGACY_CONSUMER_ENABLED=true`가 기본값이다. `false`는 `local`(`verification` 제외)에서 `BIDFLOW_SEARCH_ROUTE=candidate` 또는 `unavailable`일 때만 허용한다. 그 외 조합과 잘못된 값은 기동을 거부한다.
- `false`는 Auction의 `search-projection` 리스너만 등록하지 않는다. 기존 색인과 Kafka 커밋은 유지하고, 입찰·실시간·정산 소비자와 Outbox 발행은 그대로 둔다. 해당 설정은 재기동 시 적용한다.
- 되돌릴 때는 먼저 `BIDFLOW_SEARCH_ROUTE=unavailable`과 `BIDFLOW_SEARCH_LEGACY_CONSUMER_ENABLED=true`로 기동한다. 검색은 503을 유지한 채 소비를 재개하고, 기존 색인을 원본으로 재색인·대조한 뒤에만 `legacy`로 기동한다. 격리 환경의 전환·장애·복구 결과는 #465에서 기록한다.

실행 결과: [#465 격리 로컬 검색 전환과 롤백](../reports/issue-465-local-search-cutover.md).

## T. 작업 순서와 완료 증거

| 작업 | 완료 조건 |
|---|---|
| 재구축 | 버전 0과 비노출 상태, 스냅샷 중 변경, 중복·역순, 보존 범위 이탈·부분 실패를 테스트하고 빈 후보 색인을 안전하게 채운다. |
| 장애·동등성 검증 | Search만 중지·재시작하면서 거래가 완료되고 재생이 누락을 따라잡는지 확인한다. 파티션별 기준·커밋, 상태 필드 대조, 레거시 색인 차이와 검증 결과를 기록한다. |
| 로컬 전환·롤백 | 전환 전후 요청 목적지, 이전 커서 거절, Search 장애 시 503, 원본으로 최신화한 기존 경로 복원을 테스트한다. 기존 검색 소비자가 새 운영 경로와 함께 쓰지 않는지 확인한다. |

구현은 위 순서대로 나누어 진행한다. `make verify`, `make verify-integration`과 로컬 Compose 검증을 실행하고, 실행 명령·통과 기준·실패 복구 결과를 보고서에 남긴다. 보고서에는 데이터 행의 비공개 필드나 인증값을 넣지 않는다.

재구축(#434)은 [#447 Auction 공개 스냅샷 읽기](https://github.com/dev-baek/bidflow/issues/447) → [#448 Kafka 시작점·스냅샷 매니페스트](https://github.com/dev-baek/bidflow/issues/448) → [#449 후보 적재·재생·재시작](https://github.com/dev-baek/bidflow/issues/449) 순서다. #447의 읽기 기능만으로는 재생 기준을 보장하지 않으므로, #448에서 Kafka 경계 확보와 완료 파일 검증을 연결하기 전에는 독립 명령으로 노출하지 않는다.

#449는 [#452 파일 검증](https://github.com/dev-baek/bidflow/issues/452) → [#453 새 후보 색인 적재](https://github.com/dev-baek/bidflow/issues/453) → [#454 Kafka 초기 오프셋·재시작](https://github.com/dev-baek/bidflow/issues/454)으로 나눈다. #452는 검증이 끝난 불변 행 목록만 호출자에게 돌려준다. 로컬 검증은 매니페스트 64 KiB, NDJSON 32 MiB·10만 행까지 지원한다. 더 큰 파일은 적재 전에 거절하며, 기존 검색 실행 경로에는 이 검증기를 연결하지 않는다.
