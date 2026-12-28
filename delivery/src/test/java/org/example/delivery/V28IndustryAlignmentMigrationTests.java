package org.example.delivery;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class V28IndustryAlignmentMigrationTests {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void migratesFreshAndV27Databases(boolean upgrade) {
        var details = new TestcontainersConfiguration().mysqlConnectionDetails();
        var db = new DriverManagerDataSource(details.getJdbcUrl(), details.getUsername(), details.getPassword());
        var jdbc = JdbcClient.create(db);
        if (upgrade) {
            Flyway.configure().dataSource(db).target("27").load().migrate();
            insertExistingParcel(jdbc);
        }
        // 钉到 V28：后续 V37 已移除时间窗/放门口/联系偏好三列，本测试只验证 V28 当时的迁移效果。
        Flyway.configure().dataSource(db).target("28").load().migrate();
        if (!upgrade) {
            insertExistingParcel(jdbc);
        }
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version = '28' AND success = 1")
                .query(Integer.class).single());
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM parcel WHERE waybill_no = '000V28'
                  AND recipient_name IS NULL AND preference_time_window IS NULL
                  AND NOT preference_leave_at_door AND preference_contact_mode IS NULL
                """).query(Integer.class).single());
        assertEquals(3, jdbc.sql("""
                SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                  AND ((table_name='inbound_expected' AND column_name='recipient_name')
                       OR (table_name='delivery_result' AND column_name IN ('pickup_code','proof_url')))
                """).query(Integer.class).single());
        assertEquals("actual_point_id,pickup_code", jdbc.sql("""
                SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
                WHERE table_schema=DATABASE() AND table_name='delivery_result'
                  AND index_name='ix_delivery_result_pickup_code'
                """).query(String.class).single());
        var violation = assertThrows(UncategorizedSQLException.class, () -> jdbc.sql(
                "UPDATE parcel SET preference_contact_mode = 'INVALID' WHERE waybill_no = '000V28'").update());
        assertEquals(3819, violation.getSQLException().getErrorCode());
    }

    private static void insertExistingParcel(JdbcClient jdbc) {
        jdbc.sql("""
                INSERT INTO org_unit (id, code, name, kind, timezone)
                VALUES (1, 'V28', 'V28 migration', 'NETWORK', 'Asia/Shanghai')
                """).update();
        jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, created_at, updated_at)
                VALUES (1, '000V28', NOW(), NOW())
                """).update();
    }
}
