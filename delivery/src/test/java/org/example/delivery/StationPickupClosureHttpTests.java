package org.example.delivery;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles({"identity-demo"})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "delivery.demo.temporary-password=Demo-Temporary-001")
class StationPickupClosureHttpTests {
    private static final String PHONE = "+8610000000101";
    private static final String BATCHES = "/staff/transfer-batches";
    private static final String STATIONS = "/staff/pickup-stations";

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;

    @Test
    void actualReturnsCloseTheBatchWhileMissingStaysOpenAndStationPickupUsesRealCustody() throws Exception {
        for (String name : List.of("dispatcher-zhou", "operator-xu", "station-leader-a", "station-leader-b")) {
            activate(port, name);
        }
        String network = value("SELECT id FROM org_unit WHERE code='JIANGAN-DEMO'");
        String foreignNetwork = value("SELECT id FROM org_unit WHERE code='OTHER-DEMO'");
        String station = value("SELECT id FROM org_unit WHERE code='PICKUP-DEMO-A'");
        String otherStation = value("SELECT id FROM org_unit WHERE code='PICKUP-DEMO-B'");
        String area = value("SELECT MIN(id) FROM delivery_area WHERE network_id=" + network);
        try (var dispatcher = login(port, "dispatcher-zhou");
             var operator = login(port, "operator-xu");
             var leader = login(port, "station-leader-a");
             var otherLeader = login(port, "station-leader-b")) {
            String publicPoint = expect(201, dispatcher.post(STATIONS, Map.of("stationId", station, "areaId", area,
                    "address", "驿站取件测试地址"), dispatcher.csrf())).path("pickupPointId").asText();
            assertEquals("station:" + station, publicPoint);
            String point = station;
            account("closure-sorter", "PICKUP_STATION_SORTER", station);
            account("closure-foreign-operator", "NETWORK_OPERATOR", foreignNetwork);
            try (var sorter = login(port, "closure-sorter");
                 var foreign = login(port, "closure-foreign-operator")) {
                var items = List.of("000A", "000B", "000Damaged", "000Missing", "000Expected", "000WrongIn").stream()
                        .map(waybill -> parcel(network, point, waybill)).toList();
                String batch = expect(201, dispatcher.post(BATCHES, Map.of(
                        "targetUnitId", station, "items", items),
                        dispatcher.csrf(), "publish")).path("id").asText();
                String staff = BATCHES + "/" + batch;
                String site = STATIONS + "/" + station;
                String otherSite = STATIONS + "/" + otherStation;
                var load = input(0, List.of(line("SEND", "000A"), line("SEND", "000B"),
                        line("SEND", "000Damaged"), line("SEND", "000Missing"),
                        line("SEND", "000Expected"), line("SEND", "000WrongIn")));
                expect(200, operator.post(staff + "/loads", load, operator.csrf(), "load"));
                expect(404, leader.post(site + "/shelvings", Map.of("waybillNo", "000A"), leader.csrf(), "pre-arrival"));
                var arrival = input(1, List.of(line("RECEIVE", "000A"), line("RECEIVE", "000B"),
                        Map.of("outcome", "DAMAGED", "waybillNo", "000Damaged", "evidence", "外箱破损"),
                        Map.of("outcome", "MISSING", "waybillNo", "000Missing", "evidence", "现场清点缺少"),
                        Map.of("outcome", "WRONG", "waybillNo", "000Expected",
                                "observedWaybillNo", "000WrongIn", "evidence", "预期件未到，实物为另一条目"),
                        Map.of("outcome", "WRONG", "observedWaybillNo", "000Unlisted", "evidence", "错件标签")));
                expect(403, sorter.post(staff + "/receipts", arrival, sorter.csrf(), "sorter-arrival"));
                var view = expect(200, leader.post(staff + "/receipts", arrival, leader.csrf(), "arrival"));

                var missing = difference(view, "MISSING");
                var damaged = difference(view, "DAMAGED");
                var wrong = observed(view, "000Unlisted");
                var matchedWrong = observed(view, "000WrongIn");
                // 司机已移除：网点操作员本人扫码一次即完成回交，无司机携带中间态。
                var receive = returned(2, damaged, "000Damaged");
                expect(404, foreign.post(staff + "/return-receipts", receive, foreign.csrf(), "foreign"));
                var absent = returned(2, missing, "000Missing");
                expect(409, operator.post(staff + "/return-receipts", absent, operator.csrf(), "missing"));
                var received = expect(200, operator.post(staff + "/return-receipts", receive, operator.csrf(), "receive"));
                assertEquals("RETURNED", difference(received, "DAMAGED").path("returnStatus").asText());
                assertEquals("PUBLISHED", received.at("/batch/status").asText());
                assertEquals("NETWORK", value("""
                        SELECT h.to_kind FROM transfer_item i JOIN custody_handover h ON h.event_id=i.returned_event_id
                        JOIN parcel p ON p.id=i.parcel_id WHERE p.waybill_no='000Damaged'
                        """));
                assertEquals("NETWORK", value("SELECT holder_kind FROM parcel WHERE waybill_no='000Damaged'"));

                expect(200, operator.post(staff + "/return-receipts", returned(3, matchedWrong, "000WrongIn"),
                        operator.csrf(), "receive-matched-wrong"));
                assertEquals("NETWORK", value("SELECT holder_kind FROM parcel WHERE waybill_no='000WrongIn'"));
                assertEquals("NETWORK", value("SELECT holder_kind FROM parcel WHERE waybill_no='000Expected'"));
                assertEquals("1", value("""
                        SELECT COUNT(*) FROM transfer_item i JOIN parcel p ON p.id=i.parcel_id
                        WHERE p.waybill_no='000WrongIn' AND i.returned_event_id IS NOT NULL
                        """));
                assertEquals("1", value("""
                        SELECT COUNT(*) FROM issue_case c JOIN parcel expected ON expected.id=c.reported_parcel_id
                        JOIN issue_action a ON a.issue_id=c.id AND a.action_type='TRANSFER_RETURN_RECEIVED'
                        JOIN parcel observed ON observed.id=a.resolved_parcel_id
                        JOIN transfer_item i ON i.id=a.resolved_transfer_item_id AND i.parcel_id=observed.id
                        WHERE c.category='TRANSFER' AND c.kind='WRONG' AND c.status='OPEN'
                          AND expected.waybill_no='000Expected' AND observed.waybill_no='000WrongIn'
                          AND c.linked_parcel_id=expected.id AND a.event_id=i.returned_event_id
                        """));
                expect(409, operator.post(staff + "/return-receipts", returned(4, wrong, "000Missing"),
                        operator.csrf(), "wrong-scan"));
                var done = expect(200, operator.post(staff + "/return-receipts", returned(4, wrong, "000Unlisted"),
                        operator.csrf(), "receive-wrong"));
                assertEquals("CLOSED", done.at("/batch/status").asText());
                assertEquals("RETURNED", observed(done, "000Unlisted").path("returnStatus").asText());
                assertEquals("1",value("""
                        SELECT COUNT(*) FROM issue_action a JOIN issue_case c ON c.id=a.issue_id
                        WHERE c.category='TRANSFER' AND c.observed_waybill_no='000Unlisted'
                          AND a.action_type='TRANSFER_RETURN_RECEIVED' AND a.operation_receipt_id IS NOT NULL
                          AND a.resolved_parcel_id IS NULL AND a.resolved_transfer_item_id IS NULL AND a.event_id IS NULL
                        """));
                assertEquals(received, expect(200, operator.post(staff + "/return-receipts", receive,
                        operator.csrf(), "receive")));
                assertEquals("2", value("SELECT COUNT(*) FROM transfer_item WHERE returned_event_id IS NOT NULL"));
                assertEquals("OPEN", value("SELECT status FROM issue_case WHERE id=" + missing.path("exceptionId").asText()));
                assertEquals("1", value("""
                        SELECT COUNT(*) FROM issue_case c JOIN transfer_item i ON i.id=c.transfer_item_id
                        WHERE c.category='TRANSFER' AND c.kind='MISSING' AND c.last_handover_event_id=i.sent_event_id
                          AND i.returned_event_id IS NULL
                        """));
                assertEquals("1", value("""
                        SELECT COUNT(*) FROM parcel_event e JOIN parcel p ON p.id=e.parcel_id
                        WHERE p.waybill_no='000Missing' AND e.event_type IN
                            ('STATION_TRANSFER_SENT','TRANSFER_RETURN_RECEIVED')
                        """));

                assertEquals("0", value("SELECT COUNT(*) FROM issue_action WHERE action_type LIKE 'TRANSFER_RETURN_%'"
                        + " AND issue_id=" + missing.path("exceptionId").asText()));
                assertEquals(2, expect(200, sorter.get(site + "/inventory?pageSize=1&status=RECEIVED")).path("total").asInt());
                assertEquals(1, expect(200, leader.get(site + "/inventory?page=2&pageSize=1")).path("items").size());
                expect(404, leader.get(otherSite + "/inventory"));
                assertEquals(0, expect(200, otherLeader.get(otherSite + "/inventory")).path("total").asInt());
                expect(404, otherLeader.post(otherSite + "/shelvings", Map.of("waybillNo", "000A"),
                        otherLeader.csrf(), "wrong-station"));
                expect(404, leader.post(site + "/shelvings", Map.of("waybillNo", "000Damaged"),
                        leader.csrf(), "returned-parcel"));
                expect(409, leader.post(site + "/pickup-confirmations", Map.of("waybillNo", "000A"),
                        leader.csrf(), "not-ready"));
                expect(200, leader.post(site + "/shelvings", Map.of("waybillNo", "000A", "shelf", "A-01"),
                        leader.csrf(), "shelve-A"));
                expect(200, sorter.post(site + "/shelvings", Map.of("waybillNo", "000B"), sorter.csrf(), "shelve-B"));
                var filtered = expect(200, sorter.get(site + "/inventory?waybillNo=000A&status=READY"));
                assertEquals(1, filtered.path("total").asInt());
                assertFalse(filtered.at("/items/0").has("shelf"));
                assertFalse(filtered.at("/items/0").has("homeRequested"));
                assertEquals("A-01", value("SELECT r.pickup_reference FROM delivery_action r JOIN parcel p ON p.id=r.parcel_id "
                        + "WHERE p.waybill_no='000A' AND r.row_kind='RESULT' AND r.action_kind='STATION_PICKUP_READY'"));
                expect(403, sorter.post(site + "/pickup-confirmations", Map.of("waybillNo", "000A"), sorter.csrf(), "deny"));
                expect(404, otherLeader.post(otherSite + "/pickup-confirmations", Map.of("waybillNo", "000A"),
                        otherLeader.csrf(), "deny"));

                String parcel = items.getFirst().get("parcelId");
                var readyOutcome = expect(200, dispatcher.get("/staff/parcels/" + parcel + "/delivery-outcome"));
                assertEquals("AT_PICKUP_STATION", readyOutcome.path("parcelStage").asText());
                assertTrue(readyOutcome.path("actualDelivery").isNull());

                String agreementSql = "SELECT CONCAT(active_task_event_id, ':', task_method, ':', task_station_id) FROM parcel "
                        + "WHERE id=" + parcel;
                String authSql = "SELECT CONCAT(authorization_status, ':', authorization_version, ':', id) FROM transfer_item "
                        + "WHERE active_parcel_id=" + parcel;
                var agreement = value(agreementSql);
                var authorization = value(authSql);
                var requestHome = Map.of("waybillNo", "000A", "reason", "收件人来电希望改上门");
                int removed = leader.post(site + "/home-delivery-requests", requestHome, leader.csrf(), "request-home").statusCode();
                assertTrue(removed == 404 || removed == 403, "retired path must not admit a write");
                assertEquals("0", value("SELECT COUNT(*) FROM issue_case WHERE kind='HOME_DELIVERY_REQUESTED'"));
                assertEquals(agreement, value(agreementSql));
                assertEquals(authorization, value(authSql));

                // Legacy request remains in the authorized staff trace, not an operational blocker.
                jdbc.sql("""
                        INSERT INTO issue_case (network_id,category,reported_parcel_id,linked_parcel_id,kind,discovered_phase,discovered_unit_id,
                            last_handover_event_id,responsible_unit_id,handling_unit_id,status,discovered_at)
                        SELECT :network,'LEGACY',i.parcel_id,i.parcel_id,'HOME_DELIVERY_REQUESTED','STATION_PICKUP',:station,
                            i.received_event_id,:station,:network,'OPEN',NOW(6) FROM transfer_item i WHERE i.parcel_id=:parcel
                        """).param("network", network).param("station", station).param("parcel", parcel).update();
                jdbc.sql("""
                        INSERT INTO issue_action (network_id,issue_id,action_type,actor_employee_id,acted_at,reason,details)
                        SELECT x.network_id,x.id,'HOME_DELIVERY_REQUESTED',a.id,NOW(6),'历史诉求',JSON_OBJECT()
                        FROM issue_case x JOIN employee a ON a.login_name='station-leader-a'
                        WHERE x.reported_parcel_id=:parcel AND x.kind='HOME_DELIVERY_REQUESTED'
                        """).param("parcel", parcel).update();
                var trace = expect(200, dispatcher.get("/staff/parcels/" + parcel + "/trace"));
                var legacy = trace.path("exceptions").valueStream()
                        .filter(e -> e.path("kind").asText().equals("HOME_DELIVERY_REQUESTED")).findFirst().orElseThrow();
                assertEquals("OPEN", legacy.path("status").asText());
                assertEquals("HOME_DELIVERY_REQUESTED", legacy.at("/actions/0/actionType").asText());
                var byPhone = expect(200, leader.get(site + "/inventory?phone=0101&waybillNo=000A"));
                assertEquals(1, byPhone.path("total").asInt());
                assertFalse(byPhone.at("/items/0").has("homeRequested"));
                assertEquals(0, expect(200, leader.get(site + "/inventory?phone=9999")).path("total").asInt());
                expect(400, leader.get(site + "/inventory?phone=abc"));
                assertEquals(point, value("SELECT holder_station_id FROM parcel WHERE id=" + parcel));

                assertEquals("MANUAL_VERIFICATION_REQUIRED", expect(400, leader.post(site + "/pickup-confirmations",
                        Map.of("waybillNo", "000A"), leader.csrf(), "manual-unchecked")).path("code").asText());
                var pickup = Map.of("waybillNo", "000A", "manualVerified", true);
                var picked = expect(200, leader.post(site + "/pickup-confirmations", pickup, leader.csrf(), "pickup"));
                assertEquals(picked, expect(200, leader.post(site + "/pickup-confirmations", pickup, leader.csrf(), "pickup")));
                assertEquals("IDEMPOTENCY_KEY_REUSED", expect(409, leader.post(site + "/pickup-confirmations",
                        Map.of("waybillNo", "000B"), leader.csrf(), "pickup")).path("code").asText());
                assertEquals("RECIPIENT", value("SELECT holder_kind FROM parcel WHERE id=" + parcel));
                assertEquals("OPEN", value("SELECT status FROM issue_case WHERE reported_parcel_id=" + parcel
                        + " AND kind='HOME_DELIVERY_REQUESTED'"));
                assertEquals("1", value("SELECT COUNT(*) FROM issue_action WHERE issue_id=" + legacy.path("id").asText()
                        + " AND action_type='HOME_DELIVERY_REQUESTED'"));
                assertEquals("0", value("SELECT COUNT(*) FROM transfer_item WHERE active_parcel_id=" + parcel));
                assertEquals("1",value("SELECT COUNT(*) FROM transfer_item WHERE parcel_id="+parcel+
                    " AND authorization_status='RELEASED' AND ready_action_id IS NOT NULL AND pickup_action_id IS NOT NULL"
                    +" AND release_event_id IS NOT NULL AND active_code IS NULL"));
                // READY and PICKED_UP are distinct actions with the same physical station receipt and task.
                assertEquals(1, jdbc.sql("""
                        SELECT COUNT(*) FROM delivery_action ready JOIN delivery_action picked
                         ON picked.parcel_id=ready.parcel_id AND picked.station_receipt_event_id=ready.station_receipt_event_id
                          AND picked.task_event_id=ready.task_event_id AND picked.task_revision=ready.task_revision
                        JOIN transfer_item i ON i.parcel_id=ready.parcel_id AND i.received_event_id=ready.station_receipt_event_id
                        WHERE ready.parcel_id=:parcel AND ready.row_kind='RESULT' AND ready.action_kind='STATION_PICKUP_READY'
                          AND picked.row_kind='RESULT' AND picked.action_kind='STATION_PICKED_UP'
                          AND picked.verification_method='MANUAL_WAYBILL_PHONE'
                          AND ready.pickup_code IS NOT NULL AND ready.code_expires_at IS NOT NULL
                        """).param("parcel", parcel).query(Integer.class).single());
                assertEquals("1", value("""
                        SELECT COUNT(*) FROM delivery_action r JOIN custody_handover h ON h.event_id=r.event_id
                        WHERE r.row_kind='RESULT' AND r.action_kind='STATION_PICKED_UP' AND r.occurred_at IS NOT NULL AND h.to_kind='RECIPIENT'
                          AND h.from_kind='PICKUP_STATION' AND h.from_station_id=
                        """ + point));
                assertEquals(1, expect(200, leader.get(site + "/inventory")).path("total").asInt());
                var outcome = expect(200, dispatcher.get("/staff/parcels/" + parcel + "/delivery-outcome"));
                assertEquals("STATION_PICKED_UP", outcome.at("/actualDelivery/kind").asText());
                assertEquals(value("SELECT station_pickup_name FROM org_unit WHERE id=" + point), outcome.at("/actualDelivery/destination").asText());
                assertEquals("驿站取件测试地址", value("SELECT destination_snapshot FROM delivery_action "
                        + "WHERE parcel_id=" + parcel + " AND row_kind='RESULT' AND action_kind='STATION_PICKED_UP'"));
            }
        }
    }

