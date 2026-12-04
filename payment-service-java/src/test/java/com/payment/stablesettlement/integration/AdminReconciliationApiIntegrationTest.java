package com.payment.stablesettlement.integration;

import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdminReconciliationApiIntegrationTest extends TestContainerConfig {

    private static final String ADMIN_USER = "demo";
    private static final String ADMIN_PASSWORD = "test-admin-password";
    private static final String DATE = "2026-12-01";

    @DynamicPropertySource
    static void adminCredentials(DynamicPropertyRegistry registry) {
        registry.add("admin.username", () -> ADMIN_USER);
        registry.add("admin.password-hash", () -> new BCryptPasswordEncoder(4).encode(ADMIN_PASSWORD));
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DataSource dataSource;

    /** reconciliation_result·reconciliation_analysis 는 JPA 엔티티가 없어 운영과 같은 schema.sql 로 만든다. */
    @BeforeEach
    void setUp() {
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(dataSource);
        jdbcTemplate.update("DELETE FROM reconciliation_result");
        jdbcTemplate.update("DELETE FROM reconciliation_analysis");
        jdbcTemplate.update("DELETE FROM operational_alert");
    }

    private static String basic(String user, String password) {
        String token = Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
        return "Basic " + token;
    }

    private static String adminAuth() {
        return basic(ADMIN_USER, ADMIN_PASSWORD);
    }

    private void insertResult(String reference, String status, String internal, String external) {
        jdbcTemplate.update("""
                INSERT INTO reconciliation_result
                    (reconciliation_date, payment_reference, internal_amount, external_amount, currency, status, detected_at)
                VALUES (?, ?, ?, ?, 'USDT', ?, '2026-12-02 00:30:00')
                """, DATE, reference, internal, external, status);
    }

    private void insertAnalysis(String status, String text, String error, String createdAt) {
        jdbcTemplate.update("""
                INSERT INTO reconciliation_analysis
                    (reconciliation_date, status, total_count, external_only_count, internal_only_count,
                     amount_mismatch_count, analysis_text, error_message, model, created_at)
                VALUES (?, ?, 3, 1, 1, 1, ?, ?, 'claude-test', ?)
                """, DATE, status, text, error, createdAt);
    }

    @Nested
    @DisplayName("인증")
    class Authentication {

        @Test
        @DisplayName("인증 없이 호출하면 401")
        void rejectsAnonymous() throws Exception {
            mockMvc.perform(get("/api/v1/admin/reconciliation/" + DATE))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("비밀번호가 틀리면 401")
        void rejectsWrongPassword() throws Exception {
            mockMvc.perform(get("/api/v1/admin/alerts").header(HttpHeaders.AUTHORIZATION, basic(ADMIN_USER, "wrong")))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("일반 사용자 JWT 로는 운영 API 에 접근할 수 없다")
        void rejectsUserJwt() throws Exception {
            mockMvc.perform(get("/api/v1/admin/alerts").header(HttpHeaders.AUTHORIZATION, TestJwtHelper.bearerToken(1L)))
                    .andExpect(status().isUnauthorized());
        }
    }

    @Test
    @DisplayName("대사 요약: 분류별 건수와 MATCHED 를 제외한 불일치 목록을 돌려준다")
    void reconciliationSummary() throws Exception {
        insertResult("PAY-1", "MATCHED", "100.00", "100.00");
        insertResult("PAY-2", "MATCHED", "50.00", "50.00");
        insertResult("PAY-3", "EXTERNAL_ONLY", null, "70.00");
        insertResult("PAY-4", "AMOUNT_MISMATCH", "10.00", "12.00");

        mockMvc.perform(get("/api/v1/admin/reconciliation/" + DATE).header(HttpHeaders.AUTHORIZATION, adminAuth()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reconciliationDate").value(DATE))
                .andExpect(jsonPath("$.data.totalCount").value(4))
                .andExpect(jsonPath("$.data.statusCounts.MATCHED").value(2))
                .andExpect(jsonPath("$.data.statusCounts.EXTERNAL_ONLY").value(1))
                .andExpect(jsonPath("$.data.statusCounts.AMOUNT_MISMATCH").value(1))
                .andExpect(jsonPath("$.data.mismatches", hasSize(2)))
                .andExpect(jsonPath("$.data.mismatches[0].paymentReference").value("PAY-3"))
                .andExpect(jsonPath("$.data.mismatches[0].externalAmount").value(70.00))
                .andExpect(jsonPath("$.data.mismatches[0].detectedAt").value("2026-12-02T00:30:00Z"));
    }

    @Test
    @DisplayName("대사를 하지 않은 날짜는 빈 요약을 돌려준다")
    void emptyReconciliation() throws Exception {
        mockMvc.perform(get("/api/v1/admin/reconciliation/2026-01-01").header(HttpHeaders.AUTHORIZATION, adminAuth()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalCount").value(0))
                .andExpect(jsonPath("$.data.mismatches", hasSize(0)));
    }

    @Test
    @DisplayName("날짜 형식이 틀리면 400")
    void invalidDate() throws Exception {
        mockMvc.perform(get("/api/v1/admin/reconciliation/2026-13-45").header(HttpHeaders.AUTHORIZATION, adminAuth()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("LLM 분석 결과를 최신순으로 돌려주며, 실패한 분석도 오류와 함께 보인다")
    void analysisNewestFirst() throws Exception {
        insertAnalysis("FAILED", null, "RuntimeError: Claude API down", "2026-12-02 00:31:00");
        insertAnalysis("ANALYZED", "콜백 유실이 원인으로 보임", null, "2026-12-02 01:00:00");

        mockMvc.perform(get("/api/v1/admin/reconciliation/" + DATE + "/analysis")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(2)))
                .andExpect(jsonPath("$.data[0].status").value("ANALYZED"))
                .andExpect(jsonPath("$.data[0].analysis").value("콜백 유실이 원인으로 보임"))
                .andExpect(jsonPath("$.data[0].externalOnlyCount").value(1))
                .andExpect(jsonPath("$.data[0].model").value("claude-test"))
                // 정산 프로세서는 UTC 로 기록한다. 응답에 오프셋을 붙여 KST 로 오해하지 않게 한다.
                .andExpect(jsonPath("$.data[0].createdAt").value("2026-12-02T01:00:00Z"))
                .andExpect(jsonPath("$.data[1].status").value("FAILED"))
                .andExpect(jsonPath("$.data[1].errorMessage").value("RuntimeError: Claude API down"));
    }

    @Test
    @DisplayName("운영 알림은 날짜로 거를 수 있다")
    void alertsFilteredByDate() throws Exception {
        jdbcTemplate.update("""
                INSERT INTO operational_alert
                    (reconciliation_date, payment_reference, mismatch_status, internal_amount, external_amount, currency, created_at)
                VALUES ('2026-12-01', 'PAY-3', 'EXTERNAL_ONLY', NULL, 70.00, 'USDT', '2026-12-02 00:30:01'),
                       ('2026-11-30', 'PAY-9', 'INTERNAL_ONLY', 5.00, NULL, 'USDT', '2026-12-01 00:30:01')
                """);

        mockMvc.perform(get("/api/v1/admin/alerts").param("date", DATE).header(HttpHeaders.AUTHORIZATION, adminAuth()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(1)))
                .andExpect(jsonPath("$.data[0].paymentReference").value("PAY-3"))
                .andExpect(jsonPath("$.data[0].mismatchStatus").value("EXTERNAL_ONLY"));

        mockMvc.perform(get("/api/v1/admin/alerts").header(HttpHeaders.AUTHORIZATION, adminAuth()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(2)))
                .andExpect(jsonPath("$.data[0].paymentReference").value("PAY-3"));
    }
}
