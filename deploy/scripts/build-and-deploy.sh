#!/usr/bin/env bash
# CI/레지스트리 없이 EC2 에서 소스를 직접 빌드해 배포한다.
# 서버에 clone 한 저장소 안에서 실행한다.
#   ./deploy/scripts/build-and-deploy.sh            # 현재 커밋을 빌드·배포
#   ./deploy/scripts/build-and-deploy.sh --pull     # git pull --ff-only 후 빌드·배포
#
# - Gradle 은 메모리 상한을 건 일회성 컨테이너에서 한 번만 실행해 JAR 3개를 만든다
#   (서비스가 떠 있는 4GB 서버에서 Gradle 이 운영 컨테이너 메모리를 빼앗지 않도록).
# - 이미지는 ${IMAGE_REGISTRY}/<서비스>:sha-xxxxxxx 로 태그되어 기존 compose 파일을 그대로 쓴다.
# - 테스트는 실행하지 않는다 (통합 테스트는 Testcontainers 가 필요). push 전에 로컬에서 돌린다.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_DIR="$(cd "$SCRIPT_DIR/../.." && pwd)"
APP_DIR="${APP_DIR:-/opt/stable-settlement}"
ENV_FILE="$APP_DIR/.env.prod"
GRADLE_CACHE="${GRADLE_CACHE:-$HOME/.cache/stable-settlement/gradle}"
GRADLE_MEMORY="${GRADLE_MEMORY:-1536m}"
KEEP_IMAGES="${KEEP_IMAGES:-3}"
JDK_IMAGE="eclipse-temurin:17-jdk-jammy"

# Gradle 모듈 → 이미지 이름 (compose 의 image 이름과 같아야 한다)
JVM_MODULES=(payment-service-java mockpg reconciliation-batch)
JVM_IMAGES=(payment-service mock-pg-server reconciliation-batch)
ALL_IMAGES=("${JVM_IMAGES[@]}" settlement-processor)

log() { echo "[build-and-deploy] $*"; }
die() { echo "[build-and-deploy] 오류: $*" >&2; exit 1; }

parse_args() {
  DO_PULL=false
  for arg in "$@"; do
    case "$arg" in
      --pull) DO_PULL=true ;;
      *) die "알 수 없는 인자: $arg (사용법: $0 [--pull])" ;;
    esac
  done
}

check_prerequisites() {
  [[ "$KEEP_IMAGES" =~ ^[1-9][0-9]*$ ]] || die "KEEP_IMAGES 는 1 이상의 정수여야 합니다."
  [[ -f "$ENV_FILE" ]] || die "$ENV_FILE 이 없습니다. deploy/README.md 3절을 먼저 진행하세요."
  docker info >/dev/null 2>&1 || die "docker 에 접근할 수 없습니다 (docker 그룹 반영을 위해 재접속했는지 확인)."
  IMAGE_REGISTRY="$(grep -E '^IMAGE_REGISTRY=' "$ENV_FILE" | cut -d= -f2-)"
  [[ -n "$IMAGE_REGISTRY" ]] || die ".env.prod 의 IMAGE_REGISTRY 가 비어 있습니다 (예: local/stable-settlement)."
}

resolve_version() {
  cd "$REPO_DIR"
  if [[ -n "$(git status --porcelain --untracked-files=normal)" ]]; then
    die "커밋되지 않은 변경이 있습니다. 서버의 저장소는 수정하지 말고 git pull 로만 갱신하세요."
  fi
  if [[ "$DO_PULL" == true ]]; then
    log "git pull --ff-only"
    git pull --ff-only
  fi
  # 커밋되지 않은 변경이 섞이면 sha 태그가 실제 내용과 달라져 롤백 기준이 깨진다.
  if [[ -n "$(git status --porcelain --untracked-files=normal)" ]]; then
    die "커밋되지 않은 변경이 있습니다. 서버의 저장소는 수정하지 말고 git pull 로만 갱신하세요."
  fi
  TAG="sha-$(git rev-parse HEAD | cut -c1-7)"
  log "버전: $TAG ($(git log -1 --format=%s))"
}

