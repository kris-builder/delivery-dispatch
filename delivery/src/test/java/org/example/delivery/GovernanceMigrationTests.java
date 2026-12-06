package org.example.delivery;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class GovernanceMigrationTests {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void migratesFreshAndV26Databases(boolean upgrade) {
        var details = new TestcontainersConfiguration().mysqlConnectionDetails();
        var db = new DriverManagerDataSource(details.getJdbcUrl(), details.getUsername(), details.getPassword());
        var jdbc = JdbcClient.create(db);
        if (upgrade) {
            Flyway.configure().dataSource(db).target("26").load().migrate();
            jdbc.sql("""
                    INSERT INTO org_unit (id, code, name, kind, timezone)
                    VALUES (1, 'S7', 'S7 upgrade', 'NETWORK', 'Asia/Shanghai')
                    """).update();
            jdbc.sql("""
                    INSERT INTO outbox_event (network_id, waybill_no, event_type, topic, sharding_key,
                        deliver_after, payload_json, created_at)
                    VALUES (1, '00070001', 'PARCEL_INBOUND_RECEIVED', 'fulfillment-events', '00070001',
                        NOW(), JSON_OBJECT(), NOW())
                    """).update();
        }
        Flyway.configure().dataSource(db).load().migrate();
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version = '27' AND success = 1")
                .query(Integer.class).single());
        assertEquals(2, jdbc.sql("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE() AND column_name = 'trace_id'
                  AND table_name IN ('parcel_event', 'outbox_event')
                  AND is_nullable = 'YES' AND character_maximum_length = 64
                """).query(Integer.class).single());
        if (upgrade) {
            assertEquals(1, jdbc.sql("""
                    SELECT COUNT(*) FROM outbox_event
                    WHERE waybill_no = '00070001' AND status = 'PENDING' AND trace_id IS NULL
                    """).query(Integer.class).single());
        }
        assertEquals(2, jdbc.sql("""
                SELECT COUNT(*) FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND column_name = 'trace_id'
                  AND index_name IN ('ix_parcel_event_trace_id', 'ix_outbox_event_trace_id')
                """).query(Integer.class).single());
    }
}
