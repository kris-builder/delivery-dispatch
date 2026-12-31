package org.example.delivery;

import java.time.LocalDateTime;

import org.example.delivery.messaging.MqDedupStore;
import org.example.delivery.messaging.OutboxEventService;
import org.example.delivery.messaging.OutboxMessage;
import org.example.delivery.messaging.OutboxRelay;
import org.example.delivery.messaging.RocketMqTransport.Result;
import org.example.delivery.operation.OperationReceipts;
import org.example.delivery.settlement.SettlementLedgerService;
import org.example.delivery.time.BeijingTime;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = {
        "delivery.redis.distributed-lock.enabled=false", "delivery.rocketmq.enabled=false",
        "spring.application.name=settlement-auto-test"
})
@Import(TestcontainersConfiguration.class)
class SettlementAutoAccrualTests {
    @Autowired JdbcClient jdbc;
    @Autowired OperationReceipts operations;
    @Autowired OutboxEventService outbox;
    @Autowired MqDedupStore dedup;
    @Autowired OutboxRelay relay;
    @Autowired SettlementLedgerService ledger;
    @Autowired PlatformTransactionManager transactions;

    @Test
    void deliveryMessageAutomaticallyAccruesOnceAndFactRetryReusesIt() {
        var now = BeijingTime.now();
        new TransactionTemplate(transactions).executeWithoutResult(status -> seed(now));
        long outboxId = jdbc.sql("SELECT id FROM outbox_event WHERE event_type='PARCEL_DELIVERED'")
                .query(Long.class).single();
        var message = new OutboxMessage(outboxId, 1, 1, "AUTO-001", "PARCEL_DELIVERED",
                "fulfillment-events", "AUTO-001", "{}");
        jdbc.sql("ALTER TABLE settlement_ledger ADD CONSTRAINT fail_auto CHECK (waybill_no <> 'AUTO-001')").update();
        try {
            assertEquals(Result.RETRY, dedup.consume(message));
            assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM settlement_ledger").query(Integer.class).single());
            assertEquals("PROCESSING", jdbc.sql("SELECT consume_status FROM mq_consume_dedup").query(String.class).single());
        } finally {
            jdbc.sql("ALTER TABLE settlement_ledger DROP CHECK fail_auto").update();
        }
        assertEquals(1, relay.relayPending(now.plusSeconds(1)));
        assertEquals("SENT", jdbc.sql("SELECT status FROM outbox_event WHERE id=:id")
                .param("id", outboxId).query(String.class).single());
        assertEquals(Result.DONE, dedup.consume(message));
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM settlement_ledger WHERE biz_type='DELIVERY_FEE'")
                .query(Integer.class).single());
        assertEquals("1.50", jdbc.sql("SELECT amount FROM settlement_ledger").query(java.math.BigDecimal.class)
                .single().toPlainString());
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM settlement_ledger
                WHERE beneficiary_employee_id=2 AND source_event_id=1 AND operator_employee_id IS NULL
                """).query(Integer.class).single());
        assertEquals("IGNORED", jdbc.sql("SELECT status FROM settlement_reconcile_diff").query(String.class).single());
        ledger.accrueDeliveredParcel(1, 1, "AUTO-001");
        assertEquals("1.50", jdbc.sql("SELECT amount FROM settlement_ledger")
                .query(java.math.BigDecimal.class).single().toPlainString());
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM settlement_ledger").query(Integer.class).single());
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM mq_consume_dedup WHERE biz_key=:key AND consume_status='DONE'
                """).param("key", "outbox:" + outboxId).query(Integer.class).single());
    }

    private void seed(LocalDateTime now) {
        jdbc.sql("INSERT INTO org_unit(id,code,name,kind,timezone) VALUES (1,'AUTO','Test','NETWORK','Asia/Shanghai')").update();
        jdbc.sql("""
                INSERT INTO employee (id, network_id, unit_id, role_code, login_name, password_hash,
                                      login_status, must_change_password, session_version, legacy_account_id)
                VALUES (1,1,1,'NETWORK_DISPATCHER','dispatcher','x','ACTIVE',FALSE,0,1)
                """).update();
        jdbc.sql("""
                INSERT INTO employee (id, network_id, unit_id, role_code, login_name, password_hash, login_status,
                                      must_change_password, session_version, legacy_account_id, employee_no, display_name,
                                      employment_active, legacy_worker_id, legacy_worker_kind)
                VALUES (2,1,1,'NETWORK_COURIER','courier','x','ACTIVE',FALSE,0,2,'auto','Courier',TRUE,1,'NETWORK_COURIER')
                """).update();
        jdbc.sql("""
                INSERT INTO parcel(id,network_id,waybill_no,stage,holder_kind,created_at,updated_at)
                VALUES (1,1,'AUTO-001','DELIVERED','RECIPIENT',:now,:now)
                """).param("now", now).update();
        var operation = operations.reserveOperation(2, "DELIVERED_TO_RECIPIENT", "auto-fixture",
                OperationReceipts.hash(new byte[]{1}));
        jdbc.sql("""
                INSERT INTO parcel_event(id,parcel_id,event_type,actor_employee_id,actor_unit_id,operation_receipt_id,occurred_at,details)
                VALUES (1,1,'DELIVERED_TO_RECIPIENT',2,1,:operation,:now,JSON_OBJECT())
                """).param("operation", operation.id()).param("now", now).update();
        jdbc.sql("""
                INSERT INTO delivery_action(network_id,parcel_id,event_id,row_kind,action_kind,destination_snapshot,occurred_at)
                SELECT network_id,id,1,'RESULT','DELIVERED_TO_RECIPIENT','Test address',:now FROM parcel WHERE id=1
                """).param("now", now).update();
        jdbc.sql("INSERT INTO custody_handover(event_id,from_kind,from_employee_id,to_kind) VALUES (1,'WORKER',2,'RECIPIENT')").update();
        jdbc.sql("""
                INSERT INTO settlement_reconcile_diff(network_id,parcel_id,waybill_no,beneficiary_employee_id,business_date,diff_type,
                    expected_amount,actual_amount,status,detected_at)
                VALUES (1,1,'AUTO-001',2,:day,'MISSING_DELIVERY_FEE',1.50,0,'OPEN',:now)
                """).param("day", now.toLocalDate()).param("now", now).update();
        outbox.append(1, 1, "AUTO-001", 1, "PARCEL_DELIVERED", 0);
    }
}
