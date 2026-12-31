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

class V49EmployeeReferenceMigrationTests {
    @Test
    void freshDatabaseContractsExactlyTwoLegacyIdentityTables() {
        var db=db();
        migrate(db,"49");
        assertContract(JdbcClient.create(db));
    }

    @Test
    void explicitAccountAndWorkerDomainsPreserveAllReferencesAndHistoricalEvidence() {
        var db=db();
        migrate(db,"47");
        var j=JdbcClient.create(db);
        seed(j);
        migrate(db,"48");
        long profileOnly=j.sql("SELECT id FROM employee WHERE legacy_worker_id=30").query(Long.class).single();
        assertTrue(profileOnly>50);
        // Keep a byte-for-byte canonical MySQL JSON and binary/hash snapshot.
        var immutable=history(j);
        migrate(db,"49");
        assertContract(j);
        assertEquals(immutable,history(j));
        for (String query:List.of(
                "SELECT COUNT(*) FROM delivery_area WHERE id=1 AND fixed_employee_id=10 AND fixed_owner_updated_at='2026-12-01 12:34:56.123456'",
                "SELECT COUNT(*) FROM delivery_area WHERE id=2 AND fixed_employee_id IS NULL AND fixed_owner_updated_at IS NULL",
                "SELECT COUNT(*) FROM parcel WHERE id=1 AND holder_employee_id=10 AND assigned_employee_id=7 AND version=3 AND stage='OUT_FOR_DELIVERY'",
                "SELECT COUNT(*) FROM parcel WHERE id=2 AND holder_employee_id IS NULL AND assigned_employee_id IS NULL",
                "SELECT COUNT(*) FROM parcel_authorization WHERE parcel_id=1 AND authorized_employee_id=7 AND status='USED'",
                "SELECT COUNT(*) FROM custody_handover WHERE event_id=1 AND from_employee_id=31 AND to_employee_id=10",
                "SELECT COUNT(*) FROM parcel_exception WHERE id=1 AND responsible_employee_id="+profileOnly+" AND handler_id=7",
                "SELECT COUNT(*) FROM settlement_ledger WHERE id=1 AND beneficiary_employee_id=10 AND operator_employee_id=7 AND amount=1.23",
                "SELECT COUNT(*) FROM settlement_ledger WHERE id=2 AND beneficiary_employee_id=7 AND operator_employee_id IS NULL AND amount=2.34",
                "SELECT COUNT(*) FROM settlement_reconcile_diff WHERE id=1 AND beneficiary_employee_id="+profileOnly+" AND status='OPEN' AND expected_amount=3.45 AND actual_amount=0",
                "SELECT COUNT(*) FROM courier_leave WHERE id=1 AND employee_id=7 AND created_by=10 AND status='CANCELLED'",
                "SELECT COUNT(*) FROM area_substitute WHERE id=1 AND employee_id=10 AND created_by=7",
                "SELECT COUNT(*) FROM area_rule WHERE id=1 AND updated_by=7",
                "SELECT COUNT(*) FROM inbound_batch WHERE id=1 AND imported_by=10",
                "SELECT COUNT(*) FROM parcel_event WHERE id=1 AND actor_employee_id=7 AND actor_unit_id=1",
                "SELECT COUNT(*) FROM parcel_event WHERE id=2 AND actor_employee_id IS NULL AND actor_unit_id=7",
                "SELECT COUNT(*) FROM inbound_receipt WHERE id=1 AND received_by=10",
                "SELECT COUNT(*) FROM sort_credit WHERE receipt_id=1 AND employee_id=7",
                "SELECT COUNT(*) FROM inbound_quarantine WHERE id=1 AND reported_by=10",
                "SELECT COUNT(*) FROM inbound_quarantine_review WHERE quarantine_id=1 AND reviewed_by=7",
                "SELECT COUNT(*) FROM delivery_agreement WHERE id=1 AND confirmed_by=10",
                "SELECT COUNT(*) FROM transfer_batch WHERE id=1 AND published_by=7",
                "SELECT COUNT(*) FROM transfer_check WHERE id=1 AND checked_by=10",
                "SELECT COUNT(*) FROM exception_action WHERE id=1 AND actor_id=7",
                "SELECT COUNT(*) FROM delivery_proof WHERE id=1 AND uploaded_by=10",
                "SELECT COUNT(*) FROM operation_receipt WHERE id=1 AND actor_type='EMPLOYEE' AND actor_id=7",
                "SELECT COUNT(*) FROM operation_receipt WHERE id=2 AND actor_type='WEBHOOK' AND actor_id=7",
                "SELECT COUNT(*) FROM employee WHERE id=31 AND login_status='DISABLED' AND role_code='NETWORK_TRANSFER_DRIVER' AND employment_active=FALSE",
                "SELECT COUNT(*) FROM employee WHERE id="+profileOnly+" AND login_status='NO_LOGIN' AND legacy_worker_id=30"
        )) assertEquals(1,count(j,query),query);

        // Replacement unique and composite FK constraints must still enforce semantics.
        assertThrows(RuntimeException.class,()->j.sql("UPDATE parcel SET holder_employee_id=40 WHERE id=1").update());
        assertThrows(RuntimeException.class,()->j.sql("UPDATE delivery_area SET fixed_employee_id=NULL WHERE id=1").update());
        assertThrows(RuntimeException.class,()->j.sql("UPDATE courier_leave SET employee_id=NULL WHERE id=1").update());
        assertThrows(RuntimeException.class,()->j.sql("UPDATE settlement_ledger SET beneficiary_employee_id=7 WHERE id=1").update());
        assertThrows(RuntimeException.class,()->j.sql("UPDATE settlement_ledger SET amount=-1 WHERE id=1").update());
        assertEquals(List.of("waybill_no","biz_type","beneficiary_employee_id"),j.sql("""
                SELECT column_name FROM information_schema.statistics WHERE table_schema=DATABASE()
                    AND table_name='settlement_ledger' AND index_name='uq_settlement_ledger_biz'
                    AND non_unique=0 ORDER BY seq_in_index
                """).query(String.class).list());
        assertEquals(List.of("network_id","assigned_employee_id","stage"),j.sql("""
                SELECT column_name FROM information_schema.statistics WHERE table_schema=DATABASE()
                    AND table_name='parcel' AND index_name='ix_parcel_assigned' ORDER BY seq_in_index
                """).query(String.class).list());
    }

