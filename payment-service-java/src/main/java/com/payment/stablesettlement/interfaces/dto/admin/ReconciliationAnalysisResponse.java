package com.payment.stablesettlement.interfaces.dto.admin;

import com.payment.stablesettlement.domain.reconciliation.ReconciliationAnalysis;
import java.time.LocalDate;
import java.time.OffsetDateTime;

public record ReconciliationAnalysisResponse(
        Long id,
        LocalDate reconciliationDate,
        String status,
        int totalCount,
        int externalOnlyCount,
        int internalOnlyCount,
        int amountMismatchCount,
        String analysis,
        String errorMessage,
        String model,
        OffsetDateTime createdAt
) {
    public static ReconciliationAnalysisResponse from(ReconciliationAnalysis analysis) {
        return new ReconciliationAnalysisResponse(
                analysis.id(),
                analysis.reconciliationDate(),
                analysis.status(),
                analysis.totalCount(),
                analysis.externalOnlyCount(),
                analysis.internalOnlyCount(),
                analysis.amountMismatchCount(),
                analysis.analysis(),
                analysis.errorMessage(),
                analysis.model(),
                UtcTimes.fromUtc(analysis.createdAt()));
    }
}
