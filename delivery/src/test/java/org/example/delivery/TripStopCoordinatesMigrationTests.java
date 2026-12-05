package org.example.delivery;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TripStopCoordinatesMigrationTests {
    @Test
    void upgradesAnExistingV22StopWithoutCoordinates() {
        var details = new TestcontainersConfiguration().mysqlConnectionDetails();
        var db = new DriverManagerDataSource(details.getJdbcUrl(), details.getUsername(), details.getPassword());
        Flyway.configure().dataSource(db).target("22").load().migrate();
        var jdbc = JdbcClient.create(db);
        jdbc.sql("""
                INSERT INTO org_unit (id, code, name, kind, timezone)
                VALUES (1, 'V23', 'V23 test', 'NETWORK', 'Asia/Shanghai')
                """).update();
        jdbc.sql("""
                INSERT INTO worker_profile (id, unit_id, worker_no, kind, display_name)
                VALUES (1, 1, 'COUR-1', 'NETWORK_COURIER', 'Courier')
                """).update();
        jdbc.sql("""
                INSERT INTO duty_shift (id, unit_id, service_date, code, starts_at, ends_at)
                VALUES (1, 1, '2026-12-05', 'V23', '2026-12-05 08:00:00', '2026-12-05 17:00:00')
                """).update();
        jdbc.sql("""
                INSERT INTO delivery_trip (id, origin_unit_id, worker_id, shift_id, opened_at, route_version)
                VALUES (1, 1, 1, 1, '2026-12-05 09:00:00', 1)
                """).update();
        jdbc.sql("""
                INSERT INTO trip_stop (trip_id, route_version, stop_no, display_name, confirmed_at, multi_parcel)
                VALUES (1, 1, 1, 'Legacy stop', '2026-12-05 09:01:00', FALSE)
                """).update();

        Flyway.configure().dataSource(db).load().migrate();
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version = '23' AND success = 1")
                .query(Integer.class).single());
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM trip_stop WHERE trip_id = 1 AND route_version = 1 AND stop_no = 1
                    AND state = 'PENDING' AND longitude IS NULL AND latitude IS NULL
                """).query(Integer.class).single());
    }
}
