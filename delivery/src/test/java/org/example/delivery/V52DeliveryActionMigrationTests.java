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

class V52DeliveryActionMigrationTests {
    @Test
    void freshSchemaHasTwentySevenBusinessTables() {
        var db=db();
        migrate(db,"52");
        var j=JdbcClient.create(db);
        assertEquals(27,count(j,"""
            SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()
             AND table_type='BASE TABLE' AND table_name<>'flyway_schema_history'
            """));
        assertEquals(0,count(j,"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name IN ('delivery_attempt','delivery_result')"));
    }

    @Test
    void preservesBothIdentityDomainsTaskVersionsCustodyProofAndReplayEvidence() {
        var db=db();
        migrate(db,"50");
        var j=JdbcClient.create(db);
        seed(j);
        migrate(db,"51");
        var evidence=history(j);
        long task0=j.sql("SELECT id FROM parcel_event WHERE legacy_source='DELIVERY_AGREEMENT' AND legacy_pk=101").query(Long.class).single();
        long task1=j.sql("SELECT id FROM parcel_event WHERE legacy_source='DELIVERY_AGREEMENT' AND legacy_pk=102").query(Long.class).single();
        migrate(db,"52");
        assertEquals(evidence,history(j));
        assertEquals(8,count(j,"SELECT COUNT(*) FROM delivery_action"));
        assertEquals(2,count(j,"SELECT COUNT(*) FROM delivery_action WHERE event_id=12"));
        assertEquals(1,count(j,"SELECT COUNT(*) FROM delivery_action WHERE id=1 AND legacy_id=1 AND legacy_source='DELIVERY_ATTEMPT' AND row_kind='ATTEMPT' AND action_kind='FAILED' AND attempt_no=1 AND counts_as_attempt AND reason_code IS NULL AND pickup_event_id=10 AND task_event_id="+task0+" AND task_revision=0 AND occurred_at='2026-12-01 08:10:01.123456'"));
        assertEquals(1,count(j,"SELECT COUNT(*) FROM delivery_action WHERE id=9 AND row_kind='ATTEMPT' AND legacy_id=9 AND NOT counts_as_attempt AND attempt_no=0 AND task_event_id="+task1+" AND task_revision=1"));
        assertEquals(1,count(j,"""
            SELECT COUNT(*) FROM delivery_action a
            WHERE a.legacy_source='DELIVERY_RESULT' AND a.legacy_id=1 AND a.id>9
              AND a.related_attempt_action_id=9 AND a.related_attempt_row_kind='ATTEMPT' AND a.pickup_event_id=10 AND a.task_revision=1
              AND a.proof_id=1 AND BINARY a.legacy_proof_ref='proof-key'
              AND a.sign_type='GUARD' AND a.destination_snapshot='doorstep'
              AND a.occurred_at='2026-12-01 08:31:01.654321'
            """));
        assertEquals(1,count(j,"""
            SELECT COUNT(*) FROM delivery_action a JOIN delivery_action prior ON prior.id=a.supersedes_action_id
            WHERE a.legacy_source='DELIVERY_RESULT' AND a.legacy_id=2 AND prior.legacy_source='DELIVERY_RESULT'
              AND prior.legacy_id=1 AND a.supersedes_row_kind='RESULT' AND a.task_event_id IS NULL AND a.task_revision IS NULL
              AND a.pickup_event_id IS NULL AND a.related_attempt_action_id IS NULL
              AND a.proof_id IS NULL AND a.legacy_proof_ref='/legacy/sample.jpg'
            """));
        assertEquals(1,count(j,"""
            SELECT COUNT(*) FROM delivery_action WHERE legacy_source='DELIVERY_RESULT' AND legacy_id=3
              AND action_kind='STATION_PICKUP_READY' AND actual_station_id=2 AND station_receipt_event_id=20
              AND station_name_snapshot='station snapshot' AND pickup_reference='shelf history'
              AND pickup_code='000041' AND code_expires_at IS NULL AND task_event_id IS NULL AND sign_type='SELF'
            """));
        assertEquals(1,count(j,"""
            SELECT COUNT(*) FROM delivery_action WHERE legacy_source='DELIVERY_RESULT' AND legacy_id=4
              AND action_kind='STATION_PICKED_UP' AND actual_station_id=2 AND station_receipt_event_id=20
              AND verification_method='MANUAL_WAYBILL_PHONE' AND pickup_code IS NULL
            """));
        assertEquals(1,count(j,"""
            SELECT COUNT(*) FROM delivery_action WHERE legacy_source='DELIVERY_RESULT' AND legacy_id=5
              AND pickup_code='00123456' AND station_receipt_event_id IS NULL
              AND code_expires_at IS NULL AND verification_method IS NULL
            """));
        assertEquals(1,count(j,"""
            SELECT COUNT(*) FROM delivery_action WHERE legacy_source='DELIVERY_RESULT' AND legacy_id=6
              AND legacy_proof_ref='proof-key' AND proof_id IS NULL AND task_event_id IS NULL
            """));
        // New rows need not pretend to have old IDs. Same-event opposite row_kind is permitted,
        // but duplicate same-kind, a cross-ticket reference, or a non-task pointer is rejected.
        long oldResultAction=j.sql("SELECT id FROM delivery_action WHERE legacy_source='DELIVERY_RESULT' AND legacy_id=1").query(Long.class).single();
        for(String invalid:List.of(
            "UPDATE delivery_action SET event_id=12 WHERE id=1",
            "UPDATE delivery_action SET task_event_id=10 WHERE id=1",
            "UPDATE delivery_action SET task_revision=NULL WHERE id=1",
            "UPDATE delivery_action SET proof_id=1 WHERE legacy_source='DELIVERY_RESULT' AND legacy_id=6",
            "UPDATE delivery_action SET supersedes_action_id=1,supersedes_row_kind='RESULT' WHERE legacy_source='DELIVERY_RESULT' AND legacy_id=2",
            "UPDATE delivery_action SET related_attempt_action_id="+oldResultAction+",related_attempt_row_kind='ATTEMPT' WHERE legacy_source='DELIVERY_RESULT' AND legacy_id=2",
            "UPDATE delivery_action SET actual_station_id=4 WHERE legacy_source='DELIVERY_RESULT' AND legacy_id=5",
            "UPDATE delivery_action SET network_id=3 WHERE legacy_source='DELIVERY_RESULT' AND legacy_id=5",
            "UPDATE delivery_action SET station_receipt_event_id=20 WHERE legacy_source='DELIVERY_RESULT' AND legacy_id=5"
        )) assertThrows(RuntimeException.class,()->j.sql(invalid).update(),invalid);
        long last=j.sql("SELECT MAX(id) FROM delivery_action").query(Long.class).single();
        j.sql("""
            INSERT INTO delivery_action(network_id,parcel_id,event_id,row_kind,action_kind,occurred_at)
            VALUES(1,3,32,'RESULT','STATION_PICKUP_READY',NOW(6))
            """).update();
        assertTrue(j.sql("SELECT id FROM delivery_action WHERE event_id=32").query(Long.class).single()>last);
    }

