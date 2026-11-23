package com.payment.reconciliation.job;

import static com.payment.reconciliation.job.ReconciliationJobTestSupport.entry;
import static org.assertj.core.api.Assertions.assertThat;

import com.payment.reconciliation.domain.LedgerEntry;
import com.payment.reconciliation.job.ReconciliationJobTestSupport.RecordingMismatchNotifier;
import com.payment.reconciliation.job.ReconciliationJobTestSupport.StubPgLedgerSource;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.LongSummaryStatistics;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobParametersBuilder;
import org.springframework.batch.core.StepExecution;
import org.springframework.batch.core.launch.JobLauncher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * 같은 데이터로 단일 스레드 Job과 파티셔닝 Job(grid 4)의 대사 Step 처리 시간을 MySQL 8에서 잰다.
 *
 * <p>일반 테스트에서는 제외된다({@code benchmark} 태그). 실행:
 * {@code ./gradlew :reconciliation-batch:benchmark}. 결과는 로그의 {@code [benchmark]} 줄에 남는다.
 * 순서 효과를 줄이려고 두 Job을 번갈아 여러 번 실행하고, 첫 회는 워밍업으로 버린다.
 */
@Tag("benchmark")
@SpringBootTest
@Import(ReconciliationJobTestSupport.class)
class ReconciliationJobBenchmarkTest {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationJobBenchmarkTest.class);

    private static final LocalDate DATE = LocalDate.of(2025, 3, 1);
    private static final int MATCHED = Integer.getInteger("benchmark.matched", 90_000);
    private static final int AMOUNT_MISMATCH = Integer.getInteger("benchmark.amountMismatch", 2_000);
    private static final int INTERNAL_ONLY = Integer.getInteger("benchmark.internalOnly", 4_000);
    private static final int EXTERNAL_ONLY = Integer.getInteger("benchmark.externalOnly", 4_000);
    private static final int ROUNDS = Integer.getInteger("benchmark.rounds", 4);
    private static final int TOTAL = MATCHED + AMOUNT_MISMATCH + INTERNAL_ONLY + EXTERNAL_ONLY;

    @SuppressWarnings("resource")
    static final MySQLContainer<?> mysql = new MySQLContainer<>(DockerImageName.parse("mysql:8.0"))
        .withDatabaseName("reconciliation")
        .withUsername("test")
        .withPassword("test");

    static {
        mysql.start();
    }

    @DynamicPropertySource
    static void mysqlProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", mysql::getJdbcUrl);
        registry.add("spring.datasource.username", mysql::getUsername);
        registry.add("spring.datasource.password", mysql::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
    }

    @Autowired
    private JobLauncher jobLauncher;

    @Autowired
    @Qualifier("dailyReconciliationJob")
    private Job singleThreadJob;

    @Autowired
    @Qualifier("partitionedReconciliationJob")
    private Job partitionedJob;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private StubPgLedgerSource pgLedgerSource;

    @Autowired
    private RecordingMismatchNotifier mismatchNotifier;

    private static boolean seeded;

    @BeforeAll
    static void announce() {
        log.info("[benchmark] dataset total={} matched={} amountMismatch={} internalOnly={} externalOnly={}",
            TOTAL, MATCHED, AMOUNT_MISMATCH, INTERNAL_ONLY, EXTERNAL_ONLY);
    }

    @Test
    void 단일_스레드와_파티셔닝_대사_처리_시간을_비교한다() throws Exception {
        seedOnce();

        Map<String, List<Long>> stepMillis = Map.of("single", new ArrayList<>(), "partitioned", new ArrayList<>());
        Map<String, List<Long>> jobMillis = Map.of("single", new ArrayList<>(), "partitioned", new ArrayList<>());

        for (int round = 0; round <= ROUNDS; round++) {
            boolean singleFirst = round % 2 == 0;
            for (String kind : singleFirst ? List.of("single", "partitioned") : List.of("partitioned", "single")) {
                JobExecution execution = run(kind, round);
                long step = reconcileStepMillis(execution, kind);
                long job = Duration.between(execution.getStartTime(), execution.getEndTime()).toMillis();
                log.info("[benchmark] round={} job={} reconcileStepMs={} jobMs={}", round, kind, step, job);
                if (round > 0) { // 0회차는 워밍업
                    stepMillis.get(kind).add(step);
                    jobMillis.get(kind).add(job);
                }
            }
        }

        LongSummaryStatistics single = stats(stepMillis.get("single"));
        LongSummaryStatistics partitioned = stats(stepMillis.get("partitioned"));
        log.info("[benchmark] reconcileStep single avg={}ms min={}ms max={}ms | partitioned avg={}ms min={}ms max={}ms | speedup={}x",
            Math.round(single.getAverage()), single.getMin(), single.getMax(),
            Math.round(partitioned.getAverage()), partitioned.getMin(), partitioned.getMax(),
            String.format("%.2f", single.getAverage() / partitioned.getAverage()));
        log.info("[benchmark] wholeJob single avg={}ms | partitioned avg={}ms",
            Math.round(stats(jobMillis.get("single")).getAverage()),
            Math.round(stats(jobMillis.get("partitioned")).getAverage()));
    }

    private JobExecution run(String kind, int round) throws Exception {
        mismatchNotifier.reset();
        Job job = kind.equals("single") ? singleThreadJob : partitionedJob;
        JobExecution execution = jobLauncher.run(job, new JobParametersBuilder()
            .addString("reconciliationDate", DATE.toString())
            .addString("runId", kind + "-" + round + "-" + System.nanoTime())
            .toJobParameters());

        // 속도와 함께 결과가 같은지도 확인한다: 전 건이 한 번씩, 같은 분류로 대사돼야 한다.
        assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(countResults(null)).isEqualTo(TOTAL);
        assertThat(countResults("MATCHED")).isEqualTo(MATCHED);
        assertThat(countResults("AMOUNT_MISMATCH")).isEqualTo(AMOUNT_MISMATCH);
        assertThat(countResults("INTERNAL_ONLY")).isEqualTo(INTERNAL_ONLY);
        assertThat(countResults("EXTERNAL_ONLY")).isEqualTo(EXTERNAL_ONLY);
        assertThat(mismatchNotifier.published()).hasSize(AMOUNT_MISMATCH + INTERNAL_ONLY + EXTERNAL_ONLY);
        return execution;
    }

    private static long reconcileStepMillis(JobExecution execution, String kind) {
        String stepName = kind.equals("single") ? "reconcileStep" : "partitionedReconcileStep";
        StepExecution step = execution.getStepExecutions().stream()
            .filter(s -> s.getStepName().equals(stepName))
            .findFirst()
            .orElseThrow();
        return Duration.between(step.getStartTime(), step.getEndTime()).toMillis();
    }

    private long countResults(String status) {
        return status == null
            ? jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM reconciliation_result WHERE reconciliation_date = ?", Long.class, DATE)
            : jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM reconciliation_result WHERE reconciliation_date = ? AND status = ?",
                Long.class, DATE, status);
    }

    private void seedOnce() {
        if (seeded) {
            return;
        }
        jdbcTemplate.update("DELETE FROM payment");
        List<Object[]> internal = new ArrayList<>(TOTAL);
        List<LedgerEntry> external = new ArrayList<>(TOTAL);
        Timestamp completedAt = Timestamp.valueOf(DATE.atTime(12, 0));

        for (int i = 0; i < MATCHED; i++) {
            internal.add(paymentRow("PAY-M-" + i, "100.00", completedAt));
            external.add(entry("PAY-M-" + i, "100.00"));
        }
        for (int i = 0; i < AMOUNT_MISMATCH; i++) {
            internal.add(paymentRow("PAY-A-" + i, "100.00", completedAt));
            external.add(entry("PAY-A-" + i, "99.00"));
        }
        for (int i = 0; i < INTERNAL_ONLY; i++) {
            internal.add(paymentRow("PAY-I-" + i, "100.00", completedAt));
        }
        for (int i = 0; i < EXTERNAL_ONLY; i++) {
            external.add(entry("PAY-E-" + i, "100.00"));
        }

        jdbcTemplate.batchUpdate(
            "INSERT INTO payment (payment_reference, amount, currency, status, updated_at) "
                + "VALUES (?, ?, 'USDT', 'COMPLETED', ?)",
            internal);
        pgLedgerSource.put(DATE, external);
        seeded = true;
    }

    private static Object[] paymentRow(String reference, String amount, Timestamp completedAt) {
        return new Object[] {reference, new BigDecimal(amount), completedAt};
    }

    private static LongSummaryStatistics stats(List<Long> values) {
        return values.stream().collect(Collectors.summarizingLong(Long::longValue));
    }
}
