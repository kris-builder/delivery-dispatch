package org.example.delivery;

import java.util.ArrayList;
import java.util.LinkedHashMap;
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
    private static final String WORKBENCH = "/staff/transfer-driver/batches";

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
            String point = expect(201, dispatcher.post("/staff/pickup-stations",
                    Map.of("stationId", station, "areaId", area, "address", "包干测试驿站"), dispatcher.csrf()))
                    .path("pickupPointId").asText();
            driver(dispatcher, "contract-driver", network);
            jdbc.sql("UPDATE delivery_area SET fulfillment_mode='PICKUP_STATION', contracted_point_id=:point WHERE id=:area")
                    .param("point", point).param("area", area).update();
            jdbc.sql("""
                    INSERT INTO area_rule(network_id,street,community,area_id,updated_by)
                    SELECT :network,'江岸配送街','西区直派小区',:area,id FROM employee_account
                    WHERE login_name='dispatcher-zhou'
                    ON DUPLICATE KEY UPDATE area_id=:area,active=TRUE
                    """).param("network", network).param("area", area).update();
            String waybill = "CONTRACT-HOME-001";
            String inbound = expect(201, dispatcher.post("/staff/inbound-batches", manifest("CONTRACT-HOME",
                    List.of(Map.of("waybillNo", waybill, "street", "江岸配送街", "community", "西区直派小区"))),
                    dispatcher.csrf())).path("id").asText();
            DraftPlanHttpTests.confirmHome(jdbc, waybill);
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
                    SELECT a.method FROM delivery_agreement a JOIN parcel p ON p.id=a.parcel_id
                    WHERE p.waybill_no='CONTRACT-HOME-001' AND a.superseded_at IS NULL
                    """));
            String assignedDriver = value("""
                    SELECT e.login_name FROM transfer_batch b JOIN employee_account e ON e.worker_id=b.driver_id
                    WHERE b.id=
                    """ + transfer);
            try (var driver = login(port, assignedDriver)) {
                String driverPath = WORKBENCH + "/" + transfer;
                String staffPath = BATCHES + "/" + transfer;
                var load = request("0", List.of(line("SEND", waybill)));
                expect(200, operator.post(staffPath + "/loads",
                        commit(load, confirm(driver, driverPath, "load", load, "contract-load-confirm")),
                        operator.csrf(), "contract-load"));
                var arrival = request("1", List.of(line("RECEIVE", waybill)));
                expect(200, leader.post(staffPath + "/receipts",
                        commit(arrival, confirm(driver, driverPath, "arrival", arrival, "contract-arrival-confirm")),
                        leader.csrf(), "contract-arrival"));
                assertEquals(point, value("SELECT holder_point_id FROM parcel WHERE waybill_no='CONTRACT-HOME-001'"));
                String stationPath = "/staff/pickup-stations/" + station;
                var shelving = expect(200, leader.post(stationPath + "/shelvings",
                        Map.of("waybillNo", waybill, "shelf", "A01"), leader.csrf(), "contract-shelve"));
                expect(200, leader.post(stationPath + "/pickup-confirmations",
                        Map.of("waybillNo", waybill, "pickupCode", shelving.path("pickupCode").asText()),
                        leader.csrf(), "contract-pickup"));
                assertEquals("DELIVERED", value("SELECT stage FROM parcel WHERE waybill_no='CONTRACT-HOME-001'"));
            }
            // 包干片区收件人要求上门：不自动分拨入驿站，留网点待上门（统一偏好规则）。
            String homeOnlyWaybill = "CONTRACT-HOME-002";
            String inbound2 = expect(201, dispatcher.post("/staff/inbound-batches", manifest("CONTRACT-HOME2",
                    List.of(Map.of("waybillNo", homeOnlyWaybill, "street", "江岸配送街", "community", "西区直派小区"))),
                    dispatcher.csrf())).path("id").asText();
            DraftPlanHttpTests.confirmHome(jdbc, homeOnlyWaybill);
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
            String point = expect(201, dispatcher.post("/staff/pickup-stations",
                    Map.of("stationId", station, "areaId", area, "address", "批签测试驿站"), dispatcher.csrf()))
                    .path("pickupPointId").asText();
            String driverId = driver(dispatcher, "driver-receiving-a", network);
            String otherDriverId = driver(dispatcher, "driver-receiving-b", network);
            driver(foreignDispatcher, "driver-receiving-foreign", value("SELECT id FROM org_unit WHERE code='OTHER-DEMO'"));
            account("receiving-sorter", "PICKUP_STATION_SORTER", station, null);
            try (var driver = login(port, "driver-receiving-a"); var other = login(port, "driver-receiving-b");
                 var foreignDriver = login(port, "driver-receiving-foreign"); var sorter = login(port, "receiving-sorter")) {
                var items = IntStream.rangeClosed(1, 23).mapToObj(i -> parcel(network, point, waybill(i))).toList();
                String direct = parcel(network, null, "DIRECT-ONLY").get("parcelId");
                String inbound = expect(201, dispatcher.post("/staff/inbound-batches",
                        manifest("PS02-PREEXISTING", List.of(Map.of("waybillNo", "PS02-PLAN-SEED"))),
                        dispatcher.csrf())).path("id").asText();
                authorizeDirectPickup(network, inbound, direct);
                String approval = approval(network, items.get(21).get("parcelId"));
                var published = expect(201, dispatcher.post(BATCHES,
                        Map.of("targetUnitId", station, "driverId", driverId, "items", items),
                        dispatcher.csrf(), "publish-receiving"));
                String batch = published.path("id").asText();
                String staff = BATCHES + "/" + batch;
                String driverPath = WORKBENCH + "/" + batch;
                assertEquals(batch, expect(200, driver.get(WORKBENCH)).path("items").get(0).path("id").asText());
                expect(404, other.get(driverPath));
                expect(404, foreignDriver.get(driverPath));
                expect(403, sorter.get(driverPath));
                expect(403, driver.post("/staff/me/pickups", Map.of("waybillNo", "DIRECT-ONLY", "expectedAuthorizationVersion", "0"),
                        driver.csrf(), "direct"));
                var loads = new ArrayList<Map<String, String>>();
                IntStream.rangeClosed(1, 20).forEach(i -> loads.add(line("SEND", waybill(i))));
                var load = request("0", loads);
                expect(404, other.post(driverPath + "/load-confirmations", load, other.csrf(), "other-driver"));
                expect(404, foreignDriver.post(driverPath + "/load-confirmations", load, foreignDriver.csrf(), "foreign"));
                expect(409, driver.post(driverPath + "/load-confirmations",
                        request("0", List.of(line("SEND", "DIRECT-ONLY"))), driver.csrf(), "direct-scan"));
                jdbc.sql("UPDATE parcel SET stage = 'QUARANTINED' WHERE id = :id")
                        .param("id", items.get(22).get("parcelId")).update();
                expect(409, driver.post(driverPath + "/load-confirmations",
                        request("0", List.of(line("SEND", waybill(23)))), driver.csrf(), "quarantined"));
                var confirm = confirm(driver, driverPath, "load", load, "driver-load");
                assertEquals(confirm, confirm(driver, driverPath, "load", load, "driver-load"));
                var loadCommit = commit(load, confirm);
                expect(403, driver.post(staff + "/loads", loadCommit, driver.csrf(), "driver-load-as-staff"));
                expect(403, dispatcher.post(staff + "/loads", loadCommit, dispatcher.csrf(), "dispatcher-load"));
                expect(200, operator.post(staff + "/loads", loadCommit, operator.csrf(), "load"));
                assertEquals("20", value("SELECT COUNT(*) FROM transfer_item WHERE sent_event_id IS NOT NULL"));
                assertEquals("20", value("SELECT COUNT(*) FROM custody_handover WHERE from_kind='NETWORK' AND to_kind='WORKER'"));
                assertEquals("NETWORK", value("SELECT holder_kind FROM parcel WHERE waybill_no='" + waybill(21) + "'"));
                assertEquals("NETWORK", value("SELECT holder_kind FROM parcel WHERE id=" + direct));
                assertEquals("ACTIVE", value("SELECT status FROM parcel_authorization WHERE parcel_id=" + direct));

                var lines = new ArrayList<Map<String, String>>();
                IntStream.rangeClosed(1, 18).forEach(i -> lines.add(line("RECEIVE", waybill(i))));
                lines.add(Map.of("outcome", "DAMAGED", "waybillNo", waybill(19), "evidence", "外包装破损照片 A"));
                lines.add(Map.of("outcome", "MISSING", "waybillNo", waybill(20), "evidence", "司机与站长清点缺件"));
                lines.add(Map.of("outcome", "WRONG", "observedWaybillNo", "000Unlisted", "evidence", "错件标签照片 B"));
                var arrival = request("1", lines);
                var arrivalConfirm = confirm(driver, driverPath, "arrival", arrival, "driver-arrival");
                var receiving = commit(arrival, arrivalConfirm);
                expect(403, driver.post(staff + "/receipts", receiving, driver.csrf(), "driver-receive"));
                expect(403, sorter.post(staff + "/receipts", receiving, sorter.csrf(), "sorter-receive"));
                expect(403, dispatcher.post(staff + "/receipts", receiving, dispatcher.csrf(), "dispatcher-receive"));
                expect(404, otherLeader.post(staff + "/receipts", receiving, otherLeader.csrf(), "other-station"));
                expect(409, leader.post(staff + "/receipts",
                        commit(request("1", lines.subList(1, lines.size())), arrivalConfirm), leader.csrf(), "mismatch"));
                jdbc.sql("""
                        ALTER TABLE exception_action ADD CONSTRAINT fail_transfer_receipt
                        CHECK (reason <> '错件标签照片 B')
                        """).update();
                try {
                    expect(500, leader.post(staff + "/receipts", receiving, leader.csrf(), "receive"));
                    assertEquals("0", value("SELECT COUNT(*) FROM transfer_item WHERE received_event_id IS NOT NULL"));
                    assertEquals("0", value("SELECT COUNT(*) FROM transfer_check"));
                    assertEquals("0", value("SELECT COUNT(*) FROM parcel_exception WHERE transfer_batch_id=" + batch));
                    assertEquals("20", value("SELECT COUNT(*) FROM custody_handover"));
                } finally {
                    jdbc.sql("ALTER TABLE exception_action DROP CHECK fail_transfer_receipt").update();
                }
                var result = concurrentReplay(leader, staff + "/receipts", receiving, "receive", 200);
                assertEquals(result, expect(200, leader.post(staff + "/receipts", receiving, leader.csrf(), "receive")));
                assertEquals("IDEMPOTENCY_KEY_REUSED", expect(409, leader.post(staff + "/receipts",
                        commit(request("1", lines.subList(1, lines.size())), arrivalConfirm),
                        leader.csrf(), "receive")).path("code").asText());
                assertEquals("18", value("SELECT COUNT(*) FROM transfer_item WHERE received_event_id IS NOT NULL"));
                assertEquals("18", value("SELECT COUNT(*) FROM parcel WHERE holder_point_id = " + point));
                assertEquals("18", value("""
                        SELECT COUNT(*) FROM parcel p JOIN pickup_point pp ON pp.id=p.holder_point_id
                        WHERE p.holder_kind='PICKUP_STATION' AND p.holder_unit_id IS NULL
                          AND p.holder_worker_id IS NULL AND pp.site_unit_id=
                        """ + station));
                assertEquals("2", value("""
                        SELECT COUNT(*) FROM transfer_check c JOIN transfer_item i ON i.id=c.item_id
                        JOIN parcel_exception e ON e.id=c.exception_id AND e.last_handover_event_id=i.sent_event_id
                        JOIN parcel p ON p.id=i.parcel_id AND p.holder_kind='WORKER'
                        WHERE c.difference_type IN ('MISSING','DAMAGED') AND i.received_event_id IS NULL
                        """));
                assertEquals("1", value("""
                        SELECT COUNT(*) FROM transfer_check c JOIN parcel_exception e ON e.id=c.exception_id
                        WHERE c.item_id IS NULL AND c.parcel_id IS NULL AND c.observed_waybill_no='000Unlisted'
                          AND c.difference_type='WRONG' AND e.last_handover_event_id IS NULL
                        """));
                assertEquals("0", value("SELECT COUNT(*) FROM transfer_item WHERE returned_event_id IS NOT NULL"));
                assertEquals("0", value("SELECT COUNT(*) FROM custody_handover WHERE to_kind='NETWORK'"));
                var view = expect(200, driver.get(driverPath));
                assertEquals(23, view.path("items").size());
                assertEquals(3, view.path("differences").size());
                assertEquals("外包装破损照片 A", view.path("differences").get(0).path("evidence").asText());
                assertTrue(view.path("differences").get(0).path("driverConfirmedAt").asText().endsWith("+08:00"));

                // A separately approved parcel still requires a separate evidence-based arrival check.
                var release = request("2", List.of(line("SEND", waybill(22))));
                expect(200, operator.post(staff + "/loads", commit(release,
                        confirm(driver, driverPath, "load", release, "approved-load-driver")), operator.csrf(), "approved-load"));
                expect(409, driver.post(driverPath + "/arrival-confirmations",
                        request("3", List.of(line("RECEIVE", waybill(22)))), driver.csrf(), "treat-as-normal"));
                var reviewed = request("3", List.of(Map.of("outcome", "RECEIVE_APPROVED", "waybillNo", waybill(22),
                        "approvalId", approval, "evidence", "已对照放行照片 A，外箱无新增损伤")));
                expect(200, leader.post(staff + "/receipts", commit(reviewed,
                        confirm(driver, driverPath, "arrival", reviewed, "approved-arrival-driver")),
                        leader.csrf(), "approved-arrival"));
                assertEquals("1", value("""
                        SELECT COUNT(*) FROM transfer_item i
                        JOIN custody_handover h ON h.event_id=i.received_event_id
                        JOIN parcel p ON p.id=i.parcel_id AND p.waybill_no='000PS22'
                        WHERE h.condition_code='IN_PERSON_INSPECTION'
                        """));
                assertTrue(expect(200, driver.get(driverPath)).path("items").get(21).path("inPersonInspection").asBoolean());

                jdbc.sql("UPDATE transfer_batch SET driver_id=:driver, version=version+1 WHERE id=:batch")
                        .param("driver", otherDriverId).param("batch", batch).update();
                expect(404, driver.get(driverPath));
                assertEquals(0, expect(200, driver.get(WORKBENCH)).path("items").size());
                expect(404, driver.post(driverPath + "/arrival-confirmations", arrival, driver.csrf(), "driver-arrival"));
                expect(409, leader.post(staff + "/receipts", receiving, leader.csrf(), "receive"));
                expect(200, other.get(driverPath));
            }
        }
    }

    private void activateIfNeeded(String account) throws Exception {
        if (jdbc.sql("SELECT must_change_password FROM employee_account WHERE login_name=:account")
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

    private JsonNode confirm(AuthHttpClient driver, String path, String phase, Map<String, ?> body, String key)
            throws Exception {
        return expect(200, driver.post(path + "/" + phase + "-confirmations", body, driver.csrf(), key));
    }

    private static Map<String, Object> commit(Map<String, ?> request, JsonNode confirmation) {
        var body = new LinkedHashMap<String, Object>(request);
        body.put("confirmationId", confirmation.path("confirmationId").asText());
        return body;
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

    private String driver(AuthHttpClient dispatcher, String name, String network) throws Exception {
        String id = expect(201, dispatcher.post("/staff/transfer-drivers",
                Map.of("workerNo", name, "displayName", name), dispatcher.csrf())).path("id").asText();
        account(name, "NETWORK_TRANSFER_DRIVER", network, id);
        return id;
    }

    private void account(String name, String role, String unit, String worker) {
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, login_name, password_hash, role_code, worker_id, must_change_password)
                SELECT :unit, :name, password_hash, :role, :worker, FALSE
                FROM employee_account WHERE login_name='operator-xu'
                """).param("unit", unit).param("name", name).param("role", role).param("worker", worker).update();
    }

    private Map<String, String> parcel(String network, String point, String waybill) {
        jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, stage, holder_kind, holder_unit_id, created_at, updated_at)
                VALUES (:network, :waybill, 'IN_STATION', 'NETWORK', :network, NOW(6), NOW(6))
                """).param("network", network).param("waybill", waybill).update();
        String id = jdbc.sql("SELECT id FROM parcel WHERE waybill_no=:waybill")
                .param("waybill", waybill).query(String.class).single();
        jdbc.sql("""
                INSERT INTO delivery_agreement
                    (parcel_id, method, pickup_point_id, home_address, confirmation_source, confirmed_at)
                VALUES (:parcel, :method, :point, :address, 'DEMO', NOW(6))
                """).param("parcel", id).param("method", point == null ? "HOME" : "PICKUP")
                .param("point", point).param("address", point == null ? "演示上门地址" : null).update();
        return Map.of("parcelId", id, "expectedParcelVersion", "0");
    }

    private void authorizeDirectPickup(String network, String inbound, String parcel) {
        jdbc.sql("""
                INSERT INTO duty_shift (unit_id, service_date, code, starts_at, ends_at)
                VALUES (:network, CURRENT_DATE(), 'PS02-SEED', NOW(6)-INTERVAL 1 HOUR, NOW(6)+INTERVAL 1 HOUR)
                """).param("network", network).update();
        jdbc.sql("""
                INSERT INTO delivery_plan (network_id, shift_id, inbound_batch_id, created_by, created_at,
                                           evaluated_at, status)
                SELECT a.unit_id, s.id, :inbound, a.id, NOW(6), NOW(6), 'PUBLISHED'
                FROM employee_account a JOIN duty_shift s ON s.unit_id=a.unit_id AND s.code='PS02-SEED'
                WHERE a.login_name='dispatcher-zhou'
                """).param("inbound", inbound).update();
        jdbc.sql("""
                INSERT INTO plan_release (plan_id, release_no, plan_version, published_by, published_at)
                SELECT id, 1, 0, created_by, NOW(6) FROM delivery_plan WHERE inbound_batch_id=:inbound
                """).param("inbound", inbound).update();
        jdbc.sql("""
                INSERT INTO parcel_authorization (parcel_id, kind, status, unit_id, authorized_worker_id,
                                                  shift_id, release_id, valid_until)
                SELECT :parcel, 'HOME_PICKUP', 'ACTIVE', p.network_id, w.id, p.shift_id, r.id, NOW(6)+INTERVAL 1 HOUR
                FROM plan_release r JOIN delivery_plan p ON p.id=r.plan_id
                JOIN worker_profile w ON w.unit_id=p.network_id AND w.worker_no='courier-chen'
                WHERE p.inbound_batch_id=:inbound
                """).param("inbound", inbound).param("parcel", parcel).update();
        assertEquals("ACTIVE", value("SELECT status FROM parcel_authorization WHERE parcel_id=" + parcel));
    }

    private String approval(String network, String parcel) {
        jdbc.sql("""
                INSERT INTO parcel_exception (network_id, parcel_id, kind, discovered_phase, discovered_unit_id,
                    handling_unit_id, status, discovered_at)
                VALUES (:unit, :parcel, 'DAMAGED', 'INBOUND', :unit, :unit, 'APPROVED_CONTINUE', NOW(6))
                """).param("unit", network).param("parcel", parcel).update();
        String id = value("SELECT id FROM parcel_exception WHERE parcel_id=" + parcel);
        jdbc.sql("""
                INSERT INTO exception_action (exception_id, action_type, actor_id, acted_at, reason, details)
                SELECT :id, 'RECIPIENT_APPROVED_CONTINUE', id, NOW(6), '收件人同意继续配送',
                       JSON_OBJECT('evidenceRef', '照片 A', 'damageScope', 'OUTER_PACKAGING')
                FROM employee_account WHERE login_name='operator-xu'
                """).param("id", id).update();
        return id;
    }

    private String value(String query) {
        return jdbc.sql(query).query(String.class).single();
    }
}
