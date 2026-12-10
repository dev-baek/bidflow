# #537 Catalog 신규 쓰기 개방·장애 보류

범위: [공개 Auction 전환](issue-537-public-auction-target.md)과 Catalog 신규 등록 개방을 분리한다. 실제 AWS DB의 스키마·행이나 트래픽은 [#356](https://github.com/dev-baek/bidflow/issues/356) 승인 없이 변경하지 않는다.

## S/B · 사용자와 서비스 동작

- AWS 분리 모드의 새 업로드 서명과 등록 POST는 이벤트 프로필, 기존 내부 인증, Auction DB의 `RETIRED` 및 `catalog_writes_enabled=true`가 모두 필요하다. Catalog는 기존 사설 확인 경로의 `204`를 매 요청마다 검증한다. DB 오류·누락·보류·사설 응답 실패 시 신규 쓰기는 캐시되지 않는 `503`이다. 유효한 내부 인증만으로 보류를 우회할 수 없다.
- 이미 접수한 등록의 조회와 기존 이미지·경매·입찰은 쓰기 스위치에 의존하지 않는다. 접수 조회는 기존 Cognito·퇴역 조건을 유지한다. Outbox 발행과 결과 소비는 계속 진행한다. 쓰기 보류는 이미 검증을 통과한 진행 중 요청을 강제 취소하지 않으므로, 운영자는 변경 이후 진행 중 요청의 완료 여부를 별도로 대조한다.
- 로컬 `catalog-cutover` 동작은 그대로다. AWS용 보류 정책이 로컬 등록 여정의 개방 조건을 바꾸지 않는다.

## D/I · 먼저 보류하고 명시적으로 열기

1. [#543](issue-543-split-database-preparation.md)의 Auction DB 소유자가 Flyway V16을 적용하고, 새 열이 모든 기존 상태에서 기본 `false`인지 확인한다. 실행 역할에는 게이트 수정 권한을 부여하지 않는다.
2. 공개 REST·WebSocket, 내부 경로 차단, Catalog 계약 및 발행·소비를 확인한 뒤 권한 있는 운영자가 `PAUSED → RETIRED`를 먼저 확정한다. 이때도 신규 쓰기는 보류다.
3. 별도 승인 시에만 Auction DB의 단일 게이트 행을 `catalog_writes_enabled=true`로 설정한다. 대상 행은 현재 `RETIRED`여야 하고 수정 건수는 정확히 1이어야 한다. DB 제약으로 다른 상태에서의 개방을 거부한다. 합성 요청으로 접수와 수렴을 확인한다.

## T · 안전한 장애 복구 범위

- 신규 접수에 문제가 있으면 Auction DB 소유자는 `RETIRED`를 유지하고 `catalog_writes_enabled=false`만 적용한다. 레거시 등록을 다시 열지 않고 기존 접수·원장·Outbox·Kafka 오프셋을 보존한다. 원인이 해결된 뒤 승인에 따라 같은 스위치만 다시 열 수 있다.
- 이미지 복구 시에는 **V16 쓰기 보류 정책을 지키는** 호환 Auction 이미지와 현재 Catalog 이벤트·DB 계약에 맞는 digest만 후보가 된다. 퇴역만 읽는 이전 Auction 이미지로 돌아가면 보류 정책을 무시하므로 허용하지 않는다. 호환 digest가 없으면 쓰기 보류를 유지한다. [독립 롤백 사양](issue-537-independent-rollback.md)에서 서비스별 교체 및 비교 기준을 정한다.
