#!/usr/bin/env bash
# 이미지 pull 후 무중단에 가깝게 재기동한다. 변경된 서비스만 재생성된다.
#   ./scripts/deploy.sh               # .env.prod 의 IMAGE_TAG 로 배포
#   ./scripts/deploy.sh sha-1a2b3c4   # 특정 커밋 이미지로 배포 / 롤백
#   ./scripts/deploy.sh sha-1a2b3c4 --no-pull
#                                     # 서버에서 직접 빌드한 이미지로 배포 (레지스트리 pull 생략)
set -euo pipefail

APP_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$APP_DIR"

ENV_FILE=".env.prod"
COMPOSE=(docker compose -f docker-compose.prod.yml --env-file "$ENV_FILE")

if [[ ! -f "$ENV_FILE" ]]; then
  echo "$ENV_FILE 이 없습니다. .env.prod.example 을 복사해 작성하세요." >&2
  exit 1
fi

NEW_TAG=""
PULL=true
for arg in "$@"; do
  case "$arg" in
    --no-pull) PULL=false ;;
    latest|sha-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]) NEW_TAG="$arg" ;;
    *)
      echo "잘못된 인자: $arg (태그는 latest 또는 sha-xxxxxxx, 옵션은 --no-pull)" >&2
      exit 1
      ;;
  esac
done

# Compose 에 먼저 적용하고 기동 성공 후 파일에 기록한다.
IMAGE_TAG="${NEW_TAG:-$(grep -E '^IMAGE_TAG=' "$ENV_FILE" | cut -d= -f2)}"
export IMAGE_TAG

if [[ "$PULL" == false ]]; then
  # 앱에만 never 를 적용한다. 첫 배포의 mysql/Caddy 등은 기본 정책으로 받을 수 있다.
  LOCAL_OVERRIDE="$(mktemp "$APP_DIR/.compose-local.XXXXXX.yml")"
  trap 'rm -f "$LOCAL_OVERRIDE"' EXIT
  {
    echo 'services:'
    for service in payment-service mock-pg-server reconciliation-batch settlement-processor; do
      printf '  %s:\n    pull_policy: never\n' "$service"
    done
  } > "$LOCAL_OVERRIDE"
  COMPOSE+=(-f "$LOCAL_OVERRIDE")
fi

echo "[deploy] 설정 검증"
"${COMPOSE[@]}" config --quiet

if [[ "$PULL" == true ]]; then
  echo "[deploy] 이미지 pull (tag=${IMAGE_TAG})"
  "${COMPOSE[@]}" --profile batch pull
else
  # batch 프로파일의 이미지까지 확인해 기동 전 누락을 잡는다.
  APP_IMAGES="$("${COMPOSE[@]}" --profile batch config --images payment-service mock-pg-server reconciliation-batch settlement-processor)"
  while IFS= read -r image; do
    # Compose config 는 지정한 서비스의 의존성도 반환한다.
    case "$image" in
      */payment-service:*|*/mock-pg-server:*|*/reconciliation-batch:*|*/settlement-processor:*) ;;
      *) continue ;;
    esac
    docker image inspect "$image" >/dev/null 2>&1 || {
      echo "로컬 이미지가 없습니다: $image (먼저 build-and-deploy.sh 로 빌드하세요)" >&2
      exit 1
    }
  done <<< "$APP_IMAGES"
  echo "[deploy] pull 생략 (tag=${IMAGE_TAG}, 로컬 이미지 사용)"
fi

echo "[deploy] 기동"
"${COMPOSE[@]}" up -d --remove-orphans --wait --wait-timeout 300

# Caddyfile 은 파일 마운트라 내용이 바뀌어도 컨테이너가 재생성되지 않는다. 무중단으로 다시 읽게 한다.
echo "[deploy] Caddy 설정 재적용"
"${COMPOSE[@]}" exec -T caddy caddy reload --config /etc/caddy/Caddyfile --adapter caddyfile

# 이후 배치·재기동도 같은 버전을 쓰도록 성공한 태그를 저장한다.
if [[ -n "$NEW_TAG" ]]; then
  sed -i.bak "s/^IMAGE_TAG=.*/IMAGE_TAG=$NEW_TAG/" "$ENV_FILE"
  rm -f "$ENV_FILE.bak"
fi

echo "[deploy] 사용하지 않는 이미지 정리"
docker image prune -f >/dev/null

"${COMPOSE[@]}" ps
echo "[deploy] 완료"
