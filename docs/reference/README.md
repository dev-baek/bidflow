# BidFlow 시스템 문서 기준본

이 디렉터리는 커밋 `133763e1746fce943d48a908f4c0fabd6954571b`에서 작성한 2026년 12월 17일 기준본이다. DB 정의서는 이 커밋의 Flyway V1~V9를 기준으로 한다. 실제 운영 DB와 AWS 배포 상태는 확인하지 않았다.

| 산출물 | 파일 |
| --- | --- |
| DB 정의서 | [Excel](BidFlow-DB.xlsx) |
| API 명세서 | [Word](BidFlow-API.docx), [OpenAPI](bidflow.openapi.json) |
| 시스템 구성도 | [draw.io](BidFlow-Architecture.drawio), [로컬 SVG](system.svg), [AWS 설계 SVG](aws.svg) |
| 전체 묶음 | [ZIP](BidFlow-specs.zip) |

이후 main에는 V10 이후 DB 변경, Catalog·Search 분리 구성, Cognito User Pool 설정 및 React 로그인 연동이 추가됐다. 기준본은 변경 전 계약을 확인할 때 사용한다. [현행 공개·회원 API 명세](../api/bidflow.openapi.json)와 [사용자 계정 사양](../specs/user-account.md)에서 현재 계약과 설계를 확인할 수 있다.
