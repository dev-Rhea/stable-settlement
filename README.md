# Stable Settlement

## 빠른 실행

```bash
cp .env.example .env
docker compose up -d
# → http://localhost:8080/swagger-ui.html  (API 문서)
# → http://localhost:8080/demo.html        (데모 콘솔)
```

### 데모 시나리오

Mock PG는 90% 확률로 승인하므로 간헐적으로 `FAILED`가 나올 수 있습니다.

```bash
# 1. 토큰 발급 (dev 프로필에서만 활성화)
curl -X POST "http://localhost:8080/api/v1/auth/token?userId=1"
# → {"data":{"token":"eyJ..."}}

# 2. 결제 요청 (202 Accepted, PENDING)
curl -X POST http://localhost:8080/api/v1/payments \
  -H "Authorization: Bearer <TOKEN>" \
  -H "Content-Type: application/json" \
  -d '{"paymentReference":"PAY-001","senderId":1,"receiverId":2,"amount":"100.00","currency":"USDT"}'

# 3. 잔액 조회 → heldAmount: 100
curl http://localhost:8080/api/v1/balances/1 \
  -H "Authorization: Bearer <TOKEN>"

# 4. 몇 초 뒤 상태 조회 → COMPLETED 또는 FAILED
curl http://localhost:8080/api/v1/payments/PAY-001 \
  -H "Authorization: Bearer <TOKEN>"

# 5. 잔액 재조회 → 승인이면 balance 차감, 거절이면 heldAmount 해제
curl http://localhost:8080/api/v1/balances/1 \
  -H "Authorization: Bearer <TOKEN>"

# 6. 대사 배치 실행
docker compose --profile batch run --rm reconciliation-batch --reconciliationDate=$(date +%Y-%m-%d)
```

### LLM 대사 불일치 분석 (선택)

대사 배치 실행 후 불일치 건에 대해 Claude가 근본 원인·심각도·조치 방안을 자연어로 분석한다.

**활성화 방법**: `.env`에 아래 두 줄 추가 후 settlement-processor 재시작

```bash
ANTHROPIC_API_KEY=sk-ant-...
RECONCILIATION_ANALYSIS_ENABLED=true
```

```bash
docker compose up -d --build settlement-processor
```

**동작 방식**

```
대사 배치 → Kafka: reconciliation-events
  → ReconciliationEventConsumer (settlement-processor)
      동일 날짜 불일치를 30초 윈도우로 배치 수집
      → Claude Haiku API 호출
      → reconciliation_analysis 테이블에 저장 (실패하면 status=FAILED 와 오류)
      → 결제 서비스 운영 API 로 조회 (아래)
```

**결과 조회 (운영 API, Swagger 의 "운영: 대사 결과 조회")**

대사 배치와 분석은 API 로 실행하지 않는다(매일 00:30 UTC 자동 실행). 운영 API 는 그 결과를 읽기 전용으로 보여 주며,
일반 사용자 JWT 가 아닌 운영자 Basic Auth(`ADMIN_USERNAME` / `ADMIN_PASSWORD_HASH`, bcrypt)로만 열린다.
해시를 설정하지 않으면 운영 API 는 닫힌다.

| API | 내용 |
|---|---|
| `GET /api/v1/admin/reconciliation/{date}` | 분류별 건수 + MATCHED 가 아닌 불일치 목록 (최대 200건) |
| `GET /api/v1/admin/reconciliation/{date}/analysis` | LLM 분석 결과 (최신순 최대 10건, 실패 포함) |
| `GET /api/v1/admin/alerts?date=` | 운영 알림 (date 생략 시 최근 100건) |

```bash
# 해시 생성: docker run --rm httpd:2.4-alpine htpasswd -nbBC 10 '' '<비밀번호>' | tr -d ':\n'
curl -u admin:<비밀번호> http://localhost:8080/api/v1/admin/reconciliation/2026-12-04/analysis
```

**로그 출력 예시** (`docker compose logs -f settlement-processor`, 분석 결과는 로그에도 남는다)

```
=== Reconciliation Analysis [2026-12-04] ===
EXTERNAL_ONLY 3건은 PG 콜백 유실 가능성이 높습니다.
Severity: High
권장 조치: PgPendingReconciler 로그에서 해당 pgTransactionId 재조회 결과 확인 후
내부 원장 수동 보정 또는 환불 처리 검토
```

**환경변수**

| 변수 | 기본값 | 설명 |
|------|--------|------|
| `ANTHROPIC_API_KEY` | (없음) | Claude API 키. 없으면 분석 비활성화 |
| `RECONCILIATION_ANALYSIS_ENABLED` | `false` | `true`로 설정해야 활성화 |
| `RECONCILIATION_TOPIC` | `reconciliation-events` | 구독할 Kafka 토픽 |
| `ANALYSIS_BATCH_WINDOW_SECONDS` | `30` | 같은 날짜 메시지 수집 대기 시간(초) |

