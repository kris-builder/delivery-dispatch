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

class V51DeliveryTaskMigrationTests {
    @Test
    void freshDatabaseHasTwentyEightBusinessTables() {
        var db=db(); migrate(db,"51");
        assertContract(JdbcClient.create(db));
    }

    @Test
    void preservesAllVersionsExactEvidenceAndAttemptReferencesWithoutInventingFacts() {
        var db=db(); migrate(db,"50"); var j=JdbcClient.create(db); seed(j);
        var oldFacts=oldFacts(j);
        migrate(db,"51");
        assertContract(j);
        assertEquals(oldFacts,oldFacts(j));
        assertEquals(5,count(j,"SELECT COUNT(*) FROM parcel_event WHERE event_type='TASK_SNAPSHOT_MIGRATED'"));
        assertEquals(5,count(j,"""
                SELECT COUNT(*) FROM parcel_event WHERE event_type='TASK_SNAPSHOT_MIGRATED'
                  AND actor_employee_id IS NULL AND actor_unit_id IS NULL AND operation_receipt_id IS NULL
                  AND migration_recorded_at IS NOT NULL AND occurred_at=task_confirmed_at
                  AND task_network_id=1 AND legacy_source='DELIVERY_AGREEMENT' AND id>303
                """));
        assertEquals(1,count(j,"""
                SELECT COUNT(*) FROM parcel_event WHERE legacy_pk=300 AND parcel_id=1 AND task_revision=0
                  AND task_method='HOME' AND BINARY task_home_address=BINARY 'Original ROAD  1'
                  AND task_target_area_id=3 AND task_source='LEGACY_SOURCE'
                  AND task_confirmed_employee_id IS NULL AND task_confirmed_at='2026-11-01 10:20:30.123456'
                  AND BINARY task_consent_reference=BINARY 'Original consent REF'
                  AND task_superseded_at='2026-11-02 10:20:30.654321'
                """));
        assertEquals(1,count(j,"""
                SELECT COUNT(*) FROM parcel p JOIN parcel_event e ON e.id=p.active_task_event_id AND e.parcel_id=p.id
                  WHERE p.id=1 AND e.legacy_pk=10 AND p.task_revision=1 AND p.task_method='HOME'
                    AND p.task_home_address='Active Road' AND p.task_confirmed_employee_id=1
                    AND p.task_consent_reference IS NULL AND p.task_confirmed_at='2026-11-02 10:20:30.654321'
                    AND p.stage='OUT_FOR_DELIVERY' AND p.holder_employee_id=2 AND p.assigned_employee_id=2
                    AND p.pickup_event_id=10 AND p.version=7 AND p.updated_at='2026-11-03 01:02:03.123456'
                    AND p.address='Current manifest (not task)'
                """));
        assertEquals(1,count(j,"""
                SELECT COUNT(*) FROM parcel p JOIN parcel_event e ON e.id=p.active_task_event_id AND e.parcel_id=p.id
                  WHERE p.id=2 AND e.legacy_pk=301 AND p.task_method='PICKUP' AND p.task_station_id=2
                    AND p.task_home_address IS NULL AND p.task_consent_reference='Historical pickup evidence'
                """));
        assertEquals(2,count(j,"""
                SELECT COUNT(*) FROM parcel WHERE id IN(3,4) AND active_task_event_id IS NULL
                  AND task_revision IS NULL AND task_method IS NULL AND task_confirmed_at IS NULL
                """));
        assertEquals(1,count(j,"""
                SELECT COUNT(*) FROM parcel p JOIN parcel_event e ON e.id=p.active_task_event_id
                  WHERE p.id=5 AND e.legacy_pk=303 AND p.task_method='HOME' AND p.task_home_address='Earlier address'
                    AND p.task_source='NETWORK_DEFAULT' AND p.task_consent_reference IS NULL
                    AND p.pending_area_reason='DELIVERY_ADDRESS_CONFLICT' AND p.address='Other address'
                """));
        assertEquals(1,count(j,"""
                SELECT COUNT(*) FROM delivery_attempt t JOIN parcel_event e ON e.id=t.task_event_id
                  WHERE t.id=1 AND e.legacy_pk=300 AND e.task_revision=0 AND t.task_revision=0 AND t.event_id=20
                    AND t.attempt_key='historical-key' AND t.attempt_no=2 AND t.counts_as_attempt
                    AND t.reason_code='RECIPIENT_UNREACHABLE' AND t.attempted_at='2026-11-01 11:00:00.987654'
                """));
        assertEquals(1,count(j,"""
                SELECT COUNT(*) FROM delivery_attempt t JOIN parcel_event e ON e.id=t.task_event_id
                  WHERE t.id=2 AND e.legacy_pk=10 AND e.task_revision=1 AND t.task_revision=1 AND t.event_id=21 AND NOT t.counts_as_attempt
                """));
        assertEquals(1,count(j,"SELECT COUNT(*) FROM delivery_result WHERE id=1 AND attempt_id=1 AND event_id=20 AND kind='FAILED'"));
        assertEquals(2,count(j,"SELECT COUNT(*) FROM operation_receipt"));
        assertEquals(1,count(j,"SELECT COUNT(*) FROM outbox_event"));
        assertEquals(0,count(j,"SELECT COUNT(*) FROM settlement_ledger"));
        assertThrows(RuntimeException.class,()->j.sql("UPDATE parcel SET active_task_event_id=10 WHERE id=1").update());
        assertThrows(RuntimeException.class,()->j.sql("UPDATE delivery_attempt SET task_event_id=10 WHERE id=1").update());
        assertThrows(RuntimeException.class,()->j.sql("""
                INSERT INTO parcel_event(parcel_id,event_type,actor_unit_id,occurred_at,details,task_method,
                    task_target_area_id,task_home_address,task_source,task_confirmed_at,task_revision,task_network_id)
                VALUES(4,'TASK_SNAPSHOT_SYNTHETIC',1,NOW(6),JSON_OBJECT(),'HOME',9,'Cross network','SYNTHETIC',NOW(6),0,1)
                """).update());
        assertThrows(RuntimeException.class,()->j.sql("""
                UPDATE delivery_attempt SET task_event_id=(SELECT active_task_event_id FROM parcel WHERE id=2) WHERE id=1
                """).update());
        assertEquals(List.of("parcel_id","task_event_id","counts_as_attempt"),j.sql("""
                SELECT column_name FROM information_schema.statistics WHERE table_schema=DATABASE()
                  AND table_name='delivery_attempt' AND index_name='ix_delivery_attempt_count' ORDER BY seq_in_index
                """).query(String.class).list());
    }

