# AWS EC2 단일 인스턴스 배포 가이드

로컬 `docker-compose.yml` 구성을 EC2 한 대에 그대로 올리는 방식이다.
관리형 서비스(RDS·ElastiCache·MSK) 대비 비용이 1/5 이하이며, 다음 장치로 안정성을 확보한다.

| 위험 | 대응 |
|---|---|
| 인스턴스 하드웨어 장애 | EC2 자동 복구(CloudWatch 상태 검사 알람) + Elastic IP |
| 컨테이너 크래시 / 재부팅 | `restart: unless-stopped`, 헬스체크 기반 `depends_on` |
| 메모리 부족(OOM) | 컨테이너별 메모리 한도, JVM 힙 55% + 비힙 영역 상한, Redis `maxmemory`, swap 2GB |
| 디스크 가득 참 | Docker 로그 로테이션, Kafka 보존 기간 7일 / 1GB |
| 데이터 유실 | 매일 `mysqldump` → S3, EBS 일일 스냅샷(DLM) |
| 잘못된 배포 | 커밋 SHA 태그로 즉시 롤백 (`deploy.sh sha-xxxxxxx --no-pull`) |
| 외부 공격면 | 80/443 만 개방, `/internal/**`·actuator(health 제외) 차단, 토큰 발급 API Basic Auth, KMS 는 IAM Role 로 접근 |

## 아키텍처

```
Internet ──443──▶ Caddy (TLS 자동) ──▶ payment-service ──┬─ MySQL
                                                       ├─ Redis
                                                       ├─ Kafka ──▶ settlement-processor
                                                       └─ mock-pg-server
                          AWS KMS ◀── IAM Role (IMDSv2) ┘
systemd timer: 09:30 KST(00:30 UTC) 대사 배치(run --rm), 04:00 KST MySQL 백업 → S3
```

## 예상 비용 (서울 리전, 온디맨드 기준 대략치 — 결제 전 AWS 요금 계산기로 확인)

| 항목 | 사양 | 월 |
|---|---|---|
| EC2 | t4g.medium (2 vCPU / 4GB, ARM) | 약 $25 |
| EBS | gp3 30GB | 약 $3 |
| Elastic IP | 퍼블릭 IPv4 | 약 $3.6 |
| EBS 스냅샷 / S3 백업 | 7일 보관 | $1 미만 |
| KMS | 키 1개 + 요청 | 약 $1 |
| **합계** | | **약 $33** |

1년 이상 운영한다면 Savings Plan(1년, 선결제 없음)으로 EC2 비용을 약 30% 줄일 수 있다.
트래픽이 늘어 메모리가 부족해지면 t4g.large(8GB)로 인스턴스 타입만 바꾸면 된다.

---

## 1. AWS 리소스 준비 (최초 1회)

### 1-1. KMS 키
콘솔 → KMS → 고객 관리형 키 생성 (대칭, 암호화/복호화) → 별칭 `stable-settlement-key`.
키 ID 를 기록해 둔다.

### 1-2. 백업용 S3 버킷 (선택)
- 퍼블릭 액세스 차단 ON, 기본 암호화 ON
- Lifecycle 규칙: `mysql/` 접두사 객체 30일 후 삭제

서비스 실행에 S3 는 필요하지 않다. 외부 백업을 생략하는 데모 환경에서는 버킷을 만들지 않고,
bootstrap 실행 후 아래 명령으로 백업 타이머를 끈다. bootstrap 을 다시 실행하면 타이머가 켜지므로 다시 끈다.
이 경우 서버·디스크 유실 시 복구할 외부 백업은 없다.

```bash
sudo systemctl disable --now mysql-backup.timer
```

### 1-3. IAM Role (EC2 용)
`iam/ec2-instance-policy.json` 의 `<ACCOUNT_ID>`, `<KMS_KEY_ID>`, `<BACKUP_BUCKET>` 을 채워 정책을 만들고,
EC2 신뢰 관계를 가진 Role 에 연결한다. S3 백업을 생략하면 `MysqlBackupUpload` 문장을 제거해 KMS 키 1개의 권한만 부여한다.
실제 리전이 서울이 아니면 KMS ARN 의 리전도 맞춘다. SSM 접속을 쓰려면 `AmazonSSMManagedInstanceCore` 도 함께 붙인다.

