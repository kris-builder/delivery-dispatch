package org.example.delivery;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * V36 删除 ETA/停靠表、V37 删除无作业侧消费的收件人偏好列均为前向删表/删列，Git 可回退但数据库迁移不能随 Git 自动回退。
 * 本测试验证已有 V35 数据库升级到 V37 后，原有包裹、负责人、交接记录、签收凭证与派费仍然正确，仅死数据被移除。
 */
class V35ToV37UpgradeTests {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesBusinessDataAcrossEtaAndPreferenceRemoval(boolean upgrade) {
        var details = new TestcontainersConfiguration().mysqlConnectionDetails();
        var db = new DriverManagerDataSource(details.getJdbcUrl(), details.getUsername(), details.getPassword());
        var jdbc = JdbcClient.create(db);
        if (upgrade) {
            Flyway.configure().dataSource(db).target("35").load().migrate();
            insertBusinessData(jdbc, true);
        }
        Flyway.configure().dataSource(db).target("37").load().migrate();
        if (!upgrade) {
            insertBusinessData(jdbc, false);
        }
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version = '37' AND success = 1")
                .query(Integer.class).single());
        // 包裹与负责人、必须上门偏好保留。
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM parcel WHERE waybill_no = '000V35'
                  AND holder_kind = 'WORKER' AND holder_worker_id = 1 AND stage = 'DELIVERED' AND preference_home_only
                """).query(Integer.class).single());
        // 三项死偏好列与约束已移除。
        assertEquals(0, jdbc.sql("""
                SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE()
                  AND table_name = 'parcel'
                  AND column_name IN ('preference_time_window', 'preference_leave_at_door', 'preference_contact_mode')
                """).query(Integer.class).single());
        assertEquals(0, jdbc.sql("""
                SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema = DATABASE()
                  AND table_name = 'parcel' AND constraint_name = 'ck_parcel_preference_contact_mode'
                """).query(Integer.class).single());
        // 交接记录保留。
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM custody_handover h
                  JOIN parcel_event e ON e.id = h.event_id JOIN parcel p ON p.id = e.parcel_id
                WHERE p.waybill_no = '000V35' AND h.from_kind = 'NETWORK' AND h.to_kind = 'WORKER' AND h.to_worker_id = 1
                """).query(Integer.class).single());
        // 签收凭证保留。
        assertEquals("https://objects.example.test/proof-v35", jdbc.sql("""
                SELECT dr.proof_url FROM delivery_result dr JOIN parcel p ON p.id = dr.parcel_id
                WHERE p.waybill_no = '000V35'
                """).query(String.class).single());
        // 派费流水保留。
        assertEquals(0, new BigDecimal("4.50").compareTo(jdbc.sql("""
                SELECT amount FROM settlement_ledger WHERE waybill_no = '000V35' AND biz_type = 'DELIVERY_FEE'
                """).query(BigDecimal.class).single()));
        // ETA/停靠三表与 route_version 列已移除。
        assertEquals(0, jdbc.sql("""
                SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE()
                  AND table_name IN ('eta_estimate', 'trip_stop_item', 'trip_stop')
                """).query(Integer.class).single());
        assertEquals(0, jdbc.sql("""
                SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE()
                  AND table_name = 'delivery_trip' AND column_name = 'route_version'
                """).query(Integer.class).single());
    }

    private static void insertBusinessData(JdbcClient jdbc, boolean withPreferences) {
        jdbc.sql("""
                INSERT INTO org_unit (id, code, name, kind, timezone)
                VALUES (1, 'V35', 'V35 upgrade fixture', 'NETWORK', 'Asia/Shanghai')
                """).update();
        jdbc.sql("""
                INSERT INTO worker_profile (id, unit_id, worker_no, kind, display_name)
                VALUES (1, 1, 'V35', 'NETWORK_COURIER', 'V35 courier')
                """).update();
        jdbc.sql("""
                INSERT INTO employee_account (id, unit_id, worker_id, login_name, password_hash, role_code)
                VALUES (1, 1, 1, 'v35-upgrade', 'fixture-hash', 'NETWORK_COURIER')
                """).update();
        jdbc.sql("""
                INSERT INTO operation_receipt (id, actor_type, actor_id, command, operation_key, request_hash)
                VALUES (1, 'EMPLOYEE', 1, 'TEST', 'v35-upgrade', UNHEX(REPEAT('0', 64)))
                """).update();
        if (withPreferences) {
            jdbc.sql("""
                    INSERT INTO parcel (id, network_id, waybill_no, stage, holder_kind, holder_worker_id,
                        preference_home_only, preference_time_window, preference_leave_at_door, preference_contact_mode,
                        created_at, updated_at)
                    VALUES (1, 1, '000V35', 'DELIVERED', 'WORKER', 1, TRUE, '09:00-12:00', TRUE, 'CALL_BEFORE', NOW(6), NOW(6))
                    """).update();
        } else {
            jdbc.sql("""
                    INSERT INTO parcel (id, network_id, waybill_no, stage, holder_kind, holder_worker_id,
                        preference_home_only, created_at, updated_at)
                    VALUES (1, 1, '000V35', 'DELIVERED', 'WORKER', 1, TRUE, NOW(6), NOW(6))
                    """).update();
        }
        jdbc.sql("""
                INSERT INTO parcel_event (id, parcel_id, event_type, actor_employee_id, actor_unit_id,
                    operation_receipt_id, occurred_at, details)
                VALUES (1, 1, 'DELIVERED_TO_RECIPIENT', 1, 1, 1, NOW(6), JSON_OBJECT())
                """).update();
        jdbc.sql("""
                INSERT INTO custody_handover (event_id, from_kind, from_unit_id, to_kind, to_worker_id)
                VALUES (1, 'NETWORK', 1, 'WORKER', 1)
                """).update();
        jdbc.sql("""
                INSERT INTO delivery_result (parcel_id, event_id, kind, destination_snapshot, completed_at, proof_url)
                VALUES (1, 1, 'DELIVERED_TO_RECIPIENT', '合成地址', NOW(6), 'https://objects.example.test/proof-v35')
                """).update();
        jdbc.sql("""
                INSERT INTO settlement_ledger (network_id, parcel_id, waybill_no, account_id,
                    biz_type, amount, business_date, created_at)
                VALUES (1, 1, '000V35', 1, 'DELIVERY_FEE', 4.50, CURRENT_DATE, NOW(6))
                """).update();
    }
}