package org.example.delivery;

import java.util.List;
import org.example.delivery.fulfillment.TransferAuthority;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.junit.jupiter.api.Assertions.*;

class V53TransferAuthorizationMigrationTests {
    @Test
    void freshDatabaseHasTwentySixBusinessTables() {
        var db=db(); migrate(db,"53"); var j=JdbcClient.create(db);
        assertEquals(26,count(j,"""
            SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()
               AND table_type='BASE TABLE' AND table_name<>'flyway_schema_history'
            """));
    }

    @Test
    void preservesCurrentAndHistoricalAuthorizationWithoutInventingCustodyOrCodes() {
        var db=db(); migrate(db,"52"); var j=JdbcClient.create(db); seed(j);
        var history=history(j);
        migrate(db,"53");
        assertEquals(history,history(j));
        assertEquals(0,count(j,"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='parcel_authorization'"));
        assertEquals(11,count(j,"SELECT COUNT(*) FROM transfer_item"));
        assertEquals(7,count(j,"SELECT COUNT(*) FROM transfer_item WHERE active_parcel_id IS NOT NULL"));
        assertEquals(2,count(j,"SELECT COUNT(*) FROM transfer_check"));
        assertTrue(TransferAuthority.unresolvedLegacy(j,9));
        assertFalse(TransferAuthority.unresolvedLegacy(j,8));
        assertFalse(TransferAuthority.unresolvedLegacy(j,5));
        for(String q:List.of(
            "SELECT COUNT(*) FROM transfer_item WHERE id=1 AND authorization_status='ACTIVE' AND authorization_version=0 AND authorization_event_id=101 AND valid_until='2027-01-02 10:00:00.123456' AND earliest_pickup_date='2027-01-01'",
            "SELECT COUNT(*) FROM transfer_item WHERE id=2 AND authorization_status='USED' AND sent_event_id=202 AND received_event_id IS NULL AND returned_event_id IS NULL AND release_event_id IS NULL AND active_parcel_id=2",
            "SELECT COUNT(*) FROM transfer_item WHERE id=3 AND authorization_status='USED' AND received_event_id=303 AND ready_action_id=10304 AND active_code='000123' AND code_expires_at IS NULL",
            "SELECT COUNT(*) FROM transfer_item WHERE id=4 AND authorization_status='USED' AND ready_action_id=10404 AND ready_code IS NULL AND active_code IS NULL",
            "SELECT COUNT(*) FROM transfer_item WHERE id=5 AND authorization_status='RELEASED' AND authorization_version=7 AND returned_event_id=503 AND release_event_id=503 AND active_parcel_id IS NULL",
            "SELECT COUNT(*) FROM transfer_item WHERE id=6 AND authorization_status='RELEASED' AND authorization_version IS NULL AND ready_action_id=10604 AND pickup_action_id=10605 AND release_event_id=605 AND active_code IS NULL",
            "SELECT COUNT(*) FROM transfer_item WHERE id=8 AND authorization_status='REVOKED' AND authorization_version IS NULL AND release_event_id=802 AND active_parcel_id IS NULL",
            "SELECT COUNT(*) FROM transfer_item WHERE id=9 AND parcel_id=8 AND authorization_status='ACTIVE' AND authorization_version=2 AND authorization_event_id=803",
            "SELECT COUNT(*) FROM transfer_item WHERE id=10 AND authorization_status='LEGACY_UNMAPPED' AND authorization_version IS NULL AND active_parcel_id IS NULL",
            "SELECT COUNT(*) FROM transfer_item WHERE id=11 AND authorization_status='USED' AND active_code='000124'",
            "SELECT COUNT(*) FROM transfer_item WHERE id=12 AND target_station_id=20 AND active_code='000123'",
            "SELECT COUNT(*) FROM custody_handover WHERE event_id=402 AND to_kind='WORKER' AND to_employee_id=14",
            "SELECT COUNT(*) FROM custody_handover WHERE event_id=403 AND from_kind='WORKER' AND from_employee_id=14 AND to_station_id=10",
            """
            SELECT COUNT(*) FROM parcel_event WHERE legacy_source='PARCEL_AUTHORIZATION' AND legacy_pk=7
              AND event_type='AUTHORIZATION_SNAPSHOT_MIGRATED' AND occurred_at IS NULL
              AND actor_employee_id IS NULL AND actor_unit_id IS NULL AND operation_receipt_id IS NULL
              AND transfer_item_id IS NULL AND migration_recorded_at IS NOT NULL
              AND details->>'$.kind'='HOME_PICKUP' AND details->>'$.status'='USED'
              AND details->>'$.authorizedEmployeeId'='15' AND details->>'$.version'='9'
            """,
            """
            SELECT COUNT(*) FROM transfer_item i JOIN parcel_event e ON e.id=i.legacy_auth_snapshot_id
            WHERE i.id=5 AND e.details->>'$.status'='USED' AND e.details->>'$.version'='7'
            """,
            "SELECT COUNT(*) FROM parcel_event WHERE id=604 AND transfer_item_id=6",
            "SELECT COUNT(*) FROM parcel_event WHERE id=802 AND transfer_item_id=8"
        )) assertEquals(1,count(j,q),q);
        for(String invalid:List.of(
            "UPDATE transfer_item SET authorization_status='ACTIVE' WHERE id=8",
            "UPDATE transfer_item SET ready_code='000123' WHERE id=11",
            "UPDATE transfer_item SET target_station_id=20 WHERE id=3",
            "UPDATE transfer_item SET received_event_id=403 WHERE id=3",
            "UPDATE transfer_item SET ready_action_id=10404 WHERE id=3",
            "UPDATE transfer_item SET ready_action_id=10605 WHERE id=6",
            "UPDATE transfer_item SET pickup_action_id=10604 WHERE id=6",
            "UPDATE transfer_item SET ready_action_kind='STATION_PICKED_UP',ready_action_id=10605 WHERE id=6",
            "UPDATE transfer_item SET authorization_status='REVOKED' WHERE id=2",
            "UPDATE parcel_event SET occurred_at=NULL WHERE id=201",
            "UPDATE parcel_event SET task_source='NETWORK_DEFAULT' WHERE id=201",
            "UPDATE parcel_event SET operation_receipt_id=NULL WHERE id=201",
            "UPDATE parcel_event SET occurred_at='2027-01-01 09:00:00' WHERE legacy_source='PARCEL_AUTHORIZATION' AND legacy_pk=7"
        )) assertThrows(RuntimeException.class,()->j.sql(invalid).update(),invalid);
        // Only independently evidenced subsequent physical receipt can clear the unmapped gate.
        event(j,2000,9,"INBOUND_RECEIVED",12L,1,"JSON_OBJECT('batchId','500')");
        j.sql("""
                INSERT INTO inbound_batch(id,network_id,source_system,source_batch_no,source_fingerprint,imported_by,imported_at)
                VALUES(500,1,'TEST','V53-later-receipt',UNHEX(REPEAT('cc',32)),11,NOW(6))
                """).update();
        j.sql("INSERT INTO inbound_expected(network_id,batch_id,parcel_id,imported_at) VALUES(1,500,9,NOW(6))").update();
        j.sql("""
                INSERT INTO inbound_receipt(network_id,batch_id,parcel_id,scan_event_id,received_by_employee_id,received_at)
                VALUES(1,500,9,2000,12,NOW(6))
                """).update();
        assertFalse(TransferAuthority.unresolvedLegacy(j,9));
    }

