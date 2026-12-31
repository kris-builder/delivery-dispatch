package org.example.delivery;

import java.util.List;
import java.util.Map;

import org.example.delivery.messaging.OutboxRelay;
import org.example.delivery.time.BeijingTime;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

import static org.example.delivery.AuthHttpClient.expect;
import static org.example.delivery.InboundBatchTests.BATCHES;
import static org.example.delivery.InboundBatchTests.activate;
import static org.example.delivery.InboundBatchTests.login;
import static org.example.delivery.InboundBatchTests.manifest;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B1～B3 核心闭环（任务书 05A/10A/11A/17B）：在职默认在岗 → 入库按片区生效负责人自动分配 →
 * 配送员本人扫码领取（无趟次/授权/班次）→ 签收；以及本人一次回库保留负责人、返站后当天可再领。
 */
@Import(TestcontainersConfiguration.class)
@ActiveProfiles("identity-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"delivery.demo.temporary-password=Demo-Temporary-001",
                "delivery.rocketmq.enabled=false", "delivery.redis.distributed-lock.enabled=false"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CourierCoreLoopTests {
    private static final String PICKUP_ITEMS = "/staff/me/pickup-items";
    private static final String CURRENT_WORK = "/staff/me/current-work";
    private static final String PICKUPS = "/staff/me/pickups";
    private static final String LOAD_RETURNS = "/staff/me/load-returns";

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired OutboxRelay outbox;
    private static final long CHEN_PUBLIC_WORKER = 34005;
    private long chenEmployeeId;
    private String eastAreaId;

    @BeforeAll
    void setup() throws Exception {
        for (String name : List.of("dispatcher-zhou", "operator-xu")) {
            activate(port, name);
        }
        try (var dispatcher = login(port, "dispatcher-zhou")) {
            var areas = expect(200, dispatcher.get("/staff/areas")).path("items");
            String east = null;
            for (var area : areas) {
                if ("EAST".equals(area.path("code").asText())) {
                    east = area.path("id").asText();
                }
            }
            assertNotNull(east);
            eastAreaId = east;
            expect(201, dispatcher.post("/staff/area-rules",
                    Map.of("street", "江岸配送街", "community", "东区直派小区", "areaId", east), dispatcher.csrf()));
        }
        EmployeeFixtures.bindDemoCourier(jdbc, "courier-chen", "courier-chen-acc");
        chenEmployeeId = jdbc.sql("""
                SELECT w.id FROM employee w JOIN org_unit u ON u.id = w.unit_id
                WHERE u.code = 'JIANGAN-DEMO' AND w.employee_no = 'courier-chen'
                """).query(Long.class).single();
        assertNotEquals(CHEN_PUBLIC_WORKER, chenEmployeeId);
        assertEquals(1, jdbc.sql("UPDATE employee SET legacy_worker_id=:alias WHERE id=:id")
                .param("alias", CHEN_PUBLIC_WORKER).param("id", chenEmployeeId).update());
    }

    private String receiveHome(String waybill, String sourceBatch) throws Exception {
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu")) {
            var batch = expect(201, dispatcher.post(BATCHES, manifest(sourceBatch, List.of(
                    Map.of("waybillNo", waybill, "street", "江岸配送街", "community", "东区直派小区"))),
                    dispatcher.csrf()));
            InboundBatchTests.confirmHome(jdbc, waybill);
            String scans = BATCHES + "/" + batch.path("id").asText() + "/receipts";
            expect(201, operator.post(scans, Map.of("waybillNo", waybill), operator.csrf(), "recv-" + waybill));
        }
        return waybill;
    }

    private long parcelId(String waybill) {
        return jdbc.sql("SELECT id FROM parcel WHERE waybill_no = :w").param("w", waybill).query(Long.class).single();
    }

    @Test
    void ordinaryManifestWithNoSeededAgreementClosesToOneDeliveryFee() throws Exception {
        String waybill = "000CORE0001";
        String address = "Core Loop Road, Building 12";
        String batchId;
        long parcelId;
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu")) {
            importWaybill(dispatcher, "CORE-SIGN-EARLIER", waybill, "Older pre-alert address");
            var inputManifest = manifest("CORE-SIGN", List.of(directLine(waybill, address)));
            expect(403, operator.post(BATCHES, inputManifest, operator.csrf()));
            batchId = expect(201, dispatcher.post(BATCHES, inputManifest, dispatcher.csrf())).path("id").asText();
            assertEquals(batchId, expect(200, dispatcher.post(BATCHES, inputManifest, dispatcher.csrf())).path("id").asText());
            expect(409, dispatcher.post(BATCHES,
                    manifest("CORE-SIGN", List.of(directLine(waybill, "Rejected fingerprint change"))), dispatcher.csrf()));
            parcelId = parcelId(waybill);
            assertEquals(0, agreements(parcelId));
            String scans = BATCHES + "/" + batchId + "/receipts";
            var input = Map.of("waybillNo", waybill);
            var receipt = expect(201, operator.post(scans, input, operator.csrf(), "recv-" + waybill));
            assertEquals(receipt, expect(201, operator.post(scans, input, operator.csrf(), "recv-" + waybill)));
            assertEquals(receipt.path("receiptId"),
                    expect(200, operator.post(scans, input, operator.csrf(), "recv-duplicate")).path("receiptId"));
            assertEquals("READY", expect(200, dispatcher.get(BATCHES + "/" + batchId))
                    .path("expected").get(0).path("progress").asText());
            assertEquals(1, agreements(parcelId));
            assertEquals(1, jdbc.sql("""
                    SELECT COUNT(*) FROM parcel p JOIN parcel_event t ON t.id=p.active_task_event_id AND t.parcel_id=p.id
                    JOIN employee e ON e.id=p.task_confirmed_employee_id
                    JOIN inbound_receipt r ON r.id=t.source_receipt_id AND r.parcel_id=p.id
                    JOIN parcel_event scan ON scan.id=r.scan_event_id AND scan.id=t.cause_event_id
                    WHERE p.id=:parcel AND p.task_method='HOME' AND p.task_home_address=:address
                      AND p.task_source='NETWORK_DEFAULT' AND e.login_name='operator-xu'
                      AND p.task_consent_reference IS NULL AND p.preference_home_only=FALSE
                      AND t.event_type='TASK_RECORDED' AND t.operation_receipt_id=scan.operation_receipt_id
                      AND t.task_source_batch_id=r.batch_id AND t.task_confirmed_at=p.task_confirmed_at
                      AND NOT EXISTS(SELECT 1 FROM outbox_event o WHERE o.parcel_id=p.id
                        AND JSON_UNQUOTE(JSON_EXTRACT(o.payload_json,'$.sourceEventId'))=CAST(t.id AS CHAR))
                    """).param("parcel", parcelId).param("address", address).query(Integer.class).single());
        }
        assertEquals(chenEmployeeId, jdbc.sql("SELECT assigned_employee_id FROM parcel WHERE id=:id")
                .param("id", parcelId).query(Long.class).single());
        try (var courier = login(port, "courier-chen-acc")) {
            var session = expect(200, courier.get("/auth/session"));
            assertEquals(chenEmployeeId, session.path("employeeId").asLong());
            assertEquals(CHEN_PUBLIC_WORKER, session.path("workerId").asLong());
            var items = expect(200, courier.get(PICKUP_ITEMS)).path("items");
            assertTrue(items.toString().contains(waybill));
            var pickupInput = Map.of("waybillNo", waybill);
            var pickup = expect(201, courier.post(PICKUPS, pickupInput, courier.csrf(), "pick-" + waybill));
            assertEquals(pickup, expect(201, courier.post(PICKUPS, pickupInput, courier.csrf(), "pick-" + waybill)));
            assertEquals(address, pickup.path("homeAddress").asText());
            assertEquals(CHEN_PUBLIC_WORKER, pickup.path("workerId").asLong());
            assertEquals(chenEmployeeId, jdbc.sql("SELECT holder_employee_id FROM parcel WHERE id=:id")
                    .param("id", parcelId).query(Long.class).single());
            assertEquals(CHEN_PUBLIC_WORKER, jdbc.sql("""
                    SELECT JSON_UNQUOTE(JSON_EXTRACT(result, '$.result.workerId')) FROM operation_receipt
                    WHERE actor_id=:employee AND command='COURIER_PICKUP' AND operation_key=:key
                    """).param("employee", chenEmployeeId).param("key", "pick-" + waybill).query(Long.class).single());
            assertEquals("WORKER", jdbc.sql("SELECT holder_kind FROM parcel WHERE id=:id").param("id", parcelId)
                    .query(String.class).single());
            var work = expect(200, courier.get(CURRENT_WORK)).path("work");
            assertTrue(work.path("items").toString().contains(waybill));
            String signPath = "/staff/parcels/" + parcelId + "/delivery-results";
            var signInput = Map.of("receivedEventId", pickup.path("receivedEventId").asText(), "signType", "SELF");
            var sign = expect(200, courier.post(signPath, signInput, courier.csrf(), "sign-" + waybill));
            assertEquals(sign, expect(200, courier.post(signPath, signInput, courier.csrf(), "sign-" + waybill)));
            // A delayed retry must return the stored v1 receipt, not reinterpret its worker alias as an FK.
            assertEquals(pickup, expect(201, courier.post(PICKUPS, pickupInput, courier.csrf(), "pick-" + waybill)));
            assertEquals("DELIVERED", jdbc.sql("SELECT stage FROM parcel WHERE id=:id").param("id", parcelId)
                    .query(String.class).single());
            assertNull(jdbc.sql("SELECT pickup_event_id FROM parcel WHERE id=:id").param("id", parcelId)
                    .query(Long.class).optional().orElse(null));
        }
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM delivery_action d JOIN custody_handover h ON h.event_id=d.event_id
                WHERE d.parcel_id=:parcel AND d.row_kind='RESULT' AND d.action_kind='DELIVERED_TO_RECIPIENT' AND d.destination_snapshot=:address
                  AND d.task_event_id IS NOT NULL AND d.task_revision IS NOT NULL
                  AND d.pickup_event_id IS NOT NULL AND h.from_kind='WORKER' AND h.from_employee_id=:worker AND h.to_kind='RECIPIENT'
                """).param("parcel", parcelId).param("address", address).param("worker", chenEmployeeId)
                .query(Integer.class).single());
        // The relay sends no more than one ready event per waybill per pass to preserve order.
        for (int pass = 0; pass < 4; pass++) {
            outbox.relayPending(BeijingTime.now().plusSeconds(1));
        }
        assertEquals("SENT", jdbc.sql("SELECT status FROM outbox_event WHERE parcel_id=:parcel AND event_type='PARCEL_DELIVERED'")
                .param("parcel", parcelId).query(String.class).single());
        assertEquals("1.50", jdbc.sql("""
                SELECT l.amount FROM settlement_ledger l JOIN delivery_action d ON d.event_id=l.source_event_id
                WHERE l.parcel_id=:parcel AND d.row_kind='RESULT' AND d.action_kind='DELIVERED_TO_RECIPIENT' AND l.biz_type='DELIVERY_FEE' AND l.beneficiary_employee_id=:worker
                """).param("parcel", parcelId).param("worker", chenEmployeeId)
                .query(java.math.BigDecimal.class).single().toPlainString());
    }

    @Test
    void laterManifestAndDuplicateScanDoNotBackfillAnAlreadyReceivedWaybill() throws Exception {
        String waybill = "000CORE0010";
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu")) {
            String firstBatch = importWaybill(dispatcher, "CORE-NO-DESTINATION", waybill, null);
            var input = Map.of("waybillNo", waybill);
            var receipt = expect(201, operator.post(BATCHES + "/" + firstBatch + "/receipts", input,
                    operator.csrf(), "no-destination"));
            long parcelId = parcelId(waybill);
            assertEquals("PENDING_DELIVERY_TASK", expect(200, dispatcher.get(BATCHES + "/" + firstBatch))
                    .path("expected").get(0).path("progress").asText());
            assertEquals(0, agreements(parcelId));
            String later = importWaybill(dispatcher, "CORE-LATE-ADDRESS", waybill, "Later pre-alert address");
            var replay = expect(200, operator.post(BATCHES + "/" + later + "/receipts", input,
                    operator.csrf(), "no-destination-duplicate"));
            assertEquals("ALREADY_RECEIVED", replay.path("status").asText());
            assertEquals(receipt.path("receiptId"), replay.path("receiptId"));
            assertEquals(0, agreements(parcelId));
            assertNull(jdbc.sql("SELECT assigned_employee_id FROM parcel WHERE id=:id").param("id", parcelId)
                    .query(Long.class).optional().orElse(null));
        }
    }

    @Test
    void conflictingAddressAfterReceiptVoidDoesNotReplaceExistingTaskOrAllowManualAreaAssignment() throws Exception {
        String waybill = "000CORE0011";
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu")) {
            String firstBatch = importWaybill(dispatcher, "CORE-VOID-ORIGINAL", waybill, "Original accepted address");
            var input = Map.of("waybillNo", waybill);
            var first = expect(201, operator.post(BATCHES + "/" + firstBatch + "/receipts", input,
                    operator.csrf(), "origin-receipt"));
            String receipt = first.path("receiptId").asText();
            expect(200, dispatcher.post("/staff/inbound-receipts/" + receipt + "/voids",
                    Map.of("reason", "Verify corrected manifest", "expectedVersion", first.path("parcelVersion").asText()),
                    dispatcher.csrf(), "void-origin-receipt"));
            String later = importWaybill(dispatcher, "CORE-VOID-CONFLICT", waybill, "Conflicting address");
            var second = expect(201, operator.post(BATCHES + "/" + later + "/receipts", input,
                    operator.csrf(), "conflicting-address-receipt"));
            assertEquals("PENDING_AREA", second.path("status").asText());
            assertEquals("DELIVERY_ADDRESS_CONFLICT", second.path("pendingAreaReason").asText());
            long parcelId = parcelId(waybill);
            var bad = expect(409, operator.post("/staff/parcels/" + parcelId + "/area-assignments",
                    Map.of("areaId", eastAreaId), operator.csrf(), "conflicting-address-patch"));
            assertEquals("DELIVERY_ADDRESS_CONFLICT", bad.path("code").asText());
            assertEquals(1, agreements(parcelId));
            assertEquals("Original accepted address", jdbc.sql(
                    "SELECT task_home_address FROM parcel WHERE id=:parcel")
                    .param("parcel", parcelId).query(String.class).single());
            assertNull(jdbc.sql("SELECT assigned_employee_id FROM parcel WHERE id=:id").param("id", parcelId)
                    .query(Long.class).optional().orElse(null));
        }
    }

    @Test
    void unknownAreaCanBeConfirmedManuallyWithoutRecreatingTheHomeTask() throws Exception {
        String waybill = "000CORE0012";
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu")) {
            String batch = expect(201, dispatcher.post(BATCHES, manifest("CORE-MANUAL-AREA", List.of(
                    Map.of("waybillNo", waybill, "street", "Unmapped street", "community", "Unmapped estate",
                            "address", "Unmapped estate, Building 12"))), dispatcher.csrf())).path("id").asText();
            var scanned = expect(201, operator.post(BATCHES + "/" + batch + "/receipts", Map.of("waybillNo", waybill),
                    operator.csrf(), "manual-area-receipt"));
            assertEquals("PENDING_AREA", scanned.path("status").asText());
            long id = parcelId(waybill);
            assertEquals(1, agreements(id));
            expect(200, operator.post("/staff/parcels/" + id + "/area-assignments", Map.of("areaId", eastAreaId),
                    operator.csrf(), "confirm-manual-area"));
            assertEquals(1, agreements(id));
            assertEquals(chenEmployeeId, jdbc.sql("SELECT assigned_employee_id FROM parcel WHERE id=:id")
                    .param("id", id).query(Long.class).single());
        }
    }

    private String importWaybill(AuthHttpClient dispatcher, String source, String waybill, String address) throws Exception {
        return expect(201, dispatcher.post(BATCHES, manifest(source, List.of(directLine(waybill, address))),
                dispatcher.csrf())).path("id").asText();
    }

    private static Map<String, String> directLine(String waybill, String address) {
        var line = new java.util.HashMap<>(Map.of("waybillNo", waybill, "street", "江岸配送街",
                "community", "东区直派小区"));
        if (address != null) line.put("address", address);
        return line;
    }

    private int agreements(long parcelId) {
        return jdbc.sql("SELECT COUNT(*) FROM parcel_event WHERE parcel_id=:parcel AND task_revision IS NOT NULL")
                .param("parcel", parcelId).query(Integer.class).single();
    }

    @Test
    void loadReturnKeepsAssignedAndAllowsSameDayRepickup() throws Exception {
        String waybill = receiveHome("000CORE0002", "CORE-RETURN");
        long id = parcelId(waybill);
        try (var courier = login(port, "courier-chen-acc")) {
            var pickup = expect(201, courier.post(PICKUPS, Map.of("waybillNo", waybill), courier.csrf(), "pick-" + waybill));
            var returned = expect(200, courier.post(LOAD_RETURNS,
                    Map.of("waybillNo", waybill, "reasonCode", "LOAD_RETURN", "receivedEventId", pickup.path("receivedEventId").asText()), courier.csrf(), "ret-" + waybill));
            assertEquals("IN_STATION", returned.path("parcelStage").asText(), "普通回库直接回到在库可领状态");
            assertTrue(returned.path("restorable").asBoolean(), "本人在岗且无拦截应可再领");
            long chenWorkerAlias = jdbc.sql("SELECT legacy_worker_id FROM employee WHERE id=:id")
                    .param("id", chenEmployeeId).query(Long.class).single();
            assertNotEquals(chenEmployeeId, chenWorkerAlias);
            assertEquals(Long.toString(chenWorkerAlias), returned.path("assignedWorkerId").asText());
            assertEquals("IN_STATION", jdbc.sql("SELECT stage FROM parcel WHERE id = :id")
                    .param("id", id).query(String.class).single());
            assertEquals(chenEmployeeId, jdbc.sql("SELECT assigned_employee_id FROM parcel WHERE id = :id")
                    .param("id", id).query(Long.class).single(), "回库应保留负责人");
            assertNull(jdbc.sql("SELECT pickup_event_id FROM parcel WHERE id = :id").param("id", id)
                    .query(Long.class).optional().orElse(null), "回库应结束本次领取");
            // 当天本人可直接再领（无需操作员返站）。
            expect(201, courier.post(PICKUPS, Map.of("waybillNo", waybill), courier.csrf(), "repick-" + waybill));
            assertEquals("WORKER", jdbc.sql("SELECT holder_kind FROM parcel WHERE id = :id").param("id", id)
                    .query(String.class).single(), "回库后本人当天可再领");
            assertEquals("OUT_FOR_DELIVERY", jdbc.sql("SELECT stage FROM parcel WHERE id = :id").param("id", id)
                    .query(String.class).single());
        }
    }

    @Test
    void failedDeliveryKeepsParcelInHandAndCanStillBeDelivered() throws Exception {
        String waybill = receiveHome("000CORE0003", "CORE-FAIL");
        long id = parcelId(waybill);
        try (var courier = login(port, "courier-chen-acc")) {
            var pickup = expect(201, courier.post(PICKUPS, Map.of("waybillNo", waybill), courier.csrf(), "pick-" + waybill));
            var fail = expect(200, courier.post("/staff/parcels/" + id + "/delivery-attempts",
                    Map.of("receivedEventId", pickup.path("receivedEventId").asText(), "reasonCode", "ACCESS_BLOCKED"), courier.csrf(), "fail-" + waybill));
            assertEquals(fail, expect(200, courier.post("/staff/parcels/" + id + "/delivery-attempts",
                    Map.of("receivedEventId", pickup.path("receivedEventId").asText(), "reasonCode", "ACCESS_BLOCKED"),
                    courier.csrf(), "fail-" + waybill)));
            assertEquals("OUT_FOR_DELIVERY", fail.path("parcelStage").asText(), "受阻仍手持，不强制回库");
            assertEquals("WORKER", jdbc.sql("SELECT holder_kind FROM parcel WHERE id = :id").param("id", id)
                    .query(String.class).single());
            assertEquals(1, openProblems(id));
            assertEquals(1, jdbc.sql("""
                    SELECT COUNT(*) FROM parcel p JOIN delivery_action a ON a.parcel_id=p.id
                    JOIN parcel_event t ON t.id=a.task_event_id AND t.parcel_id=a.parcel_id
                    WHERE p.id=:id AND a.task_event_id=p.active_task_event_id
                      AND a.task_revision=t.task_revision AND t.event_type='TASK_SNAPSHOT_SYNTHETIC'
                      AND t.task_source='SYNTHETIC' AND t.operation_receipt_id IS NULL
                      AND a.row_kind='ATTEMPT' AND a.action_kind='FAILED'
                      AND a.pickup_event_id=p.pickup_event_id AND a.counts_as_attempt AND a.reason_code='ACCESS_BLOCKED'
                    """).param("id",id).query(Integer.class).single());
            // 障碍解除后同一配送员直接签收，无需重新领取。
            var done = expect(200, courier.post("/staff/parcels/" + id + "/delivery-results",
                    Map.of("receivedEventId", pickup.path("receivedEventId").asText(), "signType", "SELF"), courier.csrf(), "sign-" + waybill));
            assertEquals("DELIVERED", done.path("parcelStage").asText());
            assertEquals(0, openProblems(id), "签收应自动关闭配送问题");
            assertEquals(1, jdbc.sql("""
                    SELECT COUNT(*) FROM delivery_action a JOIN delivery_action r
                      ON a.parcel_id=r.parcel_id AND a.task_event_id=r.task_event_id
                        AND a.task_revision=r.task_revision AND a.pickup_event_id=r.pickup_event_id
                    WHERE a.parcel_id=:id AND a.row_kind='ATTEMPT' AND a.action_kind='FAILED' AND a.attempt_no=1
                      AND r.row_kind='RESULT' AND r.action_kind='DELIVERED_TO_RECIPIENT'
                    """).param("id", id).query(Integer.class).single());
        }
    }

    private int openProblems(long parcelId) {
        return jdbc.sql("SELECT COUNT(*) FROM issue_case WHERE reported_parcel_id = :id "
                + "AND kind = 'DELIVERY_PROBLEM' AND status = 'OPEN'").param("id", parcelId)
                .query(Integer.class).single();
    }
}