package org.example.delivery;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.example.delivery.messaging.OutboxRelay;
import org.example.delivery.time.BeijingTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import static org.example.delivery.AuthHttpClient.expect;
import static org.example.delivery.InboundBatchTests.activate;
import static org.example.delivery.InboundBatchTests.login;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end real MySQL 8.4.13 verification for Batch 2 (A4 + A5 + A6 + P1-2):
 * - Full interview fault-recovery flow: deliver -> pause relay -> verify backlog & unpaid fee
 *   -> resume relay -> auto-accrue fee -> redeliver same message 3x -> still strictly 1 fee
 * - Intraday settlement reconciliation for lost/missing fee + late message idempotency
 * - Cross-domain consistency audit detecting pending async, missing settlement, and custody/trip/auth mismatches
 */
@Import(TestcontainersConfiguration.class)
@ActiveProfiles("identity-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "delivery.demo.temporary-password=Demo-Temporary-001",
        "delivery.ops.fault-demo-enabled=true",
        "delivery.redis.distributed-lock.enabled=false",
        "delivery.rocketmq.poll-millis=200"
})
class FaultRecoveryAndConsistencyHttpTests {
    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired PasswordEncoder passwords;
    @Autowired OutboxRelay outboxRelay;

    @AfterEach
    void ensureRelayResumed() {
        if (outboxRelay.isPaused()) {
            outboxRelay.resumeAndRelay();
        }
    }

    @Test
    void fullInterviewFaultRecoveryDemoDeliverPauseResumeAndRedeliverStaysSingleFee() throws Exception {
        activateOnce("dispatcher-zhou");
        activateOnce("operator-xu");
        long network = jdbc.sql("SELECT id FROM org_unit WHERE code='JIANGAN-DEMO'").query(Long.class).single();
        var courier = createCourier(network, "fault-courier-" + shortId());
        String waybill = "FLT-" + shortId();
        long parcelId = outForDelivery(network, courier.workerId(), waybill);

        try (var dispatcher = login(port, "dispatcher-zhou");
             var operator = login(port, "operator-xu");
             var courierClient = loginCourier(courier.loginName())) {
            // Non-dispatchers cannot touch MQ relay controls or outbox endpoints.
            expect(403, operator.post("/staff/mq/relay/pause", Map.of(), operator.csrf()));
            expect(403, courierClient.get("/staff/mq/outbox"));
            expect(403, courierClient.get("/staff/consistency/audit"));

            // Step 1: Pause outbox message consumption.
            var paused = expect(200, dispatcher.post("/staff/mq/relay/pause", Map.of(), dispatcher.csrf()));
            assertTrue(paused.path("paused").asBoolean());
            expect(409, dispatcher.post("/staff/mq/outbox/relay", Map.of(), dispatcher.csrf()));

            // Step 2: Courier completes delivery while consumption is paused.
            expect(200, courierClient.post("/staff/parcels/" + parcelId + "/delivery-results",
                    Map.of("signType", "SELF"), courierClient.csrf(), "fault-del-" + waybill));

            // Delivery succeeded, but settlement fee has NOT arrived yet.
            assertEquals("DELIVERED", jdbc.sql("SELECT stage FROM parcel WHERE id=:p")
                    .param("p", parcelId).query(String.class).single());
            assertEquals(0L, feeCount(network, parcelId));

            // Step 3: Dispatcher inspects outbox backlog and finds PENDING PARCEL_DELIVERED message.
            var outboxPage = expect(200, dispatcher.get("/staff/mq/outbox?status=PENDING&waybillNo=" + waybill));
            assertTrue(outboxPage.path("relayPaused").asBoolean());
            assertTrue(outboxPage.path("faultDemoEnabled").asBoolean());
            assertEquals(1, outboxPage.path("total").asInt());
            var pendingEntry = outboxPage.path("items").get(0);
            assertEquals("PARCEL_DELIVERED", pendingEntry.path("eventType").asText());
            assertEquals("PENDING", pendingEntry.path("status").asText());
            String outboxId = pendingEntry.path("id").asText();

            // Consistency audit classifies this as PENDING_ASYNC (not a hard ERROR).
            var pendingAudit = expect(200, dispatcher.get("/staff/consistency/audit?waybillNo=" + waybill));
            assertFalse(pendingAudit.path("healthy").asBoolean());
            assertEquals(0, pendingAudit.path("errorCount").asInt());
            assertEquals(1, pendingAudit.path("pendingAsyncCount").asInt());
            assertEquals("DELIVERED_PENDING_SETTLEMENT_OUTBOX",
                    pendingAudit.path("anomalies").get(0).path("code").asText());

            // Step 4: Resume consumption -> outbox drains and delivery fee is accrued automatically.
            var resumed = expect(200, dispatcher.post("/staff/mq/relay/resume", Map.of(), dispatcher.csrf()));
            assertFalse(resumed.path("paused").asBoolean());
            assertTrue(resumed.path("relayedCount").asInt() >= 1);
            assertEquals(1L, feeCount(network, parcelId));
            assertEquals("SENT", jdbc.sql("SELECT status FROM outbox_event WHERE id=:id")
                    .param("id", Long.parseLong(outboxId)).query(String.class).single());

            // Step 5: Redeliver the exact same message 3 times -> still strictly 1 settlement fee and 1 notification.
            for (int i = 0; i < 3; i++) {
                var redelivered = expect(200, dispatcher.post("/staff/mq/outbox/" + outboxId + "/redeliver",
                        Map.of(), dispatcher.csrf()));
                assertEquals("DONE", redelivered.path("consumeResult").asText());
                assertEquals(1L, redelivered.path("deliveryFeeCount").asLong());
            }
            assertEquals(1L, feeCount(network, parcelId));
            assertEquals(1L, jdbc.sql("SELECT COUNT(*) FROM notify_record WHERE network_id=:n AND parcel_id=:p")
                    .param("n", network).param("p", parcelId).query(Long.class).single());

            // Step 6: Consistency audit now reports healthy = true.
            var cleanAudit = expect(200, dispatcher.get("/staff/consistency/audit?waybillNo=" + waybill));
            assertTrue(cleanAudit.path("healthy").asBoolean());
            assertEquals(0, cleanAudit.path("errorCount").asInt());
            assertEquals(0, cleanAudit.path("pendingAsyncCount").asInt());
        }
    }

