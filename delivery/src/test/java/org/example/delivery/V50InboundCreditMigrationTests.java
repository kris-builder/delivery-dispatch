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

class V50InboundCreditMigrationTests {
    @Test
    void freshSchemaHasTwentyNineBusinessTables() {
        var db=db();
        migrate(db,"50");
        var j=JdbcClient.create(db);
        assertEquals(29,count(j,"""
            SELECT COUNT(*) FROM information_schema.tables
            WHERE table_schema=DATABASE() AND table_type='BASE TABLE' AND table_name<>'flyway_schema_history'
            """));
        assertEquals(0,count(j,"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='sort_credit'"));
    }

    @Test
    void preservesActualActorsTimeReplayAndVoidedOrUncreditedReceipts() {
        var db=db();
        migrate(db,"49");
        var j=JdbcClient.create(db);
        seed(j);
        var history=history(j);
        migrate(db,"50");
        assertEquals(history,history(j));
        assertEquals(6,count(j,"SELECT COUNT(*) FROM inbound_receipt"));
        assertEquals(5,count(j,"SELECT COUNT(*) FROM inbound_expected WHERE network_id=1"));
        assertEquals(4,count(j,"SELECT COUNT(*) FROM inbound_receipt WHERE credited_employee_id IS NOT NULL"));
        assertEquals(3,count(j,"SELECT COUNT(*) FROM inbound_receipt WHERE credited_employee_id IS NOT NULL AND voided_at IS NULL"));
        for (String sql:List.of(
            "SELECT COUNT(*) FROM inbound_receipt WHERE id=1 AND network_id=1 AND received_by_employee_id=11 AND credited_employee_id=11 AND credit_event_id=101 AND credit_void_event_id=102 AND void_event_id=102 AND credited_at='2026-12-01 08:10:00.123456' AND active_parcel_id IS NULL",
            "SELECT COUNT(*) FROM inbound_receipt WHERE id=6 AND parcel_id=1 AND active_parcel_id=1 AND scan_event_id=103 AND credit_event_id=103 AND credit_void_event_id IS NULL",
            "SELECT COUNT(*) FROM inbound_receipt WHERE id=2 AND received_by_employee_id=11 AND credited_employee_id=12 AND scan_event_id=201 AND credit_event_id=202 AND matched_area_id IS NULL",
            "SELECT COUNT(*) FROM inbound_receipt WHERE id=3 AND received_by_employee_id=13 AND credited_employee_id=12 AND scan_event_id=301 AND credit_event_id=301",
            "SELECT COUNT(*) FROM inbound_receipt WHERE id=4 AND credited_employee_id IS NULL AND credit_event_id IS NULL AND credited_at IS NULL AND credit_void_event_id IS NULL",
            "SELECT COUNT(*) FROM inbound_receipt WHERE id=5 AND credited_employee_id IS NULL AND void_event_id=502 AND credit_void_event_id IS NULL"
        )) assertEquals(1,count(j,sql),sql);
        // Constraints must reject malformed future writes instead of turning them into valid credits.
        for (String invalid: List.of(
            "UPDATE inbound_receipt SET credit_void_event_id=103 WHERE id=6",
            "UPDATE inbound_receipt SET credited_employee_id=99 WHERE id=2",
            "UPDATE inbound_receipt SET credit_event_id=301 WHERE id=2",
            "UPDATE inbound_receipt SET credited_at=NULL WHERE id=3",
            "UPDATE inbound_receipt SET voided_at=NULL WHERE id=1",
            "UPDATE inbound_expected SET network_id=2 WHERE batch_id=1 AND parcel_id=2"
        )) assertThrows(RuntimeException.class,()->j.sql(invalid).update(),invalid);
    }

    @ParameterizedTest
    @ValueSource(strings={
        "UPDATE sort_credit SET employee_id=99 WHERE receipt_id=2",
        "UPDATE sort_credit SET source_event_id=301 WHERE receipt_id=2",
        "UPDATE sort_credit SET employee_id=11 WHERE receipt_id=3",
        "UPDATE sort_credit SET void_event_id=NULL WHERE receipt_id=1",
        "UPDATE inbound_receipt SET received_by=13 WHERE id=2",
        "DELETE FROM inbound_expected WHERE batch_id=1 AND parcel_id=2"
    })
    void rejectsUnverifiedHistoryBeforeAnySchemaChange(String corruption) {
        var db=db();
        migrate(db,"49");
        var j=JdbcClient.create(db);
        seed(j);
        assertEquals(1,j.sql(corruption).update());
        var failure=assertThrows(FlywayException.class,()->migrate(db,"50"));
        assertTrue(failure.toString().contains("V50") || failure.getCause()!=null);
        assertEquals(1,count(j,"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='sort_credit'"));
        assertEquals(0,count(j,"SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='inbound_receipt' AND column_name='network_id'"));
    }

