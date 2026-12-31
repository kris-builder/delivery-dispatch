package org.example.delivery;

import java.time.LocalDateTime;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class V42ToV45MockNotificationMigrationTests {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onlyKeepsAnArchiveWhenTheOldTableContainsRows(boolean upgrade) {
        var details = new TestcontainersConfiguration().mysqlConnectionDetails();
        var db = new DriverManagerDataSource(details.getJdbcUrl(), details.getUsername(), details.getPassword());
        var jdbc = JdbcClient.create(db);
        if (upgrade) {
            Flyway.configure().dataSource(db).target("42").load().migrate();
            seedV42(jdbc);
        }
        Flyway.configure().dataSource(db).target("45").load().migrate();

        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version='45' AND success=1")
                .query(Integer.class).single());
        assertEquals(0, tableCount(jdbc, "notify_record"));
        assertEquals(upgrade ? 1 : 0, tableCount(jdbc, "archive_v45_mock_notifications"));
        assertEquals(1, tableCount(jdbc, "outbox_event"));
        assertEquals(1, tableCount(jdbc, "mq_consume_dedup"));
        if (upgrade) {
            var row = jdbc.sql("SELECT * FROM archive_v45_mock_notifications").query((rs, index) -> {
                assertEquals(8L, rs.getLong("id"));
                assertEquals(1L, rs.getLong("network_id"));
                assertEquals(2L, rs.getLong("parcel_id"));
                assertEquals("000-MOCK", rs.getString("waybill_no"));
                assertEquals("MOCK_SMS", rs.getString("channel"));
                assertEquals("PARCEL_INBOUND_RECEIVED", rs.getString("template_code"));
                assertEquals("138****5678", rs.getString("recipient_target"));
                assertEquals("Synthetic historical notification", rs.getString("content"));
                assertEquals("outbox:7", rs.getString("source_event_key"));
                assertEquals("SENT", rs.getString("status"));
                assertEquals(LocalDateTime.parse("2026-12-31T11:00:00"), rs.getObject("created_at", LocalDateTime.class));
                return rs.getLong("id");
            }).single();
            assertEquals(8L, row.longValue());
            assertEquals(2, jdbc.sql("""
                    SELECT COUNT(*) FROM information_schema.key_column_usage
                    WHERE table_schema=DATABASE() AND table_name='archive_v45_mock_notifications'
                      AND referenced_table_name IN ('org_unit','parcel')
                    """).query(Integer.class).single());
            assertEquals(1, jdbc.sql("""
                    SELECT COUNT(*) FROM information_schema.statistics
                    WHERE table_schema=DATABASE() AND table_name='archive_v45_mock_notifications'
                      AND index_name='uq_notify_source_event' AND non_unique=0 AND column_name='source_event_key'
                    """).query(Integer.class).single());
            assertEquals("SENT", jdbc.sql("SELECT status FROM outbox_event WHERE id=7").query(String.class).single());
            assertEquals("DONE", jdbc.sql("SELECT consume_status FROM mq_consume_dedup WHERE biz_key='outbox:7'")
                    .query(String.class).single());
        }
    }

    private int tableCount(JdbcClient jdbc, String name) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_name=:name
                """).param("name", name).query(Integer.class).single();
    }

    private void seedV42(JdbcClient jdbc) {
        jdbc.sql("INSERT INTO org_unit(id,code,name,kind,timezone) VALUES (1,'MOCK','Migration test','NETWORK','Asia/Shanghai')")
                .update();
        jdbc.sql("""
                INSERT INTO parcel(id,network_id,waybill_no,stage,created_at,updated_at)
                VALUES (2,1,'000-MOCK','IN_STATION','2026-12-31 11:00:00','2026-12-31 11:00:00')
                """).update();
        jdbc.sql("""
                INSERT INTO outbox_event(id,network_id,parcel_id,waybill_no,event_type,topic,sharding_key,
                    deliver_after,payload_json,status,created_at,sent_at)
                VALUES (7,1,2,'000-MOCK','PARCEL_INBOUND_RECEIVED','fulfillment-events','000-MOCK',
                    '2026-12-31 11:00:00',JSON_OBJECT(),'SENT','2026-12-31 11:00:00','2026-12-31 11:00:00')
                """).update();
        jdbc.sql("""
                INSERT INTO mq_consume_dedup(biz_key,consumer_group,topic,waybill_no,consume_status,
                    payload_json,created_at,updated_at,completed_at)
                VALUES ('outbox:7','delivery-projections','fulfillment-events','000-MOCK','DONE',
                    JSON_OBJECT(),'2026-12-31 11:00:00','2026-12-31 11:00:00','2026-12-31 11:00:00')
                """).update();
        jdbc.sql("""
                INSERT INTO notify_record(id,network_id,parcel_id,waybill_no,channel,template_code,
                    recipient_target,content,source_event_key,created_at)
                VALUES (8,1,2,'000-MOCK','MOCK_SMS','PARCEL_INBOUND_RECEIVED','138****5678',
                    'Synthetic historical notification','outbox:7','2026-12-31 11:00:00')
                """).update();
    }
}