    @ParameterizedTest
    @ValueSource(strings={"cross-area","cross-confirmation","cross-attempt-task","cross-attempt-event","partial"})
    void ambiguousSourceFailsBeforeAdditionalPersistentDdl(String problem) {
        var db=db(); migrate(db,"50"); var j=JdbcClient.create(db); seed(j);
        switch(problem) {
            case "cross-area" -> j.sql("UPDATE delivery_agreement SET target_area_id=9 WHERE id=300").update();
            case "cross-confirmation" -> j.sql("UPDATE delivery_agreement SET confirmed_by=9 WHERE id=300").update();
            case "cross-attempt-task" -> j.sql("UPDATE delivery_attempt SET agreement_id=301 WHERE id=1").update();
            case "cross-attempt-event" -> {
                j.sql("INSERT INTO parcel_event(id,parcel_id,event_type,actor_unit_id,operation_receipt_id,occurred_at,details) VALUES(99,2,'INBOUND_RECEIVED',1,1,NOW(6),JSON_OBJECT())").update();
                j.sql("UPDATE delivery_attempt SET event_id=99 WHERE id=1").update();
            }
            case "partial" -> j.sql("ALTER TABLE inbound_receipt ADD CONSTRAINT uq_inbound_receipt_parcel_id UNIQUE(parcel_id,id)").update();
            default -> fail(problem);
        }
        var ex=assertThrows(FlywayException.class,()->migrate(db,"51"));
        String messages="";
        for(Throwable cause=ex;cause!=null;cause=cause.getCause()) messages+=cause.getMessage();
        assertTrue(messages.contains("V51 blocked:"),messages);
        assertEquals(5,count(j,"SELECT COUNT(*) FROM delivery_agreement"));
        assertEquals(0,count(j,"SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='parcel' AND column_name='task_method'"));
        assertEquals(2,count(j,"SELECT COUNT(*) FROM delivery_attempt"));
    }