    @ParameterizedTest
    @ValueSource(strings={
        "ALTER TABLE inbound_batch ADD CONSTRAINT uq_inbound_batch_network_id UNIQUE(network_id,id)",
        "ALTER TABLE inbound_expected ADD COLUMN network_id BIGINT NULL",
        "ALTER TABLE inbound_receipt ADD COLUMN credited_at DATETIME(6) NULL",
        "ALTER TABLE inbound_receipt DROP FOREIGN KEY fk_v49_inbound_receipt_received_by",
        "DROP TABLE sort_credit"
    })
    void rejectsPartialSchemaBeforeAnyAdditionalDdl(String partial) {
        var db=db();
        migrate(db,"49");
        var j=JdbcClient.create(db);
        j.sql(partial).update();
        var before=schemaSnapshot(j);
        var failure=assertThrows(FlywayException.class,()->migrate(db,"50"));
        String messages="";
        for (Throwable t=failure; t!=null; t=t.getCause()) messages+=" "+t.getMessage();
        assertTrue(messages.contains("not a clean V49 schema"), messages);
        assertTrue(messages.contains("verified V49 backup"), messages);
        assertEquals(before,schemaSnapshot(j));
    }

    private static List<String> schemaSnapshot(JdbcClient j) {
        return j.sql("""
            SELECT CONCAT('column:',table_name,':',column_name) AS item
            FROM information_schema.columns WHERE table_schema=DATABASE()
                AND table_name IN ('inbound_batch','parcel','parcel_event','inbound_expected','inbound_receipt','sort_credit')
            UNION ALL
            SELECT CONCAT('index:',table_name,':',index_name,':',seq_in_index)
            FROM information_schema.statistics WHERE table_schema=DATABASE()
                AND table_name IN ('inbound_batch','parcel','parcel_event','inbound_expected','inbound_receipt','sort_credit')
            UNION ALL
            SELECT CONCAT('constraint:',table_name,':',constraint_name)
            FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
                AND table_name IN ('inbound_batch','parcel','parcel_event','inbound_expected','inbound_receipt','sort_credit')
            ORDER BY item
            """).query(String.class).list();
    }

    private static List<String> history(JdbcClient j) {
        return j.sql("""
            SELECT CONCAT('event:',id,':',CAST(details AS CHAR)) AS evidence FROM parcel_event
            UNION ALL
            SELECT CONCAT('operation:',id,':',HEX(request_hash),':',CAST(result AS CHAR))
                FROM operation_receipt
            ORDER BY evidence
            """).query(String.class).list();
    }

