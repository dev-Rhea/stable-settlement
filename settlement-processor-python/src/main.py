from __future__ import annotations

import logging
import threading

from sqlalchemy import create_engine
from sqlalchemy.orm import sessionmaker

from config.settings import Settings
from src.consumer import PaymentEventConsumer
from src.data_cleanser import DataCleanser
from src.failure_store import FailureStore
from src.settlement_engine import SettlementEngine

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(name)s - %(message)s",
)
logger = logging.getLogger(__name__)

# docker stop 기본 유예(10초) 안에 끝나도록 분석 스레드 종료 대기를 제한한다.
_RECON_SHUTDOWN_TIMEOUT_SECONDS = 8


def build_merchant_data_service(settings: Settings, session_factory):
    """KMS 가 켜져 있으면 가맹점 민감정보 암호화 서비스를 만든다. 재처리 CLI 와 공유한다."""
    if not settings.kms_enabled:
        return None

    from src.kms_encryptor import KmsEncryptor
    from src.merchant_data_service import MerchantDataService

    kms_encryptor = KmsEncryptor(
        kms_key_id=settings.aws_kms_key_id,
        region=settings.aws_region,
        endpoint_url=settings.aws_endpoint_url,
    )
    return MerchantDataService(
        session_factory=session_factory,
        kms_encryptor=kms_encryptor,
        kms_key_id=settings.aws_kms_key_id,
    )


def main() -> None:
    settings = Settings.from_env()
    logger.info("Starting settlement processor...")
    logger.info("DB: %s", settings.db_url.split("@")[-1] if "@" in settings.db_url else "***")
    logger.info("Kafka: %s", settings.kafka_bootstrap_servers)

    engine = create_engine(settings.db_url, pool_pre_ping=True)
    session_factory = sessionmaker(bind=engine)

    settlement_engine = SettlementEngine(session_factory)
    data_cleanser = DataCleanser(session_factory)

    merchant_data_service = build_merchant_data_service(settings, session_factory)
    if merchant_data_service is not None:
        logger.info("KMS encryption enabled (region=%s)", settings.aws_region)
    else:
        logger.info("KMS encryption disabled")

    recon_consumer = None
    recon_thread = None
    if settings.analysis_enabled:
        from src.analysis_store import AnalysisStore
        from src.reconciliation_analyzer import ReconciliationAnalyzer
        from src.reconciliation_consumer import ReconciliationEventConsumer

        analyzer = ReconciliationAnalyzer(api_key=settings.anthropic_api_key)
        recon_consumer = ReconciliationEventConsumer(
            settings, analyzer, AnalysisStore(session_factory)
        )
        recon_thread = threading.Thread(
            target=recon_consumer.start, name="recon-analyzer", daemon=True
        )
        recon_thread.start()
        logger.info(
            "Reconciliation LLM analyzer started (topic=%s, window=%ds)",
            settings.reconciliation_topic,
            settings.analysis_batch_window_seconds,
        )
    else:
        logger.info("Reconciliation LLM analysis disabled (set RECONCILIATION_ANALYSIS_ENABLED=true and ANTHROPIC_API_KEY)")

    consumer = PaymentEventConsumer(
        settings,
        settlement_engine,
        data_cleanser,
        merchant_data_service,
        failure_store=FailureStore(session_factory),
    )
    try:
        consumer.start()
    finally:
        # 메인 컨슈머가 SIGTERM 으로 끝나면 분석 컨슈머도 멈추고, 남은 버퍼를 분석·저장할 시간을 준다.
        if recon_consumer is not None:
            recon_consumer.stop()
            recon_thread.join(timeout=_RECON_SHUTDOWN_TIMEOUT_SECONDS)


if __name__ == "__main__":
    main()
