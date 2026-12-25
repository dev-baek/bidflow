# BidFlow

> 경매 마감 직전의 동시 입찰을 순서 있게 처리하고, 장애 뒤에도 원장으로 복구하는 중고 경매 플랫폼

BidFlow는 단순한 CRUD 경매 서비스가 아니라 **동시 입찰의 정합성**을 다루는 포트폴리오 프로젝트다. 같은 경매의 입찰 명령은 Kafka에서 순서 있게 소비하고, 활성 경매의 가격 계산은 Redis Lua Script로 원자적으로 수행한다. PostgreSQL은 입찰 원장과 Outbox를 보관하는 최종 사실의 원천이며, Consumer는 멱등 처리로 at-least-once 전달의 중복 효과를 제거한다.

**스택:** React · TypeScript · Vite / Java 21 · Spring Boot / PostgreSQL · Kafka · Redis · OpenSearch · SeaweedFS(S3 호환). AWS 검증 환경은 Terraform으로 정의한다.

## 현재 구현 범위

| 영역 | 현재 상태 | 설명 |
|---|---|---|
| 상품 등록 | 구현됨 | 사진 미리보기·개별 재시도, SeaweedFS(S3 호환) 직접 업로드, 날짜·시·분 단위 경매 등록 |
| 상품 검색·상세 | 구현됨 | OpenSearch 검색·필터·정렬, 목록 대표 사진과 상세 갤러리. 공개된 경매의 등록 사진에만 짧은 수명의 읽기 주소 발급 |
| 입찰 엔진 | 구현됨 | Redis Lua 직접/자동 입찰, 요청 재실행, Redis 복구 |
| 자동 연장·종료 | 구현됨 | 마감까지 5분 미만일 때 입찰 승인 시 기존 종료 시각 +5분. 낙찰·유찰 확정, 본인 결과 조회 |
| Kafka·Outbox | 구현됨 | 경매별 Key, Consumer 멱등성, DLT 계약 |
| Cognito 인증 | 구현·로컬 대역 검증 | 자체 이메일 가입·인증·복구·SRP 로그인, 보호 REST·STOMP 연동. 실제 Cognito 계정 검증은 대기 |
| Browser E2E | 로컬 검증 | 실제 로컬 경매 흐름 5개, 반응형 UI 5개, 모의 Cognito 2개 통과 |
| k6·장애 실험 | 로컬 실측 | 단일 경매 20 VU 누적 1,000건, 분산 입찰과 정산 Consumer·Redis·OpenSearch 중단 후 복구 |
| AWS 배포 | 설계·정적 검증 | Terraform과 검증 Runbook 준비. 실제 배포·청구·Destroy 검증은 미실행 |

## 핵심 시연과 결과

판매자가 사진을 등록하면 구매자는 검색 결과에서 대표 사진과 가격을 비교하고, 상세에서 사진·현재가·마감 시각을 확인한 뒤 입찰한다. 로컬 검증에서는 **같은 경매의 사진 업로드부터 12,000원 직접 입찰, 공개 낙찰가·본인 낙찰 확인까지** 이어서 확인했다. [실행 결과와 재현 방법](docs/reports/issue-376-marketplace-ui-regression.md)

![BidFlow 경매 상세 화면: 상품 사진과 현재가·마감 시각·입찰 동작](docs/design-previews/marketplace/issue-376-1280.jpg)

[390px 모바일 캡처](docs/design-previews/marketplace/issue-376-390.jpg) · 화면에 사용한 상품·사진은 테스트 예시다.

마감 1분 전 두 사용자의 자동 입찰이 경쟁하면 기존 마감이 5분 연장된다. 새 마감에 두 화면은 공개 낙찰가 21,000원으로 일치하지만, 로그인한 각 사용자는 자신의 낙찰·패찰만 확인한다. [자동 입찰 시연 재현](docs/reports/issue-099-playwright-e2e.md)

<details>
<summary>이전 로컬 시연 증적: 같은 공개 가격, 다른 본인 결과</summary>

