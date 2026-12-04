package com.payment.stablesettlement.infrastructure.reconciliation;

import com.payment.stablesettlement.domain.reconciliation.ReconciliationAnalysis;
import com.payment.stablesettlement.domain.reconciliation.ReconciliationMismatch;
import com.payment.stablesettlement.domain.reconciliation.ReconciliationReadRepository;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 테이블 주인이 다른 모듈이라 JPA 엔티티로 매핑하지 않는다
 * (ddl-auto=validate 가 다른 모듈의 스키마 변경에 묶이지 않도록).
 */
@Repository
@RequiredArgsConstructor
public class JdbcReconciliationReadRepository implements ReconciliationReadRepository {

    private static final String MATCHED = "MATCHED";

    private final JdbcTemplate jdbcTemplate;

    @Override
    public Map<String, Long> countByStatus(LocalDate reconciliationDate) {
        Map<String, Long> counts = new LinkedHashMap<>();
        jdbcTemplate.query("""
                SELECT status, COUNT(*) AS cnt
                FROM reconciliation_result
                WHERE reconciliation_date = ?
                GROUP BY status
                ORDER BY status
                """,
                rs -> {
                    counts.put(rs.getString("status"), rs.getLong("cnt"));
                },
                reconciliationDate);
        return Collections.unmodifiableMap(counts);
    }

    @Override
    public List<ReconciliationMismatch> findMismatches(LocalDate reconciliationDate, int limit) {
        return jdbcTemplate.query("""
                SELECT payment_reference, status, internal_amount, external_amount, currency, detected_at
                FROM reconciliation_result
                WHERE reconciliation_date = ? AND status <> ?
                ORDER BY id
                LIMIT ?
                """,
                (rs, rowNum) -> new ReconciliationMismatch(
                        rs.getString("payment_reference"),
                        rs.getString("status"),
                        rs.getBigDecimal("internal_amount"),
                        rs.getBigDecimal("external_amount"),
                        rs.getString("currency"),
                        rs.getObject("detected_at", LocalDateTime.class)),
                reconciliationDate, MATCHED, limit);
    }

    @Override
    public List<ReconciliationAnalysis> findAnalysesNewestFirst(LocalDate reconciliationDate, int limit) {
        return jdbcTemplate.query("""
                SELECT id, reconciliation_date, status, total_count, external_only_count, internal_only_count,
                       amount_mismatch_count, analysis_text, error_message, model, created_at
                FROM reconciliation_analysis
                WHERE reconciliation_date = ?
                ORDER BY id DESC
                LIMIT ?
                """,
                (rs, rowNum) -> new ReconciliationAnalysis(
                        rs.getLong("id"),
                        rs.getDate("reconciliation_date").toLocalDate(),
                        rs.getString("status"),
                        rs.getInt("total_count"),
                        rs.getInt("external_only_count"),
                        rs.getInt("internal_only_count"),
                        rs.getInt("amount_mismatch_count"),
                        rs.getString("analysis_text"),
                        rs.getString("error_message"),
                        rs.getString("model"),
                        rs.getObject("created_at", LocalDateTime.class)),
                reconciliationDate, limit);
    }
}
