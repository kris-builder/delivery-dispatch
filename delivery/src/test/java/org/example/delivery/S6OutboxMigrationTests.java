package org.example.delivery;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class S6OutboxMigrationTests {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void verifiesHistoricalV25LayoutForFreshAndV24Databases(boolean upgrade) {
        var details = new TestcontainersConfiguration().mysqlConnectionDetails();
        var db = new DriverManagerDataSource(details.getJdbcUrl(), details.getUsername(), details.getPassword());
        var jdbc = JdbcClient.create(db);
        if (upgrade) {
            Flyway.configure().dataSource(db).target("24").load().migrate();
            jdbc.sql("""
                    INSERT INTO org_unit (id, code, name, kind, timezone)
                    VALUES (1, 'V24', 'V24 test', 'NETWORK', 'Asia/Shanghai')
                    """).update();
        }
        Flyway.configure().dataSource(db).target("25").load().migrate();
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version = '25' AND success = 1")
                .query(Integer.class).single());
        assertEquals(3, jdbc.sql("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE() AND column_name = 'waybill_no'
                  AND table_name IN ('outbox_event', 'mq_consume_dedup', 'notify_record')
                  AND collation_name = 'utf8mb4_0900_bin'
                """).query(Integer.class).single());
        if (upgrade) {
            assertEquals("V24", jdbc.sql("SELECT code FROM org_unit WHERE id = 1").query(String.class).single());
        }
    }
}
