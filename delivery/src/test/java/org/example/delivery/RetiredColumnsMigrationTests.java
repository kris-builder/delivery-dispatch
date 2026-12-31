package org.example.delivery;

import java.util.List;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RetiredColumnsMigrationTests {
    private static final String RETIRED = """
            ((table_name='parcel' AND column_name='grid_code')
                OR (table_name='pickup_point' AND column_name IN ('longitude','latitude','fence_radius_meters'))
                OR (table_name='delivery_attempt' AND column_name='trip_parcel_id')
                OR (table_name='parcel_authorization' AND column_name IN ('shift_id','release_id','auto_operation_id')))
            """;

    @Test
    void v44EmptySchemaDoesNotContainRetiredColumns() {
        var db = isolatedDatabase();
        Flyway.configure().dataSource(db).target("44").load().migrate();
        assertV44(JdbcClient.create(db));
    }

    @Test
    void upgradesV42WithStationAuthorizationAndKeepsBusinessFacts() {
        var db = isolatedDatabase();
        Flyway.configure().dataSource(db).target("42").load().migrate();
        var jdbc = JdbcClient.create(db);
        seed(jdbc);
        stationAuthorization(jdbc);
        Flyway.configure().dataSource(db).target("44").load().migrate();

        assertV44(jdbc);
        assertEquals(1, count(jdbc, """
                SELECT COUNT(*) FROM parcel_authorization a JOIN transfer_item i ON i.id=a.transfer_item_id
                WHERE a.kind='STATION_TRANSFER' AND a.status='ACTIVE' AND a.unit_id=1 AND a.target_unit_id=2
                  AND a.parcel_id=1 AND i.parcel_id=1 AND a.version=5 AND a.valid_until IS NOT NULL
                  AND a.earliest_pickup_date IS NOT NULL
                """));
        assertEquals(1, count(jdbc, "SELECT COUNT(*) FROM pickup_point WHERE id=1 AND active AND site_unit_id=2"));
        assertEquals(1, count(jdbc, "SELECT COUNT(*) FROM parcel WHERE id=1 AND brand_code='SF' AND stage='IN_STATION'"));
        assertEquals(1, count(jdbc, "SELECT COUNT(*) FROM delivery_attempt WHERE id=1 AND agreement_id=1 AND event_id=1"));
        assertEquals(1, count(jdbc, "SELECT COUNT(*) FROM delivery_result WHERE id=1 AND attempt_id=1 AND event_id=2"));

        // The replaced source check still rejects incomplete station authorizations and active old HOME authorizations.
        assertThrows(RuntimeException.class, () -> jdbc.sql("""
                UPDATE parcel_authorization SET target_unit_id=NULL WHERE parcel_id=1
                """).update());
        assertThrows(RuntimeException.class, () -> jdbc.sql("""
                INSERT INTO parcel_authorization(parcel_id,kind,status,unit_id,authorized_worker_id,valid_until)
                VALUES(2,'HOME_PICKUP','ACTIVE',1,1,NOW(6))
                """).update());
    }

    @Test
    void anyNonemptyRetiredColumnsBlockAllV44DdlAndKeepExactHistoricalValues() {
        var db = isolatedDatabase();
        Flyway.configure().dataSource(db).target("42").load().migrate();
        var jdbc = JdbcClient.create(db);
        seed(jdbc);
        stationAuthorization(jdbc);
        jdbc.sql("UPDATE parcel SET grid_code='historical-grid' WHERE id=3").update();
        jdbc.sql("UPDATE pickup_point SET longitude=114.3,latitude=30.6,fence_radius_meters=45 WHERE id=1").update();
        jdbc.sql("UPDATE delivery_attempt SET trip_parcel_id=123 WHERE id=1").update();
        // The old source constraint requires shift plus exactly one of release and auto-operation.
        jdbc.sql("""
                INSERT INTO parcel_authorization
                    (parcel_id,kind,status,unit_id,authorized_worker_id,shift_id,release_id,auto_operation_id,valid_until)
                VALUES
                    (2,'HOME_PICKUP','USED',1,1,456,789,NULL,NOW(6)),
                    (3,'HOME_PICKUP','REVOKED',1,1,457,NULL,1,NOW(6))
                """).update();

        var failure = assertThrows(FlywayException.class, () -> Flyway.configure().dataSource(db).target("44").load().migrate());
        String messages = "";
        for (Throwable cause=failure; cause!=null; cause=cause.getCause()) {
            messages += cause.getMessage() + "\n";
        }
        assertTrue(messages.contains("No V44 DDL executed"));
        for (String candidate : List.of("parcel.grid_code", "pickup_point.longitude", "pickup_point.latitude",
                "pickup_point.fence_radius_meters", "delivery_attempt.trip_parcel_id", "parcel_authorization.shift_id",
                "parcel_authorization.release_id", "parcel_authorization.auto_operation_id")) {
            assertTrue(messages.contains(candidate), candidate);
        }
        assertEquals(8, retiredCount(jdbc));
        assertEquals(0, count(jdbc, "SELECT COUNT(*) FROM flyway_schema_history WHERE version='44' AND success=1"));
        assertEquals(1, count(jdbc, "SELECT COUNT(*) FROM parcel WHERE id=3 AND grid_code='historical-grid'"));
        assertEquals(1, count(jdbc, "SELECT COUNT(*) FROM pickup_point WHERE id=1 AND longitude=114.3 AND latitude=30.6 AND fence_radius_meters=45"));
        assertEquals(1, count(jdbc, "SELECT COUNT(*) FROM delivery_attempt WHERE id=1 AND trip_parcel_id=123"));
        assertEquals(1, count(jdbc, "SELECT COUNT(*) FROM parcel_authorization WHERE parcel_id=2 AND shift_id=456 AND release_id=789 AND status='USED'"));
        assertEquals(1, count(jdbc, "SELECT COUNT(*) FROM parcel_authorization WHERE parcel_id=3 AND shift_id=457 AND auto_operation_id=1 AND status='REVOKED'"));
    }

    private static void assertV44(JdbcClient jdbc) {
        assertEquals(1, count(jdbc, "SELECT COUNT(*) FROM flyway_schema_history WHERE version='44' AND success=1"));
        assertEquals(0, retiredCount(jdbc));
        assertEquals(4, count(jdbc, """
                SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                    AND table_name='parcel_authorization'
                    AND column_name IN ('authorized_worker_id','valid_until','earliest_pickup_date','transfer_item_id')
                """));
        assertEquals(1, count(jdbc, """
                SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                    AND table_name='delivery_result' AND column_name='attempt_id'
                """));
    }

    private static int retiredCount(JdbcClient jdbc) {
        return count(jdbc, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND " + RETIRED);
    }

    private static int count(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql).query(Integer.class).single();
    }

    private static DriverManagerDataSource isolatedDatabase() {
        var details = new TestcontainersConfiguration().mysqlConnectionDetails();
        return new DriverManagerDataSource(details.getJdbcUrl(), details.getUsername(), details.getPassword());
    }

    private static void seed(JdbcClient jdbc) {
        jdbc.sql("""
                INSERT INTO org_unit(id,kind,parent_id,code,name,timezone)
                VALUES(1,'NETWORK',NULL,'V44N','Network','Asia/Shanghai'),
                      (2,'PICKUP_STATION',1,'V44S','Station','Asia/Shanghai')
                """).update();
        jdbc.sql("INSERT INTO worker_profile(id,unit_id,worker_no,kind,display_name) VALUES(1,1,'C','NETWORK_COURIER','Courier')").update();
        jdbc.sql("""
                INSERT INTO employee_account(id,unit_id,login_name,password_hash,role_code)
                VALUES(1,1,'v44-dispatcher','fixture','NETWORK_DISPATCHER')
                """).update();
        jdbc.sql("INSERT INTO delivery_area(id,network_id,code,name) VALUES(1,1,'V44','Area')").update();
        jdbc.sql("""
                INSERT INTO pickup_point(id,network_id,site_unit_id,area_id,kind,name,address)
                VALUES(1,1,2,1,'PICKUP_STATION','Point','Address')
                """).update();
        jdbc.sql("""
                INSERT INTO parcel(id,network_id,waybill_no,brand_code,stage,holder_kind,holder_unit_id,created_at,updated_at)
                VALUES(1,1,'000V44S','SF','IN_STATION','NETWORK',1,NOW(6),NOW(6)),
                      (2,1,'000V44A',NULL,'EXPECTED',NULL,NULL,NOW(6),NOW(6)),
                      (3,1,'000V44B',NULL,'EXPECTED',NULL,NULL,NOW(6),NOW(6))
                """).update();
        jdbc.sql("""
                INSERT INTO operation_receipt(id,actor_type,actor_id,command,operation_key,request_hash)
                VALUES(1,'EMPLOYEE',1,'TEST','v44-fixture',UNHEX(REPEAT('00',32)))
                """).update();
        jdbc.sql("""
                INSERT INTO parcel_event(id,parcel_id,event_type,actor_employee_id,actor_unit_id,operation_receipt_id,occurred_at,details)
                VALUES(1,2,'DELIVERY_FAILED',1,1,1,NOW(6),JSON_OBJECT()),
                      (2,2,'DELIVERED_TO_RECIPIENT',1,1,1,NOW(6),JSON_OBJECT())
                """).update();
        jdbc.sql("""
                INSERT INTO delivery_agreement(id,parcel_id,method,home_address,confirmation_source,confirmed_at)
                VALUES(1,2,'HOME','Fixture address','SYNTHETIC',NOW(6))
                """).update();
        jdbc.sql("""
                INSERT INTO delivery_attempt(id,parcel_id,agreement_id,attempt_key,attempt_no,attempted_at,result_code,counts_as_attempt,event_id)
                VALUES(1,2,1,'v44-attempt',1,NOW(6),'FAILED',TRUE,1)
                """).update();
        jdbc.sql("""
                INSERT INTO delivery_result(id,parcel_id,attempt_id,event_id,kind,completed_at)
                VALUES(1,2,1,2,'DELIVERED_TO_RECIPIENT',NOW(6))
                """).update();
    }

    private static void stationAuthorization(JdbcClient jdbc) {
        jdbc.sql("""
                INSERT INTO transfer_batch(id,network_id,target_unit_id,batch_no,status,published_by,published_at)
                VALUES(1,1,2,'V44-B','PUBLISHED',1,NOW(6))
                """).update();
        jdbc.sql("INSERT INTO transfer_item(id,batch_id,parcel_id) VALUES(1,1,1)").update();
        jdbc.sql("""
                INSERT INTO parcel_authorization
                    (parcel_id,kind,status,unit_id,target_unit_id,transfer_item_id,valid_until,earliest_pickup_date,version)
                VALUES(1,'STATION_TRANSFER','ACTIVE',1,2,1,DATE_ADD(NOW(6),INTERVAL 1 DAY),CURRENT_DATE,5)
                """).update();
    }
}
