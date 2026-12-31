package org.example.delivery;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.*;

class V47StationConsolidationMigrationTests {
    @Test
    void freshSchemaHasOnlyOneStationEntity() {
        var db = isolatedDatabase();
        Flyway.configure().dataSource(db).target("47").load().migrate();
        var jdbc = JdbcClient.create(db);
        assertEquals(0, count(jdbc,"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='pickup_point'"));
        assertEquals(1, count(jdbc,"SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='org_unit' AND column_name='legacy_point_id'"));
    }

    @Test
    void mapsEveryPointReferenceByOwnerAndPreservesOldPointAliasAndEvidence() {
        var db = isolatedDatabase();
        Flyway.configure().dataSource(db).target("45").load().migrate();
        var jdbc = JdbcClient.create(db);
        seed(jdbc);
        Flyway.configure().dataSource(db).target("47").load().migrate();
        assertEquals(0, count(jdbc,"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='pickup_point'"));
        assertEquals(1, count(jdbc,"""
            SELECT COUNT(*) FROM org_unit WHERE id=2 AND name='Organization' AND business_phone='111'
              AND legacy_point_id=99 AND station_pickup_name='Pickup name' AND station_address='Pickup address'
              AND station_contact_phone='222' AND station_pickup_active AND station_area_id=1
            """));
        assertEquals(1, count(jdbc,"SELECT COUNT(*) FROM org_unit WHERE id=99 AND station_area_id IS NULL AND legacy_point_id IS NULL"));
        assertEquals(1, count(jdbc,"SELECT COUNT(*) FROM delivery_area WHERE id=1 AND contracted_station_id=2"));
        assertEquals(1, count(jdbc,"SELECT COUNT(*) FROM parcel WHERE id=1 AND holder_station_id=2"));
        assertEquals(1, count(jdbc,"SELECT COUNT(*) FROM delivery_agreement WHERE parcel_id=1 AND pickup_station_id=2"));
        assertEquals(1, count(jdbc,"SELECT COUNT(*) FROM custody_handover WHERE event_id=1 AND to_station_id=2"));
        assertEquals(1, count(jdbc,"SELECT COUNT(*) FROM custody_handover WHERE event_id=2 AND from_station_id=2"));
        assertEquals(1, count(jdbc,"SELECT COUNT(*) FROM delivery_result WHERE id=1 AND actual_station_id=2 AND point_name_snapshot='Historic pickup' AND destination_snapshot='Historic address'"));
        assertEquals(1, count(jdbc,"SELECT COUNT(*) FROM parcel_event WHERE id=2 AND JSON_UNQUOTE(JSON_EXTRACT(details,'$.pickupPointId'))='99'"));
        assertEquals(1, count(jdbc,"SELECT COUNT(*) FROM operation_receipt WHERE id=1 AND JSON_UNQUOTE(JSON_EXTRACT(result,'$.pickupPointId'))='99' AND request_hash=UNHEX(REPEAT('aa',32))"));
    }

    @Test
    void multiplePointsIncludingInactiveBlockBeforeAnyStationDdl() {
        var db = isolatedDatabase();
        Flyway.configure().dataSource(db).target("45").load().migrate();
        var jdbc = JdbcClient.create(db);
        seed(jdbc);
        jdbc.sql("""
                INSERT INTO pickup_point(id,network_id,site_unit_id,area_id,kind,name,address,active)
                VALUES(100,1,2,1,'PICKUP_STATION','Other point','Historic location',FALSE)
                """).update();
        assertThrows(FlywayException.class, () -> Flyway.configure().dataSource(db).target("47").load().migrate());
        assertBlocked(jdbc);
        assertEquals(2, count(jdbc,"SELECT COUNT(*) FROM pickup_point"));
    }

    @Test
    void weakOrphanReferenceBlocksBeforeAnyStationDdl() {
        var db = isolatedDatabase();
        Flyway.configure().dataSource(db).target("45").load().migrate();
        var jdbc = JdbcClient.create(db);
        seed(jdbc);
        jdbc.sql("UPDATE delivery_agreement SET pickup_point_id=12345 WHERE parcel_id=1").update();
        assertThrows(FlywayException.class, () -> Flyway.configure().dataSource(db).target("47").load().migrate());
        assertBlocked(jdbc);
        assertEquals(1, count(jdbc,"SELECT COUNT(*) FROM delivery_agreement WHERE pickup_point_id=12345"));
    }

