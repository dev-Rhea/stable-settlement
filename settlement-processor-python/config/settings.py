from __future__ import annotations

import os
from dataclasses import dataclass


@dataclass(frozen=True)
class Settings:
    db_url: str
    kafka_bootstrap_servers: str
    kafka_group_id: str
    kafka_topic: str
    kms_enabled: bool
    aws_region: str
    aws_kms_key_id: str
    aws_endpoint_url: str | None
    # Reconciliation LLM analysis
    reconciliation_topic: str = "reconciliation-events"
    analysis_enabled: bool = False
    anthropic_api_key: str | None = None
    analysis_batch_window_seconds: int = 30

    @classmethod
    def from_env(cls) -> Settings:
        db_url = os.environ.get("DB_URL")
        if not db_url:
            raise EnvironmentError("DB_URL environment variable is required")

        anthropic_api_key = os.environ.get("ANTHROPIC_API_KEY")
        analysis_enabled = (
            os.environ.get("RECONCILIATION_ANALYSIS_ENABLED", "false").lower() == "true"
            and bool(anthropic_api_key)
        )

        return cls(
            db_url=db_url,
            kafka_bootstrap_servers=os.environ.get(
                "KAFKA_BOOTSTRAP_SERVERS", "kafka:29092"
            ),
            kafka_group_id=os.environ.get(
                "KAFKA_GROUP_ID", "settlement-processor-group"
            ),
            kafka_topic=os.environ.get("KAFKA_TOPIC", "payment-events"),
            kms_enabled=os.environ.get("KMS_ENABLED", "false").lower() == "true",
            aws_region=os.environ.get("AWS_REGION", "ap-northeast-2"),
            aws_kms_key_id=os.environ.get(
                "AWS_KMS_KEY_ID", "alias/stable-settlement-key"
            ),
            aws_endpoint_url=os.environ.get("AWS_ENDPOINT_URL"),
            reconciliation_topic=os.environ.get(
                "RECONCILIATION_TOPIC", "reconciliation-events"
            ),
            analysis_enabled=analysis_enabled,
            anthropic_api_key=anthropic_api_key,
            analysis_batch_window_seconds=int(
                os.environ.get("ANALYSIS_BATCH_WINDOW_SECONDS", "30")
            ),
        )
