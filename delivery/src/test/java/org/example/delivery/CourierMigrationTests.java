package org.example.delivery;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("identity-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.target=13.1", "delivery.demo.temporary-password=Demo-Temporary-001"
})
class CourierMigrationTests {
    @Autowired DataSource dataSource;
    @Autowired JdbcClient jdbc;

    @Test
    void upgradesFromV13_1WithExistingParcelsAndAuthorizationsWithoutUsingV14() {
        jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, stage, holder_kind, holder_unit_id, created_at, updated_at)
                SELECT id, '0000150001', 'IN_STATION', 'NETWORK', id, '2026-11-25 08:00:00', '2026-11-25 08:00:00'
                FROM org_unit WHERE code = 'JIANGAN-DEMO'
                """).update();

        Flyway.configure().dataSource(dataSource).load().migrate();

        assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version = '14'")
                .query(Integer.class).single());
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version = '15' AND success = 1")
                .query(Integer.class).single());
        assertNull(jdbc.sql("SELECT holder_worker_id FROM parcel WHERE waybill_no = '0000150001'")
                .query().singleRow().get("holder_worker_id"));
        assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM delivery_trip").query(Integer.class).single());
        assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM trip_parcel").query(Integer.class).single());
        assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM custody_handover").query(Integer.class).single());
    }
}
