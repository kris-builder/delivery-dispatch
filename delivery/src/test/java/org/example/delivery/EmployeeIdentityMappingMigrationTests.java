package org.example.delivery;

import java.util.List;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.*;

class EmployeeIdentityMappingMigrationTests {
    @Test
    void emptyUpgradeCreatesOnlyAdditiveIdentityTable() {
        var db = isolatedDatabase();
        migrate(db, "48");
        var jdbc = JdbcClient.create(db);
        assertEquals(1, count(jdbc, "SELECT COUNT(*) FROM flyway_schema_history WHERE version='48' AND success=1"));
        assertEquals(3, count(jdbc, """
                SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()
                   AND table_name IN ('employee','employee_account','worker_profile')
                """));
        assertEquals(0, count(jdbc, "SELECT COUNT(*) FROM employee"));
    }

    @Test
    void mapsExplicitBindingsAcrossCollidedIdDomainsAndPreservesEverySourceField() {
        var db = isolatedDatabase();
        migrate(db, "45");
        var jdbc = JdbcClient.create(db);
        seedUnits(jdbc);
        jdbc.sql("""
                INSERT INTO worker_profile(id,unit_id,worker_no,kind,display_name,active) VALUES
                (7,1,'W7','NETWORK_COURIER','CourierSeven',TRUE),
                (8,1,'W8','NETWORK_COURIER','CourierEight',FALSE),
                (22,1,'DR','TRANSFER_DRIVER','HistoricalDriver',TRUE),
                (99,3,'SC','PICKUP_STATION_COURIER','HistoricalStationCourier',TRUE),
                (110,1,'W110','NETWORK_COURIER','NoLoginCourier',TRUE),
                (120,1,'W120','NETWORK_COURIER','DisabledLoginCourier',TRUE),
                (130,1,'DR2','TRANSFER_DRIVER','NoLoginDriver',FALSE),
                (140,2,'W110','NETWORK_COURIER','OtherNetworkCourier',TRUE)
                """).update();
        jdbc.sql("""
                INSERT INTO employee_account
                    (id,unit_id,worker_id,login_name,password_hash,role_code,status,must_change_password,session_version)
                VALUES
                (7,1,8,'acct-7','fixture-A','NETWORK_COURIER','ACTIVE',FALSE,5),
                (10,1,7,'acct-10','fixture-B','NETWORK_COURIER','ACTIVE',TRUE,2),
                (11,1,120,'disabled','fixture-C','NETWORK_COURIER','DISABLED',TRUE,8),
                (30,1,22,'old-driver','fixture-D','NETWORK_TRANSFER_DRIVER','DISABLED',FALSE,3),
                (40,3,99,'old-station','fixture-E','PICKUP_STATION_COURIER','ACTIVE',FALSE,4),
                (100,1,NULL,'dispatch','fixture-F','NETWORK_DISPATCHER','ACTIVE',FALSE,0),
                (150,2,NULL,'other-op','fixture-G','NETWORK_OPERATOR','ACTIVE',FALSE,9)
                """).update();

        migrate(db, "48");

        assertEquals(10, count(jdbc, "SELECT COUNT(*) FROM employee"));
        assertEquals(7, count(jdbc, "SELECT COUNT(*) FROM employee_account"));
        assertEquals(8, count(jdbc, "SELECT COUNT(*) FROM worker_profile"));
        assertEquals(7, count(jdbc, """
                SELECT COUNT(*) FROM employee e JOIN employee_account a ON a.id=e.legacy_account_id
                WHERE e.id=a.id AND e.unit_id=a.unit_id AND BINARY e.role_code=BINARY a.role_code
                  AND e.legacy_worker_id<=>a.worker_id AND BINARY e.login_name=BINARY a.login_name
                  AND BINARY e.password_hash=BINARY a.password_hash AND e.login_status=a.status
                  AND e.must_change_password=a.must_change_password AND e.session_version=a.session_version
                """));
        assertEquals(8, count(jdbc, """
                SELECT COUNT(*) FROM employee e JOIN worker_profile w ON w.id=e.legacy_worker_id
                WHERE e.unit_id=w.unit_id AND BINARY e.employee_no=BINARY w.worker_no
                  AND BINARY e.display_name=BINARY w.display_name AND e.employment_active=w.active
                  AND e.legacy_worker_kind=w.kind
                """));
        assertEquals(List.of(8L, 7L), jdbc.sql("""
                SELECT legacy_worker_id FROM employee WHERE id IN(7,10) ORDER BY id
                """).query(Long.class).list());
        assertEquals(List.of(151L,152L,153L), jdbc.sql("""
                SELECT id FROM employee WHERE legacy_account_id IS NULL ORDER BY legacy_worker_id
                """).query(Long.class).list());
        assertEquals(3, count(jdbc, """
                SELECT COUNT(*) FROM employee WHERE legacy_account_id IS NULL AND login_status='NO_LOGIN'
                  AND login_name IS NULL AND password_hash IS NULL AND must_change_password IS NULL
                  AND session_version IS NULL
                """));
        assertEquals(2, count(jdbc, """
                SELECT COUNT(*) FROM employee WHERE id IN(100,150)
                  AND legacy_worker_id IS NULL AND employee_no IS NULL AND display_name IS NULL
                  AND employment_active IS NULL
                """));
        assertEquals(1, count(jdbc, """
                SELECT COUNT(*) FROM employee WHERE id=7 AND login_status='ACTIVE' AND employment_active=FALSE
                """));
        assertEquals(1, count(jdbc, """
                SELECT COUNT(*) FROM employee WHERE id=11 AND login_status='DISABLED' AND employment_active=TRUE
                """));
        assertEquals(1, count(jdbc, """
                SELECT COUNT(*) FROM employee WHERE id=30 AND role_code='NETWORK_TRANSFER_DRIVER'
                  AND legacy_worker_kind='TRANSFER_DRIVER' AND login_status='DISABLED'
                """));
        assertEquals(1, count(jdbc, """
                SELECT COUNT(*) FROM employee WHERE id=40 AND role_code='PICKUP_STATION_COURIER'
                  AND login_status='ACTIVE' AND unit_id=3 AND network_id=1
                """));
        assertEquals(1, count(jdbc, """
                SELECT COUNT(*) FROM employee WHERE id=152 AND role_code='NETWORK_TRANSFER_DRIVER'
                  AND legacy_worker_kind='TRANSFER_DRIVER' AND login_status='NO_LOGIN' AND employment_active=FALSE
                """));
        assertEquals(1, count(jdbc, """
                SELECT COUNT(*) FROM employee WHERE id=153 AND network_id=2 AND unit_id=2 AND employee_no='W110'
                """));
        assertEquals(0, count(jdbc, """
                SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE()
                  AND referenced_table_name='employee'
                """));
        assertThrows(RuntimeException.class, () -> jdbc.sql("""
                INSERT INTO employee(network_id,unit_id,role_code,login_status,legacy_worker_id,
                    legacy_worker_kind,employee_no,display_name,employment_active)
                VALUES(1,1,'NETWORK_COURIER','NO_LOGIN',7,'NETWORK_COURIER','Duplicate','Dup',TRUE)
                """).update());
        assertThrows(RuntimeException.class, () -> jdbc.sql("""
                INSERT INTO employee(network_id,unit_id,role_code,login_name,login_status)
                 VALUES(1,1,'NETWORK_OPERATOR','no-login-credentials','NO_LOGIN')
                """).update());
    }

