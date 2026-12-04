package com.payment.stablesettlement.infrastructure.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.List;

/**
 * 데모 가맹점(DevDataInitializer 가 만드는 사용자 1, 2)의 수수료 정책을 시드한다.
 *
 * <p>merchant_fee_policy 는 settlement-processor(Python)가 읽는 테이블이라 JPA 엔티티가 없어
 * JdbcTemplate 으로 넣는다. 정책이 없으면 정산이 "No fee policy found" 로 실패한다.
 * 운영 DB 는 deploy/sql/seed-fee-policy.sql 을 참고해 직접 입력한다.
 */
@Slf4j
@Component
@Profile("dev")
@RequiredArgsConstructor
public class DevFeePolicySeeder implements ApplicationRunner {

    static final List<Long> DEMO_MERCHANT_IDS = List.of(1L, 2L);
    static final String CURRENCY = "USDT";
    static final String FEE_TYPE = "PERCENTAGE";
    /** 2.5% — fee_value 는 비율이다. */
    static final BigDecimal FEE_RATE = new BigDecimal("0.0250");
    static final BigDecimal MIN_FEE = new BigDecimal("0.10");
    static final String EFFECTIVE_FROM = "2020-01-01";

    // (merchant_id, currency, effective_from) 유니크 키가 있으므로 존재하지 않을 때만 넣어 재기동 시에도 멱등.
    private static final String INSERT_IF_ABSENT = """
            INSERT INTO merchant_fee_policy
                (merchant_id, fee_type, fee_value, currency, min_fee, max_fee, effective_from)
            SELECT ?, ?, ?, ?, ?, NULL, ?
              FROM DUAL
             WHERE NOT EXISTS (
                   SELECT 1 FROM merchant_fee_policy
                    WHERE merchant_id = ? AND currency = ? AND effective_from = ?)
            """;

    private final JdbcTemplate jdbcTemplate;

    @Override
    public void run(ApplicationArguments args) {
        int inserted = DEMO_MERCHANT_IDS.stream()
                .mapToInt(this::seedPolicy)
                .sum();
        if (inserted > 0) {
            log.info("Seeded {} demo merchant fee policies (rate={}, currency={})", inserted, FEE_RATE, CURRENCY);
        }
    }

    private int seedPolicy(Long merchantId) {
        return jdbcTemplate.update(INSERT_IF_ABSENT,
                merchantId, FEE_TYPE, FEE_RATE, CURRENCY, MIN_FEE, EFFECTIVE_FROM,
                merchantId, CURRENCY, EFFECTIVE_FROM);
    }
}