sync_deploy_files() {
  # compose/Caddyfile/스크립트 변경도 함께 반영한다. .env.prod 와 백업은 건드리지 않는다.
  log "배포 설정 동기화 → $APP_DIR"
  local item
  for item in docker-compose.prod.yml Caddyfile .env.prod.example README.md scripts sql docker iam systemd; do
    [[ -e "$REPO_DIR/deploy/$item" ]] && cp -r "$REPO_DIR/deploy/$item" "$APP_DIR/"
  done
  chmod +x "$APP_DIR"/scripts/*.sh
}

build_jars() {
  log "Gradle 빌드 (메모리 상한 $GRADLE_MEMORY, 테스트 제외)"
  mkdir -p "$GRADLE_CACHE"
  local tasks=()
  local module
  for module in "${JVM_MODULES[@]}"; do tasks+=(":$module:bootJar"); done

  docker run --rm \
    --memory "$GRADLE_MEMORY" \
    --user "$(id -u):$(id -g)" \
    -e HOME=/tmp \
    -e GRADLE_USER_HOME=/gradle-cache \
    -e GRADLE_OPTS="-Xmx768m" \
    -v "$GRADLE_CACHE":/gradle-cache \
    -v "$REPO_DIR":/workspace \
    -w /workspace \
    "$JDK_IMAGE" \
    ./gradlew --no-daemon --console=plain \
      -Dorg.gradle.jvmargs=-Xmx768m \
      -Dorg.gradle.workers.max=2 \
      -Dorg.gradle.parallel=false \
      "${tasks[@]}"
}

find_boot_jar() {
  local module="$1"
  local jars=()
  local jar
  while IFS= read -r jar; do jars+=("$jar"); done < <(
    find "$REPO_DIR/$module/build/libs" -maxdepth 1 -name '*.jar' ! -name '*-plain.jar'
  )
  [[ ${#jars[@]} -eq 1 ]] || die "$module 의 실행 JAR 를 하나로 특정할 수 없습니다: ${jars[*]:-없음}"
  echo "${jars[0]}"
}

build_images() {
  local stage="$REPO_DIR/build/deploy-dist"
  rm -rf "$stage"
  mkdir -p "$stage"

  local i jar
  for i in "${!JVM_MODULES[@]}"; do
    jar="$(find_boot_jar "${JVM_MODULES[$i]}")"
    cp "$jar" "$stage/${JVM_IMAGES[$i]}.jar"
    log "이미지 빌드: ${JVM_IMAGES[$i]}:$TAG"
    docker build --quiet \
      -f "$REPO_DIR/deploy/docker/jvm-runtime.Dockerfile" \
      --build-arg "JAR_FILE=${JVM_IMAGES[$i]}.jar" \
      -t "$IMAGE_REGISTRY/${JVM_IMAGES[$i]}:$TAG" \
      "$stage" >/dev/null
  done

  log "이미지 빌드: settlement-processor:$TAG"
  docker build --quiet \
    -t "$IMAGE_REGISTRY/settlement-processor:$TAG" \
    "$REPO_DIR/settlement-processor-python" >/dev/null
  rm -rf "$stage"
}

deploy() {
  log "배포: $TAG"
  "$APP_DIR/scripts/deploy.sh" "$TAG" --no-pull
}

prune_old_images() {
  # 캐시된 이미지는 여러 SHA 태그가 같은 생성 시각을 갖는다. 성공한 배포 순서를 사용한다.
  local history="$APP_DIR/.local-image-releases"
  local next tags image old
  next="$(mktemp "$APP_DIR/.local-image-releases.XXXXXX")"
  # 재배포한 태그를 최신 위치로 옮긴다.
  { if [[ -f "$history" ]]; then cat "$history"; fi; echo "$TAG"; } \
    | awk -v current="$TAG" '$0 != current { print } END { print current }' \
    | tail -n "$KEEP_IMAGES" > "$next"
  mv "$next" "$history"

  for image in "${ALL_IMAGES[@]}"; do
    tags="$(docker image ls "$IMAGE_REGISTRY/$image" --format '{{.Tag}}')"
    while IFS= read -r old; do
      [[ "$old" =~ ^sha-[0-9a-f]{7}$ ]] || continue
      if ! grep -Fxq "$old" "$history"; then
        docker image rm "$IMAGE_REGISTRY/$image:$old" >/dev/null || true
      fi
    done <<< "$tags"
  done
  docker builder prune -f --filter until=168h >/dev/null || true
}

main() {
  parse_args "$@"
  check_prerequisites
  resolve_version
  sync_deploy_files
  build_jars
  build_images
  deploy
  prune_old_images
  log "완료: $TAG"
}

main "$@"
