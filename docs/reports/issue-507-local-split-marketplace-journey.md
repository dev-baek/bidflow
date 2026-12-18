# #507 분리 서비스 브라우저 검증

사양: [로컬 분리 모드 사용자 여정과 장애 복구](../specs/issue-507-local-split-marketplace-journey.md). 검증 대상은 한 Mac에서 별도 프로세스로 실행한 Auction·Catalog·Search다.

## 2026-12-07 실행 결과

사양 병합 커밋 `0690d6b`과 이 PR의 검증 변경으로 실행했다. 모의 API가 아닌 로컬 Chromium 브라우저에서 두 시나리오가 통과했다.

| 검증 | 관측 |
| --- | --- |
| Auction 중단·복구 | `202 PENDING` → 새로고침·같은 판매자 재로그인 후 `PENDING` 조회 → 실제 연결 실패 → 같은 접수의 `CREATED`. 등록 POST는 총 1회였고, 같은 키로만 조회했다. 생성 이후 상세 링크 및 검색 결과 1건을 확인했다. |
| 정상 거래 | 판매자의 사진 업로드·`202` 접수 → 다른 컨텍스트의 검색 썸네일·상세 사진 로드 → 12,000원 직접 입찰 승인 → 마감. 두 화면의 공개 낙찰가는 12,000원이었고, 입찰자 화면에서만 본인 낙찰을 확인했다. 종료된 상품은 검색에서 제외됐다. |
| 읽기 전용 SQL 대조 | 두 사례 각각 Catalog의 접수·사진·발행된 생성 Outbox 1건과 Auction의 생성 결정·경매 1건. 두 DB의 등록·상품·경매 식별자가 일치했다. 정상 거래는 승인 요청·입찰 원장 1건씩, 최종 상태 `SOLD`, 낙찰가 12,000원, 승자가 테스트 입찰자와 일치했다. |

검증 중 격리 포트를 등록 경로에만 지정했을 때 사진 로드가 실패했다. 검색에서 이미지를 재검증하려면 Auction의 Catalog 사진 조회 포트도 맞춰야 한다. 관련 미통과 회차는 위 성공 건수에 포함하지 않았다.

## 재현 절차