    @ParameterizedTest
    @ValueSource(strings={
        "UPDATE delivery_result SET attempt_id=1 WHERE id=5",
        "UPDATE delivery_result SET supersedes_result_id=5 WHERE id=2",
        "UPDATE delivery_result SET supersedes_result_id=2 WHERE id=1",
        "UPDATE delivery_result SET actual_station_id=4 WHERE id=5",
        "UPDATE delivery_result SET event_id=32 WHERE id=2",
        "UPDATE parcel_event SET details=JSON_OBJECT('receivedEventId','30') WHERE id=11",
        "UPDATE delivery_result SET id=9223372036854775806 WHERE id=6"
    })
    void rejectsCorruptOrOverflowHistoryBeforeAnyV52Ddl(String corruption) {
        var db=db();
        migrate(db,"50");
        var j=JdbcClient.create(db);
        seed(j);
        migrate(db,"51");
        assertEquals(1,j.sql(corruption).update());
        var failure=assertThrows(FlywayException.class,()->migrate(db,"52"));
        var messages=new StringBuilder();
        for(Throwable cause=failure;cause!=null;cause=cause.getCause()) messages.append(cause.getMessage()).append('\n');
        assertTrue(messages.toString().contains("No V52 DDL executed"),messages.toString());
        assertEquals(0,count(j,"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='delivery_action'"));
        assertEquals(0,count(j,"SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='delivery_proof' AND index_name='uq_delivery_proof_network_parcel_id'"));
        assertEquals(2,count(j,"SELECT COUNT(*) FROM delivery_attempt"));
        assertEquals(6,count(j,"SELECT COUNT(*) FROM delivery_result"));
    }

