# BidFlow 사용자 계정 사양

| 항목 | 내용 |
| --- | --- |
| 버전 | 0.1 |
| 상태 | 제안 |
| 소스 기준 | `352f350e46f2e4d1547632786cae82f34f170ff3` |
| 선행 사양 | [인증 및 인가](issue-005-authentication.md), [웹 인증](issue-005-cognito-frontend.md), [Cognito 인프라](issue-039-cognito-terraform-contract.md) |

## 현행과 목표

| 영역 | 현재 main | 이번 제안 |
| --- | --- | --- |
| 인증 | Cognito 로그인, 콜백, 로그아웃과 Spring JWT 검증 (사양 최초 작성 기준) | #587 이메일 가입·복구와 기존 로그인 재사용 |
| 사용자 식별 | 검증된 Cognito `sub`를 경매·상품 원장의 판매자·입찰자 식별자로 보관 | 같은 식별자를 회원의 거래 주체로 재사용 |
| 회원 정보 | 애플리케이션 회원 테이블과 프로필 관리 API 없음 | 최초 로그인 후 닉네임 등록, 본인 프로필 조회 및 수정 |
| 계정 종료 | 본인 탈퇴 및 거래 제약을 다루는 앱 흐름 없음 | 활성 거래가 해소된 뒤 탈퇴하고 기존 경매 및 정산 기록 유지 |

