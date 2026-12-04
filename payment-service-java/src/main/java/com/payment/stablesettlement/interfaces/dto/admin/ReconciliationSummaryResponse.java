package com.payment.stablesettlement.interfaces.dto.admin;

import com.payment.stablesettlement.application.service.ReconciliationQueryService.ReconciliationSummary;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

public record ReconciliationSummaryResponse(
        LocalDate reconciliationDate,
        long totalCount,
        Map<String, Long> statusCounts,
        List<ReconciliationMismatchResponse> mismatches
) {
    public static ReconciliationSummaryResponse from(ReconciliationSummary summary) {
        return new ReconciliationSummaryResponse(
                summary.reconciliationDate(),
                summary.totalCount(),
                summary.statusCounts(),
                summary.mismatches().stream().map(ReconciliationMismatchResponse::from).toList());
    }
}
