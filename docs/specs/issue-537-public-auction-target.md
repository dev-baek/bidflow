# #537 공개 Auction 대상 그룹 사전 준비

- `prepare_split_public_auction`의 기본값은 `false`다. 보류 분리 구성에서만 켤 수 있다. 켜면 기존 공개 HTTPS 리스너에 별개의 Auction 대상 그룹을 [가중치 0](https://registry.terraform.io/providers/hashicorp/aws/6.73.0/docs/resources/lb_listener)으로 연결한다. 기존 공개 대상은 100을 유지하므로 새 그룹으로 공개 REST/WS를 보내지 않는다. `/internal`·`/api/internal`과 하위 경로는 기존대로 404다.
- 새 그룹은 Auction 포트 8080과 `/actuator/health/readiness`만 검사하도록 구성한다. 공개 ALB 보안 그룹과 분리 Auction 보안 그룹 사이에 TCP 8080 규칙만 추가한다. Catalog·Search의 수신 경계나 사설 Auction 대상 그룹은 바꾸지 않는다.
- 대상 그룹 준비만으로 ASG를 등록하거나 인스턴스·트래픽·쓰기 게이트를 바꾸지 않는다.

## I/T · 가중치 0에서 등록

1. [사설 Auction·Catalog 시작](issue-537-auction-catalog-cutover.md)을 별도로 완료한다. 그다음 `prepare_split_public_auction`을 유지한 상태에서 `register_split_public_auction`을 명시한다(기본 `false`). 기존 분리 Auction ASG의 희망 용량이 1인지 확인하고 나서 공개 대상 그룹 연결을 추가한다. 이 값은 정상 인스턴스가 이미 있다는 증명이 아니다.
2. 사설 대상 연결은 유지한다. 분리 Auction에만 같은 계정·리전의 지정된 공개 그룹을 추가로 허용하고, Catalog·Search는 계속 사설 그룹 하나만 사용한다. 리스너 가중치는 기존 100/신규 0이고 내부 404도 그대로다.
3. 공개 대상 그룹의 상태와 사설 smoke 결과를 확인한 뒤에만 별도 가중치 전환을 검토한다. 분리 Auction의 공개 REST·WebSocket 핸드셰이크는 승인된 가중치 전환 이후 확인한다. 등록을 취소할 때는 가중치 0을 확인하고 먼저 `register_split_public_auction`을 끈다. 기존 공개 그룹이나 사설 연결은 건드리지 않는다.

## T · 공개 전환 전에 검사할 건강 상태

승인된 검증 창의 운영자만 [ASG 조회](https://docs.aws.amazon.com/autoscaling/ec2/APIReference/API_AutoScalingGroup.html)와 [대상 건강 상태 조회](https://docs.aws.amazon.com/elasticloadbalancing/latest/APIReference/API_DescribeTargetHealth.html)를 수행한다. 조회 실패를 빈 배열이나 성공으로 대체하지 않는다. CLI 검사는 로컬 파일만 읽으며 AWS 요청을 보내지 않는다.

- `reviewed.json`: 승인된 배포에서 확인한 `releaseFingerprint`, `publicTargetGroupArn`, `privateTargetGroupArn`. 수집 파일을 복사하는 대신 검토된 환경에서 별도로 확인한다.
- `readiness.json`: 위 세 값과 `observedAt`(UTC ISO 시각), `asg`(ASG 이름, 희망/최대 용량, 연결 그룹·멤버 상태), `publicTargets`/ `privateTargets`(각 응답의 전체 `TargetHealthDescriptions` 배열). 건강 상태 응답 자체에는 원본 그룹 ARN이 포함되지 않으므로 어떤 ARN으로 조회했는지 수집 시 기록한다. 개별 대상 필터로 나쁜 대상을 숨기지 않는다. IP, 토큰, 앱 요청 본문은 수집하지 않는다.
- `node scripts/check-public-auction-readiness.mjs readiness.json reviewed.json`은 5분 이내의 증적, 정확한 그룹 두 개와 `InService`/ `Healthy` 인스턴스 1개, 같은 인스턴스의 공개·사설 8080 건강 상태가 모두 맞을 때만 `PUBLIC_AUCTION_READINESS_MATCHED`를 출력한다. 누락, 지문/ARN 불일치, 향후 시각, 다른 대상·포트·상태 또는 관리 오버라이드는 실패한다.
- 이 결과는 수집 증적의 일치만 나타낸다. 수집 출처와 최신 상태, Catalog/Search의 사설 smoke, 공개 내부 경로 차단, 전환 직전 재확인을 별도로 검토한다. 가중치를 바꾸거나 Catalog의 등록 쓰기를 열지 않는다. 한 대 대상 구성은 무중단이나 자동 복구를 보장하지 않는다.

## I/T · 공개 REST·WebSocket 전환 조건

- 승인된 검증 환경에서만 `split_public_cutover_snapshot`에 검사한 `readiness.json`을 전달한다. 기본값 `null`에서는 전환하지 않는다. 같은 릴리스의 사설 시작과 공개 등록 요청을 유지해야 하며, 실제 ASG 조회에 지정된 공개·사설 그룹이 이미 둘 다 연결되어 있어야 한다. 현재 소속 인스턴스 조회 결과도 증적의 정확히 한 대와 일치해야 한다.
- Terraform은 계획 시점에 수집 시각(최근 5분), 릴리스 지문, 그룹 ARN, 두 그룹의 동일한 8080 정상 대상, ASG 멤버 상태를 확인한다. 요청이 잘못됐거나 건강 상태가 오래됐으면 계획을 오류로 중단한다. 통과하면 기본 전달의 기존 그룹/분리 Auction 가중치만 `100/0 → 0/100`으로 바꾼다. 내부 경로 차단과 사설 리스너는 유지하고 레거시/분리 혼합 전달은 하지 않는다.
- 저장한 계획은 실행 직전 건강 상태를 다시 확인하고, 수집 후 5분이 지났거나 멤버·대상 상태가 달라지면 적용하지 않는다. 계획 시점의 증적은 실시간 건강 보증이 아니다. 적용 후 공개 REST·WebSocket 및 내부 404를 검증한다. 이 변경은 DB 게이트의 `RETIRED` 전환 또는 Catalog 신규 쓰기 개방을 수행하지 않는다.
- 전환 이후 입력을 제거하면 가중치는 `100/0` 준비 상태로 돌아간다. 기존 ASG는 종료된 상태이므로 공개 REST/WS가 중단될 수 있다. 이를 기존 Auction을 재기동하거나 레거시 등록을 다시 열기 위한 수단으로 사용하지 않는다. `RETIRED` 이후에는 호환 분리 이미지 복구 절차를 따른다.

[Catalog 신규 쓰기 개방 및 장애 보류](issue-537-catalog-write-hold.md)는 공개 가중치 전환과 별도다.