[#587 이메일 회원가입 사양](issue-587-email-signup.md)에 따라 공개 이메일 가입·인증·복구를 Cognito가 담당한다. BidFlow 회원 DB에는 이메일·비밀번호·인증 코드를 추가 저장하지 않는다. 주소록·전화번호 수집·운영자 제재 화면 및 역할 관리는 후속 결정으로 둔다. 실제 AWS 배포 상태는 별도 확인한다.

## S 사용자 흐름

1. 이메일 인증 및 Cognito 로그인을 완료한 사용자가 마이페이지에 들어간다.
2. 회원 프로필이 없으면 닉네임을 등록한다. 등록 전에도 공개 검색 및 경매 상세, 기존 본인 낙찰 결과를 조회할 수 있다.
3. 회원은 마이페이지에서 닉네임을 바꿀 수 있다. 서버는 수정 시점의 버전을 확인하고, 충돌하면 다시 읽은 뒤 변경할 수 있도록 안내한다.
4. 탈퇴 화면에서는 진행 중인 경매나 승인된 입찰이 있는지 확인한다. 진행 중인 책임이 있으면 종료 뒤 다시 시도하도록 안내한다. 탈퇴가 확정되면 웹 세션을 종료한다.

## D 데이터 정의

신규 PostgreSQL 테이블 `member_account`의 제안 정의다. 마이그레이션 번호는 구현 PR에서 지정한다.

| 컬럼 | 타입 | NULL | 제약 및 의미 |
| --- | --- | --- | --- |
| `subject` | varchar(128) | 불가 | PK. 검증된 Cognito `sub` |
| `nickname` | varchar(30) | 허용 | ACTIVE 상태에서 필수. 공백 제거 후 2~30자. 탈퇴 완료 트랜잭션에서 제거 |
| `status` | varchar(16) | 불가 | `ACTIVE`, `WITHDRAWING`, `WITHDRAWN` |
| `version` | bigint | 불가 | 기본 1. 변경 시 증가 |
| `created_at` | timestamptz | 불가 | 프로필 확인 시각 |
| `updated_at` | timestamptz | 불가 | 마지막 변경 시각 |
| `withdrawn_at` | timestamptz | 허용 | `WITHDRAWN`일 때만 필수 |

- 닉네임은 표시용이며 중복을 허용한다. 로그인과 인가는 `subject`를 사용한다.
- 환경별로 하나의 Cognito issuer를 사용하는 기존 계약을 전제로 한다. issuer 추가나 교체 시 subject 매핑을 별도 설계한다.
- 기존 기록의 행과 식별자를 갱신하거나 역으로 회원 행을 생성할 필요 없이, 인증받은 주체가 처음 프로필을 등록할 때 회원 행을 생성한다. 기존 원장에는 신규 FK를 추가하지 않는다.
- 탈퇴 후에는 원장의 불변 참조와 동일 subject의 재활성화 차단에 필요한 상태 행을 보존한다. 닉네임은 삭제하며 비밀번호, 이메일, 원본 토큰은 회원 테이블에 저장하지 않는다. 계정 식별자와 원장의 보존 기간 및 삭제 기준은 실제 출시 전에 확정한다.

## B API 계약

아래는 신규 제안이다. 모든 경로는 기존 인증으로 호출자를 확인하며, 요청 본문에서 사용자 ID를 받지 않는다. 응답에 `Cache-Control: no-store`를 적용한다.

| Method 및 경로 | 요청 | 성공 | 업무 오류 |
| --- | --- | --- | --- |
| `GET /api/v1/me/profile` | 없음 | 200 `{nickname,status,version,createdAt,updatedAt}` | 404 `PROFILE_NOT_FOUND`, 403 `ACCOUNT_INACTIVE` |
| `POST /api/v1/me/profile` | `{nickname}` | 201 최초 등록, 200 같은 닉네임을 재시도하면 기존 프로필 | 400 `INVALID_NICKNAME`, 409 `PROFILE_ALREADY_EXISTS`, 403 `ACCOUNT_INACTIVE` |
| `PATCH /api/v1/me/profile` | `{nickname,version}` | 200 갱신된 프로필 | 400 잘못된 입력, 404 `PROFILE_NOT_FOUND`, 409 `PROFILE_VERSION_MISMATCH`, 403 `ACCOUNT_INACTIVE` |
| `POST /api/v1/me/withdrawal` | 없음 | 202 `{status:"WITHDRAWING"}`, 완료된 요청은 재시도 시 204 | 404 `PROFILE_NOT_FOUND`, 409 `ACTIVE_AUCTION_OBLIGATIONS` |

공통 오류 본문은 `{"code":"..." }`이며 인증 실패는 401이다. 탈퇴 재요청은 이미 `WITHDRAWING`이면 기존 작업을 재사용한다. Cognito 로그아웃이나 차단이 먼저 적용된 뒤에는 401이 반환될 수 있다.

### 거래 접근과 탈퇴 동시성

- 프로필 확인 의무는 회원 기능으로 도입하고, 기존 계정은 단계적으로 전환한다. 전환 완료 후에는 상품 등록과 입찰 접수에 ACTIVE 회원 상태를 요구한다. 토큰이 아직 유효한 비활성 회원의 거래 쓰기도 거부한다. Catalog가 분리 실행될 때도 같은 상태를 확인해야 한다.
- 탈퇴 신청은 예정·진행 판매 경매, 해당 경매의 승인된 입찰, 정산 대기 중인 본인 요청이 있으면 거부한다. 회원 상태를 `WITHDRAWING`으로 바꾸는 작업과 새 거래 접수의 경합을 막아야 한다. 분리 모드에서는 회원 상태 조회만으로 이 경계를 보장할 수 없으므로, 경매·Catalog 쓰기와 탈퇴가 공통으로 준수하는 승인 규칙이 마련된 뒤 해당 모드의 탈퇴를 활성화한다.
- 탈퇴 상태 변경과 외부 계정 비활성화 작업을 DB에 함께 기록한다. 외부 호출 실패 시 `WITHDRAWING`을 유지하고 재시도한다. 성공 뒤 닉네임 삭제와 `WITHDRAWN` 변경을 한 트랜잭션으로 처리한다. 기존 입찰 및 낙찰 이력은 상태 변경 대상에서 제외한다.

## I 구성 및 전환

회원 모듈은 먼저 기존 Spring Boot 런타임과 PostgreSQL 안에 둔다. Cognito는 인증 및 세션 원본으로 계속 사용한다. 탈퇴 시 외부 호출에 필요한 권한은 사용자 풀 단위로 제한한다. 회원 상태 확인을 경매·Catalog 경로에 적용하기 전에는 테스트 JWT의 subject와 격리 DB의 회원 행을 연결해 기존 거래 원장의 회귀를 확인한다.

구현 순서는 프로필 테이블 및 API, 마이페이지, 신규 거래 정책, 탈퇴 순이다. 탈퇴 활성화 전에 비활성 토큰 처리, 분리 모드에서의 접수 경합과 기존 거래 이력 보존을 검증한다.

### 구현과 활성화

- V17은 회원 상태, 탈퇴 작업 및 거래 확인 인덱스를 추가한다. 기존 거래 데이터와 식별자를 그대로 둔다.
- 프로필은 마이페이지(`/me`)에서 등록한다. `BIDFLOW_MEMBERS_REQUIRE_PROFILE=true`를 적용하면 기존 사용자도 프로필 등록을 완료한 뒤 새 입찰·상품 등록을 할 수 있다. 전환 전에는 프로필이 없는 기존 사용자의 거래를 허용하고, 탈퇴 중이거나 탈퇴한 계정은 거래를 거부한다.
- 자동 테스트에서는 Cognito SDK 대역으로 탈퇴 상태 전이를 검증한다. Cognito 환경에서 탈퇴를 적용하려면 `BIDFLOW_MEMBERS_COGNITO_WITHDRAWAL_ENABLED=true`와 검증에 사용하는 User Pool의 `cognito-idp:AdminDisableUser` 권한이 필요하다. 해당 Pool과 런타임의 적용 여부는 배포 시 확인한다. SDK 호출은 현재 Pool의 로컬 사용자 subject를 사용한다. [Cognito AdminDisableUser 계약](https://docs.aws.amazon.com/cognito-user-identity-pools/latest/APIReference/API_AdminDisableUser.html)
- 분리 실행에서 공개 업로드·상품 등록은 Auction의 인증된 Catalog 경유 경로에서 회원 상태를 확인한다. 두 런타임을 모두 갱신하고 Auction V18과 Catalog V4를 적용한 뒤 `BIDFLOW_MEMBERS_REQUIRE_PROFILE=true` 및 `BIDFLOW_MEMBERS_SPLIT_WITHDRAWAL_ENABLED=true`를 설정하면 분리 모드의 탈퇴가 활성화된다. AWS에서는 추가로 기존 Cognito 설정 및 IAM 권한이 필요하다.

### 분리 실행의 탈퇴와 등록 경합

1. Auction은 회원 행을 잠근 상태에서 본인 입찰·판매 경매를 검사하고 탈퇴 의사를 `WITHDRAWING`으로 먼저 저장한다.
2. 신뢰된 사설 호출로 Catalog에 회원 식별자와 현재 탈퇴 버전을 전달한다. Catalog는 판매자별 게이트 행의 잠금을 등록 트랜잭션과 공유한다. 미결 등록이 있으면 탈퇴를 거부한다. 미결 등록이 없으면 같은 트랜잭션에서 신규 등록을 동결한다. 이미 수락한 동일 등록 키의 결과와 이전 등록 조회는 유지한다.
3. 동결 승인 뒤 Auction은 진행 중인 경매와 입찰을 다시 확인한다. Catalog에서 완료된 등록 결과는 Auction의 경매 생성 결정이 이미 커밋됐음을 의미한다. 재검사에서 거래가 발견되면 해제 의사를 영속화한 뒤 Catalog 동결을 해제하고 회원을 `ACTIVE`로 복구한다. 확인된 거부는 409로 반환한다.
4. 장애 또는 응답 유실 시 Auction은 `WITHDRAWING`을 유지하고 같은 버전으로 요청을 재시도한다. Catalog는 완료된 버전의 동결을 다시 시작하거나 과거 해제가 새 동결을 풀지 못하게 한다. 미결 등록 이벤트가 실패 큐에 남으면 등록을 복구해 최종 상태로 전환해야 탈퇴할 수 있다.

운영에서 설정을 켜기 전에 사설 ALB의 Catalog 동결·해제 POST 경로, 런타임 DB 권한, 실제 인증 연동을 확인한다. 회원 탈퇴가 진행 중인 상태에서 구버전 Catalog를 다시 가동하면 등록 동결을 적용하지 못하므로, 롤백 전에 탈퇴 작업을 정리하고 기존 Catalog 신규 쓰기 보류 절차를 따른다.

## T 인수 기준

- 같은 사용자로 동시 프로필 등록을 해도 행이 하나이며, 다른 사용자의 프로필에 접근할 수 없다.
- 동시 프로필 수정에서 오래된 버전으로 덮어쓰지 않는다.
- 진행 중인 판매 경매, 승인 입찰, 정산 대기 요청 각각이 탈퇴를 막으며 탈퇴 경합 중 새 거래가 생성되지 않는다.
- 외부 계정 비활성화 실패와 재시도에서 최종 상태가 수렴한다. 탈퇴 전 발급한 토큰으로 거래를 새로 만들 수 없다.
- 기존 PostgreSQL 경매·입찰·낙찰 행의 식별자가 유지되고, Cognito 콜백 흐름이 유지된다.