> 액세스 키를 `.env.prod` 에 넣지 않는다. 컨테이너 안의 AWS SDK 가 인스턴스 Role 자격증명을 자동으로 사용한다.

### 1-4. EC2 인스턴스
- AMI: **Ubuntu Server 24.04 LTS (arm64)**
- 타입: **t4g.medium**
- 스토리지: gp3 30GB
- IAM 인스턴스 프로파일: 1-3 의 Role
- 보안 그룹 인바운드: 80, 443 (0.0.0.0/0), 22 (**내 IP 만**) — SSM 을 쓰면 22 도 닫는다
- CPU 크레딧은 비용 상한이 중요하면 `standard` 로 둔다. `unlimited` 는 크레딧이 부족할 때 추가 CPU 요금이 발생할 수 있다.
- 고급 세부 정보 → 메타데이터: **IMDSv2 필수, 홉 제한 2**
  - 홉 제한이 1(기본값)이면 Docker 컨테이너가 인스턴스 Role 자격증명을 받지 못해 KMS 호출이 실패한다.
  - 이미 만든 인스턴스는:
    ```bash
    aws ec2 modify-instance-metadata-options --instance-id <id> --http-tokens required --http-put-response-hop-limit 2
    ```

### 1-5. Elastic IP / 도메인
- Elastic IP 를 할당해 인스턴스에 연결한다.
- 도메인이 있으면 A 레코드를 EIP 로 지정한다. 없으면 `<EIP>.sslip.io` 를 그대로 도메인으로 쓸 수 있다.

### 1-6. 자동 복구 / 스냅샷
- CloudWatch 알람: 지표 `StatusCheckFailed_System` ≥ 1 (2회 연속) → 작업 "이 인스턴스 복구"
- EC2 → 수명 주기 관리자(DLM): 해당 볼륨 일일 스냅샷, 7개 보관

## 2. 서버 초기 설정

서버에서 저장소를 clone 하고 bootstrap 을 실행한다 (이미지를 서버에서 직접 빌드하므로 소스가 필요하다).

```bash
ssh ubuntu@<EIP>
sudo apt-get update && sudo apt-get install -y git
git clone https://github.com/dev-Rhea/stable-settlement.git ~/stable-settlement
sudo bash ~/stable-settlement/deploy/scripts/ec2-bootstrap.sh
exit   # docker 그룹 반영을 위해 재접속
```

`/opt/stable-settlement` 에 배포 설정이 설치되고 대사 배치·백업 타이머가 등록된다.
`~/stable-settlement` 는 빌드용 소스로만 쓰며, 서버에서 직접 수정하지 않는다 (`git pull` 로만 갱신).

## 3. 환경 변수 작성

```bash
cd /opt/stable-settlement
cp .env.prod.example .env.prod
chmod 600 .env.prod
vi .env.prod
```

- 비밀번호/시크릿: `openssl rand -base64 36 | tr -d '/+=' | cut -c1-40`
- Kafka 클러스터 ID: `docker run --rm apache/kafka:3.8.1 /opt/kafka/bin/kafka-storage.sh random-uuid`
- `SPRING_PROFILES_ACTIVE` 는 `.env.prod.example` 의 설명을 읽고 결정한다.
  - `dev` 는 시드 잔액 계정과 토큰 발급 API 가 켜진다. 토큰 API 는 Caddy Basic Auth(`DEMO_AUTH_*`)로 보호되지만,
    데모 계정 정보를 받은 사람은 누구나 임의 userId 로 결제할 수 있다는 점을 알고 공유한다.
- Basic Auth 해시: `docker run --rm caddy:2.8-alpine caddy hash-password --plaintext '<비밀번호>'` (작은따옴표로 감싸 저장)

## 4. 빌드 + 배포 (서버에서 직접 빌드, 기본 방식)