    @Test
    void intradayReconcileCompensatesLostFeeAndBlocksFutureDates() throws Exception {
        activateOnce("dispatcher-zhou");
        long network = jdbc.sql("SELECT id FROM org_unit WHERE code='JIANGAN-DEMO'").query(Long.class).single();
        var courier = createCourier(network, "rec-courier-" + shortId());
        String waybill = "REC-" + shortId();
        long parcelId = outForDelivery(network, courier.workerId(), waybill);

        try (var dispatcher = login(port, "dispatcher-zhou");
             var courierClient = loginCourier(courier.loginName())) {
            expect(200, dispatcher.post("/staff/mq/relay/pause", Map.of(), dispatcher.csrf()));
            expect(200, courierClient.post("/staff/parcels/" + parcelId + "/delivery-results",
                    Map.of("signType", "SELF"), courierClient.csrf(), "rec-del-" + waybill));

            // Simulate lost outbox row (hard failure where message never arrives).
            long outboxId = jdbc.sql("SELECT id FROM outbox_event WHERE parcel_id=:p AND event_type='PARCEL_DELIVERED'")
                    .param("p", parcelId).query(Long.class).single();
            jdbc.sql("UPDATE outbox_event SET status='FAILED', last_error='SIMULATED_LOSS' WHERE id=:id")
                    .param("id", outboxId).update();

            // Consistency audit escalates missing fee without pending outbox to ERROR.
            var errorAudit = expect(200, dispatcher.get("/staff/consistency/audit?waybillNo=" + waybill));
            assertFalse(errorAudit.path("healthy").asBoolean());
            assertEquals(1, errorAudit.path("errorCount").asInt());
            assertEquals("DELIVERED_MISSING_SETTLEMENT", errorAudit.path("anomalies").get(0).path("code").asText());

            LocalDate today = BeijingTime.now().toLocalDate();
            // Default allowToday=false keeps strict T+1 validation; future dates are always rejected.
            expect(400, dispatcher.post("/staff/settlement/reconcile/run",
                    Map.of("businessDate", today.toString(), "autoCompensate", true), dispatcher.csrf()));
            expect(400, dispatcher.post("/staff/settlement/reconcile/run",
                    Map.of("businessDate", today.plusDays(1).toString(), "autoCompensate", true, "allowToday", true),
                    dispatcher.csrf()));

            // Intraday reconcile with allowToday=true detects and compensates missing delivery fee.
            var result = expect(200, dispatcher.post("/staff/settlement/reconcile/run",
                    Map.of("businessDate", today.toString(), "autoCompensate", true, "allowToday", true),
                    dispatcher.csrf()));
            assertTrue(result.path("detected").asInt() >= 1);
            assertTrue(result.path("compensated").asInt() >= 1);
            assertEquals(1L, feeCount(network, parcelId));

            // Late duplicate message redelivery after compensation must NOT double-pay.
            expect(200, dispatcher.post("/staff/mq/outbox/" + outboxId + "/redeliver", Map.of(), dispatcher.csrf()));
            assertEquals(1L, feeCount(network, parcelId));

            var cleanAudit = expect(200, dispatcher.get("/staff/consistency/audit?waybillNo=" + waybill));
            assertTrue(cleanAudit.path("healthy").asBoolean());
        }
    }

