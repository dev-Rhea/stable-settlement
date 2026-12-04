package payment.mockpg;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import payment.mockpg.store.JdbcPgTransactionStore;
import payment.mockpg.store.PgTransactionStore;

/** 운영 설정(application.yml) 그대로 기동해 MySQL 원장이 연결되고 테이블이 만들어지는지 확인한다. */
@SpringBootTest
@Testcontainers
class MockPgApplicationIntegrationTest {

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("DB_URL", MYSQL::getJdbcUrl);
        registry.add("DB_USERNAME", MYSQL::getUsername);
        registry.add("DB_PASSWORD", MYSQL::getPassword);
    }

    @Autowired
    private PgTransactionStore transactionStore;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void 기동하면_MySQL_원장을_사용하고_테이블이_생성된다() {
        assertThat(transactionStore).isInstanceOf(JdbcPgTransactionStore.class);
        Integer tables = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM information_schema.tables WHERE table_name = 'mock_pg_transaction'",
            Integer.class);
        assertThat(tables).isEqualTo(1);
    }
}
