# #537 공개 Auction 대상 그룹 사전 준비

- `prepare_split_public_auction`의 기본값은 `false`다. 보류 분리 구성에서만 켤 수 있다. 켜면 기존 공개 HTTPS 리스너에 별개의 Auction 대상 그룹을 [가중치 0](https://registry.terraform.io/providers/hashicorp/aws/6.73.0/docs/resources/lb_listener)으로 연결한다. 기존 공개 대상은 100을 유지하므로 새 그룹으로 공개 REST/WS를 보내지 않는다. `/internal`·`/api/internal`과 하위 경로는 기존대로 404다.
- 새 그룹은 Auction 포트 8080과 `/actuator/health/readiness`만 검사하도록 구성한다. 공개 ALB 보안 그룹과 분리 Auction 보안 그룹 사이에 TCP 8080 규칙만 추가한다. Catalog·Search의 수신 경계나 사설 Auction 대상 그룹은 바꾸지 않는다.
- 대상 그룹 준비만으로 ASG를 등록하거나 인스턴스·트래픽·쓰기 게이트를 바꾸지 않는다.

## I/T · 가중치 0에서 등록

1. [사설 Auction·Catalog 시작](issue-537-auction-catalog-cutover.md)을 별도로 완료한다. 그다음 `prepare_split_public_auction`을 유지한 상태에서 `register_split_public_auction`을 명시한다(기본 `false`). 기존 분리 Auction ASG의 희망 용량이 1인지 확인하고 나서 공개 대상 그룹 연결을 추가한다. 이 값은 정상 인스턴스가 이미 있다는 증명이 아니다.
2. 사설 대상 연결은 유지한다. 분리 Auction에만 같은 계정·리전의 지정된 공개 그룹을 추가로 허용하고, Catalog·Search는 계속 사설 그룹 하나만 사용한다. 리스너 가중치는 기존 100/신규 0이고 내부 404도 그대로다.
3. 공개 대상 그룹의 상태와 사설 smoke 결과를 확인한 뒤에만 별도 가중치 전환을 검토한다. 분리 Auction의 공개 REST·WebSocket 핸드셰이크는 승인된 가중치 전환 이후 확인한다. 등록을 취소할 때는 가중치 0을 확인하고 먼저 `register_split_public_auction`을 끈다. 기존 공개 그룹이나 사설 연결은 건드리지 않는다.
