package org.example.delivery;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PickupPointCoordinatesMigrationTests {
    @Test
    void acceptsEmptyInstallAndUpgradesV23PickupPointsWithoutCoordinates() {
        assertMigration(false);
        assertMigration(true);
    }

    private void assertMigration(boolean legacy) {
        var details = new TestcontainersConfiguration().mysqlConnectionDetails();
        var db = new DriverManagerDataSource(details.getJdbcUrl(), details.getUsername(), details.getPassword());
        if (legacy) {
            Flyway.configure().dataSource(db).target("23").load().migrate();
            insertPoint(JdbcClient.create(db));
        }
        Flyway.configure().dataSource(db).target("24").load().migrate();
        var jdbc = JdbcClient.create(db);
        if (!legacy) {
            insertPoint(jdbc);
        }
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version = '24' AND success = 1")
                .query(Integer.class).single());
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM pickup_point WHERE id = 1
                  AND longitude IS NULL AND latitude IS NULL AND fence_radius_meters IS NULL
                """).query(Integer.class).single());

        for (String invalid : new String[]{"longitude = 181", "latitude = -91", "fence_radius_meters = 0"}) {
            var error = assertThrows(UncategorizedSQLException.class,
                    () -> jdbc.sql("UPDATE pickup_point SET " + invalid + " WHERE id = 1").update());
            assertEquals(3819, error.getSQLException().getErrorCode());
        }
    }

    private void insertPoint(JdbcClient jdbc) {
        jdbc.sql("""
                INSERT INTO org_unit (id, code, name, kind, timezone)
                VALUES (1, 'V24', 'V24 test', 'NETWORK', 'Asia/Shanghai')
                """).update();
        jdbc.sql("INSERT INTO delivery_area (id, network_id, code, name) VALUES (1, 1, 'V24', 'Test area')").update();
        jdbc.sql("""
                INSERT INTO pickup_point (id, network_id, area_id, kind, name, address)
                VALUES (1, 1, 1, 'PICKUP_STATION', 'Test point', 'Test address')
                """).update();
    }
}
