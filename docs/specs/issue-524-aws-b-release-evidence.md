# #524 AWS B 배포 전 검증 기준

상위 [#520](issue-520-aws-split-deployment.md) · 선행 [#523](issue-523-private-service-deployment.md) · 실행 [#356](https://github.com/dev-baek/bidflow/issues/356) · 정리 [#357](https://github.com/dev-baek/bidflow/issues/357).

이 문서는 승인 전에 검토할 증적과 다음 단계의 차단 조건을 정의한다. 문서 병합은 계정 조회, 원격 state 접근, 실제 Plan/Apply 또는 삭제 승인이 아니다.

## S · 검증할 화면

격리 로컬에서 판매자 등록·사진 → 검색·경매 상세 → 입찰·마감을 확인하고, Search 장애 중에도 기존 경매 상세·거래가 가능한지 확인한다. V16의 기본 보류·퇴역 이후 개방 조건은 실제 PostgreSQL 테스트로, AWS 모드의 HTTP 쓰기 차단과 기존 접수 조회는 대역 테스트로 따로 확인한다. 로컬 `catalog-cutover`에는 AWS 모드의 쓰기 보류 조건을 강제로 적용하지 않는다. 로컬 인증·테스트 시계 결과를 Cognito나 운영 시간의 검증으로 보지 않는다.

## D · 증적과 보존

- [#543 DB 준비](issue-543-split-database-preparation.md)의 Auction/Catalog 스키마·소유자·런타임 계정과 [#544 메시징·검색 계약](issue-544-split-messaging-preparation.md)의 토픽·그룹·DLT·alias를 체크한다. 로컬에서 신규 DB만 사용하며 운영 DB를 조회하지 않는다.
- 증적에는 기준 커밋, CI 실행 링크, 이미지별 로컬 ID, 각 검증의 종료 결과만 남긴다. 로컬 ID는 ECR digest와 다르다. 접속 문자열·토큰·사용자 데이터·전체 Terraform state는 기록하지 않는다.

## B/T · 릴리스 판정

| 확인할 항목 | 통과 기준 |
| --- | --- |
| ARM64 이미지 | 동일 커밋을 `git archive`한 입력에서 Auction·Catalog·Search를 각각 빌드한다. `linux/arm64`, 동일한 revision 라벨, 비루트 사용자, 비어 있지 않은 JAR를 [#534 절차](issue-534-split-service-images.md#b--로컬-이미지)로 확인한다. |
| 기본 회귀 | 같은 커밋에서 `make verify`로 Spring·웹·스크립트·빌드를 확인한다. DB/Kafka 통합이나 실제 AWS 검증으로 간주하지 않는다. |
| 모의 IaC | `terraform init -backend=false` 후 검증 루트 모의 테스트로 기존 기본값, 용량 0 준비, 활성화·거부, 서비스별 롤백을 통과한다. [#537 독립 롤백](issue-537-independent-rollback.md)의 모의 계획·로컬 DB/오프셋 결과를 실제 배포 성공과 구분한다. |
| 로컬 사용자 여정 | [#507 재현 절차](../reports/issue-507-local-split-marketplace-journey.md#재현-절차)와 [#522 장애 검증](../reports/issue-522-aws-split-messaging-search-verification.md)을 기준으로 다시 실행한다. 이전 증적 이후 V16 쓰기 보류와 등록 라우팅이 바뀌었으므로 이전 Chromium 결과를 새 커밋 결과로 대신하지 않는다. |

### 확보한 기준선

- 2026-12-10 JST 기준 배포 후보는 `4bceb4a8297a8fb9e0683fd476805a679103d387`(#561 병합)이다. [해당 커밋의 main CI](https://github.com/dev-baek/bidflow/actions/runs/48522811665)에서 `make verify`와 Chromium UI 스모크가 통과했다. 별도로 Node 24.15.0에서 로컬 Vitest 148건이 통과했다.
- CI의 UI 스모크는 세 서비스와 실제 로컬 DB·Kafka를 붙인 브라우저 여정을 대신하지 않는다. 이미지·IaC·DB 증적은 [검증 결과](../reports/issue-524-aws-b-release-verification.md)에 따로 기록한다.

## I · 승인 인계

[도쿄 B 비용과 배포·정리 승인표](issue-524-aws-b-cost-and-handoff.md)를 #356/#357의 기준으로 사용한다.

1. 공개 도쿄 단가로 B 구성의 예상 비용을 갱신한다. 월 10만 원 가정과 최초 검증 창의 예상 비용을 분리한다. 기존 [#355의 A 구성 비용](issue-355-aws-verification-approval.md)은 B 승인 근거로 재사용하지 않는다.
2. #356에 DB/토픽/alias, 사설 HTTPS·DNS·인증서, 임시 운영 클라이언트, 보류/활성화 차단 기준을 연결한다. 공개 접근이나 앱 권한 추가로 사전 준비를 우회하지 않는다.
3. #357에는 종료 시각, 삭제 담당, 로그·백업·이미지·DNS 등 보존 예외와 잔존 청구 확인을 연결한다.
4. 1차 **계정 조회·Plan** 승인과 2차 **Apply·정리** 승인을 분리한다. 1차로 설치·생성에 착수하지 않는다.