    private static void seed(JdbcClient j) {
        for (String sql:List.of(
            """
            INSERT INTO org_unit(id,kind,code,name,timezone) VALUES
                (1,'NETWORK','V50-N1','Network1','Asia/Shanghai'),
                (2,'NETWORK','V50-N2','Network2','Asia/Shanghai')
            """,
            """
            INSERT INTO employee(id,network_id,unit_id,role_code,login_name,password_hash,login_status,must_change_password,session_version)
            VALUES (11,1,1,'NETWORK_OPERATOR','v50scan','hash','ACTIVE',FALSE,0),
                   (12,1,1,'NETWORK_OPERATOR','v50sort','hash','DISABLED',FALSE,0),
                   (13,1,1,'NETWORK_DISPATCHER','v50review','hash','ACTIVE',FALSE,0),
                   (99,2,2,'NETWORK_OPERATOR','v50other','hash','ACTIVE',FALSE,0)
            """,
            """
            INSERT INTO inbound_batch(id,network_id,source_system,source_batch_no,source_fingerprint,imported_by,imported_at)
            VALUES(1,1,'TEST','V50-batch',UNHEX(REPEAT('cc',32)),13,'2026-12-01 08:00:00')
            """,
            """
            INSERT INTO parcel(id,network_id,waybill_no,stage,holder_kind,holder_unit_id,created_at,updated_at)
            VALUES (1,1,'V50-1','IN_STATION','NETWORK',1,NOW(6),NOW(6)),(2,1,'V50-2','IN_STATION','NETWORK',1,NOW(6),NOW(6)),
                   (3,1,'V50-3','IN_STATION','NETWORK',1,NOW(6),NOW(6)),(4,1,'V50-4','QUARANTINED','NETWORK',1,NOW(6),NOW(6)),
                   (5,1,'V50-5','EXPECTED',NULL,NULL,NOW(6),NOW(6))
            """,
            """
            INSERT INTO inbound_expected(batch_id,parcel_id,imported_at)
            SELECT 1,id,'2026-12-01 08:00:00' FROM parcel
            """,
            """
            INSERT INTO operation_receipt(id,actor_type,actor_id,command,operation_key,request_hash,result,committed_at)
            VALUES(101,'EMPLOYEE',11,'INBOUND_RECEIPT','scan1',UNHEX(REPEAT('aa',32)),JSON_OBJECT('receiptId','1'),NOW(6)),
                  (102,'EMPLOYEE',13,'INBOUND_RECEIPT_VOID','void1',UNHEX(REPEAT('bb',32)),JSON_OBJECT('receiptId','1'),NOW(6)),
                  (103,'EMPLOYEE',11,'INBOUND_RECEIPT','scan6',UNHEX(REPEAT('aa',32)),JSON_OBJECT('receiptId','6'),NOW(6)),
                  (201,'EMPLOYEE',11,'INBOUND_RECEIPT','scan2',UNHEX(REPEAT('aa',32)),JSON_OBJECT('receiptId','2'),NOW(6)),
                  (202,'EMPLOYEE',12,'MANUAL_AREA_ASSIGNMENT','fill2',UNHEX(REPEAT('aa',32)),JSON_OBJECT('assignedBy','12'),NOW(6)),
                  (300,'EMPLOYEE',12,'INBOUND_QUARANTINE','report3',UNHEX(REPEAT('aa',32)),JSON_OBJECT('reportedBy','12'),NOW(6)),
                  (301,'EMPLOYEE',13,'INBOUND_QUARANTINE_REVIEW','review3',UNHEX(REPEAT('aa',32)),JSON_OBJECT('receiptId','3'),NOW(6)),
                  (401,'EMPLOYEE',11,'INBOUND_QUARANTINE','damage4',UNHEX(REPEAT('aa',32)),JSON_OBJECT('receiptId','4'),NOW(6)),
                  (501,'EMPLOYEE',11,'INBOUND_RECEIPT','scan5',UNHEX(REPEAT('aa',32)),JSON_OBJECT('receiptId','5'),NOW(6)),
                  (502,'EMPLOYEE',13,'INBOUND_RECEIPT_VOID','void5',UNHEX(REPEAT('aa',32)),JSON_OBJECT('receiptId','5'),NOW(6))
            """,
            """
            INSERT INTO parcel_event(id,parcel_id,event_type,actor_employee_id,actor_unit_id,operation_receipt_id,occurred_at,details)
            VALUES(101,1,'INBOUND_RECEIVED',11,1,101,'2026-12-01 08:01:00',JSON_OBJECT('batchId','1')),
                  (102,1,'INBOUND_VOIDED',13,1,102,'2026-12-01 08:20:00',JSON_OBJECT('reason','wrong parcel')),
                  (103,1,'INBOUND_RECEIVED',11,1,103,'2026-12-01 08:30:00',JSON_OBJECT('batchId','1')),
                  (201,2,'INBOUND_RECEIVED',11,1,201,'2026-12-01 08:03:00',JSON_OBJECT('batchId','1')),
                  (202,2,'MANUAL_AREA_ASSIGNED',12,1,202,'2026-12-01 08:31:00',JSON_OBJECT('areaId','7')),
                  (301,3,'INBOUND_RECEIVED',13,1,301,'2026-12-01 08:04:00',JSON_OBJECT('batchId','1')),
                  (401,4,'INBOUND_QUARANTINED',11,1,401,'2026-12-01 08:05:00',JSON_OBJECT('batchId','1')),
                  (501,5,'INBOUND_RECEIVED',11,1,501,'2026-12-01 08:06:00',JSON_OBJECT('batchId','1')),
                  (502,5,'INBOUND_VOIDED',13,1,502,'2026-12-01 08:21:00',JSON_OBJECT('reason','wrong parcel'))
            """,
            """
            INSERT INTO inbound_receipt(id,batch_id,parcel_id,scan_event_id,received_by,received_at,void_event_id,voided_at)
            VALUES(1,1,1,101,11,'2026-12-01 08:01:00',102,'2026-12-01 08:20:00'),
                  (2,1,2,201,11,'2026-12-01 08:03:00',NULL,NULL),
                  (3,1,3,301,13,'2026-12-01 08:04:00',NULL,NULL),
                  (4,1,4,401,11,'2026-12-01 08:05:00',NULL,NULL),
                  (5,1,5,501,11,'2026-12-01 08:06:00',502,'2026-12-01 08:21:00'),
                  (6,1,1,103,11,'2026-12-01 08:30:00',NULL,NULL)
            """,
            """
            INSERT INTO sort_credit(receipt_id,unit_id,employee_id,source_event_id,credited_at,void_event_id)
            VALUES(1,1,11,101,'2026-12-01 08:10:00.123456',102),
                  (2,1,12,202,'2026-12-02 08:31:00.234567',NULL),
                  (3,1,12,301,'2026-12-01 08:04:00',NULL),
                  (6,1,11,103,'2026-12-01 08:30:00',NULL)
            """,
            """
            INSERT INTO inbound_quarantine(id,batch_id,parcel_id,waybill_no,kind,status,note,reported_by,reported_at,operation_receipt_id)
            VALUES(1,1,3,'V50-3','UNLISTED','RELEASED','original operator',12,'2026-12-01 08:01:00',300)
            """,
            """
            INSERT INTO inbound_quarantine_review(quarantine_id,operation_receipt_id,status,parcel_id,receipt_id,target_batch_id,waybill_no,evidence,verified_at,reviewed_at,reviewed_by)
            VALUES(1,301,'RELEASED',3,3,1,'V50-3','verified','2026-12-01 08:03:00','2026-12-01 08:04:00',13)
            """
        )) j.sql(sql).update();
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
