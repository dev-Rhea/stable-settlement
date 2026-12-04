#!/usr/bin/env bash
# 이미지 pull 후 무중단에 가깝게 재기동한다. 변경된 서비스만 재생성된다.
#   ./scripts/deploy.sh               # .env.prod 의 IMAGE_TAG 로 배포
#   ./scripts/deploy.sh sha-1a2b3c4   # 특정 커밋 이미지로 배포 / 롤백
set -euo pipefail

APP_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$APP_DIR"

ENV_FILE=".env.prod"
COMPOSE=(docker compose -f docker-compose.prod.yml --env-file "$ENV_FILE")

if [[ ! -f "$ENV_FILE" ]]; then
  echo "$ENV_FILE 이 없습니다. .env.prod.example 을 복사해 작성하세요." >&2
  exit 1
fi

# 태그를 .env.prod 에 기록해 이후 배치 실행·수동 `compose up` 도 같은 버전을 쓰게 한다 (롤백 유지).
if [[ $# -ge 1 ]]; then
  if [[ ! "$1" =~ ^(latest|sha-[0-9a-f]{7})$ ]]; then
    echo "잘못된 태그: $1 (latest 또는 sha-xxxxxxx)" >&2
    exit 1
  fi
  sed -i "s/^IMAGE_TAG=.*/IMAGE_TAG=$1/" "$ENV_FILE"
fi
IMAGE_TAG="$(grep -E '^IMAGE_TAG=' "$ENV_FILE" | cut -d= -f2)"

echo "[deploy] 설정 검증"
"${COMPOSE[@]}" config --quiet

echo "[deploy] 이미지 pull (tag=${IMAGE_TAG})"
"${COMPOSE[@]}" --profile batch pull

echo "[deploy] 기동"
"${COMPOSE[@]}" up -d --remove-orphans --wait --wait-timeout 300

echo "[deploy] 사용하지 않는 이미지 정리"
docker image prune -f >/dev/null

"${COMPOSE[@]}" ps
echo "[deploy] 완료"
