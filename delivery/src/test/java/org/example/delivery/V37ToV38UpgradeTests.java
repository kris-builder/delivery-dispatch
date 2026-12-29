package org.example.delivery;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * V38 移除转运司机：网点直送驿站，在途保管归网点，驿站站长实收才转移。
 * 本测试验证已有 V37 数据库升级到 V38 后：司机持有的在途件转为网点保管且仍可实收，
 * 普通配送员手持件不被误改，授权/异常责任去司机引用，司机列与外键移除，司机账号停用但审计保留，
 * 历史交接、签收凭证与派费仍然正确。空库直达 V38 收敛到同一终态。
 */
class V37ToV38UpgradeTests {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesBusinessDataAcrossDriverRemoval(boolean upgrade) {
        var details = new TestcontainersConfiguration().mysqlConnectionDetails();
        var db = new DriverManagerDataSource(details.getJdbcUrl(), details.getUsername(), details.getPassword());
        var jdbc = JdbcClient.create(db);
        if (upgrade) {
            Flyway.configure().dataSource(db).target("37").load().migrate();
            insertBusinessData(jdbc, true);
        }
        Flyway.configure().dataSource(db).target("38").load().migrate();
        if (!upgrade) {
            insertBusinessData(jdbc, false);
        }
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version = '38' AND success = 1")
                .query(Integer.class).single());
        // 司机持有的在途件转为网点保管，仍在途、仍可被驿站实收。
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM parcel WHERE waybill_no = '000V38T' AND stage = 'IN_TRANSFER'
                  AND holder_kind = 'NETWORK' AND holder_unit_id = 1
                  AND holder_worker_id IS NULL AND holder_point_id IS NULL
                """).query(Integer.class).single());
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM transfer_item WHERE parcel_id = 1
                  AND sent_event_id = 1 AND received_event_id IS NULL AND returned_event_id IS NULL
                """).query(Integer.class).single());
        // 普通配送员手持件不被误改。
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM parcel WHERE waybill_no = '000V38C' AND stage = 'DELIVERING'
                  AND holder_kind = 'WORKER' AND holder_worker_id = 2
                """).query(Integer.class).single());
        // 驿站转运授权不再指向司机，列可空。
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM parcel_authorization WHERE parcel_id = 1
                  AND kind = 'STATION_TRANSFER' AND authorized_worker_id IS NULL
                """).query(Integer.class).single());
        assertEquals("YES", jdbc.sql("""
                SELECT IS_NULLABLE FROM information_schema.columns WHERE table_schema = DATABASE()
                  AND table_name = 'parcel_authorization' AND column_name = 'authorized_worker_id'
                """).query(String.class).single());
        // 异常当前责任去司机引用。
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM parcel_exception WHERE id = 1 AND responsible_worker_id IS NULL
                """).query(Integer.class).single());
        // 司机列与外键移除。
        assertEquals(0, jdbc.sql("""
                SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE()
                  AND table_name = 'transfer_batch' AND column_name = 'driver_id'
                """).query(Integer.class).single());
        assertEquals(0, jdbc.sql("""
                SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema = DATABASE()
                  AND table_name = 'transfer_batch' AND constraint_name = 'fk_transfer_batch_driver'
                """).query(Integer.class).single());
        assertEquals(0, jdbc.sql("""
                SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE()
                  AND table_name = 'transfer_check' AND column_name = 'driver_confirmed_at'
                """).query(Integer.class).single());
        // 司机账号停用、会话失效，但 worker 档案与历史交接保留。
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM employee_account WHERE id = 1 AND role_code = 'NETWORK_TRANSFER_DRIVER'
                  AND status = 'DISABLED' AND session_version = 1
                """).query(Integer.class).single());
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM worker_profile WHERE id = 1 AND kind = 'TRANSFER_DRIVER'")
                .query(Integer.class).single());
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM custody_handover h JOIN parcel_event e ON e.id = h.event_id
                  JOIN parcel p ON p.id = e.parcel_id
                WHERE p.waybill_no = '000V38T' AND h.from_kind = 'NETWORK' AND h.to_kind = 'WORKER' AND h.to_worker_id = 1
                """).query(Integer.class).single());
        // 派费流水保留。
        assertEquals(0, new BigDecimal("4.50").compareTo(jdbc.sql("""
                SELECT amount FROM settlement_ledger WHERE waybill_no = '000V38T' AND biz_type = 'DELIVERY_FEE'
                """).query(BigDecimal.class).single()));
    }

    private static void insertBusinessData(JdbcClient jdbc, boolean legacy) {
        jdbc.sql("""
                INSERT INTO org_unit (id, code, name, kind, timezone) VALUES
                  (1, 'V38', 'V38 upgrade network', 'NETWORK', 'Asia/Shanghai'),
                  (2, 'V38S', 'V38 upgrade station', 'PICKUP_STATION', 'Asia/Shanghai')
                """).update();
        jdbc.sql("""
                INSERT INTO worker_profile (id, unit_id, worker_no, kind, display_name) VALUES
                  (1, 1, 'v38-driver', 'TRANSFER_DRIVER', 'V38 driver'),
                  (2, 1, 'v38-courier', 'NETWORK_COURIER', 'V38 courier')
                """).update();
        jdbc.sql("""
                INSERT INTO employee_account (id, unit_id, worker_id, login_name, password_hash, role_code, status, session_version)
                VALUES (1, 1, 1, 'v38-driver', 'fixture-hash', 'NETWORK_TRANSFER_DRIVER', :status, :session)
                """).param("status", legacy ? "ACTIVE" : "DISABLED").param("session", legacy ? 0 : 1).update();
        jdbc.sql("""
                INSERT INTO employee_account (id, unit_id, worker_id, login_name, password_hash, role_code)
                VALUES (2, 1, 2, 'v38-courier', 'fixture-hash', 'NETWORK_COURIER'),
                       (3, 1, NULL, 'v38-dispatcher', 'fixture-hash', 'NETWORK_DISPATCHER')
                """).update();
        jdbc.sql("""
                INSERT INTO operation_receipt (id, actor_type, actor_id, command, operation_key, request_hash)
                VALUES (1, 'EMPLOYEE', 3, 'TEST', 'v38-upgrade', UNHEX(REPEAT('0', 64)))
                """).update();
        // 在途件：旧库由司机持有，新库直接网点持有。
        jdbc.sql("""
                INSERT INTO parcel (id, network_id, waybill_no, stage, holder_kind, holder_unit_id, holder_worker_id,
                    created_at, updated_at)
                VALUES (1, 1, '000V38T', 'IN_TRANSFER', :kind, 1, :worker, NOW(6), NOW(6))
                """).param("kind", legacy ? "WORKER" : "NETWORK").param("worker", legacy ? 1 : null).update();
        // 普通配送员手持件，升级前后都不应被改动。
        jdbc.sql("""
                INSERT INTO parcel (id, network_id, waybill_no, stage, holder_kind, holder_unit_id, holder_worker_id,
                    preference_home_only, created_at, updated_at)
                VALUES (2, 1, '000V38C', 'DELIVERING', 'WORKER', 1, 2, TRUE, NOW(6), NOW(6))
                """).update();
        jdbc.sql("""
                INSERT INTO parcel_event (id, parcel_id, event_type, actor_employee_id, actor_unit_id,
                    operation_receipt_id, occurred_at, details)
                VALUES (1, 1, 'STATION_TRANSFER_SENT', 3, 1, 1, NOW(6), JSON_OBJECT())
                """).update();
        jdbc.sql("""
                INSERT INTO custody_handover (event_id, from_kind, from_unit_id, to_kind, to_worker_id)
                VALUES (1, 'NETWORK', 1, 'WORKER', 1)
                """).update();
        if (legacy) {
            jdbc.sql("""
                    INSERT INTO transfer_batch (id, network_id, target_unit_id, driver_id, batch_no, status,
                        published_by, published_at, version)
                    VALUES (1, 1, 2, 1, 'V38B', 'PUBLISHED', 3, NOW(6), 1)
                    """).update();
        } else {
            jdbc.sql("""
                    INSERT INTO transfer_batch (id, network_id, target_unit_id, batch_no, status,
                        published_by, published_at, version)
                    VALUES (1, 1, 2, 'V38B', 'PUBLISHED', 3, NOW(6), 1)
                    """).update();
        }
        jdbc.sql("""
                INSERT INTO transfer_item (id, batch_id, parcel_id, sent_event_id)
                VALUES (1, 1, 1, 1)
                """).update();
        jdbc.sql("""
                INSERT INTO parcel_authorization (parcel_id, kind, status, unit_id, authorized_worker_id,
                    target_unit_id, transfer_item_id, version)
                VALUES (1, 'STATION_TRANSFER', 'USED', 1, :worker, 2, 1, 0)
                """).param("worker", legacy ? 1 : null).update();
        jdbc.sql("""
                INSERT INTO parcel_exception (id, network_id, parcel_id, transfer_batch_id, kind, discovered_phase,
                    discovered_unit_id, last_handover_event_id, responsible_unit_id, responsible_worker_id,
                    handling_unit_id, status, discovered_at, version)
                VALUES (1, 1, 1, 1, 'DAMAGED', 'ARRIVAL', 1, 1, 1, :worker, 1, 'OPEN', NOW(6), 0)
                """).param("worker", legacy ? 1 : null).update();
        if (legacy) {
            jdbc.sql("""
                    INSERT INTO transfer_check (id, batch_id, item_id, parcel_id, difference_type, exception_id,
                        operation_receipt_id, checked_by, driver_confirmed_at, checked_at)
                    VALUES (1, 1, 1, 1, 'DAMAGED', 1, 1, 3, NOW(6), NOW(6))
                    """).update();
        } else {
            jdbc.sql("""
                    INSERT INTO transfer_check (id, batch_id, item_id, parcel_id, difference_type, exception_id,
                        operation_receipt_id, checked_by, checked_at)
                    VALUES (1, 1, 1, 1, 'DAMAGED', 1, 1, 3, NOW(6))
                    """).update();
        }
        jdbc.sql("""
                INSERT INTO settlement_ledger (network_id, parcel_id, waybill_no, account_id,
                    biz_type, amount, business_date, created_at)
                VALUES (1, 1, '000V38T', 2, 'DELIVERY_FEE', 4.50, CURRENT_DATE, NOW(6))
                """).update();
    }
}