| 입찰자 A — 낙찰 | 입찰자 B — 패찰 |
|---|---|
| ![공개 낙찰가 21,000원과 본인 낙찰 표시](docs/reports/evidence/issue-021-auction-winner.png) | ![공개 낙찰가 21,000원과 본인 패찰 표시](docs/reports/evidence/issue-021-auction-outbid.png) |

</details>

- **분산 입찰:** 경매 6개, 20 VU 유지 구간 2분. 2,535건 모두 접수됐고, 접수 P95는 **41.88ms**, 서버 요청 기록부터 처리 시작까지 P95는 **1,338.53ms**였다. 미처리와 중복 원장은 0건이었다. 최종 DB 커밋이나 브라우저 결과 전달 지연은 측정하지 않았다. [부하 실측](docs/reports/issue-019-distributed-load-baseline.md)
- **단일 경매 누적 1,000건:** 20 VU × 50회, 요청·원장·결과 각각 1,000개. 승인 207건·정상 거절 793건·미처리 0건, 접수 P95 **290.48ms**·P99 **713.15ms**, HTTP 오류율 0%였다. 공유 로컬 환경 한 번의 결과이며 P95 기준 여유는 약 9.52ms뿐이다. [실행·복원 증적](docs/reports/issue-019-instrumented-rerun.md)
- **별도 정산 대기 관측:** 20 VU 누적 1,000건을 모두 접수했고 P95는 **165.66ms**였다. 같은 실행에서 검증용 정산 SELECT가 서버의 4초 제한에 걸려 원장·화면 대조를 끝내지 못했다. 기준 실행 대비 성능 개선이나 정산 자체의 실패로 해석하지 않는다. [대기 관측 결과](docs/reports/issue-019-settlement-wait-live.md)
- **기능 E2E:** [최신 로컬 회귀 5개](docs/reports/issue-376-marketplace-ui-regression.md)는 사진부터 낙찰까지, 유찰, 자동 입찰·연장, 직접 입찰 멱등성, 재연결을 확인했다. 새 경매 8개의 원장·이벤트를 대조한 SQL은 [이전 별도 실행](docs/reports/issue-020-local-functional-regression.md)의 증적이다.
- **UI·인증 브라우저 테스트:** 320·390·768·1280px에서 가로 넘침과 키보드 포커스를 확인한다. 자체 가입·인증·복구·로그인과 보호 REST·STOMP는 실제 SDK 요청의 로컬 네트워크 대역으로 검증한다. [인증 사양](docs/specs/issue-589-custom-authentication.md)
- **장애 복구:** 정산 Consumer만 멈춰도 입찰 접수는 유지됐고, 재시작 후 대기 3건이 중복 없이 정산됐다. 반면 검색 그룹 Lag가 0이어도 DLT로 이동한 이벤트의 문서는 검색에서 빠졌다. [장애 사례와 회고](docs/reports/issue-102-portfolio-retrospective.md)

## 핵심 흐름

```text
판매자: 이미지 직접 업로드 → 상품/경매 등록 → Outbox → Kafka → 검색 Projection

구매자: 입찰 접수(202) → PostgreSQL 요청/Outbox → Kafka(auctionId Key)
        → Bid Worker → Redis Lua 가격 계산 → 원장/결과 Outbox
        → Kafka → 검색·실시간 Projection
```

입찰 API는 최종 낙찰 결과가 아니라 **접수 결과**를 반환한다. 최종 처리 결과는 이벤트와 상태 조회로 확인하는 비동기 계약이다.

## 왜 이 기술을 사용했나

