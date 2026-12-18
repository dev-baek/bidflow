# #587 이메일 회원가입과 계정 복구

## S · 사용자 인증

로그인 화면에서 이메일 로그인, 회원가입, 비밀번호 재설정을 선택한다. Cognito Hosted UI에서 이메일·비밀번호 입력, 인증 코드 발송·확인·재전송, 비밀번호 재설정을 처리한다. 인증 완료 후 기존 콜백과 회원 프로필 등록을 사용한다. 개발자 ID 인증은 사용자 기능이 아니다. 명시적 루프백 테스트 인증은 자동 회귀 검증에만 사용한다.

## D/B · 인증 주체와 보안

신규 사용자 풀은 이메일 로그인과 자동 이메일 검증, 공개 가입, 검증 이메일 복구를 사용한다. BidFlow에는 비밀번호·인증 코드·이메일을 추가 저장하지 않고 기존 Cognito subject와 회원 테이블·거래 기록을 유지한다. 가입·복구도 기존 Authorization Code + S256 PKCE, state, 고정 callback, 토큰 수명 검증을 공유한다. 미완료/취소/오류를 로그인 성공으로 처리하지 않는다.

## I · 적용 경계

이메일 로그인 방식은 생성 후 변경할 수 없는 Cognito 설정이다. 기존 풀 교체가 예상되면 적용을 중단하고 계정/subject 보존 계획을 별도로 승인받는다. 이번 PR은 코드와 모의 검증만 수행하며 AWS 리소스 생성·교체·이메일 발송은 하지 않는다. 실제 발송 한도와 복구 동작은 승인된 AWS 검증에서 확인한다.

참고: [Cognito 로그인 속성](https://docs.aws.amazon.com/cognito/latest/developerguide/user-pool-settings-attributes.html), [가입·복구 페이지](https://docs.aws.amazon.com/cognito/latest/developerguide/managed-login-endpoints.html).

## T · 완료 기준

- 로그인/가입/복구 리다이렉트가 고정 Cognito 주소와 같은 PKCE 안전 규칙을 사용하며 콜백 재사용·오류를 허용하지 않는다.
- Terraform 모의 계획에서 이메일 로그인, 공개 가입, 자동 검증, 이메일 복구를 확인한다. 운영 모드가 테스트 인증으로 자동 전환되지 않는다.
- 기존 회원 프로필·탈퇴·거래 계약과 공통 검증을 유지한다. 실제 Cognito 가입·메일·재설정 실사용 확인은 미배포로 구분한다.
