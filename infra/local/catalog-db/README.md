# 격리 PostgreSQL 역할 리허설

이 절차는 빈 **로컬 격리 클러스터** 전용이다. 기존 Compose 볼륨, 복제한 데이터베이스, AWS에는 `bootstrap.sql`을 실행하지 않는다. 테스트는 Testcontainers로 독립 인스턴스를 만들고 자동으로 제거한다.

```sh
./backend/gradlew -p backend :catalog-runtime:test --tests '*CatalogDatabaseIsolationIntegrationTest'
```

수동 검증 시 Compose의 별도 프로젝트/포트/볼륨을 사용하고, PostgreSQL의 첫 DB를 `postgres`로 지정한다. 관리용 `psql` 프로세스에 서로 다른 로컬 암호 네 개(`AUCTION_OWNER_PASSWORD`, `AUCTION_RUNTIME_PASSWORD`, `CATALOG_OWNER_PASSWORD`, `CATALOG_RUNTIME_PASSWORD`)를 전달한다. 운영 자격 증명은 사용하지 않는다.

1. 로컬 관리자로 `postgres`에 접속해 `psql -X`에서 `bootstrap.sql`을 적용한다. 기존 대상 DB 또는 같은 이름의 역할이 있으면 스크립트가 중단된다.
2. 현재 Flyway 마이그레이션을 DB별 소유자로 적용한다. Auction은 `bidflow_auction_owner`로 `bidflow`의 `db/migration`을, Catalog는 `bidflow_catalog_owner`로 `bidflow_catalog`의 `db/catalog`를 적용한다. 로컬 Boot로 마이그레이션할 경우 서비스별 데이터소스 변수로 소유자를 설정하고, 루프백에서 초기화만 마친 뒤 프로세스를 종료한다. 이 단계에서는 등록·소비 작업을 실행하지 않는다.
3. 각 DB의 소유자로 `grant-auction-runtime.sql` 또는 `grant-catalog-runtime.sql`을 적용한다. 로컬 관리자는 편의 래퍼 `grant-runtime.sql`로 두 파일을 한 번에 실행할 수 있다. 업무 테이블의 읽기·쓰기만 부여하며 Flyway 이력은 제외한다. 새 테이블이 추가되는 이관 후 다시 실행한다. AWS 준비 절차와 증적 범위는 [#543 분리 DB 사양](../../../docs/specs/issue-543-split-database-preparation.md)을 따른다.
4. Auction의 `BIDFLOW_DATABASE_USER`와 Catalog의 `BIDFLOW_CATALOG_DATABASE_USER`를 각 `bidflow_auction_runtime`, `bidflow_catalog_runtime`으로 설정한다. 같은 접두사의 비밀번호·DB URL을 각각 맞추고 `--spring.flyway.enabled=false`로 부팅한다. 런타임에 소유자 암호를 전달하지 않는다.

각 서비스는 상대 DB에 접속할 수 없고, 런타임은 자기 DB에서도 DDL·임시 테이블 생성·소유자 전환·Flyway 이력 읽기를 할 수 없다.

## Auction 레거시 등록 쓰기 차단 (#498)

신규 등록만 차단한다. 이미 저장된 키의 재시도와 경매 상세·입찰·마감은 그대로다.
격리 리허설에서 Auction DB 소유자로 `update public.legacy_listing_write_gate set phase = 'PAUSED' where singleton;`을 커밋한다. 이미 등록 행을 쓰는 트랜잭션은 먼저 완료된다. 이 커밋 이후 레거시 신규 등록은 `503 LISTING_REGISTRATION_UNAVAILABLE`이다.

**Catalog 쓰기를 열기 전**에만 `PAUSED → LEGACY`로 돌아갈 수 있다. 전환이 승인된 뒤 `PAUSED → RETIRED`는 되돌릴 수 없으므로 이번 단계만으로 실행하지 않는다. 런타임 계정에는 상태 수정 권한이 없다. #499에서 등록 진입점을 전환하며, 구 경로로 자동 폴백하지 않는다.

## 분리 등록 리허설 (#502)

분리 등록은 기본값에서 꺼져 있다. 격리 환경의 Auction은 `local,catalog-creation,catalog-cutover`와 `--server.address=127.0.0.1`, Catalog는 `local-catalog,catalog-creation,catalog-cutover`를 함께 사용한다. 두 프로세스에 같은 일회성 전환 전용 `BIDFLOW_CATALOG_CUTOVER_SECRET`(32바이트 난수의 소문자 16진수 64자)을 환경 변수로만 제공한다. 프런트·로그·리포지터리에는 저장하지 않는다. 셸에서 생성할 때 출력하지 않도록 `export BIDFLOW_CATALOG_CUTOVER_SECRET=$(openssl rand -hex 32)`를 사용할 수 있다.

양방향 HTTP는 루프백 포트만 쓴다. 기본 Catalog 포트는 8082(`bidflow.catalog.registration-port`), Auction 포트는 8080(`bidflow.catalog.auction-port`)이다. DB가 `RETIRED`임을 확인하지 못하면 Auction은 등록을 전달하지 않고 Catalog도 서명·신규 등록을 중지한다. 전체 전환 및 복구 조건은 [#502 사양](../../../docs/specs/issue-502-catalog-cutover-guard.md)을 따른다. 이 설정을 기본 개발 서비스나 AWS에 적용하지 않는다.

## 레거시 스냅샷 스테이징 (#490)

기존 DB 및 서비스는 사용하지 않는다. 격리 복사본의 등록·입찰·마감 등 쓰기를 중지하고, Outbox와 소비를 정리한 뒤 Auction과 Catalog 프로세스를 모두 내린 상태에서 실행한다. 대상에는 최신 Catalog Flyway 마이그레이션이 적용되어 있어야 한다.

```sh
umask 077
snapshot=$(mktemp -t bidflow-catalog)
psql -Xq -h 127.0.0.1 -p "${BIDFLOW_REHEARSAL_DB_PORT:?}" -U bidflow_auction_owner -d bidflow \
  -f infra/local/catalog-db/export-legacy.sql > "$snapshot" &&
psql -Xq -h 127.0.0.1 -p "${BIDFLOW_REHEARSAL_DB_PORT:?}" -U bidflow_catalog_owner -d bidflow_catalog \
  -f infra/local/catalog-db/import-legacy.sql < "$snapshot"
```

포트는 격리 오케스트레이션의 포트를 지정하고, 암호는 명령줄이 아닌 로컬 인증 설정 또는 프롬프트로 제공한다. 파일에는 상품 설명·판매자·객체 키·등록 키/해시가 들어 있으므로 공유하거나 커밋하지 않고 검증 후 삭제한다. 파일 끝의 매니페스트와 전체 건수를 확인하고, 저장된 행이 스냅샷과 다르면 기존 값을 덮어쓰지 않고 반입 전체를 롤백한다. 같은 파일을 다시 반입해도 결과는 동일하다.

이 단계는 Catalog에 복사본만 만든다. Auction의 검색 버전과 거래 원장은 그대로 남고, 기존 키에서 생기는 신규 Kafka 이벤트는 없다. 기존 키의 HTTP 재시도는 #491, 전환·롤백 리허설은 #488을 참고한다.

### 사진 읽기 전환 (#504)

빈 대상에 스냅샷을 반입한 뒤, 양쪽 서비스의 쓰기가 멈춰 있고 Auction 게이트가 `PAUSED`인 같은 격리 복사본에서만 실행한다. 기존 스냅샷 명령과 같은 루프백 포트·DB 소유자·파일 보호를 사용한다.

1. Catalog 소유자로 `export-legacy-media-proof.sql`을 `psql -Xq -f`로 실행해 별도 보호 파일에 저장한다. 신규 Catalog 기록이 이미 있으면 중단한다.
2. Auction 소유자로 `psql -Xq -f infra/local/catalog-db/switch-legacy-media.sql < "$proof_file"`을 실행한다. 원본 등록·상품·사진과 같은 경우만 경매별 표시를 저장하고, 값이 다르거나 파일이 잘렸으면 커밋하지 않는다. 같은 검증 파일의 재실행은 중복 표시를 만들지 않는다.
3. Auction의 `local,catalog-creation` 사진 조회로 같은 URL·ID·파일을 확인한다. Catalog 중단이면 전환된 사진 경로는 `503`, 기존 상세는 그대로다. 등록 키와 연결되지 않은 경매의 사진은 기존 경로에 남는다. Search 경로 전환은 별도다.
4. 새 쓰기를 열기 전, `PAUSED`에서만 Auction 소유자로 `restore-legacy-media.sql`을 실행해 표시를 제거할 수 있다. 원본 사진이나 경매·입찰·검색 버전을 덮어쓰지 않는다. `RETIRED` 이후에는 스크립트가 복원을 거부한다. 대조 파일은 검증 후 삭제한다.