| 기술 | 담당 문제 | 선택 근거 |
|---|---|---|
| React · TypeScript · Vite | 검색·출품·입찰의 화면 상태 | 순수 Reducer로 상태 전이를 테스트하고, 별도 SSR 서버 없이 배포할 정적 파일로 빌드 |
| Spring Boot | 경매 API와 비동기 작업의 서버 경계 | 트랜잭션으로 요청·원장·Outbox의 저장 경계를 표현하고, Kafka Listener와 WebSocket을 같은 애플리케이션에서 연결 |
| PostgreSQL | 입찰 원장과 낙찰의 최종 사실 | Transaction, 제약조건, 잠금, Outbox를 하나의 내구성 경계로 유지 |
| Kafka | 경매별 순서·독립 Consumer·이벤트 재생 | `auctionId` Key의 Partition 순서와 Consumer Group별 Offset을 사용 |
| Redis Lua | 활성 경매의 원자적 가격 계산 | 여러 Key 변경 중간 상태를 노출하지 않고 요청 재시도 결과를 고정 |
| OpenSearch | 전문 검색과 Filter/정렬 | PostgreSQL 원본에서 재생 가능한 읽기 Projection으로 분리 |
| SeaweedFS/S3 | 상품 이미지 전송 | Browser가 presigned URL로 직접 업로드하여 API 서버 부하를 분리 |

Kafka는 전역 순서나 exactly-once를 보장한다고 주장하지 않는다. 같은 Partition의 순서와 at-least-once 전달을 전제로, `bidRequestId`·`eventId`·`consumer_event`로 결과를 멱등하게 만든다.

## 백엔드 코드 위치

| 서비스 | 실행 모듈 | 구현과 데이터 리소스 |
|---|---|---|
| Auction | [services/auction/runtime](backend/services/auction/runtime) · `:runtime` | [JDBC·Redis 어댑터](backend/services/auction/adapters), [Flyway 마이그레이션](backend/services/auction/adapters/src/main/resources/db/migration) |
| Catalog | [services/catalog/runtime](backend/services/catalog/runtime) · `:catalog-runtime` | 실행 모듈의 [상품·이미지 처리](backend/services/catalog/runtime/src/main/java/com/bidflow/catalog)와 [Flyway 마이그레이션](backend/services/catalog/runtime/src/main/resources/db/catalog) |
| Search | [services/search/runtime](backend/services/search/runtime) · `:search-runtime` | 실행 모듈의 [색인 매핑](backend/services/search/runtime/src/main/resources/search-index.json), [검색 API와 OpenSearch 조회](backend/services/search/query) |

[backend/shared](backend/shared)에는 여러 서비스가 사용하는 도메인과 애플리케이션 코드, Kafka 이벤트 계약, 상품 이미지 저장소 구현을 둔다. Gradle 모듈 이름과 실제 경로는 [settings.gradle.kts](backend/settings.gradle.kts)에서 확인한다.

Auction의 입찰 접수·결과 API 타입은 [bid/request/dto](backend/services/auction/runtime/src/main/java/com/bidflow/runtime/bid/request/dto)에, 내 입찰 이력 API 타입은 [bid/history/dto](backend/services/auction/runtime/src/main/java/com/bidflow/runtime/bid/history/dto)에 둔다.
거래 상세·내역은 [trade/dto](backend/services/auction/runtime/src/main/java/com/bidflow/runtime/trade/dto)에, 알림 목록과 읽음 상태는 [notification/dto](backend/services/auction/runtime/src/main/java/com/bidflow/runtime/notification/dto)에 둔다.
판매자 경매 일정·상품 수정, 취소, 재등록과 이미지 복사의 API 타입은 [seller/dto](backend/services/auction/runtime/src/main/java/com/bidflow/runtime/seller/dto)에 둔다.

Catalog의 [등록·업로드 DTO](backend/services/catalog/runtime/src/main/java/com/bidflow/catalog/registration/dto)와 [상품·이미지 DTO](backend/services/catalog/runtime/src/main/java/com/bidflow/catalog/media/dto)는 Catalog 실행 모듈에 둔다. [검색 DTO](backend/services/search/query/src/main/java/com/bidflow/searchquery/web/dto)는 Search의 조회 모듈에 둔다.

## HTTP API 계약

