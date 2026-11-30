# [Issue #410] 독립 Search 서비스와 검색 API 호환

- 상태: 구현 전 검토. [#410](https://github.com/dev-baek/bidflow/issues/410)에서 독립 실행·색인·조회까지 검증한다.
- 선행 사양: [#408 MSA 전환 ADR](issue-408-msa-transition-adr.md), [#409 검색 공개 상태 이벤트와 Outbox](issue-409-search-state-event.md).
- 후속 범위: 초기 데이터 이관, 검색 요청 전환 및 롤백은 [#411](https://github.com/dev-baek/bidflow/issues/411)에서 진행한다.

Search는 Auction이 확정해 Kafka로 보낸 공개 상태만 읽어 자체 OpenSearch 색인을 만든다. 입찰·정산의 원본 상태는 여전히 Auction에 있다. 이번 단계에서는 두 검색 경로를 나란히 실행하고, 기존 웹 요청은 Auction의 검색 API를 계속 사용한다.

## B. 독립 실행과 API

- 같은 저장소에 별도 Spring Boot 모듈 `:search-runtime`을 두고 독립적으로 빌드·시작·중지한다. 이벤트 계약은 `:event-contract`를 재사용한다. Auction의 런타임·JDBC 어댑터, PostgreSQL 자격 증명, 공유 소비 이력 테이블에는 의존하지 않는다.
- Search의 `GET /api/v1/listings/search`는 기존 요청과 응답 계약을 유지한다. 검색어, 카테고리, 상태, 가격 범위, 마감 조건, 정렬, 페이지 크기, 커서를 지원한다. 기존 응답의 필드·타입, 정렬 동률 시 `productId` 순서, `INVALID_SEARCH_QUERY`(400)와 `SEARCH_UNAVAILABLE`(503)를 유지한다.
- 커서는 같은 검색 경로에서 같은 조건으로 다음 페이지를 요청할 때 사용하는 불투명 값이다. 기존 색인에서 발행한 커서를 새 색인에 넘길 수 있다는 보장은 하지 않는다. 전환 시 기존 커서의 처리는 #411에서 정한다.
- 응답은 사진 존재 여부(`hasThumbnail`)만 제공한다. 이미지 자체는 기존 Auction 경로에서 가져오며 Search에는 이미지 저장소 권한을 주지 않는다.

## D. 색인 소유권과 버전

- Search가 자기 매핑과 색인 `bidflow-search-v1`, 조회·쓰기 별칭 `bidflow-search-read` / `bidflow-search-write`를 관리한다. 기존 `bidflow-products*`에는 쓰지 않는다. 쓰기는 별칭을 필수로 두어 오타로 임의 색인을 만들지 않는다. 문서 ID는 이벤트의 `productId`다.
- 공개 상태가 오면 문서 전체를 교체한다. 비노출 상태도 삭제하지 않고 `productId`, `searchVersion`, `searchable: false`만 담은 문서로 교체한다. 검색 쿼리는 항상 `searchable: true`를 필터링한다. 종료 상태의 버전을 보존해야 늦은 공개 이벤트가 경매를 다시 노출하지 못한다.
- [OpenSearch 외부 버전 관리](https://docs.opensearch.org/latest/api-reference/document-apis/index-document/)에서 `version_type=external`을 사용한다. 문서에는 원본 `searchVersion`을 저장하고 OpenSearch에는 `searchVersion + 1`을 전달한다. Kafka 이벤트는 1부터 받으며 후속 스냅샷의 초기 버전 0을 위한 여지를 남긴다. 덧셈이 범위를 넘으면 입력 오류로 처리한다.
- 같은 버전이나 더 낮은 버전이 거부되어도 기존 상태는 바뀌지 않는다. 이 쓰기의 외부 버전 비교에서 나온 `version_conflict_engine_exception`만 정상 무시로 처리한다. 그 외 409를 포함한 실패는 색인 성공으로 간주하지 않는다.

## I. Kafka 소비와 로컬 실행

- `search-state-event`를 전용 그룹 `search-service-v1`로 소비한다. 로컬에서 첫 시작에 유효한 커밋 위치가 없으면 보존된 최초 오프셋부터 읽는다. 보존 중인 이벤트만으로 기존 상품 전체를 복원할 수 있다고 가정하지 않는다.
- 이벤트 봉투·키·버전·허용 필드를 먼저 검증한다. 레코드 단위로 색인이 성공했거나 위에서 정의한 버전 충돌로 무시된 경우에만 오프셋 커밋을 허용한다. 색인 직후 커밋 전에 프로세스가 종료되더라도 재수신으로 상태가 되돌아가면 안 된다.
- OpenSearch 타임아웃, 429, 5xx는 횟수를 제한해 재시도한다. 재시도 소진, 잘못된 이벤트, 그 밖의 색인 실패에서는 소비를 중지하고 실패 오프셋 및 뒤의 오프셋으로 넘어가지 않는다. 기본 오류 처리기가 레코드를 건너뛰거나 커밋하지 않는 것을 검증한다. 로그에는 위치(토픽·파티션·오프셋), 오류 유형, 검증 가능한 경우 이벤트 ID만 남긴다. 새 DLT나 자동 재처리 경로는 추가하지 않는다.
- 로컬 Compose에서 OpenSearch와 기존 Kafka를 사용하며, Search는 별도 선택형 프로필로 기동한다. 제안 로컬 조회 주소는 `127.0.0.1:8081`이고 기존 Auction 주소는 유지한다. 소비가 중지됐거나 Kafka·OpenSearch를 사용할 수 없는 상태는 준비되지 않은 것으로 표시한다. 프로세스 생존 여부와는 구분한다.
- AWS 리소스를 만들거나 설정하지 않는다. 프론트엔드, 기존 라우팅과 기존 검색 색인·소비자는 그대로 둔다.

## T. 완료 기준

- Auction DB 환경 변수와 자격 증명 없이 Search만 빌드하고, Kafka·OpenSearch가 있는 로컬 Compose에서 시작한다. Search만 중지·재시작해도 Auction API와 기존 검색이 유지되는지 확인한다.
- 공개 v1 → 공개 v3 → 중복 v3 → 지연 v2 → 비노출 v4 → 지연 v3을 투입한다. 색인 버전은 감소하지 않고 비노출 v4에는 공개 상세가 남지 않아야 하며, 실제 검색 결과에도 나타나지 않아야 한다.
- Kafka·OpenSearch 통합 테스트에서 색인 성공 후 미커밋 재시작, 잘못된 이벤트, 재시도 소진을 검증한다. 재시작 시 재전달은 상태를 바꾸지 않고, 실패 레코드 다음의 정상 레코드까지 건너뛰어 커밋하지 않아야 한다.
- 같은 데이터로 기존 API와 새 API를 대조한다. 빈 결과, 필터·정렬·커서 다음 페이지, 잘못된 요청, OpenSearch 장애를 포함한다. 사진 존재 여부는 내려주되 이벤트 및 응답에 비공개 필드가 들어가지 않는지 검증한다.
- 독립 빌드와 단위·통합 테스트를 기존 `make verify` / `make verify-integration` 경로에 연결한다. 초기 스냅샷, 실제 라우팅 전환 및 롤백 검증은 #411로 남긴다.
