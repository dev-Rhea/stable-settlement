package com.payment.stablesettlement.application.service;

import com.payment.stablesettlement.domain.alert.OperationalAlert;
import com.payment.stablesettlement.domain.alert.OperationalAlertRepository;
import com.payment.stablesettlement.domain.reconciliation.ReconciliationAnalysis;
import com.payment.stablesettlement.domain.reconciliation.ReconciliationMismatch;
import com.payment.stablesettlement.domain.reconciliation.ReconciliationReadRepository;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 운영자용 대사 결과·LLM 분석·운영 알림 조회 (읽기 전용). */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ReconciliationQueryService {

    static final int MAX_MISMATCHES = 200;
    static final int MAX_ANALYSES = 10;

    private final ReconciliationReadRepository readRepository;
    private final OperationalAlertRepository alertRepository;

    public ReconciliationSummary summary(LocalDate reconciliationDate) {
        Map<String, Long> counts = readRepository.countByStatus(reconciliationDate);
        long total = counts.values().stream().mapToLong(Long::longValue).sum();
        List<ReconciliationMismatch> mismatches = readRepository.findMismatches(reconciliationDate, MAX_MISMATCHES);
        return new ReconciliationSummary(reconciliationDate, total, counts, mismatches);
    }

    public List<ReconciliationAnalysis> analyses(LocalDate reconciliationDate) {
        return readRepository.findAnalysesNewestFirst(reconciliationDate, MAX_ANALYSES);
    }

    public List<OperationalAlert> alerts(LocalDate reconciliationDate) {
        if (reconciliationDate == null) {
            return alertRepository.findTop100ByOrderByReconciliationDateDescIdDesc();
        }
        return alertRepository.findTop100ByReconciliationDateOrderByIdDesc(reconciliationDate);
    }

    public record ReconciliationSummary(
            LocalDate reconciliationDate,
            long totalCount,
            Map<String, Long> statusCounts,
            List<ReconciliationMismatch> mismatches
    ) {
    }
}