    @Test
    void rejectsPartialSchemaBeforeFurtherDdl() {
        var db=db();
        migrate(db,"51");
        var j=JdbcClient.create(db);
        j.sql("CREATE TABLE delivery_action(id BIGINT PRIMARY KEY)").update();
        assertThrows(FlywayException.class,()->migrate(db,"52"));
        assertEquals(0,count(j,"SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='delivery_proof' AND index_name='uq_delivery_proof_network_parcel_id'"));
        assertEquals(2,count(j,"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name IN ('delivery_attempt','delivery_result')"));
        assertEquals(1,count(j,"SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='delivery_action'"));
    }

    private static List<String> history(JdbcClient j) {
        return j.sql("""
            SELECT CONCAT('event:',id,':',CAST(details AS CHAR)) evidence FROM parcel_event
            UNION ALL SELECT CONCAT('op:',id,':',HEX(request_hash),':',CAST(result AS CHAR)) FROM operation_receipt
            UNION ALL SELECT CONCAT('custody:',event_id,':',from_kind,':',to_kind,':',COALESCE(to_station_id,0)) FROM custody_handover
            ORDER BY evidence
            """).query(String.class).list();
    }
    private static void seed(JdbcClient j) {
        for(String sql:List.of(
            """
            INSERT INTO org_unit(id,kind,parent_id,code,name,timezone) VALUES
                (1,'NETWORK',NULL,'V52-N1','Network1','Asia/Shanghai'),
                (3,'NETWORK',NULL,'V52-N2','Network2','Asia/Shanghai'),
                (2,'PICKUP_STATION',1,'V52-S1','Station1','Asia/Shanghai'),
                (4,'PICKUP_STATION',3,'V52-S2','Station2','Asia/Shanghai')
            """,
            """
            INSERT INTO employee(id,network_id,unit_id,role_code,login_status)
            VALUES (11,1,1,'NETWORK_OPERATOR','NO_LOGIN'),(12,1,2,'PICKUP_STATION_LEADER','NO_LOGIN'),(13,3,3,'NETWORK_OPERATOR','NO_LOGIN')
            """,
            """
            INSERT INTO parcel(id,network_id,waybill_no,stage,holder_kind,holder_station_id,created_at,updated_at)
            VALUES (1,1,'V52-home','DELIVERED','RECIPIENT',NULL,NOW(6),NOW(6)),
                   (2,1,'V52-station','DELIVERED','RECIPIENT',NULL,NOW(6),NOW(6)),
                   (3,1,'V52-unknown','AT_PICKUP_STATION','PICKUP_STATION',2,NOW(6),NOW(6)),
                   (4,3,'V52-other','DELIVERED','RECIPIENT',NULL,NOW(6),NOW(6))
            """,
            """
            INSERT INTO delivery_agreement(id,parcel_id,version,method,home_address,pickup_station_id,
                confirmation_source,confirmed_at,superseded_at)
            VALUES(101,1,0,'HOME','old address',NULL,'SYNTHETIC','2026-12-01 08:00:00','2026-12-01 08:20:00'),
                  (102,1,1,'HOME','doorstep',NULL,'SYNTHETIC','2026-12-01 08:20:00',NULL),
                  (103,2,0,'PICKUP',NULL,2,'SYNTHETIC','2026-12-01 08:00:00',NULL)
            """,
            """
            INSERT INTO operation_receipt(id,actor_type,actor_id,command,operation_key,request_hash,result,committed_at)
            VALUES(1,'EMPLOYEE',11,'COURIER_DELIVERY','v52-historical',UNHEX(REPEAT('ab',32)),JSON_OBJECT('workerId','555'),NOW(6)),
                  (2,'EMPLOYEE',13,'COURIER_DELIVERY','v52-other-historical',UNHEX(REPEAT('ac',32)),JSON_OBJECT('workerId','556'),NOW(6))
            """,
            """
            INSERT INTO parcel_event(id,parcel_id,event_type,actor_employee_id,actor_unit_id,operation_receipt_id,occurred_at,details)
            VALUES(10,1,'COURIER_PICKED_UP',11,1,1,'2026-12-01 08:05:00',JSON_OBJECT()),
                  (11,1,'DELIVERY_FAILED',11,1,1,'2026-12-01 08:10:01.123456',JSON_OBJECT('receivedEventId','10')),
                  (12,1,'DELIVERED_TO_RECIPIENT',11,1,1,'2026-12-01 08:31:01.654321',JSON_OBJECT('receivedEventId','10','signType','GUARD')),
                  (13,1,'DELIVERED_TO_RECIPIENT',11,1,1,'2026-12-01 08:32:00',JSON_OBJECT()),
                  (20,2,'STATION_TRANSFER_RECEIVED',12,2,1,'2026-12-01 09:00:00',JSON_OBJECT()),
                  (21,2,'STATION_PICKUP_READY',12,2,1,'2026-12-01 09:01:00',JSON_OBJECT()),
                  (22,2,'STATION_PICKED_UP',12,2,1,'2026-12-01 09:02:00',JSON_OBJECT('verificationMethod','MANUAL_WAYBILL_PHONE')),
                  (30,3,'COURIER_PICKED_UP',11,1,1,'2026-12-01 09:00:00',JSON_OBJECT()),
                  (31,3,'STATION_PICKUP_READY',12,2,1,'2026-12-01 09:03:00',JSON_OBJECT()),
                  (32,3,'STATION_PICKUP_READY',12,2,1,'2026-12-01 09:04:00',JSON_OBJECT()),
                  (41,4,'DELIVERED_TO_RECIPIENT',13,3,2,'2026-12-01 09:05:00',JSON_OBJECT())
            """,
            """
            INSERT INTO custody_handover(event_id,from_kind,from_unit_id,from_station_id,to_kind,to_unit_id,to_station_id)
            VALUES(20,'NETWORK',1,NULL,'PICKUP_STATION',NULL,2),
                  (22,'PICKUP_STATION',NULL,2,'RECIPIENT',NULL,NULL)
            """,
            """
            INSERT INTO delivery_proof(id,network_id,parcel_id,object_key,content_type,size_bytes,sha256_hex,
                uploaded_by,uploaded_at,expires_at)
            VALUES(1,1,1,'proof-key','image/jpeg',32,REPEAT('a',64),11,'2026-12-01 08:00:00','2026-12-02 08:00:00')
            """,
            """
            INSERT INTO delivery_attempt(id,parcel_id,agreement_id,event_id,attempt_key,attempt_no,
                attempted_at,result_code,reason_code,counts_as_attempt)
            VALUES(1,1,101,11,'old-1',1,'2026-12-01 08:10:01.123456','FAILED',NULL,TRUE),
                  (9,1,102,12,'old-9',0,'2026-12-01 08:31:01.654321','SUCCEEDED',NULL,FALSE)
            """,
            """
            INSERT INTO delivery_result(id,parcel_id,attempt_id,event_id,kind,completed_at,sign_type,
                destination_snapshot,actual_station_id,point_name_snapshot,pickup_reference,pickup_code,proof_url)
            VALUES(1,1,9,12,'DELIVERED_TO_RECIPIENT','2026-12-01 08:31:01.654321','GUARD','doorstep',NULL,NULL,NULL,NULL,'proof-key'),
                  (2,1,NULL,13,'DELIVERED_TO_RECIPIENT','2026-12-01 08:32:00','SELF',NULL,NULL,NULL,NULL,NULL,'/legacy/sample.jpg'),
                  (3,2,NULL,21,'STATION_PICKUP_READY','2026-12-01 09:01:00','SELF',NULL,2,'station snapshot','shelf history','000041',NULL),
                  (4,2,NULL,22,'STATION_PICKED_UP','2026-12-01 09:02:00','SELF',NULL,2,NULL,NULL,NULL,NULL),
                  (5,3,NULL,31,'STATION_PICKUP_READY','2026-12-01 09:03:00','SELF',NULL,2,NULL,NULL,'00123456',NULL),
                  (6,4,NULL,41,'DELIVERED_TO_RECIPIENT','2026-12-01 09:05:00','SELF',NULL,NULL,NULL,NULL,NULL,'proof-key')
            """,
            "UPDATE delivery_result SET supersedes_result_id=1 WHERE id=2"
        )) j.sql(sql).update();
    }
    private static int count(JdbcClient j,String sql) { return j.sql(sql).query(Integer.class).single(); }
    private static void migrate(DriverManagerDataSource db,String target) { Flyway.configure().dataSource(db).target(target).load().migrate(); }
    private static DriverManagerDataSource db() {
        var details=new TestcontainersConfiguration().mysqlConnectionDetails();
        return new DriverManagerDataSource(details.getJdbcUrl(),details.getUsername(),details.getPassword());
    }
}
