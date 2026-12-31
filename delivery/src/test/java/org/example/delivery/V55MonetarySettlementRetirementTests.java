package org.example.delivery;

import java.util.List;
import java.util.Set;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class V55MonetarySettlementRetirementTests {
    private static final Set<String> ACTIVE_TABLES = Set.of(
            "org_unit", "employee", "delivery_area", "area_rule", "courier_leave", "area_substitute",
            "inbound_batch", "inbound_expected", "inbound_receipt", "parcel", "parcel_event",
            "custody_handover", "operation_receipt", "delivery_action", "delivery_proof",
            "transfer_batch", "transfer_item", "issue_case", "issue_action", "outbox_event", "mq_consume_dedup");

    @Test
    void freshLatestHasExactlyTwentyOneActiveTables() {
        var db = db();
        migrateLatest(db);
        var j = JdbcClient.create(db);
        assertCutover(j);
        migrateLatest(db);
        assertCutover(j);
        assertEquals(0, count(j, """
                SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()
                  AND table_name LIKE 'archive%settlement%'
                """));
    }

    @Test
    void emptyV54SettlementUpgradesWithoutChangingOperationalEvidence() {
        var db = v54();
        var j = JdbcClient.create(db);
        seedOperationalFacts(j);
        var snapshot = facts(j);
        assertEquals(7, snapshot.size());
        assertEquals(2, count(j, retiredTables()));

        migrateLatest(db);

        assertCutover(j);
        assertEquals(snapshot, facts(j));
    }

    @ParameterizedTest
    @ValueSource(strings = {"settlement_ledger", "settlement_reconcile_diff"})
    void eachNonemptyTableStopsBeforeAnyDrop(String table) {
        var db = v54();
        var j = JdbcClient.create(db);
        seedOperationalFacts(j);
        if ("settlement_ledger".equals(table)) {
            j.sql("""
                    INSERT INTO settlement_ledger
                        (id,network_id,parcel_id,waybill_no,beneficiary_employee_id,biz_type,amount,business_date,
                         operator_employee_id,source_event_id,created_at)
                    VALUES (30,1,1,'00V55',11,'DELIVERY_FEE',1.23,'2026-12-31',11,2,NOW(6))
                    """).update();
        } else {
            j.sql("""
                    INSERT INTO settlement_reconcile_diff
                        (id,network_id,parcel_id,waybill_no,beneficiary_employee_id,business_date,diff_type,
                         expected_amount,actual_amount,detected_at)
                    VALUES (30,1,1,'00V55',11,'2026-12-31','MISSING_DELIVERY_FEE',1.23,0,NOW(6))
                    """).update();
        }

        assertRefusal(db, "nonempty monetary history in " + table);

        assertEquals(2, count(j, retiredTables()));
        assertEquals(1, count(j, "SELECT COUNT(*) FROM " + table + " WHERE id=30"));
        var amount = "settlement_ledger".equals(table) ? "amount" : "expected_amount";
        assertEquals("1.23", j.sql("SELECT CAST(" + amount + " AS CHAR) FROM " + table + " WHERE id=30")
                .query(String.class).single());
    }

    @Test
    void bothNonemptyTablesStopBeforeEitherDropAndKeepTheirLink() {
        var db = v54();
        var j = JdbcClient.create(db);
        seedOperationalFacts(j);
        j.sql("""
                INSERT INTO settlement_ledger
                    (id,network_id,parcel_id,waybill_no,beneficiary_employee_id,biz_type,amount,business_date,
                     operator_employee_id,source_event_id,created_at)
                VALUES (30,1,1,'00V55',11,'RECONCILE_COMPENSATION',1.23,'2026-12-31',11,2,
                    '2026-12-31 16:00:00.123456')
                """).update();
        j.sql("""
                INSERT INTO settlement_reconcile_diff
                    (id,network_id,parcel_id,waybill_no,beneficiary_employee_id,business_date,diff_type,
                     expected_amount,actual_amount,status,compensated_ledger_id,detected_at,resolved_at)
                VALUES (31,1,1,'00V55',11,'2026-12-31','MISSING_DELIVERY_FEE',1.23,0,'COMPENSATED',30,
                    '2026-12-31 15:59:00.111222','2026-12-31 16:00:00.123456')
                """).update();

        assertRefusal(db, "nonempty monetary history in settlement_reconcile_diff, settlement_ledger");

        assertEquals(2, count(j, retiredTables()));
        assertEquals(1, count(j, "SELECT COUNT(*) FROM settlement_ledger"));
        assertEquals(1, count(j, "SELECT COUNT(*) FROM settlement_reconcile_diff"));
        assertEquals(1, count(j, """
                SELECT COUNT(*) FROM settlement_ledger WHERE id=30 AND network_id=1 AND parcel_id=1
                  AND waybill_no='00V55' AND beneficiary_employee_id=11 AND biz_type='RECONCILE_COMPENSATION'
                  AND amount=1.23 AND business_date='2026-12-31' AND operator_employee_id=11
                  AND source_event_id=2 AND created_at='2026-12-31 16:00:00.123456'
                """));
        assertEquals(1, count(j, """
                SELECT COUNT(*) FROM settlement_reconcile_diff WHERE id=31 AND network_id=1 AND parcel_id=1
                  AND waybill_no='00V55' AND beneficiary_employee_id=11 AND business_date='2026-12-31'
                  AND diff_type='MISSING_DELIVERY_FEE' AND expected_amount=1.23 AND actual_amount=0
                  AND status='COMPENSATED' AND compensated_ledger_id=30
                  AND detected_at='2026-12-31 15:59:00.111222' AND resolved_at='2026-12-31 16:00:00.123456'
                """));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "DROP TABLE settlement_reconcile_diff",
        "ALTER TABLE settlement_ledger ADD COLUMN external_reference VARCHAR(32)"
    })
    void refusesMissingOrDriftedSourceWithoutDroppingTheRemainingTables(String drift) {
        var db = v54();
        var j = JdbcClient.create(db);
        j.sql(drift).update();
        var before = count(j, retiredTables());

        assertRefusal(db, "not the expected V54 settlement schema");

        assertEquals(before, count(j, retiredTables()));
        assertEquals(1, count(j, """
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_name='settlement_ledger'
                """));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        """
        CREATE TABLE retained_finance_dependency (
            id BIGINT PRIMARY KEY, ledger_id BIGINT,
            FOREIGN KEY (ledger_id) REFERENCES settlement_ledger(id)
        ) ENGINE=InnoDB
        """,
        "CREATE VIEW retained_finance_dependency AS SELECT id FROM settlement_reconcile_diff"
    })
    void refusesUnexpectedDependencyBeforeDroppingEitherTable(String dependency) {
        var db = v54();
        var j = JdbcClient.create(db);
        j.sql(dependency).update();

        assertRefusal(db, "unexpected settlement dependencies");

        assertEquals(2, count(j, retiredTables()));
        assertEquals(0, count(j, "SELECT COUNT(*) FROM retained_finance_dependency"));
    }

    private static void assertCutover(JdbcClient j) {
        var actual = j.sql("""
                SELECT table_name FROM information_schema.tables WHERE table_schema=DATABASE()
                  AND table_type='BASE TABLE' AND table_name NOT IN ('flyway_schema_history','archive_v45_mock_notifications')
                """).query(String.class).set();
        assertEquals(ACTIVE_TABLES, actual);
        assertEquals(1, count(j, "SELECT COUNT(*) FROM flyway_schema_history WHERE version='55' AND success=1"));
    }

    private static String retiredTables() {
        return """
                SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()
                  AND table_name IN ('settlement_ledger','settlement_reconcile_diff')
                """;
    }

    private static void seedOperationalFacts(JdbcClient j) {
        for (var sql : List.of(
            """
            INSERT INTO org_unit(id,kind,parent_id,code,name,timezone)
            VALUES (1,'NETWORK',NULL,'V55-N','V55 fixture','Asia/Shanghai')
            """,
            """
            INSERT INTO employee(id,network_id,unit_id,role_code,login_name,password_hash,login_status,
                must_change_password,session_version)
            VALUES (11,1,1,'NETWORK_OPERATOR','v55worker','fixture','ACTIVE',FALSE,0)
            """,
            """
            INSERT INTO parcel(id,network_id,waybill_no,stage,holder_kind,holder_unit_id,created_at,updated_at)
            VALUES (1,1,'00V55','IN_STATION','NETWORK',1,'2026-12-31 09:00:00.111222','2026-12-31 09:00:00.111222')
            """,
            """
            INSERT INTO operation_receipt(id,actor_type,actor_id,command,operation_key,request_hash,result,committed_at)
            VALUES (1,'EMPLOYEE',11,'INBOUND_RECEIPT','V55-replay',UNHEX(REPEAT('ab',32)),
                JSON_OBJECT('parcelId','1'),'2026-12-31 09:00:00.111222')
            """,
            """
            INSERT INTO parcel_event(id,parcel_id,event_type,actor_employee_id,actor_unit_id,operation_receipt_id,
                occurred_at,details)
            VALUES (2,1,'INBOUND_RECEIVED',11,1,1,'2026-12-31 09:00:00.111222',JSON_OBJECT('source','fixture'))
            """,
            """
            INSERT INTO outbox_event(id,network_id,parcel_id,waybill_no,event_type,topic,sharding_key,delay_seconds,
                deliver_after,payload_json,status,created_at)
            VALUES (3,1,1,'00V55','RETENTION_CHECK_6H','retention-checks','00V55',21600,
                '2026-12-31 15:00:00.111222',JSON_OBJECT('sourceEventId','2'),'PENDING','2026-12-31 09:00:00.111222')
            """,
            """
            INSERT INTO mq_consume_dedup(id,biz_key,consumer_group,topic,waybill_no,consume_status,payload_json,
                created_at,updated_at)
            VALUES (4,'fixture-v55','retention','retention-checks','00V55','DONE',JSON_OBJECT('sourceEventId','2'),
                '2026-12-31 15:00:00.111222','2026-12-31 15:00:00.111222')
            """,
            """
            INSERT INTO issue_case(id,network_id,category,kind,status,reported_parcel_id,linked_parcel_id,
                discovered_phase,discovered_unit_id,handling_unit_id,discovered_at)
            VALUES (5,1,'RETENTION','RETENTION_6H_UNASSIGNED','OPEN',1,1,'DELAY_ALERT',1,1,'2026-12-31 15:00:00.111222')
            """,
            """
            INSERT INTO issue_action(id,network_id,issue_id,action_type,acted_at,reason,details)
            VALUES (6,1,5,'RETENTION_ALERT','2026-12-31 15:00:00.111222','fixture retaining evidence',
                JSON_OBJECT('sourceEventId','2'))
            """
        )) {
            assertEquals(1, j.sql(sql).update());
        }
    }

    private static List<String> facts(JdbcClient j) {
        // Keep columns from each table in a separate result set. Their source
        // collations differ (notably binary waybill numbers vs general text).
        // Stable Java sorting avoids a cross-table SQL UNION collation choice.
        return List.of(
                "SELECT CONCAT_WS(':','parcel',id,waybill_no,stage,holder_kind,holder_unit_id,updated_at) FROM parcel",
                "SELECT CONCAT_WS(':','event',id,parcel_id,event_type,actor_employee_id,operation_receipt_id,occurred_at,details) FROM parcel_event",
                "SELECT CONCAT_WS(':','operation',id,operation_key,HEX(request_hash),result,committed_at) FROM operation_receipt",
                "SELECT CONCAT_WS(':','outbox',id,event_type,topic,deliver_after,payload_json,status) FROM outbox_event",
                "SELECT CONCAT_WS(':','dedup',id,biz_key,consume_status,payload_json,updated_at) FROM mq_consume_dedup",
                "SELECT CONCAT_WS(':','issue',id,category,kind,status,reported_parcel_id,discovered_at) FROM issue_case",
                "SELECT CONCAT_WS(':','action',id,issue_id,action_type,acted_at,reason,details) FROM issue_action"
        ).stream().flatMap(sql -> j.sql(sql).query(String.class).list().stream()).sorted().toList();
    }

    private static void assertRefusal(DriverManagerDataSource db, String expectedReason) {
        var failure = assertThrows(FlywayException.class, () -> migrateLatest(db));
        var messages = new StringBuilder();
        for (Throwable t = failure; t != null; t = t.getCause()) {
            messages.append(t.getMessage()).append('\n');
        }
        assertTrue(messages.toString().contains(expectedReason), messages.toString());
        assertTrue(messages.toString().contains("No V55 retirement DDL executed"), messages.toString());
        assertEquals(0, count(JdbcClient.create(db),
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version='55' AND success=1"));
    }

    private static DriverManagerDataSource v54() {
        var db = db();
        Flyway.configure().dataSource(db).target("54").load().migrate();
        return db;
    }

    private static DriverManagerDataSource db() {
        var details = new TestcontainersConfiguration().mysqlConnectionDetails();
        return new DriverManagerDataSource(details.getJdbcUrl(), details.getUsername(), details.getPassword());
    }

    private static void migrateLatest(DriverManagerDataSource db) {
        Flyway.configure().dataSource(db).load().migrate();
    }

    private static int count(JdbcClient j, String sql) {
        return j.sql(sql).query(Integer.class).single();
    }
}