---

Stablecoin 기반 실시간 결제 및 정산 시스템. Spring Boot 결제 서비스가 외부 PG의 비동기 승인을 거쳐 트랜잭션을 처리하고, Kafka를 통해 Python 정산 프로세서로 이벤트를 전달하여 수수료 계산 및 DW 집계를 수행한다. 그리고 내부 원장과 PG 외부 원장의 불일치를 Spring Batch 대사(Reconciliation) 배치가 매일 검증한다.

## Architecture

```
                          ┌─────────────────┐
                          │     Client       │
                          └────────┬────────┘
                                   │ REST API (JWT)
                          ┌────────▼─────────┐   승인 요청/재조회   ┌──────────────┐
                          │  Payment Service  │ ─────────────────▶ │  Mock PG      │
                          │      :8080        │ ◀───────────────── │  Server :8081 │
                          └──┬────┬────┬─────┘   비동기 콜백        └───────┬──────┘
                             │    │    │                                   │ 일일 거래 CSV
                    ┌────────┘    │    └────────┐                          │
                    ▼             ▼             ▼                          │
              ┌──────────┐ ┌──────────┐  ┌───────────┐                     │
              │  MySQL   │ │  Redis   │  │   Kafka   │                     │
              │  :3306   │ │  :6379   │  │   :9092   │                     │
              └────┬─────┘ └──────────┘  └─────┬─────┘                     │
                   │                           │ payment-events            │
                   │                     ┌─────▼──────────┐                │
                   │                     │   Settlement    │ ← Python 3.11+ │
                   │                     │   Processor     │                │
                   │                     └──┬──────────┬──┘                │
                   │                        │          │                    │
                   │                   ┌────▼───┐ ┌───▼────────┐            │
                   │                   │ MySQL  │ │ LocalStack │            │
                   │                   │        │ │ KMS :4566  │            │
                   │                   └────────┘ └────────────┘            │
                   │                                                        │
            ┌──────▼───────────────┐                                        │
            │ Reconciliation Batch  │ ◀──────────────────────────────────────┘
            │ (Spring Batch, 일 1회) │ ──▶ Kafka: RECONCILIATION_MISMATCH_DETECTED
            └───────────────────────┘
```

## Tech Stack

| Component | Technology | Version |
|-----------|-----------|---------|
| Payment Service | Spring Boot | 3.5.10 |
| Mock PG Server | Spring Boot | 3.5.10 |
| Reconciliation Batch | Spring Boot + Spring Batch | 3.5.10 / 5.2.x |
| Language (Java) | Java | 17 |
| Settlement Processor | Python | 3.11+ |
| Database | MySQL | 8.0 |
| Cache / Lock | Redis + Redisson | 7.4 / 3.35.0 |
| Message Broker | Apache Kafka (KRaft) | 3.8.1 |
| KMS | AWS KMS (LocalStack) | - |
| Auth | JWT (jjwt) | 0.12.6 |
| Rate Limiting | Bucket4j + Redis | 8.10.1 |
| ORM (Python) | SQLAlchemy | 2.0+ |

## Module Structure

