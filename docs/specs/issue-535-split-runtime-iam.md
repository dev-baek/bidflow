# #535 분리 런타임 IAM 준비

상위: [#523 사설 배포](issue-523-private-service-deployment.md), 선행: [#534 이미지와 저장소](issue-534-split-service-images.md). 이 변경은 IAM 역할과 EC2 instance profile을 **준비만** 한다. 현재 EC2·기존 애플리케이션 역할을 바꾸거나 새 서비스를 시작하지 않는다.

## I · 준비 입력

- `split_runtime_secret_arns`는 기본 `null`이다. 준비가 승인된 환경에서는 `auction-runtime`, `auction-database`, `catalog-runtime`, `catalog-database` 네 ARN을 전달한다. 승인 계정·도쿄 리전의 `bidflow-verification/<입력 키>-<Secrets Manager 6자리 접미사>`와 일치해야 한다. 다른 서비스의 ARN·RDS 마스터 ARN·Secret 원문을 받지 않는다. Redis Secret ARN은 기존 관리형 모듈의 출력을 사용한다.
- 별도 ECR·MSK·OpenSearch·Redis·이미지 버킷/Cognito가 켜져야 분리 역할을 준비한다. ARN이 아직 계산되지 않은 모의 계획에서도 인스턴스 없이 역할의 수와 이름을 정할 수 있다. `split_runtime_instance_profile_names`에 세 이름만 반환한다. Search는 읽을 Runtime Secret이 없다.
- 각 역할은 자기 ECR의 pull만 허용한다. 로그인 토큰은 저장소별로 제한할 수 없어 토큰 권한만 전체 리소스에 적용한다. CloudWatch 쓰기는 기존 검증 로그 그룹의 서비스별 스트림 접두사(`auction-`, `catalog-`, `search-`)에만 허용한다. 부팅 설정은 이 접두사와 동일해야 한다.

## D/B · 데이터 권한

| 역할 | 주요 허용 범위 | 제외 |
| --- | --- | --- |
| Auction | Auction runtime/DB와 Redis Secret, 거래 및 생성 이벤트의 지정 토픽/그룹, 기존 이미지 읽기 | Catalog Secret, S3 새 객체 쓰기, 구 OpenSearch 색인 |
| Catalog | Catalog runtime/DB Secret, 생성 요청 발행·결과 소비 및 결과 DLT, `products/*` 이미지 쓰기·읽기 | Auction/Redis Secret, 거래 개인 토픽, OpenSearch |
| Search | `search-state-event` 읽기와 `search-service-v1` 오프셋, 지정 alias 조회·검색·문서 갱신 | Secrets Manager·DB·Redis·S3, Kafka 발행·DLT, 인덱스 생성 |

- S3 객체는 전용 버킷의 `products/*`로 제한한다. Auction과 Catalog의 `ListBucket`은 그 버킷에서 없는 객체를 `HeadObject`로 검사할 때 404를 구분하기 위해 필요하며, 삭제 권한은 없다. [S3 HeadObject 권한](https://docs.aws.amazon.com/AmazonS3/latest/API/API_HeadObject.html)
- Kafka의 토픽과 그룹 권한에는 와일드카드를 쓰지 않는다. AWS의 [지정 토픽 멱등 쓰기 지침](https://docs.aws.amazon.com/msk/latest/developerguide/create-iam-access-control-policies.html)에 따라 쓰는 두 역할에만 같은 클러스터의 idempotent-write 권한과 transactional-id 리소스 예외를 둔다. Search에는 이 권한이 없다. 토픽·그룹 생성/삭제, 인덱스 준비, DB 마이그레이션은 실행 역할의 권한이 아니다. 실제 MSK Serverless의 멱등 쓰기 호환성은 AWS에서 검증하기 전까지 미확인으로 둔다.
- 분리 Auction은 레거시 검색 소비자와 `listing-event` 발행 권한을 갖지 않는다. 전환 전 레거시 Outbox가 남아 있지 않은지 운영자가 확인한다. DB TLS·IMDSv2·키 허용 목록은 [분리 부팅 사양](issue-535-split-runtime-bootstrap.md), 네트워크·사설 라우트는 #536에서 검증한다.

## T · 검증 범위

Terraform 모의 테스트에서 기본 배포 불변, ARN 미확정 상태의 준비, 타 서비스·마스터 Secret과 의존성 누락 거부, 서비스별 IAM 행위를 확인한다. 모의 권한은 AWS 정책 평가나 자격 증명·DB 권한 검증을 대신하지 않는다.
