# #587 이메일 회원가입과 계정 복구

후속: [#589 자체 인증 화면](issue-589-custom-authentication.md)은 기존 Cognito 계정·회원 계약을 유지하면서 관리형 화면을 대체하는 제안이다. 아래는 #587 병합 당시의 인증 방식이며 후속 구현 전까지 유효하다.

## S · 사용자 인증

로그인 화면에서 이메일 로그인, 회원가입, 비밀번호 재설정을 선택한다. Cognito Hosted UI에서 이메일·비밀번호 입력, 인증 코드 발송·확인·재전송, 비밀번호 재설정을 처리한다. 인증 완료 후 기존 콜백과 회원 프로필 등록을 사용한다. 배포용과 로컬 실행 모두 개발자/테스트 ID 인증 모드를 제공하지 않는다.

## D/B · 인증 주체와 보안

신규 사용자 풀은 대소문자를 구별하지 않는 이메일 로그인과 자동 이메일 검증, 공개 가입, 검증 이메일 복구를 사용한다. BidFlow에는 비밀번호·인증 코드·이메일을 추가 저장하지 않고 기존 Cognito subject와 회원 테이블·거래 기록을 유지한다. 가입·복구도 기존 Authorization Code + S256 PKCE, state, 고정 callback, 토큰 수명 검증을 공유한다. 미완료/취소/오류를 로그인 성공으로 처리하지 않는다. 기존 5분 인증 거래가 만료됐다면 인증 완료 후 다시 로그인한다.

## I · 적용 경계

이메일 로그인 방식은 생성 후 변경할 수 없는 Cognito 설정이다. 기존 풀 교체가 예상되면 적용을 중단하고 계정/subject 보존 계획을 별도로 승인받는다. 이번 PR은 코드와 모의 검증만 수행하며 AWS 리소스 생성·교체·이메일 발송은 하지 않는다. 실제 발송 한도와 복구 동작은 승인된 AWS 검증에서 확인한다.

참고: [Cognito 로그인 속성](https://docs.aws.amazon.com/cognito/latest/developerguide/user-pool-settings-attributes.html), [가입·복구 페이지](https://docs.aws.amazon.com/cognito/latest/developerguide/managed-login-endpoints.html).

## T · 완료 기준

- 로그인/가입/복구 리다이렉트가 고정 Cognito 주소와 같은 PKCE 안전 규칙을 사용하며 콜백 재사용·오류를 허용하지 않는다.
- Terraform 모의 계획에서 이메일 로그인, 공개 가입, 자동 검증, 이메일 복구를 확인한다. 운영 모드가 테스트 인증으로 자동 전환되지 않는다.
- 프런트엔드에는 Cognito만 허용한다. Auction HTTP와 STOMP는 임의 사용자 ID를 인증하지 않는다. 자동 검증에서 테스트용 인증 주체는 검증된 JWT 경계를 사용하며 DB 통합 검증에서는 같은 subject의 회원 행을 격리 DB에 준비한다. 외부 실제 인증 검증은 승인된 Cognito 테스트 계정을 사용한다. Catalog의 내부 서비스 간 subject 전달은 인증이 아니다.
- 기존 회원 프로필·탈퇴·거래 계약과 공통 검증을 유지한다. 실제 Cognito 가입·메일·재설정 실사용 확인은 미배포로 구분한다.
