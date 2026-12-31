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

class V54IssueCaseMigrationTests {
    @Test
    void freshSchemaHasTwentyThreeActiveTables() {
        var db=db();
        migrate(db,"54");
        var j=JdbcClient.create(db);
        assertEquals(23,count(j,"""
            SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()
            AND table_type='BASE TABLE' AND table_name NOT IN ('flyway_schema_history','archive_v45_mock_notifications')
            """));
        assertEquals(0,count(j,sourceTables()));
        assertEquals(1,count(j,"SELECT COUNT(*) FROM flyway_schema_history WHERE version='54' AND success=1"));
    }

    @Test
    void copiesIndependentAliasesRawAndVerifiedFactsWithoutChangingEventsCustodyOrReplay() {
        var db=db();
        migrate(db,"53");
        var j=JdbcClient.create(db);
        seed(j);
        var realHistory=history(j);
        var actions=j.sql("""
            SELECT CONCAT_WS(':',id,exception_id,COALESCE(CAST(actor_id AS CHAR),'NULL'),
                CAST(acted_at AS CHAR),HEX(reason),HEX(CAST(details AS CHAR))) AS preserved FROM exception_action ORDER BY id
            """).query(String.class).list();

        migrate(db,"54");

        assertEquals(0,count(j,sourceTables()));
        assertEquals(realHistory,history(j));
        assertEquals(actions,j.sql("""
            SELECT CONCAT_WS(':',id,issue_id,COALESCE(CAST(actor_employee_id AS CHAR),'NULL'),
                CAST(acted_at AS CHAR),HEX(reason),HEX(CAST(details AS CHAR))) AS preserved
            FROM issue_action WHERE legacy_exception_action_id IS NOT NULL ORDER BY id
            """).query(String.class).list());
        assertEquals(13,count(j,"SELECT COUNT(*) FROM issue_case"));
        assertEquals(16,count(j,"SELECT COUNT(*) FROM issue_action"));
        for (String evidence : List.of(
            """
            SELECT COUNT(*) FROM issue_case WHERE category='INBOUND' AND quarantine_id=7
                AND id>=9000 AND legacy_quarantine_id=7 AND reported_parcel_id IS NULL
                AND reported_waybill_no IS NULL AND initial_receipt_id IS NULL AND linked_parcel_id=105
                AND temp_no='00TEMP' AND status='RELEASED' AND inbound_batch_id=10
                AND reporter_employee_id=11 AND report_operation_id=1001
                AND reported_at='2026-12-01 08:01:00.112233' AND BINARY report_note=BINARY 'raw label '
                AND BINARY evidence_ref=BINARY 'photo:X '
            """,
            """
            SELECT COUNT(*) FROM issue_action a JOIN issue_case c ON c.id=a.issue_id
            WHERE c.quarantine_id=7 AND a.id>=600 AND a.action_type='INBOUND_REVIEW'
              AND a.legacy_review_quarantine_id=7 AND a.result_status='RELEASED' AND a.decision='RELEASE'
              AND a.event_id=2001 AND a.resolved_parcel_id=105 AND BINARY a.resolved_waybill_no=BINARY '00a'
              AND a.resolved_receipt_id=70 AND a.target_batch_id=11 AND a.operation_receipt_id=1002
              AND a.actor_employee_id=12 AND BINARY a.review_evidence=BINARY 'verified:actual '
              AND a.verified_at='2026-12-01 08:04:00.123456' AND a.acted_at='2026-12-01 08:05:00.234567'
            """,
            "SELECT COUNT(*) FROM issue_case WHERE id=7 AND difference_id=7 AND legacy_exception_id=7 AND legacy_transfer_check_id=7"
                +" AND reported_parcel_id=101 AND linked_parcel_id=101 AND transfer_item_id=701 AND observed_waybill_no='00WRONG'"
                +" AND status='OPEN' AND last_handover_event_id=2101 AND discovered_at='2026-12-01 09:03:00.121212'"
                +" AND reported_at='2026-12-01 09:03:00.343434' AND reporter_employee_id=21 AND report_operation_id=1012",
            "SELECT COUNT(*) FROM issue_action WHERE id=41 AND issue_id=7 AND event_id=2201 AND resolved_parcel_id=102"
                +" AND resolved_transfer_batch_id=30 AND resolved_transfer_item_id=702 AND operation_receipt_id=1013",
            "SELECT COUNT(*) FROM issue_case WHERE id=8 AND difference_id=8 AND kind='MISSING' AND status='OPEN'"
                +" AND last_handover_event_id=2103 AND linked_parcel_id=103",
            "SELECT COUNT(*) FROM issue_case WHERE category='INBOUND' AND quarantine_id=8 AND kind='DAMAGED'"
                +" AND initial_receipt_id=71 AND status='DAMAGED_CLOSED' AND linked_parcel_id=104",
            "SELECT COUNT(*) FROM issue_action WHERE action_type='INBOUND_REVIEW' AND legacy_review_quarantine_id=8"
                +" AND event_id=2003 AND resolved_receipt_id=71 AND decision='WRITEOFF' AND target_batch_id IS NULL",
            "SELECT COUNT(*) FROM issue_case WHERE id=9 AND category='TRANSFER' AND difference_id=9 AND kind='DAMAGED'"
                +" AND status='OPEN' AND last_handover_event_id=2203 AND version=1",
            "SELECT COUNT(*) FROM issue_action WHERE id=44 AND action_type='TRANSFER_RETURN_CARRIED' AND actor_employee_id=15"
                +" AND event_id=2202 AND resolved_transfer_item_id=704 AND operation_receipt_id=1014",
            "SELECT COUNT(*) FROM issue_case WHERE id=11 AND category='LEGACY' AND kind='DAMAGED' AND status='APPROVED_CONTINUE'"
                +" AND transfer_batch_id IS NULL AND difference_id IS NULL",
            "SELECT COUNT(*) FROM issue_action WHERE id=56 AND issue_id=11 AND action_type='RECIPIENT_APPROVED_CONTINUE'",
            "SELECT COUNT(*) FROM issue_case WHERE id=12 AND category='LEGACY' AND kind='HOME_DELIVERY_REQUESTED'",
            "SELECT COUNT(*) FROM issue_case c JOIN issue_action a ON a.issue_id=c.id WHERE c.id=13 AND c.category='RETENTION'"
                +" AND a.actor_employee_id IS NULL AND a.operation_receipt_id IS NULL AND a.event_id IS NULL",
            "SELECT COUNT(*) FROM issue_case c JOIN issue_action a ON a.issue_id=c.id WHERE c.id=14 AND c.category='INTERCEPT'"
                +" AND a.actor_employee_id IS NULL AND a.operation_receipt_id=1019 AND a.event_id=2302",
            "SELECT COUNT(*) FROM issue_case WHERE id=15 AND category='DELIVERY' AND handler_employee_id=12"
                +" AND responsible_employee_id=11 AND due_at='2026-12-01 14:05:00.654321' AND version=3",
            "SELECT COUNT(*) FROM issue_case WHERE id=16 AND difference_id=10 AND kind='WRONG' AND observed_waybill_no='00OUT'"
                +" AND transfer_item_id IS NULL AND linked_parcel_id IS NULL AND reported_parcel_id IS NULL",
            "SELECT COUNT(*) FROM issue_action WHERE id=51 AND issue_id=16 AND event_id IS NULL AND operation_receipt_id=1016"
                +" AND resolved_parcel_id IS NULL AND resolved_transfer_item_id IS NULL AND resolved_waybill_no='00OUT'",
            "SELECT COUNT(*) FROM issue_case WHERE quarantine_id=9 AND active_quarantine_parcel_id=111",
            "SELECT COUNT(*) FROM issue_action WHERE legacy_review_quarantine_id=10 AND decision='RETURN'"
                +" AND event_id IS NULL AND resolved_receipt_id IS NULL AND resolved_parcel_id IS NULL"
        )) assertEquals(1,count(j,evidence),evidence);
        assertEquals(0,count(j,"SELECT COUNT(*) FROM issue_action WHERE issue_id=8 AND action_type LIKE 'TRANSFER_RETURN_%'"));

        // Alias domains stay distinct even for new records. A real future alias is explicitly persisted in the write transaction.
        j.sql("""
            INSERT INTO issue_case(network_id,category,kind,status,discovered_phase,discovered_unit_id,handling_unit_id,discovered_at)
            VALUES(1,'LEGACY','HISTORY','OPEN','IMPORT',1,1,NOW(6))
            """).update();
        assertEquals(1,count(j,"SELECT COUNT(*) FROM issue_case WHERE kind='HISTORY' AND id>9003"));
        for (String invalid:List.of(
            "UPDATE issue_case SET reported_parcel_id=105 WHERE quarantine_id=7",
            "UPDATE issue_case SET transfer_item_id=705 WHERE difference_id=7",
            "UPDATE issue_action SET resolved_transfer_item_id=701 WHERE id=41",
            "UPDATE issue_action SET resolved_transfer_batch_id=31 WHERE id=41",
            "UPDATE issue_action SET event_id=2101 WHERE id=41",
            "UPDATE issue_case SET quarantine_id=8 WHERE quarantine_id=7",
            "UPDATE issue_case SET difference_id=8 WHERE difference_id=7"
        )) assertThrows(RuntimeException.class,()->j.sql(invalid).update(),invalid);
    }

