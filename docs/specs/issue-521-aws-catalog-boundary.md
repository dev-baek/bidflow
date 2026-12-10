# #521 AWS 분리 모드의 등록·사진 경계

상위: [#520 B 독립 배포](issue-520-aws-split-deployment.md). 이 문서는 기존 [로컬 전환 계약](issue-502-catalog-cutover-guard.md)을 변경하지 않고 AWS 검증 모드의 앱 계약을 추가한다. 실계정은 사용하지 않는다.

## S · 공개 동작

| Auction 공개 진입점 | AWS 분리 모드 계약 |
| --- | --- |
| `POST /api/v1/uploads/presign`, `POST /api/v1/listings` | Cognito로 인증한 판매자만 사용한다. 브라우저는 S3에 직접 PUT한다. 신규 등록은 `202`; 같은 키로 이미 접수한 결과를 다시 확인할 수 있다. |
| `GET /api/v1/me/listing-registration` | 인증한 판매자와 등록 키로만 조회한다. 타 판매자의 키는 `404`. `PENDING/CREATED/REJECTED`와 같은 본문 사양을 유지한다. |
| `GET /api/v1/auctions/{id}/images…` | 기존 공개 URL·사진 ID·공개 여부를 유지한다. Auction이 소유 경계를 확인하고 Catalog 관할 사진만 사설 호출로 조회한다. 이미지는 기존 방식으로 S3에 리다이렉트한다. |

Catalog나 내부 퇴역 확인에 실패하면 새 등록은 `503`과 `no-store`다. 공개 사진 조회 실패는 등록 실패가 아니며 기존 상세·입찰·정산 자체를 차단하지 않는다. Catalog 소유 경매를 레거시 쓰기나 사진 경로로 조용히 우회하지 않는다. #506의 같은 페이지에서 동일 키로 재시도·조회하는 동작은 Cognito 토큰을 사용한다. Cognito 로그아웃/새로고침 이후의 영속 복구는 이번 범위에 포함하지 않으며 성공으로 간주하지 않는다.

## B/I · 공개 인증과 내부 통신

- 기본값은 현재 검증 모드 그대로다. AWS 분리는 별도로 명시한 검증 실행 설정에서만 활성화한다. Auction은 Cognito 디코더와 검증 설정을 의무화하고, 양쪽 앱은 `local`·`local-catalog`·`e2e`와 동시 활성화하거나 필수 내부 설정을 빼면 시작하지 않는다. 로컬 루프백 허용 정책은 확장하지 않는다.
- Auction은 검증한 JWT의 주체에서 판매자 ID를 만든다. 클라이언트가 보낸 판매자 헤더·서비스 인증 헤더·대상 URL을 내부 호출에 복사하지 않는다. 사설 Catalog로 보내는 메서드·경로·필수 데이터와 등록 키만 허용한다. Catalog 내부 사진, 서명, 등록, 상태 경로는 모두 서비스 인증을 요구하며, 판매자 신원은 인증된 Auction의 등록 호출에서만 받아들인다.
- Auction→Catalog 등록·사진과 Catalog→Auction 퇴역 확인은 **서로 다른** 검증 전용 난수 자격증명을 쓴다. 각 앱은 배포 시 주입된 비밀값만 사용하고, URL·웹 빌드·로그·Git에 쓰지 않는다. 기존 고정 길이/중복 헤더 거부/일정 시간 비교 규칙을 재사용한다. 일반 Cognito 토큰으로 내부 API를 대신 호출할 수 없다.
- 내부 HTTP 클라이언트는 설정에 고정한 사설 HTTPS origin에만 연결하고, 리다이렉트하지 않으며 응답 크기·시간을 제한한다. 외부 라우팅은 내부 경로를 전달하지 않는다. 사설 라우팅과 네트워크 규칙은 #523 소유이며, 앱 인증을 네트워크 제한으로 대체하지 않는다. 내부 ALB를 쓰는 경우 [ALB는 대상 인증서를 검증하지 않으므로](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/load-balancer-target-groups.html#target-group-routing-configuration) 대상 HTTPS만으로 앱 간 신원 확인이 된다고 간주하지 않는다.

## D · 원장·저장소

- Catalog는 자신의 DB와 이미지 저장소만 사용한다. Auction의 쓰기 게이트는 Auction DB의 단독 권한이며, 보호된 사설 API는 `RETIRED`와 [별도 쓰기 개방](issue-537-catalog-write-hold.md)이 모두 확인된 경우에만 성공으로 답한다. Catalog는 서명·신규 접수 전에 매번 확인하며 실패를 허용으로 바꾸지 않는다. 인증된 기존 상태 조회·사진은 새 쓰기와 구분한다. `RETIRED` 이후 레거시 신규 쓰기는 다시 열지 않는다.
- Catalog 사진은 Catalog의 버킷·객체 권한으로만 서명하며, AWS 모드에서 [EC2 역할의 단기 자격증명](https://docs.aws.amazon.com/sdk-for-java/latest/developer-guide/ec2-iam-roles.html)을 쓰는 기존 S3 어댑터를 재사용한다. 로컬 키나 임의 저장소 endpoint를 허용하지 않는다. Auction은 전달하는 서명 URL이 구성한 HTTPS의 Catalog 버킷·S3 호스트 범위인지 검증한다. 이미지 유형·길이·업로드 소유자 검사 및 승인된 웹 오리진의 PUT CORS 계약은 유지한다.
- 로컬 분리 계약에 정의한 등록 키와 접수/생성 결정의 유일성을 유지한다. Kafka 연결·토픽/그룹은 #522, 비밀 주입과 버킷·역할·사설 라우팅은 #523에서 검증한다. 이 단계는 운영 데이터나 사진을 이관하지 않는다.

## T · 작은 구현 순서와 실패 테스트

1. **등록 신원·전환:** 먼저 Cognito 대역과 내부 HTTP 대역으로 공개 인증 없이 전달 불가, 다른 판매자 헤더 위조 무시, 내부 인증 누락·중복·역방향 값 거부, 퇴역 전/오류 시 신규 쓰기 0건을 고정한다. 기존 로컬·단일 앱 프로필 회귀를 확인한다.
2. **Catalog 사진·저장소:** 앱 코드의 부팅 조건과 SDK 대역에서 AWS 저장소 권한, 사진 내부 경로 인증, 비공개·잘못된 리다이렉트 거부, Catalog 장애 시 공개 사진에서만 오류를 확인한다.
3. **분리 회귀:** 격리 DB 역할과 모의 서비스/로컬 Kafka로 같은 판매자·키의 접수와 결과 수렴, 중복 생성 없음, 다른 판매자에 노출 없음, 기존 Auction 거래 유지 증적을 남긴다. 실제 Cognito·S3·ALB·MSK 또는 계정 검증은 #356 전까지 하지 않는다.

공통 로컬 증적: [접수 복구·사진·입찰 및 분리 DB 대조](../reports/issue-522-aws-split-messaging-search-verification.md).

### Auction 측 설정 계약 (1단계)

`verification,catalog-aws`를 함께 쓸 때만 별도 등록 전달을 연다. 이 프로필은 Catalog 수신·사진·이벤트·사설 라우팅 준비가 모두 완료되기 전에는 실제 배포에서 사용하지 않는다.

- `bidflow.catalog.aws-origin`: 경로·쿼리 없는 고정 HTTPS 호스트(기본 포트 또는 443).
- `bidflow.catalog.aws-registration-proof` / `bidflow.catalog.aws-retirement-proof`: 서로 다른 검증 전용 내부 비밀값. 브라우저에는 전달하지 않는다.
- `bidflow.catalog.aws-images-bucket`: 기존 도쿄 검증 전용 이미지 버킷 이름. Auction은 Catalog의 업로드 응답이 같은 버킷·같은 객체이며 기존 조건부 PUT 헤더를 요구하는지 확인한다.

### Catalog 수신 및 공개 사진 연결 (2단계)

- Catalog의 `bidflow.catalog.aws-auction-origin`은 경로 없는 사설 HTTPS 호스트다. 양쪽에 같은 등록/퇴역 비밀값 쌍을 각각 주입한다. Catalog는 등록/사진/상태 요청에서 등록용 값만 확인하고, 새 쓰기 전 퇴역 확인 요청에만 반대 방향 값을 보낸다. 사진·상태 읽기는 퇴역 확인을 호출하지 않는다.
- Auction은 공개 상태인 Catalog 소유 경매만 내부 사진 API에 전달한다. 응답이 같은 이미지 버킷과 상품 사진 객체 경로를 가리킬 때만 리다이렉트한다. Catalog 실패나 응답 불일치를 레거시 사진 조회로 바꾸지 않는다.
- 이 단계는 수신/사진 경계를 구현한다. DB·저장소 부팅과 #522의 이벤트 준비가 끝나기 전까지 분리 프로필을 실제 환경에 배포하지 않는다.

### Catalog 데이터 부팅 (3단계: 읽기 전용)

- `verification,catalog-aws`에서 Catalog가 사용하는 DB는 도쿄 RDS의 `bidflow_catalog`이며, 계정은 `bidflow_catalog_runtime`만 허용한다. DB URL은 `jdbc:postgresql://<RDS 호스트>:<포트>/bidflow_catalog?sslmode=verify-full&sslrootcert=/etc/bidflow/rds-ca.pem` 형식으로 고정한다. [RDS TLS 확인](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/PostgreSQL.Concepts.General.SSL.html)용 CA는 #523에서 배포 파일로 준비한다.
- 런타임은 Flyway/SQL 초기화를 실행하지 않는다. DB·스키마·역할은 배포 전 별도 운영자가 준비한다. 초기 연결 설정은 읽기 전용이며 DB 소유자·Auction 계정 또는 로컬 저장소 설정으로 대신 실행하지 않는다. S3는 공통 검증용 버킷 이름과 EC2 역할을 쓰는 기존 어댑터를 재사용한다.
- 기본 AWS 모드에서 상품 접수와 새 업로드 서명은 **503**이다. Kafka 자동 조립·Outbox 발행을 끄고 상태·사진 조회만 준비한다. 쓰기 후보는 [#522의 명시적 관리형 이벤트 모드](issue-522-aws-split-messaging-search.md#i--catalog-쓰기-전환)뿐이며, Auction의 `RETIRED` 증명은 계속 필요하다. 실제 AWS나 세 서비스의 AWS 모드 전체 여정은 이 단계의 완료 조건이 아니다.
