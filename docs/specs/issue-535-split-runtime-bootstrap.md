# #535 분리 EC2 Launch Template과 부팅

선행: [서비스별 IAM](issue-535-split-runtime-iam.md), [ARM64 이미지와 digest](issue-534-split-service-images.md). 이 변경은 독립 Launch Template 모듈을 정의한다. 기존 verification 환경에서 모듈을 활성화하지 않는다. ASG·대상 그룹·사설 네트워크 연결 및 활성화 입력은 #535의 남은 작업과 #536/#537에서 처리한다.

## I · 실행 경계

- 각 Launch Template은 승인 계정 ECR의 서비스별 digest, 같은 서비스의 instance profile, AMI ID와 SG를 받는다. ARM64 `t4g.small`, 공인 IP 없음, 암호화된 gp3, IMDSv2 토큰 필수로 고정한다. 컨테이너 브리지의 metadata 응답을 위해 hop limit은 2로 둔다. [EC2 IMDS 옵션](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/configuring-instance-metadata-options.html)
- 이 템플릿의 프로필은 **분리 활성화용**이다. 준비 모드에서 인스턴스를 시작하거나 레거시 Auction의 검색·등록 경로를 전환하는 데 사용하지 않는다. 사용자 데이터에는 관리 설정과 Secret ARN만 넣는다. AWS CLI의 환경 credentials·공유 파일·사용자 endpoint를 쓰지 않는다.
- 이미지별 포트와 readiness 경로는 Catalog `8082`, Auction/Search `8080`, 모두 `/actuator/health/readiness`다. 모듈은 연결할 포트·경로·템플릿 버전을 반환한다. 실제 대상 그룹 등록 및 readiness 확인은 이 변경에 포함되지 않는다.

## B/D · 부팅 입력과 실패 처리

- Auction·Catalog의 Runtime Secret은 Docker env-file 형식이며, 등록·퇴역 proof 두 키만 허용한다. 서로 다른 64자리 소문자 16진수 값이어야 한다. 나머지 프로필·엔드포인트·네트워크 설정은 별도 IaC에서 주입하며 Secret으로 덮어쓸 수 없다.
- DB Secret은 `username`·`password`만 받는다. Auction은 `bidflow_auction_runtime` 및 `bidflow`, Catalog는 `bidflow_catalog_runtime` 및 `bidflow_catalog`를 쓴다. RDS 호스트·포트는 Secret이 아닌 배포 설정에서 받는다. Flyway와 SQL 초기화를 끄고 고정 CA 경로와 [`sslmode=verify-full`](https://jdbc.postgresql.org/documentation/ssl/)을 사용한다.
- AMI는 출처가 확인된 RDS CA 묶음을 root 소유의 `/etc/bidflow/rds-ca.pem`(0444 또는 0644)에 갖춰야 한다. 부팅은 파일 존재·심볼릭 링크 여부·인증서 형식/만료·읽기 모드를 확인하고 컨테이너에 읽기 전용으로 올린다. 해당 검사만으로 실제 RDS 서버와의 핸드셰이크가 검증되지는 않는다.
- Redis Secret과 TLS 연결 설정은 Auction만 읽는다. Search 부팅은 DB·Redis·서비스 proof Secret을 전혀 읽지 않는다. 임시 ECR 로그인 설정은 pull/run 뒤 지운다. 컨테이너 env 파일은 0600이며 비밀번호·proof·레지스트리 토큰은 부팅 로그에 남기지 않는다.

## T · AWS 없이 검증

테스트는 Terraform으로 실제 템플릿을 렌더링한 다음 AWS CLI와 Docker를 대역으로 실행한다. 정상 세 서비스, 잘못된 DB 계정과 필드·줄바꿈, 금지/중복 proof 키, 누락되거나 읽을 수 없는 CA의 부팅 차단을 확인한다.

```sh
TERRAFORM_BIN=/path/to/terraform bash tests/scripts/split-runtime-bootstrap.test.sh
terraform -chdir=infra/terraform/environments/verification test -filter=tests/split-launch-template.tftest.hcl
```

Terraform은 원격 backend 없이 초기화한 작업 트리에서만 실행한다. 실제 IMDS, IAM, RDS TLS, 인스턴스나 ALB는 검증하지 않았다.