    @ParameterizedTest
    @ValueSource(strings={"cross-network-worker","cross-network-account","unknown-actor","stale-mapping"})
    void dirtySourceBlocksBeforeShadowOrDestructiveDdl(String mismatch) {
        var db=db();
        migrate(db,"47");
        var j=JdbcClient.create(db);
        seed(j);
        migrate(db,"48");
        switch(mismatch) {
            case "cross-network-worker" -> j.sql("UPDATE parcel SET assigned_worker_id=40 WHERE id=1").update();
            case "cross-network-account" -> j.sql("UPDATE area_rule SET updated_by=40 WHERE id=1").update();
            case "unknown-actor" -> j.sql("UPDATE operation_receipt SET actor_type='UNKNOWN' WHERE id=1").update();
            case "stale-mapping" -> j.sql("UPDATE employee_account SET session_version=session_version+1 WHERE id=7").update();
            default -> fail(mismatch);
        }
        var error=assertThrows(FlywayException.class,()->migrate(db,"49"));
        String messages="";
        for(Throwable cause=error;cause!=null;cause=cause.getCause()) messages+=cause.getMessage();
        assertTrue(messages.contains("V49 blocked:"),messages);
        assertEquals(2,count(j,"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name IN('worker_profile','employee_account')"));
        assertEquals(0,count(j,"SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='parcel' AND column_name='assigned_employee_id'"));
        assertEquals(1,count(j,"SELECT COUNT(*) FROM settlement_ledger WHERE id=1 AND account_id=7 AND amount=1.23"));
    }

    private static void assertContract(JdbcClient j) {
        assertEquals(30,count(j,"""
                SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()
                    AND table_type='BASE TABLE' AND table_name<>'flyway_schema_history'
                """));
        assertEquals(0,count(j,"""
                SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()
                    AND table_name IN ('employee_account','worker_profile')
                """));
        assertEquals(27,count(j,"""
                SELECT COUNT(DISTINCT CONCAT(table_name,':',constraint_name))
                FROM information_schema.key_column_usage WHERE table_schema=DATABASE()
                    AND referenced_table_schema=DATABASE() AND referenced_table_name='employee'
                """));
    }

