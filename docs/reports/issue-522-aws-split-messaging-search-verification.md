# #522 분리 서비스 이벤트·검색 검증 결과

2026-12-08 JST, #530·#531·#532가 병합된 `8195675`에서 실행했다. [#522 사양](../specs/issue-522-aws-split-messaging-search.md)의 AWS 설정 대역과 로컬 분리 여정을 별도로 확인했다. 기본 개발 환경과 AWS에는 연결하지 않았다.

| 검증 | 관측 |
| --- | --- |
| Auction 중단과 접수 복구 | 브라우저가 `202 PENDING`을 받은 뒤 새로고침·같은 판매자 재로그인으로 같은 접수를 확인했다. Auction 프로세스를 정지했을 때 조회 연결 실패를 관측했고, 리스너를 켜서 재시작하자 같은 키와 같은 접수가 `CREATED`로 바뀌었다. 등록 POST는 1회, 검색 결과는 같은 경매 1건이었다. |
| Search 중단 중 거래 | 별도 사례에서 검색과 상품 사진이 정상임을 먼저 확인하고 Search 프로세스를 정지했다. 공개 검색은 `503 SEARCH_UNAVAILABLE`, 공개 경매 상세는 `200`이었다. 검색이 계속 503인 동안 12,000원 직접 입찰 승인과 낙찰을 확인했다. 판매자·입찰자는 같은 공개 낙찰가를 봤고, 본인 낙찰 결과는 입찰자에게만 보였다. |
| Search 재시작과 데이터 대조 | 같은 DB·브로커·인덱스를 사용해 Search를 재시작했다. 검색은 `200`으로 돌아왔고 종료된 상품은 결과에 없었다. OpenSearch 문서에서 `searchable=false`와 외부 버전이 `searchVersion + 1`임을 확인했다. |
| 격리 DB 확인 | 읽기 전용 SQL로 각 사례의 Catalog 접수·사진·발행된 요청과 Auction 생성 결정·경매·발행된 결과를 각각 1건 확인했고 양쪽 등록·상품 식별자가 일치했다. 거래 사례의 승인된 요청·원장·`SOLD` 결과는 각각 1건이고 낙찰가는 12,000원이었다. |

Chromium 2건이 통과했다. AWS 모드의 IAM·SigV4·잘못된 설정 거부는 기존 구성·SDK 대역 테스트 범위다. 토픽 장애 시 Outbox 보존, 중복 생성 방지, OpenSearch 실패 시 오프셋 보존은 [#530](https://github.com/dev-baek/bidflow/pull/530)·[#532](https://github.com/dev-baek/bidflow/pull/532)의 별도 Docker 통합 테스트와 구분한다.

## 재실행

[#507의 절차](issue-507-local-split-marketplace-journey.md#재현-절차)에 따라 격리된 Compose 프로젝트와 세 런타임을 사용한다. 브라우저 명령에 `BIDFLOW_E2E_CATALOG_SEARCH_OUTAGE=1`을 더한다. 이 옵션은 `BIDFLOW_E2E_CATALOG_JOURNEY=1` 및 루프백 HTTP에서만 동작한다.

1. 첫 사례의 `CATALOG_JOURNEY_STOP_AUCTION` / `CATALOG_JOURNEY_START_AUCTION` 신호에는 #507과 같이 응답한다.
2. 두 번째 사례의 `CATALOG_JOURNEY_STOP_SEARCH` 신호에서 **이번 실행의 Search 프로세스만** 종료한다. Auction, Catalog, Kafka, OpenSearch는 둔다. 테스트가 503과 상세 조회·입찰·마감을 검증한다.
3. `CATALOG_JOURNEY_START_SEARCH`에서 같은 브로커·루프백 포트·OpenSearch로 Search를 다시 띄운다. 테스트가 검색 복구 및 종료 상품 제외를 검증한다. 두 사례의 DB와 최종 문서를 읽기 전용으로 대조한다.

실계정 MSK·OpenSearch 권한, 사설 HTTPS/DNS, 운영 데이터 및 배포 전환은 검증하지 않았다. 로컬 통합 결과를 실제 AWS 성공으로 간주하지 않으며 #523/#524는 별도다.
