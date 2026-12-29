package org.example.delivery;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * V39 出勤精简：在职默认在岗，只登记请假与片区当日替班。
 * 验证已有 V38 库升级到 V39 后：旧 ON_LEAVE 班次成员按业务日转为单日请假，
 * 保全 shift_member.updated_by 到 courier_leave.created_by，同人同日去重；
 * 新增 courier_leave/area_substitute 表。空库直达 V39 收敛到同一终态。
 */
class V38ToV39UpgradeTests {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void convertsLegacyLeaveAndPreservesTraceability(boolean upgrade) {
        var details = new TestcontainersConfiguration().mysqlConnectionDetails();
        var db = new DriverManagerDataSource(details.getJdbcUrl(), details.getUsername(), details.getPassword());
        var jdbc = JdbcClient.create(db);
        if (upgrade) {
            Flyway.configure().dataSource(db).target("38").load().migrate();
            insertBase(jdbc);
            // 旧库：同一人同日两条 ON_LEAVE 班次成员（不同班次），updated_by 可追溯。
            jdbc.sql("""
                    INSERT INTO duty_shift (id, unit_id, service_date, code, starts_at, ends_at) VALUES
                      (1, 1, '2026-11-25', 'MORNING', '2026-11-25 00:00:00', '2026-11-25 04:00:00'),
                      (2, 1, '2026-11-25', 'AFTERNOON', '2026-11-25 06:00:00', '2026-11-25 10:00:00')
                    """).update();
            jdbc.sql("""
                    INSERT INTO shift_member (shift_id, worker_id, duty_status, updated_by, version) VALUES
                      (1, 1, 'ON_LEAVE', 1, 0), (2, 1, 'ON_LEAVE', 1, 0)
                    """).update();
        }
        Flyway.configure().dataSource(db).target("39").load().migrate();
        if (!upgrade) {
            insertBase(jdbc);
            jdbc.sql("""
                    INSERT INTO courier_leave (unit_id, worker_id, start_date, end_date, reason, status, created_by, created_at)
                    VALUES (1, 1, '2026-11-25', '2026-11-25', '历史班次请假转换', 'ACTIVE', 1, NOW(6))
                    """).update();
        }
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version = '39' AND success = 1")
                .query(Integer.class).single());
        // 同人同日两条旧请假去重为一条，保全 updated_by。
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM courier_leave WHERE worker_id = 1 AND status = 'ACTIVE'
                  AND start_date = '2026-11-25' AND end_date = '2026-11-25' AND created_by = 1
                """).query(Integer.class).single());
        // 新表存在且替班按片区业务日唯一。
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE()
                  AND table_name = 'area_substitute'
                """).query(Integer.class).single());
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema = DATABASE()
                  AND table_name = 'area_substitute' AND constraint_name = 'uq_area_substitute_day'
                """).query(Integer.class).single());
    }

    private static void insertBase(JdbcClient jdbc) {
        jdbc.sql("""
                INSERT INTO org_unit (id, code, name, kind, timezone)
                VALUES (1, 'V39', 'V39 upgrade network', 'NETWORK', 'Asia/Shanghai')
                """).update();
        jdbc.sql("""
                INSERT INTO worker_profile (id, unit_id, worker_no, kind, display_name)
                VALUES (1, 1, 'v39-courier', 'NETWORK_COURIER', 'V39 courier')
                """).update();
        jdbc.sql("""
                INSERT INTO employee_account (id, unit_id, worker_id, login_name, password_hash, role_code)
                VALUES (1, 1, NULL, 'v39-dispatcher', 'fixture-hash', 'NETWORK_DISPATCHER')
                """).update();
    }
}