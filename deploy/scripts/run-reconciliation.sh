#!/usr/bin/env bash
# 대사 배치를 1회 실행하고 컨테이너를 제거한다. reconciliation-batch.timer 가 매일 호출한다.
set -euo pipefail

APP_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$APP_DIR"

# 컨테이너들은 UTC 로 시각을 기록하고(mock-pg 원장 포함), 배치도 UTC 하루 단위로 대사한다.
# 기본값은 UTC 기준 어제 — 타이머는 UTC 자정이 지난 뒤(00:30 UTC = 09:30 KST)에 실행한다.
# 특정 날짜 재실행: ./scripts/run-reconciliation.sh 2026-12-01
TARGET_DATE="${1:-$(TZ=UTC date -d 'yesterday' +%F)}"

# 이미지 ENTRYPOINT(java -jar app.jar) 뒤에 붙는 key=value 인자는 Spring Batch Job 파라미터가 된다.
docker compose -f docker-compose.prod.yml --env-file .env.prod --profile batch \
  run --rm --no-deps reconciliation-batch "reconciliationDate=${TARGET_DATE}"
