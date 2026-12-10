# #537 Auction·Catalog 독립 이미지 롤백

이 절차는 AWS 실행이 아닌 **모의 검증과 승인 후 작업 계약**이다. 실제 중단·Plan·Apply는 [#356](https://github.com/dev-baek/bidflow/issues/356)의 별도 승인 범위다.

## I · 한 서비스씩 복구

1. [Catalog 신규 쓰기 보류](issue-537-catalog-write-hold.md)를 적용하고 진행 중인 요청과 Outbox를 확인한다. 두 DB의 데이터·스키마 및 관련 Kafka 그룹의 모든 파티션 오프셋을 일관된 시점에 읽어 비교용 증적을 만든다. 트래픽이 계속 흐르는 동안의 정상적인 오프셋 증가를 롤백이 일으킨 변화와 혼동하지 않는다. 비교 구간은 합성 데이터와 쓰기/소비가 안정된 검증 창으로 제한한다.
2. 원래 개방에서 검토한 릴리스와 최초 전환 증적은 유지한다. 최초 `PAUSED` 증적은 **과거 전환 기록**이며 현재 상태를 `PAUSED`로 되돌리거나 기존 Auction을 켜지 않는다. 현재 상태는 이미 `RETIRED`이고 Catalog 쓰기가 보류 상태여야 한다.
3. `split_service_recovery`에 대상 서비스 하나(`auction` 또는 `catalog`), 그 서비스의 digest URI, `held`, 원래 `release_fingerprint`, 호환성 증적의 `compatibility_sha256`, `phase="RETIRED"`, `catalog_writes_held=true`를 지정한다. SHA-256은 운영자가 검토한 증적의 참조이며 Terraform이 이미지 내용이나 DB 상태를 판정하지 않는다. Auction은 V16 쓰기 보류를 지키는 이미지, Catalog는 현재 DB·이벤트 계약과 호환되는 이미지만 허용한다.
4. 대상의 **현재 digest**로 `held=true`를 먼저 적용한다. 기존 분리 ASG 및 종료되지 않은 인스턴스 조회에서 희망/최대 용량과 잔여 인스턴스가 0인 것을 확인한 뒤에만 이 입력에서 대상 digest를 변경한다. 다른 서비스는 1대와 원래 digest를 유지한다. Auction 복구 시 공개 증적을 먼저 내리고 공개 검증 중단 창을 사용한다. Catalog 복구에는 Auction의 공개 대상 설정을 바꾸지 않는다.
5. 새 버전과 digest 표시가 모두 반영된 뒤 같은 digest로 `held=false`를 요청한다. Auction의 이미지를 바꿨다면 `split_public_readiness_fingerprint`로 새 건강 증적을 수집하고 나서 공개 경로를 다시 연다. Catalog 쓰기는 별도 검증·승인 없이 재개하지 않는다. 복구된 digest를 유지하는 동안 recovery 입력을 임의로 제거하지 않는다.

## T · 비교 기준

- 저장된 [Terraform JSON 계획](https://developer.hashicorp.com/terraform/internals/json-format)의 **digest 교체 단계**에서는 대상 서비스의 Launch Template·ASG에만 in-place update를 허용한다. 대상 ASG는 교체 전후 0, AMI는 동일해야 한다. 다른 서비스, 네트워크·리스너, DB·Kafka·OpenSearch 관련 변경, 재생성·리소스 드리프트는 거부한다.
- `node scripts/check-split-rollback-isolation.mjs auction plan.json before.json after.json` (또는 `catalog`)은 계획과 증적 파일만 읽는다. 비교 증적은 `auctionDb` 및 `catalogDb` SHA-256, `offsets` 객체(키는 그룹/토픽/파티션, 값은 64비트 정밀도를 보존하는 10진수 문자열), `auctionPhase`, `catalogWritesEnabled`를 담는다. 승인 시 반드시 전체 파티션·동일 스냅샷 범위인지 확인한다. 내용이나 ARN을 공개 로그에 남기지 않는다.
- 이 비교는 대상이 정지된 교체 구간의 데이터 보존을 확인한다. 재기동 이후 정상 소비로 인한 오프셋 증가, 실제 AWS 앱 부팅·호환성·무중단, 데이터 복원은 증명하지 않는다. `RETIRED`를 되돌리거나 오프셋을 리셋해서 복구하지 않는다.

## 검증 결과

- Terraform 모의 상태에서 Auction·Catalog를 차례로 보류하고 각각 이전 digest로 교체했다. 교체 계획은 매번 해당 서비스의 Launch Template·ASG 두 개만 변경했으며, 다른 서비스의 digest·용량은 유지됐다. 같은 digest로 대상 서비스를 재시작하는 모의 테스트도 통과했다.
- 별도 로컬 PostgreSQL·Kafka에 합성 데이터를 넣고 모의 교체 전후의 증적을 비교했다. 두 DB의 비교 행 해시는 같았고, 검증용 `bid-settlement`, `catalog-auction-result`, `search-service-v1` 그룹의 파티션 오프셋은 각각 `1 → 1`이었다. 실제 서비스나 AWS에서 롤백한 결과는 아니다.
