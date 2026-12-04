package com.payment.stablesettlement.domain.reconciliation;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** 다른 모듈(대사 배치·정산 프로세서)이 기록한 대사 데이터를 읽기 전용으로 조회한다. */
public interface ReconciliationReadRepository {

    Map<String, Long> countByStatus(LocalDate reconciliationDate);

    List<ReconciliationMismatch> findMismatches(LocalDate reconciliationDate, int limit);

    List<ReconciliationAnalysis> findAnalysesNewestFirst(LocalDate reconciliationDate, int limit);
}