```
stable-settlement/
├── payment-service-java/          # Spring Boot 결제 서비스 (:8080)
│   └── src/main/java/.../
│       ├── domain/                # 엔티티, 레포지토리
│       │   ├── payment/           #   Payment, PaymentStatus (PENDING/COMPLETED/FAILED/TIMEOUT)
│       │   ├── hold/              #   BalanceHold, HoldStatus (가예약)
│       │   ├── user/              #   UserBalance (@Version 낙관적 락 + heldAmount)
│       │   ├── outbox/            #   OutboxEvent (Transactional Outbox)
│       │   └── signing/           #   SigningKey (KMS 암호화 서명키)
│       ├── application/           # 비즈니스 로직
│       │   ├── service/           #   PaymentService, PaymentHoldService,
│       │   │                      #   PgCallbackService, PaymentTimeoutService,
│       │   │                      #   PaymentOutboxRecorder, TransactionSigner
│       │   └── exception/         #   도메인 예외
│       ├── infrastructure/        # 외부 시스템 연동
│       │   ├── config/            #   Clock, Kafka, RateLimit, Redisson, PgClient
│       │   ├── kafka/             #   Outbox Relayer/Publisher/Cleaner
│       │   ├── kms/               #   KmsConfig, Envelope Encryptor, NoOp
│       │   ├── pg/                #   MockPgClient, PgPendingReconciler(타임아웃 재조회)
│       │   └── security/          #   JWT, SecurityConfig
│       └── interfaces/            # API 레이어
│           ├── controller/        #   REST 컨트롤러 (Payment, Balance, PgCallback)
│           └── dto/               #   Request/Response Records
│
├── mockpg/                        # Mock PG 서버 (:8081)
│   └── src/main/java/payment/mockpg/
│       ├── controller/            #   승인 요청, 상태 재조회, 일일 거래 CSV export
│       ├── service/               #   PgApprovalService, PgCallbackSender, PgSettlementExporter
│       ├── store/                 #   PgTransactionStore, JdbcPgTransactionStore(MySQL 원장)
│       └── domain/                #   PgTransaction, PgTransactionStatus
│
├── reconciliation-batch/          # Spring Batch 대사 배치
│   └── src/main/java/com/payment/reconciliation/
│       ├── domain/                #   LedgerEntry, ReconciliationResult, ReconciliationStatus
│       ├── engine/                #   ReconciliationMatcher (판정 로직)
│       ├── pg/                    #   PgLedgerSource, MockPgLedgerSource, CSV 파서
│       └── job/                   #   Job/Step 구성, 파티셔너, 불일치 알림
│
├── settlement-processor-python/   # Python 정산 프로세서
│   ├── config/                    # Settings (frozen dataclass)
│   ├── src/
│   │   ├── consumer.py            # Kafka 컨슈머 (at-least-once)
│   │   ├── settlement_engine.py   # 수수료 계산 엔진
│   │   ├── data_cleanser.py       # DW 집계 (SELECT FOR UPDATE)
│   │   ├── kms_encryptor.py       # AES-256-GCM 봉투 암호화
│   │   ├── merchant_data_service.py # 가맹점 민감정보 암호화
│   │   └── models.py              # SQLAlchemy 모델
│   └── tests/
│
├── scripts/
│   └── init-kms.sh                # LocalStack KMS 초기화
└── docker-compose.yml             # MySQL, Redis, Kafka, LocalStack, 서비스들
```

## Getting Started

### Prerequisites

- Java 17+
- Python 3.11+
- Docker & Docker Compose

### 1. Infrastructure

```bash
cp .env.example .env   # 최초 1회
docker compose up -d
```

MySQL, Redis, Kafka, LocalStack(KMS), Payment Service, Mock PG Server, Settlement Processor가 기동된다.
대사 배치는 상시 서비스가 아니므로 `batch` 프로필로 분리되어 있다.

> Docker로 실행했다면 아래 2~5번은 로컬에서 직접 실행할 때만 필요합니다.

### 2. Payment Service (Java)

```bash
# 빌드 및 테스트
./gradlew :payment-service-java:build

# 실행 (dev 프로필 - 토큰 발급 엔드포인트 활성화)
DB_URL=jdbc:mysql://localhost:3306/stable_settlement?useSSL=false&allowPublicKeyRetrieval=true \
DB_USERNAME=payment \
DB_PASSWORD=payment \
JWT_SECRET=your-256-bit-secret-key-here-must-be-long-enough \
./gradlew :payment-service-java:bootRun --args='--spring.profiles.active=dev'
```

### 3. Mock PG Server (Java)

```bash
DB_URL="jdbc:mysql://localhost:3306/stable_settlement" DB_USERNAME=... DB_PASSWORD=... \
  ./gradlew :mockpg:bootRun
```

거래 원장은 MySQL `mock_pg_transaction` 테이블에 둔다(기동 시 `schema-mockpg.sql` 로 생성).
메모리에 두면 재시작·배포마다 원장이 사라져, 대사 배치가 그 이전 결제를 모두
`INTERNAL_ONLY`(PG 에 기록 없음)로 잘못 판정하기 때문이다. 결정(승인/거절)은 콜백을 보내기 전에 기록한다.
재시작 시점에 결정 대기 중이던 거래는 `RECEIVED` 로 남고, 결제 서비스의 PENDING 재조회가 타임아웃으로 정리한다.

`:8081`에서 기동한다. 승인 요청을 받으면 0.5~5초 랜덤 지연 후 90% 확률로 승인하고,
결제 서비스의 `/internal/pg-callback`으로 비동기 콜백을 보낸다.

실제 PG의 이상 상황도 재현한다. 결정 후 5% 확률로 콜백을 보내지 않고(유실 — 결제 서비스가 상태 재조회로
결과를 가져가야 함), 10% 확률로 같은 콜백을 1초 뒤 한 번 더 보낸다(중복). 확률은
`MOCK_PG_CALLBACK_DROP_PROBABILITY`, `MOCK_PG_CALLBACK_DUPLICATE_PROBABILITY`로 바꾸며 0이면 끈다.

