package com.payment.stablesettlement.domain.reconciliation;

import java.time.LocalDate;
import java.time.LocalDateTime;

/** 정산 프로세서가 남긴 대사 불일치 LLM 분석 결과 (reconciliation_analysis). 실패한 분석은 analysis 가 비어 있다. */
public record ReconciliationAnalysis(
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
        LocalDateTime createdAt
) {
}
