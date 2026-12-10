# #537 공개 Auction 대상 그룹 사전 준비

- `prepare_split_public_auction`의 기본값은 `false`다. 보류 분리 구성에서만 켤 수 있다. 켜면 기존 공개 HTTPS 리스너에 별개의 Auction 대상 그룹을 [가중치 0](https://registry.terraform.io/providers/hashicorp/aws/6.73.0/docs/resources/lb_listener)으로 연결한다. 기존 공개 대상은 100을 유지하므로 새 그룹으로 공개 REST/WS를 보내지 않는다. `/internal`·`/api/internal`과 하위 경로는 기존대로 404다.
- 새 그룹은 Auction 포트 8080과 `/actuator/health/readiness`만 검사하도록 구성한다. 공개 ALB 보안 그룹과 분리 Auction 보안 그룹 사이에 TCP 8080 규칙만 추가한다. Catalog·Search의 수신 경계나 사설 Auction 대상 그룹은 바꾸지 않는다.
- 이 단계는 ASG를 새 그룹에 등록하지 않고 인스턴스·트래픽·쓰기 게이트도 바꾸지 않는다. 다음 단계에서는 사설 Auction 기동 확인 후 별도 그룹에 등록하고, 대상 그룹의 건강 상태와 사설 smoke 결과를 확인한 뒤에만 가중치 전환을 검토한다. 분리 Auction의 공개 REST·WebSocket 핸드셰이크는 승인된 가중치 전환 이후 확인한다.