### 4. Settlement Processor (Python)

Docker Compose로 자동 실행되지만, 로컬에서 직접 실행하려면:

```bash
cd settlement-processor-python
python3 -m venv .venv && source .venv/bin/activate
pip install -e ".[dev]"

DB_URL=mysql+pymysql://payment:payment@localhost:3306/stable_settlement \
KAFKA_BOOTSTRAP_SERVERS=localhost:9092 \
python -m src.main
```

#### 정산 실패 이벤트 재처리

수수료 정책이 없거나 잘못된 이벤트, 파싱할 수 없는 메시지는 버리지 않고 `settlement_failure` 테이블에
`PENDING` 으로 남긴 뒤 오프셋을 커밋한다 (보관에 실패하면 커밋하지 않아 재전달된다).
정책을 바로잡은 뒤 재처리한다.

```bash
python -m src.replay_failures --list        # 대기 목록
python -m src.replay_failures --dry-run     # 재처리 대상 확인
python -m src.replay_failures               # 재처리 (기본 100건, --limit 으로 조정)
python -m src.replay_failures --id 12       # 한 건만
python -m src.replay_failures --discard 12  # 재처리하지 않을 건 폐기
```

- 이미 정산된 건은 중복 정산 없이 `RESOLVED` 로 처리된다.
- 여전히 실패하면 `retry_count` 가 늘고 `PENDING` 으로 남는다. 파싱 오류는 재처리 대상이 아니므로 확인 후 폐기한다.
- 종료 코드: 0 모두 처리, 1 아직 실패하는 건 있음, 2 일시적 오류(DB 등) 또는 잘못된 인자
- 재처리 시 수수료 정책과 일별 집계 날짜는 **재처리하는 날(UTC)** 기준으로 적용된다. 결제일과 날짜가 바뀌었다면 해당 날짜의 정책이 유효한지 확인한다.
- 처리된(`RESOLVED`/`DISCARDED`) 행은 자동 삭제되지 않는다. 필요하면 주기적으로 정리한다.

### 5. Reconciliation Batch (Java)

대사 대상 날짜를 Job 파라미터로 넘겨 실행한다.

```bash
DB_URL=jdbc:mysql://localhost:3306/stable_settlement?useSSL=false&allowPublicKeyRetrieval=true \
DB_USERNAME=payment \
DB_PASSWORD=payment \
./gradlew :reconciliation-batch:bootRun \
  --args='--spring.batch.job.name=dailyReconciliationJob --reconciliationDate=2025-01-15'
```

대용량 구간을 병렬 처리하려면 `--spring.batch.job.name=partitionedReconciliationJob`을 쓴다.
Docker Compose로 돌릴 때는 다음과 같다.

```bash
docker compose --profile batch run --rm reconciliation-batch --reconciliationDate=2025-01-15
```

## API Reference

### Authentication

> `POST /api/v1/auth/token` 은 dev/test 프로필에서만 활성화된다.

```bash
# JWT 토큰 발급
curl -X POST "http://localhost:8080/api/v1/auth/token?userId=1"
```

### Payment

결제는 PG 승인을 기다려야 하므로 **즉시 확정되지 않는다**. 요청은 `202 Accepted`와 `PENDING`으로 응답하고,
최종 결과는 조회 API로 폴링한다.

```bash
# 결제 요청
curl -X POST http://localhost:8080/api/v1/payments \
  -H "Authorization: Bearer <JWT_TOKEN>" \
  -H "Content-Type: application/json" \
  -d '{
    "paymentReference": "PAY-001",
    "senderId": 1,
    "receiverId": 2,
    "amount": "100.00",
    "currency": "USDT"
  }'
```

**Response** `202 Accepted`

```json
{
  "success": true,
  "data": {
    "id": 1,
    "paymentReference": "PAY-001",
    "senderId": 1,
    "receiverId": 2,
    "amount": 100.00,
    "currency": "USDT",
    "status": "PENDING",
    "signed": false,
    "pgTransactionId": "PGTX-3f0c...",
    "createdAt": "2025-01-15T10:00:00"
  }
}
```

```bash
# 결제 상태 폴링 (PG 콜백 도착 후 COMPLETED / FAILED / TIMEOUT)
curl http://localhost:8080/api/v1/payments/PAY-001 \
  -H "Authorization: Bearer <JWT_TOKEN>"
```

### Balance

```bash
# 잔액 조회 (balance, heldAmount, availableBalance)
curl http://localhost:8080/api/v1/balances/1 \
  -H "Authorization: Bearer <JWT_TOKEN>"
```

### PG Callback (internal)

Mock PG가 호출하는 내부 엔드포인트다.

