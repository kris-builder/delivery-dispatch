package org.example.delivery;

import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.*;

class V46FixedOwnerMergeMigrationTests {
    @Test
    void createsCurrentSchemaInEmptyDatabaseAndKeepsAreaWithoutOwner() {
        var db = isolatedDatabase();
        var flyway = Flyway.configure().dataSource(db).target("46").load();
        flyway.migrate();
        flyway.validate();
        var jdbc = JdbcClient.create(db);
        assertMergedSchema(jdbc);
        assertEquals(32,count(jdbc,"""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_type='BASE TABLE'
                  AND table_name<>'flyway_schema_history'
                """));
        seed(jdbc);
        assertEquals(3, count(jdbc, """
                SELECT COUNT(*) FROM delivery_area
                WHERE fixed_worker_id IS NULL AND fixed_owner_updated_at IS NULL
                """));
    }

    @Test
    void preservesEveryOwnerAndComparisonTokenIncludingInactiveSettings() {
        var db = isolatedDatabase();
        var jdbc = JdbcClient.create(db);
        Flyway.configure().dataSource(db).target("45").load().migrate();
        seed(jdbc);
        jdbc.sql("""
                INSERT INTO area_duty(area_id,worker_id,updated_at)
                VALUES (11,101,'2026-12-31 15:09:00.123456'), (12,102,'2026-11-24 08:00:00.654321')
                """).update();
        var prior = jdbc.sql("""
                SELECT area_id,worker_id,updated_at FROM area_duty ORDER BY area_id
                """).query((row,i) -> new Duty(row.getLong(1),row.getLong(2),
                        row.getObject(3,LocalDateTime.class))).list();
        var flyway = Flyway.configure().dataSource(db).target("46").load();
        flyway.migrate();
        assertMergedSchema(jdbc);
        assertEquals(prior, jdbc.sql("""
                SELECT id,fixed_worker_id,fixed_owner_updated_at FROM delivery_area
                WHERE fixed_worker_id IS NOT NULL ORDER BY id
                """).query((row,i) -> new Duty(row.getLong(1), row.getLong(2),
                        row.getObject(3,LocalDateTime.class))).list());
        assertEquals(1, count(jdbc, """
                SELECT COUNT(*) FROM delivery_area WHERE id=13
                  AND fixed_worker_id IS NULL AND fixed_owner_updated_at IS NULL
                """));
        assertEquals(1, count(jdbc, "SELECT COUNT(*) FROM delivery_area WHERE id=12 AND active=FALSE"));
        assertEquals(1, count(jdbc, "SELECT COUNT(*) FROM worker_profile WHERE id=102 AND active=FALSE"));
        assertEquals(0, flyway.migrate().migrationsExecuted);
        flyway.validate();

        var wrongNetwork = assertThrows(DataAccessException.class, () -> jdbc.sql("""
                UPDATE delivery_area SET fixed_worker_id=201,fixed_owner_updated_at=NOW(6) WHERE id=11
                """).update());
        assertEquals(1452, assertInstanceOf(SQLException.class,wrongNetwork.getMostSpecificCause()).getErrorCode(),
                "The same-network foreign key rejects a foreign worker");
        var incompletePair = assertThrows(DataAccessException.class, () -> jdbc.sql("""
                UPDATE delivery_area SET fixed_owner_updated_at=NULL WHERE id=11
                """).update());
        assertEquals(3819, assertInstanceOf(SQLException.class,incompletePair.getMostSpecificCause()).getErrorCode(),
                "Owner and concurrency token are an inseparable pair");
    }

    @ParameterizedTest
    @ValueSource(ints = {103,201})
    void refusesForeignOrNonCourierLegacyOwnerWithoutChangingSchemaOrSource(int worker) {
        var db = isolatedDatabase();
        var jdbc = JdbcClient.create(db);
        Flyway.configure().dataSource(db).target("45").load().migrate();
        seed(jdbc);
        jdbc.sql("""
                INSERT INTO area_duty(area_id,worker_id,updated_at)
                VALUES (11,:worker,'2026-12-31 15:09:00.123456')
                """).param("worker",worker).update();

        var failure = assertThrows(FlywayException.class, () -> Flyway.configure().dataSource(db).target("46").load().migrate());
        assertTrue(failure.getMessage().contains("No V46 DDL executed"), failure::getMessage);
        assertEquals(1, count(jdbc, """
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_name='area_duty'
                """));
        assertEquals(worker, jdbc.sql("SELECT worker_id FROM area_duty WHERE area_id=11").query(Integer.class).single());
        assertEquals(LocalDateTime.of(2026,12,31,15,9,0,123456000), jdbc.sql("""
                SELECT updated_at FROM area_duty WHERE area_id=11
                """).query(LocalDateTime.class).single());
        assertEquals(List.of(), ownerColumns(jdbc));
        assertEquals(0, count(jdbc, """
                SELECT COUNT(*) FROM information_schema.statistics
                WHERE table_schema=DATABASE() AND table_name='worker_profile' AND index_name='uq_worker_profile_unit_id'
                """));
        assertEquals(0, count(jdbc, "SELECT COUNT(*) FROM flyway_schema_history WHERE version='46' AND success=1"));
    }

