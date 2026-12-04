package com.payment.stablesettlement.domain.reconciliation;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 대사 배치가 MATCHED 로 판정하지 않은 한 건 (reconciliation_result). */
public record ReconciliationMismatch(
        String paymentReference,
        String status,
        BigDecimal internalAmount,
        BigDecimal externalAmount,
        String currency,
        LocalDateTime detectedAt
) {
}
