# #537 Auction·Catalog 최초 전환 사전 점검

범위: 첫 전환의 읽기 전용 증적 검사와 사설 시작 조건. 실제 AWS 접속·중단·레거시 퇴역·공개 대상 전환은 하지 않는다. 이 점검은 [#356 실제 검증](https://github.com/dev-baek/bidflow/issues/356)의 별도 승인을 대신하지 않는다. [사설 Search 먼저 시작](issue-537-split-activation-gate.md)하는 단계에는 이 최종 중단 증적이 필요하지 않다.

## D/B · 왜 동시에 켜지 않는가

기존 Auction 런타임과 분리 Auction은 거래 DB와 `bid-settlement`, `realtime-projection`, `auction-finalization`, `auction-notifications` 그룹을 공유한다. HTTP 트래픽을 없애더라도 기존 스케줄러와 소비자는 실행 중일 수 있다. 두 런타임이 동시에 동작하면 서로 다른 버전이 같은 그룹의 일부 메시지와 같은 DB 쓰기를 나눠 처리할 수 있다. 기존 검색 소비자 `search-projection`도 레거시 검색 이벤트의 정리가 끝났는지 확인한다. Search의 독립 `search-service-v1` 그룹은 이 중단 대상이 아니다.

## I · 순서와 중단 조건

1. 검증 창과 일시적인 공개 API/WS 중단을 승인받고 합성 데이터만 사용한다. [#502](issue-502-catalog-cutover-guard.md)의 DB 게이트를 `PAUSED`로 두고 Auction 신규 유입을 중지한다. Catalog 신규 쓰기는 닫는다.
2. 기존 런타임으로 미발행 Outbox와 그룹의 backlog를 정리한 뒤 기존 Auction을 중단한다. 기존 인스턴스가 완전히 종료된 **이후** Outbox와 그룹을 다시 읽는다. 마지막 스케줄러 실행으로 새 미발행 이벤트나 lag가 생겼다면 분리 런타임을 시작하지 않는다. 레거시는 아직 `PAUSED`이므로, 별도 승인된 창에서만 레거시를 다시 켜고 drain을 재시도할 수 있다. 두 버전을 동시에 실행하지 않는다.
3. 익숙한 검사 결과라도 증적 출처·수집 시각·리소스 식별자·현시점 상태를 대조한다. 통과는 사설 시작 후보일 뿐이다. 실제 사설 Auction/Catalog readiness와 공개 내부 경로 차단을 별도로 관찰하고, 쓰기 개방 시점에는 Catalog가 보호된 Auction 퇴역 경로에서 `RETIRED`를 확인하도록 한다.
4. `RETIRED` 이후 장애 복구는 호환 이미지로 서비스를 되돌리거나 신규 쓰기를 보류한다. 레거시 쓰기 재개, DB 덮어쓰기 또는 Kafka 오프셋 리셋으로 해결하지 않는다.

## T · 오프라인 증적

`node scripts/check-split-cutover.mjs cutover.json`은 다음 필드를 검사한다. 읽기만 하며 네트워크 호출을 하지 않는다.

| 필드 | 수집 및 통과 기준 |
| --- | --- |
| `database` | [읽기 전용 SQL](../../infra/local/catalog-db/inspect-auction-cutover.sql)의 1행 JSON. 승인된 `bidflow`의 `phase`는 `PAUSED`, `pendingOutbox`와 `pendingLegacyListing`은 0. 본문과 행 ID는 수집하지 않는다. |
| `legacyRuntime` | 정확한 ASG 이름 `bidflow-verification-application`과 `desiredCapacity`, `maxSize`, `instances`가 모두 0. 종료 중·대기 중 인스턴스까지 확인한다. ASG가 없어졌다면 이전 소속 인스턴스가 모두 종료됐음까지 확인한 뒤에만 0으로 기록한다. 조회 실패를 0으로 바꾸지 않는다. |
| `groups` | 위 네 그룹별 `members`와 `lag`가 모두 0. 승인 클러스터에서 [그룹 멤버 및 오프셋](https://kafka.apache.org/39/operations/basic-kafka-operations/)을 따로 읽고 필요한 파티션을 모두 확인한다. 미존재 그룹 또는 미확인 오프셋은 0이 아니다. |

결과는 `SPLIT_CUTOVER_SNAPSHOT_MATCHED` 또는 실패 코드(종료 코드 1)다. 파일 일치만 평가하며 실시간 상태, 승인 진위나 공개 전환 권한은 판정하지 않는다. 실제 준비 시 수집 시각·환경·릴리스 지문과 함께 별도 제한된 경로에 증적을 남긴다.

## I/T · Terraform 사설 시작

- 준비·검토·Search 기동을 별도 단계에서 완료한다. 기존 경매 런타임을 중단한 다음, 검토 지문을 `releaseFingerprint`에 포함한 위 JSON의 **상태와 건수만** `split_transaction_start_snapshot`에 넘긴다. IP 목록, 이벤트 본문, 인증값, Secret은 입력하지 않는다. 이 입력의 기본 `null`에서는 Auction/Catalog 용량을 0으로 유지한다.
- 기존 런타임 구성이 꺼져 있고, 승인된 검증 계정·리전에서 기존 ASG와 종료되지 않은 소속 EC2 인스턴스가 실제 조회 결과에 없어야 한다. 같은 계획에서 기존 ASG를 삭제해 이 조건을 충족하는 방식은 금지한다. 조회 오류나 누락을 성공으로 취급하지 않는다. 이 조회는 기존 인스턴스에만 적용하며 DB/Kafka 증적의 최신 상태는 운영자가 다시 확인한다.
- Search의 기존 ASG에 이미 희망 용량 1이 설정되어 있어야 한다. 세 ASG의 digest와 각각의 사설 대상 그룹을 검증한 뒤 Auction·Catalog 희망/최대 용량을 1로 요청한다. Search 지표와 실제 readiness는 별도 확인한다. 공개 리스너의 기본 대상과 내부 경로 차단은 변경하지 않는다. 기존 ASG를 중단한 뒤 공개 대상 전환 전까지 기존 공개 API/WS는 사용 불가 상태일 수 있으며, 이 범위를 검증 창에 반영한다.
- 사설 시작은 `RETIRED` 전환이나 Catalog 쓰기 개방이 아니다. 공개 컷오버와 `RETIRED` 이후의 호환 이미지로 재시작할 조건은 별도 작업이다.
