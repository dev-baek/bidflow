# 격리 PostgreSQL 역할 리허설

이 절차는 빈 **로컬 격리 클러스터** 전용이다. 기존 Compose 볼륨, 복제한 데이터베이스, AWS에는 `bootstrap.sql`을 실행하지 않는다. 테스트는 Testcontainers로 독립 인스턴스를 만들고 자동으로 제거한다.

```sh
./backend/gradlew -p backend :catalog-runtime:test --tests '*CatalogDatabaseIsolationIntegrationTest'
```

수동 검증 시 Compose의 별도 프로젝트/포트/볼륨을 사용하고, PostgreSQL의 첫 DB를 `postgres`로 지정한다. 관리용 `psql` 프로세스에 서로 다른 로컬 암호 네 개(`AUCTION_OWNER_PASSWORD`, `AUCTION_RUNTIME_PASSWORD`, `CATALOG_OWNER_PASSWORD`, `CATALOG_RUNTIME_PASSWORD`)를 전달한다. 운영 자격 증명은 사용하지 않는다.

1. 로컬 관리자로 `postgres`에 접속해 `psql -X`에서 `bootstrap.sql`을 적용한다. 기존 대상 DB 또는 같은 이름의 역할이 있으면 스크립트가 중단된다.
2. 현재 Flyway 마이그레이션을 DB별 소유자로 적용한다. Auction은 `bidflow_auction_owner`로 `bidflow`의 `db/migration`을, Catalog는 `bidflow_catalog_owner`로 `bidflow_catalog`의 `db/catalog`를 적용한다. 로컬 Boot로 마이그레이션할 경우 서비스별 데이터소스 변수로 소유자를 설정하고, 루프백에서 초기화만 마친 뒤 프로세스를 종료한다. 이 단계에서는 등록·소비 작업을 실행하지 않는다.
3. 관리 연결에서 `grant-runtime.sql`을 적용한다. 업무 테이블의 읽기·쓰기만 부여하고 Flyway 이력은 제외한다. 새 테이블이 추가되는 이관 후 다시 실행한다.
4. Auction의 `BIDFLOW_DATABASE_USER`와 Catalog의 `BIDFLOW_CATALOG_DATABASE_USER`를 각 `bidflow_auction_runtime`, `bidflow_catalog_runtime`으로 설정한다. 같은 접두사의 비밀번호·DB URL을 각각 맞추고 `--spring.flyway.enabled=false`로 부팅한다. 런타임에 소유자 암호를 전달하지 않는다.

각 서비스는 상대 DB에 접속할 수 없고, 런타임은 자기 DB에서도 DDL·임시 테이블 생성·소유자 전환·Flyway 이력 읽기를 할 수 없다. 이 스크립트들은 기존 데이터의 복사, 분석 도구 계정, 롤백을 설정하지 않는다.
