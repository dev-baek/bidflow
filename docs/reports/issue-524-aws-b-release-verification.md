# #524 AWS B 배포 전 로컬 검증 결과

검증일: 2026-12-10 JST. 기준 커밋은 `4bceb4a8297a8fb9e0683fd476805a679103d387`이다. #562 병합 커밋 `75ac294`과 비교해 변경된 파일은 사양 문서 두 개뿐이다. [사양과 합격 기준](../specs/issue-524-aws-b-release-evidence.md)을 따른다.

## 이미지·기본 회귀·IaC

[세 이미지 빌드 절차](../specs/issue-534-split-service-images.md#b--로컬-이미지)에서 각 이미지를 같은 커밋 아카이브로 새로 빌드했다. 세 이미지 모두 `linux/arm64`, 동일한 revision 라벨과 비루트 `bidflow` 사용자, 네트워크를 끈 컨테이너에서 비어 있지 않은 Boot JAR를 확인했다.

| 서비스 | Docker 로컬 이미지 ID |
| --- | --- |
| Auction | `sha256:cddcbe02e4e885d6bb6f6faf9c6393b5456229b7da093731ff03a0d644f37a26` |
| Catalog | `sha256:cf28e45134e9b6c29e7764456e460519be3a4f14124a4f390cadbef971fb88be` |
| Search | `sha256:b199418d12bdbb679550f032b3039df4d7a69ade0eacee78e33074a7a1c77f58` |

이 ID는 로컬 Docker 증적이다. 실제 ECR 게시나 ECR manifest digest 확인은 하지 않았다.

- 로컬 Java 21 / Node 24에서 `make verify`가 통과했다. [기준 커밋의 CI](https://github.com/dev-baek/bidflow/actions/runs/48522811665)도 통과했다.
- Terraform 1.12.2에서 `init -backend=false`, `fmt -check -recursive`, 검증 루트 `test`가 통과했다. **121개 성공, 0개 실패**다. 기존 기본 모드, 용량 0 준비, 활성화/거부, Auction·Catalog 독립 롤백을 포함한다. 원격 state와 AWS 계정은 사용하지 않았다.

## V16 쓰기 보류

- Testcontainers PostgreSQL에서 마이그레이션 7건과 Catalog DB 역할 격리 1건이 통과했다. 신규 열의 기본값, 퇴역 전 개방 거부, 퇴역 후 개방/보류, 런타임의 변경 권한 차단을 확인했다.
- AWS 등록 Route/HTTP 대역 테스트 5건이 통과했다. 보류 중 새 쓰기 거부와 기존 접수 읽기 보존을 검증했지만 실제 Cognito·사설 ALB는 연결하지 않았다.

## 격리 로컬 브라우저 여정

별도 Compose 프로젝트의 PostgreSQL·Kafka·Redis·SeaweedFS·OpenSearch와 같은 기준 커밋의 세 Boot JAR를 사용했다. DB는 소유자로 마이그레이션한 뒤 각 서비스가 자신의 런타임 계정으로 시작했다. V16을 적용한 격리 Auction DB에서 `RETIRED:false`를 확인했다. 이 로컬 프로필의 동작을 AWS 쓰기 개방으로 해석하지 않는다.

[#507 재현 절차](issue-507-local-split-marketplace-journey.md#재현-절차)와 [#522 Search 장애 옵션](issue-522-aws-split-messaging-search-verification.md#재실행)을 적용했고, Chromium **2/2건 통과**(30.2초)는 테스트 세트 전체 실행 시간이다. 서비스 지연 지표가 아니다.

| 시나리오 | 관측 |
| --- | --- |
| Auction 중단·복구 | 등록 POST 1회로 `202 PENDING`. 새로고침·재로그인 뒤 같은 접수를 복원했다. Auction을 내려 연결 실패를 확인한 뒤 동일 DB로 재시작하자 같은 키가 `CREATED`가 됐고 검색에 한 번 나타났다. |
| Search 중단 중 거래 | 사진이 보인 뒤 Search를 내리니 검색은 `503 SEARCH_UNAVAILABLE`, 경매 상세는 200이었다. 12,000원 직접 입찰을 승인하고 판매자·입찰자 화면의 공개 낙찰가와 본인 낙찰 표시를 확인했다. Search 재시작 후 종료 상품은 검색에서 제외됐다. |
| DB 교차 대조 | 두 사례 모두 등록·상품 ID가 두 DB에서 일치했고, Catalog 사진·발행 요청과 Auction 경매·발행 결과가 각각 한 건이었다. 거래 사례의 승인 요청·원장·`SOLD 12000` 결과도 각각 한 건이었다. |

검증용 런타임·Vite를 종료하고 이번 Compose 프로젝트의 컨테이너·볼륨을 정리했다. 기존 개발 데이터와 Docker 이미지는 유지했다.

## 남은 범위

도쿄 B 구성 비용 재산정, 계정 조회·Plan / Apply·정리 승인 인계는 #524에 남긴다. 실계정 조회·Plan/Apply와 리소스 삭제는 실행하지 않았다.
