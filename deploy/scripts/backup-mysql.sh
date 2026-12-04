#!/usr/bin/env bash
# MySQL 논리 백업 → gzip → S3 업로드. systemd 타이머(mysql-backup.timer)가 매일 실행한다.
# S3 버킷에는 Lifecycle 규칙(예: 30일 후 삭제)을 걸어 비용을 고정한다.
set -euo pipefail

APP_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$APP_DIR"

# shellcheck disable=SC1091
set -a; . ./.env.prod; set +a

if [[ -z "${BACKUP_S3_BUCKET:-}" ]]; then
  echo "BACKUP_S3_BUCKET 이 설정되지 않아 백업을 건너뜁니다." >&2
  exit 1
fi

BACKUP_DIR="${APP_DIR}/backups"
STAMP="$(date +%Y%m%d-%H%M%S)"
FILE="${BACKUP_DIR}/${MYSQL_DATABASE}-${STAMP}.sql.gz"
mkdir -p "$BACKUP_DIR"
chmod 700 "$BACKUP_DIR"

cleanup() { rm -f "$FILE"; }
trap cleanup EXIT

# 비밀번호를 명령행 인자로 넘기지 않도록 MYSQL_PWD 환경변수로 전달한다.
docker exec -e MYSQL_PWD="$MYSQL_ROOT_PASSWORD" ss-mysql \
  mysqldump -uroot --single-transaction --routines --triggers --set-gtid-purged=OFF "$MYSQL_DATABASE" \
  | gzip > "$FILE"

aws s3 cp "$FILE" "s3://${BACKUP_S3_BUCKET}/mysql/$(basename "$FILE")" --only-show-errors
echo "[backup] 업로드 완료: s3://${BACKUP_S3_BUCKET}/mysql/$(basename "$FILE")"
