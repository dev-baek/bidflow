# #537 분리 검증 배포 활성화 사전 판정

선행: [#536 네트워크](issue-523-private-service-deployment.md), [#543 DB](issue-543-split-database-preparation.md), [#544 메시징·검색](issue-544-split-messaging-preparation.md). 여기서는 **활성화 후보와 사설 Search 시작 구성**을 AWS 호출 없이 검증한다. Auction/Catalog 시작, 기존 공개 대상 전환 및 서비스별 롤백 검증은 #537의 남은 단위이며 실제 적용은 [#356](https://github.com/dev-baek/bidflow/issues/356) 승인 범위다.

## I · 단계

| 판정 | 입력 | 효과 |
| --- | --- | --- |
| `legacy` | `split_private_deployment = null` | 기존 배포 유지. 검토 입력은 거부한다. |
| `held` | 분리 배포 입력만 사용 | 사설 준비 구성. 분리 ASG 용량은 0이고 기존 공개 REST/WS 기본 대상은 그대로다. |
| `activation-candidate` | 같은 준비 구성에 유효한 `split_activation_review` 입력 | 사전 판정만 통과. 분리 ASG는 여전히 0이고 공개 대상이나 쓰기 상태는 바꾸지 않는다. |
| `private-search` | 후보 + `start_split_search = true` + NAT + 확인된 기존 사설 대상 연결 | Search 희망/최대 용량만 1. Auction·Catalog는 0이고 공개 대상은 그대로다. 상태 출력은 요청을 나타내며 기동 성공을 증명하지 않는다. |

`split_release_fingerprint`는 Terraform이 계정·리전, 세 이미지 digest가 포함된 URI, AMI, 사설 접미사/인증서/영역, 서비스별 Secret **참조**, 공개 도메인과 네트워크 입력을 SHA-256으로 묶은 값이다. 증적을 준비한 뒤 이 입력이 바뀌면 종전 지문은 거부된다. 지문은 승인 대상 입력을 식별할 뿐 적용된 리소스나 Secret의 현재 버전을 증명하지 않는다.

## T · 활성화 후보 검토 입력

`split_activation_review`에는 현재 지문, [#356](https://github.com/dev-baek/bidflow/issues/356)의 검토 댓글 URL, 아래 키에 해당하는 검토 파일의 SHA-256을 넣는다. 값은 파일 본문이 아니며, 누락·추가 키·잘못된 형식·지문 불일치·보류 구성 부재는 계획 오류다.

| 키 | 검토할 증적 |
| --- | --- |
| `database` | DB별 Flyway·접근 격리·RDS TLS와 임시 권한 회수 (#543) |
| `messaging` | MSK 토픽 및 OpenSearch alias·매핑 검사와 실제 환경/수집 식별자 (#544) |
| `tls_dns` | 사설 호스트 3개의 VPC 내부 DNS·TLS 체인/SAN 및 공개 내부 경로 거부 |
| `runtime` | 승인된 ARM64 digest·AMI/CA·실행 역할/Secret 참조·사설 런타임 연결 조건 |
| `cutover` | 예산과 검증 창, 공개 트래픽 보호, 퇴역 확인과 독립 롤백 절차 |

Terraform은 파일 내용이나 댓글 작성자·승인 여부를 확인하지 않는다. 운영자는 실제 검증 환경 ID·시각·현재 리소스/Secret 버전과 파일 해시, 승인 댓글의 범위를 대조한다. 로컬 증적은 실환경 성공을 대신할 수 없다. 사전 판정 통과는 실제 활성화 승인이 아니며, Catalog 신규 쓰기를 열기 전에는 Auction의 `RETIRED` 확인이 여전히 필요하다.

## I/T · 첫 기동은 사설 Search만

- Search는 독립 `search-service-v1` 소비 그룹과 검색 인덱스를 사용한다. 기존 Auction과 거래 그룹을 공유하는 분리 Auction은 시작하지 않는다. 분리 Catalog와 공개 REST/WS의 대상, Auction의 쓰기 게이트도 이 단계에서 변경하지 않는다.
- 승인된 보류 구성을 먼저 준비하고 안쪽 DNS·TLS와 사설 대상 연결을 확인한다. 별도 시작 요청에서 Terraform은 [기존 Search ASG](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/autoscaling_group)를 읽고 해당 계정·리전의 정확한 사설 대상 그룹 하나만 연결됐는지 확인한다. 현재 부팅 환경은 ECR 접근에 NAT가 필요하므로 보류 검토 입력에 이를 포함한다. 운영자는 시작 계획이 Search 용량 외 리소스 변경을 포함하면 중단한다.
- 준비 검토 후 Search만 1대로 올려 readiness 및 검색 소비/색인 반영을 확인한다. 중단할 때는 보류 구성과 증적을 유지하고 시작 요청만 해제해 Search를 0대로 되돌린다. 인덱스나 Kafka 오프셋을 지우거나 되감지 않는다. 이 중단은 실행 중인 AMI·이미지 교체나 롤백 절차를 대신하지 않는다.