`.env.prod` 의 `IMAGE_REGISTRY=local/stable-settlement` 로 두고 실행한다.

```bash
cd ~/stable-settlement
./deploy/scripts/build-and-deploy.sh --pull   # 최신 커밋을 받아 빌드·배포
./deploy/scripts/build-and-deploy.sh          # 현재 커밋 그대로 빌드·배포
```

1. 커밋되지 않은 변경(새 소스 파일 포함)이 있으면 pull 전에 중단한다. `--pull` 이면 `git pull --ff-only` (태그가 내용과 어긋나지 않도록).
2. `deploy/` 의 compose·Caddyfile·스크립트를 `/opt/stable-settlement` 로 동기화 (`.env.prod` 는 유지).
   systemd 유닛이 바뀐 경우에만 bootstrap 을 다시 실행한다.
3. Gradle 을 **메모리 1.5GB 상한 컨테이너**에서 한 번 실행해 JAR 3개를 만든다.
   빌드가 쓰는 RAM 을 제한한다 (상한: `GRADLE_MEMORY`). 운영 서비스와 합산한 메모리가 부족하면 빌드가 실패할 수 있다.
   의존성은 `~/.cache/stable-settlement/gradle` 에 캐시되어 두 번째 빌드부터 빨라진다.
4. 이미지 4개를 `local/stable-settlement/<서비스>:sha-xxxxxxx` 로 빌드한다.
5. `scripts/deploy.sh sha-xxxxxxx --no-pull` 로 기동하고 헬스체크 통과까지 기다린다.
   앱 이미지 4개가 로컬에 있는지 먼저 확인하며, 앱의 registry pull 은 금지한다. MySQL 등 인프라 이미지는 없으면 받는다.
6. `/opt/stable-settlement/.local-image-releases` 에 성공한 배포 순서를 기록한다.
   롤백용으로 최근 3회 배포의 동일한 태그를 서비스 4개 모두에 남기고 이전 이미지를 지운다 (`KEEP_IMAGES`, 1 이상).

- **테스트는 서버에서 돌리지 않는다.** 통합 테스트는 Testcontainers 가 필요하고 서버 자원을 많이 쓴다.
  push 전에 로컬에서 `./gradlew build` 와 `pytest` 를 통과시킨다.
- 첫 빌드는 Gradle 배포판·의존성 다운로드 때문에 수 분 걸린다.

### 롤백

```bash
cd /opt/stable-settlement
docker image ls local/stable-settlement/payment-service   # 남아 있는 태그 확인
./scripts/deploy.sh sha-1a2b3c4 --no-pull
```

- 태그를 넘기면 기동 성공 후 `.env.prod` 의 `IMAGE_TAG` 가 갱신되어 대사 배치와 이후 재기동도 같은 버전을 쓴다.
- `--wait` 로 헬스체크 통과까지 기다리며, 실패하면 0 이 아닌 코드로 종료한다.
  일부 컨테이너가 새 버전으로 바뀐 채 남을 수 있으므로, 실패 시 이전 태그로 위 롤백 명령을 직접 실행한다.
- Caddy 의 프록시 헬스체크 주기는 30초라 재배포 직후 공개 URL 이 잠시 503 을 반환할 수 있다.
- 빌드·배포·롤백 명령은 동시에 실행하지 않는다 (설정·빌드 디렉터리·배포 이력을 공유한다).

### 스크립트 검증

Linux 에서 `python3 -m unittest discover -s deploy/tests -v` 로 배포 흐름의 회귀 테스트를 실행한다.
Docker 명령은 테스트 대역으로 바꾸므로 실제 이미지 빌드·AWS KMS·HTTPS 검증은 별도로 필요하다.
정적 검사는 `for script in deploy/scripts/*.sh; do bash -n "$script"; done` 와 `shellcheck deploy/scripts/{build-and-deploy,deploy,ec2-bootstrap}.sh` 로 실행한다.

### (대안) GitHub Actions + GHCR

