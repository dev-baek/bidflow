# [#412] Catalog 분리: 상품 접수와 경매 생성 계약

- 상태: 검토 요청. 문서 병합은 로컬 구현 사양 합의이며 배포 승인이 아니다.
- 기준: [#408 서비스 분리 ADR](issue-408-msa-transition-adr.md), [#409 검색 공개 상태 계약](issue-409-search-state-event.md), [#46 기존 등록 계약](issue-046-listing-registration.md). 구현 [#413](https://github.com/dev-baek/bidflow/issues/413), 화면·E2E [#414](https://github.com/dev-baek/bidflow/issues/414).

현재 `JdbcListingRegistrationRepository`는 상품·사진·경매·등록 멱등 기록·Outbox를 한 PostgreSQL 트랜잭션에 저장한다. `JdbcAuctionDetailSnapshotReader`, `JdbcPublicAuctionImageReader`, `JdbcSearchProjection`, `JdbcProductSearchDocumentSource`도 이 데이터가 한 DB에 있다는 전제에 의존한다. 분리 후에도 Auction은 입찰·마감·낙찰의 원장이다. 바뀌는 경계는 상품 등록과 이미지 소유권이다.

## S. 판매자가 보는 상태

화면 구현의 상태 전이, 브라우저 복구 범위, 테스트 기준은 [#506 상세 사양](issue-506-listing-registration-state.md)을 따른다.

| 상태 | 표시 | 가능한 행동 |
| --- | --- | --- |
| 제출 중 | 상품 접수 중 | 중복 제출 방지 |
| `PENDING` | 상품 접수 완료 · 경매 생성 대기 | 상태 확인. 30초 이후 안내만 지연으로 바꾸며, 성공이나 실패로 추정하지 않는다. |
| `CREATED` | 경매 생성 완료 | 확정된 경매 링크를 연다. 입찰 가능 여부는 상세의 상태·서버 시각을 따른다. |
| `REJECTED` | 경매를 생성하지 못했어요 | 안정적인 거절 사유(예: 시작 시각 경과)를 안내한다. 일정을 조정해 새로 등록할 때만 새 키를 발급한다. |
| 요청 결과를 모름 | 응답을 받지 못했어요 · 상태 확인 중 | 같은 판매자·키로 상태를 조회하거나, 동일한 본문과 키로 다시 제출한다. 새 상품을 만들지 않는다. |

상품 등록 화면에 접수 키를 판매자별로 보존해 새로고침과 응답 유실에서 복구한다. 자동 조회는 로그인·페이지가 활성 상태일 때만 2초에서 최대 10초 간격으로 늦춰가며 실행하고, 종료 상태·로그아웃에서는 중지한다. 키만 보존하고 업로드 서명, 토큰, 이미지 바이트는 추가로 저장하지 않는다. 조회가 실패하거나 `404`여도 접수 실패로 단정하지 않는다. 오래된 응답으로 `CREATED`·`REJECTED`를 `PENDING`으로 되돌리지 않으며, 다른 키나 판매자의 늦은 응답은 버린다.

## D. 데이터와 접근 권한

| 소유자 | 쓰는 데이터 | 다른 서비스가 받는 것 |
| --- | --- | --- |
| Catalog | 상품·이미지 메타데이터와 객체 경로, 판매자별 등록 키와 본문 해시, `registrationId`·생성 상태·거절 코드, Catalog Outbox | Auction은 경매 조건과 공개 상품 요약만 받는다. 이미지 원본은 기존 S3 호환 저장소에 남긴다. |
| Auction | 경매·입찰·낙찰 원장과 `registrationId`별 경매 생성 결정, 상품 표시 스냅샷(`productId`, `title`, `categoryId`, `published`, `hasThumbnail`), 상품별 `searchVersion`, Auction Outbox | Catalog는 생성 결과를 받고 Search는 기존 검색 공개 이벤트만 받는다. |
| Search | OpenSearch 파생 색인 및 검색 소비 그룹 | Catalog와 Auction의 DB 계정이 필요 없다. |

로컬에서는 PostgreSQL 인스턴스 하나를 써도 되지만 Catalog와 Auction은 **서로 다른 DB와 런타임 역할**을 쓴다. 런타임 역할에는 상대 DB `CONNECT`·테이블 읽기·쓰기 권한이 없고, 마이그레이션 역할은 서비스별로 분리한다. Auction의 `productId`는 계약상 참조일 뿐 Catalog에 대한 FK가 아니다. Catalog의 이미지→상품 FK와 Auction의 입찰·결과→경매 FK는 각 소유자 안에서 유지한다. 상품 수정·이미지 교체·재경매는 이번에 도입하지 않는다. 이를 추가할 때는 별도 버전 계약으로 스냅샷 갱신을 설계한다.

## B. HTTP와 비동기 처리 계약

`POST /api/v1/uploads/presign`과 `POST /api/v1/listings`의 URL·등록 요청 본문은 유지한다. 인증된 판매자만 접수하며, 객체 소유권·MIME·크기·업로드 완료 확인은 Catalog 책임이다. 시작가 범위와 UTC 계약은 [#418](issue-418-won-amount-contract.md) 및 현행 도메인 규칙을 유지한다.

| 요청 | 분리 모드 응답 |
| --- | --- |
| `POST /api/v1/listings` + `Idempotency-Key` | 신규 접수 또는 같은 판매자·키·본문 재시도는 `202`와 안정적인 `{registrationId, productId, state, auctionId?, reasonCode?}`. `auctionId`는 `CREATED`에서만 제공한다. |
| 같은 판매자·키에 다른 본문 | `409 IDEMPOTENCY_KEY_PAYLOAD_MISMATCH`, 원본 상태 변경 없음. |
| `GET /api/v1/me/listing-registration` + 같은 `Idempotency-Key` | 200으로 위 상태 응답 반환. `Cache-Control: no-store`, 미등록 또는 해당 판매자의 것이 아니면 `404`. 판매자 ID를 요청에서 대신 받지 않는다. |
| 이미 생성된 구 경로의 키 재전송 | 이관한 원래 해시와 결과를 이용해 현행 `201` 재현. 상태 조회는 `CREATED`로 매핑한다. |

신규 등록의 `201 → 202`는 URL이 같아도 호환되지 않는 성공 계약 변경이다. 기존 모드와 프런트는 유지하고, React가 `201`과 `202`를 모두 처리할 수 있게 된 뒤에만 로컬 등록 경로·업로드 경로를 함께 전환한다. 생성 대기 중에는 경매 상세 링크나 경매 생성 성공 토스트가 없다.

### 왜 이 경계에서 Kafka를 쓰는가

동기 HTTP도 경매를 생성할 수 있지만, Auction 중단이나 응답 유실에서도 이미 접수한 상품을 잃지 않으려면 Catalog에 영속 작업 저장·재시도·결과 확인을 별도로 구현해야 한다. BidFlow는 기존 Kafka와 Outbox를 재사용해 **접수와 실행을 분리하고, 재시작 후 같은 요청을 재처리**할 수 있게 한다. 대안인 DB 폴링은 단일 서비스 작업에는 더 단순하지만 이 경계에서는 상대 DB 접근 또는 별도 HTTP 전달기가 필요하다. 규모나 무손실을 이유로 Kafka를 선택한 것이 아니다. [Apache Kafka 설계 문서](https://kafka.apache.org/39/design/design/)의 파티션·오프셋 모델을 사용하지만 PostgreSQL 쓰기까지 exactly-once라고 가정하지 않는다.

| 토픽 · 생산자 | 타입(스키마 1) | 키 및 payload |
| --- | --- | --- |
| `auction-creation-command` · Catalog | `AuctionCreationRequested` | `productId` 키. `registrationId`, `productId`, 예약한 `auctionId`, `sellerId`, `title`, `categoryId`, `hasThumbnail`, `startingPrice`, `startsAt`, `endsAt`, `acceptedAt` |
| `auction-creation-result` · Auction | `AuctionCreated` / `AuctionCreationRejected` | 같은 `productId` 키. `registrationId`, `productId`, `auctionId` 및 거절의 `reasonCode` |

기존 `EventEnvelope`와 `correlationId`를 재사용한다. ID는 UUID(기존 판매자 ID 제외), 시간은 UTC ISO-8601, 금액은 원 단위 정수다. 토픽 간 전역 순서를 가정하지 않는다. 생키·요청 토큰·이미지 객체 키·서명 URL은 이벤트나 로그에 포함하지 않는다. `sellerId`는 **내부 생성 요청**에만 필요하며 공개 Search에는 전달하지 않는다. Catalog 결과 소비자와 Auction 생성 소비자는 그룹·실패 토픽을 거래 그룹과 분리한다.

1. **Catalog 접수:** 기존 도메인 입력 규칙을 적용하고, 상품·사진·판매자/키/본문 해시·예약한 `auctionId`·`PENDING`·생성 요청 Outbox를 한 트랜잭션에 저장한다. `(sellerId, Idempotency-Key)` 유일 제약이 동시 재시도를 막는다. 경합에서 진 요청은 커밋된 원래 행을 다시 읽고 해시를 비교한다. 실패 시 이미 등록된 사진 객체는 삭제하지 않는다.
2. **Auction 결정:** 내부 메시지의 식별자·일정·바인딩을 검증한다. 최소 시작 지연은 접수 시점 `acceptedAt`으로 검증하고, 최초 결정 시 Auction 서버 시각이 이미 `startsAt`에 도달했다면 `START_TIME_PASSED`로 거절한다. 기존 결정을 찾으면 **현재 시간 재판정 전에** 그 결정을 재사용한다. 한 DB 트랜잭션에서 성공 시 경매·요약·결정 행·결과 Outbox·기존 검색 Outbox를 저장한다. 비즈니스 거절 시 결정 행과 결과 Outbox만 저장한다. `registrationId`와 예약 `auctionId`의 유일 제약, 그리고 저장한 바인딩/요청 지문으로 중복과 위조된 재사용을 구분한다. 같은 ID에 다른 입력은 덮어쓰지 않는다.
3. **Catalog 수렴:** 일치하는 판정만 `PENDING → CREATED/REJECTED`로 반영한다. 동일 판정은 무시하고, 알 수 없는 상관관계나 모순된 판정은 실패로 격리한다. 이미 확정된 행은 되돌리지 않는다. DB 커밋 이후에만 소비 오프셋을 확인 처리한다. 중복 메시지는 상태를 바꾸지 않으며 원장·검색 이벤트를 다시 쓰지 않는다.
4. **장애와 재처리:** Kafka·DB 장애는 미발행 Outbox 또는 브로커 대기로 복구한다. 제한된 자동 재시도 후 전달 실패나 해석 불가 메시지는 실패 토픽으로 보내고 요청 ID로 추적한다. 사용자에게 임의로 `REJECTED`를 표시하지 않는다. 운영자가 커밋·Outbox·실패 원인을 각 소유 서비스의 진단으로 확인한 뒤 같은 계약·ID를 재전달한다. 경매 커밋 뒤 결과 발행만 지연되면 결과 Outbox를 복구한다. 보존 범위 만료를 성공으로 처리하거나 새 ID를 생성하지 않는다.

### 상세·사진·검색

- `GET /api/v1/auctions/{auctionId}`는 Auction의 상품 표시 스냅샷과 거래 원장으로 응답한다. Catalog가 내려가도 제목·현재가·마감·정산과 입찰은 동작해야 한다.
- `/api/v1/auctions/{auctionId}/images` 및 이미지·대표 사진 하위 URL은 유지한다. Auction이 공개 가능 여부를 확인한 뒤 로컬에서 고정된 Catalog 조회 경로로 메타데이터·서명을 요청한다. Catalog는 바인딩과 공개 상태를 검증하고, `CREATED` 전에는 서명하지 않는다. 경매는 생성됐지만 결과가 Catalog에 아직 도착하지 않은 구간 또는 Catalog 연결 실패는 사진 경로만 `503`; 실제 없는·비공개 사진은 `404`, 기존에 있던 이미지 목록·`307`·캐시 금지 계약은 유지한다. 브라우저의 객체 GET/PUT은 계속 직접 전송한다.
- Auction이 [#409](issue-409-search-state-event.md)의 `SearchListingChanged`를 **단독 발행**한다. 생성 전 접수·거절은 노출하지 않는다. 입찰·연장·종료는 Auction DB에서 저장된 요약과 거래를 조합해 `searchVersion`을 증가시킨다. 제품 상태와 검색 버전은 마이그레이션에서 그대로 이관한다. Catalog가 별도 검색 버전을 발급하거나 Search가 양쪽 토픽을 직접 조인하지 않는다. 경매 생성 직후 색인이 사진 확인보다 먼저 보일 수 있으므로 일시적인 사진 실패는 화면에서 대체 이미지로 표시한다.

### #481 Catalog 내부 사진 조회 계약

- **S:** 이 단계에서는 사용자 화면과 공개 Auction URL을 변경하지 않는다. #482가 기존 목록·개별 사진·대표 사진 경로를 Catalog 조회에 연결한다.
- **D:** Catalog DB의 `auction_id → product_id → image_id` 관계와 `display_order`를 조회한다. `registration.state=CREATED`와 `product.status=PUBLISHED`가 모두 참이어야 한다. 사진은 등록 후 불변인 현행 계약을 따른다.
- **B:** 로컬 루프백 전용 `GET /internal/v1/auctions/{auctionId}/images`는 순서가 보존된 `imageIds`를, `GET .../images/{imageId}`와 `GET .../images/thumbnail`은 서명된 객체 URL을 JSON으로 돌려준다. URL 외에 객체 키 필드를 내보내지 않는다. 알려진 `PENDING`은 세 경로 모두 `503`, `REJECTED`·없는 경매/사진·비공개 상품은 `404`다. 각 응답은 `Cache-Control: no-store`이고 이미지 조회에는 경매-상품-사진 바인딩을 다시 확인한다. Catalog 포트는 로컬에서만 열며 이 내부 API는 공개 프록시로 전달하지 않는다.
- **T:** 실제 PostgreSQL·Boot HTTP 테스트에서 PENDING/CREATED/REJECTED, 순서·다른 상품의 사진 ID·서명 호출 여부·캐시 헤더를 확인한다. AWS는 사용하지 않는다.

### #482 Auction 공개 사진 연결

- **S:** 기존 공개 URL과 목록 응답, 개별·대표 사진의 307/no-store/no-referrer를 유지한다. 상세·검색·입찰에는 Catalog 호출을 추가하지 않는다.
- **D:** Auction은 경매 공개 상태와 상품 요약의 Catalog 소유 표시만 읽는다. Catalog DB에 접근하지 않는다.
- **B:** Auction의 `local,catalog-creation` 프로필에서만 127.0.0.1의 Catalog로 연결한다(기본 8082, 격리 실행 시 `bidflow.catalog.images-port`로 포트만 변경). 공개 Catalog 상품만 위임한다. Catalog는 기존 이미지 규칙에 맞는 실제 객체만 서명한다. Catalog 404는 그대로 전달하고 대기 상태·2초 시간 초과·비정상 응답은 503으로 반환한다. Catalog 소유 사진을 레거시 객체로 폴백하지 않는다. 클라이언트의 헤더·쿼리를 전달하지 않고 Catalog의 리다이렉트 응답은 따라가지 않는다.
- **T:** 공개 상태와 소유권 조건, 기존 URL의 200/307/404/503, 연결 중단과 복구를 테스트한다.

### #486 로컬 DB 역할 격리

- **D:** 격리 PostgreSQL에서 DB별 Flyway 소유자와 런타임 계정을 분리한다. 소유자만 스키마를 변경한다. 런타임 계정은 자기 DB의 현재 업무 테이블 DML·시퀀스 사용 권한만 받는다. 상대 DB 접속, 공유 기본 접속 권한, Flyway 이력 접근과 DDL을 허용하지 않는다.
- **I:** 빈 격리 클러스터의 관리 연결로 `infra/local/catalog-db/bootstrap.sql`을 적용하고 각 소유자로 Flyway를 실행한다. 두 서비스의 Flyway가 끝나면 같은 관리 연결로 `grant-runtime.sql`을 적용한다. 이후 런타임은 자기 런타임 계정과 `--spring.flyway.enabled=false`로 실행한다. 신규 테이블이 생기는 이관 뒤에는 런타임 권한 부여를 다시 실행한다. 기존 Compose 기본값은 변경하지 않는다.
- **T:** 실제 PostgreSQL에 현재 두 Flyway 이력을 적용한 뒤 네 계정의 로그인 경계, 업무 테이블 접근과 DDL 거부를 확인한다. 데이터 복사와 롤백은 #487–#488 범위다.

### #487 레거시 데이터 이관

- **D:** 쓰기를 정지한 격리 복사본에서 Auction의 레거시 상품·사진과 등록 키를 한 읽기 전용 스냅샷으로 내보낸다. 상품·경매·사진 UUID, 객체 키와 순서, 공개 상태 및 기존 해시를 그대로 옮긴다. 기존 등록은 합성 `registrationId = auctionId`, `CREATED`, `hash_version=1`로 저장하며 신규 접수는 기본값 `2`를 유지한다. 등록 키가 없는 상품·사진도 복사하지만 경매 연결을 합성하지 않는다. 해당 상품의 라우팅은 전환 검증 전까지 레거시로 유지한다.
- **I:** 두 DB의 소유자가 전송 파일로 작업한다. 대상 반입은 한 트랜잭션이며 건수와 값이 일치하는 재실행만 허용한다. Auction 원장·검색 버전을 변경하거나 Catalog에 Kafka 생성 이벤트를 쓰지 않는다. 이 PR은 스테이징만 한다. #488 전에는 데이터 쓰기 또는 라우팅을 전환하지 않는다.
- **B (#491):** 기존 키는 저장된 해시 버전으로 비교한다. `1`은 레거시와 동일한 바이트 표현으로 재계산하고, 일치 시 과거 POST와 동일한 `201 {productId, auctionId, status: "SCHEDULED"}`를 반환한다. 이 `status`는 원래 접수 결과이며 현재 경매 상태가 아니다. 상태 조회는 기존 키도 `CREATED`다. 버전 `2`는 기존 Catalog `202`와 길이 접두사 해시를 유지한다. 해시가 다르면 `409 IDEMPOTENCY_KEY_PAYLOAD_MISMATCH`이며 기존 키의 일치 재시도에는 시간·업로드 재검증이나 Outbox 쓰기가 없다. 등록 경로 전환은 #488 후속이다.
- **T:** 실제 PostgreSQL에서 해시·ID·키·순서의 보존, 같은 스냅샷 재실행, 불일치·잘린 파일의 원자적 거부, Auction 버전과 양쪽 Outbox의 무변경을 확인한다.
- 독립 Search를 계속 갱신할 소비 경로를 검증한다. [#465](../reports/issue-465-local-search-cutover.md)의 유한 후보 재생을 상시 Search로 취급하지 않는다. 기존 DB를 조회하는 구 검색 색인 소비·재색인 명령을 분리 모드에서 실행하지 않는다. 부트스트랩은 Auction 로컬 스냅샷과 기존 검색 이벤트 계약을 사용한다.

## I. 단계별 로컬 이행과 안전한 되돌리기

1. 독립 Gradle Boot JAR/컨테이너, DB·Kafka 설정, 각 서비스 전용 마이그레이션을 준비한다. Catalog를 꺼도 기존 경매 상세·입찰이 가능하고, Auction을 꺼도 Catalog 접수는 가능해야 한다. **구 등록 또는 신 등록 중 한 쪽만** 쓰기를 받는다. Shadow 검증은 동일한 상품을 실제로 등록하지 않는다.
2. 격리 복사본에서 리허설한다. 구 등록과 이미지·공개 상태 변경을 정지하고, 입찰·마감까지 짧게 멈춘 일관된 기준점에서 Outbox 발행·소비 완료를 확인한다. 마이그레이션 전용 작업으로 상품·사진·등록 키/해시·기존 ID를 Catalog에 복제한다. Auction에는 상품 요약과 마지막 `searchVersion`을 남긴다. `auction → product` FK는 Auction 내부 요약을 가리키므로 유지하고 Catalog DB 교차 읽기는 제거한다. 원본의 과거 경매·입찰·낙찰은 그대로 남긴다. 저장소 이미지의 경로나 기존 공개 URL은 바꾸지 않는다. 기존 등록으로 경매 생성 메시지를 다시 만들지 않는다.
3. 상품·사진/순서·키/해시·경매 ID·공개 플래그·검색 버전과 HTTP 응답을 대조하고, 상대 DB 계정 거부를 확인한다. 구 모드로 되돌릴 이관 전 복사본과 경계를 보존한다. 새 등록을 열기 전에 독립 Search가 새 상태를 지속 반영하고 상세·매체·검색 계약이 맞는지 확인한다. 어긋나면 신규 접수는 열지 않는다.
4. 새 경로가 **아직 신규 접수를 커밋하지 않았다면**, 접수를 차단한 상태에서 이관 전 구 모드·라우팅을 복원하고 구 DB의 데이터와 기존 키 재전송을 확인한 뒤 다시 연다. 이때 경계 이후 입찰·마감 등 거래 원장 쓰기가 있었다면 DB 전체를 과거 복사본으로 덮어쓰지 않는다. 해당 변화가 안전하게 보존되는 복구만 허용한다.
5. 새 경로의 접수 또는 원장 쓰기가 커밋된 뒤에는 구 경로에 쓰기만 다시 켜지 않는다. 접수는 `503`으로 잠시 막고 기존 경매 거래는 계속 제공한다. 새 소유자의 `PENDING`·결정·Outbox를 보존하고 동일 ID로 복구하거나 이 버전의 Catalog/Auction을 다시 올린다. 레거시 쓰기로 돌아가는 역이관·원장 재조합은 이번 검증 범위 밖이다. 정상화 전까지 구 DB로 신규 접수를 자동 폴백하지 않는다.

### #488 검증 분리

- **#494:** 실제 레거시 등록을 격리 DB에 만들고 쓰기를 정지한 뒤 이관한다. Catalog에서는 기존 키의 재시도만 보내며, 소유권 표시 전환 없이 원본 레거시 Auction을 다시 띄워 동일 ID·응답·이미지와 원장 무변경을 확인한다. [실행 결과](../reports/issue-494-catalog-legacy-rehearsal.md).
- **#495:** 등록 소유권 전환과 요청 차단을 검증한다. 새 접수가 커밋된 뒤의 구 등록 복귀는 금지한다. 이 조건은 #494의 쓰기 전 복귀와 구분한다.
  - **#498 (D/B/T):** Auction DB 신규 레거시 등록에는 단일 행 잠금을 적용한다. `LEGACY → PAUSED`는 진행 중인 등록의 커밋을 기다리며, 이후 신규 등록은 전체 롤백 및 `503 LISTING_REGISTRATION_UNAVAILABLE`로 처리한다. `PAUSED → LEGACY`는 Catalog에 쓰기를 열기 전 복귀용이다. `PAUSED → RETIRED`는 비가역이며 런타임 계정은 상태를 수정할 수 없다. 기존 키의 읽기 기반 재시도, 입찰·마감, 상품 생성 이벤트 소비에는 이 잠금을 적용하지 않는다.
  - **#499 (B/I/T):** 레거시를 `RETIRED`로 확정한 뒤에만 Catalog 신규 쓰기를 열고, Catalog 불가 시 구 쓰기로 폴백하지 않는다. 실제 진입점 전환과 장애 시 쓰기 정지는 #498의 범위가 아니다.
    - **#501 (B/T):** Auction의 명시적 격리 프로필에서 presign·등록·상태 조회 세 경로만 대상에 전달한다. Auction DB의 게이트가 `RETIRED`이 아니거나 DB/Catalog 확인에 실패하면 `503`으로 닫는다. 인증된 주체와 해당 키만 전달하며, 대상 주소와 경로는 고정한다.
    - **#502 (B/I/T):** 직접 Catalog 쓰기도 분리 모드에서 게이트를 우회할 수 없게 만들고 실제 두 Boot JAR를 검증한다. [상세 사양](issue-502-catalog-cutover-guard.md). #501은 배포 스위치를 추가하지만 이 검증 전에는 활성화하지 않는다.
- **#496:** 소유권 표시와 독립 Search의 계속 갱신을 검증한다. #494 성공만으로 새 경로를 활성화하지 않는다.
  - **#504 (D/B/I/T):** Catalog가 이관한 등록·상품·사진의 대조 파일을 읽기 전용으로 내보낸다. Auction은 `PAUSED`인 격리 복사본에서 모든 레거시 등록에 대한 ID·키/해시·상품 상태·사진 경로/순서가 일치할 때만, **경매 ID 단위**로 Catalog 사진 조회 표시를 저장한다. 등록 키가 없는 경매에는 표시를 만들지 않는다. 기존 공개 URL, 거래 원장, 저장소 및 검색 버전은 바꾸지 않는다. 비교 실패는 원자적으로 거부한다. 사진 조회 표시 제거는 `PAUSED`에서만 허용하며, 이전 상품/사진 행은 로컬 복구용으로만 유지한다. 표시한 경매는 Catalog 장애 시 사진만 `503`이고 레거시 이미지로 폴백하지 않는다.
  - **#505 (I/T):** 이관 기준점의 Auction 스냅샷을 기존 후보 도구로 가져온 뒤, 별도의 기존 상시 Search 소비자와 결과를 대조한다. 상시 소비 쪽은 생성 시점부터 Kafka 이력을 모두 갖는 격리 브로커로만 시작한다. 마이그레이션은 검색 버전을 바꾸지 않고, 신규 접수·입찰·마감 뒤에는 실제 이벤트와 문서 버전·노출이 일치해야 한다. Search 중단 중 검색만 실패하고 거래는 지속되며, 재시작 후 같은 소비 그룹이 따라잡아야 한다. 유한 후보 색인 자체를 상시 소비로 전환하거나 보존 기간 밖의 이력으로 상시 색인을 복구하는 것은 이 검증 범위가 아니다. [실행 증적](../reports/issue-505-catalog-search-continuity.md).

## T. PR 순서와 완료 기준

| 구현 순서 | 테스트로 증명할 것 |
| --- | --- |
| #413 계약·Catalog 접수 | 순수 검증·상태 전이 단위 테스트부터 작성. `202`·같은 키·다른 본문 `409`·다른 판매자·권한·동시 요청·응답 유실, Outbox 원자성을 확인. |
| #413 Auction 결정·수렴 | 요청 중복·잘못된 바인딩·늦은 최초 요청·커밋 직후 프로세스 종료·결과 중복/지연·실패 토픽 재처리를 PostgreSQL/Kafka 통합 테스트로 확인. 한 경매·한 결정만 남아야 한다. |
| #413 읽기·마이그레이션 | DB 접근 거부, 구 ID·사진·키 호환, 검색 초기/입찰/종료 버전, 이관 대비 및 쓰기 차단·복구를 로컬 Compose에서 확인. |
| #414 화면·사용자 여정 | React/TypeScript reducer와 상태 테스트로 접수·지연·완료·거절·오래된 응답·동일 키 복구를 확인. Playwright로 등록→완료→검색→입찰 및 Auction 중단 후 복구를 검증. |

#412에서는 사양만 확정하고, 구현 #413은 위의 독립적인 검증 경계를 기준으로 서브이슈로 나눈다. Redis에는 등록 상태를 추가 저장하지 않는다. 신규 브로커, 분산 트랜잭션, Realtime Gateway 분리, AWS·k6 실행은 범위 밖이다.

### #469 접수 저장 구현 범위

- `catalog-runtime`의 `db/catalog` 마이그레이션은 Auction과 다른 DB에만 적용한다. `PENDING` 접수 시 상품을 `UNPUBLISHED`로 기록하고, HTTP 노출이나 Kafka 실제 발행은 [#470](https://github.com/dev-baek/bidflow/issues/470)으로 넘긴다. Auction 결과를 소비해서 상태를 확정하는 일은 [#471](https://github.com/dev-baek/bidflow/issues/471) 범위다.
- 신규 접수의 본문 해시는 필드 길이까지 포함해 필드 구분 기호가 입력값에 들어가도 다른 본문을 동일하게 판정하지 않는다. 구 경로의 해시는 바꾸지 않는다. 이관 시 이전 키의 해시 형식을 구분하는 작업은 [#472](https://github.com/dev-baek/bidflow/issues/472)에서 검증한다.

### #470 독립 Catalog 실행과 발행 확인

이 실행 방법은 #587 이전의 검증 증적이다. 현재 Catalog 실행 진입점은 인증된 서비스 간 경계가 구성된 `catalog-aws`만 허용한다. `local-catalog` 환경은 격리된 JVM 통합 테스트에서만 사용하며, 내부 서비스 간 subject 전달과 일반 사용자 인증은 구분한다. 기존 Auction과 웹의 URL 라우팅은 바뀌지 않는다.

```sh
# 저장소 루트. 별도 Compose 프로젝트에서만 실행한다.
export COMPOSE_PROJECT_NAME=bidflow-catalog-dev POSTGRES_PORT=25432 KAFKA_PORT=19092 OBJECT_STORAGE_PORT=18333
export POSTGRES_DB=bidflow_catalog POSTGRES_USER=bidflow_catalog POSTGRES_PASSWORD=bidflow-catalog-local-only
export OBJECT_STORAGE_BUCKET=bidflow-catalog-images
docker compose --env-file /dev/null -f infra/local/compose.yaml up -d --wait postgres kafka object-storage
docker compose --env-file /dev/null -f infra/local/compose.yaml exec -T kafka \
  /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:29092 --create --if-not-exists \
  --topic auction-creation-command --partitions 3 --replication-factor 1

export BIDFLOW_CATALOG_DATABASE_URL=jdbc:postgresql://127.0.0.1:25432/bidflow_catalog
export BIDFLOW_CATALOG_DATABASE_USER=bidflow_catalog BIDFLOW_CATALOG_DATABASE_PASSWORD="$POSTGRES_PASSWORD"
export BIDFLOW_CATALOG_KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:19092
export BIDFLOW_CATALOG_STORAGE_ENDPOINT=http://127.0.0.1:18333
SPRING_PROFILES_ACTIVE=local-catalog ./backend/gradlew -p backend :catalog-runtime:bootRun
```

- `127.0.0.1:8082`에서 기존과 동일한 presign → 직접 `PUT`으로 업로드한 뒤 등록 요청을 보내면 `202 PENDING`을 반환한다. `GET /api/v1/me/listing-registration`에 같은 `X-Actor-Id`와 `Idempotency-Key`를 보내 상태를 확인한다. 다른 판매자의 조회는 404다.
- readiness는 DB 접수 가능 상태를 의미하며 Kafka 발행 성공을 뜻하지 않는다. Outbox를 주기적으로 읽고 Kafka ACK 이후에만 `published_at`을 기록한다. 실패 또는 재시작 시 미발행 행의 `eventId`를 유지한다. 첫 ACK 이후 DB 기록 전 장애는 Kafka 재전달이 가능하다. Auction의 생성 멱등성과 `CREATED/REJECTED` 수렴은 #471의 책임이다.
- 이번 실행은 로컬 Catalog 프로세스 1개를 기준으로 한다. 복수 발행자 동시 실행이나 AWS 설정은 검증하지 않는다. 통합 테스트는 `./backend/gradlew -p backend :catalog-runtime:test --tests '*CatalogHttpOutboxIntegrationTest'`로 실행한다.

### #475 생성 계약과 결정 규칙

- 요청·결과 V1은 `productId` 파티션 키, 정규 UUID, UTC `Z` 시각과 필드 허용 목록을 검증한다. 요청 금액은 10원~10억 원의 JSON 정수다. 결과의 `reasonCode`는 비즈니스 거절(`INVALID_SCHEDULE`, `START_TIME_PASSED`)에만 실리고, 저장 실패·타임아웃은 거절 결과가 아니다.
- 결정 함수에는 Auction 서버가 읽은 시각과 조회된 기존 결정을 전달한다. 동일한 요청의 기존 결정은 현재 시각을 다시 평가하지 않고 반환한다. 같은 등록 ID의 다른 내용은 확정 결정을 덮어쓰지 않는다. 첫 처리의 최소 시작 지연은 `acceptedAt`으로 검사하고, 도착 시각이 시작 시각과 같거나 늦으면 생성하지 않는다. `acceptedAt`이 Auction 서버보다 1분 넘게 미래이면 정상 요청으로 취급하지 않는다.
- 이번에는 순수 결정·계약과 실제 Catalog 발행 데이터의 호환성까지만 검증한다. 결정 행·경매·결과/검색 Outbox의 원자성은 [#476](https://github.com/dev-baek/bidflow/issues/476), 리스너·실패 토픽·Catalog 결과 수렴은 [#477](https://github.com/dev-baek/bidflow/issues/477)에서 연결한다.

### #476 Auction 결정 저장과 검색 버전

- Auction DB의 `product` 행은 Catalog 소유 원본이 아니다. `catalog_has_thumbnail`이 있는 행은 로컬 요약으로만 사용하며 설명·상태 등급·사진 객체 경로를 가지지 않는다. 기존 방식의 상품은 기존 필수 필드와 경매→상품 FK를 유지한다. 구 사진 조회와 구 검색 재색인은 Catalog 요약을 사용하지 않는다.
- 등록 ID와 예약 상품·경매 ID의 유일성을 DB에서 보장한다. 이미 확정된 요청은 저장한 내용과 비교한 뒤 같은 결과 이벤트 ID를 돌려준다. 생성 성공 시 로컬 요약·경매·결정·검색 및 결과 Outbox가 함께 기록되고, 거절은 결정과 결과 Outbox만 남긴다.
- 생성·입찰·종료에서 동일한 상품의 `searchVersion`을 증가시킨다. 검증에서는 `1 → 2 → 3`과 종료 후 비노출을 확인한다. 데이터베이스에서 읽은 원본 스냅샷과 마지막 Outbox 상태도 대조한다. 사진 라우팅·Catalog 소유 데이터 이행은 #472, Kafka 리스너와 결과 수렴은 #477 범위다.

### #477 로컬 Kafka 생성·결과 연결

- 서로 다른 DB를 사용하는 두 서비스를 같은 격리 Kafka에 붙인다. Auction은 기존 로컬 프로필에 `catalog-creation`을 추가하고, Catalog는 `local-catalog,catalog-creation`으로 시작한다. 이 프로필을 외부에 공개하거나 `verification`/`msk`와 함께 사용하지 않는다. 명시적으로 켜기 전에는 소비자가 등록되지 않으며, 기존 브라우저 등록 경로는 그대로다.
- 프로필을 켜기 전에 해당 격리 Kafka에 `auction-creation-command`, `auction-creation-result` 및 두 `.DLT` 토픽을 각각 3 파티션으로 준비한다. 기존 거래 토픽 준비는 그대로 사용한다. DLT는 원본과 같은 파티션에 보낸다.
- `auction-catalog-creation`은 요청 봉투·키를 검증하고 Auction의 기존 생성 저장 트랜잭션에 연결한다. `catalog-auction-result`는 등록·상품·경매 ID가 모두 일치하는 접수를 잠가 `PENDING`에서만 확정한다. 성공은 상품 공개와 접수 상태를 한 트랜잭션으로 반영한다. 같은 확정 결과는 무시하고 모순된 결과는 격리한다.
- 정상 레코드는 DB 트랜잭션이 성공한 뒤에만 처리 완료된다. 계약 오류는 재시도 없이 DLT로, 일시 실패는 1초 간격으로 두 번 재시도한 뒤 DLT로 보낸다. DLT 발행 확인에 실패하면 소스 레코드를 완료로 처리하지 않는다. 늦은 최초 요청의 `START_TIME_PASSED`는 정상 거절 이벤트이지 DLT 대상이 아니다.

[격리 환경 실행과 증거](../reports/issue-477-catalog-kafka-convergence.md)