    @ParameterizedTest
    @ValueSource(strings={
        "UPDATE transfer_item SET sent_event_id=NULL WHERE id=3",
        "UPDATE transfer_item SET received_event_id=403 WHERE id=3",
        "DELETE FROM parcel_authorization WHERE parcel_id=3",
        "UPDATE transfer_batch SET target_unit_id=20 WHERE id=3",
        "UPDATE delivery_action SET pickup_code='000123' WHERE id=11004",
        "UPDATE parcel_event SET details=JSON_OBJECT('transferItemId','1') WHERE id=101"
    })
    void rejectsInconsistentCurrentEvidenceBeforeDdl(String mutation) {
        var db=db(); migrate(db,"52"); var j=JdbcClient.create(db); seed(j);
        assertEquals(1,j.sql(mutation).update());
        var failure=assertThrows(FlywayException.class,()->migrate(db,"53"));
        assertTrue(messages(failure).contains("V53 blocked"),messages(failure));
        assertEquals(1,count(j,"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='parcel_authorization'"));
        assertEquals(0,count(j,"SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='transfer_item' AND column_name='network_id'"));
    }

    @Test
    void refusesPartialSchemaRatherThanRetrying() {
        var db=db(); migrate(db,"52"); var j=JdbcClient.create(db);
        j.sql("ALTER TABLE transfer_item ADD COLUMN network_id BIGINT NULL").update();
        var failure=assertThrows(FlywayException.class,()->migrate(db,"53"));
        assertTrue(messages(failure).contains("not a clean V52 source"),messages(failure));
        assertTrue(messages(failure).contains("restore the verified backup"));
        assertEquals(0,count(j,"SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='transfer_item' AND column_name='authorization_status'"));
    }

