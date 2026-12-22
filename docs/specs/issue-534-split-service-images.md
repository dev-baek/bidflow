# #534 세 서비스 ARM64 이미지와 digest 계약

상위: [#523 독립 서비스 사설 배포](issue-523-private-service-deployment.md). 이 단계는 로컬 빌드와 검증 환경의 저장소·입력 형식까지만 정의한다. IAM·EC2 연결은 #535이며, 실계정 ECR이나 원격 state에는 연결하지 않는다.

| 서비스 | Dockerfile | 이미지 URI의 저장소 | 컨테이너 포트 |
| --- | --- | --- | --- |
| Auction | `Dockerfile` | 기존 `bidflow-verification-application` | 8080 |
| Catalog | `backend/services/catalog/runtime/Dockerfile` | `bidflow-verification-catalog` | 8082 |
| Search | `backend/services/search/runtime/Dockerfile` | `bidflow-verification-search` | 8080 |

## B · 로컬 이미지

세 이미지는 같은 Git 커밋에서 개별 Boot JAR를 빌드한다. 기존 Auction·Search Dockerfile과 엔트리포인트는 바꾸지 않는다. Catalog는 기존 로컬 포트 8082를 노출하되 바인딩과 실행 프로필은 바꾸지 않는다. 사설 런타임 바인딩·대상 그룹 연결은 #535/#536에서 지정한다.

```bash
set -euo pipefail
revision=$(git rev-parse HEAD)
for entry in auction:Dockerfile catalog:backend/services/catalog/runtime/Dockerfile search:backend/services/search/runtime/Dockerfile; do
  service=${entry%%:*}
  dockerfile=${entry#*:}
  tag="bidflow-${service}:${revision}"
  git archive "$revision" | docker buildx build --platform linux/arm64 --load \
    --file "$dockerfile" --tag "$tag" --label "org.opencontainers.image.revision=$revision" -
  test "$(docker image inspect --format '{{.Os}}/{{.Architecture}} {{.Config.User}} {{index .Config.Labels "org.opencontainers.image.revision"}}' "$tag")" \
    = "linux/arm64 bidflow $revision"
  docker run --rm --network none --entrypoint sh "$tag" -ec 'test "$(id -u)" -ne 0; test -s /opt/bidflow/app.jar'
done
```

공개 베이스 이미지나 빌드 의존성은 받을 수 있지만 컨테이너 검증은 네트워크를 끄고 실행한다. 로컬 이미지 ID는 ECR manifest digest가 아니며, ECR 입력으로 쓰지 않는다. [Docker Buildx](https://docs.docker.com/reference/cli/docker/buildx/build/)

## I/T · 배포 입력과 검증

- 기본 `enable_split_image_repositories=false`에서는 새 저장소가 없다. 준비 모드만 명시하면 Catalog/Search 저장소를 만들 수 있지만 새 런타임은 이 코드에서 만들지 않는다. 기존 Auction 이미지 입력·ECR·런타임은 그대로다.
- 준비 모드의 두 저장소는 immutable 태그, push 스캔, 암호화, 강제 삭제 금지를 적용한다. 준비 시 `split_service_images={}`도 가능하다. 입력을 제공할 때 서비스는 `catalog` 또는 `search`여야 하고, 각 이름에 해당하는 승인 계정·도쿄 ECR URI와 `@sha256:<64자리 소문자 16진수>`가 필요하다. 두 이미지가 모두 필요한 활성화 조건은 #537에 남긴다.
- 모의 Terraform에서 기본값·저장소 준비·정상 digest·다른 저장소·태그·계정/리전·알 수 없는 서비스 입력을 확인한다. URI 형식 검증은 그 저장소에서의 manifest 존재와 ARM64를 입증하지 않는다. 실제 digest 확인·게시·이전 이미지 보존 및 삭제는 승인된 배포에서 따로 확인한다.