1. 빈 별도 Compose 프로젝트에 PostgreSQL·Kafka·Redis·SeaweedFS·OpenSearch를 띄운다. 새 클러스터의 최초 DB를 `postgres`로 지정한다. [DB 소유자와 런타임 역할](../../infra/local/catalog-db/README.md), [거래 및 생성 Kafka 토픽 준비](issue-477-catalog-kafka-convergence.md#재현-절차)를 적용한다. 예시 포트는 차례로 26437·29097·26387·28337·29207이다. 기존 개발 볼륨을 재사용하지 않는다.
2. `./backend/gradlew -p backend :runtime:bootJar :catalog-runtime:bootJar :search-runtime:bootJar`로 세 아티팩트를 빌드한다. 각 DB 소유자로 Flyway를 적용한 뒤 초기화 프로세스를 종료하고 `grant-runtime.sql`을 적용한다. 격리 Auction DB 소유자로만 `LEGACY → PAUSED → RETIRED`를 적용한다. 두 서비스에는 [전환용 로컬 비밀값](../../infra/local/catalog-db/README.md#분리-등록-리허설-502)을 환경 변수로만 주고, 운영 자격 증명을 사용하지 않는다.
3. 다음 설정으로 세 JAR를 별도 프로세스로 실행한다. Auction과 Catalog는 런타임 역할로 접속하고 `--spring.flyway.enabled=false`를 지정한다. Kafka·저장소 엔드포인트는 위 격리 프로젝트를 사용하며, 테스트에서는 SeaweedFS에서 생성한 `bidflow-images` 버킷을 두 서비스에 지정한다. Search에는 DB 설정을 주지 않는다.

   | 프로세스 | 검증 설정 |
   | --- | --- |
   | Auction `127.0.0.1:28084` | `local,e2e,catalog-creation,catalog-cutover`, `--bidflow.catalog.registration-port=28086`, `--bidflow.catalog.images-port=28086`, `BIDFLOW_SEARCH_ROUTE=candidate`, `BIDFLOW_SEARCH_CANDIDATE_PORT=28087`, `BIDFLOW_SEARCH_LEGACY_CONSUMER_ENABLED=false`. 처음에는 `--spring.kafka.listener.auto-startup=false`. **시작·재시작할 때마다** `--bidflow.e2e.clock-initial="$(date -u +%Y-%m-%dT%H:%M:%SZ)"`를 지정한다. |
   | Catalog `127.0.0.1:28086` | `local-catalog,catalog-creation,catalog-cutover`, `--bidflow.catalog.auction-port=28084`. 접수 시각은 실제 시간을 유지한다. |
   | Search `127.0.0.1:28087` | `local-split-e2e`, `--server.address=127.0.0.1`, `--bidflow.search.e2e-clock=<실행 시작보다 2시간 뒤 UTC ISO 시각>`. 이 고정 시각은 테스트가 앞당겨 발행하는 마감 이벤트에 대한 검증 기준으로만 사용된다. 기본 실행은 시스템 시계와 기존 미래 시각 허용 범위를 사용한다. |

4. 세 서비스 readiness가 `UP`인지 확인하고 루트에서 다음 두 명령을 각 터미널에서 실행한다. 브라우저는 공개 Auction API와 WebSocket만 사용한다.

   ```sh
   VITE_AUTH_MODE=local VITE_API_BASE_URL=http://127.0.0.1:28084 VITE_WS_BASE_URL=ws://127.0.0.1:28084 \
     npm --prefix apps/web run dev -- --host 127.0.0.1 --port 5173 --strictPort

   BIDFLOW_E2E_BASE_URL=http://127.0.0.1:5173 BIDFLOW_E2E_API_BASE_URL=http://127.0.0.1:28084 \
     BIDFLOW_E2E_CATALOG_JOURNEY=1 npm --prefix apps/web run test:e2e -- \
     --workers=1 --grep 'Catalog 분리 검증' --reporter=list --trace=off
   ```

5. `CATALOG_JOURNEY_STOP_AUCTION`이 나오면 이 리허설의 Auction PID에 종료 신호를 보낸다. 실제 조회 연결 실패를 확인한 테스트가 `CATALOG_JOURNEY_START_AUCTION`을 출력하면, 같은 DB와 포트로 **리스너를 활성화**하고 초기 시각을 다시 현재 UTC로 지정해 시작한다. Catalog·Search·Vite와 인프라는 계속 실행한다. 브라우저에 남은 같은 접수 상태가 회복된 뒤 정상 거래 사례가 뒤이어 실행된다.
6. 테스트가 출력한 두 경매 ID로 Catalog의 `catalog_registration`, `catalog_product_image`, `catalog_creation_outbox`와 Auction의 `auction_creation_decision`, `auction`, `bid_request`, `bid_ledger`, `auction_result`를 각각 읽기 전용 트랜잭션에서 대조한다. 다른 테스트 상품이 있어도 제목이나 판매자만으로 합산하지 말고 이번 두 ID를 기준으로 본다. 증적에 원본 식별자·등록 키·파일 URL·자격 증명을 남기지 않는다.
7. 확인이 끝나면 실행한 세 JAR와 Vite를 종료하고 이 리허설 이름을 명시한 Compose만 내린다. 기본 개발 환경이나 다른 프로젝트의 프로세스·볼륨은 건드리지 않는다.

## 검증 한계

로컬 인증·테스트 시계·격리 인프라로 기능과 서비스 경계를 확인하는 절차다. 경매가 흐르는 실제 소요 시간, AWS, 운영 트래픽 전환, 부하·지연 기준을 증명하지 않는다.