```bash
curl -X POST http://localhost:8080/internal/pg-callback \
  -H "Content-Type: application/json" \
  -d '{"pgTransactionId": "PGTX-3f0c...", "result": "APPROVED"}'
```

### Mock PG Server

| Method | Path | Description |
|--------|------|-------------|
| POST | `/pg/approve` | 승인 요청 (202, `pgTransactionId` 반환) |
| GET | `/pg/transactions/{pgTransactionId}` | 승인 결과 재조회 (콜백 유실 복구용) |
| GET | `/pg/settlements/{date}` | 일일 거래 내역 CSV (대사 배치의 외부 원장) |

### Health Check

```bash
curl http://localhost:8080/actuator/health
```

### Error Responses

| Status | Code | Description |
|--------|------|-------------|
| 400 | CURRENCY_MISMATCH | 통화 불일치 |
| 400 | INSUFFICIENT_BALANCE | 가용 잔액 부족 |
| 400 | SELF_PAYMENT | 자기 자신에게 송금 |
| 403 | - | 타인의 결제/잔액 접근 |
| 404 | SENDER_NOT_FOUND | 송신자 미존재 |
| 404 | RECEIVER_NOT_FOUND | 수신자 미존재 |
| 409 | DUPLICATE_PAYMENT | 중복 결제 / 낙관적 락 충돌 |
| 429 | - | Rate limit 초과 (10 req/min) |
| 500 | PG_REQUEST_FAILED | Mock PG 승인 요청 실패 (가예약 자동 해제) |
| 500 | SIGNING_FAILED | 트랜잭션 서명 실패 |

## Key Design Decisions

### 가예약(Hold) → 확정(Capture) 2단계 잔액 모델

결제 요청 시점에는 잔액을 차감하지 않고 `heldAmount`로 가예약만 한다. PG 승인 콜백이 도착하면
확정 차감(`captureHold`)하고, 거절이면 가예약만 해제(`releaseHold`)한다. 가용 잔액은
`balance - heldAmount`로 계산되므로, 승인 대기 중에도 후속 결제가 가예약분을 정확히 반영해 차단된다.

### 콜백 유실 대비 재조회 + 타임아웃

콜백은 유실될 수 있다. `PgPendingReconciler`가 주기적으로 PENDING 상태가 오래된 결제를 찾아
Mock PG에 재조회한다. 결과가 나와 있으면 콜백과 **같은 경로**(`PgCallbackService`)로 확정해
락과 멱등 처리를 그대로 재사용하고, 끝내 응답이 없으면 `TIMEOUT`으로 확정하며 가예약을 해제한다.

### Transactional Outbox Pattern

결제 상태 변경과 OutboxEvent 저장이 동일 트랜잭션에서 수행된다. 스케줄러가 미발행 이벤트를
Kafka로 릴레이하여 DB-Kafka 간 데이터 일관성을 보장한다. 이벤트는 `PAYMENT_PENDING` /
`PAYMENT_COMPLETED` / `PAYMENT_FAILED` / `PAYMENT_TIMEOUT`으로 세분화되고, Kafka 레코드의
`event-type` 헤더에도 실려 구독자가 페이로드를 파싱하지 않고 분기할 수 있다.

### Double Locking

- **Redisson 분산 락**: 동일 사용자의 동시 결제 요청 직렬화. 결제 요청과 PG 콜백이 같은
  락 키(`payment:lock:{senderId}`)를 쓰기 때문에 콜백 처리도 함께 직렬화된다.
- **JPA @Version 낙관적 락**: DB 레벨 동시성 제어

### 콜백 멱등성

동일 `pgTransactionId`로 콜백이 중복 도착해도, 결제가 이미 종단 상태면 아무것도 바꾸지 않고
`duplicate` 메트릭만 올린 뒤 반환한다.

### Kafka At-Least-Once Delivery

Python 컨슈머는 수동 커밋을 사용한다:
- `ValueError` (비재시도 가능) → 커밋 후 스킵
- 기타 `Exception` (재시도 가능) → 커밋하지 않아 재전달

### 일일 대사(Reconciliation) 배치

실시간 동시성 제어만으로는 외부 PG와의 경계에서 생기는 불일치를 발견할 수 없다.
Spring Batch Job이 매일 내부 원장(`payment`)과 외부 원장(Mock PG 일일 CSV)을
`payment_reference` 기준으로 전수 대조한다.

```
loadExternalLedger → buildWorkItems → reconcile → notifyMismatch
```

| 판정 | 의미 |
|------|------|
| `MATCHED` | 양쪽 존재, 금액 일치 |
| `INTERNAL_ONLY` | 내부에만 존재 — PG 응답 유실 가능성 |
| `EXTERNAL_ONLY` | 외부에만 존재 — 실제로 돈이 오갔는데 내부 기록 없음 (가장 심각) |
| `AMOUNT_MISMATCH` | 양쪽 존재, 금액 불일치 |

