# #589 BidFlow 자체 회원가입·로그인·인증 화면

| 항목 | 내용 |
| --- | --- |
| 상태 | 사양 검토 대기 (구현 전) |
| 기준 | main `3590487` (#588 병합) |
| 이슈 | [#589](https://github.com/dev-baek/bidflow/issues/589) · [#590](https://github.com/dev-baek/bidflow/issues/590) · [#591](https://github.com/dev-baek/bidflow/issues/591) |
| 선행 | [#587 이메일 가입](issue-587-email-signup.md), [#38 인증·인가](issue-005-authentication.md), [회원 계정](user-account.md), [디자인 시스템](../../design.md) |

## 1. 목표 및 결정

현재 BidFlow는 로그인·가입·복구 버튼에서 Cognito 관리형 페이지로 이동한다. 사용자는 상품 탐색에서 인증 과정까지 BidFlow 화면 안에서 완료하기를 원한다. 따라서 화면과 진행 상태는 React가 소유하고, 인증 원본과 비밀번호·이메일 검증은 Cognito에 계속 맡긴다.

| 구분 | 현행 | 목표 |
| --- | --- | --- |
| 화면 | Cognito Hosted UI | BidFlow 자체 페이지 |
| 브라우저 인증 | Authorization Code + PKCE 리다이렉트 | Cognito User Pools API, SDK의 SRP(비밀번호 검증 프로토콜) |
| 세션 | 메모리 Access Token | SDK 메모리 토큰 저장소 + 기존 앱 세션 및 만료 제어 |
| Spring API / STOMP | Cognito Access Token 검증 | 동일한 JWT 검증 및 subject 권한 |
| 회원/거래 데이터 | `member_account.subject` 및 기존 거래 원장 | 변경 없음 |

- React + TypeScript + Vite 유지. `aws-amplify`의 Auth API만 도입한다. SRP·인증 챌린지를 직접 구현하거나 새 인증 서버를 만들지 않기 위한 선택이다. Amplify Hosting/UI/Backend, Identity Pool, 추가 AWS 리소스는 도입하지 않는다.
- Cognito User Pool은 그대로 사용한다. 계정 이관, 사용자 재가입, Pool/Client 교체를 전제로 하지 않는다.
- 닉네임은 기존 마이페이지에서 등록하며 이메일·비밀번호는 가입 시 Cognito에서 처리한다. 새 회원 DB 컬럼·마이그레이션 없음.
- 소셜 로그인, MFA 신규 도입, 이메일 변경, 영구 로그인, 자동 토큰 갱신은 범위 밖이다. 지원하지 않는 챌린지는 성공 처리하거나 관리형 화면으로 몰래 이동하지 않는다. 별도 정책이 필요하면 후속 이슈에서 정한다.
- 기존 #587의 사용자 인증 단일화·메일 검증·회원 데이터 보존 결정은 유지한다. 단, 관리형 화면과 PKCE 왕복은 이번 변경의 최종 상태에서 대체한다.

## 2. S — 화면 및 사용자 경험

### 2.1 화면 공통 디자인

`AuthLayout`, `Field`, `Button`, `StatusMessage`와 `tokens.css`, `auth.css`를 재사용한다. `design.md` B안의 흰 바탕·검정 주요 액션·상단 코발트 띠·얇은 구분선과 동일하게 구성한다. 별도 AWS 로고, 개발자 설명, 관리자용 ID 입력은 표시하지 않는다.

| 항목 | 기준 |
| --- | --- |
| 제목/본문/라벨 | 기존 `--type-page-size` 및 본문·라벨 토큰 |
| 입력/주요 버튼 높이 | `--control-height-md` (44px) 이상, 주요 액션은 기존 lg 사용 가능 |
| 여백/모서리 | `--space-*`, `--radius-control`; 화면별 임의 색·수치 금지 |
| 오류/성공/진행 | 공통 메시지 컴포넌트와 의미 색 토큰, 색만으로 상태 구분하지 않음 |
| 반응형 | 320px~1280px 입력·버튼 가로 넘침 없음. 폼 내 단일 열, 키보드/스크린 리더 순서 유지 |

### 2.2 화면 계약

| 경로 | 입력 | 주요 행동 및 이동 |
| --- | --- | --- |
| `/login` | 이메일, 비밀번호 | 로그인 → 인증 성공하면 홈(현재 동작 유지). 가입/비밀번호 찾기 링크. 미인증 계정으로 로그인하면 이메일 인증 계속하기 안내 |
| `/signup` | 이메일, 비밀번호, 비밀번호 확인 | 가입 요청 → 이메일 인증 화면. 이미 가입 요청이 접수되었을 가능성이 있으면 확인/로그인/복구 진입 제공 |
| `/auth/verify-email` | 이메일, 인증 코드 | 확인, 인증 코드 재전송, 로그인으로 돌아가기. 가입 요청에서 이메일을 메모리로 전달하되 직접 진입·새로고침 시 재입력 가능 |
| `/auth/reset-password` | 1단계 이메일; 2단계 인증 코드, 새 비밀번호, 확인 | 코드 요청/재전송 → 새 비밀번호 설정 → 로그인. 완료 후 자동 로그인하지 않음 |

- 인증 코드 필드에는 붙여넣기 허용, 코드 숫자·문자 형식은 Cognito 이메일 코드 계약과 설정에 맞춘다. 비밀번호 확인 불일치는 API 호출 전에 안내한다. 비밀번호는 앞뒤 공백을 자동 삭제하거나 바꾸지 않는다. 이메일은 주변 공백 제거 후 기본 형식을 확인하고 실제 대소문자 처리 정책은 기존 사용자 풀을 따른다.
- 이메일 입력은 `autocomplete=email`, 로그인 비밀번호는 `current-password`, 가입/재설정 비밀번호는 `new-password`, 코드는 `one-time-code`를 사용한다. 모든 입력에 라벨과 오류 연결을 제공하고 실패 시 첫 오류 필드 또는 메시지로 포커스를 옮긴다.
- 비밀번호 정책은 배포 User Pool 정책과 일치한 안내를 제공하며 서버 판정을 권위 있게 사용한다. 실제 비밀번호를 유출하는 오류 문구·로그는 금지한다.
- 인증 전 상태에서는 상품 등록·입찰 등 보호 행동에 접근할 수 없고 공개 조회는 유지한다. 기존 마이페이지 닉네임 등록 및 거래 가능 판단은 그대로 유지한다.

### 2.3 상태와 예외

| 사건 | 화면 상태 및 가능한 행동 |
| --- | --- |
| 로그인 요청 중 | 중복 제출 차단, 진행 상태 표시. 성공 결과와 유효 세션을 모두 확인한 경우만 로그인 완료 |
| 미인증 계정 또는 `CONFIRM_SIGN_UP` | 확인 화면으로 안내. 이메일 재입력/명시적 재전송 제공. 자동 반복 발송 금지 |
| 복구가 필요한 계정 또는 `RESET_PASSWORD` | 복구 화면으로 안내. 현재 비밀번호는 제거 |
| 잘못된 이메일/비밀번호 또는 존재 불명 | 동일한 일반 로그인 실패 안내. 계정 존재 여부를 화면 문구로 드러내지 않음 |
| 가입 응답 유실/이미 요청된 이메일 | 성공 또는 실패를 추정하지 않음. 확인 코드 입력, 명시적 재전송, 로그인·복구 선택지 제공. 중복 회원 행 만들지 않음 |
| 인증 코드 불일치/만료 | 코드 오류 안내, 다시 입력/재전송. 미확인 상태에서 보호 세션 생성 금지 |
| 비밀번호 재설정 응답 유실 | 로그인 또는 복구 다시 시작 안내. 비밀번호 변경 성공을 자동 추정하지 않음 |
| 비밀번호 복구 코드 요청 | 이 화면에서 코드를 요청한 뒤 입력 단계로 이동. 재요청하면 입력 중인 코드를 지우고 가장 최근에 수신한 번호를 사용하도록 안내. Cognito가 계정과 복구 수단을 확인하며 화면은 계정 등록·발송 여부를 확정하지 않음 |
| 요청 횟수 제한/네트워크 장애 | 안전한 공통 메시지, 명시적 재시도. 재전송은 요청 중 및 성공 후 UI 30초 제한(보안 제한은 Cognito가 담당); 장애 시 자동 반복 발송 금지 |
| 미지원 챌린지/MFA | 완료되지 않은 인증으로 취급, 안전한 지원 안내. 인증 성공·우회·무한 재시도 금지 |
| 로그아웃/만료/401 | 해당 세션 메모리와 연결 정리. 이전 세션의 지연 성공/401은 새 세션에 영향 없음 |

화면 상태와 입력 검증, SDK 오류/다음 단계→사용자 상태 판정은 순수 함수·reducer로 분리한다. 네트워크 요청과 실제 세션 정리는 어댑터/효과에서 수행한다. 비밀번호·인증 코드는 React 폼의 일시적 입력으로만 보관하고 전역 상태·URL·스토리지에 넣지 않는다. 화면 이탈/처리 완료 시 정리한다. 새로고침 이후에는 로그인/확인·복구 절차를 명시적으로 다시 시작한다.

## 3. D — 데이터 및 세션

- Cognito 계정의 검증된 `sub`는 현재 `member_account.subject`, `seller_id`, `bidder_id`와 같은 사용자 식별자다. 이메일 변경 가능성이 있으므로 이메일로 소유자를 비교하지 않는다. 동일 User Pool을 유지하면 기존 계정은 다시 가입할 필요가 없다.
- 가입 및 이메일 코드 확인만으로 BidFlow 회원 행을 자동 삽입하지 않는다. 실제 로그인 후 기존 `POST /api/v1/me/profile`에서 인증 주체의 닉네임을 등록한다. 이 계약 및 탈퇴 차단 정책은 변경하지 않는다.
- SDK 기본 토큰 저장소는 브라우저 지속 저장일 수 있으므로 첫 인증 호출 전에 `cognitoUserPoolsTokenProvider.setKeyValueStorage(sharedInMemoryStorage)` 등 문서화된 메모리 저장소를 설정한다. 토큰/비밀번호/코드/챌린지 비밀 값이 localStorage, sessionStorage, Cookie, URL, 로그에 남지 않는지 브라우저에서 확인한다. 기존 receipt recovery가 사용하는 거래 식별자 저장은 변경 대상이 아니다.
- 로그인 완료 후 SDK의 인증 세션에서 Access Token과 실제 만료 시각을 가져온다. API·STOMP는 Access Token만 사용한다. ID/Refresh Token은 API 요청에 붙이지 않는다. 기존 세션의 유효 시간과 재로그인 정책을 유지하며 자동 갱신·복원 정책을 새로 도입하지 않는다. SDK가 만료 시 자동으로 갱신할 수 있는 세션 조회를 매 요청마다 호출하지 않고, 로그인 완료 시 얻은 토큰을 기존 AccessTokenSource로 전달한다. SDK 내부 Refresh Token은 메모리에서만 보유하고 로그아웃/만료 시 정리한다.
- 로그아웃은 SDK signOut을 호출하고 현재 세션·실시간 연결을 즉시 정리한다. 원격 호출 실패에도 브라우저는 미인증 상태로 돌아가며 완료되지 않은 원격 철회를 성공으로 표시하지 않는다. 기존 오프라인 JWT 검증 방식은 토큰 만료 전까지 이미 발급된 토큰의 즉시 폐기를 보장하지 않는다는 한계는 유지된다.

## 4. B — 인증 경계

| 동작 | SDK 책임 | BidFlow 책임 |
| --- | --- | --- |
| 이메일 로그인 | `signIn` (명시적 SRP) 및 챌린지 | 입력, 완료 확인, 세션 적용 |
| 회원가입 | `signUp` | 입력 검증/중복 제출 방지, 코드 확인 화면 |
| 이메일 인증 | `confirmSignUp`, `resendSignUpCode` | 오류·재시도·로그인 안내 |
| 비밀번호 복구 | `resetPassword`, `confirmResetPassword` | 코드/새 비밀번호 흐름 |
| 토큰/로그아웃 | `fetchAuthSession`, `signOut` | 메모리 세션, 만료, old-session 응답 차단 |

1. `apps/web/src/features/auth`에 실제 SDK 의존성을 한곳으로 모으고, 순수한 화면 상태 판단은 SDK 오류의 상세 메시지에 직접 의존하지 않는다. 테스트는 이 어댑터의 출력 계약을 대역으로 제공한다.
2. `AuthProvider`의 보호 요청용 AccessTokenSource·세션 세대·만료 동작을 최대한 유지한다. SDK 내부 세션도 바뀔 수 있으므로 동일 탭에서 인증 상태를 변경하는 호출을 중첩하지 않고, 취소된 인증의 늦은 완료 및 SDK 토큰 캐시 정리 후 새 인증을 허용한다. 이전 응답이 새 세션을 만들거나 지우지 않아야 한다. `createProtectedApiClient`의 HTTPS/허용 대상 제한, 저장소 PUT의 토큰 제외, 공개 조회의 인증 제외, STOMP WSS 계약은 바꾸지 않는다.
3. Auction HTTP와 STOMP는 기존 issuer/JWKS·서명·유효 기간·`token_use=access`·`client_id`·`sub` 검사를 동일하게 적용한다. Native SRP 발급 토큰의 scope가 기존 OAuth 토큰과 다를 수 있으므로 실제/합성 토큰에 대한 양쪽 검증을 명시한다. scope 차이를 이유로 검증을 약화하거나 ID Token/외부 Actor Header를 받지 않는다. Spring에 비밀번호·코드 처리 API를 추가하지 않는다.
4. Catalog 내부 proof 및 subject 전달, DB/Kafka 계약, 입찰·낙찰·회원 탈퇴 정책은 유지한다. 기존 프로필·거래 회귀 테스트를 통과해야 한다.

## 5. I — 앱 클라이언트·환경·전환

- 기존 공개 App Client(Secret 없음), 이메일 식별·자동 이메일 인증·자체 가입·검증 이메일 복구를 유지한다. `ALLOW_USER_SRP_AUTH` 및 SDK에 필요한 refresh flow를 실제 콘솔 및 Terraform 사양에서 확인/명시한다. 브라우저에 Client Secret, IAM Access Key/Secret, 관리자 권한을 전달하지 않는다.
- 공개 설정은 현재 issuer/Client ID 계약에서 기존 Pool ID·region을 안전하게 확인해 SDK를 초기화한다. 별도 Pool ID 설정을 도입할 필요가 있다면 issuer와 일치 여부를 검증한다. 허용되지 않은 issuer/API/WS 또는 구성 오류는 fail closed. 실제 계정 ID/환경별 App Client ID를 저장소에 하드코딩하지 않는다.
- #590 구현은 자체 로그인·세션과 클라이언트 옵션을 연결한다. 기존 가입·복구는 #591 완료 전까지 기존 관리형 콜백이 필요할 수 있으므로 임시 경로로만 유지한다. 인증을 우회하거나 두 종류의 사용자 식별자를 만들지 않는다.
- #590 전환 중 미확인 계정은 사용자가 명시적으로 선택한 경우에만 기존 관리형 이메일 확인 진입을 제공한다. 일반 로그인은 외부로 이동하지 않는다. Amplify Auth 6.22.3은 configure 시 토큰 저장소를 기본값으로 설정하고 SDK 챌린지 상태를 별도로 일시 저장하므로, configure 직후 메모리 저장소를 적용하고 앱 시작 및 시도 종료 후 SDK 챌린지 키만 제거한다(다중 단계 챌린지 복원은 지원하지 않음). SDK는 실제 로그인 시 지연 로딩한다.
- #591 완료 시 자체 가입·확인·복구를 연결하고 앱의 관리형 로그인 버튼/외부 리다이렉트/콜백 처리/불필요한 공개 도메인 설정을 제거한다. 늦은 기존 콜백은 성공 처리하지 않고 일반 로그인 화면을 제공한다. 기존 User Pool/domain 자체는 강제로 삭제하지 않는다. 배포 워크플로, Terraform 모의 계약, Vite 공개 변수, 실행 안내를 최종 구성과 일치시킨다.
- #591 구현의 공개 웹 입력은 `VITE_AUTH_MODE=cognito`, `VITE_COGNITO_ISSUER`, `VITE_COGNITO_CLIENT_ID`, HTTPS API 및 WSS 주소 다섯 개다. Cognito 공개 출력에서 issuer·client ID만 사용한다. 기존 Terraform 도메인/App Client의 허용 OAuth URL 및 User Pool 리소스 정의는 유지하여 실제 리소스 제거를 요구하지 않는다. 브라우저는 해당 URL로 인증을 시작하거나 콜백의 code를 교환하지 않는다.
- 계정 흐름에서 SDK의 회원가입·코드 확인/재전송·복구 API만 호출한다. 로그인까지 자동으로 이어지지 않으며, 이메일 입력 힌트/30초 재전송 제한은 탭의 React 메모리에서만 유지된다. 새로고침 후에는 이메일을 다시 입력한다. 요청 유실 시 가입/확인/복구를 명시적으로 다시 시작할 수 있게 한다.
- 실제 AWS 리소스 변경은 사용자 승인 후 기존 User Pool과 App Client에 한정한다. 변경 계획에 리소스 교체 또는 사용자 손실이 있으면 중단하고 별도 승인받는다. 전체 AWS B 배포 검증은 기존 #356 범위이며 #19 부하 실험은 하지 않는다.

## 6. T — 검증 및 완료 기준

| 구간 | 우선 회귀 테스트 / 합격 조건 |
| --- | --- |
| 상태/입력 | 로그인/가입/확인/복구 성공·실패·미확인·재전송·중복 제출·응답 유실·미지원 챌린지·취소에 대한 순수 테스트. 실패하는 사례부터 작성 |
| SDK 경계 | 잘못된 설정 실패, 명시적 SRP, 성공 단계 및 유효 Access Token만 세션 생성, code/password/SDK 오류 미노출, 메모리 저장과 늦은 응답 차단 |
| Session | 이전 세션 401/성공 지연, 만료, 로그아웃 실패, 새로고침 후 비로그인. 모든 상태에서 ID/Refresh Token 비전송 |
| HTTP/WS | Native Access Token 허용, 다른 issuer/client·만료·ID Token·임의 Actor Header 거부. 공개 조회·외부 업로드에 토큰 제외. STOMP 재연결/만료/로그아웃 기존 회귀 |
| 화면 | 320/390/768/1280px, 키보드 포커스와 라벨/오류/진행 메시지, 실제 Login·Signup·Verify·Reset 링크와 제출 동작. 최종 상태에서 Cognito 도메인으로 페이지 이동하지 않음 |
| 회원/거래 | JWT sub와 격리 PostgreSQL 회원 행 연결, 미등록/탈퇴/타 사용자 인가 회귀. 상품 등록→검색→입찰→마감·낙찰 계약 유지 |
| CI | Vitest, Playwright SDK 대역, Spring 기존 테스트, Terraform 모의 테스트, `make verify` 통과. #19 실행 금지 |
| 실제 Cognito | 승인된 테스트 계정으로 실제 이메일 가입·코드 재전송/확인·로그인·로그아웃·비밀번호 복구 및 기존 회원의 subject 유지와 프로필 접근 검증. 실제 메일/토큰/비밀번호를 PR 증적에 남기지 않음 |

- #590, #591 각각 별도 PR에서 기능별 회귀와 남은 위험을 보고한다. 이 사양 PR은 구현을 포함하지 않고 #589를 닫지 않는다.
- 자동 검증과 실제 이메일 검증의 결과를 구분한다. 실제 AWS 권한/사용자 직접 인증 등으로 미검증이면 진행 상태를 유지하고 누락된 검증을 명시한다.

## 7. 기술 근거

- [AWS: User Pools 인증 방식 선택](https://docs.aws.amazon.com/cognito/latest/developerguide/cognito-authentication-approach.html): 자체 화면과 관리형 화면의 차이.
- [AWS: SDK 인증 흐름](https://docs.aws.amazon.com/cognito/latest/developerguide/authentication-flows-selection-sdk.html) 및 [InitiateAuth](https://docs.aws.amazon.com/cognito-user-identity-pools/latest/APIReference/API_InitiateAuth.html): 공개 앱의 SRP/challenge 계약.
- [Amplify: Sign-up](https://docs.amplify.aws/react/frontend/auth/sign-up/), [Sign-in](https://docs.amplify.aws/react/frontend/auth/sign-in/), [비밀번호 복구](https://docs.amplify.aws/react/build-a-backend/auth/manage-users/manage-passwords/): 화면 흐름과 nextStep 처리.
- [Amplify: 토큰과 저장소](https://docs.amplify.aws/react/build-a-backend/auth/concepts/tokens-and-credentials/): 메모리 저장소 설정과 SDK 세션 관리.