    private static List<String> history(JdbcClient j) {
        return j.sql("""
                SELECT CONCAT('O:',id,':',actor_type,':',actor_id,':',command,':',operation_key,':',HEX(request_hash),':',COALESCE(CAST(result AS CHAR),'NULL'))
                FROM operation_receipt
                UNION ALL SELECT CONCAT('E:',id,':',CAST(details AS CHAR)) FROM parcel_event
                UNION ALL SELECT CONCAT('X:',id,':',CAST(details AS CHAR)) FROM exception_action
                UNION ALL SELECT CONCAT('B:',id,':',sharding_key,':',CAST(payload_json AS CHAR)) FROM outbox_event
                UNION ALL SELECT CONCAT('D:',id,':',biz_key,':',CAST(payload_json AS CHAR)) FROM mq_consume_dedup
                ORDER BY 1
                """).query(String.class).list();
    }
    private static void seed(JdbcClient j) {
        // Old worker 7 belongs to account 10, worker 10 belongs to account 7.
        // Network 7 deliberately also collides with an account ID.
        for(String sql:List.of(
            """
            INSERT INTO org_unit(id,kind,parent_id,code,name,timezone) VALUES
                (1,'NETWORK',NULL,'N1','Network1','Asia/Shanghai'),
                (7,'NETWORK',NULL,'N7','Network7','Asia/Shanghai'),
                (2,'PICKUP_STATION',1,'S2','Station2','Asia/Shanghai')
            """,
            """
            INSERT INTO worker_profile(id,unit_id,worker_no,kind,display_name,active) VALUES
                (7,1,'W7','NETWORK_COURIER','Seven',TRUE),
                (10,1,'W10','NETWORK_COURIER','Ten',FALSE),
                (30,1,'W30','NETWORK_COURIER','No login',TRUE),
                (40,7,'W40','NETWORK_COURIER','Other network',TRUE),
                (50,1,'DR','TRANSFER_DRIVER','Old driver',FALSE)
            """,
            """
            INSERT INTO employee_account(id,unit_id,worker_id,login_name,password_hash,role_code,status) VALUES
                (7,1,10,'acct7','fixture7','NETWORK_COURIER','ACTIVE'),
                (10,1,7,'acct10','fixture10','NETWORK_COURIER','ACTIVE'),
                (31,1,50,'acct31','fixture31','NETWORK_TRANSFER_DRIVER','DISABLED'),
                (40,7,40,'acct40','fixture40','NETWORK_COURIER','ACTIVE')
            """,
            """
            INSERT INTO delivery_area(id,network_id,code,name,fixed_worker_id,fixed_owner_updated_at)
                VALUES(1,1,'A1','Area1',7,'2026-12-01 12:34:56.123456'),(2,1,'A2','Area2',NULL,NULL)
            """,
            "INSERT INTO area_rule(id,network_id,street,community,area_id,updated_by) VALUES(1,1,'Street','Comm',1,7)",
            """
            INSERT INTO parcel(id,network_id,waybill_no,stage,holder_kind,holder_worker_id,assigned_worker_id,version,created_at,updated_at)
                VALUES(1,1,'V49-A','OUT_FOR_DELIVERY','WORKER',7,10,3,NOW(6),NOW(6)),
                      (2,7,'V49-B','EXPECTED',NULL,NULL,NULL,0,NOW(6),NOW(6))
            """,
            """
            INSERT INTO operation_receipt(id,actor_type,actor_id,command,operation_key,request_hash,result,committed_at)
                VALUES(1,'EMPLOYEE',7,'INBOUND_RECEIPT','employee-key',UNHEX(REPEAT('ab',32)),JSON_OBJECT('workerId','7','accountId','10'),NOW(6)),
                      (2,'WEBHOOK',7,'ECOMMERCE_INTERCEPT','webhook-key',UNHEX(REPEAT('bc',32)),JSON_OBJECT('networkId','7'),NOW(6))
            """,
            """
            INSERT INTO parcel_event(id,parcel_id,event_type,actor_employee_id,actor_unit_id,operation_receipt_id,occurred_at,details)
                VALUES(1,1,'INBOUND_RECEIVED',7,1,1,NOW(6),JSON_OBJECT('workerId','7','nested',JSON_OBJECT('actorId','10'))),
                      (2,2,'INTERCEPT_REFUND',NULL,7,2,NOW(6),JSON_OBJECT('networkId','7'))
            """,
            "INSERT INTO inbound_batch(id,network_id,source_system,source_batch_no,source_fingerprint,imported_by,imported_at) VALUES(1,1,'TEST','batch',UNHEX(REPEAT('cc',32)),10,NOW(6))",
            "INSERT INTO inbound_receipt(id,batch_id,parcel_id,scan_event_id,received_by,received_at) VALUES(1,1,1,1,10,NOW(6))",
            "INSERT INTO sort_credit(receipt_id,unit_id,employee_id,source_event_id,credited_at) VALUES(1,1,7,1,NOW(6))",
            "INSERT INTO inbound_quarantine(id,batch_id,parcel_id,kind,status,note,reported_by,reported_at,operation_receipt_id) VALUES(1,1,1,'DAMAGED','REVIEWED','fixture',10,NOW(6),1)",
            "INSERT INTO inbound_quarantine_review(quarantine_id,operation_receipt_id,status,evidence,verified_at,reviewed_at,reviewed_by) VALUES(1,1,'APPROVED','fixture',NOW(6),NOW(6),7)",
            "INSERT INTO delivery_agreement(id,parcel_id,method,home_address,confirmation_source,confirmed_by,confirmed_at) VALUES(1,1,'HOME','Fixture Road','EMPLOYEE',10,NOW(6))",
            "INSERT INTO parcel_authorization(parcel_id,kind,status,unit_id,authorized_worker_id,valid_until) VALUES(1,'HOME_PICKUP','USED',1,10,NOW(6))",
            "INSERT INTO custody_handover(event_id,from_kind,from_worker_id,to_kind,to_worker_id) VALUES(1,'WORKER',50,'WORKER',7)",
            "INSERT INTO transfer_batch(id,network_id,target_unit_id,batch_no,status,published_by,published_at) VALUES(1,1,2,'T1','CLOSED',7,NOW(6))",
            """
            INSERT INTO parcel_exception(id,network_id,parcel_id,kind,discovered_phase,discovered_unit_id,responsible_worker_id,handling_unit_id,handler_id,status,discovered_at)
                VALUES(1,1,1,'DELIVERY_PROBLEM','OUT_FOR_DELIVERY',1,30,1,7,'RESOLVED',NOW(6))
            """,
            "INSERT INTO transfer_check(id,batch_id,parcel_id,difference_type,exception_id,operation_receipt_id,checked_by,checked_at) VALUES(1,1,1,'MISSING',1,1,10,NOW(6))",
            "INSERT INTO exception_action(id,exception_id,event_id,action_type,actor_id,acted_at,reason,details) VALUES(1,1,1,'REPORTED',7,NOW(6),'fixture',JSON_OBJECT('workerId','30'))",
            "INSERT INTO delivery_proof(id,network_id,parcel_id,object_key,content_type,size_bytes,sha256_hex,uploaded_by,uploaded_at,expires_at) VALUES(1,1,1,'fixture','image/jpeg',10,REPEAT('a',64),10,NOW(6),NOW(6))",
            """
            INSERT INTO settlement_ledger(id,network_id,parcel_id,waybill_no,account_id,biz_type,amount,business_date,operator_account_id,created_at)
                VALUES(1,1,1,'V49-A',7,'DELIVERY_FEE',1.23,CURRENT_DATE,7,NOW(6)),
                      (2,1,1,'V49-A',10,'DELIVERY_FEE',2.34,CURRENT_DATE,NULL,NOW(6))
            """,
            "INSERT INTO settlement_reconcile_diff(id,network_id,parcel_id,waybill_no,account_id,business_date,diff_type,expected_amount,actual_amount,detected_at) VALUES(1,1,1,'V49-A',30,CURRENT_DATE,'MISSING_DELIVERY_FEE',3.45,0,NOW(6))",
            "INSERT INTO courier_leave(id,unit_id,worker_id,start_date,end_date,status,created_by,created_at) VALUES(1,1,10,CURRENT_DATE,CURRENT_DATE,'CANCELLED',10,NOW(6))",
            "INSERT INTO area_substitute(id,unit_id,area_id,service_date,worker_id,created_by,created_at) VALUES(1,1,1,CURRENT_DATE,7,7,NOW(6))",
            "INSERT INTO outbox_event(id,network_id,parcel_id,waybill_no,event_type,topic,sharding_key,deliver_after,payload_json,created_at) VALUES(1,1,1,'V49-A','FIXTURE','topic','key-7',NOW(6),JSON_OBJECT('workerId','7'),NOW(6))",
            "INSERT INTO mq_consume_dedup(id,biz_key,consumer_group,topic,waybill_no,consume_status,payload_json,created_at,updated_at) VALUES(1,'fixture-7','group','topic','V49-A','DONE',JSON_OBJECT('workerId','7'),NOW(6),NOW(6))"
        )) j.sql(sql).update();
    }
    private static DriverManagerDataSource db() {
        var details=new TestcontainersConfiguration().mysqlConnectionDetails();
        return new DriverManagerDataSource(details.getJdbcUrl(),details.getUsername(),details.getPassword());
    }
    private static void migrate(DriverManagerDataSource db,String v) {
        Flyway.configure().dataSource(db).target(v).load().migrate();
    }
    private static int count(JdbcClient j,String sql) { return j.sql(sql).query(Integer.class).single(); }
}
