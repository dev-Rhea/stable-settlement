#!/usr/bin/env bash
# 대사 배치를 1회 실행하고 컨테이너를 제거한다. reconciliation-batch.timer 가 매일 인자 없이 호출한다.
#
#   ./scripts/run-reconciliation.sh                       # 정기 실행: UTC 어제 (타이머)
#   ./scripts/run-reconciliation.sh 2026-12-01            # 수동 실행: 매번 새로 대사한다
#   ./scripts/run-reconciliation.sh 2026-12-01 --resume   # 실패한 정기 실행을 실패한 단계부터 이어서
#
# Spring Batch 는 같은 파라미터로 완료된 Job 을 다시 실행하지 않는다. 그래서 정기 실행과 수동 실행의
# 파라미터를 분리한다 (trigger=scheduled / trigger=manual-<시각>).
# - 수동으로 오늘 날짜를 미리 대사해도, 다음 날 정기 실행은 막히지 않고 하루치 전체를 다시 대사한다.
# - 수동 실행은 매번 새 실행이다. 대사 결과·운영 알림은 날짜·결제 단위로 중복 저장되지 않으며,
#   불일치 이벤트는 다시 발행되어 LLM 분석이 새로 실행된다.
set -euo pipefail

APP_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$APP_DIR"

usage() {
  echo "사용법: $0 [YYYY-MM-DD [--resume]]" >&2
  exit 1
}

TRIGGER=scheduled
if [[ $# -eq 0 ]]; then
  # 컨테이너들은 UTC 로 시각을 기록하고(mock-pg 원장 포함), 배치도 UTC 하루 단위로 대사한다.
  # 타이머는 UTC 자정이 지난 뒤(00:30 UTC = 09:30 KST)에 실행한다.
  TARGET_DATE="$(TZ=UTC date -d 'yesterday' +%F)"
elif [[ $# -le 2 ]]; then
  TARGET_DATE="$1"
  if [[ ! "$TARGET_DATE" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}$ ]] || ! date -d "$TARGET_DATE" >/dev/null 2>&1; then
    echo "잘못된 날짜: $TARGET_DATE" >&2
    usage
  fi
  if [[ $# -eq 2 ]]; then
    [[ "$2" == "--resume" ]] || usage
  else
    TRIGGER="manual-$(date -u +%Y%m%dT%H%M%SZ)"
  fi
else
  usage
fi

echo "[reconciliation] date=${TARGET_DATE} trigger=${TRIGGER}"
docker compose -f docker-compose.prod.yml --env-file .env.prod --profile batch \
  run --rm --no-deps reconciliation-batch "reconciliationDate=${TARGET_DATE}" "trigger=${TRIGGER}"
