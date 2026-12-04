package com.payment.stablesettlement.integration;

import com.payment.stablesettlement.infrastructure.config.DevFeePolicySeeder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
class FeePolicySeedIntegrationTest extends TestContainerConfig {

    private static final String INSERT_POLICY = """
            INSERT INTO merchant_fee_policy
                (merchant_id, fee_type, fee_value, currency, min_fee, max_fee, effective_from)
            VALUES (?, ?, ?, 'USDT', ?, ?, '2020-01-01')
            """;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DataSource dataSource;

    /**
     * test 프로파일은 Hibernate DDL 로 스키마를 만들고 schema.sql 을 실행하지 않는다.
     * merchant_fee_policy 는 JPA 엔티티가 없으므로, 운영과 같은 schema.sql 을 직접 적용해
     * 그 안의 CHECK 제약을 그대로 검증한다 (CREATE TABLE IF NOT EXISTS 라 반복 실행해도 안전).
     */
    @BeforeEach
    void setUp() {
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(dataSource);
        jdbcTemplate.update("DELETE FROM merchant_fee_policy");
    }

    @Test
    @DisplayName("dev 시드는 데모 가맹점 수수료 정책을 만들고, 여러 번 실행해도 중복되지 않는다")
    void devSeederIsIdempotent() throws Exception {
        DevFeePolicySeeder seeder = new DevFeePolicySeeder(jdbcTemplate);

        seeder.run(new DefaultApplicationArguments());
        seeder.run(new DefaultApplicationArguments());

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT merchant_id, fee_type, fee_value, currency FROM merchant_fee_policy ORDER BY merchant_id");
        assertThat(rows).hasSize(2);
        assertThat(rows).extracting(r -> ((Number) r.get("merchant_id")).longValue())
                .containsExactly(1L, 2L);
        assertThat(rows).allSatisfy(r -> {
            assertThat(r.get("fee_type")).isEqualTo("PERCENTAGE");
            assertThat((BigDecimal) r.get("fee_value")).isEqualByComparingTo("0.025");
            assertThat(r.get("currency")).isEqualTo("USDT");
        });
    }

    @Test
    @DisplayName("PERCENTAGE 수수료율이 1(100%)을 넘으면 DB 가 거부한다 (2.5% 를 2.5 로 입력하는 실수 방지)")
    void rejectsPercentageRateAboveOne() {
        assertCheckViolation("chk_fee_policy_value",
                () -> jdbcTemplate.update(INSERT_POLICY, 9L, "PERCENTAGE", new BigDecimal("2.5"), null, null));
    }

    @Test
    @DisplayName("음수 수수료, 알 수 없는 수수료 유형, min_fee > max_fee 는 DB 가 거부한다")
    void rejectsInvalidPolicies() {
        assertCheckViolation("chk_fee_policy_value",
                () -> jdbcTemplate.update(INSERT_POLICY, 9L, "FIXED", new BigDecimal("-1"), null, null));
        assertCheckViolation("chk_fee_policy_type",
                () -> jdbcTemplate.update(INSERT_POLICY, 9L, "TIERED", new BigDecimal("0.01"), null, null));
        assertCheckViolation("chk_fee_policy_bounds",
                () -> jdbcTemplate.update(INSERT_POLICY, 9L, "PERCENTAGE", new BigDecimal("0.01"),
                        new BigDecimal("500"), new BigDecimal("100")));
    }

    /** MySQL 은 CHECK 위반을 오류 3819 로 알리며, Spring 은 이를 범주 없는 DataAccessException 으로 감싼다. */
    private static void assertCheckViolation(String constraintName,
                                             org.assertj.core.api.ThrowableAssert.ThrowingCallable insert) {
        assertThatThrownBy(insert)
                .isInstanceOf(DataAccessException.class)
                .rootCause()
                .hasMessageContaining("Check constraint '" + constraintName + "' is violated");
    }

    @Test
    @DisplayName("정상 정책(수수료율 2.5%, FIXED 1000)은 저장된다")
    void acceptsValidPolicies() {
        jdbcTemplate.update(INSERT_POLICY, 9L, "PERCENTAGE", new BigDecimal("0.025"), new BigDecimal("0.10"), null);
        jdbcTemplate.update(INSERT_POLICY, 10L, "FIXED", new BigDecimal("1000"), null, null);

        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM merchant_fee_policy", Integer.class);
        assertThat(count).isEqualTo(2);
    }
}