    private static List<String> history(JdbcClient j) {
        return j.sql("""
            SELECT CONCAT('event:',id,':',CAST(details AS CHAR)) AS evidence FROM parcel_event
                WHERE event_type<>'AUTHORIZATION_SNAPSHOT_MIGRATED'
            UNION ALL
            SELECT CONCAT('operation:',id,':',HEX(request_hash),':',CAST(result AS CHAR))
                FROM operation_receipt
            UNION ALL
            SELECT CONCAT('action:',id,':',COALESCE(pickup_code,'<null>'),':',COALESCE(station_name_snapshot,'<null>'),
                   ':',COALESCE(destination_snapshot,'<null>')) FROM delivery_action
            ORDER BY evidence
            """).query(String.class).list();
    }
    private static String messages(Throwable t) {
        StringBuilder b=new StringBuilder();
        while(t!=null) { b.append(t.getMessage()).append(' '); t=t.getCause(); }
        return b.toString();
    }
    private static void seed(JdbcClient j) {
        for(String q:List.of(
            """
            INSERT INTO org_unit(id,kind,parent_id,code,name,timezone) VALUES
              (1,'NETWORK',NULL,'V53-N1','Network1','Asia/Shanghai'),
              (2,'NETWORK',NULL,'V53-N2','Network2','Asia/Shanghai'),
              (10,'PICKUP_STATION',1,'V53-S10','Station10','Asia/Shanghai'),
              (20,'PICKUP_STATION',1,'V53-S20','Station20','Asia/Shanghai')
            """,
            """
            INSERT INTO employee(id,network_id,unit_id,role_code,login_status) VALUES
              (11,1,1,'NETWORK_DISPATCHER','NO_LOGIN'),(12,1,1,'NETWORK_OPERATOR','NO_LOGIN'),
              (13,1,10,'PICKUP_STATION_LEADER','NO_LOGIN'),(15,1,1,'NETWORK_COURIER','NO_LOGIN'),
              (16,1,20,'PICKUP_STATION_LEADER','NO_LOGIN')
            """,
            """
            INSERT INTO employee(id,network_id,unit_id,role_code,employee_no,display_name,employment_active,
              login_status,legacy_worker_id,legacy_worker_kind)
              VALUES(14,1,1,'NETWORK_TRANSFER_DRIVER','D14','Historic driver',FALSE,'NO_LOGIN',14,'TRANSFER_DRIVER')
            """,
            """
            INSERT INTO parcel(id,network_id,waybill_no,stage,holder_kind,holder_unit_id,holder_station_id,created_at,updated_at) VALUES
              (1,1,'V53-A','IN_STATION','NETWORK',1,NULL,NOW(6),NOW(6)),
              (2,1,'V53-B','IN_TRANSFER','NETWORK',1,NULL,NOW(6),NOW(6)),
              (3,1,'V53-C','AT_PICKUP_STATION','PICKUP_STATION',NULL,10,NOW(6),NOW(6)),
              (4,1,'V53-D','AT_PICKUP_STATION','PICKUP_STATION',NULL,10,NOW(6),NOW(6)),
              (5,1,'V53-E','STATION_RETURNED','NETWORK',1,NULL,NOW(6),NOW(6)),
              (6,1,'V53-F','DELIVERED','RECIPIENT',NULL,NULL,NOW(6),NOW(6)),
              (7,1,'V53-G','EXPECTED',NULL,NULL,NULL,NOW(6),NOW(6)),
              (8,1,'V53-H','IN_STATION','NETWORK',1,NULL,NOW(6),NOW(6)),
              (9,1,'V53-I','DELIVERED','RECIPIENT',NULL,NULL,NOW(6),NOW(6)),
              (10,1,'V53-J','AT_PICKUP_STATION','PICKUP_STATION',NULL,10,NOW(6),NOW(6)),
              (11,1,'V53-K','AT_PICKUP_STATION','PICKUP_STATION',NULL,20,NOW(6),NOW(6))
            """,
            """
            INSERT INTO transfer_batch(id,network_id,target_unit_id,batch_no,status,published_by,published_at)
            VALUES(1,1,10,'V53-A','PUBLISHED',11,NOW(6)),(2,1,10,'V53-B','CLOSED',11,NOW(6)),
              (3,1,10,'V53-C','RECEIVED',11,NOW(6)),(4,1,10,'V53-D','RECEIVED',11,NOW(6)),
              (5,1,10,'V53-E','CLOSED',11,NOW(6)),(6,1,10,'V53-F','RECEIVED',11,NOW(6)),
              (8,1,10,'V53-H1','PUBLISHED',11,NOW(6)),(9,1,10,'V53-H2','PUBLISHED',11,NOW(6)),
              (10,1,10,'V53-I','CLOSED',11,NOW(6)),(11,1,10,'V53-J','RECEIVED',11,NOW(6)),
              (12,1,20,'V53-K','RECEIVED',11,NOW(6))
            """
        )) j.sql(q).update();
        j.sql("INSERT INTO delivery_area(id,network_id,code,name) VALUES(100,1,'V53-STATION','Station area')").update();
        j.sql("""
            UPDATE org_unit SET station_area_id=100,station_pickup_name=name,station_address='Historic test address',
                station_pickup_active=TRUE WHERE id IN (10,20)
            """).update();
        authorization(j,101,1,1,10);
        authorization(j,201,2,2,10); send(j,202,2,2,false);
        authorization(j,301,3,3,10); send(j,302,3,3,false); receive(j,303,3,3,10,false);
        action(j,304,3,303L,10,"STATION_PICKUP_READY","000123");
        authorization(j,401,4,4,10); send(j,402,4,4,true); receive(j,403,4,4,10,true);
        action(j,404,4,403L,10,"STATION_PICKUP_READY",null);
        authorization(j,501,5,5,10); send(j,502,5,5,false);
        event(j,503,5,"TRANSFER_RETURN_RECEIVED",12L,1,"JSON_OBJECT('waybillNo','V53-E')");
        j.sql("INSERT INTO custody_handover(event_id,from_kind,from_unit_id,to_kind,to_unit_id) VALUES (503,'NETWORK',1,'NETWORK',1)").update();
        authorization(j,601,6,6,10); send(j,602,6,6,false); receive(j,603,6,6,10,false);
        action(j,604,6,null,10,"STATION_PICKUP_READY","889900");
        action(j,605,6,null,10,"STATION_PICKED_UP",null);
        j.sql("INSERT INTO custody_handover(event_id,from_kind,from_station_id,to_kind) VALUES (605,'PICKUP_STATION',10,'RECIPIENT')").update();
        authorization(j,801,8,8,10);
        event(j,802,8,"INTERCEPT_REFUND",null,1,"JSON_OBJECT('authorizationRevoked',CAST('true' AS JSON))");
        authorization(j,803,8,9,10);
        authorization(j,901,9,10,10);
        authorization(j,1001,10,11,10); send(j,1002,10,11,false); receive(j,1003,10,11,10,false);
        action(j,1004,10,1003L,10,"STATION_PICKUP_READY","000124");
        authorization(j,1101,11,12,20); send(j,1102,11,12,false); receive(j,1103,11,12,20,false);
        action(j,1104,11,1103L,20,"STATION_PICKUP_READY","000123");
        j.sql("""
            INSERT INTO transfer_item(id,batch_id,parcel_id,sent_event_id,received_event_id,returned_event_id) VALUES
              (1,1,1,NULL,NULL,NULL),(2,2,2,202,NULL,NULL),(3,3,3,302,303,NULL),(4,4,4,402,403,NULL),
              (5,5,5,502,NULL,503),(6,6,6,602,603,NULL),(8,8,8,NULL,NULL,NULL),(9,9,8,NULL,NULL,NULL),
              (10,10,9,NULL,NULL,NULL),(11,11,10,1002,1003,NULL),(12,12,11,1102,1103,NULL)
            """).update();
        j.sql("""
            INSERT INTO parcel_authorization(parcel_id,kind,status,unit_id,authorized_employee_id,target_unit_id,
                 transfer_item_id,valid_until,earliest_pickup_date,version)
            VALUES (1,'STATION_TRANSFER','ACTIVE',1,NULL,10,1,'2027-01-02 10:00:00.123456','2027-01-01',0),
              (2,'STATION_TRANSFER','USED',1,NULL,10,2,NULL,NULL,1),
              (3,'STATION_TRANSFER','USED',1,NULL,10,3,NULL,NULL,1),
              (4,'STATION_TRANSFER','USED',1,NULL,10,4,NULL,NULL,3),
              (5,'STATION_TRANSFER','USED',1,NULL,10,5,NULL,NULL,7),
              (7,'HOME_PICKUP','USED',1,15,NULL,NULL,'2026-12-10 00:00:00','2026-12-09',9),
              (8,'STATION_TRANSFER','ACTIVE',1,NULL,10,9,NULL,NULL,2),
              (10,'STATION_TRANSFER','USED',1,NULL,10,11,NULL,NULL,1),
              (11,'STATION_TRANSFER','USED',1,NULL,20,12,NULL,NULL,1)
            """).update();
        j.sql("""
            INSERT INTO parcel_exception(id,network_id,parcel_id,transfer_batch_id,kind,discovered_phase,
                 discovered_unit_id,handling_unit_id,status,discovered_at)
            VALUES(1,1,2,2,'MISSING','STATION_ARRIVAL',10,1,'OPEN',NOW(6)),
                  (2,1,NULL,2,'WRONG','STATION_ARRIVAL',10,1,'OPEN',NOW(6))
            """).update();
        operation(j,299,13L,10);
        j.sql("""
            INSERT INTO transfer_check(id,batch_id,item_id,parcel_id,observed_waybill_no,difference_type,exception_id,
                operation_receipt_id,checked_by,checked_at)
            VALUES(1,2,2,2,NULL,'MISSING',1,299,13,NOW(6)),(2,2,NULL,NULL,'OBSERVED','WRONG',2,299,13,NOW(6))
            """).update();
    }