    @Test
    void consistencyAuditDetectsStageHolderTripAndAuthorizationAnomalies() throws Exception {
        activateOnce("dispatcher-zhou");
        long network = jdbc.sql("SELECT id FROM org_unit WHERE code='JIANGAN-DEMO'").query(Long.class).single();
        var courier = createCourier(network, "aud-courier-" + shortId());
        String badWaybill = "AUD-" + shortId();
        LocalDateTime now = BeijingTime.now();

        // Construct a parcel with broken invariants: DELIVERED stage but NETWORK holder, no delivery_result,
        // dangling ACTIVE HOME_PICKUP authorization, and unclosed trip_parcel.
        long parcelId = insert(jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, recipient_phone, stage,
                    holder_kind, holder_unit_id, created_at, updated_at)
                VALUES (:n, :w, '+8610000000101', 'DELIVERED', 'NETWORK', :n, :now, :now)
                """).param("n", network).param("w", badWaybill).param("now", now));
        // Also test SQL three-valued NULL-holder edge cases that naive `NOT (holder_kind = '...')` would miss.
        String nullDeliveredWaybill = "NUL1-" + shortId();
        long nullDeliveredId = insert(jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, recipient_phone, stage,
                    holder_kind, holder_unit_id, created_at, updated_at)
                VALUES (:n, :w, '+8610000000101', 'DELIVERED', NULL, NULL, :now, :now)
                """).param("n", network).param("w", nullDeliveredWaybill).param("now", now));
        String nullUnitInStationWaybill = "NUL2-" + shortId();
        long nullUnitInStationId = insert(jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, recipient_phone, stage,
                    holder_kind, holder_unit_id, created_at, updated_at)
                VALUES (:n, :w, '+8610000000101', 'IN_STATION', 'NETWORK', NULL, :now, :now)
                """).param("n", network).param("w", nullUnitInStationWaybill).param("now", now));
        long shift = jdbc.sql("""
                SELECT s.id FROM duty_shift s JOIN shift_member m ON m.shift_id=s.id
                WHERE s.unit_id=:n AND m.worker_id=:w ORDER BY s.id DESC LIMIT 1
                """).param("n", network).param("w", courier.workerId()).query(Long.class).single();
        long trip = insert(jdbc.sql("""
                INSERT INTO delivery_trip (origin_unit_id, shift_id, worker_id, status, opened_at, route_version)
                VALUES (:u, :s, :w, 'OPEN', :now, 0)
                """).param("u", network).param("s", shift).param("w", courier.workerId()).param("now", now));
        long pickedEvent = event(parcelId, "COURIER_PICKED_UP", "dispatcher-zhou");
        jdbc.sql("INSERT INTO trip_parcel (trip_id, parcel_id, received_event_id) VALUES (:t, :p, :e)")
                .param("t", trip).param("p", parcelId).param("e", pickedEvent).update();
        long autoOp = insert(jdbc.sql("""
                INSERT INTO operation_receipt (actor_type, actor_id, command, operation_key, request_hash)
                SELECT 'EMPLOYEE', id, 'AUDIT_TEST', :key, UNHEX(SHA2(:key, 256))
                FROM employee_account WHERE login_name='dispatcher-zhou'
                """).param("key", "audit-auth-" + badWaybill));
        jdbc.sql("""
                INSERT INTO parcel_authorization
                    (parcel_id, kind, status, unit_id, authorized_worker_id, shift_id, auto_operation_id, valid_until, version)
                VALUES (:p, 'HOME_PICKUP', 'ACTIVE', :n, :w, :s, :op, :until, 0)
                """).param("p", parcelId).param("n", network).param("w", courier.workerId())
                .param("s", shift).param("op", autoOp).param("until", now.plusHours(4)).update();

        try (var dispatcher = login(port, "dispatcher-zhou")) {
            var report = expect(200, dispatcher.get("/staff/consistency/audit?waybillNo=" + badWaybill));
            assertFalse(report.path("healthy").asBoolean());
            assertEquals(1L, report.path("checkedParcels").asLong());
            List<String> codes = report.path("anomalies").findValues("code").stream()
                    .map(tools.jackson.databind.JsonNode::asText).toList();
            assertTrue(codes.contains("STAGE_HOLDER_MISMATCH"), "Codes: " + codes);
            assertTrue(codes.contains("DELIVERED_RESULT_MISMATCH"), "Codes: " + codes);
            assertTrue(codes.contains("TRIP_CUSTODY_MISMATCH"), "Codes: " + codes);
            assertTrue(codes.contains("AUTHORIZATION_CUSTODY_MISMATCH"), "Codes: " + codes);

            // NULL holder_kind on DELIVERED and NULL holder_unit_id on IN_STATION must never be hidden.
            var nullDelReport = expect(200, dispatcher.get("/staff/consistency/audit?waybillNo=" + nullDeliveredWaybill));
            assertFalse(nullDelReport.path("healthy").asBoolean());
            List<String> nullDelCodes = nullDelReport.path("anomalies").findValues("code").stream()
                    .map(tools.jackson.databind.JsonNode::asText).toList();
            assertTrue(nullDelCodes.contains("STAGE_HOLDER_MISMATCH"), "Codes: " + nullDelCodes);

            var nullUnitReport = expect(200, dispatcher.get("/staff/consistency/audit?waybillNo=" + nullUnitInStationWaybill));
            assertFalse(nullUnitReport.path("healthy").asBoolean());
            List<String> nullUnitCodes = nullUnitReport.path("anomalies").findValues("code").stream()
                    .map(tools.jackson.databind.JsonNode::asText).toList();
            assertTrue(nullUnitCodes.contains("STAGE_HOLDER_MISMATCH"), "Codes: " + nullUnitCodes);
        } finally {
            jdbc.sql("DELETE FROM parcel_authorization WHERE parcel_id=:p").param("p", parcelId).update();
            jdbc.sql("DELETE FROM trip_parcel WHERE parcel_id=:p").param("p", parcelId).update();
            jdbc.sql("DELETE FROM delivery_trip WHERE id=:t").param("t", trip).update();
            jdbc.sql("DELETE FROM parcel_event WHERE parcel_id=:p").param("p", parcelId).update();
            jdbc.sql("DELETE FROM parcel WHERE id IN (:p1, :p2, :p3)")
                    .param("p1", parcelId).param("p2", nullDeliveredId).param("p3", nullUnitInStationId).update();
        }
    }

    @Test
    void manualRelayAndRedeliverStrictlyEnforceNetworkIsolation() throws Exception {
        activateOnce("dispatcher-zhou");
        long network = jdbc.sql("SELECT id FROM org_unit WHERE code='JIANGAN-DEMO'").query(Long.class).single();
        long otherNetwork = insert(jdbc.sql("""
                INSERT INTO org_unit (code, name, kind, timezone)
                VALUES (:code, '隔离测试网点', 'NETWORK', 'Asia/Shanghai')
                """).param("code", "ISO-" + shortId()));
        String otherDispatcherLogin = "iso-disp-" + shortId();
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, login_name, password_hash, role_code, status, must_change_password)
                VALUES (:u, :login, :hash, 'NETWORK_DISPATCHER', 'ACTIVE', FALSE)
                """).param("u", otherNetwork).param("login", otherDispatcherLogin)
                .param("hash", passwords.encode("Fault-Pass-001")).update();

        var courier = createCourier(network, "iso-courier-" + shortId());
        String waybill = "ISO-" + shortId();
        long parcelId = outForDelivery(network, courier.workerId(), waybill);

        try (var dispatcher = login(port, "dispatcher-zhou");
             var otherDispatcher = loginCourier(otherDispatcherLogin);
             var courierClient = loginCourier(courier.loginName())) {
            expect(200, dispatcher.post("/staff/mq/relay/pause", Map.of(), dispatcher.csrf()));
            expect(200, courierClient.post("/staff/parcels/" + parcelId + "/delivery-results",
                    Map.of("signType", "SELF"), courierClient.csrf(), "iso-del-" + waybill));
            long outboxId = jdbc.sql("SELECT id FROM outbox_event WHERE parcel_id=:p AND event_type='PARCEL_DELIVERED'")
                    .param("p", parcelId).query(Long.class).single();

            // Foreign network dispatcher cannot view outbox, audit parcel, or redeliver foreign outbox message.
            assertEquals(0, expect(200, otherDispatcher.get("/staff/mq/outbox?waybillNo=" + waybill)).path("total").asInt());
            assertEquals(0L, expect(200, otherDispatcher.get("/staff/consistency/audit?waybillNo=" + waybill))
                    .path("checkedParcels").asLong());
            expect(404, otherDispatcher.post("/staff/mq/outbox/" + outboxId + "/redeliver",
                    Map.of(), otherDispatcher.csrf()));

            // Resume only on foreign network must NOT steal/count JIANGAN-DEMO's pending outbox row.
            var otherResume = expect(200, otherDispatcher.post("/staff/mq/relay/resume", Map.of(), otherDispatcher.csrf()));
            assertEquals(0, otherResume.path("relayedCount").asInt());

            // Manual triggerRelay on JIANGAN-DEMO succeeds with 200 and drains its own outbox (or already drained by poll).
            var manualRelay = expect(200, dispatcher.post("/staff/mq/outbox/relay", Map.of(), dispatcher.csrf()));
            assertTrue(manualRelay.path("pendingRemaining").asLong() >= 0L);
        }
    }

    private long feeCount(long network, long parcelId) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM settlement_ledger
                WHERE network_id=:n AND parcel_id=:p AND biz_type IN ('DELIVERY_FEE', 'RECONCILE_COMPENSATION')
                """).param("n", network).param("p", parcelId).query(Long.class).single();
    }

    private record CourierFixture(String loginName, long workerId) {}

    private CourierFixture createCourier(long network, String loginName) {
        LocalDateTime now = BeijingTime.now();
        long worker = insert(jdbc.sql("""
                INSERT INTO worker_profile (unit_id, worker_no, kind, display_name)
                VALUES (:u, :no, 'NETWORK_COURIER', :name)
                """).param("u", network).param("no", "W-" + shortId()).param("name", "演练配送员-" + loginName));
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, worker_id, login_name, password_hash, role_code, status,
                    must_change_password)
                VALUES (:u, :w, :login, :hash, 'NETWORK_COURIER', 'ACTIVE', FALSE)
                """).param("u", network).param("w", worker).param("login", loginName)
                .param("hash", passwords.encode("Fault-Pass-001")).update();
        LocalDateTime start = now.minusHours(1);
        long shift = insert(jdbc.sql("""
                INSERT INTO duty_shift (unit_id, service_date, code, starts_at, ends_at)
                VALUES (:u, :d, :code, :s, :e)
                """).param("u", network).param("d", start.toLocalDate())
                .param("code", "FS-" + shortId()).param("s", start).param("e", start.plusHours(8)));
        jdbc.sql("INSERT INTO shift_member (shift_id, worker_id, duty_status) VALUES (:s, :w, 'ON_DUTY')")
                .param("s", shift).param("w", worker).update();
        return new CourierFixture(loginName, worker);
    }

    private AuthHttpClient loginCourier(String loginName) throws Exception {
        var client = new AuthHttpClient(port);
        expect(200, client.post("/employee-auth/login",
                Map.of("loginName", loginName, "password", "Fault-Pass-001"), client.csrf()));
        return client;
    }

    private long outForDelivery(long network, long worker, String waybill) {
        LocalDateTime now = BeijingTime.now();
        long parcel = insert(jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, recipient_phone, stage, holder_kind, holder_worker_id, created_at, updated_at)
                VALUES (:n, :w, '+8610000000101', 'OUT_FOR_DELIVERY', 'WORKER', :worker, :now, :now)
                """).param("n", network).param("w", waybill).param("worker", worker).param("now", now));
        jdbc.sql("""
                INSERT INTO delivery_agreement (parcel_id, method, home_address, confirmation_source, confirmed_at)
                VALUES (:p, 'HOME', '故障演练上门地址', 'SYNTHETIC', :now)
                """).param("p", parcel).param("now", now).update();
        long shift = jdbc.sql("""
                SELECT s.id FROM duty_shift s JOIN shift_member m ON m.shift_id=s.id
                WHERE s.unit_id=:n AND m.worker_id=:w ORDER BY s.id DESC LIMIT 1
                """).param("n", network).param("w", worker).query(Long.class).single();
        long trip = insert(jdbc.sql("""
                INSERT INTO delivery_trip (origin_unit_id, shift_id, worker_id, status, opened_at, route_version)
                VALUES (:u, :s, :w, 'OPEN', :now, 0)
                """).param("u", network).param("s", shift).param("w", worker).param("now", now));
        long pickedEvent = event(parcel, "COURIER_PICKED_UP", "dispatcher-zhou");
        jdbc.sql("INSERT INTO trip_parcel (trip_id, parcel_id, received_event_id) VALUES (:t, :p, :e)")
                .param("t", trip).param("p", parcel).param("e", pickedEvent).update();
        return parcel;
    }

    private long event(long parcel, String type, String loginName) {
        long operation = insert(jdbc.sql("""
                INSERT INTO operation_receipt (actor_type, actor_id, command, operation_key, request_hash)
                SELECT 'EMPLOYEE', id, 'FAULT-TEST', :key, UNHEX(SHA2(:key, 256))
                FROM employee_account WHERE login_name=:login
                """).param("key", parcel + "-" + type + "-" + UUID.randomUUID()).param("login", loginName));
        return insert(jdbc.sql("""
                INSERT INTO parcel_event (parcel_id, event_type, actor_employee_id, actor_unit_id, operation_receipt_id, occurred_at, details)
                SELECT :p, :t, id, unit_id, :op, :now, JSON_OBJECT()
                FROM employee_account WHERE login_name=:login
                """).param("p", parcel).param("t", type).param("op", operation)
                .param("now", BeijingTime.now()).param("login", loginName));
    }

    private void activateOnce(String loginName) throws Exception {
        boolean mustChange = jdbc.sql("SELECT must_change_password FROM employee_account WHERE login_name=:login")
                .param("login", loginName).query(Boolean.class).single();
        if (mustChange) {
            activate(port, loginName);
        }
    }

    private long insert(JdbcClient.StatementSpec spec) {
        var key = new GeneratedKeyHolder();
        spec.update(key, "id");
        return key.getKey().longValue();
    }

    private static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }
}