    @ParameterizedTest
    @ValueSource(strings={
        "UPDATE transfer_check SET item_id=705 WHERE id=7",
        "UPDATE transfer_check SET observed_waybill_no='00EXPECTED' WHERE id=7",
        "UPDATE inbound_quarantine_review SET status='RETURNED' WHERE quarantine_id=7",
        "UPDATE exception_action SET exception_id=8 WHERE id=41",
        "UPDATE exception_action SET details=JSON_SET(details,'$.operationReceiptId','1017') WHERE id=51",
        "UPDATE parcel_exception SET discovered_unit_id=99 WHERE id=15"
    })
    void rejectsConflictingOldEvidenceBeforeAnyDdl(String corrupt) {
        var db=db();
        migrate(db,"53");
        var j=JdbcClient.create(db);
        seed(j);
        assertEquals(1,j.sql(corrupt).update());
        var snapshot=schemaSnapshot(j);
        var failure=assertThrows(FlywayException.class,()->migrate(db,"54"));
        assertTrue(messages(failure).contains("V54 issue merge refused"),messages(failure));
        assertEquals(snapshot,schemaSnapshot(j));
        assertEquals(5,count(j,sourceTables()));
    }

    @ParameterizedTest
    @ValueSource(strings={"CREATE TABLE issue_case (id BIGINT PRIMARY KEY)","DROP TABLE transfer_check"})
    void refusesPartialStateWithoutDroppingAnyFurtherTable(String partial) {
        var db=db();
        migrate(db,"53");
        var j=JdbcClient.create(db);
        j.sql(partial).update();
        var snapshot=schemaSnapshot(j);
        var failure=assertThrows(FlywayException.class,()->migrate(db,"54"));
        assertTrue(messages(failure).contains("not a clean V53 schema"),messages(failure));
        assertEquals(snapshot,schemaSnapshot(j));
    }

