# #524 AWS B 도쿄 비용과 #356/#357 승인 인계

산정일 **2026-12-10 JST** · 리전 `ap-northeast-1` · [로컬 배포 증적](../reports/issue-524-aws-b-release-verification.md). 첫 AWS 검증은 Auction·Catalog·Search 독립 배포(B) 한 번이다. 아래 추정은 기존 A 견적을 대체하지만 **계정 접근·생성·삭제 승인이나 청구 확정이 아니다**.

## I · 비용 산정

도쿄 공개 온디맨드 단가(USD). 무료 혜택·할인·크레딧은 적용하지 않는다. **USD 1 = 1,600원**, 세금·환전 변동 여유 **15%**는 계산 가정이다. 첫 창은 유료 리소스 생성부터 정리 완료 목표까지 최대 6시간이며, 표의 리소스를 모두 6시간 유지한다고 보수적으로 가정한다. 이 기간보다 먼저 생성하거나 삭제가 늦어지면 추가 시간이다.

| 항목 | 수량 × 공개 단가 | USD/시간 |
| --- | --- | ---: |
| [EC2 Linux/ARM64][ec2] | 앱 `t4g.small` 3대 + 임시 사설 운영 `t4g.small` 1대 × 0.0216 | 0.0864 |
| [RDS PostgreSQL][rds] | Single-AZ `db.t4g.micro` 1대 × 0.025, DB는 논리적으로 2개 | 0.0250 |
| [ALB][elb] | 공개·사설 2대 × (0.0243 + 평균 1 LCU × 0.008) | 0.0646 |
| [NAT][ec2]·[IPv4][vpc] | NAT 1개 × 0.062 + 공인 IPv4 3개 × 0.005(공개 ALB 2개, NAT 1개 가정) | 0.0770 |
| [MSK Serverless][msk] | 클러스터 1개 × 0.9675 + [9개 토픽](../../infra/kafka/split-topics.json) × 3파티션 × 0.0019 | 1.0188 |
| [ElastiCache Redis][cache] | `cache.t4g.micro` 1대 × 0.025 | 0.0250 |
| [OpenSearch][search] | `t3.small.search` 1대 × 0.056 | 0.0560 |
| 디스크 환산 | [EC2][ec2] 4 × 20 GiB × 0.096 + [RDS][rds] 최대 30 GiB × 0.138 + [OpenSearch][search] 10 GiB × 0.1464 = 13.284 USD/월 ÷ 730 | 0.0182 |
| **합계** | 표의 고정·가정 비용 | **1.3710** |