    @Test
    void pointAttachedToForeignNetworkStationBlocksWithoutMutatingLegacyValues() {
        var db = isolatedDatabase();
        Flyway.configure().dataSource(db).target("45").load().migrate();
        var jdbc = JdbcClient.create(db);
        seed(jdbc);
        jdbc.sql("""
                INSERT INTO org_unit(id,kind,parent_id,code,name,timezone)
                VALUES(10,'NETWORK',NULL,'V47FN','Foreign network','Asia/Shanghai'),
                      (11,'PICKUP_STATION',10,'V47FS','Foreign station','Asia/Shanghai')
                """).update();
        jdbc.sql("UPDATE pickup_point SET site_unit_id=11 WHERE id=99").update();
        assertThrows(FlywayException.class, () -> Flyway.configure().dataSource(db).target("47").load().migrate());
        assertBlocked(jdbc);
        assertEquals(1,count(jdbc,"SELECT COUNT(*) FROM pickup_point WHERE id=99 AND network_id=1 AND site_unit_id=11"));
    }

    @Test
    void weakReferenceToRealForeignPointBlocksBeforeDdl() {
        var db = isolatedDatabase();
        Flyway.configure().dataSource(db).target("45").load().migrate();
        var jdbc = JdbcClient.create(db);
        seed(jdbc);
        jdbc.sql("""
                INSERT INTO org_unit(id,kind,parent_id,code,name,timezone)
                VALUES(10,'NETWORK',NULL,'V47WN','Foreign','Asia/Shanghai'),
                      (11,'PICKUP_STATION',10,'V47WS','Foreign station','Asia/Shanghai')
                """).update();
        jdbc.sql("INSERT INTO delivery_area(id,network_id,code,name) VALUES(10,10,'V47WA','Foreign area')").update();
        jdbc.sql("""
                INSERT INTO pickup_point(id,network_id,site_unit_id,area_id,kind,name,address)
                VALUES(101,10,11,10,'PICKUP_STATION','Foreign point','Foreign address')
                """).update();
        jdbc.sql("UPDATE delivery_agreement SET pickup_point_id=101 WHERE parcel_id=1").update();
        assertThrows(FlywayException.class, () -> Flyway.configure().dataSource(db).target("47").load().migrate());
        assertBlocked(jdbc);
        assertEquals(1,count(jdbc,"SELECT COUNT(*) FROM delivery_agreement WHERE parcel_id=1 AND pickup_point_id=101"));
    }

    @Test
    void currentAtStationStageWithoutRealHolderBlocksBeforeDdl() {
        var db = isolatedDatabase();
        Flyway.configure().dataSource(db).target("45").load().migrate();
        var jdbc = JdbcClient.create(db);
        seed(jdbc);
        jdbc.sql("UPDATE parcel SET holder_kind=NULL, holder_point_id=NULL WHERE id=1").update();
        assertThrows(FlywayException.class, () -> Flyway.configure().dataSource(db).target("47").load().migrate());
        assertEquals(0,count(jdbc,"SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='org_unit' AND column_name='legacy_point_id'"));
        assertEquals(1,count(jdbc,"SELECT COUNT(*) FROM parcel WHERE id=1 AND stage='AT_PICKUP_STATION' AND holder_kind IS NULL AND holder_point_id IS NULL"));
    }

