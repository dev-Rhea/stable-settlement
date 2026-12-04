package payment.mockpg.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.DockerImageName;
import payment.mockpg.domain.PgTransaction;
import payment.mockpg.domain.PgTransactionStatus;

/**
 * Mock PG 의 거래 원장은 대사 배치의 외부 원장 소스다. 컨테이너가 재시작(배포)돼도 남아 있어야
 * 재시작 이전 거래가 "PG 에 기록 없음(INTERNAL_ONLY)" 으로 잘못 판정되지 않는다.
 */
class JdbcPgTransactionStoreTest {

    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>(DockerImageName.parse("mysql:8.0"));
    private static DriverManagerDataSource dataSource;

    private JdbcTemplate jdbcTemplate;
    private JdbcPgTransactionStore store;

    @BeforeAll
    static void startDatabase() {
        MYSQL.start();
        dataSource = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        new ResourceDatabasePopulator(new ClassPathResource("schema-mockpg.sql")).execute(dataSource);
    }

    @AfterAll
    static void stopDatabase() {
        MYSQL.stop();
    }

    @BeforeEach
    void setUp() {
        jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.update("DELETE FROM mock_pg_transaction");
        store = new JdbcPgTransactionStore(jdbcTemplate);
    }

    private static PgTransaction received(String id, String reference, Instant createdAt) {
        return new PgTransaction(id, reference, new BigDecimal("12.34"), "USDT", createdAt);
    }

    @Test
    @DisplayName("저장한 거래는 새 저장소 인스턴스(재시작)에서도 그대로 조회된다")
    void survivesRestart() {
        PgTransaction transaction = received("PGTX-1", "PAY-1", Instant.parse("2026-12-04T10:00:00.123456Z"));
        store.save(transaction);
        transaction.decide(PgTransactionStatus.APPROVED);
        store.saveDecision(transaction);

        PgTransaction restored = new JdbcPgTransactionStore(jdbcTemplate).find("PGTX-1").orElseThrow();

        assertThat(restored.getPaymentReference()).isEqualTo("PAY-1");
        assertThat(restored.getAmount()).isEqualByComparingTo("12.34");
        assertThat(restored.getCurrency()).isEqualTo("USDT");
        assertThat(restored.getStatus()).isEqualTo(PgTransactionStatus.APPROVED);
        assertThat(restored.getCreatedAt()).isEqualTo(Instant.parse("2026-12-04T10:00:00.123456Z"));
        assertThat(restored.getDecidedAt()).isEqualTo(transaction.getDecidedAt());
    }

    @Test
    @DisplayName("없는 거래는 빈 값이다")
    void unknownTransaction() {
        assertThat(store.find("PGTX-none")).isEmpty();
    }

    @Test
    @DisplayName("결정 시각이 해당 날짜(지정 시간대)에 속한 결정 완료 거래만 시각순으로 돌려준다")
    void findDecidedOnUsesDayBoundariesInZone() {
        decided("PGTX-late", Instant.parse("2026-12-04T23:59:59.999Z"), PgTransactionStatus.REJECTED);
        decided("PGTX-early", Instant.parse("2026-12-04T00:00:00Z"), PgTransactionStatus.APPROVED);
        decided("PGTX-before", Instant.parse("2026-12-03T23:59:59.999Z"), PgTransactionStatus.APPROVED);
        decided("PGTX-after", Instant.parse("2026-12-05T00:00:00Z"), PgTransactionStatus.APPROVED);
        store.save(received("PGTX-pending", "PAY-pending", Instant.parse("2026-12-04T12:00:00Z")));

        assertThat(store.findDecidedOn(LocalDate.of(2026, 12, 4), ZoneOffset.UTC))
                .extracting(PgTransaction::getPgTransactionId)
                .containsExactly("PGTX-early", "PGTX-late");

        // KST(+9) 하루는 UTC 전날 15:00 ~ 당일 15:00
        assertThat(store.findDecidedOn(LocalDate.of(2026, 12, 5), ZoneId.of("Asia/Seoul")))
                .extracting(PgTransaction::getPgTransactionId)
                .containsExactly("PGTX-late", "PGTX-after");
    }

    @Test
    @DisplayName("이미 결정된 거래의 결정을 다시 덮어쓰지 않는다")
    void decisionIsWrittenOnce() {
        decided("PGTX-1", Instant.parse("2026-12-04T10:00:00Z"), PgTransactionStatus.APPROVED);
        PgTransaction stale = received("PGTX-1", "PAY-PGTX-1", Instant.parse("2026-12-04T09:00:00Z"));
        stale.decide(PgTransactionStatus.REJECTED);

        assertThatThrownBy(() -> store.saveDecision(stale)).isInstanceOf(IllegalStateException.class);
        assertThat(store.find("PGTX-1").orElseThrow().getStatus()).isEqualTo(PgTransactionStatus.APPROVED);
    }

    private void decided(String id, Instant decidedAt, PgTransactionStatus status) {
        store.save(received(id, "PAY-" + id, decidedAt.minusSeconds(1)));
        PgTransaction restored = PgTransaction.restore(
                id, "PAY-" + id, new BigDecimal("12.34"), "USDT", decidedAt.minusSeconds(1), status, decidedAt);
        store.saveDecision(restored);
    }
}
