package org.example.delivery;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.messaging.MessagingController;
import org.example.delivery.messaging.MqDedupStore;
import org.example.delivery.messaging.OutboxEventService;
import org.example.delivery.messaging.OutboxMessage;
import org.example.delivery.messaging.OutboxRelay;
import org.example.delivery.messaging.RocketMqTransport.Result;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = "delivery.rocketmq.enabled=false")
@Import(TestcontainersConfiguration.class)
class S6OutboxTests {
    @Autowired JdbcClient jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired OutboxEventService outbox;
    @Autowired OutboxRelay relay;
    @Autowired MqDedupStore dedup;
    @Autowired MessagingController controller;

    @BeforeEach
    void fixtures() {
        for (String table : List.of("issue_action", "issue_case",
                "mq_consume_dedup", "outbox_event", "parcel", "org_unit")) {
            jdbc.sql("DELETE FROM " + table).update();
        }
        jdbc.sql("""
                INSERT INTO org_unit (id, code, name, kind, timezone) VALUES
                (1, 'S6A', 'S6 A', 'NETWORK', 'Asia/Shanghai'),
                (2, 'S6B', 'S6 B', 'NETWORK', 'Asia/Shanghai')
                """).update();
        parcel(1, "IN_STATION");
    }

    @Test
    void rollsBackWithBusinessWriteAndRelaysCommittedOutbox() {
        var tx = new TransactionTemplate(transactions);
        tx.executeWithoutResult(status -> {
            stage(1, "DELIVERED");
            outbox.append(1, 1, "000001", 1, "PARCEL_DELIVERED", 0);
            status.setRollbackOnly();
        });
        assertEquals(0, count("outbox_event"));
        assertEquals("IN_STATION", value("SELECT stage FROM parcel WHERE id = 1"));
        append(1, "PARCEL_INBOUND_RECEIVED", 0);
        assertEquals(1, relay.relayPending(BeijingTime.now()));
        assertEquals("SENT", value("SELECT status FROM outbox_event"));
        assertEquals("DONE", value("SELECT consume_status FROM mq_consume_dedup"));
    }

