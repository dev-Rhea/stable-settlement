#!/usr/bin/env bash
# EC2(Ubuntu 24.04, arm64/amd64) 최초 1회 설정 스크립트.
#   sudo bash scripts/ec2-bootstrap.sh
# - Docker Engine + Compose 플러그인 (Docker 공식 apt 저장소)
# - 2GB swap (4GB 인스턴스에서 일시적 메모리 피크로 OOM-kill 되는 것을 방지)
# - Docker 로그 로테이션 (디스크 가득 참 방지)
# - 대사 배치 / MySQL 백업 systemd 타이머 등록
# 재부팅 후 컨테이너 기동은 Docker 의 restart: unless-stopped 정책이 담당한다.
set -euo pipefail

APP_DIR="${APP_DIR:-/opt/stable-settlement}"
APP_USER="${APP_USER:-ubuntu}"
SWAP_SIZE="${SWAP_SIZE:-2G}"

if [[ $EUID -ne 0 ]]; then
  echo "root 권한으로 실행하세요: sudo bash $0" >&2
  exit 1
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEPLOY_SRC="$(dirname "$SCRIPT_DIR")"

install_docker() {
  if command -v docker >/dev/null 2>&1; then
    echo "[docker] 이미 설치됨: $(docker --version)"
    usermod -aG docker "$APP_USER"
    return
  fi
  echo "[docker] 설치 중..."
  apt-get update -y
  apt-get install -y ca-certificates curl gnupg
  install -m 0755 -d /etc/apt/keyrings
  curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
  chmod a+r /etc/apt/keyrings/docker.asc
  # shellcheck disable=SC1091
  . /etc/os-release
  echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/ubuntu ${VERSION_CODENAME} stable" \
    > /etc/apt/sources.list.d/docker.list
  apt-get update -y
  apt-get install -y docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin
  usermod -aG docker "$APP_USER"
}

configure_docker_daemon() {
  if [[ -f /etc/docker/daemon.json ]]; then
    echo "[docker] daemon.json 이 이미 있어 건너뜀"
    return
  fi
  cat > /etc/docker/daemon.json <<'JSON'
{
  "log-driver": "json-file",
  "log-opts": { "max-size": "20m", "max-file": "5" },
  "live-restore": true
}
JSON
  systemctl restart docker
  systemctl enable docker
}

configure_swap() {
  if swapon --show | grep -q /swapfile; then
    echo "[swap] 이미 활성화됨"
    return
  fi
  echo "[swap] ${SWAP_SIZE} 생성"
  fallocate -l "$SWAP_SIZE" /swapfile
  chmod 600 /swapfile
  mkswap /swapfile
  swapon /swapfile
  grep -q '^/swapfile' /etc/fstab || echo '/swapfile none swap sw 0 0' >> /etc/fstab
  # 평상시에는 RAM 을 쓰고 피크에서만 swap 을 쓰도록 한다.
  echo 'vm.swappiness=10' > /etc/sysctl.d/99-stable-settlement.conf
  sysctl --system >/dev/null
}

install_tools() {
  # 서버에서 소스를 받아 빌드하는 경우를 위한 git
  if ! command -v git >/dev/null 2>&1; then
    apt-get update -y
    apt-get install -y git
  fi
  # 백업 업로드용 AWS CLI
  if ! command -v aws >/dev/null 2>&1; then
    snap install aws-cli --classic
  fi
}

install_app_files() {
  mkdir -p "$APP_DIR"
  cp -r "$DEPLOY_SRC"/. "$APP_DIR"/
  chown -R "$APP_USER":"$APP_USER" "$APP_DIR"
  chmod +x "$APP_DIR"/scripts/*.sh
}

install_timers() {
  for unit in "$DEPLOY_SRC"/systemd/*; do
    sed -e "s#__APP_DIR__#${APP_DIR}#g" -e "s#__APP_USER__#${APP_USER}#g" "$unit" > "/etc/systemd/system/$(basename "$unit")"
  done
  systemctl daemon-reload
  systemctl enable --now reconciliation-batch.timer mysql-backup.timer
}

install_docker
configure_docker_daemon
configure_swap
install_tools
install_app_files
install_timers

echo
echo "완료. 다음 단계:"
echo "  1) ${APP_DIR}/.env.prod 작성 (.env.prod.example 참고)"
echo "  2) 서버에서 빌드해 배포: <저장소 경로>/deploy/scripts/build-and-deploy.sh"
echo "     (GHCR 이미지를 쓰는 경우: docker login ghcr.io 후 ${APP_DIR}/scripts/deploy.sh)"
