#!/usr/bin/env bash
# 대사 배치를 1회 실행하고 컨테이너를 제거한다. reconciliation-batch.timer 가 매일 호출한다.
set -euo pipefail

APP_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$APP_DIR"

# 기본값은 KST 기준 어제. 특정 날짜 재실행: ./scripts/run-reconciliation.sh 2026-12-01
TARGET_DATE="${1:-$(TZ=Asia/Seoul date -d 'yesterday' +%F)}"

# 이미지 ENTRYPOINT(java -jar app.jar) 뒤에 붙는 key=value 인자는 Spring Batch Job 파라미터가 된다.
docker compose -f docker-compose.prod.yml --env-file .env.prod --profile batch \
  run --rm --no-deps reconciliation-batch "reconciliationDate=${TARGET_DATE}"
