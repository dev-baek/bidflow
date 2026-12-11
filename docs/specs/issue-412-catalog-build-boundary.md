# #412 Catalog 운영 JAR의 빌드 경계

관련: [#412 Catalog 분리 계약](issue-412-catalog-boundary.md), [#413 독립 실행과 경매 생성](https://github.com/dev-baek/bidflow/issues/413).

## S/D · 유지하는 범위

화면, HTTP·Kafka 계약, 데이터 소유권·마이그레이션 위치 및 배포 설정은 그대로 둔다. Catalog는 상품·사진과 접수 상태를, Auction은 경매·입찰·결과를 계속 관리한다.

## B/I · 공유 구현만 의존

- Catalog의 운영 빌드는 Auction용 `:adapters` 전체 대신 `:listing-io`에 의존한다. 실제로 함께 쓰는 S3 이미지 저장소와 경매 생성 봉투 리더만 기존 패키지·동작 그대로 옮긴다. Auction도 같은 구현을 사용하며 Redis·검색·입찰 Lua·Auction DB 마이그레이션은 기존 모듈에 남긴다.
- Catalog의 레거시 이관·DB 역할 격리 테스트에는 Auction JDBC 구현과 마이그레이션이 계속 필요하므로 `:adapters`는 테스트 의존성으로만 허용한다. 운영 모듈 의존성 검사는 이를 다시 운영으로 끌어오는 것을 금지한다.
- Docker 빌드 문맥, 서비스별 `bootJar` 경로, 런타임 프로필·설정은 변경하지 않는다. 새 모듈로 옮긴 기존 테스트도 전체 검증에 포함한다.

## T · 완료 기준

1. 동일한 로컬 Java 21·Gradle 조건에서 변경 전후 Catalog `runtimeClasspath`와 실제 `bootJar`의 중첩 JAR을 대조한다. Catalog에서 `:adapters`·`:search-query`·Spring Data Redis·Lettuce와 입찰 Lua·Auction 마이그레이션이 없어지고, S3·생성 봉투 처리·Catalog 마이그레이션은 남아야 한다. Auction JAR의 기존 입찰·검색 구성은 유지한다.
2. Auction에만 속한 Redis 리소스의 가역적인 임시 변경을 로컬에서 검증한다. 같은 빌드에서 Auction JAR만 갱신되고 Catalog JAR의 해시는 그대로여야 한다. 임시 변경은 PR에 포함하지 않는다.
3. 로컬 통합 테스트에서 Catalog 상품 접수·이미지 업로드·Kafka 생성 결과 흐름과 Auction의 경매 생성·Redis 입찰 회귀를 검증한다. AWS 접속과 #19 부하 실험은 하지 않는다.