- **재실행 멱등성**: 앞 두 Step이 해당 날짜의 산출물을 먼저 지우므로 같은 날짜로 몇 번 돌려도 결과가 중복되지 않는다.
- **재시작 의미론**: 동일 `JobParameters`로 재실행하면 완료된 Step은 건너뛰고 실패한 Step부터 재개된다.
- **파티셔닝**: `partitionedReconciliationJob`은 대사 Step을 작업 항목 ID 구간으로 쪼개 워커 스레드로 병렬 처리한다. 단일 스레드 Job과 나란히 두어 처리 시간을 비교할 수 있다.
- **알림**: `MATCHED`가 아닌 모든 결과를 `RECONCILIATION_MISMATCH_DETECTED` 이벤트로 Kafka에 발행한다.

### KMS Envelope Encryption

AWS KMS에서 데이터 암호화 키(DEK)를 생성하고, DEK로 AES-256-GCM 암호화를 수행한다. DEK 자체는 KMS 마스터 키로 암호화하여 저장한다. 평문 DEK는 사용 후 `Arrays.fill((byte) 0)` (Java) / `bytearray` zeroing (Python)으로 메모리에서 소거한다.

### ECDSA Transaction Signing

결제 완료 시 `SHA256withECDSA`로 정규화된 데이터(`ref|sender|receiver|amount|currency`)를 서명하여 트랜잭션 무결성을 보장한다. 서명키는 KMS 봉투 암호화로 보호된다.

## Database Schema

| Table | Owner | Purpose |
|-------|-------|---------|
| `payment` | Java | 결제 트랜잭션 (PG 거래 ID, 요청 시각 포함) |
| `user_balance` | Java | 사용자 잔액 (낙관적 락, `held_amount`) |
| `balance_hold` | Java | 가예약 원장 (HELD / CAPTURED / RELEASED) |
| `outbox_event` | Java | Transactional Outbox |
| `signing_key` | Java | KMS 암호화 서명키 |
| `merchant_fee_policy` | Python | 가맹점 수수료 정책 |
| `settlement_detail` | Python | 정산 상세 |
| `dw_settlement_summary` | Python | DW 일별 집계 |
| `merchant_sensitive_data` | Python | 가맹점 민감정보 (암호화) |
| `settlement_failure` | Python | 정산하지 못한 이벤트 보관함 (재처리 대기) |
| `external_ledger_entry` | Batch | PG 일일 거래 내역 적재본 (외부 원장) |
| `reconciliation_work_item` | Batch | 내부/외부 원장을 합친 대사 작업 항목 |
| `reconciliation_result` | Batch | 대사 판정 결과 |

## Configuration

### Payment Service (application.yml)

| Property | Env Var | Default | Description |
|----------|---------|---------|-------------|
| `spring.datasource.url` | `DB_URL` | localhost:3306 | MySQL 접속 URL |
| `spring.datasource.username` | `DB_USERNAME` | payment | DB 사용자 |
| `spring.datasource.password` | `DB_PASSWORD` | payment | DB 비밀번호 |
| `jwt.secret` | `JWT_SECRET` | (required) | JWT 서명 시크릿 |
| `kms.enabled` | `KMS_ENABLED` | false | KMS 활성화 여부 |
| `kms.region` | `AWS_REGION` | ap-northeast-2 | AWS 리전 |
| `kms.key-id` | `AWS_KMS_KEY_ID` | alias/stable-settlement-key | KMS 키 ID |
| `kms.endpoint-override` | `AWS_KMS_ENDPOINT` | (empty) | LocalStack 엔드포인트 |
| `mock-pg.base-url` | `MOCK_PG_BASE_URL` | http://localhost:8081 | Mock PG 주소 |
| `pg.reconcile.fixed-delay-ms` | - | 10000 | 재조회 스케줄러 주기 |
| `pg.reconcile.inquiry-after-seconds` | - | 30 | 이 시간 이상 PENDING이면 재조회 |
| `pg.reconcile.give-up-after-seconds` | - | 300 | 이 시간 이상 무응답이면 TIMEOUT |

### Mock PG Server (application.yml)

| Property | Env Var | Default | Description |
|----------|---------|---------|-------------|
| `mock-pg.approval-delay.min-ms` | - | 500 | 최소 승인 지연 |
| `mock-pg.approval-delay.max-ms` | - | 5000 | 최대 승인 지연 |
| `mock-pg.approval-probability` | - | 0.9 | 승인 확률 |
| `payment-service.callback-url` | `PAYMENT_SERVICE_CALLBACK_URL` | http://localhost:8080/internal/pg-callback | 콜백 대상 |
| `spring.datasource.url` | `DB_URL` | (필수) | 거래 원장 DB |
| `spring.datasource.username` / `password` | `DB_USERNAME` / `DB_PASSWORD` | (필수) | 거래 원장 DB 계정 |