[현행 OpenAPI 명세](docs/api/bidflow.openapi.json)는 공개·회원 API의 Cognito 인증, 출품 접수와 상태 조회, 페이지 커서, 판매·거래·알림 요청과 응답을 다룬다. 이전 계약과 문서는 [2026년 12월 17일 기준본](docs/reference/README.md)에 보관한다.

`make verify`에서 공개 경매 조회와 회원 인증, 출품 `201`·`202` 및 상태 조회, 판매 수정 오류, 거래·알림 응답을 MockMvc의 실제 HTTP 상태와 JSON 본문으로 명세와 대조한다. 해당 비교만 실행하려면 다음 명령을 사용한다.

```sh
./backend/gradlew -p backend :runtime:unitTest \
  --tests '*PrivateAuctionOutcomeHttpTest' --tests '*LocalCatalogRegistrationRouteTest' \
  --tests '*SellerProductEditHttpTest' --tests '*TradeNotificationHttpTest'
```

## 로컬 실행

### 필요 환경

- Docker Desktop
- Java 21
- Node.js 24

로컬 구성은 PostgreSQL, Kafka, Redis, SeaweedFS를 Docker로 실행한다. 검색까지 시연하려면 OpenSearch가 포함된 구성을 먼저 시작한다.

```bash
# 전체 사용자 흐름: OpenSearch 포함
make local-up-search

# 검색이 필요 없는 백엔드 확인만 할 경우, 대신 아래 명령을 사용
# make local-up
```

