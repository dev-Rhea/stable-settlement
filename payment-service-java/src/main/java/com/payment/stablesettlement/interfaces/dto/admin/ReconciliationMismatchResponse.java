package com.payment.stablesettlement.interfaces.dto.admin;

import com.payment.stablesettlement.domain.reconciliation.ReconciliationMismatch;
import java.math.BigDecimal;
import java.time.OffsetDateTime;

public record ReconciliationMismatchResponse(
        String paymentReference,
        String status,
        BigDecimal internalAmount,
        BigDecimal externalAmount,
        String currency,
        OffsetDateTime detectedAt
) {
    public static ReconciliationMismatchResponse from(ReconciliationMismatch mismatch) {
        return new ReconciliationMismatchResponse(
                mismatch.paymentReference(),
                mismatch.status(),
                mismatch.internalAmount(),
                mismatch.externalAmount(),
                mismatch.currency(),
                UtcTimes.fromUtc(mismatch.detectedAt()));
    }
}