    @Test
    void reservesOldWorkerDomainEvenWhenAllProfilesHaveAccounts() {
        var db = isolatedDatabase();
        migrate(db, "45");
        var jdbc = JdbcClient.create(db);
        seedUnits(jdbc);
        jdbc.sql("""
                INSERT INTO worker_profile(id,unit_id,worker_no,kind,display_name)
                VALUES (900,1,'H','NETWORK_COURIER','HighAlias')
                """).update();
        jdbc.sql("""
                INSERT INTO employee_account(id,unit_id,worker_id,login_name,password_hash,role_code)
                VALUES (1,1,900,'high-alias','fixture','NETWORK_COURIER')
                """).update();
        migrate(db, "48");
        assertEquals(901L, jdbc.sql("""
                SELECT AUTO_INCREMENT FROM information_schema.tables
                 WHERE table_schema=DATABASE() AND table_name='employee'
                """).query(Long.class).single());
    }

    @ParameterizedTest
    @ValueSource(strings={"cross-unit-binding","role-mismatch","bad-network"})
    void badLegacyDataBlocksBeforeDdlWithoutTouchingSource(String mismatch) {
        var db = isolatedDatabase();
        migrate(db, "45");
        var jdbc = JdbcClient.create(db);
        seedUnits(jdbc);
        jdbc.sql("""
                INSERT INTO worker_profile (id,unit_id,worker_no,kind,display_name)
                VALUES (5,1,'H','NETWORK_COURIER','Fixture')
                """).update();
        switch (mismatch) {
            case "cross-unit-binding" -> jdbc.sql("""
                    INSERT INTO employee_account(id,unit_id,worker_id,login_name,password_hash,role_code)
                    VALUES (5,2,5,'bad','fixture-not-logged','NETWORK_COURIER')
                    """).update();
            case "role-mismatch" -> jdbc.sql("""
                    INSERT INTO employee_account(id,unit_id,worker_id,login_name,password_hash,role_code)
                    VALUES (5,1,5,'bad','fixture-not-logged','NETWORK_TRANSFER_DRIVER')
                    """).update();
            case "bad-network" -> {
                jdbc.sql("UPDATE org_unit SET parent_id=3 WHERE id=1").update();
                jdbc.sql("""
                        INSERT INTO employee_account(id,unit_id,worker_id,login_name,password_hash,role_code)
                        VALUES (5,1,5,'bad','fixture-not-logged','NETWORK_COURIER')
                        """).update();
            }
            default -> fail("Missing case");
        }
        var error = assertThrows(FlywayException.class, () -> migrate(db, "48"));
        String messages = "";
        for (Throwable cause=error;cause!=null;cause=cause.getCause()) messages += cause.getMessage();
        assertTrue(messages.contains("V48 blocked before DDL"));
        assertFalse(messages.contains("fixture-not-logged"));
        assertEquals(0,count(jdbc,"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='employee'"));
        assertEquals(1,count(jdbc,"SELECT COUNT(*) FROM worker_profile WHERE id=5"));
        assertEquals(1,count(jdbc,"SELECT COUNT(*) FROM employee_account WHERE id=5 AND worker_id=5 AND password_hash='fixture-not-logged'"));
    }

    private static void seedUnits(JdbcClient jdbc) {
        jdbc.sql("""
                INSERT INTO org_unit(id,kind,parent_id,code,name,timezone) VALUES
                (1,'NETWORK',NULL,'N1','Network1','Asia/Shanghai'),
                (2,'NETWORK',NULL,'N2','Network2','Asia/Shanghai'),
                (3,'PICKUP_STATION',1,'S1','Station1','Asia/Shanghai')
                """).update();
    }

    private static int count(JdbcClient jdbc,String sql) {
        return jdbc.sql(sql).query(Integer.class).single();
    }

    private static void migrate(DriverManagerDataSource db,String version) {
        Flyway.configure().dataSource(db).target(version).load().migrate();
    }

    private static DriverManagerDataSource isolatedDatabase() {
        var details = new TestcontainersConfiguration().mysqlConnectionDetails();
        return new DriverManagerDataSource(details.getJdbcUrl(),details.getUsername(),details.getPassword());
    }
}
