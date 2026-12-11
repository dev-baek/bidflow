# #68 본인 출품의 입찰 접수 거절

관련: [#68 접수 검증](https://github.com/dev-baek/bidflow/issues/68), [#11 입찰 규칙](issue-011-bid-domain.md).

- **S:** 인증된 판매자가 자신의 경매에 직접·자동 입찰하면 `403 OWN_AUCTION_BID_FORBIDDEN`과 본인 출품임을 안내한다. `SELF_BID`는 기존대로 현재 최고 입찰자가 다시 직접 입찰한 경우다.
- **D/B:** 신규 `bid_request`를 넣는 SQL에서 PostgreSQL 경매 `seller_id`와 인증 주체를 비교한다. 본인 출품은 요청·Outbox를 만들지 않으므로 Kafka·Redis·원장·마감은 바뀌지 않는다. 기존 요청·이벤트는 수정하지 않으며, 다른 입찰자는 기존 접수 및 멱등성 동작을 유지한다. 비즈니스 판정을 Lua의 가격 계산 뒤에 두지 않는다.
- **I/T · 완료 기준:** 로컬 저장소 회귀 테스트에서 판매자의 `DIRECT`/`AUTO_MAX`가 부수 효과 없이 실패하고 다른 입찰자의 요청·Outbox가 기존처럼 저장돼야 한다. HTTP 오류 코드와 화면 메시지가 `SELF_BID`와 구분되어야 한다. Kafka 토픽, 스키마, AWS·부하 실험은 범위 밖이다.

검증: 변경 전 저장소 거절 및 브라우저 API의 403 코드 보존 단언이 실패했다. 수정 후 PostgreSQL 정산·접수 통합 11건, HTTP 계약 13건, API·입력·폼 테스트 17건 및 Vite 빌드가 통과했다.