`.github/workflows/build-images.yml` 은 `dev` push 시 테스트 후
`ghcr.io/<owner>/stable-settlement/{payment-service,mock-pg-server,reconciliation-batch,settlement-processor}`
이미지를 `sha-xxxxxxx` 태그로 올리고, 4개가 모두 성공했을 때만 `latest` 로 승격한다.
이 방식을 쓰려면 `IMAGE_REGISTRY=ghcr.io/<owner 소문자>/stable-settlement` 로 바꾸고, 패키지가 private 이면
`read:packages` 권한 PAT 로 `docker login ghcr.io` 한 뒤 `./scripts/deploy.sh sha-xxxxxxx` (pull 포함) 로 배포한다.

## 5. 공개 URL (포트폴리오 링크)

도메인이 없으면 `.env.prod` 에 `DOMAIN=<EIP>.sslip.io` (예: `3.35.10.20.sslip.io`) 로 두면
Caddy 가 Let's Encrypt 인증서를 자동 발급한다. 보안 그룹에서 80/443 이 열려 있어야 발급된다.

| 링크 | 내용 |
|---|---|
| `https://<DOMAIN>/demo.html` | 데모 페이지 (토큰 발급 시 Basic Auth `DEMO_AUTH_*` 입력) |
| `https://<DOMAIN>/swagger-ui.html` | API 문서 |
| `https://<DOMAIN>/actuator/health` | 헬스체크 (`{"status":"UP"}`) |
| `https://<DOMAIN>/api/v1/admin/reconciliation/<날짜>` | 대사 결과 요약 (운영자 계정 `ADMIN_*`) |
| `https://<DOMAIN>/api/v1/admin/reconciliation/<날짜>/analysis` | 대사 불일치 LLM 분석 결과 (운영자 계정 `ADMIN_*`) |

- 데모 페이지로 결제를 시연하려면 `SPRING_PROFILES_ACTIVE=dev` 여야 한다 (시드 잔액·토큰 발급 API).
- 운영 API(`/api/v1/admin/**`)는 결제 서비스가 운영자 계정(`ADMIN_USERNAME`/`ADMIN_PASSWORD_HASH`)으로 직접 인증한다.
  결제 참조번호·금액·예외 메시지가 보이므로 **데모 계정과 다른 계정**을 쓰고 공유하지 않는다 (비워 두면 닫힘).
  인증 전에 IP 별 분당 30회로 제한된다 (`ADMIN_RATE_LIMIT_PER_MINUTE`).
  LLM 분석 결과를 보려면 `.env.prod` 에 `RECONCILIATION_ANALYSIS_ENABLED=true` 와 `ANTHROPIC_API_KEY` 를 설정하고,
  불일치가 있는 대사가 한 번 돌아야 한다 (`./scripts/run-reconciliation.sh <날짜>` 로 즉시 실행 가능, 같은 날짜도 다시 실행된다).
- Basic Auth 계정을 포트폴리오에 함께 적으면 누구나 데모 결제를 할 수 있다. 실제 돈이 오가지 않는 데모용임을 전제로 공유한다.

## 5-1. 가맹점 수수료 정책 입력

정산은 가맹점(결제의 `receiverId`)별 수수료 정책이 있어야 동작한다. `dev` 프로파일은 데모 가맹점 1, 2 에
2.5% 정책을 자동으로 넣지만, `prod` 는 직접 입력해야 한다. `sql/seed-fee-policy.sql` 을 수정해 실행한다.

```bash
set -a; . ./.env.prod; set +a
docker exec -i -e MYSQL_PWD="$MYSQL_ROOT_PASSWORD" ss-mysql mysql -uroot "$MYSQL_DATABASE" < sql/seed-fee-policy.sql
```

- `PERCENTAGE` 의 `fee_value` 는 비율이다 (2.5% = `0.025`). 1 을 넘으면 DB CHECK 제약이 거부한다.
  - CHECK 제약은 테이블이 새로 만들어질 때만 붙는다. 이 변경 전에 만든 DB 는 `sql/seed-fee-policy.sql` 하단의 ALTER 문을 한 번 실행한다
    (적용하지 않아도 settlement-processor 가 정산 전에 정책을 검증해 거부한다).
