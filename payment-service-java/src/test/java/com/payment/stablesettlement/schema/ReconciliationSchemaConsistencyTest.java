package com.payment.stablesettlement.schema;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * reconciliation_result 는 대사 배치가 쓰고 결제 서비스의 운영 API 가 읽는다.
 * 어느 쪽이 먼저 기동해도 같은 테이블이 만들어지도록 두 schema 파일의 정의가 같아야 한다.
 */
class ReconciliationSchemaConsistencyTest {

    private static final Path PAYMENT_SCHEMA = Path.of("src/main/resources/schema.sql");
    private static final Path BATCH_SCHEMA =
            Path.of("../reconciliation-batch/src/main/resources/schema-reconciliation.sql");

    @Test
    @DisplayName("reconciliation_result 정의가 결제 서비스와 대사 배치에서 같다")
    void reconciliationResultDefinitionsMatch() throws IOException {
        assertThat(tableDefinition(PAYMENT_SCHEMA, "reconciliation_result"))
                .isEqualTo(tableDefinition(BATCH_SCHEMA, "reconciliation_result"));
    }

    private static String tableDefinition(Path file, String table) throws IOException {
        String sql = Files.readString(file);
        Matcher matcher = Pattern.compile(
                "CREATE TABLE IF NOT EXISTS " + table + " \\((.*?)\\);", Pattern.DOTALL).matcher(sql);
        assertThat(matcher.find()).as("%s in %s", table, file).isTrue();
        return matcher.group(1).replaceAll("\\s+", " ").trim();
    }
}
