package org.example.delivery;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SettlementMigrationTests {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void installsV26(boolean upgrade) {
        var details = new TestcontainersConfiguration().mysqlConnectionDetails();
        var db = new DriverManagerDataSource(details.getJdbcUrl(), details.getUsername(), details.getPassword());
        var jdbc = JdbcClient.create(db);
        if (upgrade) {
            Flyway.configure().dataSource(db).target("24").load().migrate();
            jdbc.sql("""
                    INSERT INTO org_unit (id, code, name, kind, timezone)
                    VALUES (1, 'S6', 'Settlement migration fixture', 'NETWORK', 'Asia/Shanghai')
                    """).update();
        }
        Flyway.configure().dataSource(db).target("48").load().migrate();
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version = '26' AND success = 1")
                .query(Integer.class).single());
        if (upgrade) {
            assertEquals("S6", jdbc.sql("SELECT code FROM org_unit WHERE id = 1").query(String.class).single());
        }
        assertEquals(2, jdbc.sql("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name IN ('settlement_ledger', 'settlement_reconcile_diff')
                  AND column_name = 'waybill_no' AND collation_name = 'utf8mb4_0900_bin'
                """).query(Integer.class).single());
        jdbc.sql("""
                INSERT INTO org_unit (id, code, name, kind, timezone)
                VALUES (2, 'CHECK', 'Check fixture', 'NETWORK', 'Asia/Shanghai')
                """).update();
        jdbc.sql("""
                INSERT INTO worker_profile (id, unit_id, worker_no, kind, display_name)
                VALUES (2, 2, 'CHECK', 'NETWORK_COURIER', 'Check courier')
                """).update();
        jdbc.sql("""
                INSERT INTO parcel (id, network_id, waybill_no, created_at, updated_at)
                VALUES (2, 2, '00Check', NOW(6), NOW(6))
                """).update();
        assertInvalidAmount(jdbc, "DELIVERY_FEE", "-1.00");
        assertInvalidAmount(jdbc, "PENALTY_DEDUCTION", "1.00");
        assertInvalidAmount(jdbc, "APPEAL_REVERSAL", "0.00");
    }

    private void assertInvalidAmount(JdbcClient jdbc, String type, String amount) {
        var exception = assertThrows(UncategorizedSQLException.class, () -> jdbc.sql("""
                INSERT INTO settlement_ledger (network_id, parcel_id, waybill_no, account_id,
                    biz_type, amount, business_date, created_at)
                VALUES (2, 2, '00Check', 2, :type, :amount, CURRENT_DATE, NOW(6))
                """).param("type", type).param("amount", new java.math.BigDecimal(amount)).update());
        assertEquals(3819, exception.getSQLException().getErrorCode());
    }
}