- 수수료가 결제 금액보다 크면(고정 수수료, 최소 수수료 등) 결제 금액으로 제한되어 정산액은 0 이 된다.

## 5-2. 정산 실패 재처리

정책 누락·오입력으로 정산하지 못한 이벤트는 `settlement_failure` 테이블에 `PENDING` 으로 쌓인다.
정책을 고친 뒤 settlement-processor 이미지로 재처리한다.

```bash
C="docker compose -f docker-compose.prod.yml --env-file .env.prod"
$C run --rm --no-deps settlement-processor python -m src.replay_failures --list
$C run --rm --no-deps settlement-processor python -m src.replay_failures --dry-run
$C run --rm --no-deps settlement-processor python -m src.replay_failures
```

대기 건수 확인: `SELECT status, COUNT(*) FROM settlement_failure GROUP BY status;`

- 재처리 시 수수료 정책과 일별 집계 날짜는 **재처리하는 날(UTC)** 기준으로 적용된다. 결제일과 날짜가 바뀌었다면 해당 날짜의 정책이 유효한지 확인한다.
- 처리된(`RESOLVED`/`DISCARDED`) 행은 자동 삭제되지 않는다. 필요하면 주기적으로 정리한다.

## 6. 운영 명령

```bash
C="docker compose -f docker-compose.prod.yml --env-file .env.prod"
$C ps                                   # 상태
$C logs -f --tail=200 payment-service   # 로그
docker stats --no-stream                # 메모리 사용량
systemctl list-timers | grep -E 'reconciliation|mysql-backup'
sudo systemctl start reconciliation-batch.service   # 정기 대사 즉시 실행 (UTC 기준 어제, 실패 시 이어서 실행)
./scripts/run-reconciliation.sh 2026-12-01          # 특정 날짜 수동 대사 (매번 새로 실행)
./scripts/run-reconciliation.sh 2026-12-01 --resume # 실패한 정기 대사를 실패한 단계부터 이어서
sudo systemctl start mysql-backup.service           # 백업 수동 실행
```

- 정기 실행(`trigger=scheduled`)과 수동 실행(`trigger=manual-<시각>`)은 Spring Batch 파라미터가 달라 서로 막지 않는다.
  오늘 날짜를 미리 수동 대사해도 다음 날 00:30 UTC 정기 실행이 하루치 전체를 다시 대사한다.
- 수동 실행은 같은 날짜라도 매번 새로 대사한다. 대사 결과·운영 알림은 중복 저장되지 않고,
  불일치 이벤트가 다시 발행되어 LLM 분석이 새로 남는다.

### 백업 복구

인스턴스 Role 에는 업로드(`s3:PutObject`) 권한만 있다. 복구는 별도 관리자 자격증명으로 실행한다.

```bash
aws s3 cp s3://<BACKUP_BUCKET>/mysql/<file>.sql.gz - | gunzip \
  | docker exec -i -e MYSQL_PWD="<root-password>" ss-mysql mysql -uroot stable_settlement
```

## 알려진 한계

- 모든 컨테이너는 UTC 로 시각을 기록하고, 대사 배치도 UTC 하루(KST 09:00~익일 09:00) 단위로 동작한다.

- `settlement_failure` 에 `PENDING` 이 쌓여도 알림이 없다. 위 쿼리로 주기적으로 확인한다.
- 배치·백업 실패 시 알림이 없다. `journalctl -u reconciliation-batch -u mysql-backup` 로 확인하거나, 필요하면 systemd `OnFailure=` 에 알림 유닛을 연결한다.

## 다음 단계 (트래픽이 늘었을 때)

1. MySQL → RDS (Multi-AZ 는 비용 2배이므로 필요할 때만). `DB_URL` 을 `useSSL=true` 로 변경
2. 인스턴스를 2대 이상으로 늘릴 때 ALB + Auto Scaling 으로 이전
3. Kafka → MSK Serverless 또는 관리형 Kafka