사용자 인증은 [#589 자체 인증 화면](docs/specs/issue-589-custom-authentication.md)에서 이메일 가입·인증번호 확인/재전송·로그인·복구를 처리한다. Cognito는 인증 원본이다. 실행 환경에는 승인된 User Pool issuer, SRP를 허용하는 공개 App Client ID 및 HTTPS/WSS API 주소가 필요하다. Hosted UI 도메인과 콜백 URL은 웹 실행 설정에서 필요하지 않으며 이전 콜백은 로그인 화면으로 돌아간다. 개발자 ID 입력이나 테스트 전용 로그인은 제공하지 않는다. 자동 검증은 테스트 JWT와 격리 DB의 회원 행을 사용한다.

`local`(또는 `local,e2e`)에서는 Outbox 조회 간격이 100ms다. `local`이 없으면 공통 fallback은 1,000ms로 유지된다. [로컬 대조 실험](docs/reports/issue-019-outbox-delay-aba.md)에서 화면 관측 지연이 줄었지만 유휴 조회와 DB CPU 사용은 늘었다. DEBUG 로그는 기본으로 켜지지 않으며, 이 설정은 인증 방식과 무관하다.

로컬에서도 이전 1,000ms 간격을 쓰려면 기존 API를 종료한 뒤 명시적으로 지정한다. 설정 파일 변경만으로 실행 중 프로세스가 바뀌지는 않는다.

Catalog·Auction·Search를 별도 실행해 출품·검색·입찰·낙찰과 Auction 중단 후 동일 등록 복구를 검증하려면 [분리 서비스 브라우저 실행 절차 및 결과](docs/reports/issue-507-local-split-marketplace-journey.md)를 참고한다. 이 문서는 ID 기반 인증 제거 전의 검증 증적이며 실행 절차는 현재 인증 계약에 맞춰 재검증해야 한다.

현재 인증 계약으로 분리 서비스의 판매자 상품 수정을 검증하려면 Java 21, Node 24, Docker와 Playwright Chromium을 준비한 뒤 아래 명령을 실행한다. 격리 Compose와 서비스별 PostgreSQL DB를 사용한다. 브라우저는 Cognito 대역으로 로그인하고 실제 로컬 서비스에서 출품 접수, 독립 Search 색인, 설명·사진 수정과 구매자 상세를 확인한다.

```sh
sh scripts/run-marketplace-activity-e2e.sh --split-product-edit
```

GitHub에서도 Actions의 **Split service E2E**를 수동으로 실행할 수 있다. **Run workflow**의 `commit` 입력에 검증할 전체 커밋 SHA를 넣는다. 실행 결과와 마지막 단계, 브라우저 테스트 수, Compose 정리 결과는 실행 요약과 `split-e2e-summary` 아티팩트에서 확인한다. 상품 수정 테스트가 한 건 실행되어 통과해야 성공으로 표시된다.

분리 회귀 시나리오를 추가할 때는 [marketplace-activity.spec.ts](apps/web/e2e/marketplace-activity.spec.ts)에 테스트를 두고, [실행기](scripts/run-marketplace-activity-e2e.sh)에서 시나리오를 선택한다. 수동 검증 대상에 포함할 때는 [워크플로](.github/workflows/split-e2e.yml)의 실행 단계와 [리포터](apps/web/e2e-fixtures/split-e2e-reporter.ts)의 필수 테스트 목록을 함께 갱신한다.

출품 접수 복구 시나리오는 같은 격리 환경에서 다음 명령으로 실행한다.

```sh
sh scripts/run-marketplace-activity-e2e.sh --split-registration-recovery
```

경매 생성 컨슈머를 처음에는 중지해 Catalog의 `202 PENDING`을 재현한다. 같은 탭을 새로고침하고 판매자가 다시 로그인해 같은 접수를 조회하면 실행기가 격리 Auction 프로세스를 종료한다. 브라우저가 조회 실패를 확인한 뒤 컨슈머를 켜서 재시작하고, 같은 접수가 `CREATED`로 바뀌는지 확인한다. 출품 POST, Auction DB의 경매, 독립 Search 결과는 각각 한 건이어야 한다. 실행기는 브라우저 신호를 최대 90초, 서비스 준비 상태를 최대 60초 기다린다. 실패 시 출력한 임시 로그 디렉터리에서 Auction의 시작 전후 로그를 확인할 수 있다.

분리 서비스에서 출품부터 입찰·낙찰·거래 완료까지 확인하려면 다음 명령을 실행한다.

```sh
sh scripts/run-marketplace-activity-e2e.sh --split-trade
```

독립 Search의 상품 노출·가격 갱신·마감 후 제외, 공개 낙찰가, 판매자와 낙찰자의 거래 확인, 완료 알림 중복 방지와 제3자의 조회·확인 차단을 검증한다. Search의 테스트 시각은 마감 직전으로 고정하므로 결과에서 상품이 사라지려면 마감 이벤트가 색인에 반영돼야 한다.

Catalog가 상품 수정본을 준비한 뒤 Auction에서 버전 충돌이 나는 경우는 `sh scripts/run-marketplace-activity-e2e.sh --split-revision-conflict`로 확인한다. 관측값과 보존 기준은 [Catalog 수정본 보존 사양](docs/specs/issue-630-catalog-revision-retention.md)에 기록했다.

현재 Cognito 계약을 사용하는 출품·입찰 회귀는 `sh scripts/run-marketplace-activity-e2e.sh --bid-regression`으로 실행한다. 로컬 Cognito 대역과 인증된 WebSocket을 이용해 무입찰 유찰, 경쟁 자동 입찰과 마감 연장, 마감 이후 개인 거절 결과, 직접 입찰의 멱등 키 재사용을 검증한다.

[이전 등록 브라우저 사양](apps/web/e2e/listing-registration.spec.ts)은 ID 인증 환경의 과거 실행을 재현하는 데 사용됐다. WebSocket 재연결 중 REST 보완, 실패 상관관계 수집 및 지연·동시성 관측 절차에는 이전 인증 방식이 남아 있다. 현재 분리 서비스의 출품 복구와 전체 거래는 위의 분리 실행 명령으로 확인하며 정산 부하 관측은 [#19](https://github.com/dev-baek/bidflow/issues/19)에서 관리한다.

```bash
SPRING_PROFILES_ACTIVE=local ./backend/gradlew -p backend :runtime:bootRun \
  --args='--bidflow.outbox.fixed-delay-ms=1000'
```

로컬 서비스를 멈출 때는 다음 명령을 사용한다. `local-reset`은 데이터 볼륨을 초기화하므로 테스트 데이터가 필요 없을 때만 실행한다.

```bash
make local-down
```

환경변수 기본값은 [.env.example](.env.example)에 있으며, 이 값은 로컬 Docker 전용이다. AWS Secret이나 운영 자격 증명으로 재사용하지 않는다.

독립 Search를 검증하려면 `make local-up-search-service`를 실행한다. Kafka와 OpenSearch만 사용하며 [준비 상태](http://127.0.0.1:8081/actuator/health/readiness)와 [검색 API](http://127.0.0.1:8081/api/v1/listings/search)를 별도로 확인할 수 있다. 아직 초기 상품을 이관하지 않으므로 보존 중인 Kafka 이벤트가 없으면 검색 결과는 비어 있다. 기존 웹은 계속 Auction의 검색 경로를 사용한다.

## 테스트와 검증

Java 21을 `JAVA_HOME`, Node 24를 `PATH`에 선택한 뒤 실행한다. 기본 검증에는 Docker·로컬 API·AWS 자격증명이 필요 없지만 Maven/npm 의존성 다운로드는 필요할 수 있다.

```bash
# 최초 의존성 준비와 지원 명령 확인
make setup
make help

# 정적 검사 → 백엔드 단위 → Vitest → 스크립트 테스트 → 양쪽 빌드
make verify

# 개별 검증 또는 빌드
make test-backend
make test-web
make test-scripts
make build

# Docker와 기본 로컬 서비스가 실행 중일 때만: skip/실행 누락을 차단하는 전체 backend check
make verify-integration

# k6 입찰 부하: 로컬 API와 활성 경매·입찰자 Fixture 필요
make load-focused
make load-distributed
```

`unitTest`는 명시적인 `integration` 태그만 제외한다. 기존 `test`/`check`는 통합 테스트를 포함한다. 결과는 [각 모듈 디렉터리](backend/settings.gradle.kts) 아래의 `build/reports/tests/unitTest/`와 `build/reports/tests/test/`에 저장한다. `verify-integration`은 `check -Pbidflow.strictIntegration=true --rerun-tasks`로 모듈의 실제 실행을 요구하고 skip·빈 집합·결과 누락·축소 필터를 실패로 처리한다. 서비스 자동 시작/초기화는 하지 않는다. 엄격 속성이 없는 일반 `check`의 기존 동작은 유지되므로 두 명령의 성공 의미를 구분한다. [엄격 검증 사양](docs/specs/issue-020-integration-completeness.md)

[최신 백엔드 통합 검증](docs/reports/issue-020-integration-completeness.md#405-병합-이후-로컬-재검증)에서는 250개(통합 태그 47개 포함)가 실패·오류·skip 없이 통과했다. [이전 실행의 Docker 소켓 문제](docs/reports/issue-020-backend-full-check.md)에서는 Gradle 성공에도 45개가 skip됐다. 이 Mac에서는 `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock`을 실행할 때만 지정했으며 전역 설정은 바꾸지 않았다.

PR과 main push의 GitHub Actions는 `make verify` 뒤에 합성 데이터 기반 거래 UI(`test:e2e:ui`)와 Cognito 인증(`test:e2e -- --config playwright.cognito.config.ts`) 스모크 테스트를 실행한다. CI는 Java 21·Node 24와 읽기 전용 권한을 사용하며 배포하지 않는다. CI의 whitespace 검사는 기준 SHA부터 변경분을 검사하고, 로컬 기본 실행은 작업 트리와 staged diff를 검사한다. [공통 검증 사양](docs/specs/issue-003-verification-ci.md) · [UI 회귀 검증](docs/reports/issue-376-marketplace-ui-regression.md)

k6 입력과 실행 방법은 [k6 부하 시나리오](docs/reports/issue-095-k6-bid-load.md), 기존 JSON·SQL·Lag 증적은 [결과·회고](docs/reports/issue-102-portfolio-retrospective.md)에서 확인할 수 있다. 화면만 확인할 때는 `apps/web`에서 `npx playwright install chromium` 후 `npm run test:e2e:ui`를 실행한다(Docker 불필요). 기존 [실서비스 연결 E2E 증적](docs/reports/issue-099-playwright-e2e.md)은 ID 인증 제거 전 결과다. 이후 실제 사용자 여정은 Cognito 테스트 계정 준비 후 재검증한다.

## 문서 지도

- [Architecture](docs/architecture.md): S/D/B/I/T 책임 경계와 요청·복구 흐름
- [ADR 인덱스](docs/adr/README.md): 기술 선택, 대안, 전환 조건
- [제품 범위](docs/specs/issue-001-project-scope.md): 사용자·MVP·성공 기준
- [검증 결과·회고](docs/reports/issue-102-portfolio-retrospective.md): 브라우저 시연, 부하·장애 실측, 한계
- [Kafka/SQS 선택과 비용](docs/reports/issue-097-kafka-performance-cost.md): 기술 대안과 공개 요금 추정
- [AWS 검증 Runbook](docs/specs/issue-017-aws-deployment.md): 승인·단기 배포·삭제 확인 절차

## 로드맵과 한계

로컬 20 VU 기준선·누적 1,000건 HTTP·1,000건 어댑터 정합성 테스트는 각각 다른 검증이다. 어느 것도 1,000건 전체 동시 HTTP 부하나 운영 처리량을 보장하지 않는다. 누적 1,000건의 [첫 시도는 585건에서 중단](docs/reports/issue-019-focused-load-collector.md)됐고, 명령 추적을 연결한 별도 새 실행이 통과했다. 첫 중단의 정확한 원인은 미확정이며 재검증 성공을 원인 해결이나 통제된 성능 개선으로 해석하지 않는다.

[별도 20건 실험](docs/reports/issue-019-final-settlement-observation.md)에서 최종 DB 가시성을 관측했다. 초기 [브라우저 순차 20건](docs/reports/issue-019-browser-result-latency.md)의 화면 관측 P95는 2,938ms로 2초 기준에 미달했다. 이후 [Outbox 간격 대조](docs/reports/issue-019-outbox-delay-aba.md)에서는 1,000ms 조건의 약 2.93초가 100ms 조건에서 431ms로 줄었지만 유휴 조회 빈도와 DB CPU는 늘었다. [로컬 프로필 100ms 적용 확인](docs/reports/issue-019-local-outbox-delay.md)에서는 P95 430ms를 확인했다. 서로 다른 실험을 동시 부하 SLO로 합치지 않으며 자동화 polling 비용도 포함한다.

[두 사용자 동시 제출 10회](docs/reports/issue-019-concurrent-snapshot-fix.md)에서는 요청 20건과 SQL 대조가 모두 완료됐고 화면 수렴 관측 P95는 443ms였다. 개인 메시지의 최신 snapshot과 요청별 정산을 혼동한 초기 관측 실패를 재현·수정했다. 두 건씩 겹친 제한된 실험이며, 20건 전체 동시 부하나 AWS SLO로 일반화하지 않는다.

초기 E2E 시간 초과 2건은 [세 번의 재시작 관측](docs/reports/issue-019-startup-observation.md)에서 재현되지 않았고 원인은 미확정이다. 공통 검증은 `make verify`로 실행하며, 실제 서비스를 연결하는 통합·브라우저 E2E와 부하·AWS 검증은 합성 UI CI와 분리한다.

AWS는 상시 운영하지 않는다. 별도 승인 뒤 짧게 생성하고 배포·기능·비용을 확인한 뒤 삭제하는 계획이다. 실제 AWS 계정에서 실행한 결과는 아직 없다.

상세 설계와 증적 상태는 [포트폴리오 문서 구성과 증적 목록](docs/specs/issue-021-portfolio-docs.md)을 기준으로 한다.