    private static void assertBlocked(JdbcClient j) {
        assertEquals(1,count(j,"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='pickup_point'"));
        assertEquals(0,count(j,"SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='org_unit' AND column_name='legacy_point_id'"));
        assertEquals(1,count(j,"SELECT COUNT(*) FROM parcel WHERE holder_point_id=99"));
    }
    private static DriverManagerDataSource isolatedDatabase() {
        var details = new TestcontainersConfiguration().mysqlConnectionDetails();
        return new DriverManagerDataSource(details.getJdbcUrl(), details.getUsername(), details.getPassword());
    }
    private static int count(JdbcClient j,String sql) { return j.sql(sql).query(Integer.class).single(); }
    private static void seed(JdbcClient j) {
        j.sql("""
            INSERT INTO org_unit(id,kind,parent_id,code,name,timezone,business_phone)
            VALUES(1,'NETWORK',NULL,'V47N','Network','Asia/Shanghai',NULL),
            (2,'PICKUP_STATION',1,'V47S','Organization','Asia/Shanghai','111'),
            (99,'PICKUP_STATION',1,'V47OTHER','Collision station','Asia/Shanghai',NULL)
            """).update();
        j.sql("INSERT INTO delivery_area(id,network_id,code,name) VALUES(1,1,'V47A','Area')").update();
        j.sql("""
            INSERT INTO pickup_point(id,network_id,site_unit_id,area_id,kind,name,address,business_phone)
            VALUES(99,1,2,1,'PICKUP_STATION','Pickup name','Pickup address','222')
            """).update();
        j.sql("UPDATE delivery_area SET fulfillment_mode='PICKUP_STATION',contracted_point_id=99 WHERE id=1").update();
        j.sql("""
            INSERT INTO employee_account(id,unit_id,login_name,password_hash,role_code)
            VALUES(1,2,'v47-leader','fixture','PICKUP_STATION_LEADER')
            """).update();
        j.sql("""
            INSERT INTO parcel(id,network_id,waybill_no,stage,holder_kind,holder_point_id,created_at,updated_at)
            VALUES(1,1,'000V47','AT_PICKUP_STATION','PICKUP_STATION',99,NOW(6),NOW(6)),
            (2,1,'000V47DONE','DELIVERED','RECIPIENT',NULL,NOW(6),NOW(6))
            """).update();
        j.sql("""
            INSERT INTO operation_receipt(id,actor_type,actor_id,command,operation_key,request_hash,result)
            VALUES(1,'EMPLOYEE',1,'TEST','v47-fixture',UNHEX(REPEAT('aa',32)),JSON_OBJECT('pickupPointId','99'))
            """).update();
        j.sql("""
            INSERT INTO parcel_event(id,parcel_id,event_type,actor_employee_id,actor_unit_id,operation_receipt_id,occurred_at,details)
            VALUES(1,1,'STATION_TRANSFER_RECEIVED',1,2,1,NOW(6),JSON_OBJECT()),
            (2,2,'STATION_PICKED_UP',1,2,1,NOW(6),JSON_OBJECT('pickupPointId','99'))
            """).update();
        j.sql("""
            INSERT INTO custody_handover(event_id,from_kind,from_unit_id,to_kind,to_point_id,condition_code)
            VALUES(1,'NETWORK',1,'PICKUP_STATION',99,'NORMAL')
            """).update();
        j.sql("""
            INSERT INTO custody_handover(event_id,from_kind,from_point_id,to_kind,condition_code)
            VALUES(2,'PICKUP_STATION',99,'RECIPIENT','NORMAL')
            """).update();
        j.sql("""
            INSERT INTO delivery_agreement(id,parcel_id,method,pickup_point_id,confirmation_source,confirmed_at)
            VALUES(1,1,'PICKUP',99,'SYNTHETIC',NOW(6)),(2,2,'PICKUP',99,'SYNTHETIC',NOW(6))
            """).update();
        j.sql("""
            INSERT INTO transfer_batch(id,network_id,target_unit_id,batch_no,status,published_by,published_at)
            VALUES(1,1,2,'V47B','RECEIVED',1,NOW(6))
            """).update();
        j.sql("INSERT INTO transfer_item(id,batch_id,parcel_id,received_event_id) VALUES(1,1,1,1)").update();
        j.sql("""
            INSERT INTO parcel_authorization(parcel_id,kind,status,unit_id,target_unit_id,transfer_item_id)
            VALUES(1,'STATION_TRANSFER','USED',1,2,1)
            """).update();
        j.sql("""
            INSERT INTO delivery_result(id,parcel_id,event_id,kind,actual_point_id,point_name_snapshot,destination_snapshot,completed_at)
            VALUES(1,2,2,'STATION_PICKED_UP',99,'Historic pickup','Historic address',NOW(6))
            """).update();
    }
}
