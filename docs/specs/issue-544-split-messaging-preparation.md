# #544 MSK 토픽과 OpenSearch 검색 인덱스 사전 준비

범위: [#537](https://github.com/dev-baek/bidflow/issues/537) 활성화 전에 필요한 운영자 계약과 오프라인 증적 검사. 실제 준비와 검증은 [#356](https://github.com/dev-baek/bidflow/issues/356)의 별도 승인 이후에만 한다. 런타임 IAM·부팅·로컬 Compose 기본값은 바꾸지 않는다.

## D/I · MSK 토픽

- [분리 토픽 목록](../../infra/kafka/split-topics.json)은 기존 거래의 `bid-command`, `bid-event`와 각 DLT, 신규 생성 요청·결과와 각 DLT, `search-state-event`를 합친 9개다. 기존 로컬 초기화의 `listing-event`와 `listing-event.DLT`는 레거시 호환용이다. 분리 런타임에 추가하거나 기존 브로커에서 삭제하지 않는다.
- 검증 기준은 각 토픽의 파티션 3개, 복제 계수 3, `retention.ms=604800000`, `cleanup.policy=delete`다. 로컬 스크립트의 복제 계수 1은 단일 로컬 브로커용이다. 키와 소비 그룹은 [#522 계약](issue-522-aws-split-messaging-search.md)을 유지한다. 원본과 DLT의 파티션 수를 같게 둬 기존 실패 라우팅과 맞춘다.
- 승인 뒤에는 Tokyo 사설 클라이언트에서 IAM 인증(`SASL_SSL`/`AWS_MSK_IAM`)으로 지정된 클러스터만 확인한다. [MSK Serverless 설정](https://docs.aws.amazon.com/msk/latest/developerguide/serverless-config.html)에 따라 Kafka CLI/AdminClient를 사용한다. 기존 토픽은 재사용 전 정책을 대조하고, 없는 토픽만 생성한다. 재실행 시 기존 정책이 다르면 **중단**하며 자동으로 파티션 변경·보존 설정 수정·삭제·오프셋 리셋을 하지 않는다.
- 임시 운영 역할에만 해당 클러스터의 연결/조회 및 정확한 토픽 ARN의 생성·조회·동적 설정 조회 권한을 준다. 앱 역할은 [#535](issue-535-split-runtime-iam.md)의 발행·소비 계약을 그대로 유지한다. 임시 운영 역할을 거래 앱에 붙이거나 운영자 준비에 메시지 본문 읽기·쓰기를 요구하지 않는다. 실제 Auction/Catalog 멱등 발행과 그룹 소비는 별도 스모크에서 각 런타임 역할로 확인한다.

## D/I · Search 인덱스

- 독립 Search의 기준은 `bidflow-search-v1`과 [런타임 매핑 원본](../../backend/services/search/runtime/src/main/resources/search-index.json)이다. `bidflow-search-read`와 `bidflow-search-write` 모두 그 단일 인덱스를 가리키며 쓰기 alias에는 `is_write_index: true`를 지정한다. 필터나 라우팅은 사용하지 않는다. `bidflow-products-*`는 레거시 모드라 재사용하지 않는다.
- 승인된 OpenSearch 도메인의 사설 HTTPS 관리 경로에서만 임시 운영 역할로 [SigV4 서명](https://docs.aws.amazon.com/opensearch-service/latest/developerguide/managedomains-signing-service-requests.html)을 붙인다. 최초 준비 시 이름과 alias 충돌이 없음을 확인한 뒤 매핑과 두 alias를 같은 인덱스 생성 요청으로 준비한다. 기존 인덱스가 계약과 일치하면 재사용하고, 일부만 있거나 다른 인덱스도 가리키면 중단한다. 매핑을 덮어쓰거나 alias를 자동으로 옮기거나 인덱스를 삭제하지 않는다.
- 운영자 권한은 지정 도메인에서 필요한 인덱스 준비와 메타데이터 조회 경로에 한정한다. Search 실행 역할에는 추가 권한을 주지 않는다. alias 조회와 버전 지정 문서 쓰기가 실제 IAM 경로에 매칭되는지는 실제 계정에서 Search 역할로 따로 확인한다.

## T · #537 및 검증 창 인계

1. 운영자가 승인한 실행의 토픽별 `--describe` 요약을 한 텍스트 파일로 모은다. 각 헤더에 명시적인 `retention.ms`, `cleanup.policy`가 있어야 한다. OpenSearch에서는 전체 `GET /_alias/bidflow-search-read,bidflow-search-write`와 `GET /bidflow-search-v1/_mapping` 응답을 별도 JSON으로 보존한다. IAM 자격 증명, Kafka 메시지, 문서 본문은 수집하지 않는다.
2. 오프라인에서 `node scripts/check-split-messaging-preparation.mjs topics.txt aliases.json mapping.json`을 실행한다. 일치하면 `SPLIT_MESSAGING_CONTRACT_MATCHED`, 다르거나 파일이 잘못됐으면 진단 코드 및 종료 코드 1이다. 검사기는 네트워크 호출이나 상태 변경을 하지 않는다. 이 결과는 파일 내용의 일치만 나타내므로, 입력 출처·실행 식별자·클러스터/도메인·수집 시각과 실제 서비스 역할 스모크 결과를 함께 남긴다. 자료가 누락되거나 불일치하면 #537은 보류한다.
3. [#524](https://github.com/dev-baek/bidflow/issues/524)에 운영자 역할과 사설 접근 창, 예상 토픽/인덱스 목록을 인계한다. [#357](https://github.com/dev-baek/bidflow/issues/357) 정리는 승인된 검증 리소스만 대상으로 하며 역할·세션·임시 네트워크 접근 경로까지 회수한다.
