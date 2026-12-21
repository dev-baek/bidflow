# Terraform 검증 환경

Terraform은 AWS 검증 환경에만 사용한다. 로컬 개발은 [Docker Compose](../local/compose.yaml)를 사용하며 AWS 리소스를 만들지 않는다.

## Workspace

- `bootstrap`: S3 state bucket과 DynamoDB lock table을 만든다. `prevent_destroy`가 적용되어 verification 환경 종료 시에도 남는다.
- `environments/verification`: 검증용 리소스를 조립한다. account/Region/environment guard, backend 계약과 Network Module을 포함한다.
- `modules/network`: 두 AZ의 public ALB/application/data subnet과 최소 Security Group을 만든다. NAT Gateway는 `enable_nat_gateway=false`가 기본이며, 활성화해도 application subnet에만 경로를 추가한다.
- `modules/iam`: GitHub OIDC trust role과 EC2 application instance profile을 분리한다. EC2를 켜면 실제 검증 ECR의 pull과 Runtime·RDS·선택형 Redis Secret의 정확한 ARN만 부팅 정책에 추가한다. PostgreSQL은 Security Group과 Secret 기반 JDBC로 접근한다.
- `modules/budget`: 계정 전체 월간 비용의 80%·100% 실제/예측 알림을 만든다. 기본 한도는 `100000 KRW`지만 apply 전 계정 청구 통화를 확인한다.
- `modules/web_delivery`: Vite build artifact를 담는 private S3 bucket과 CloudFront OAC를 만든다. CloudFront만 읽을 수 있고, artifact upload와 invalidation은 후속 배포 workflow의 책임이다.
- `modules/listing_images`: Cognito와 `enable_listing_images`가 모두 켜졌을 때만 검증용 이미지 버킷을 추가한다. 웹 버킷과 분리하고 지정 CloudFront origin의 PUT만 CORS에서 허용한다. [#88 이미지 저장소 사양](../../docs/specs/issue-088-verification-image-storage.md)
- `modules/cognito`: 기본 비활성화 상태의 검증용 User Pool, 공개 App Client, 호환성 유지용 기존 로그인 도메인이다. 활성화 시 `cognito_domain_prefix`를 지정하고, `cognito_public_config`에서 issuer와 공개 Client ID를 확인한다. 자체 인증 화면은 도메인이나 콜백 URL을 웹 입력으로 사용하지 않는다. [#589 계약](../../docs/specs/issue-589-custom-authentication.md)
- `modules/application_edge`: immutable·scan-on-push ECR repository와 public HTTPS ALB/readiness Target Group을 만든다. EC2 Auto Scaling Group은 image digest를 받아 다음 구현 단위에서 연결한다.
- `modules/private_runtime`: private subnet의 ARM64 EC2 Auto Scaling Group을 immutable ECR digest로 기동한다. 부팅 시 RDS-managed Secret을 읽어 root-owned JDBC 환경 파일을 조립하므로 credential은 tfvars·User Data에 남지 않는다. AMI에는 Docker, AWS CLI, `jq`가 사전 설치돼야 한다. 현재 첫 검증 구현은 ECR·Secrets 접근을 위해 `enable_nat_gateway=true`를 명시적으로 요구하며, 해당 비용은 VPC Endpoint 구현 전 승인 대상이다.
- `modules/private_rds`: private data subnet의 PostgreSQL 원장을 만든다. RDS-managed Secret을 사용하므로 Terraform variable에 DB password를 넣지 않으며, 검증 종료 때 final snapshot을 남기지 않는다.

## 실행 전 조건

1. `ap-northeast-1`의 검증 전용 AWS account ID를 확인한다.
2. 80,000원·100,000원 Budget Alarm을 확인한다.
3. `expected_account_id`, `owner`, `ttl`을 Repository 밖의 tfvars 또는 CI Secret Store로 제공한다.
4. bootstrap 출력으로 만든 `backend.hcl`을 Repository 밖에 둔다.
5. Plan을 검토한 뒤에만 apply하며 `-auto-approve`는 사용하지 않는다.
6. Destroy 뒤에는 NAT Gateway, Elastic IP, RDS Snapshot, CloudWatch Log Group의 잔존 비용을 Tag inventory와 Cost Explorer로 확인한다.
7. web asset bucket은 versioning이 켜져 있다. `destroy` 전에 release prefix와 object version·delete marker를 먼저 비워야 하며, Terraform이 임의의 artifact를 강제 삭제하지 않는다.
8. 이미지 업로드를 켠 검증은 `verification_image_bucket_name` 출력이 승인된 전용 버킷과 일치하는지 먼저 확인한다. 승인된 정리 역할로 그 버킷만 비운 뒤 Destroy하고, 앱 역할에는 삭제 권한을 주지 않는다.

## 검증 명령

### Cognito 모의 검증

원격 backend가 초기화되지 않은 별도 로컬 작업 트리에서만 아래 명령을 사용한다. Terraform Provider 설치에는 패키지 접근이 필요하지만, 테스트는 AWS/Random Provider를 모의 처리하며 실계정이나 자격 증명을 사용하지 않는다.

```sh
terraform -chdir=infra/terraform/environments/verification fmt -check -recursive . ../../modules/cognito
terraform -chdir=infra/terraform/environments/verification init -backend=false -lockfile=readonly
terraform -chdir=infra/terraform/environments/verification validate
terraform -chdir=infra/terraform/environments/verification test
```

모의 테스트의 `apply`와 target은 테스트 파일 안에서만 쓰인다. 실제 AWS 배포에서 부분 apply를 하라는 절차가 아니다. 공개 출력의 주입과 TLS·REST CORS·STOMP 연결은 #88, 실제 로그인과 삭제는 #91에서 검증한다.

Terraform CLI와 `jq`가 있으면 저장소 루트에서 `CHECKPOINT_DISABLE=1 bash tests/scripts/runtime-bootstrap.test.sh`로 EC2 부팅 스크립트도 확인할 수 있다. 빈 디렉터리에서 템플릿을 렌더링하며 AWS CLI와 Docker는 대역으로 실행한다.

### 인증 설정과 Vite 빌드

Cognito 활성화 시 ALB 인증서와 일치하는 API 호스트명을 `verification_api_fqdn`으로 지정한다. DNS·인증서 일치는 별도로 확인한다. EC2의 시작 스크립트는 Cognito issuer·Client ID와 CloudFront origin, `verification` 프로필을 Terraform에서 받아 설정한다. Runtime Secret은 기존 Docker env-file 형식 그대로이며 해당 설정이나 프로필을 덮는 키를 포함하면 앱을 시작하지 않는다.

승인된 배포에서는 Terraform의 공개 출력 객체 `verification_web_build_env`만 별도 JSON 파일로 전달한다. 전체 state 또는 모든 출력값을 전달하지 않는다. 저장소 루트에서 이 파일을 사용해 빌드한다.

```sh
node scripts/build-verification-web.mjs /safe/path/verification-web-public.json
```

이 빌드는 다른 `VITE_*` 설정과 로컬 dotenv 파일을 사용하지 않으며 AWS 호출·업로드를 하지 않는다. 실제 인증과 S3 직접 업로드 검증은 [#91](https://github.com/dev-baek/bidflow/issues/91)에 남겨둔다.

### MSK 검증 설정

`enable_managed_kafka`는 기본 비활성화다. 승인된 MSK 검증에서는 EC2를 보류한 첫 단계에 MSK를 준비하고, [#88 사양](../../docs/specs/issue-088-msk-runtime.md)의 여섯 토픽을 VPC 내부의 별도 운영 역할로 생성·확인한 뒤 EC2를 활성화한다. Terraform이 실제 클러스터에만 앱 IAM 정책을 붙이고 사설 IAM bootstrap과 `msk` 프로필을 주입한다. Runtime Secret에는 AWS 자격 증명이나 Kafka·프로필 설정을 넣지 않는다. 실제 연결·입찰·삭제 증적은 #91에 남긴다.

### OpenSearch 검증 설정

`enable_managed_search`는 기본 비활성화다. 승인된 검증에서 도메인을 준비하고 [#88 사양](../../docs/specs/issue-088-opensearch-runtime.md)의 인덱스·alias를 별도 운영 역할로 설정한 뒤 EC2를 활성화한다. Terraform은 앱에 사설 HTTPS 주소, 리전 및 AWS 검색 모드를 주입한다. 앱 IAM은 검색 POST와 문서 색인 PUT만 사용한다. Runtime Secret에 검색 설정이나 AWS 자격 증명을 추가하지 않는다. 실제 검색과 삭제는 #91에 남긴다.

### Redis 검증 설정

`enable_managed_redis`는 기본 비활성화다. 활성화하면 EC2는 관리형 Secret 값이 준비된 뒤 시작하며, 부팅 시 private endpoint와 TLS, 검증한 AUTH 토큰을 기존 Lettuce 설정에 전달한다. Runtime Secret에는 Redis URL·인증·클러스터 설정을 넣지 않는다. 잘못된 토큰이나 충돌은 Docker 시작 전에 차단한다. 토큰은 민감한 Plan/state와 EC2의 root 전용 env-file로 취급하며 로그에 남기지 않는다. [#353 연결 계약](../../docs/specs/issue-088-redis-runtime.md)

### CloudWatch 검증 설정

CloudWatch는 기본 비활성화다. 승인된 검증 창의 EC2 활성화 단계에서만 `enable_cloudwatch = true`를 설정한다. Terraform은 7일 보존 로그 그룹, 입찰 지표 필터, 대시보드와 알람을 만든다. MSK가 꺼져 있으면 적체 위젯·알람은 만들지 않는다. 알림 검증 때만 이미 준비된 동일 계정·리전의 SNS 표준 토픽 ARN을 `cloudwatch_alarm_topic_arn`으로 지정한다. 이 구성은 SNS 토픽과 구독을 만들거나 삭제하지 않는다.

EC2는 Docker의 컨테이너별 스트림을 사용한다. 전달용 JSON에는 메시지와 스택 트레이스를 포함하지 않는다. 애플리케이션 로그 누락이나 타깃 등록 전 지표 공백은 정상으로 간주하지 않는다. 실전송·수신은 [#359](https://github.com/dev-baek/bidflow/issues/359)에서 합성 데이터로 확인하고, 검증 종료 때 로그 그룹·필터·대시보드·알람을 함께 삭제한다. [관측 사양](../../docs/specs/issue-358-verification-cloudwatch.md)

### 승인 후 첫 배포: ECR 준비 → EC2 활성화

Catalog·Search 이미지 준비는 [#534의 독립 이미지 계약](../../docs/specs/issue-534-split-service-images.md)을 따른다. 그 모드는 기본값에서 꺼져 있으며, 기존 Auction 저장소나 EC2 활성화 설정을 바꾸지 않는다.

분리 서비스의 보류 구성을 준비하는 `split_private_deployment` 역시 기본값에서 꺼져 있다. 옵션을 지정한 모의 테스트는 내부 HTTPS와 공개 내부 경로 차단을 검증하며, 기존 공개 대상이나 실제 AWS를 변경하지 않는다. 보류 구성 선행 조건과 실제 적용 전 확인 항목은 [#523 사설 배포 사양](../../docs/specs/issue-523-private-service-deployment.md#s--공개-경로와-사설-라우팅-536)을 참고한다.

실계정에서 원격 backend 초기화·Plan·Apply를 하기 전에 [AWS Runbook](../../docs/specs/issue-017-aws-deployment.md)에 따라 계정·리전·비용·종료 시간을 승인받는다. 두 단계 모두 같은 검증 backend와 state를 사용한다.

1. **ECR 준비:** 저장소 밖의 첫 단계 tfvars에 `enable_application_runtime = false`를 지정한다. `application_ami_id`, `application_image`, `application_runtime_secret_arn`은 아직 생략할 수 있다. ASG와 Launch Template이 계획에 없는지 확인한다. ALB·RDS 등 다른 리소스는 만들어질 수 있으므로 이 단계도 비용 승인과 Plan 검토가 필요하다.
2. **ARM64 이미지 게시:** 첫 단계 Apply 후 `application_ecr_repository_url`에 이미지를 게시하고, 해당 저장소에서 게시된 digest와 소스 커밋을 확인한다. 임시 digest나 태그를 EC2 입력으로 사용하지 않는다.
3. **EC2 활성화:** `enable_application_runtime = true`와 `enable_nat_gateway = true`를 설정하고 위 세 입력을 제공한다. AMI에는 Docker·AWS CLI·jq가 필요하고, 이미지 주소는 위 ECR에 게시된 `<repository-url>@sha256:<digest>` 형식이어야 한다. Runtime Secret에는 Docker env-file 형식(`KEY=value`)을 쓰고 tfvars에는 ARN만 넣는다. 새 Plan에서 변경을 확인한 뒤 승인받아 Apply한다.

기본값은 runtime 활성화다. 이미 EC2를 활성화한 환경에 첫 단계 설정을 다시 적용하면 기존 ASG와 Launch Template 제거가 계획된다. 일반 업데이트에 이 설정을 재사용하지 않는다. 각 단계에서 아래와 같이 일반 Plan을 만들고 `-target`이나 `-auto-approve`에 의존하지 않는다.

```bash
terraform -chdir=infra/terraform/bootstrap fmt -check
terraform -chdir=infra/terraform/environments/verification fmt -check
terraform -chdir=infra/terraform/environments/verification init -backend-config=/safe/path/backend.hcl
terraform -chdir=infra/terraform/environments/verification validate
terraform -chdir=infra/terraform/environments/verification plan -var-file=/safe/path/verification.tfvars
```

`backend.hcl`과 `*.tfvars`는 commit하지 않는다. 현재 Mac에 Terraform CLI가 없으면 `tests/scripts/terraform-foundation.test.sh`의 정적 계약 검증만 실행하고, Terraform CLI 설치 또는 CI 환경에서 `fmt`·`init`·`validate`를 이어서 수행한다.
