package payment.mockpg.store;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import payment.mockpg.domain.PgTransaction;
import payment.mockpg.domain.PgTransactionStatus;

/**
 * MySQL 에 남는 거래 원장. 재시작(배포) 후에도 이전 거래가 남아 있어야 대사 배치가
 * 재시작 이전 결제를 "PG 에 기록 없음" 으로 잘못 판정하지 않는다.
 * 시각은 JVM 시간대와 무관하게 UTC 로 저장한다.
 */
@Component
public class JdbcPgTransactionStore implements PgTransactionStore {

    private static final String COLUMNS =
        "pg_transaction_id, payment_reference, amount, currency, status, created_at, decided_at";

    private final JdbcTemplate jdbcTemplate;

    public JdbcPgTransactionStore(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void save(PgTransaction transaction) {
        jdbcTemplate.update(
            "INSERT INTO mock_pg_transaction (" + COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?, ?)",
            transaction.getPgTransactionId(),
            transaction.getPaymentReference(),
            transaction.getAmount(),
            transaction.getCurrency(),
            transaction.getStatus().name(),
            toUtc(transaction.getCreatedAt()),
            toUtc(transaction.getDecidedAt()));
    }

    @Override
    public void saveDecision(PgTransaction transaction) {
        int updated = jdbcTemplate.update("""
                UPDATE mock_pg_transaction SET status = ?, decided_at = ?
                WHERE pg_transaction_id = ? AND status = ?
                """,
            transaction.getStatus().name(),
            toUtc(transaction.getDecidedAt()),
            transaction.getPgTransactionId(),
            PgTransactionStatus.RECEIVED.name());
        if (updated != 1) {
            throw new IllegalStateException("Transaction not found or already decided: "
                + transaction.getPgTransactionId());
        }
    }

    @Override
    public Optional<PgTransaction> find(String pgTransactionId) {
        return jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM mock_pg_transaction WHERE pg_transaction_id = ?",
                JdbcPgTransactionStore::map, pgTransactionId)
            .stream()
            .findFirst();
    }

    @Override
    public List<PgTransaction> findDecidedOn(LocalDate date, ZoneId zone) {
        Instant from = date.atStartOfDay(zone).toInstant();
        Instant to = date.plusDays(1).atStartOfDay(zone).toInstant();
        return jdbcTemplate.query("""
                SELECT %s FROM mock_pg_transaction
                WHERE decided_at >= ? AND decided_at < ?
                ORDER BY decided_at, pg_transaction_id
                """.formatted(COLUMNS),
            JdbcPgTransactionStore::map, toUtc(from), toUtc(to));
    }

    private static PgTransaction map(ResultSet rs, int rowNum) throws SQLException {
        return PgTransaction.restore(
            rs.getString("pg_transaction_id"),
            rs.getString("payment_reference"),
            rs.getBigDecimal("amount"),
            rs.getString("currency"),
            fromUtc(rs.getObject("created_at", LocalDateTime.class)),
            PgTransactionStatus.valueOf(rs.getString("status")),
            fromUtc(rs.getObject("decided_at", LocalDateTime.class)));
    }

    private static LocalDateTime toUtc(Instant instant) {
        return instant == null ? null : LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant fromUtc(LocalDateTime utc) {
        return utc == null ? null : utc.toInstant(ZoneOffset.UTC);
    }
}
