package org.example.delivery;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;

import static org.example.delivery.AuthHttpClient.expect;
import static org.example.delivery.InboundBatchTests.activate;
import static org.example.delivery.InboundBatchTests.login;
import static org.example.delivery.InboundBatchTests.manifest;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("identity-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"delivery.demo.temporary-password=Demo-Temporary-001", "spring.application.name=receiving-test"})
class TransferReceivingHttpTests {
    private static final String BATCHES = "/staff/transfer-batches";

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;

    @Test
    void contractedHomeParcelIsAutomaticallyTransferredAndShelved() throws Exception {
        for (String account : List.of("dispatcher-zhou", "operator-xu", "station-leader-b")) activateIfNeeded(account);
        String network = value("SELECT id FROM org_unit WHERE code='JIANGAN-DEMO'");
        String station = value("SELECT id FROM org_unit WHERE code='PICKUP-DEMO-B'");
        String area = value("SELECT id FROM delivery_area WHERE network_id=" + network + " AND code='WEST'");
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu");
             var leader = login(port, "station-leader-b")) {
            String publicPoint = expect(201, dispatcher.post("/staff/pickup-stations",
                    Map.of("stationId", station, "areaId", area, "address", "包干测试驿站"), dispatcher.csrf()))
                    .path("pickupPointId").asText();
            assertEquals("station:" + station, publicPoint);
            String point = station;
            jdbc.sql("UPDATE delivery_area SET fulfillment_mode='PICKUP_STATION', contracted_station_id=:point WHERE id=:area")
                    .param("point", point).param("area", area).update();
            jdbc.sql("""
                    INSERT INTO area_rule(network_id,street,community,area_id,updated_by)
                    SELECT :network,'江岸配送街','西区直派小区',:area,id FROM employee
                    WHERE login_name='dispatcher-zhou'
                    ON DUPLICATE KEY UPDATE area_id=:area,active=TRUE
                    """).param("network", network).param("area", area).update();
            String waybill = "CONTRACT-HOME-001";
            String inbound = expect(201, dispatcher.post("/staff/inbound-batches", manifest("CONTRACT-HOME",
                    List.of(Map.of("waybillNo", waybill, "street", "江岸配送街", "community", "西区直派小区",
                            "address", "Contracted area, test building 12"))),
                    dispatcher.csrf())).path("id").asText();
            String receipts = "/staff/inbound-batches/" + inbound + "/receipts";
            var scan = Map.of("waybillNo", waybill);
            var received = concurrentReplay(operator, receipts, scan, "contract-scan", 201);
            var duplicate = expect(200, operator.post(receipts, scan, operator.csrf(), "contract-scan-new-key"));
            assertEquals("ALREADY_RECEIVED", duplicate.path("status").asText());
            assertEquals(received.path("receiptId"), duplicate.path("receiptId"));
            assertEquals(1, jdbc.sql("""
                    SELECT COUNT(*) FROM parcel_event e JOIN parcel p ON p.id=e.parcel_id
                    WHERE p.waybill_no=:waybill AND e.event_type='STATION_TRANSFER_AUTHORIZED'
                    """).param("waybill", waybill).query(Integer.class).single());
            String transfer = value("""
                    SELECT b.id FROM transfer_batch b JOIN transfer_item i ON i.batch_id=b.id
                    JOIN parcel p ON p.id=i.parcel_id WHERE p.waybill_no='CONTRACT-HOME-001'
                    """);
            assertEquals("HOME", value("""
                    SELECT p.task_method FROM parcel p
                    WHERE p.waybill_no='CONTRACT-HOME-001' AND p.active_task_event_id IS NOT NULL
                    """));
            assertAuditHealthy(dispatcher, waybill);
            // The event is immutable; deliberately corrupt only the current projection.
            try {
                jdbc.sql("UPDATE parcel SET task_home_address=CONCAT(task_home_address,'!') WHERE waybill_no=:waybill")
                        .param("waybill",waybill).update();
                assertAuditCode(dispatcher,waybill,"TASK_PROJECTION_MISMATCH");
            } finally {
                jdbc.sql("""
                        UPDATE parcel p JOIN parcel_event t ON t.id=p.active_task_event_id AND t.parcel_id=p.id
                        SET p.task_home_address=t.task_home_address WHERE p.waybill_no=:waybill
                        """).param("waybill",waybill).update();
            }
            assertAuditHealthy(dispatcher, waybill);
            String staffPath = BATCHES + "/" + transfer;
            var load = request("0", List.of(line("SEND", waybill)));
            expect(200, operator.post(staffPath + "/loads", load, operator.csrf(), "contract-load"));
            assertEquals("IN_TRANSFER",value("SELECT stage FROM parcel WHERE waybill_no='CONTRACT-HOME-001'"));
            assertAuditHealthy(dispatcher, waybill);
            var arrival = request("1", List.of(line("RECEIVE", waybill)));
            expect(200, leader.post(staffPath + "/receipts", arrival, leader.csrf(), "contract-arrival"));
            assertEquals(point, value("SELECT holder_station_id FROM parcel WHERE waybill_no='CONTRACT-HOME-001'"));
            assertAuditHealthy(dispatcher, waybill);
            String stationPath = "/staff/pickup-stations/" + station;
            var shelving = expect(200, leader.post(stationPath + "/shelvings",
                    Map.of("waybillNo", waybill, "shelf", "A01"), leader.csrf(), "contract-shelve"));
            assertAuditHealthy(dispatcher, waybill);
            try {
                jdbc.sql("""
                        UPDATE transfer_item i JOIN parcel p ON p.id=i.parcel_id
                        SET i.ready_code=CONCAT(IF(LEFT(i.ready_code,1)='0','1','0'),SUBSTRING(i.ready_code,2))
                        WHERE p.waybill_no=:waybill AND i.ready_action_id IS NOT NULL
                        """).param("waybill",waybill).update();
                assertAuditCode(dispatcher,waybill,"PICKUP_READY_PROJECTION_MISMATCH");
            } finally {
                restoreReadyProjection(waybill);
            }
            try {
                jdbc.sql("""
                        UPDATE transfer_item i JOIN parcel p ON p.id=i.parcel_id
                        SET i.code_expires_at=NULL WHERE p.waybill_no=:waybill AND i.ready_action_id IS NOT NULL
                        """).param("waybill",waybill).update();
                assertAuditCode(dispatcher,waybill,"PICKUP_READY_PROJECTION_MISMATCH");
            } finally {
                restoreReadyProjection(waybill);
            }
            assertAuditHealthy(dispatcher, waybill);
            expect(200, leader.post(stationPath + "/pickup-confirmations",
                    Map.of("waybillNo", waybill, "pickupCode", shelving.path("pickupCode").asText()),
                    leader.csrf(), "contract-pickup"));
            assertEquals("DELIVERED", value("SELECT stage FROM parcel WHERE waybill_no='CONTRACT-HOME-001'"));
            // 包干片区收件人要求上门：不自动分拨入驿站，留网点待上门（统一偏好规则）。
            String homeOnlyWaybill = "CONTRACT-HOME-002";
            String inbound2 = expect(201, dispatcher.post("/staff/inbound-batches", manifest("CONTRACT-HOME2",
                    List.of(Map.of("waybillNo", homeOnlyWaybill, "street", "江岸配送街", "community", "西区直派小区",
                            "address", "Contracted area, test building 12"))),
                    dispatcher.csrf())).path("id").asText();
            jdbc.sql("UPDATE parcel SET preference_home_only=TRUE WHERE waybill_no=:w")
                    .param("w", homeOnlyWaybill).update();
            expect(201, operator.post("/staff/inbound-batches/" + inbound2 + "/receipts",
                    Map.of("waybillNo", homeOnlyWaybill), operator.csrf(), "contract-home-only-scan"));
            assertEquals("IN_STATION", value("SELECT stage FROM parcel WHERE waybill_no='CONTRACT-HOME-002'"));
            assertEquals("0", value("""
                    SELECT COUNT(*) FROM parcel_event e JOIN parcel p ON p.id=e.parcel_id
                    WHERE p.waybill_no='CONTRACT-HOME-002' AND e.event_type='STATION_TRANSFER_AUTHORIZED'
                    """));
        }
    }

    @Test
    void twoPartyHandoverRecordsOnlyActualCustodyAndReplaysAtomically() throws Exception {
        for (String account : List.of("dispatcher-zhou", "dispatcher-other", "station-leader-a", "station-leader-b",
                "operator-xu")) {
            activateIfNeeded(account);
        }
        String network = value("SELECT id FROM org_unit WHERE code = 'JIANGAN-DEMO'");
        String station = value("SELECT id FROM org_unit WHERE code = 'PICKUP-DEMO-A'");
        String area = value("SELECT MIN(id) FROM delivery_area WHERE network_id = " + network);
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu");
             var foreignDispatcher = login(port, "dispatcher-other");
             var leader = login(port, "station-leader-a"); var otherLeader = login(port, "station-leader-b")) {
            String publicPoint = expect(201, dispatcher.post("/staff/pickup-stations",
                    Map.of("stationId", station, "areaId", area, "address", "批签测试驿站"), dispatcher.csrf()))
                    .path("pickupPointId").asText();
            assertEquals("station:" + station, publicPoint);
            String point = station;
            account("receiving-sorter", "PICKUP_STATION_SORTER", station);
            try (var sorter = login(port, "receiving-sorter")) {
                var items = IntStream.rangeClosed(1, 23).mapToObj(i -> parcel(network, point, waybill(i))).toList();
                String direct = parcel(network, null, "DIRECT-ONLY").get("parcelId");
                String inbound = expect(201, dispatcher.post("/staff/inbound-batches",
                        manifest("PS02-PREEXISTING", List.of(Map.of("waybillNo", "PS02-PLAN-SEED"))),
                        dispatcher.csrf())).path("id").asText();
                authorizeDirectPickup(network, inbound, direct);
                String approval = approval(network, items.get(21).get("parcelId"));
                var published = expect(201, dispatcher.post(BATCHES,
                        Map.of("targetUnitId", station, "items", items),
                        dispatcher.csrf(), "publish-receiving"));
                String batch = published.path("id").asText();
                String staff = BATCHES + "/" + batch;
                String handover = staff + "/handover";
                assertEquals(batch, expect(200, operator.get(BATCHES)).path("items").get(0).path("id").asText());
                expect(404, foreignDispatcher.get(handover));
                expect(403, sorter.get(handover));
                var loads = new ArrayList<Map<String, String>>();
                IntStream.rangeClosed(1, 20).forEach(i -> loads.add(line("SEND", waybill(i))));
                var load = request("0", loads);
                expect(403, dispatcher.post(staff + "/loads", load, dispatcher.csrf(), "dispatcher-load"));
                expect(403, sorter.post(staff + "/loads", load, sorter.csrf(), "sorter-load"));
                expect(409, operator.post(staff + "/loads",
                        request("0", List.of(line("SEND", "DIRECT-ONLY"))), operator.csrf(), "direct-scan"));
                jdbc.sql("UPDATE parcel SET stage = 'QUARANTINED' WHERE id = :id")
                        .param("id", items.get(22).get("parcelId")).update();
                expect(409, operator.post(staff + "/loads",
                        request("0", List.of(line("SEND", waybill(23)))), operator.csrf(), "quarantined"));
                expect(200, operator.post(staff + "/loads", load, operator.csrf(), "load"));
                assertEquals("20", value("SELECT COUNT(*) FROM transfer_item WHERE sent_event_id IS NOT NULL"));
                assertEquals("20", value("SELECT COUNT(*) FROM custody_handover WHERE from_kind='NETWORK' AND to_kind='NETWORK'"));
                assertEquals("NETWORK", value("SELECT holder_kind FROM parcel WHERE waybill_no='" + waybill(21) + "'"));
                assertEquals("NETWORK", value("SELECT holder_kind FROM parcel WHERE id=" + direct));
                assertEquals("1", value("SELECT COUNT(*) FROM parcel WHERE id=" + direct + " AND assigned_employee_id IS NOT NULL"));

                var lines = new ArrayList<Map<String, String>>();
                IntStream.rangeClosed(1, 18).forEach(i -> lines.add(line("RECEIVE", waybill(i))));
                lines.add(Map.of("outcome", "DAMAGED", "waybillNo", waybill(19), "evidence", "外包装破损照片 A"));
                lines.add(Map.of("outcome", "MISSING", "waybillNo", waybill(20), "evidence", "网点与站长清点缺件"));
                lines.add(Map.of("outcome", "WRONG", "observedWaybillNo", "000Unlisted", "evidence", "错件标签照片 B"));
                var arrival = request("1", lines);
                expect(403, dispatcher.post(staff + "/receipts", arrival, dispatcher.csrf(), "dispatcher-receive"));
                expect(403, sorter.post(staff + "/receipts", arrival, sorter.csrf(), "sorter-receive"));
                expect(404, otherLeader.post(staff + "/receipts", arrival, otherLeader.csrf(), "other-station"));
                expect(409, leader.post(staff + "/receipts",
                        request("0", lines), leader.csrf(), "mismatch"));
                jdbc.sql("""
                        ALTER TABLE issue_action ADD CONSTRAINT fail_transfer_receipt
                        CHECK (reason <> '错件标签照片 B')
                        """).update();
                try {
                    expect(500, leader.post(staff + "/receipts", arrival, leader.csrf(), "receive"));
                    assertEquals("0", value("SELECT COUNT(*) FROM transfer_item WHERE received_event_id IS NOT NULL"));
                    assertEquals("0", value("SELECT COUNT(*) FROM issue_case WHERE category='TRANSFER'"));
                    assertEquals("0", value("SELECT COUNT(*) FROM issue_case WHERE transfer_batch_id=" + batch));
                    assertEquals("20", value("SELECT COUNT(*) FROM custody_handover"));
                } finally {
                    jdbc.sql("ALTER TABLE issue_action DROP CHECK fail_transfer_receipt").update();
                }
                var result = concurrentReplay(leader, staff + "/receipts", arrival, "receive", 200);
                assertEquals(result, expect(200, leader.post(staff + "/receipts", arrival, leader.csrf(), "receive")));
                assertEquals("IDEMPOTENCY_KEY_REUSED", expect(409, leader.post(staff + "/receipts",
                        request("1", lines.subList(1, lines.size())), leader.csrf(), "receive")).path("code").asText());
                assertEquals("18", value("SELECT COUNT(*) FROM transfer_item WHERE received_event_id IS NOT NULL"));
                assertEquals("18", value("SELECT COUNT(*) FROM parcel WHERE holder_station_id = " + point));
                assertEquals("18", value("""
                        SELECT COUNT(*) FROM parcel p JOIN org_unit pp ON pp.id=p.holder_station_id
                        WHERE p.holder_kind='PICKUP_STATION' AND p.holder_unit_id IS NULL
                          AND p.holder_employee_id IS NULL AND pp.id=
                        """ + station));
                assertEquals("2", value("""
                        SELECT COUNT(*) FROM issue_case c JOIN transfer_item i ON i.id=c.transfer_item_id AND c.last_handover_event_id=i.sent_event_id
                        JOIN parcel p ON p.id=i.parcel_id AND p.holder_kind='NETWORK'
                        WHERE c.category='TRANSFER' AND c.kind IN ('MISSING','DAMAGED') AND i.received_event_id IS NULL
                        """));
                assertEquals("1", value("""
                        SELECT COUNT(*) FROM issue_case c
                        WHERE c.category='TRANSFER' AND c.transfer_item_id IS NULL AND c.reported_parcel_id IS NULL AND c.observed_waybill_no='000Unlisted'
                          AND c.kind='WRONG' AND c.last_handover_event_id IS NULL
                        """));
                assertEquals("0", value("SELECT COUNT(*) FROM transfer_item WHERE returned_event_id IS NOT NULL"));
                assertEquals("0", value("SELECT COUNT(*) FROM custody_handover WHERE to_kind='PICKUP_STATION' AND from_kind='NETWORK' AND to_station_id IS NULL"));
                var view = expect(200, leader.get(handover));
                assertEquals(23, view.path("items").size());
                assertEquals(3, view.path("differences").size());
                assertEquals("外包装破损照片 A", view.path("differences").get(0).path("evidence").asText());
                assertEquals("PENDING_RETURN", view.path("differences").get(0).path("returnStatus").asText());

                // A separately approved parcel still requires a separate evidence-based arrival check.
                var release = request("2", List.of(line("SEND", waybill(22))));
                expect(200, operator.post(staff + "/loads", release, operator.csrf(), "approved-load"));
                expect(409, leader.post(staff + "/receipts",
                        request("3", List.of(line("RECEIVE", waybill(22)))), leader.csrf(), "treat-as-normal"));
                var reviewed = request("3", List.of(Map.of("outcome", "RECEIVE_APPROVED", "waybillNo", waybill(22),
                        "approvalId", approval, "evidence", "已对照放行照片 A，外箱无新增损伤")));
                expect(200, leader.post(staff + "/receipts", reviewed, leader.csrf(), "approved-arrival"));
                assertEquals("1", value("""
                        SELECT COUNT(*) FROM transfer_item i
                        JOIN custody_handover h ON h.event_id=i.received_event_id
                        JOIN parcel p ON p.id=i.parcel_id AND p.waybill_no='000PS22'
                        WHERE h.condition_code='IN_PERSON_INSPECTION'
                        """));
                assertTrue(expect(200, leader.get(handover)).path("items").get(21).path("inPersonInspection").asBoolean());
            }
        }
    }

    private void activateIfNeeded(String account) throws Exception {
        if (jdbc.sql("SELECT must_change_password FROM employee WHERE login_name=:account")
                .param("account", account).query(Boolean.class).single()) activate(port, account);
    }

    private static JsonNode concurrentReplay(AuthHttpClient client, String path, Map<String, ?> body, String key,
                                             int status) throws Exception {
        var csrf = client.csrf();
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> {
                start.await();
                return expect(status, client.post(path, body, csrf, key));
            });
            var second = pool.submit(() -> {
                start.await();
                return expect(status, client.post(path, body, csrf, key));
            });
            start.countDown();
            var result = first.get(15, TimeUnit.SECONDS);
            assertEquals(result, second.get(15, TimeUnit.SECONDS));
            return result;
        }
    }

    private static Map<String, ?> request(String version, List<Map<String, String>> items) {
        return Map.of("expectedVersion", version, "items", items);
    }

    private static Map<String, String> line(String outcome, String waybill) {
        return Map.of("outcome", outcome, "waybillNo", waybill);
    }

    private static String waybill(int i) {
        return "000PS%02d".formatted(i);
    }

    private void account(String name, String role, String unit) {
        jdbc.sql("""
                INSERT INTO employee (network_id, unit_id, login_name, password_hash, role_code,
                                      login_status, must_change_password, session_version)
                SELECT COALESCE(u.parent_id, u.id), u.id, :name, a.password_hash, :role, 'ACTIVE', FALSE, 0
                FROM employee a CROSS JOIN org_unit u WHERE a.login_name = 'operator-xu' AND u.id = :unit
                """).param("unit", unit).param("name", name).param("role", role).update();
    }

    private Map<String, String> parcel(String network, String point, String waybill) {
        jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, stage, holder_kind, holder_unit_id, created_at, updated_at)
                VALUES (:network, :waybill, 'IN_STATION', 'NETWORK', :network, NOW(6), NOW(6))
                """).param("network", network).param("waybill", waybill).update();
        String id = jdbc.sql("SELECT id FROM parcel WHERE waybill_no=:waybill")
                .param("waybill", waybill).query(String.class).single();
        TaskFixtures.synthetic(jdbc, id, point == null ? "HOME" : "PICKUP", point, null, point == null ? "演示上门地址" : null, null);
        return Map.of("parcelId", id, "expectedParcelVersion", "0");
    }

    private void authorizeDirectPickup(String network, String inbound, String parcel) {
        // 新模型：上门件直接记现任负责人（assigned_employee_id），不再走草案/班次/上门授权链。
        jdbc.sql("""
                UPDATE parcel p JOIN employee w ON w.unit_id = p.network_id AND w.employee_no = 'courier-chen'
                SET p.assigned_employee_id = w.id
                WHERE p.id = :parcel
                """).param("parcel", parcel).update();
        assertEquals("1", value("SELECT COUNT(*) FROM parcel WHERE id=" + parcel + " AND assigned_employee_id IS NOT NULL"));
    }

    private String approval(String network, String parcel) {
        jdbc.sql("""
                INSERT INTO issue_case (network_id,category,reported_parcel_id,linked_parcel_id,kind, discovered_phase, discovered_unit_id,
                    handling_unit_id, status, discovered_at)
                VALUES (:unit,'LEGACY',:parcel,:parcel,'DAMAGED', 'INBOUND', :unit, :unit, 'APPROVED_CONTINUE', NOW(6))
                """).param("unit", network).param("parcel", parcel).update();
        String id = value("SELECT id FROM issue_case WHERE reported_parcel_id=" + parcel);
        jdbc.sql("""
                INSERT INTO issue_action (network_id,issue_id,action_type,actor_employee_id,acted_at,reason,details)
                SELECT network_id,:id,'RECIPIENT_APPROVED_CONTINUE', id, NOW(6), '收件人同意继续配送',
                       JSON_OBJECT('evidenceRef', '照片 A', 'damageScope', 'OUTER_PACKAGING')
                FROM employee WHERE login_name='operator-xu'
                """).param("id", id).update();
        return id;
    }

    private void restoreReadyProjection(String waybill) {
        jdbc.sql("""
                UPDATE transfer_item i JOIN parcel p ON p.id=i.parcel_id
                JOIN delivery_action a ON a.id=i.ready_action_id AND a.parcel_id=p.id
                SET i.ready_code=a.pickup_code,i.code_expires_at=a.code_expires_at
                WHERE p.waybill_no=:waybill
                """).param("waybill",waybill).update();
    }

    private void assertAuditHealthy(AuthHttpClient dispatcher,String waybill) throws Exception {
        var audit=expect(200,dispatcher.get("/staff/consistency/audit?waybillNo="+waybill));
        assertEquals(1,audit.path("checkedParcels").asInt());
        assertTrue(audit.path("healthy").asBoolean(),audit.toString());
    }

    private void assertAuditCode(AuthHttpClient dispatcher,String waybill,String code) throws Exception {
        var audit=expect(200,dispatcher.get("/staff/consistency/audit?waybillNo="+waybill));
        assertEquals(1,audit.path("checkedParcels").asInt());
        assertEquals(List.of(code),audit.path("anomalies").findValues("code").stream().map(JsonNode::asText).toList(),audit.toString());
    }

    private String value(String query) {
        return jdbc.sql(query).query(String.class).single();
    }
}