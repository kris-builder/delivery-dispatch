package org.example.delivery;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.example.delivery.messaging.OutboxRelay;
import org.example.delivery.time.BeijingTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import static org.example.delivery.AuthHttpClient.expect;
import static org.example.delivery.InboundBatchTests.BATCHES;
import static org.example.delivery.InboundBatchTests.activate;
import static org.example.delivery.InboundBatchTests.login;
import static org.example.delivery.InboundBatchTests.manifest;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real HTTP + MySQL scenarios for relay recovery, idempotent retention case projection,
 * and cross-domain physical custody consistency.
 */
@Import(TestcontainersConfiguration.class)
@ActiveProfiles("identity-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "delivery.demo.temporary-password=Demo-Temporary-001",
        "delivery.ops.fault-demo-enabled=true",
        "delivery.rocketmq.poll-millis=200"
})
class FaultRecoveryAndConsistencyHttpTests {
    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired PasswordEncoder passwords;
    @Autowired OutboxRelay outboxRelay;
    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping mappings;

    @AfterEach
    void ensureRelayResumed() {
        if (outboxRelay.isPaused()) {
            outboxRelay.resumeAndRelay();
        }
    }

    @Test
    void deliveredFactsStayCommittedWhileLifecycleMessageWaitsForRelay() throws Exception {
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
                    Map.of("receivedEventId", AuthHttpClient.pickupEvent(jdbc, parcelId), "signType", "SELF"), courierClient.csrf(), "fault-del-" + waybill));

            // The completed business fact is committed independently of the pending event.
            assertSingleCourierDelivery(parcelId, courier.workerId());
            assertEquals("DELIVERED", jdbc.sql("SELECT stage FROM parcel WHERE id=:p")
                    .param("p", parcelId).query(String.class).single());

            // Step 3: Dispatcher inspects outbox backlog and finds PENDING PARCEL_DELIVERED message.
            var outboxPage = expect(200, dispatcher.get("/staff/mq/outbox?status=PENDING&waybillNo=" + waybill));
            assertTrue(outboxPage.path("relayPaused").asBoolean());
            assertTrue(outboxPage.path("faultDemoEnabled").asBoolean());
            assertEquals(1, outboxPage.path("total").asInt());
            var pendingEntry = outboxPage.path("items").get(0);
            assertEquals("PARCEL_DELIVERED", pendingEntry.path("eventType").asText());
            assertEquals("PENDING", pendingEntry.path("status").asText());
            String outboxId = pendingEntry.path("id").asText();

            // A pending delivery notification does not make a valid physical handover inconsistent.
            var pendingAudit = expect(200, dispatcher.get("/staff/consistency/audit?waybillNo=" + waybill));
            assertTrue(pendingAudit.path("healthy").asBoolean());
            assertEquals(0, pendingAudit.path("errorCount").asInt());

            // Resume consumption: the local transport acknowledges the committed lifecycle event.
            var resumed = expect(200, dispatcher.post("/staff/mq/relay/resume", Map.of(), dispatcher.csrf()));
            assertFalse(resumed.path("paused").asBoolean());
            assertTrue(resumed.path("relayedCount").asInt() >= 1);
            assertEquals("SENT", jdbc.sql("SELECT status FROM outbox_event WHERE id=:id")
                    .param("id", Long.parseLong(outboxId)).query(String.class).single());

            // Redelivery must neither duplicate the facts nor repeat a completed consumption.
            for (int i = 0; i < 3; i++) {
                var redelivered = expect(200, dispatcher.post("/staff/mq/outbox/" + outboxId + "/redeliver",
                        Map.of(), dispatcher.csrf()));
                assertEquals("DONE", redelivered.path("consumeResult").asText());
                assertFalse(redelivered.has("deliveryFeeCount"));
            }
            assertSingleCourierDelivery(parcelId, courier.workerId());
            assertEquals(1L, jdbc.sql("""
                    SELECT COUNT(*) FROM mq_consume_dedup WHERE biz_key=:key AND consume_status='DONE' AND attempt_count=1
                    """).param("key", "outbox:" + outboxId).query(Long.class).single());
            int retiredRoute = dispatcher.get("/staff/notifications?parcelId=" + parcelId).statusCode();
            assertTrue(retiredRoute == 404 || retiredRoute == 403);

            // Step 6: Consistency audit now reports healthy = true.
            var cleanAudit = expect(200, dispatcher.get("/staff/consistency/audit?waybillNo=" + waybill));
            assertTrue(cleanAudit.path("healthy").asBoolean());
            assertEquals(0, cleanAudit.path("errorCount").asInt());
        }
    }

    @Test
    void realInboundSchedulesRetentionAndRedeliveryDoesNotDuplicateTheCase() throws Exception {
        activateOnce("dispatcher-zhou");
        activateOnce("operator-xu");
        String waybill = "RET-" + shortId();
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu")) {
            expect(200, dispatcher.post("/staff/mq/relay/pause", Map.of(), dispatcher.csrf()));
            String batchId = expect(201, dispatcher.post(BATCHES,
                    manifest("RET-BATCH-" + shortId(), List.of(Map.of("waybillNo", waybill))), dispatcher.csrf()))
                    .path("id").asText();
            expect(201, operator.post(BATCHES + "/" + batchId + "/receipts",
                    Map.of("waybillNo", waybill), operator.csrf(), "ret-inbound-" + waybill));

            var alertEvent = jdbc.sql("""
                    SELECT id, delay_seconds FROM outbox_event
                    WHERE waybill_no=:w AND event_type='RETENTION_CHECK_6H' AND status='PENDING'
                    """).param("w", waybill).query().singleRow();
            long outboxId = ((Number) alertEvent.get("id")).longValue();
            assertEquals(21600, ((Number) alertEvent.get("delay_seconds")).intValue());
            assertEquals(0, retentionCaseCount(waybill));
            // Advance only this fixture's persisted deadline; no wall-clock wait or fake issue row.
            jdbc.sql("UPDATE outbox_event SET deliver_after=:due WHERE id=:id")
                    .param("id", outboxId).param("due", BeijingTime.now().minusSeconds(1)).update();
            expect(200, dispatcher.post("/staff/mq/relay/resume", Map.of(), dispatcher.csrf()));
            assertEquals(1, retentionCaseCount(waybill));

            for (int i = 0; i < 3; i++) {
                var response = expect(200, dispatcher.post("/staff/mq/outbox/" + outboxId + "/redeliver",
                        Map.of(), dispatcher.csrf()));
                assertEquals("DONE", response.path("consumeResult").asText());
            }
            assertEquals(1, retentionCaseCount(waybill));
            assertEquals(1, jdbc.sql("""
                    SELECT COUNT(*) FROM issue_action a JOIN issue_case c ON c.id=a.issue_id
                    JOIN parcel p ON p.id=c.reported_parcel_id AND p.network_id=c.network_id
                    WHERE p.waybill_no=:w AND c.category='RETENTION' AND a.action_type='RETENTION_ALERT'
                    """).param("w", waybill).query(Integer.class).single());
        }
    }

    private int retentionCaseCount(String waybill) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM issue_case c JOIN parcel p ON p.id=c.reported_parcel_id AND p.network_id=c.network_id
                WHERE p.waybill_no=:w AND c.category='RETENTION' AND c.kind='RETENTION_6H_UNASSIGNED' AND c.status='OPEN'
                """).param("w", waybill).query(Integer.class).single();
    }

    @Test
    void consistencyAuditDetectsStageHolderAndPickupCustodyAnomalies() throws Exception {
        activateOnce("dispatcher-zhou");
        long network = jdbc.sql("SELECT id FROM org_unit WHERE code='JIANGAN-DEMO'").query(Long.class).single();
        String badWaybill = "AUD-" + shortId();
        LocalDateTime now = BeijingTime.now();

        // Construct a parcel with broken invariants: DELIVERED stage but NETWORK holder, no delivery_action RESULT,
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
        // 悬挂的本次领件事件：DELIVERED 仍挂 pickup_event_id → TRIP_CUSTODY_MISMATCH。
        long pickedEvent = event(parcelId, "COURIER_PICKED_UP", "dispatcher-zhou");
        jdbc.sql("UPDATE parcel SET pickup_event_id=:e WHERE id=:p")
                .param("e", pickedEvent).param("p", parcelId).update();
        String wrongPickupWaybill="AUD-PICKUP-"+shortId();
        long worker=createCourier(network,"audit-courier-"+shortId()).workerId();
        long wrongPickupParcel=insert(jdbc.sql("""
                INSERT INTO parcel(network_id,waybill_no,stage,holder_kind,holder_employee_id,pickup_event_id,created_at,updated_at)
                VALUES(:n,:w,'OUT_FOR_DELIVERY','WORKER',:worker,:event,:now,:now)
                """).param("n",network).param("w",wrongPickupWaybill).param("worker",worker)
                .param("event",pickedEvent).param("now",now));

        try (var dispatcher = login(port, "dispatcher-zhou")) {
            var wrongPickup=expect(200,dispatcher.get("/staff/consistency/audit?waybillNo="+wrongPickupWaybill));
            assertEquals(List.of("TRIP_CUSTODY_MISMATCH"),wrongPickup.path("anomalies")
                    .findValues("code").stream().map(tools.jackson.databind.JsonNode::asText).toList(),wrongPickup.toString());
            var report = expect(200, dispatcher.get("/staff/consistency/audit?waybillNo=" + badWaybill));
            assertFalse(report.path("healthy").asBoolean());
            assertEquals(1L, report.path("checkedParcels").asLong());
            List<String> codes = report.path("anomalies").findValues("code").stream()
                    .map(tools.jackson.databind.JsonNode::asText).toList();
            assertTrue(codes.contains("STAGE_HOLDER_MISMATCH"), "Codes: " + codes);
            assertTrue(codes.contains("DELIVERED_RESULT_MISMATCH"), "Codes: " + codes);
            assertTrue(codes.contains("TRIP_CUSTODY_MISMATCH"), "Codes: " + codes);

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
            jdbc.sql("DELETE FROM parcel WHERE id=:p").param("p",wrongPickupParcel).update();
            jdbc.sql("DELETE FROM parcel_event WHERE parcel_id=:p").param("p", parcelId).update();
            jdbc.sql("DELETE FROM parcel WHERE id IN (:p1, :p2, :p3)")
                    .param("p1", parcelId).param("p2", nullDeliveredId).param("p3", nullUnitInStationId).update();
        }
    }

    @Test
    void auditReportsMissingTransferItemOnlyForCurrentTransferCustodyAndWithinNetwork() throws Exception {
        activateOnce("dispatcher-zhou");
        activateOnce("dispatcher-other");
        long network=jdbc.sql("SELECT id FROM org_unit WHERE code='JIANGAN-DEMO'").query(Long.class).single();
        long station=jdbc.sql("SELECT id FROM org_unit WHERE code='PICKUP-DEMO-A' AND parent_id=:n")
                .param("n",network).query(Long.class).single();
        String transit="AUD-TRANSIT-"+shortId(), atStation="AUD-STATION-"+shortId(), ordinary="AUD-ORD-"+shortId();
        jdbc.sql("""
                INSERT INTO parcel(network_id,waybill_no,stage,holder_kind,holder_unit_id,holder_station_id,created_at,updated_at)
                VALUES(:n,:transit,'IN_TRANSFER','NETWORK',:n,NULL,NOW(6),NOW(6)),
                      (:n,:stationWaybill,'AT_PICKUP_STATION','PICKUP_STATION',NULL,:station,NOW(6),NOW(6)),
                      (:n,:ordinary,'IN_STATION','NETWORK',:n,NULL,NOW(6),NOW(6))
                """).param("n",network).param("transit",transit).param("stationWaybill",atStation)
                .param("station",station).param("ordinary",ordinary).update();
        try(var dispatcher=login(port,"dispatcher-zhou");var foreign=login(port,"dispatcher-other")) {
            for(String waybill:List.of(transit,atStation)) {
                var audit=expect(200,dispatcher.get("/staff/consistency/audit?waybillNo="+waybill));
                assertEquals(1,audit.path("checkedParcels").asInt());
                assertFalse(audit.path("healthy").asBoolean());
                assertEquals(List.of("AUTHORIZATION_CUSTODY_MISMATCH"),audit.path("anomalies")
                        .findValues("code").stream().map(tools.jackson.databind.JsonNode::asText).toList(),audit.toString());
                assertTrue(audit.path("anomalies").get(0).path("detail").asText().contains("authorization_status=MISSING"));
                var other=expect(200,foreign.get("/staff/consistency/audit?waybillNo="+waybill));
                assertEquals(0,other.path("checkedParcels").asInt());
                assertTrue(other.path("anomalies").isEmpty());
            }
            var local=expect(200,dispatcher.get("/staff/consistency/audit?waybillNo="+ordinary));
            assertEquals(1,local.path("checkedParcels").asInt());
            assertTrue(local.path("healthy").asBoolean(),local.toString());
        } finally {
            jdbc.sql("DELETE FROM parcel WHERE network_id=:network AND waybill_no IN(:ways)")
                    .param("network",network).param("ways",List.of(transit,atStation,ordinary)).update();
        }
    }

    @Test
    void retiredAmountRoutesHaveNoMvcMappingOrAuthorizedFallback() throws Exception {
        var paths = mappings.getHandlerMethods().keySet().stream()
                .flatMap(mapping -> mapping.getPatternValues().stream()).toList();
        assertTrue(paths.contains("/api/v1/staff/mq/outbox")); // Positive control for the actual MVC mappings.
        assertTrue(paths.stream().noneMatch(path -> path.startsWith("/api/v1/staff/settlement")));
        activateOnce("dispatcher-zhou");
        try (var dispatcher = login(port, "dispatcher-zhou")) {
            assertRetired(dispatcher.get("/staff/settlement/ledger").statusCode());
            assertRetired(dispatcher.post("/staff/settlement/reconcile/run", Map.of(),
                    dispatcher.csrf()).statusCode());
            assertRetired(dispatcher.post("/staff/settlement/appeals/42/approve", Map.of(),
                    dispatcher.csrf(), "retired-approve").statusCode());
        }
    }

    private static void assertRetired(int status) {
        assertTrue(status == 404 || status == 403, "Retired route returned status " + status);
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
                INSERT INTO employee (network_id, unit_id, login_name, password_hash, role_code, login_status, must_change_password, session_version)
                VALUES (:u, :u, :login, :hash, 'NETWORK_DISPATCHER', 'ACTIVE', FALSE, 0)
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
                    Map.of("receivedEventId", AuthHttpClient.pickupEvent(jdbc, parcelId), "signType", "SELF"), courierClient.csrf(), "iso-del-" + waybill));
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

    private void assertSingleCourierDelivery(long parcelId, long worker) {
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM delivery_action a JOIN custody_handover h ON h.event_id=a.event_id
                WHERE a.parcel_id=:p AND a.row_kind='RESULT' AND a.action_kind='DELIVERED_TO_RECIPIENT'
                  AND h.from_kind='WORKER' AND h.from_employee_id=:worker AND h.to_kind='RECIPIENT'
                """).param("p", parcelId).param("worker", worker).query(Integer.class).single());
    }

    private record CourierFixture(String loginName, long workerId) {}

    private CourierFixture createCourier(long network, String loginName) {
        long worker = EmployeeFixtures.createCourier(jdbc, network, "W-" + shortId(), loginName,
                passwords.encode("Fault-Pass-001"));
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
                INSERT INTO parcel (network_id, waybill_no, recipient_phone, stage, holder_kind, holder_employee_id, created_at, updated_at)
                VALUES (:n, :w, '+8610000000101', 'OUT_FOR_DELIVERY', 'WORKER', :worker, :now, :now)
                """).param("n", network).param("w", waybill).param("worker", worker).param("now", now));
        TaskFixtures.synthetic(jdbc, parcel, "HOME", null, null, "故障演练上门地址", now);
        long pickedEvent = event(parcel, "COURIER_PICKED_UP", "dispatcher-zhou");
        jdbc.sql("UPDATE parcel SET assigned_employee_id=:w, pickup_event_id=:e WHERE id=:p")
                .param("w", worker).param("e", pickedEvent).param("p", parcel).update();
        jdbc.sql("""
                INSERT INTO custody_handover (event_id, from_kind, from_unit_id, to_kind, to_employee_id)
                VALUES (:e, 'NETWORK', :n, 'WORKER', :w)
                """).param("e", pickedEvent).param("n", network).param("w", worker).update();
        return parcel;
    }

    private long event(long parcel, String type, String loginName) {
        long operation = insert(jdbc.sql("""
                INSERT INTO operation_receipt (actor_type, actor_id, command, operation_key, request_hash)
                SELECT 'EMPLOYEE', id, 'FAULT-TEST', :key, UNHEX(SHA2(:key, 256))
                FROM employee WHERE login_name=:login
                """).param("key", parcel + "-" + type + "-" + UUID.randomUUID()).param("login", loginName));
        return insert(jdbc.sql("""
                INSERT INTO parcel_event (parcel_id, event_type, actor_employee_id, actor_unit_id, operation_receipt_id, occurred_at, details)
                SELECT :p, :t, id, unit_id, :op, :now, JSON_OBJECT()
                FROM employee WHERE login_name=:login
                """).param("p", parcel).param("t", type).param("op", operation)
                .param("now", BeijingTime.now()).param("login", loginName));
    }

    private void activateOnce(String loginName) throws Exception {
        boolean mustChange = jdbc.sql("SELECT must_change_password FROM employee WHERE login_name=:login")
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