- 1회 **$5 예비비**: NAT 처리량($0.062/GB), MSK 입·출력 및 저장, AZ 간 전송, T4g CPU 크레딧, S3/ECR, Secrets Manager, CloudWatch 로그·알람, CloudFront·Cognito와 DNS·state의 추가 사용을 포함한다. 테스트 사용자 2명과 합성 데이터만 쓴다. NAT 처리 4 GB, MSK 입·출력 각 1 GB, 로그 1 GB 이하의 소량 검증을 가정한다. 이 비용은 실측도 상한도 아니다. 도메인 구입·별도 유료 인증서/CA·새 유료 네트워크 경로·장기 보존은 견적 밖이며 필요하면 재산정한다.
- **$0.10 전환 예비비**: 기존 런타임이 필요한 경우 `t4g.small` 2대를 최대 2시간 사용하는 계획치(컴퓨팅 $0.0864 + 단기 디스크 여유). 실제 신규 환경에서 필요한 준비는 #356 Plan 전에 확정한다. 빈 DB나 미존재 그룹을 자동으로 drain 성공 처리하지 않는다. 기존 런타임과 분리 Auction은 동시에 실행하지 않는다.
- 6시간: `(1.3710 × 6 + 5.10) × 1,600 × 1.15` ≈ **24,500원**. 정리가 12시간까지 늦어지면 약 **39,700원**, 24시간이면 약 **69,900원**이다. 지연 시나리오는 실행 연장 승인이 아니다.
- 같은 구성을 30일 내내 켜 두면 표의 고정 가정만 약 **182만 원**이다(`1.3710 × 720 × 1,840`, 사용량 예비비·기존 계정 비용 제외). MSK가 시간당 추정의 약 **74%**다. ASG 용량 0이나 EC2 정지만으로 MSK·사설/공개 ALB·NAT 등의 비용이 멈추지 않는다. 월 10만 원은 반복 실행 목표가 아니라 계정 기존 지출을 포함해 확인할 예산이다.
- 단가는 [AWS 공개 가격표의 버전별 지역 파일][price-list]에서 일반 온디맨드 항목을 조회했다. MSK 클러스터·파티션 과금은 [MSK 가격 안내](https://aws.amazon.com/msk/pricing/), IPv4는 [VPC 가격 안내](https://aws.amazon.com/vpc/pricing/) 참고. 실제 Plan의 자원 수량, 해당 계정의 결제 조건·당월 잔액과 다시 대조한다.

## T · 검증 창과 중단 기준

| 시점 | 실행 조건 |
| --- | --- |
| Apply 전 | 월 예산 **10만 원**, 실제·예측 알림 **8만/10만 원**과 수신자 확인. 1회 예상이 **3만 원 초과**, 월 잔여 예산 부족, 승인된 정리 시간/담당 부재, Plan에 예상 밖 유료 자원·리전·권한·개인 데이터가 있으면 Apply 금지. |
| 0~4시간 | 준비 → 사설 Search → 기존 거래 런타임 종료·drain → 사설 Auction/Catalog → 공개 전환 → 승인된 합성 사용자 스모크만 수행. 준비 지연·readiness 실패로 4시간 전 완료할 수 없거나 창 비용이 다시 3만 원을 넘을 것으로 예상되면 새 Apply·스모크 중단. |
| 4~6시간 | 추가 검증·변경을 중단하고 #357 정리 시작. 6시간까지 남아 있는 비용 발생 자원, 실패 이유, 담당 및 다음 확인 시각을 보고한다. 정리·보존 예외를 일방적으로 연장하지 않는다. |

[AWS Budgets](https://docs.aws.amazon.com/cost-management/latest/userguide/budgets-managing-costs.html)의 업데이트 지연 때문에 알림은 실시간 차단 장치가 아니다. 검증 시작·정리 시작·종료 예정 시간을 JST/UTC로 남기고, TTL 태그를 자동 삭제로 오인하지 않는다.

## I · #356 배포 승인

1. **1차: 계정 조회·Plan만.** 사용자가 검증 전용 계정 별칭, 도쿄, 검증 창, 실행/정리 담당, 로컬 단기 역할/프로필을 승인한 뒤에만 계정·예산·입력을 확인한다. 키·토큰·비밀번호를 채팅에 넣지 않는다. 원격 state가 없으면 1차 승인으로 새 버킷을 만들지 않는다. 필요한 bootstrap Apply는 따로 승인받는다.
2. **2차: Apply와 #357 정리.** 실제 계획·예산·수량·사용 기한·보존 예외를 확인한 후에만 승인한다. 최초 Plan은 보류 구성에 한정한다. 후속 단계에서 관측 증적과 계획이 달라지면 종전 승인을 재사용하지 않는다.
3. 같은 커밋의 세 ARM64 이미지를 승인된 ECR에 게시한다. 서비스별 immutable digest·AMI·EC2 역할, 호환 이전 digest, 기존 사설 hosted zone/DNS·인증서 SAN/체인·대상 등록 및 공개 내부 경로 거부를 확인한다. 처음엔 ASG 용량 0. 장기 권한이나 새 공개 경로로 사전 준비를 우회하지 않는다.
4. 별도 사설 운영 클라이언트로 [#543의 두 DB·소유자/Flyway·TLS](issue-543-split-database-preparation.md)와 [#544의 MSK 토픽·DLT 및 OpenSearch 인덱스/alias](issue-544-split-messaging-preparation.md)를 확인하고 임시 권한을 회수한다. 서비스 런타임 권한은 확대하지 않는다.
5. [#537 단계](issue-537-split-activation-gate.md)에 따라 Search만 먼저 시작한다. [기존 런타임의 종료·DB/Kafka drain](issue-537-auction-catalog-cutover.md) 후에만 사설 Auction/Catalog를 켠다. [공개 readiness](issue-537-public-auction-target.md) 확인 후 공개 전환. [Catalog 신규 쓰기](issue-537-catalog-write-hold.md)는 `RETIRED` 확인 뒤 별도 승인까지 보류한다. 실제 Cognito·등록·검색·입찰·원장 대조에 로컬 인증이나 테스트 시계를 사용하지 않는다.

## I/T · #357 정리와 청구 확인

- 배포 성공 여부와 무관하게 실행한다. 쓰기·유입을 보류하고 승인된 범위의 정리 계획을 검토한다. 예상 밖 공유 자원, 계정 불일치, 미승인 데이터가 보이면 해당 삭제를 멈추고 보고한다.
- ASG/EC2와 EBS·스냅샷, 임시 운영 클라이언트/SSM 역할, 두 ALB/대상 그룹, NAT/EIP·공인 IPv4·엔드포인트, RDS 및 스냅샷, MSK, ElastiCache, OpenSearch를 실제 목록에서 대조한다. 일부 리소스의 삭제가 진행 중이면 정리 완료로 기록하지 않는다.
- CloudFront·Cognito, S3 객체/버전/삭제 마커, ECR 이미지·리포지토리, 로그·알람, Secrets Manager, DNS 레코드/hosted zone, 원격 state·잠금은 실행 전 전용/공유 여부와 처분을 정한다. 기존 zone·인증서·예산 알림과 다른 프로젝트 자원을 삭제하지 않는다. ECR/S3의 비어 있지 않은 자원을 강제 삭제하지 않고 승인된 객체·digest만 처리한다. 원격 state는 정리 증적 검토보다 먼저 삭제하지 않는다.
- 삭제 후 실제 리소스 잔존 목록과 청구 반영 뒤 사용 내역을 따로 확인한다. 입력에는 승인된 보존 예외, 예상 잔존 비용, 책임자와 기한을 남긴다. 요금이 보이지 않는 동안은 **미반영**으로 기록하고 실제 청구와 구분한다.

[price-list]: https://docs.aws.amazon.com/awsaccountbilling/latest/aboutv2/using-the-aws-price-list-bulk-api-fetching-price-list-files-manually.html
[ec2]: https://pricing.us-east-1.amazonaws.com/offers/v1.0/aws/AmazonEC2/20261210100456/ap-northeast-1/index.json
[rds]: https://pricing.us-east-1.amazonaws.com/offers/v1.0/aws/AmazonRDS/20261210105942/ap-northeast-1/index.json
[elb]: https://pricing.us-east-1.amazonaws.com/offers/v1.0/aws/AWSELB/20261125185832/ap-northeast-1/index.json
[vpc]: https://pricing.us-east-1.amazonaws.com/offers/v1.0/aws/AmazonVPC/20261204192521/ap-northeast-1/index.json
[msk]: https://pricing.us-east-1.amazonaws.com/offers/v1.0/aws/AmazonMSK/20261207033816/ap-northeast-1/index.json
[cache]: https://pricing.us-east-1.amazonaws.com/offers/v1.0/aws/AmazonElastiCache/20261209185021/ap-northeast-1/index.json
[search]: https://pricing.us-east-1.amazonaws.com/offers/v1.0/aws/AmazonES/20261209041111/ap-northeast-1/index.json