    private static void assertContract(JdbcClient j) {
        assertEquals(28,count(j,"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name<>'flyway_schema_history' AND table_type='BASE TABLE'"));
        assertEquals(0,count(j,"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='delivery_agreement'"));
        assertEquals(0,count(j,"SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='delivery_attempt' AND column_name='agreement_id'"));
    }
    private static List<String> oldFacts(JdbcClient j) {
        return j.sql("""
                SELECT CONCAT('E:',id,':',event_type,':',actor_employee_id,':',actor_unit_id,':',operation_receipt_id,':',occurred_at,':',CAST(details AS CHAR))
                  FROM parcel_event WHERE id IN(10,20,21)
                UNION ALL SELECT CONCAT('O:',id,':',actor_type,':',actor_id,':',command,':',operation_key,':',HEX(request_hash),':',CAST(result AS CHAR)) FROM operation_receipt
                UNION ALL SELECT CONCAT('B:',id,':',status,':',CAST(payload_json AS CHAR)) FROM outbox_event
                ORDER BY 1
                """).query(String.class).list();
    }
    private static void seed(JdbcClient j) {
        for(String sql:List.of(
            """
            INSERT INTO org_unit(id,kind,code,name,timezone) VALUES
              (1,'NETWORK','N1','Network1','Asia/Shanghai'),(9,'NETWORK','N9','Network9','Asia/Shanghai')
            """,
            "INSERT INTO delivery_area(id,network_id,code,name,active) VALUES(1,1,'A1','Area1',TRUE),(3,1,'A3','Historical inactive area',FALSE),(9,9,'A9','Other',TRUE)",
            """
            INSERT INTO org_unit(id,kind,parent_id,code,name,timezone,station_area_id,station_pickup_name,station_address,station_pickup_active)
                VALUES(2,'PICKUP_STATION',1,'ST2','Station2','Asia/Shanghai',1,'Counter','Station Road',TRUE)
            """,
            """
            INSERT INTO employee(id,network_id,unit_id,role_code,login_name,password_hash,login_status,must_change_password,session_version)
                VALUES(1,1,1,'NETWORK_OPERATOR','op1','fixture','ACTIVE',FALSE,0),
                      (2,1,1,'NETWORK_COURIER','courier2','fixture','ACTIVE',FALSE,0),
                      (9,9,9,'NETWORK_OPERATOR','op9','fixture','ACTIVE',FALSE,0)
            """,
            """
            INSERT INTO parcel(id,network_id,waybill_no,address,stage,holder_kind,holder_unit_id,holder_employee_id,
                assigned_employee_id,pickup_event_id,version,created_at,updated_at)
            VALUES(1,1,'P1','Current manifest (not task)','OUT_FOR_DELIVERY','WORKER',NULL,2,2,NULL,7,NOW(6),'2026-11-03 01:02:03.123456'),
                  (2,1,'P2','Raw address','IN_STATION','NETWORK',1,NULL,NULL,NULL,1,NOW(6),NOW(6)),
                  (3,1,'P3','Old only','IN_STATION','NETWORK',1,NULL,NULL,NULL,2,NOW(6),NOW(6)),
                  (4,1,'P4','No task','EXPECTED',NULL,NULL,NULL,NULL,NULL,0,NOW(6),NOW(6)),
                  (5,1,'P5','Other address','IN_STATION','NETWORK',1,NULL,NULL,NULL,0,NOW(6),NOW(6))
            """,
            "UPDATE parcel SET pending_area_reason='DELIVERY_ADDRESS_CONFLICT' WHERE id=5",
            """
            INSERT INTO operation_receipt(id,actor_type,actor_id,command,operation_key,request_hash,result)
            VALUES(1,'EMPLOYEE',2,'COURIER_PICKUP','key1',UNHEX(REPEAT('ab',32)),JSON_OBJECT('agreementId','10')),
                  (2,'EMPLOYEE',2,'DELIVERY_FAILED','key2',UNHEX(REPEAT('bc',32)),JSON_OBJECT('agreementId','300'))
            """,
            """
            INSERT INTO parcel_event(id,parcel_id,event_type,actor_employee_id,actor_unit_id,operation_receipt_id,occurred_at,details)
            VALUES(10,1,'COURIER_PICKED_UP',2,1,1,'2026-11-01 10:30:00.001234',JSON_OBJECT('agreementId','300')),
                  (20,1,'DELIVERY_FAILED',2,1,2,'2026-11-01 11:00:00.987654',JSON_OBJECT('agreementId','300','workerId','7')),
                  (21,1,'DELIVERY_FAILED',2,1,2,'2026-11-02 11:00:00.876543',JSON_OBJECT('agreementId','10'))
            """,
            "UPDATE parcel SET pickup_event_id=10 WHERE id=1",
            """
            INSERT INTO delivery_agreement(id,parcel_id,version,method,target_area_id,pickup_station_id,home_address,
                confirmation_source,confirmed_by,confirmed_at,consent_reference,superseded_at)
            VALUES(300,1,0,'HOME',3,NULL,'Original ROAD  1','LEGACY_SOURCE',NULL,'2026-11-01 10:20:30.123456','Original consent REF','2026-11-02 10:20:30.654321'),
                (10,1,1,'HOME',NULL,NULL,'Active Road','EMPLOYEE',1,'2026-11-02 10:20:30.654321',NULL,NULL),
                (301,2,0,'PICKUP',1,2,NULL,'LEGACY_SOURCE',NULL,'2026-11-03 10:20:30.333333','Historical pickup evidence',NULL),
                (302,3,0,'HOME',NULL,NULL,'Old only','LEGACY_SOURCE',NULL,'2026-11-01 10:20:30.123456',NULL,'2026-11-02 10:20:30.654321'),
                (303,5,0,'HOME',NULL,NULL,'Earlier address','NETWORK_DEFAULT',1,'2026-11-01 10:20:30.000001',NULL,NULL)
            """,
            """
            INSERT INTO delivery_attempt(id,parcel_id,agreement_id,attempt_key,attempt_no,attempted_at,result_code,reason_code,counts_as_attempt,event_id)
              VALUES(1,1,300,'historical-key',2,'2026-11-01 11:00:00.987654','FAILED','RECIPIENT_UNREACHABLE',TRUE,20),
                    (2,1,10,'other-key',1,'2026-11-02 11:00:00.876543','FAILED','WRONG_ADDRESS',FALSE,21)
            """,
            "INSERT INTO delivery_result(id,parcel_id,attempt_id,event_id,kind,destination_snapshot,completed_at) VALUES(1,1,1,20,'FAILED','Original ROAD  1',NOW(6))",
            "INSERT INTO outbox_event(id,network_id,parcel_id,waybill_no,event_type,topic,sharding_key,deliver_after,payload_json,created_at) VALUES(1,1,1,'P1','OLD','topic','key',NOW(6),JSON_OBJECT('agreementId','300','eventId','20'),NOW(6))"
        )) j.sql(sql).update();
    }
    private static DriverManagerDataSource db() {
        var details=new TestcontainersConfiguration().mysqlConnectionDetails();
        return new DriverManagerDataSource(details.getJdbcUrl(),details.getUsername(),details.getPassword());
    }
    private static void migrate(DriverManagerDataSource db,String v) {
        Flyway.configure().dataSource(db).target(v).load().migrate();
    }
    private static int count(JdbcClient j,String sql) {return j.sql(sql).query(Integer.class).single();}
}