    @Test
    void refusesPartialTargetWithExistingDataWithoutOverwritingEitherOwner() {
        var db = isolatedDatabase();
        var jdbc = JdbcClient.create(db);
        Flyway.configure().dataSource(db).target("45").load().migrate();
        seed(jdbc);
        jdbc.sql("""
                INSERT INTO area_duty(area_id,worker_id,updated_at)
                VALUES (11,102,'2026-12-31 15:09:00.123456')
                """).update();
        jdbc.sql("ALTER TABLE delivery_area ADD COLUMN fixed_worker_id BIGINT NULL").update();
        jdbc.sql("UPDATE delivery_area SET fixed_worker_id=101 WHERE id=11").update();

        var failure = assertThrows(FlywayException.class, () -> Flyway.configure()
                .dataSource(db).target("46").load().migrate());
        assertTrue(failure.getMessage().contains("not a clean V45"),failure::getMessage);
        assertEquals(102,jdbc.sql("SELECT worker_id FROM area_duty WHERE area_id=11").query(Integer.class).single());
        assertEquals(101,jdbc.sql("SELECT fixed_worker_id FROM delivery_area WHERE id=11").query(Integer.class).single());
        assertEquals(List.of("fixed_worker_id"),ownerColumns(jdbc));
        assertEquals(0,count(jdbc,"SELECT COUNT(*) FROM flyway_schema_history WHERE version='46' AND success=1"));
    }

    private static void assertMergedSchema(JdbcClient jdbc) {
        assertEquals(1, count(jdbc, "SELECT COUNT(*) FROM flyway_schema_history WHERE version='46' AND success=1"));
        assertEquals(0, count(jdbc, """
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_name='area_duty'
                """));
        assertEquals(List.of("fixed_owner_updated_at","fixed_worker_id"), ownerColumns(jdbc));
    }

    private static List<String> ownerColumns(JdbcClient jdbc) {
        return jdbc.sql("""
                SELECT column_name FROM information_schema.columns
                WHERE table_schema=DATABASE() AND table_name='delivery_area'
                  AND column_name IN ('fixed_owner_updated_at','fixed_worker_id')
                ORDER BY column_name
                """).query(String.class).list();
    }

    private static int count(JdbcClient jdbc,String query) {
        return jdbc.sql(query).query(Integer.class).single();
    }

    private static void seed(JdbcClient jdbc) {
        jdbc.sql("""
                INSERT INTO org_unit(id,code,name,kind,timezone)
                VALUES (1,'V46-A','S1A A','NETWORK','Asia/Shanghai'), (2,'V46-B','S1A B','NETWORK','Asia/Shanghai')
                """).update();
        jdbc.sql("""
                INSERT INTO worker_profile(id,unit_id,worker_no,kind,display_name,active)
                VALUES (101,1,'A-1','NETWORK_COURIER','Courier A1',TRUE),
                       (102,1,'A-2','NETWORK_COURIER','Courier A2',FALSE),
                       (103,1,'A-3','TRANSFER_DRIVER','Historical Driver',FALSE),
                       (201,2,'B-1','NETWORK_COURIER','Courier B1',TRUE)
                """).update();
        jdbc.sql("""
                INSERT INTO delivery_area(id,network_id,code,name,active)
                VALUES (11,1,'FIXED','Current area',TRUE), (12,1,'INACTIVE','Historic area',FALSE),
                       (13,2,'UNASSIGNED','Unassigned area',TRUE)
                """).update();
    }

    private static DataSource isolatedDatabase() {
        var c = new TestcontainersConfiguration().mysqlConnectionDetails();
        return new DriverManagerDataSource(c.getJdbcUrl(), c.getUsername(), c.getPassword());
    }

    private record Duty(long area,long worker,LocalDateTime updatedAt) {}
}