    private static void seed(JdbcClient j) {
        for (String sql:List.of(
            """
            INSERT INTO org_unit(id,kind,parent_id,code,name,timezone) VALUES
                (1,'NETWORK',NULL,'V54-N1','Network 1','Asia/Shanghai'),
                (2,'NETWORK',NULL,'V54-N2','Network 2','Asia/Shanghai'),
                (20,'PICKUP_STATION',1,'V54-S1','Station 1','Asia/Shanghai'),
                (99,'PICKUP_STATION',2,'V54-S2','Station 2','Asia/Shanghai')
            """,
            """
            INSERT INTO employee(id,network_id,unit_id,role_code,login_name,password_hash,login_status,
                must_change_password,session_version,employee_no,display_name,employment_active,legacy_worker_id,legacy_worker_kind)
            VALUES (11,1,1,'NETWORK_OPERATOR','v54scan','hash','ACTIVE',FALSE,0,NULL,NULL,NULL,NULL,NULL),
                   (12,1,1,'NETWORK_DISPATCHER','v54dispatch','hash','ACTIVE',FALSE,0,NULL,NULL,NULL,NULL,NULL),
                   (21,1,20,'PICKUP_STATION_LEADER','v54station','hash','ACTIVE',FALSE,0,NULL,NULL,NULL,NULL,NULL),
                   (15,1,1,'NETWORK_TRANSFER_DRIVER','v54driver','hash','DISABLED',FALSE,0,'D-1','Old driver',TRUE,515,'TRANSFER_DRIVER')
            """,
            """
            INSERT INTO inbound_batch(id,network_id,source_system,source_batch_no,source_fingerprint,imported_by,imported_at)
            VALUES (10,1,'TEST','V54-original',UNHEX(REPEAT('cc',32)),12,'2026-12-01 08:00:00'),
                   (11,1,'TEST','V54-verified',UNHEX(REPEAT('dd',32)),12,'2026-12-01 08:00:00')
            """,
            """
            INSERT INTO parcel(id,network_id,waybill_no,stage,holder_kind,holder_unit_id,created_at,updated_at)
            VALUES (101,1,'00EXPECTED','IN_TRANSFER','NETWORK',1,NOW(6),NOW(6)),
                   (102,1,'00WRONG','STATION_RETURNED','NETWORK',1,NOW(6),NOW(6)),
                   (103,1,'00MISSING','IN_TRANSFER','NETWORK',1,NOW(6),NOW(6)),
                   (104,1,'00DAMAGE','DAMAGED_CLOSED',NULL,NULL,NOW(6),NOW(6)),
                   (105,1,'00a','IN_STATION','NETWORK',1,NOW(6),NOW(6)),
                   (106,1,'00REJECT','STATION_RETURNED','NETWORK',1,NOW(6),NOW(6)),
                   (107,1,'00PROBLEM','IN_STATION','NETWORK',1,NOW(6),NOW(6)),
                   (108,1,'00HOME','IN_STATION','NETWORK',1,NOW(6),NOW(6)),
                   (109,1,'00RETENTION','IN_STATION','NETWORK',1,NOW(6),NOW(6)),
                   (110,1,'00INTERCEPT','IN_STATION','NETWORK',1,NOW(6),NOW(6)),
                   (111,1,'00UNLISTED','QUARANTINED','NETWORK',1,NOW(6),NOW(6))
            """,
            """
            INSERT INTO inbound_expected(network_id,batch_id,parcel_id,imported_at)
            VALUES (1,10,104,'2026-12-01 08:00:00'),(1,11,105,'2026-12-01 08:00:00')
            """,
            """
            INSERT INTO operation_receipt(id,actor_type,actor_id,command,operation_key,request_hash,result,committed_at)
            VALUES
              (1001,'EMPLOYEE',11,'INBOUND_QUARANTINE','Q1',UNHEX(REPEAT('01',32)),JSON_OBJECT('quarantineId','7'),NOW(6)),
              (1002,'EMPLOYEE',12,'INBOUND_QUARANTINE_REVIEW','QR1',UNHEX(REPEAT('02',32)),JSON_OBJECT('quarantineId','7','receiptId','70'),NOW(6)),
              (1003,'EMPLOYEE',11,'INBOUND_QUARANTINE','Q2',UNHEX(REPEAT('03',32)),JSON_OBJECT('quarantineId','8'),NOW(6)),
              (1004,'EMPLOYEE',12,'INBOUND_QUARANTINE_REVIEW','QR2',UNHEX(REPEAT('04',32)),JSON_OBJECT('quarantineId','8','receiptId','71'),NOW(6)),
              (1005,'EMPLOYEE',11,'INBOUND_QUARANTINE','Q3',UNHEX(REPEAT('05',32)),JSON_OBJECT('quarantineId','9'),NOW(6)),
              (1006,'EMPLOYEE',11,'INBOUND_QUARANTINE','Q4',UNHEX(REPEAT('06',32)),JSON_OBJECT('quarantineId','10'),NOW(6)),
              (1007,'EMPLOYEE',12,'INBOUND_QUARANTINE_REVIEW','QR4',UNHEX(REPEAT('07',32)),JSON_OBJECT('quarantineId','10','receiptId',NULL),NOW(6)),
              (1010,'EMPLOYEE',12,'STATION_TRANSFER_PUBLISH','PUB',UNHEX(REPEAT('10',32)),JSON_OBJECT('batchId','30'),NOW(6)),
              (1011,'EMPLOYEE',11,'STATION_TRANSFER_LOAD','SENT',UNHEX(REPEAT('11',32)),JSON_OBJECT('batchId','30'),NOW(6)),
              (1012,'EMPLOYEE',21,'STATION_TRANSFER_ARRIVAL','DIFF',UNHEX(REPEAT('12',32)),JSON_OBJECT('differenceId','7'),NOW(6)),
              (1013,'EMPLOYEE',11,'TRANSFER_RETURN_RECEIVED','BACK1',UNHEX(REPEAT('13',32)),JSON_OBJECT('differenceId','7'),NOW(6)),
              (1014,'EMPLOYEE',15,'TRANSFER_RETURN_CARRIED','CARRY2',UNHEX(REPEAT('14',32)),JSON_OBJECT('differenceId','9'),NOW(6)),
              (1015,'EMPLOYEE',11,'TRANSFER_RETURN_RECEIVED','BACK2',UNHEX(REPEAT('15',32)),JSON_OBJECT('differenceId','9'),NOW(6)),
              (1016,'EMPLOYEE',11,'TRANSFER_RETURN_RECEIVED','BACK3',UNHEX(REPEAT('16',32)),JSON_OBJECT('differenceId','10'),NOW(6)),
              (1017,'EMPLOYEE',11,'DELIVERY_FAILED','FAIL',UNHEX(REPEAT('17',32)),JSON_OBJECT('exceptionId','15'),NOW(6)),
              (1019,'WEBHOOK',1,'INTERCEPT_REFUND','HOOK',UNHEX(REPEAT('19',32)),JSON_OBJECT('exceptionId','14'),NOW(6))
            """,
            """
            INSERT INTO transfer_batch(id,network_id,target_unit_id,batch_no,status,published_by,published_at,version)
            VALUES (30,1,20,'V54-closed','CLOSED',12,'2026-12-01 09:00:00',4),
                   (31,1,20,'V54-old','CLOSED',12,'2026-11-30 09:00:00',3)
            """,
            """
            INSERT INTO transfer_item(id,batch_id,parcel_id,network_id,target_station_id,authorization_status,authorization_version)
            VALUES (701,30,101,1,20,'ACTIVE',0),(702,30,102,1,20,'ACTIVE',0),(703,30,103,1,20,'ACTIVE',0),
                   (704,30,106,1,20,'ACTIVE',0),(705,31,101,1,20,'LEGACY_UNMAPPED',NULL)
            """,
            """
            INSERT INTO parcel_event(id,parcel_id,event_type,actor_employee_id,actor_unit_id,
                operation_receipt_id,occurred_at,details,transfer_item_id)
            VALUES
              (2001,105,'INBOUND_RECEIVED',12,1,1002,'2026-12-01 08:05:00.234567',JSON_OBJECT('batchId','11'),NULL),
              (2002,104,'INBOUND_QUARANTINED',11,1,1003,'2026-12-01 08:07:00',JSON_OBJECT('batchId','10'),NULL),
              (2003,104,'INBOUND_DAMAGE_CLOSED',12,1,1004,'2026-12-01 08:08:00',JSON_OBJECT('quarantineId','8'),NULL),
              (2051,101,'STATION_TRANSFER_AUTHORIZED',12,1,1010,'2026-12-01 09:00:00',JSON_OBJECT('batchId','30','transferItemId','701','targetUnitId','20'),701),
              (2052,102,'STATION_TRANSFER_AUTHORIZED',12,1,1010,'2026-12-01 09:00:00',JSON_OBJECT('batchId','30','transferItemId','702','targetUnitId','20'),702),
              (2053,103,'STATION_TRANSFER_AUTHORIZED',12,1,1010,'2026-12-01 09:00:00',JSON_OBJECT('batchId','30','transferItemId','703','targetUnitId','20'),703),
              (2054,106,'STATION_TRANSFER_AUTHORIZED',12,1,1010,'2026-12-01 09:00:00',JSON_OBJECT('batchId','30','transferItemId','704','targetUnitId','20'),704),
              (2101,101,'STATION_TRANSFER_SENT',11,1,1011,'2026-12-01 09:01:00',JSON_OBJECT('batchId','30','transferItemId','701'),701),
              (2102,102,'STATION_TRANSFER_SENT',11,1,1011,'2026-12-01 09:01:00',JSON_OBJECT('batchId','30','transferItemId','702'),702),
              (2103,103,'STATION_TRANSFER_SENT',11,1,1011,'2026-12-01 09:01:00',JSON_OBJECT('batchId','30','transferItemId','703'),703),
              (2104,106,'STATION_TRANSFER_SENT',11,1,1011,'2026-12-01 09:01:00',JSON_OBJECT('batchId','30','transferItemId','704','approvalId','11','approvalActionId','56'),704),
              (2201,102,'TRANSFER_RETURN_RECEIVED',11,1,1013,'2026-12-01 09:10:00',JSON_OBJECT('operationReceiptId','1013','waybillNo','00WRONG'),702),
              (2202,106,'TRANSFER_RETURN_CARRIED',15,1,1014,'2026-12-01 09:11:00',JSON_OBJECT('operationReceiptId','1014','waybillNo','00REJECT'),NULL),
              (2203,106,'TRANSFER_RETURN_RECEIVED',11,1,1015,'2026-12-01 09:12:00',JSON_OBJECT('operationReceiptId','1015','waybillNo','00REJECT'),704),
              (2301,107,'DELIVERY_FAILED',11,1,1017,'2026-12-01 13:05:00',JSON_OBJECT('reasonCode','WRONG_ADDRESS'),NULL),
              (2302,110,'INTERCEPT_REFUND',NULL,1,1019,'2026-12-01 13:07:00',JSON_OBJECT('exceptionId','14'),NULL)
            """,
            """
            INSERT INTO custody_handover(event_id,from_kind,from_unit_id,from_employee_id,to_kind,to_unit_id,to_employee_id,condition_code)
            VALUES (2101,'NETWORK',1,NULL,'NETWORK',1,NULL,'NORMAL'),
                   (2102,'NETWORK',1,NULL,'NETWORK',1,NULL,'NORMAL'),
                   (2103,'NETWORK',1,NULL,'NETWORK',1,NULL,'NORMAL'),
                   (2104,'NETWORK',1,NULL,'WORKER',NULL,15,'IN_PERSON_INSPECTION'),
                   (2201,'NETWORK',1,NULL,'NETWORK',1,NULL,'WRONG'),
                   (2203,'WORKER',NULL,15,'NETWORK',1,NULL,'DAMAGED')
            """,
            """
            UPDATE transfer_item
            SET authorization_event_id=2051+(id-701),sent_event_id=2101+(id-701),
                returned_event_id=CASE id WHEN 702 THEN 2201 WHEN 704 THEN 2203 END,
                release_event_id=CASE id WHEN 702 THEN 2201 WHEN 704 THEN 2203 END,
                authorization_status=CASE WHEN id IN (702,704) THEN 'RELEASED' ELSE 'USED' END,
                authorization_version=1
            WHERE id BETWEEN 701 AND 704
            """,
            """
            INSERT INTO inbound_receipt(id,network_id,batch_id,parcel_id,scan_event_id,received_by_employee_id,received_at)
            VALUES (70,1,11,105,2001,12,'2026-12-01 08:05:00.234567'),
                   (71,1,10,104,2002,11,'2026-12-01 08:07:00')
            """,
            """
            INSERT INTO inbound_quarantine(id,batch_id,parcel_id,receipt_id,waybill_no,temporary_no,kind,
                status,note,evidence_ref,reported_by,reported_at,operation_receipt_id)
            VALUES (7,10,NULL,NULL,NULL,'00TEMP','MISSING_LABEL','RELEASED','raw label ','photo:X ',11,'2026-12-01 08:01:00.112233',1001),
                   (8,10,104,71,'00DAMAGE',NULL,'DAMAGED','DAMAGED_CLOSED','raw damage','Photo:D',11,'2026-12-01 08:07:00',1003),
                   (9,10,111,NULL,'00UNLISTED',NULL,'UNLISTED','UPSTREAM_REVIEW','raw unlisted',NULL,11,'2026-12-01 08:09:00',1005),
                   (10,10,NULL,NULL,NULL,'00TEMP2','MISSING_LABEL','RETURNED','unknown label',NULL,11,'2026-12-01 08:10:00',1006)
            """,
            """
            INSERT INTO inbound_quarantine_review(quarantine_id,operation_receipt_id,status,parcel_id,receipt_id,
                target_batch_id,waybill_no,evidence,verified_at,reviewed_at,reviewed_by)
            VALUES (7,1002,'RELEASED',105,70,11,'00a','verified:actual ','2026-12-01 08:04:00.123456','2026-12-01 08:05:00.234567',12),
                   (8,1004,'DAMAGED_CLOSED',104,71,NULL,'00DAMAGE','verified:writeoff','2026-12-01 08:07:30','2026-12-01 08:08:00',12),
                   (10,1007,'RETURNED',NULL,NULL,NULL,NULL,'verified:return','2026-12-01 08:11:00','2026-12-01 08:11:00',12)
            """,
            """
            INSERT INTO parcel_exception(id,network_id,parcel_id,temp_no,inbound_batch_id,transfer_batch_id,kind,discovered_phase,
                discovered_unit_id,last_handover_event_id,responsible_unit_id,responsible_employee_id,handling_unit_id,
                handler_id,status,discovered_at,due_at,version)
            VALUES
              (7,1,101,NULL,NULL,30,'WRONG','STATION_ARRIVAL',20,2101,1,NULL,1,NULL,'OPEN','2026-12-01 09:03:00.121212',NULL,0),
              (8,1,103,NULL,NULL,30,'MISSING','STATION_ARRIVAL',20,2103,1,NULL,1,NULL,'OPEN','2026-12-01 09:04:00',NULL,0),
              (9,1,106,NULL,NULL,30,'DAMAGED','STATION_ARRIVAL',20,2203,1,NULL,1,NULL,'OPEN','2026-12-01 09:05:00',NULL,1),
              (11,1,106,NULL,NULL,NULL,'DAMAGED','OUTER_PACKAGING',1,NULL,1,NULL,1,NULL,'APPROVED_CONTINUE','2026-12-01 08:50:00',NULL,1),
              (12,1,108,NULL,NULL,NULL,'HOME_DELIVERY_REQUESTED','STATION_PICKUP',20,NULL,NULL,NULL,1,NULL,'OPEN','2026-12-01 08:55:00',NULL,0),
              (13,1,109,NULL,NULL,NULL,'RETENTION_6H_UNASSIGNED','DELAY_ALERT',1,NULL,NULL,NULL,1,NULL,'OPEN','2026-12-01 12:00:00',NULL,0),
              (14,1,110,NULL,NULL,NULL,'INTERCEPT_REFUND','IN_STATION',1,NULL,NULL,NULL,1,NULL,'OPEN','2026-12-01 13:07:00',NULL,0),
              (15,1,107,'00TEMP',10,NULL,'DELIVERY_PROBLEM','OUT_FOR_DELIVERY',1,NULL,1,11,1,12,'OPEN','2026-12-01 13:05:00','2026-12-01 14:05:00.654321',3),
              (16,1,NULL,NULL,NULL,30,'WRONG','STATION_ARRIVAL',20,NULL,1,NULL,1,NULL,'OPEN','2026-12-01 09:06:00',NULL,0)
            """,
            """
            INSERT INTO transfer_check(id,batch_id,item_id,parcel_id,observed_waybill_no,difference_type,exception_id,
                operation_receipt_id,checked_by,checked_at)
            VALUES (7,30,701,101,'00WRONG','WRONG',7,1012,21,'2026-12-01 09:03:00.343434'),
                   (8,30,703,103,NULL,'MISSING',8,1012,21,'2026-12-01 09:04:00'),
                   (9,30,704,106,NULL,'DAMAGED',9,1012,21,'2026-12-01 09:05:00'),
                   (10,30,NULL,NULL,'00OUT','WRONG',16,1012,21,'2026-12-01 09:06:00')
            """,
            """
            INSERT INTO exception_action(id,exception_id,event_id,action_type,actor_id,acted_at,reason,details)
            VALUES
              (40,7,NULL,'STATION_ARRIVAL_REJECTED',21,'2026-12-01 09:03:00.343434','observed B',JSON_OBJECT('batchId','30','observedWaybillNo','00WRONG')),
              (41,7,2201,'TRANSFER_RETURN_RECEIVED',11,'2026-12-01 09:10:00','physical B',JSON_OBJECT('operationReceiptId','1013','waybillNo','00WRONG')),
              (42,8,NULL,'STATION_ARRIVAL_REJECTED',21,'2026-12-01 09:04:00','missing',JSON_OBJECT('batchId','30')),
              (43,9,NULL,'STATION_ARRIVAL_REJECTED',21,'2026-12-01 09:05:00','damage',JSON_OBJECT('batchId','30')),
              (44,9,2202,'TRANSFER_RETURN_CARRIED',15,'2026-12-01 09:11:00','carried by driver',JSON_OBJECT('operationReceiptId','1014','waybillNo','00REJECT')),
              (45,9,2203,'TRANSFER_RETURN_RECEIVED',11,'2026-12-01 09:12:00','physical damage return',JSON_OBJECT('operationReceiptId','1015','waybillNo','00REJECT')),
              (46,12,NULL,'HOME_DELIVERY_REQUESTED',21,'2026-12-01 08:55:00','retired request',JSON_OBJECT()),
              (47,13,NULL,'RETENTION_ALERT',NULL,'2026-12-01 12:00:00','aged',JSON_OBJECT('outboxId','88')),
              (48,14,2302,'WEBHOOK_RECEIVED',NULL,'2026-12-01 13:07:00','refund',JSON_OBJECT('requestHash','fixture')),
              (49,15,2301,'REPORTED',11,'2026-12-01 13:05:00','WRONG_ADDRESS',JSON_OBJECT('reasonCode','WRONG_ADDRESS')),
              (50,16,NULL,'STATION_ARRIVAL_REJECTED',21,'2026-12-01 09:06:00','outside batch',JSON_OBJECT('batchId','30','observedWaybillNo','00OUT')),
              (51,16,NULL,'TRANSFER_RETURN_RECEIVED',11,'2026-12-01 09:13:00','outside-batch physical observation',JSON_OBJECT('operationReceiptId','1016','waybillNo','00OUT')),
              (56,11,NULL,'RECIPIENT_APPROVED_CONTINUE',12,'2026-12-01 08:50:00','original consent',JSON_OBJECT('damageScope','OUTER_PACKAGING','evidenceRef','original-proof'))
            """,
            "ALTER TABLE transfer_check AUTO_INCREMENT=9000",
            "ALTER TABLE exception_action AUTO_INCREMENT=600"
        )) j.sql(sql).update();
    }