### Reconciliation Batch (application.yml)

| Property | Env Var | Default | Description |
|----------|---------|---------|-------------|
| `spring.batch.job.name` | `BATCH_JOB_NAME` | dailyReconciliationJob | 실행할 Job |
| `mock-pg.base-url` | `MOCK_PG_BASE_URL` | http://localhost:8081 | 외부 원장 소스 |
| `reconciliation.notify.kafka-enabled` | `RECONCILIATION_KAFKA_ENABLED` | true | 불일치 알림 발행 여부 |
| `reconciliation.notify.topic` | `RECONCILIATION_TOPIC` | reconciliation-events | 알림 토픽 |

Job 파라미터로 `--reconciliationDate=YYYY-MM-DD` 가 필요하다.

### Python (config/settings.py)

| Env Var | Default | Description |
|---------|---------|-------------|
| `DB_URL` | (required) | SQLAlchemy DB URL |
| `KAFKA_BOOTSTRAP_SERVERS` | kafka:29092 | Kafka 브로커 |
| `KAFKA_GROUP_ID` | settlement-processor-group | 컨슈머 그룹 |
| `KAFKA_TOPIC` | payment-events | 토픽 이름 |
| `KMS_ENABLED` | false | KMS 활성화 |
| `AWS_REGION` | ap-northeast-2 | AWS 리전 |
| `AWS_KMS_KEY_ID` | alias/stable-settlement-key | KMS 키 ID |
| `AWS_ENDPOINT_URL` | (empty) | LocalStack URL |

## Testing

### Java Tests (138 tests, Docker 필요)

```bash
./gradlew test
```

| 모듈 | 테스트 | 내용 |
|---|---|---|
| payment-service-java | 102 | 단위 + Testcontainers(MySQL, Redis, Kafka) 통합. PG는 스텁 빈으로 대체하고 콜백 엔드포인트를 직접 호출해 승인/거절/중복 콜백을 재현 |
| mockpg | 17 | 거래 상태, 정산 CSV, 콜백 유실·중복 시뮬레이션, Testcontainers(MySQL)로 기동·원장 영속성·UTC/KST 날짜 경계·결정 1회 기록 검증 |
| reconciliation-batch | 26 | H2로 Job을 끝까지 실행해 4가지 판정, 재실행 멱등성, 실패 Step부터의 재시작, 파티셔닝 결과 무결성 검증 |

대사 Job 처리 시간 실측은 일반 테스트에서 빠져 있고 따로 실행한다(MySQL 컨테이너, 약 12분).

```bash
./gradlew :reconciliation-batch:benchmark
```

### Python Tests (105 tests, 88% coverage)

```bash
cd settlement-processor-python
source .venv/bin/activate
pytest tests/ -v --cov=src --cov=config --cov-report=term-missing
```

| Test File | Tests | Coverage Target |
|-----------|-------|-----------------|
| test_settlement_engine.py | 24 | 수수료 계산 (PERCENTAGE, FIXED, min/max), 정책 검증, 수수료 상한 |
| test_consumer.py | 16 | Kafka 메시지 처리, 커밋 정책, 실패 보관 |
| test_replay_failures.py | 15 | 정산 실패 재처리 CLI (재처리, dry-run, 폐기, 종료 코드) |
| test_data_cleanser.py | 11 | DW 집계 (생성, 누적, FOR UPDATE) |
| test_failure_store.py | 10 | 실패 보관함 (멱등 기록, 상태 전이) |
| test_reconciliation_analyzer.py | 10 | 대사 불일치 LLM 분석 |
| test_reconciliation_consumer.py | 10 | 대사 이벤트 컨슈머 |
| test_kms_encryptor.py | 5 | AES-256-GCM 암호화/복호화 |
| test_merchant_data_service.py | 4 | 가맹점 데이터 암호화 저장/조회 |

## 검증·실측 결과 (2026-11-23, 로컬 Docker)

### 동시 결제 — 잔액 경합 (`PaymentConcurrencyIntegrationTest`)

잔액 1,000 USDT인 사용자가 100 USDT 결제 50건을 한꺼번에 요청했다(MySQL, Redis, Kafka 컨테이너).