    private static JsonNode difference(JsonNode view, String type) {
        return view.path("differences").valueStream().filter(d -> type.equals(d.path("type").asText()))
                .findFirst().orElseThrow();
    }

    private static JsonNode observed(JsonNode view, String waybill) {
        return view.path("differences").valueStream()
                .filter(d -> waybill.equals(d.path("observedWaybillNo").asText())).findFirst().orElseThrow();
    }

    private static Map<String, String> returned(int version, JsonNode difference, String waybill) {
        return Map.of("expectedVersion", Integer.toString(version), "differenceId", difference.path("id").asText(),
                "waybillNo", waybill, "evidence", "已现场扫码核对");
    }

    private static Map<String, Object> input(int version, List<Map<String, String>> lines) {
        return Map.of("expectedVersion", Integer.toString(version), "items", lines);
    }

    private static Map<String, String> line(String outcome, String waybill) {
        return Map.of("outcome", outcome, "waybillNo", waybill);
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
                INSERT INTO parcel (network_id,waybill_no,recipient_phone,stage,holder_kind,holder_unit_id,created_at,updated_at)
                VALUES (:network,:waybill,:phone,'IN_STATION','NETWORK',:network,NOW(6),NOW(6))
                """).param("network", network).param("waybill", waybill).param("phone", PHONE).update();
        String id = jdbc.sql("SELECT id FROM parcel WHERE waybill_no=:waybill")
                .param("waybill", waybill).query(String.class).single();
        TaskFixtures.synthetic(jdbc, id, "PICKUP", point, null, null, null);
        return Map.of("parcelId", id, "expectedParcelVersion", "0");
    }

    private String value(String sql) {
        return jdbc.sql(sql).query(String.class).single();
    }
}
