# #522 독립 Catalog·Search의 MSK와 OpenSearch 연결

기준: [#520 AWS 분리 배포](issue-520-aws-split-deployment.md), [#521 등록·사진 경계](issue-521-aws-catalog-boundary.md), [#410 독립 Search](issue-410-independent-search-service.md). 앱·로컬 대역 검증 사양이다. IAM·사설 네트워크 조립은 #523, 계정 실행은 #356의 별도 승인 범위다.

## B/D · 이벤트 책임과 순서

| 서비스 | 읽는 Kafka 범위 | 쓰는 Kafka 범위 |
| --- | --- | --- |
| Auction | 기존 거래 그룹 + `auction-creation-command` / `auction-catalog-creation` | 기존 거래 이벤트 + `auction-creation-result`, `search-state-event`, 생성 요청 실패 토픽 |
| Catalog | `auction-creation-result` / `catalog-auction-result` | `auction-creation-command`, 생성 결과 실패 토픽 |
| Search | `search-state-event` / `search-service-v1` | 없음. 실패한 이벤트는 반영됐다고 커밋하지 않는다. |

- 기존 Kafka 토픽·그룹을 유지한다. 생성 요청·결과와 공개 검색 상태의 파티션 키는 기존대로 **상품 ID**이며 입찰 이벤트의 키는 변경하지 않는다. Catalog 접수와 생성 요청 Outbox는 한 트랜잭션이며, Auction 결정·경매·결과/검색 Outbox도 한 트랜잭션이다. 재전달은 기존 등록 ID·이벤트 계약으로 수렴하고, `CREATED`와 `REJECTED`를 바꿔 덮지 않는다. 기존 단일 앱의 거래 경로는 그대로 유지한다.
- 세 런타임이 동일한 검증 MSK 클러스터를 사용하되, 각 실행 역할에 필요한 토픽·그룹만 허용한다. 기존 Auction의 `SASL_SSL`과 `AWS_MSK_IAM` 설정을 기준으로 한다. 빈 브로커, 로컬 기본값, 비인가 보안 설정을 거부하고 자동 토픽 생성을 끈다. 프로듀서의 멱등 발행은 유지하고 클러스터 권한까지 필요한 범위는 [MSK 권한 계약](https://docs.aws.amazon.com/msk/latest/developerguide/kafka-actions.html)으로 대조한다. 편의를 위해 전체 토픽·그룹으로 넓히지 않는다.
- 토픽·실패 토픽 및 파티션 준비는 사설 임시 운영 역할의 책임이다. DLT 발행이 실패하면 처리 성공으로 기록하지 않는다. Audit 증적은 상태·건수·파티션·오프셋만 사용하고 개인 이벤트 본문이나 인증값은 기록하지 않는다.

## I · Catalog 쓰기 전환

- **기본은 보류다.** #521에서 마련한 Catalog 읽기 모드는 발행·소비 실패나 미설정이 있어도 스스로 쓰기 모드로 전환하지 않는다. 먼저 AWS 연결을 하지 않는 빈/잘못된 설정 테스트와 AWS SDK/IAM 대역으로 올바른 클라이언트 계약을 검증한다.
- 별도 실행 설정에서만 생성 요청·결과 Listener와 Outbox를 연결한다. 정상적인 운영자 준비·역할·런타임 조립을 확인한 뒤 Catalog 풀의 쓰기를 허용한다. 새 접수 전에 서비스를 인증하고 Auction 게이트가 `RETIRED`임을 확인하는 계약은 그대로다. 순간적인 발행 실패는 접수 실패로 소급하지 않고 Outbox에 남겨 재시도하며, 이전 앱 쓰기로 우회하지 않는다.
- 실행 프로필은 Auction과 Catalog 양쪽에 `verification,catalog-aws,catalog-aws-events,msk`를 지정한다. 기존 DB·API·인증 설정은 유지한다. 양쪽 모두 `BIDFLOW_MSK_BOOTSTRAP_SERVERS`로 Tokyo MSK Serverless 사설 IAM 주소를 명시해야 한다. 잘못된 Kafka 보안 설정은 시작 시 거부하고, 이벤트 프로필을 빼면 접수·새 업로드 서명·Auction의 퇴역 증명은 다시 `503`이 된다. Search는 별도 단계에서 연결한다.
- 배포 준비 확인과 거래의 비동기 진행을 구분한다. `readiness` 또는 Kafka 클러스터에 연결됐다는 사실만으로 토픽별 권한·결과 수렴을 통과 처리하지 않는다. 이후 #523/#524의 배포 보류·활성화에서 서비스별 사설 설정, 토픽·인덱스와 역할을 함께 대조한다.

## S/B · 독립 Search의 AWS 계약

- 기존 공개 검색 URL과 응답을 유지한다. AWS 분리 모드에서만 Auction이 고정 사설 HTTPS 경로의 Search에 요청한다. 클라이언트의 인증 헤더·대상 주소는 Search에 복사하지 않는다. Search 장애는 검색 `503`; 상세·입찰·마감은 영향받지 않고 레거시 색인으로 자동 폴백하지 않는다. 분리 모드에서는 구 색인 소비와 원본 재색인 경로를 격리해 두 색인이 같은 공개 경로를 쓰지 않게 한다.
- Auction에서는 검증 프로필과 함께 `search-aws`를 명시하고 `BIDFLOW_SEARCH_AWS_ORIGIN`에 경로 없는 HTTPS DNS 원점만 지정한다. 검색 API 경로는 코드에서 고정한다. 이 모드에서는 레거시 검색 클라이언트·소비자·재색인 API가 조립되지 않는다. 실제 사설 DNS·네트워크 격리와 활성화는 #523/#524의 별도 배포 검증 범위다.
- Search는 Auction/Catalog JDBC·Redis·S3나 거래 개인 토픽을 사용하지 않는다. 기존 AWS 클라이언트의 [OpenSearch SigV4 서명](https://docs.aws.amazon.com/opensearch-service/latest/developerguide/managedomains-signing-service-requests.html) 방식을 재사용하되, Search가 JDBC 어댑터 모듈에 의존하지 않게 한다. Auction에만 맞춘 기존 응답 필터링은 그대로 복제하지 않는다.
- 독립 Search 런타임은 `verification,search-aws,msk`, `BIDFLOW_MSK_BOOTSTRAP_SERVERS`, `BIDFLOW_SEARCH_AWS_ENDPOINT`, `BIDFLOW_SEARCH_AWS_REGION`을 사용한다. 올바른 Kafka 구성과 운영자가 준비한 두 alias를 확인하지 못하면 시작하지 않는다. 이 모드는 Kafka에서 고정 그룹으로 공개 검색 상태를 읽기만 하며, OpenSearch의 검색과 버전 지정 쓰기를 수행한다.
- 운영 역할이 인덱스·읽기/쓰기 alias와 매핑을 먼저 준비한다. AWS Search 앱은 시작 시 생성/변경하지 않는다. 승인된 alias 조회, 검색, 쓰기 alias 문서 갱신만 허용한다. 서명 테스트는 조회 응답 본문, `require_alias`·`version_type=external`·`version` 쿼리, 정상적인 버전 충돌과 다른 오류의 구분을 확인한다. 성공 또는 확인된 과거 버전만 소비 완료로 세고, 오류 본문은 외부나 로그에 그대로 노출하지 않는다.

## T · 구현 순서와 완료 증적

1. **MSK·생성 흐름:** 구성 대역에서 Auction/Catalog의 프로필·인증·생성 토픽/그룹·DLT 범위를 고정한다. 로컬 Kafka와 격리 DB에서 접수 → 생성 → 동일 결과 수렴, Broker/소비 중단 뒤 복구, 중복 생성 없음과 쓰기 기본 보류를 검증한다.
2. **독립 Search:** 가짜 SigV4 요청·응답과 로컬 OpenSearch에서 alias 준비/미준비, 버전·비노출, 중복/역순, 재연결을 검증한다. 같은 공개 URL이 Search에 연결되고 중단 중 거래가 계속되는지도 확인한다.
3. **완료 점검:** 두 단계의 증적을 #521/#522에 연결한다. 모의 IAM·로컬 Kafka 결과를 실제 MSK 정책·권한 검증으로 바꾸어 기록하지 않는다. 리소스는 만들지 않는다.

실행 결과: [병합 후 분리 서비스 통합 검증](../reports/issue-522-aws-split-messaging-search-verification.md).