    private static void authorization(JdbcClient j,long event,long parcel,long item,long station) {
        event(j,event,parcel,"STATION_TRANSFER_AUTHORIZED",11L,1,
            "JSON_OBJECT('batchId','"+item+"','transferItemId','"+item+"','targetUnitId','"+station+"')");
    }
    private static void send(JdbcClient j,long event,long parcel,long item,boolean legacyDriver) {
        event(j,event,parcel,"STATION_TRANSFER_SENT",12L,1,
            "JSON_OBJECT('batchId','"+item+"','transferItemId','"+item+"')");
        if(legacyDriver) j.sql("""
            INSERT INTO custody_handover(event_id,from_kind,from_unit_id,to_kind,to_employee_id)
                VALUES(:e,'NETWORK',1,'WORKER',14)
            """).param("e",event).update();
        else j.sql("""
            INSERT INTO custody_handover(event_id,from_kind,from_unit_id,to_kind,to_unit_id)
                VALUES(:e,'NETWORK',1,'NETWORK',1)
            """).param("e",event).update();
    }
    private static void receive(JdbcClient j,long event,long parcel,long item,long station,boolean legacyDriver) {
        event(j,event,parcel,"STATION_TRANSFER_RECEIVED",station==10?13L:16L,station,
            "JSON_OBJECT('batchId','"+item+"','transferItemId','"+item+"')");
        if(legacyDriver) j.sql("""
            INSERT INTO custody_handover(event_id,from_kind,from_employee_id,to_kind,to_station_id)
                VALUES(:e,'WORKER',14,'PICKUP_STATION',:station)
            """).param("e",event).param("station",station).update();
        else j.sql("""
            INSERT INTO custody_handover(event_id,from_kind,from_unit_id,to_kind,to_station_id)
                VALUES(:e,'NETWORK',1,'PICKUP_STATION',:station)
            """).param("e",event).param("station",station).update();
    }
    private static void action(JdbcClient j,long event,long parcel,Long receipt,long station,String kind,String code) {
        event(j,event,parcel,kind,station==10?13L:16L,station,
                "JSON_OBJECT('pickupPointId','station:"+station+"')");
        j.sql("""
            INSERT INTO delivery_action(id,network_id,parcel_id,event_id,row_kind,action_kind,station_receipt_event_id,
                 occurred_at,actual_station_id,station_name_snapshot,destination_snapshot,pickup_reference,pickup_code,
                 legacy_source,legacy_id)
            VALUES(:id,1,:parcel,:event,'RESULT',:kind,:receipt,'2026-12-01 10:00:00.123456',
              :station,'Old station name','Old station address','old shelf',:code,'DELIVERY_RESULT',:event)
            """).param("id",10000+event).param("parcel",parcel).param("event",event).param("kind",kind)
                .param("receipt",receipt).param("station",station).param("code",code).update();
    }
    private static void event(JdbcClient j,long id,long parcel,String type,Long actor,long unit,String details) {
        operation(j,id,actor,unit);
        j.sql("""
            INSERT INTO parcel_event(id,parcel_id,event_type,actor_employee_id,actor_unit_id,operation_receipt_id,
                occurred_at,details) VALUES(:id,:parcel,:type,:actor,:unit,:id,'2026-12-01 10:00:00.123456',
            """+details+")").param("id",id).param("parcel",parcel).param("type",type)
                .param("actor",actor).param("unit",unit).update();
    }
    private static void operation(JdbcClient j,long id,Long actor,long unit) {
        j.sql("""
            INSERT INTO operation_receipt(id,actor_type,actor_id,command,operation_key,request_hash,result,committed_at)
              VALUES(:id,:type,:actor,'V53_FIXTURE',CONCAT('operation-',:id),UNHEX(REPEAT('ab',32)),
                JSON_OBJECT('original',CAST(:id AS CHAR)),NOW(6))
            """).param("id",id).param("type",actor==null?"WEBHOOK":"EMPLOYEE")
                .param("actor",actor==null?unit:actor).update();
    }
    private static DriverManagerDataSource db() {
        var details=new TestcontainersConfiguration().mysqlConnectionDetails();
        return new DriverManagerDataSource(details.getJdbcUrl(),details.getUsername(),details.getPassword());
    }
    private static void migrate(DriverManagerDataSource db,String version) {
        Flyway.configure().dataSource(db).target(version).load().migrate();
    }
    private static int count(JdbcClient j,String sql) { return j.sql(sql).query(Integer.class).single(); }
}