    private static String sourceTables() {
        return """
            SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()
              AND table_name IN ('inbound_quarantine','inbound_quarantine_review','parcel_exception','transfer_check','exception_action')
            """;
    }

    private static List<String> schemaSnapshot(JdbcClient j) {
        return j.sql("""
            SELECT CONCAT_WS(':','column',table_name,column_name,column_type,is_nullable) AS item
            FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name<>'flyway_schema_history'
            UNION ALL
            SELECT CONCAT_WS(':','index',table_name,index_name,seq_in_index,column_name)
            FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name<>'flyway_schema_history'
            UNION ALL
            SELECT CONCAT_WS(':','constraint',table_name,constraint_name,constraint_type)
            FROM information_schema.table_constraints WHERE constraint_schema=DATABASE() AND table_name<>'flyway_schema_history'
            ORDER BY item
            """).query(String.class).list();
    }

    private static List<String> history(JdbcClient j) {
        return j.sql("""
            SELECT CONCAT_WS(':','event',id,parcel_id,event_type,COALESCE(CAST(actor_employee_id AS CHAR),'NULL'),
                actor_unit_id,operation_receipt_id,occurred_at,CAST(details AS CHAR),COALESCE(CAST(transfer_item_id AS CHAR),'NULL')) AS fact
            FROM parcel_event
            UNION ALL
            SELECT CONCAT_WS(':','custody',event_id,from_kind,COALESCE(CAST(from_unit_id AS CHAR),'NULL'),
                COALESCE(CAST(from_employee_id AS CHAR),'NULL'),to_kind,COALESCE(CAST(to_unit_id AS CHAR),'NULL'),
                COALESCE(CAST(to_employee_id AS CHAR),'NULL'),condition_code) FROM custody_handover
            UNION ALL
            SELECT CONCAT_WS(':','operation',id,actor_type,actor_id,command,operation_key,HEX(request_hash),
                CAST(result AS CHAR),committed_at) FROM operation_receipt
            UNION ALL
            SELECT CONCAT_WS(':','item',id,authorization_status,authorization_version,sent_event_id,
                COALESCE(CAST(returned_event_id AS CHAR),'NULL')) FROM transfer_item
            ORDER BY fact
            """).query(String.class).list();
    }

    private static DriverManagerDataSource db() {
        var details=new TestcontainersConfiguration().mysqlConnectionDetails();
        return new DriverManagerDataSource(details.getJdbcUrl(),details.getUsername(),details.getPassword());
    }

    private static void migrate(DriverManagerDataSource db,String version) {
        Flyway.configure().dataSource(db).target(version).load().migrate();
    }

    private static int count(JdbcClient j,String sql) { return j.sql(sql).query(Integer.class).single(); }

    private static String messages(Throwable failure) {
        var messages=new StringBuilder();
        for (var t=failure;t!=null;t=t.getCause()) messages.append(t.getMessage()).append('\n');
        return messages.toString();
    }
}
