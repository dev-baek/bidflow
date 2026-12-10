# #543 분리 RDS 데이터베이스 준비와 검증

범위: 승인 전에는 설계와 격리 PostgreSQL 검증만 수행한다. 실제 RDS 작업은 [#356](https://github.com/dev-baek/bidflow/issues/356), 검증 창과 비용·정리는 [#524](https://github.com/dev-baek/bidflow/issues/524), 앱 활성화 판정은 [#537](https://github.com/dev-baek/bidflow/issues/537)로 분리한다.

## D · 소유권과 접근

| 서비스 | DB | Flyway 및 권한 적용 주체 | 실행 계정 | Flyway 위치 |
| --- | --- | --- | --- | --- |
| Auction | `bidflow` | `bidflow_auction_owner` | `bidflow_auction_runtime` | `classpath:db/migration` |
| Catalog | `bidflow_catalog` | `bidflow_catalog_owner` | `bidflow_catalog_runtime` | `classpath:db/catalog` |
| Search | 없음 | 없음 | 없음 | 없음 |

- 네 계정 모두 `NOSUPERUSER NOCREATEROLE NOCREATEDB NOREPLICATION NOBYPASSRLS`로 시작한다. 런타임은 소유자나 상대 서비스 역할의 멤버가 아니다.
- 두 애플리케이션 DB의 `PUBLIC` 기본 권한을 제거한다. 각 런타임은 자기 DB의 `CONNECT`, 자기 DB `public` 스키마의 `USAGE`, 업무 테이블의 SELECT/INSERT/UPDATE/DELETE만 받는다. 런타임에 DDL·TEMP·TRUNCATE·Flyway 이력 접근을 허용하지 않는다. Auction의 레거시 쓰기 게이트 및 사진 전환 테이블은 런타임에 읽기만 허용한다. 시스템 DB의 접근 정책은 이 계약에서 변경하지 않는다.

## I · 승인 후 운영자 순서

1. 승인된 검증 RDS·사설 운영 연결·빈 합성 DB인지 확인한다. Terraform은 기본 DB `bidflow`를 먼저 생성한다. 따라서 로컬 클러스터 초기화용 `bootstrap.sql`이나 관리 연결용 `grant-runtime.sql`을 RDS에 실행하지 않는다. 소유권이 예상과 다르거나 기존 테이블·데이터·역할이 확인되면 중단한다. 기존 운영 DB의 테이블 소유권 일괄 변경, 덮어쓰기, 삭제는 이 절차에 없다.
2. 승인된 임시 운영자만 역할을 준비한다. [RDS 관리 역할](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/Appendix.PostgreSQL.CommonDBATasks.Roles.rds_superuser.html)은 PostgreSQL 슈퍼유저가 아니다. `CREATEROLE`, `CREATEDB`, 기존 빈 DB의 현재 소유권 및 대상 소유자에 대한 `SET ROLE` 가능 여부를 먼저 확인한다. 필요한 경우 임시 운영자에게만 제한된 소유자 멤버십을 부여하고 작업 후 제거한다. 런타임에 관리자 또는 소유자 멤버십을 부여하지 않는다.
3. 확인된 빈 `bidflow`의 DB 소유자를 Auction 소유자로 지정하고, `bidflow_catalog`가 없을 때만 Catalog 소유자로 생성한다. 각 소유자가 자기 DB의 `PUBLIC` 권한을 회수하고 런타임에 `CONNECT`를, 자기 DB의 `public` 스키마에 `USAGE`를 부여한다. 스키마가 예상대로 DB 소유자에게 관리되는지 먼저 확인하고, 별도의 ACL이나 소유권이 있으면 중단한다.
4. 해당 이미지와 같은 커밋의 Flyway 마이그레이션만 각 소유자 연결로 적용하고 이력을 확인한다. 초기화 프로세스가 소비·등록·입찰을 시작하지 않도록 Flyway만 실행한다. 같은 소유자 연결로 [Auction 권한 SQL](../../infra/local/catalog-db/grant-auction-runtime.sql)과 [Catalog 권한 SQL](../../infra/local/catalog-db/grant-catalog-runtime.sql)을 각각 적용한다. 파일은 DB나 실행 소유자가 맞지 않으면 역할 권한을 바꾸기 전에 중단한다. 이후 새 테이블이 추가되는 마이그레이션 뒤에도 다시 적용한다.
5. 런타임에서 자기 DB 접근과 상대 DB 접속/DDL 거부를 확인한다. 두 서비스 부팅은 Flyway·SQL 초기화가 꺼진 상태여야 한다. 이 준비 작업은 Auction 쓰기 게이트를 변경하거나 Catalog 쓰기를 열지 않는다.

### Secret과 TLS

- `auction-database`와 `catalog-database` Secret에는 각각 자기 런타임의 `username`·`password` 필드만 둔다. Secret 원문, 소유자 자격 증명 및 RDS 마스터 Secret은 런타임·Terraform 변수/state·증적에 전달하지 않는다. `auction-runtime`과 `catalog-runtime`은 DB 자격 증명과 별개이며 [#535 부팅 사양](issue-535-split-runtime-bootstrap.md)의 등록·퇴역 증명 키 두 개만 허용한다.
- 승인된 리전의 실제 RDS 인스턴스 엔드포인트와 CA 묶음을 사용한다. IP·임의 별칭·검증 없는 연결로 대체하지 않는다. AMI의 `/etc/bidflow/rds-ca.pem`은 root 소유, 0444 또는 0644이며 컨테이너에서는 읽기 전용이다. 운영자 Flyway와 런타임 모두 [`sslmode=verify-full`](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/PostgreSQL.Concepts.General.SSL.html)로 CA와 호스트명을 확인한다.

## T · 게이트에 전달할 증적

- **로컬:** `CatalogDatabaseIsolationIntegrationTest`는 일회용 PostgreSQL 17.5에서 두 소유자가 직접 Flyway와 권한 SQL을 실행한다. 잘못 짝지은 SQL은 중단되고 재적용은 성공한다. 자기 DB 업무 권한과 상대 DB·DDL·TRUNCATE·역할 생성·Flyway 이력의 거부(`42501`), 레거시 쓰기 게이트 보호를 검증한다. 이 테스트는 RDS 관리자 권한이나 실제 TLS 연결을 증명하지 않는다.
- **실계정 확인 후에만:** 검증 실행 ID와 시각, 승인 환경 식별자, 소스 커밋/이미지 digest, DB별 Flyway 최종 버전과 검증 결과, 자기 DB 접근 및 금지 검사 결과, CA와 호스트 검증 결과를 기록한다. 비밀번호·Secret 원문·테스트 데이터는 남기지 않는다. 운영자 멤버십 회수 여부와 증적 경로를 #537에 전달하며, 검증 누락·실패 시 인스턴스는 보류한다.
- **#524 인계:** 사설 운영 클라이언트 접근 창과 회수 대상(임시 DB 역할·멤버십, 서비스별 Secret, 검증 DB 및 AMI/CA 준비물)을 정리 목록에 포함한다. 준비 계약 완료를 실제 RDS 준비 완료로 기록하지 않는다.

2026-12-10 로컬 검증: `./backend/gradlew -p backend :catalog-runtime:test`에서 23개 통과, 실패·스킵 0개. 격리 DB 테스트에서 Flyway는 각각 Auction V15, Catalog V2에 도달했다. `tests/scripts/split-runtime-bootstrap.test.sh`의 JDBC URL·CA·Secret 대역 검증도 통과했다.
