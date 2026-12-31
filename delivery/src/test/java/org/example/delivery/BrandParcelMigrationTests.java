package org.example.delivery;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BrandParcelMigrationTests {
    @Test
    void migratesAnEmptyDatabaseThroughV20() {
        var db = isolatedDatabase();
        Flyway.configure().dataSource(db).target("20").load().migrate();
        assertV20(JdbcClient.create(db));
    }

    @Test
    void upgradesV19WithAnExistingCaseSensitiveWaybill() {
        var db = isolatedDatabase();
        var jdbc = JdbcClient.create(db);
        Flyway.configure().dataSource(db).target("19").load().migrate();
        jdbc.sql("""
                INSERT INTO org_unit (id, code, name, kind, timezone)
                VALUES (100, 'V20', 'V20 test', 'NETWORK', 'Asia/Shanghai')
                """).update();
        jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, stage, holder_kind, holder_unit_id, version, created_at, updated_at)
                VALUES (100, '000V20a', 'IN_STATION', 'NETWORK', 100, 3, CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6))
                """).update();

        Flyway.configure().dataSource(db).target("20").load().migrate();
        assertV20(jdbc);
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM parcel WHERE waybill_no = '000V20a' AND stage = 'IN_STATION'
                  AND holder_unit_id = 100 AND version = 3 AND brand_code IS NULL AND grid_code IS NULL
                """).query(Integer.class).single());
        assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM parcel WHERE waybill_no = '000V20A'")
                .query(Integer.class).single());
    }

    private static DriverManagerDataSource isolatedDatabase() {
        var details = new TestcontainersConfiguration().mysqlConnectionDetails();
        return new DriverManagerDataSource(details.getJdbcUrl(), details.getUsername(), details.getPassword());
    }

    private static void assertV20(JdbcClient jdbc) {
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version = '20' AND success = 1")
                .query(Integer.class).single());
        assertEquals(2, jdbc.sql("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'parcel' AND column_name IN ('brand_code', 'grid_code')
                  AND column_type = 'varchar(32)' AND is_nullable = 'YES'
                """).query(Integer.class).single());
    }
}