    @Test
    void tenConsumersProjectOneRealRetentionCase() throws Exception {
        append(1, "RETENTION_CHECK_6H", 21600);
        long id = jdbc.sql("SELECT id FROM outbox_event").query(Long.class).single();
        var message = new OutboxMessage(id, 1, 1, "000001", "RETENTION_CHECK_6H", "retention-checks",
                "000001", "{}");
        var ready = new CountDownLatch(10);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(10)) {
            var deliveries = new ArrayList<java.util.concurrent.Future<Result>>();
            Callable<Result> delivery = () -> {
                ready.countDown();
                assertTrue(start.await(10, TimeUnit.SECONDS));
                return dedup.consume(message);
            };
            for (int i = 0; i < 10; i++) {
                deliveries.add(executor.submit(delivery));
            }
            try {
                assertTrue(ready.await(10, TimeUnit.SECONDS));
            } finally {
                start.countDown();
            }
            for (var result : deliveries) {
                assertEquals(Result.DONE, result.get(20, TimeUnit.SECONDS));
            }
        }
        assertEquals(1, count("issue_case"));
        assertEquals(1, count("issue_action"));
        assertEquals(1, count("mq_consume_dedup"));
        assertEquals("DONE", value("SELECT consume_status FROM mq_consume_dedup"));
    }

    @Test
    void acknowledgesStalePickupWithoutChangingBusinessFacts() {
        stage(1, "DELIVERED");
        append(1, "PARCEL_PICKED_UP", 0);
        relay.relayPending(BeijingTime.now());
        assertEquals(0, count("issue_case"));
        assertEquals("SENT", value("SELECT status FROM outbox_event"));
        assertEquals("DELIVERED", value("SELECT stage FROM parcel WHERE id = 1"));
        assertEquals("DONE", value("SELECT consume_status FROM mq_consume_dedup"));
    }

    @Test
    void replaysHistoricalDeliveryDeadLetterWithoutAProjectionOrNewConsumptionRow() {
        stage(1, "DELIVERED");
        append(1, "PARCEL_DELIVERED", 0);
        long outboxId = jdbc.sql("SELECT id FROM outbox_event").query(Long.class).single();
        jdbc.sql("UPDATE outbox_event SET status='FAILED', retry_count=3, last_error='DLQ' WHERE id=:id")
                .param("id", outboxId).update();
        jdbc.sql("""
                INSERT INTO mq_consume_dedup (biz_key,consumer_group,topic,waybill_no,consume_status,attempt_count,
                                              payload_json,last_error,created_at,updated_at)
                VALUES (:key,'delivery-projections','fulfillment-events','000001','DLQ',3,
                        JSON_OBJECT(),'HistoricalProjectionFailure',:now,:now)
                """).param("key", "outbox:" + outboxId).param("now", BeijingTime.now()).update();
        var dispatcher = employee(1L, "NETWORK_DISPATCHER");
        long dedupId = Long.parseLong(controller.deadLetters(dispatcher, 1, 20).items().getFirst().id());
        assertEquals("DONE", controller.replay(dispatcher, dedupId).status());
        assertEquals("DELIVERED", value("SELECT stage FROM parcel"));
        assertEquals("SENT", value("SELECT status FROM outbox_event"));
        assertEquals(1, count("mq_consume_dedup"));
        assertEquals(4, jdbc.sql("SELECT attempt_count FROM mq_consume_dedup WHERE id=:id AND consume_status='DONE'")
                .param("id", dedupId).query(Integer.class).single());
        assertEquals(0, count("issue_case"));
        assertEquals(0, count("issue_action"));
    }

    @Test
    void projectsAndFiltersDueAlertsAndSuppressesAdvancedParcels() {
        parcel(2, "PENDING_STATION_RETURN");
        parcel(3, "OUT_FOR_DELIVERY");
        parcel(4, "DELIVERED");
        append(1, "RETENTION_CHECK_6H", 21600);
        append(1, "RETENTION_CHECK_6H", 21600);
        append(2, "RETENTION_CHECK_24H", 86400);
        append(3, "RETENTION_CHECK_6H", 21600);
        append(4, "RETENTION_CHECK_24H", 86400);
        var now = BeijingTime.now();
        assertEquals(0, relay.relayPending(now));
        assertEquals(3, relay.relayPending(now.plusHours(7)));
        assertEquals(1, count("issue_case"));
        assertEquals(2, relay.relayPending(now.plusHours(25)));
        assertEquals(2, count("issue_action"));
        assertEquals(5, jdbc.sql("SELECT COUNT(*) FROM mq_consume_dedup WHERE consume_status = 'DONE'")
                .query(Integer.class).single());
        var employee = employee(1L, "NETWORK_OPERATOR");
        assertEquals(1, controller.alerts(employee, "6H", "OPEN", 1, 1).total());
        assertEquals("RETENTION_24H_UNDELIVERED", controller.alerts(employee, "24H", "OPEN", 1, 1).items().getFirst().kind());
        assertEquals(0, controller.alerts(employee(2L, "NETWORK_DISPATCHER"), null, null, 1, 20).total());
    }

    @Test
    void retriesThreeTimesAndReplaysOnlyForOwningDispatcher() {
        append(1, "RETENTION_CHECK_6H", 21600);
        jdbc.sql("""
                ALTER TABLE issue_action ADD CONSTRAINT s6_retention_failure
                CHECK (action_type <> 'RETENTION_ALERT')
                """).update();
        try {
            var now = BeijingTime.now().plusHours(7);
            // Attempt 1 at +1s fails -> 1s exponential backoff pushes deliver_after to +2s.
            assertEquals(1, relay.relayPending(now.plusSeconds(1)));
            assertEquals(0, relay.relayPending(now.plusSeconds(1)));
            // Attempt 2 at +3s fails -> 2s exponential backoff pushes deliver_after to +5s.
            assertEquals(1, relay.relayPending(now.plusSeconds(3)));
            assertEquals(0, relay.relayPending(now.plusSeconds(4)));
            // Attempt 3 at +5s reaches DLQ threshold.
            assertEquals(1, relay.relayPending(now.plusSeconds(5)));
            assertEquals(0, count("issue_case"));
            assertEquals(0, count("issue_action"));
        } finally {
            jdbc.sql("ALTER TABLE issue_action DROP CHECK s6_retention_failure").update();
        }
        var dispatcher = employee(1L, "NETWORK_DISPATCHER");
        var letter = controller.deadLetters(dispatcher, 1, 20).items().getFirst();
        assertEquals(3, letter.attemptCount());
        long id = Long.parseLong(letter.id());
        assertThrows(ApiProblems.Failure.class, () -> controller.replay(employee(1L, "NETWORK_OPERATOR"), id));
        assertThrows(ApiProblems.Failure.class, () -> controller.replay(employee(2L, "NETWORK_DISPATCHER"), id));
        assertEquals("DONE", controller.replay(dispatcher, id).status());
        assertThrows(ApiProblems.Failure.class, () -> controller.replay(dispatcher, id));
        assertEquals(1, count("issue_case"));
        assertEquals(1, count("issue_action"));
        assertEquals(0, controller.deadLetters(dispatcher, 1, 20).total());
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM mq_consume_dedup WHERE consume_status = 'DONE' AND completed_at IS NOT NULL
                """).query(Integer.class).single());
        assertEquals("SENT", value("SELECT status FROM outbox_event"));
        assertNull(jdbc.sql("SELECT last_error FROM outbox_event").query(String.class).optional().orElse(null));
    }

    @Test
    void rejectsFaultDemoControlsWhenDisabledByDefault() {
        var dispatcher = employee(1L, "NETWORK_DISPATCHER");
        assertFalse(relay.isFaultDemoAllowed());
        assertEquals("FAULT_DEMO_DISABLED",
                assertThrows(ApiProblems.Failure.class, () -> controller.pauseRelay(dispatcher)).code());
        assertEquals("FAULT_DEMO_DISABLED",
                assertThrows(ApiProblems.Failure.class, () -> controller.resumeRelay(dispatcher)).code());
        assertEquals("FAULT_DEMO_DISABLED",
                assertThrows(ApiProblems.Failure.class, () -> controller.redeliver(dispatcher, 1L)).code());
    }

    private EmployeePrincipal employee(long unit, String role) {
        var employee = mock(EmployeePrincipal.class);
        when(employee.unitId()).thenReturn(unit);
        when(employee.networkId()).thenReturn(unit);
        when(employee.role()).thenReturn(role);
        return employee;
    }

    private void parcel(long id, String stage) {
        jdbc.sql("""
                INSERT INTO parcel (id, network_id, waybill_no, recipient_phone, stage, created_at, updated_at)
                VALUES (:id, 1, :waybill, '13812345678', :stage, :now, :now)
                """).param("id", id).param("waybill", "00000" + id).param("stage", stage)
                .param("now", BeijingTime.now()).update();
    }

    private void stage(long id, String stage) {
        jdbc.sql("UPDATE parcel SET stage = :stage WHERE id = :id").param("stage", stage).param("id", id).update();
    }

    private void append(long parcel, String type, int delay) {
        new TransactionTemplate(transactions).executeWithoutResult(status ->
                outbox.append(1, parcel, "00000" + parcel, parcel, type, delay));
    }

    private int count(String table) {
        return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Integer.class).single();
    }

    private String value(String sql) {
        return jdbc.sql(sql).query(String.class).single();
    }
}