| 항목 | 결과 |
|---|---|
| 접수(202) / 잔액 부족(400) / 락 대기 실패(503) | 10 / 40 / 0 |
| 가예약 합계 | 1,000.00 — 잔액을 넘지 않음, 가용 잔액 0 |
| 접수 5건 승인 + 5건 거절, 콜백 20건(전 건 2회씩 중복) 동시 전송 | 20건 모두 200 |
| 최종 잔액 | 보낸 사람 500.00 / 받는 사람 5,500.00, 두 계정 합계 6,000.00 보존, 남은 가예약 0 |

### 대사 Job — 단일 스레드 vs 파티셔닝 (`ReconciliationJobBenchmarkTest`)

MySQL 8 컨테이너, 10만 건(일치 90,000 / 금액 불일치 2,000 / 내부만 4,000 / 외부만 4,000).
두 Job을 번갈아 5회씩 실행하고 첫 회는 워밍업으로 뺐다. 매 실행 결과(분류별 건수, 알림 건수)가 같은지도 확인했다.

| | 단일 스레드 | 파티셔닝(grid 4) |
|---|---|---|
| 대사 Step 평균 (최소~최대) | 26.7초 (26.0~27.7) | 9.6초 (9.4~10.0) — **2.78배** |
| Job 전체 평균 | 63.4초 | 45.2초 |

Job 전체에서 줄어든 폭이 작은 것은 나머지 시간 대부분이 외부 원장 적재 Step이기 때문이다
(9.6만 건 INSERT). JDBC URL에 `rewriteBatchedStatements=true`를 주지 않아 배치 INSERT가
건별로 전송된다. 측정은 현재 설정 그대로 했다.

### 이벤트 구독 (`EventConsumerIntegrationTest`)

- `payment-events` → 사용자 알림(`payment_notification`): 완료는 양쪽, 접수·실패·타임아웃은 보낸 사람에게. 같은 이벤트 재전달 시 1건만 남음. `GET /api/v1/notifications`로 본인 알림 조회.
- `reconciliation-events` → 운영 알림(`operational_alert`) + `reconciliation.mismatch.alerts` 카운터. 같은 불일치 재전달 시 1건만 남음.
- 해석할 수 없는 메시지는 재시도 없이 건너뛰고 뒤 메시지를 처리.

## Docker Services

```bash
docker compose up -d          # 상시 서비스 기동
docker compose logs -f kafka  # Kafka 로그 확인
docker compose down -v        # 전체 종료 + 볼륨 삭제

# 대사 배치 1회 실행
docker compose --profile batch run --rm reconciliation-batch --reconciliationDate=2025-01-15
```

| Service | Image | Port | Purpose |
|---------|-------|------|---------|
| mysql | mysql:8.0 | 3306 | Primary database |
| redis | redis:7.4-alpine | 6379 | Distributed lock, Rate limiting |
| kafka | apache/kafka:3.8.1 | 9092 | Message broker (KRaft) |
| localstack | localstack:3.6 | 4566 | AWS KMS emulation |
| payment-service | (custom build) | 8080 | 결제 서비스 |
| mock-pg-server | (custom build) | 8081 | Mock PG 서버 |
| settlement-processor | (custom build) | - | Python 정산 프로세서 |
| reconciliation-batch | (custom build) | - | 대사 배치 (`batch` 프로필, 1회성) |

## 알려진 한계

- **TIMEOUT 이후 도착한 승인 콜백**: TIMEOUT으로 확정된 뒤 PG에서 승인 콜백이 도착하면 무시된다. 해당 건은 대사에서 `EXTERNAL_ONLY`로 탐지되어 운영 알림으로 남는다. 잔액 보정 및 재처리 로직은 구현 범위 밖이다.
- **외부 원장 적재 성능**: 대사 배치의 외부 원장 적재 Step이 건별 INSERT를 사용하므로(`rewriteBatchedStatements` 미적용) Job 전체 개선 폭이 제한된다.
- **실측 환경**: 모든 성능 수치는 로컬 Docker 기준이며 실제 PG 운영 실적이 아니다.
- **잔액 충전 API 없음**: 데모용 초기 잔액은 `dev` 프로필 시드 데이터(user 1: 1,000 USDT, user 2: 5,000 USDT)로만 제공된다.

## Project Phases

| Phase | Description | Status |
|-------|-------------|--------|
| Phase 1 | 핵심 결제 플로우 (Payment, Balance, Outbox) | Completed |
| Phase 2 | 보안 강화 (JWT, Rate Limiting, Actuator) | Completed |
| Phase 3 | Python 정산 프로세서 (수수료 계산, DW 집계) | Completed |
| Phase 4 | KMS 봉투 암호화 + ECDSA 트랜잭션 서명 | Completed |
| Phase 5 | PG 비동기 승인 (가예약-확정, 콜백, 재조회, TIMEOUT) | Completed |
| Phase 6 | 대사(Reconciliation) 배치 + 불일치 알림 | Completed |
