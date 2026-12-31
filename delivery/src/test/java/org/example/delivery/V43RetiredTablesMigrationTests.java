package org.example.delivery;

import java.util.List;

import javax.sql.DataSource;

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

class V43RetiredTablesMigrationTests {
    private static final List<String> RETIRED_TABLES =
            List.of("area_grid_rule", "recipient_account", "recipient_login_challenge");

    @Test
    void migratesFreshDatabaseWithoutRetiredTables() {
        var db = isolatedDatabase();
        var flyway = Flyway.configure().dataSource(db).load();
        flyway.migrate();
        flyway.validate();

        var jdbc = JdbcClient.create(db);
        assertEquals(List.of(), retiredTables(jdbc));
        assertEquals(1, successfulV43(jdbc));
    }

    @Test
    void upgradesV42WithEmptyRetiredTablesAndPreservesOperationalHistory() {
        var db = isolatedDatabase();
        var jdbc = JdbcClient.create(db);
        Flyway.configure().dataSource(db).target("42").load().migrate();
        assertEquals(RETIRED_TABLES, retiredTables(jdbc));
        seedNetwork(jdbc);
        jdbc.sql("""
                INSERT INTO parcel(id, network_id, waybill_no, stage, holder_kind, holder_unit_id, grid_code, created_at, updated_at)
                VALUES(1, 1, '0000123', 'IN_STATION', 'NETWORK', 1, 'legacy-grid', CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6))
                """).update();
        jdbc.sql("""
                INSERT INTO operation_receipt(id, actor_type, actor_id, command, operation_key, request_hash,
                                              result, committed_at)
                VALUES(1, 'EMPLOYEE', 1, 'INBOUND_SCAN', 'legacy-key', UNHEX(REPEAT('ab',32)),
                       JSON_OBJECT('status','RECEIVED'), CURRENT_TIMESTAMP(6))
                """).update();
        jdbc.sql("""
                INSERT INTO parcel_event(id, parcel_id, event_type, actor_employee_id, actor_unit_id,
                                         operation_receipt_id, occurred_at, details)
                VALUES(1, 1, 'INBOUND_RECEIVED', 1, 1, 1, CURRENT_TIMESTAMP(6), JSON_OBJECT())
                """).update();

        var flyway = Flyway.configure().dataSource(db).target("43").load();
        flyway.migrate();
        flyway.validate();

        assertEquals(List.of(), retiredTables(jdbc));
        assertEquals(1, successfulV43(jdbc));
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM parcel p JOIN parcel_event e ON e.parcel_id=p.id
                JOIN operation_receipt o ON o.id=e.operation_receipt_id
                WHERE p.waybill_no='0000123' AND p.holder_unit_id=1 AND p.stage='IN_STATION'
                  AND p.grid_code='legacy-grid' AND o.operation_key='legacy-key'
                  AND o.request_hash=UNHEX(REPEAT('ab',32)) AND e.event_type='INBOUND_RECEIVED'
                  AND JSON_UNQUOTE(JSON_EXTRACT(o.result,'$.status'))='RECEIVED'
                """).query(Integer.class).single());
    }

    @ParameterizedTest
    @ValueSource(strings = {"area_grid_rule", "recipient_account", "recipient_login_challenge"})
    void refusesNonemptyRetiredTableBeforeAnyPersistentDdl(String table) {
        var db = isolatedDatabase();
        var jdbc = JdbcClient.create(db);
        Flyway.configure().dataSource(db).target("42").load().migrate();
        seedNetwork(jdbc);
        switch (table) {
            case "area_grid_rule" -> jdbc.sql("""
                    INSERT INTO area_grid_rule(network_id, grid_code, area_id, updated_by)
                    VALUES(1, 'synthetic-grid', 1, 1)
                    """).update();
            case "recipient_account" -> jdbc.sql("""
                    INSERT INTO recipient_account(normalized_phone) VALUES('+8610000000000')
                    """).update();
            case "recipient_login_challenge" -> jdbc.sql("""
                    INSERT INTO recipient_login_challenge(phone_key, challenge_id, code_hash, issued_at, expires_at)
                    VALUES(REPEAT('1',64), '00000000-0000-0000-0000-000000000001', 'fixture',
                           CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6) + INTERVAL 1 MINUTE)
                    """).update();
            default -> throw new AssertionError(table);
        }

        var failure = assertThrows(FlywayException.class, () -> Flyway.configure().dataSource(db).load().migrate());

        assertTrue(failure.getMessage().contains("ck_v43_" + table + "_empty"), failure::getMessage);
        assertEquals(RETIRED_TABLES, retiredTables(jdbc));
        // Only check row counts, never return any recipient/OTP payload.
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM " + table).query(Integer.class).single());
        assertEquals(0, successfulV43(jdbc));
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM delivery_area WHERE id=1").query(Integer.class).single());
    }

    private static DataSource isolatedDatabase() {
        var details = new TestcontainersConfiguration().mysqlConnectionDetails();
        return new DriverManagerDataSource(details.getJdbcUrl(), details.getUsername(), details.getPassword());
    }

    private static List<String> retiredTables(JdbcClient jdbc) {
        return jdbc.sql("""
                SELECT table_name FROM information_schema.tables WHERE table_schema=DATABASE()
                  AND table_name IN ('area_grid_rule','recipient_account','recipient_login_challenge')
                ORDER BY table_name
                """).query(String.class).list();
    }

    private static int successfulV43(JdbcClient jdbc) {
        return jdbc.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version='43' AND success=1")
                .query(Integer.class).single();
    }

    private static void seedNetwork(JdbcClient jdbc) {
        jdbc.sql("""
                INSERT INTO org_unit(id, code, name, kind, timezone)
                VALUES(1, 'V43', 'V43 test', 'NETWORK', 'Asia/Shanghai')
                """).update();
        jdbc.sql("INSERT INTO delivery_area(id, network_id, code, name) VALUES(1, 1, 'A', 'Area A')").update();
        jdbc.sql("""
                INSERT INTO employee_account(id, unit_id, login_name, password_hash, role_code)
                VALUES(1, 1, 'v43-dispatcher', 'fake-test-hash', 'NETWORK_DISPATCHER')
                """).update();
    }
}
