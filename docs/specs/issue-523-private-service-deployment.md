# #523 독립 서비스 이미지와 사설 실행 구성

범위: [#520 B 배포](issue-520-aws-split-deployment.md)의 IaC·부팅·모의 검증. [#521 등록 경계](issue-521-aws-catalog-boundary.md), [#522 이벤트·검색 계약](issue-522-aws-split-messaging-search.md)을 배포 설정에 연결한다. 실계정·원격 state·실계정 Plan/Apply는 사용하지 않는다. 공개 비용·검증 창·정리표는 #524, 실제 배포와 정리는 별도 승인 후 #356/#357에서 처리한다.

## S · 공개 경로와 사설 라우팅 (#536)

CloudFront·Cognito 및 Auction의 공개 API/WS 주소는 그대로 둔다. 공개 ALB는 Auction 대상 그룹만 사용한다. 분리 프로필을 켜기 전에 공개 리스너에서 `/internal/*`와 `/api/internal/*`를 명시적으로 차단한다. 내부 등록, 사진, 퇴역 확인은 네트워크 위치와 별도로 기존 서비스 인증을 계속 검사한다.

| 사설 원점 | 허용 경로 | 호출 주체 |
| --- | --- | --- |
| Catalog | 기존 서명·상품 등록 POST, 접수 조회·사진 GET | Auction |
| Auction | `GET /internal/v1/listing-cutover/retirement` | Catalog |
| Search | `GET /api/v1/listings/search` | Auction |

도쿄 검증 VPC의 **내부 ALB 하나**에 세 개의 고정 HTTPS DNS 원점을 연결한다. DNS는 사설 호스팅 영역에 등록하고, 인증서가 세 호스트를 포함하는지 확인한다. 인증서·영역은 승인된 입력이며 인증기관이나 신규 공개 DNS 영역은 여기서 추가하지 않는다. 리스너는 Host·HTTP 메서드·경로를 함께 일치시키고 기본값은 고정 404다. 공개/사설 ALB는 서로의 대상 그룹을 재사용하지 않는다. Auction 인스턴스는 기존 공개 대상 그룹과 별도의 사설 퇴역 확인 대상 그룹으로 등록한다. [ALB 리스너 규칙](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/listener-rules.html), [대상 그룹 제약](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/load-balancer-target-groups.html)

내부 ALB의 443 인바운드는 지정된 Auction·Catalog 인스턴스 SG만 허용하고, 각 사설 대상은 내부 ALB SG에서의 애플리케이션 포트만 받는다. 공인 IP나 전체 VPC CIDR의 애플리케이션 인바운드를 사용하지 않는다. TLS는 ALB에서 종료한다. 공유 ALB의 SG가 Host별 호출자를 인증해 주는 것은 아니므로 역할·Host 라우팅·앱의 양방향 인증을 구분하고, 사설 인증을 제거하지 않는다. Search는 공개 검색 데이터만 응답한다.

리스너 모듈은 고정 DNS 접미사에서 `auction`, `catalog`, `search`의 HTTPS 원점을 만들고, 같은 계정·도쿄 리전의 정확한 사설 대상 그룹 ARN과 인증서 ARN을 요구한다. ARN의 형식과 계정이 맞는 것은 인증서의 SAN과 사설 DNS가 검증됐다는 뜻이 아니다.

verification의 `enable_split_network`는 기본값이 `false`이며, 켜면 기존 레거시 규칙을 건드리지 않고 사설 ALB와 서비스 세 개의 SG만 준비한다. SG 간 데이터 규칙은 Auction→RDS·Redis·MSK, Catalog→RDS·MSK, Search→MSK·OpenSearch로 제한한다. 두 DB가 같은 RDS를 쓰므로 DB 계정 간 권한 분리는 SG가 아니라 DB에서 처리한다. 각 서비스는 ECR·Secrets Manager·S3 등 부팅/실행에 필요한 HTTPS를 위해 기존 사설 서브넷 라우팅을 사용한다. HTTPS 송신은 목적지를 제한하지 않으므로 관리형 OpenSearch의 수신 SG가 서비스 경계를 강제한다. 이 옵션만으로 NAT·ALB·인스턴스·DNS는 생성되지 않는다.

사설 리스너 모듈의 선택 입력 `registration`은 VPC에 이미 연결된 사설 영역을 이름·VPC ID로 조회하고, 그 결과를 승인된 영역 ID와 대조한다. 리스너 규칙과 영역 확인이 완료된 뒤에만 서비스별 보류 ASG와 해당 대상 그룹을 연결하고, 세 호스트의 A 별칭을 등록한다. 기존 레코드를 덮어쓰지 않으며, 보류 ASG의 대상이 0개여도 DNS 응답은 대상 상태에 의존하지 않는다. 이 연결은 ASG의 용량·상태 검사 설정을 변경하지 않는다.

verification 루트의 `split_private_deployment`는 기본값이 `null`이다. 사설 네트워크, 관리형 의존성, 서비스별 Secret ARN 및 세 서비스의 이미지 digest가 준비된 경우에만, 같은 설정으로 보류 ASG 3개·사설 ALB·DNS 별칭과 공개 내부 네임스페이스 404를 준비한다. 기존 공개 REST/WS의 기본 대상은 바뀌지 않으며 신규 ASG의 최소·최대·희망 용량은 모두 0이다. 호스트는 앱의 부팅 환경에도 같은 접미사로 설정하며 프런트엔드 설정에는 주입하지 않는다. 실제 검증 전에는 사설 영역의 VPC 연결, 인증서 SAN 및 신뢰 체인, VPC 내부 DNS를 확인해야 한다. 보류 모드도 실제 적용하면 로드 밸런서 등 비용이 발생할 수 있고, 용량 확대와 공개 대상 전환은 #537의 별도 단계다.

## I · 이미지와 부팅 (#534, #535)

- 기존 Auction 이미지 경로와 기본 배포 계약을 유지한다. Catalog·Search는 각각 별도의 immutable ECR 저장소, ARM64 이미지와 digest를 사용한다. 로컬 검증은 해당 Boot JAR, OCI 플랫폼 및 앱/소스 커밋 식별을 확인한다. 저장소 경로가 맞지 않거나 태그만 있는 참조는 거부한다. 같은 저장소에 존재하는지는 실제 AWS 승인 이후 확인할 항목이다.
- 서비스마다 독립 Launch Template·실행 역할·ASG·readiness 대상 그룹을 갖는다. 기존 Auction ASG의 최소 2대 롤링 업데이트 계약은 이 단계에서 바꾸지 않는다. Catalog·Search는 검증 창에서 1대씩을 설계 시작값으로 하며 고가용성 증명으로 보지 않는다. 앱의 고정 포트와 대상 그룹 포트는 일치해야 한다. Catalog의 로컬 루프백 바인딩은 보존하고 AWS 컨테이너에서만 사설 대상이 접근할 주소·포트를 명시한다.
- IAM은 IMDSv2의 실행 역할을 쓴다. 부팅 스크립트에는 ARN·공개가 아닌 설정의 참조만 둔다. Secret 값을 Terraform state/출력/User Data/로그로 전달하지 않고 필요한 키만 읽어 root 소유 `0600` env 파일을 조립한다. 잘못된 키, 프로필·호스트·AWS 자격증명 덮어쓰기, 인증서 누락은 Docker 시작 전에 중단한다. 분리 모드의 브라우저 설정에는 내부 값이 들어가지 않는다.
- readiness는 각 앱의 부팅·자기 의존성만 나타낸다. Catalog·Search 장애로 Auction의 전체 공개 대상이 비정상 처리되지 않게 한다. 토픽별 읽기·쓰기·검색 복구까지 완료됐는지는 별도 스모크로 확인한다.

## D/B · 데이터와 실행 권한 (#535)

준비 입력과 실제 정책 범위는 [#535 분리 런타임 IAM](issue-535-split-runtime-iam.md)에 정리한다.

| 서비스 | 필요한 서비스 계정 권한 | 명시적 제외 |
| --- | --- | --- |
| Auction | `bidflow` 런타임 DB 계정, 기존 Redis, 기존 거래 MSK 범위 + 생성 요청 소비·결과/검색 상태 발행 | Catalog DB·마이그레이션 계정, 분리 활성화 후 레거시 검색 색인 갱신 |
| Catalog | `bidflow_catalog` 런타임 DB 계정, 승인된 이미지 경로의 S3 서명/조회, 생성 요청 발행·결과 소비·해당 실패 토픽 | Auction DB·Redis·OpenSearch, 버킷 삭제, DB DDL |
| Search | 공개 `search-state-event`와 `search-service-v1`, 지정 OpenSearch alias 조회·검색·버전 쓰기 | DB·Redis·S3, Kafka 발행·거래 비공개 그룹, 인덱스·토픽 생성 |

한 사설 RDS를 사용하더라도 두 DB·소유자·런타임 Secret을 분리한다. 기존 단일 런타임이 읽던 RDS 마스터 Secret은 분리 구성의 앱 역할에서 사용하지 않는다. 운영자가 스키마·권한을 준비하고 앱은 검증된 CA로 TLS를 확인하며 Flyway를 실행하지 않는다. Terraform은 비밀값을 담거나 실제 SQL을 실행하지 않는다. MSK 토픽·DLT와 OpenSearch 인덱스·alias 준비 권한도 별도 운영 역할로 둔다.

운영자 준비 순서와 검증 증적은 [#543 분리 DB 사양](issue-543-split-database-preparation.md)과 [#544 MSK·OpenSearch 준비 사양](issue-544-split-messaging-preparation.md)을 따른다.

## T · 준비 → 활성화와 독립 되돌리기 (#537)

[활성화 사전 판정과 증적 입력](issue-537-split-activation-gate.md)은 인스턴스를 시작하지 않는 별도 단계다.
[공개 Auction 대상 그룹 준비](issue-537-public-auction-target.md)는 공개 트래픽을 전환하지 않고 수행할 수 있다.

1. **기본/보류:** 기존 입력의 계획은 그대로다. 분리 모듈을 끄면 별도 ASG·사설 경로·권한 변경이 없고 레거시 공개 계약을 유지한다.
2. **준비:** 이미지 참조, 사설 라우팅, 실행 역할을 조립한다. 별도 운영자가 합성 DB·스키마/CA·MSK 토픽·OpenSearch alias와 필요한 증적을 준비한다. 계획에 승인된 입력과 사설 리소스가 보인다는 이유로 앱 쓰기나 공개 라우팅을 켜지 않는다.
3. **활성화 후보:** 세 서비스 digest, 각각의 런타임 Secret 참조, TLS/DNS, 필수 의존성과 공개 내부 경로 차단을 모두 확인한 경우에만 분리 프로필을 주입할 수 있다. 앱의 `RETIRED` 확인 전에는 Catalog 신규 쓰기가 열리지 않는다. Terraform의 입력 확인은 실제 인덱스 상태나 전환 승인을 증명하지 않는다.
4. **되돌리기:** 한 서비스의 이전 **호환 digest**로 되돌려도 다른 서비스의 Launch Template·DB·오프셋은 바뀌지 않아야 한다. Catalog 쓰기가 열린 뒤 레거시 쓰기를 다시 여는 롤백은 금지한다. 호환되지 않으면 신규 쓰기를 보류하고 원장과 Outbox를 유지한다.

완료 증적은 로컬 ARM64 빌드, 부팅 대역, [Terraform 모의 Provider](https://developer.hashicorp.com/terraform/language/tests/mocking) 테스트로 남긴다. 기본 상태, 준비 상태, 활성화 필수값 누락/충돌, 외부 내부 경로 차단, 서로 다른 서비스 digest의 독립 갱신을 각각 검증한다. 모의 환경에서 통과한 결과를 실제 SG·DNS·IAM 권한 성공으로 보고하지 않는다.

## 구현 단위

1. [#534 이미지·digest](https://github.com/dev-baek/bidflow/issues/534)
2. [#535 부팅·실행 권한](https://github.com/dev-baek/bidflow/issues/535)
3. [#536 사설 HTTPS 경계](https://github.com/dev-baek/bidflow/issues/536)
4. [#537 전환·독립 롤백 검증](https://github.com/dev-baek/bidflow/issues/537)
