package org.example.delivery;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

import static org.example.delivery.AuthHttpClient.expect;
import static org.example.delivery.InboundBatchTests.activate;
import static org.example.delivery.InboundBatchTests.login;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles({"identity-demo", "recipient-demo"})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "delivery.demo.temporary-password=Demo-Temporary-001")
class StationPickupClosureHttpTests {
    private static final String PHONE = "+8610000000101";
    private static final String OTHER_PHONE = "+8610000000102";
    private static final String BATCHES = "/staff/transfer-batches";
    private static final String WORKBENCH = "/staff/transfer-driver/batches";
    private static final String STATIONS = "/staff/pickup-stations";

    @TempDir static Path inbox;
    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;

    @DynamicPropertySource
    static void demoSettings(DynamicPropertyRegistry properties) {
        properties.add("delivery.recipient.demo-inbox", () -> inbox.toString());
    }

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
            String point = expect(201, dispatcher.post(STATIONS, Map.of("stationId", station, "areaId", area,
                    "address", "驿站取件测试地址"), dispatcher.csrf())).path("pickupPointId").asText();
            String driverId = driver(dispatcher, "closure-driver", network);
            driver(dispatcher, "closure-other-driver", network);
            account("closure-sorter", "PICKUP_STATION_SORTER", station, null);
            account("closure-foreign-operator", "NETWORK_OPERATOR", foreignNetwork, null);
            try (var driver = login(port, "closure-driver");
                 var otherDriver = login(port, "closure-other-driver");
                 var sorter = login(port, "closure-sorter");
                 var foreign = login(port, "closure-foreign-operator");
                 var recipient = new AuthHttpClient(port);
                 var outsider = new AuthHttpClient(port)) {
                var items = List.of("000A", "000B", "000Damaged", "000Missing", "000Expected", "000WrongIn").stream()
                        .map(waybill -> parcel(network, point, waybill)).toList();
                String batch = expect(201, dispatcher.post(BATCHES, Map.of(
                        "targetUnitId", station, "driverId", driverId, "items", items),
                        dispatcher.csrf(), "publish")).path("id").asText();
                String staff = BATCHES + "/" + batch;
                String mobile = WORKBENCH + "/" + batch;
                String site = STATIONS + "/" + station;
                String otherSite = STATIONS + "/" + otherStation;
                var load = input(0, List.of(line("SEND", "000A"), line("SEND", "000B"),
                        line("SEND", "000Damaged"), line("SEND", "000Missing"),
                        line("SEND", "000Expected"), line("SEND", "000WrongIn")));
                expect(200, operator.post(staff + "/loads", confirm(driver, mobile, "load", load),
                        operator.csrf(), "load"));
                expect(404, leader.post(site + "/shelvings", Map.of("waybillNo", "000A"), leader.csrf(), "pre-arrival"));
                var arrival = input(1, List.of(line("RECEIVE", "000A"), line("RECEIVE", "000B"),
                        Map.of("outcome", "DAMAGED", "waybillNo", "000Damaged", "evidence", "外箱破损"),
                        Map.of("outcome", "MISSING", "waybillNo", "000Missing", "evidence", "现场清点缺少"),
                        Map.of("outcome", "WRONG", "waybillNo", "000Expected",
                                "observedWaybillNo", "000WrongIn", "evidence", "预期件未到，实物为另一条目"),
                        Map.of("outcome", "WRONG", "observedWaybillNo", "000Unlisted", "evidence", "错件标签")));
                var confirmed = confirm(driver, mobile, "arrival", arrival);
                expect(403, sorter.post(staff + "/receipts", confirmed, sorter.csrf(), "sorter-arrival"));
                var view = expect(200, leader.post(staff + "/receipts", confirmed, leader.csrf(), "arrival"));

                var missing = difference(view, "MISSING");
                var damaged = difference(view, "DAMAGED");
                var wrong = observed(view, "000Unlisted");
                var matchedWrong = observed(view, "000WrongIn");
                var carry = returned(2, damaged, "000Damaged");
                expect(404, otherDriver.post(mobile + "/return-confirmations", carry, otherDriver.csrf(), "other-driver"));
                expect(404, foreign.post(staff + "/return-receipts", carry, foreign.csrf(), "foreign"));
                expect(409, operator.post(staff + "/return-receipts", carry, operator.csrf(), "no-carry"));
                var absent = returned(2, missing, "000Missing");
                expect(409, driver.post(mobile + "/return-confirmations", absent, driver.csrf(), "missing"));
                expect(409, operator.post(staff + "/return-receipts", absent, operator.csrf(), "missing"));
                var carried = expect(200, driver.post(mobile + "/return-confirmations", carry, driver.csrf(), "carry"));
                assertEquals("CARRIED", difference(carried, "DAMAGED").path("returnStatus").asText());
                assertEquals("WORKER", value("SELECT holder_kind FROM parcel WHERE waybill_no='000Damaged'"));
                var receive = returned(3, damaged, "000Damaged");
                var received = expect(200, operator.post(staff + "/return-receipts", receive, operator.csrf(), "receive"));
                assertEquals("RETURNED", difference(received, "DAMAGED").path("returnStatus").asText());
                assertEquals("PUBLISHED", received.at("/batch/status").asText());
                assertEquals("NETWORK", value("""
                        SELECT h.to_kind FROM transfer_item i JOIN custody_handover h ON h.event_id=i.returned_event_id
                        JOIN parcel p ON p.id=i.parcel_id WHERE p.waybill_no='000Damaged'
                        """));
                assertEquals("NETWORK", value("SELECT holder_kind FROM parcel WHERE waybill_no='000Damaged'"));

                expect(200, driver.post(mobile + "/return-confirmations", returned(4, matchedWrong, "000WrongIn"),
                        driver.csrf(), "carry-matched-wrong"));
                expect(200, operator.post(staff + "/return-receipts", returned(5, matchedWrong, "000WrongIn"),
                        operator.csrf(), "receive-matched-wrong"));
                assertEquals("NETWORK", value("SELECT holder_kind FROM parcel WHERE waybill_no='000WrongIn'"));
                assertEquals("WORKER", value("SELECT holder_kind FROM parcel WHERE waybill_no='000Expected'"));
                assertEquals("1", value("""
                        SELECT COUNT(*) FROM transfer_item i JOIN parcel p ON p.id=i.parcel_id
                        WHERE p.waybill_no='000WrongIn' AND i.returned_event_id IS NOT NULL
                        """));
                expect(409, driver.post(mobile + "/return-confirmations", returned(6, wrong, "000Missing"),
                        driver.csrf(), "wrong-scan"));
                expect(200, driver.post(mobile + "/return-confirmations", returned(6, wrong, "000Unlisted"),
                        driver.csrf(), "carry-wrong"));
                var done = expect(200, operator.post(staff + "/return-receipts", returned(7, wrong, "000Unlisted"),
                        operator.csrf(), "receive-wrong"));
                assertEquals("CLOSED", done.at("/batch/status").asText());
                assertEquals("RETURNED", observed(done, "000Unlisted").path("returnStatus").asText());
                assertEquals(received, expect(200, operator.post(staff + "/return-receipts", receive,
                        operator.csrf(), "receive")));
                assertEquals("2", value("SELECT COUNT(*) FROM transfer_item WHERE returned_event_id IS NOT NULL"));
                assertEquals("OPEN", value("SELECT status FROM parcel_exception WHERE id=" + missing.path("exceptionId").asText()));
                assertEquals("1", value("""
                        SELECT COUNT(*) FROM parcel_exception x JOIN transfer_check c ON c.exception_id=x.id
                        JOIN transfer_item i ON i.id=c.item_id
                        WHERE c.difference_type='MISSING' AND x.last_handover_event_id=i.sent_event_id
                          AND i.returned_event_id IS NULL
                        """));
                assertEquals("1", value("""
                        SELECT COUNT(*) FROM parcel_event e JOIN parcel p ON p.id=e.parcel_id
                        WHERE p.waybill_no='000Missing' AND e.event_type IN
                            ('STATION_TRANSFER_SENT','TRANSFER_RETURN_CARRIED','TRANSFER_RETURN_RECEIVED')
                        """));

                assertEquals("0", value("SELECT COUNT(*) FROM exception_action WHERE action_type LIKE 'TRANSFER_RETURN_%'"
                        + " AND exception_id=" + missing.path("exceptionId").asText()));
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
                assertEquals("A-01", filtered.at("/items/0/shelf").asText());
                expect(403, sorter.post(site + "/pickup-confirmations", Map.of("waybillNo", "000A"), sorter.csrf(), "deny"));
                expect(404, otherLeader.post(otherSite + "/pickup-confirmations", Map.of("waybillNo", "000A"),
                        otherLeader.csrf(), "deny"));

                String parcel = items.getFirst().get("parcelId");
                String ownDetail = "/me/parcels/" + parcel;
                signInRecipient(recipient, PHONE);
                signInRecipient(outsider, OTHER_PHONE);
                assertTracking(recipient, ownDetail, "STATION_PICKUP_READY");
                assertEquals(0, expect(200, outsider.get("/me/parcels")).path("total").asInt());
                expect(404, outsider.get(ownDetail));

                String agreementSql = "SELECT CONCAT(id, ':', method, ':', pickup_point_id) FROM delivery_agreement "
                        + "WHERE active_parcel_id=" + parcel;
                String authSql = "SELECT CONCAT(status, ':', version, ':', transfer_item_id) FROM parcel_authorization "
                        + "WHERE parcel_id=" + parcel;
                var agreement = value(agreementSql);
                var authorization = value(authSql);
                var requestHome = Map.of("waybillNo", "000A", "reason", "收件人来电希望改上门");
                expect(403, sorter.post(site + "/home-delivery-requests", requestHome, sorter.csrf(), "request-home"));
                expect(200, leader.post(site + "/home-delivery-requests", requestHome, leader.csrf(), "request-home"));
                assertEquals(agreement, value(agreementSql));
                assertEquals(authorization, value(authSql));
                // M7 手机尾号搜索 + M9 改上门诉求状态回显（库存项 homeRequested）。
                var byPhone = expect(200, leader.get(site + "/inventory?phone=0101&waybillNo=000A"));
                assertEquals(1, byPhone.path("total").asInt());
                assertTrue(byPhone.at("/items/0/homeRequested").asBoolean());
                assertEquals(0, expect(200, leader.get(site + "/inventory?phone=9999")).path("total").asInt());
                expect(400, leader.get(site + "/inventory?phone=abc"));
                var noRequest = expect(200, leader.get(site + "/inventory?waybillNo=000B"));
                assertFalse(noRequest.at("/items/0/homeRequested").asBoolean());
                assertEquals(point, value("SELECT holder_point_id FROM parcel WHERE id=" + parcel));
                assertEquals(network, value("""
                        SELECT e.handling_unit_id FROM parcel_exception e JOIN exception_action a ON a.exception_id=e.id
                        WHERE e.status='OPEN' AND a.action_type='HOME_DELIVERY_REQUESTED' AND a.acted_at IS NOT NULL
                        """));

                assertEquals("MANUAL_VERIFICATION_REQUIRED", expect(400, leader.post(site + "/pickup-confirmations",
                        Map.of("waybillNo", "000A"), leader.csrf(), "manual-unchecked")).path("code").asText());
                var pickup = Map.of("waybillNo", "000A", "manualVerified", true);
                var picked = expect(200, leader.post(site + "/pickup-confirmations", pickup, leader.csrf(), "pickup"));
                assertEquals(picked, expect(200, leader.post(site + "/pickup-confirmations", pickup, leader.csrf(), "pickup")));
                assertEquals("IDEMPOTENCY_KEY_REUSED", expect(409, leader.post(site + "/pickup-confirmations",
                        Map.of("waybillNo", "000B"), leader.csrf(), "pickup")).path("code").asText());
                assertEquals("RECIPIENT", value("SELECT holder_kind FROM parcel WHERE id=" + parcel));
                assertEquals("0", value("SELECT COUNT(*) FROM parcel_authorization WHERE parcel_id=" + parcel));
                assertEquals("1", value("""
                        SELECT COUNT(*) FROM delivery_result r JOIN custody_handover h ON h.event_id=r.event_id
                        WHERE r.kind='STATION_PICKED_UP' AND r.completed_at IS NOT NULL AND h.to_kind='RECIPIENT'
                          AND h.from_kind='PICKUP_STATION' AND h.from_point_id=
                        """ + point));
                assertEquals(1, expect(200, leader.get(site + "/inventory")).path("total").asInt());
                assertTracking(recipient, ownDetail, "STATION_PICKED_UP");
                expect(404, outsider.get(ownDetail));
            }
        }
    }

    private void assertTracking(AuthHttpClient client, String path, String type) throws Exception {
        var detail = expect(200, client.get(path));
        assertEquals("PICKUP", detail.path("agreedMethod").asText());
        var timeline = detail.path("timeline");
        var latest = timeline.get(timeline.size() - 1);
        assertEquals(type, latest.path("eventType").asText());
        assertEquals("驿站取件测试地址", latest.path("stationAddress").asText());
        var listed = expect(200, client.get("/me/parcels")).path("items").valueStream()
                .filter(item -> item.path("parcelId").equals(detail.path("parcelId"))).findFirst().orElseThrow();
        assertEquals(type, listed.at("/latestEvent/eventType").asText());
    }

    private void signInRecipient(AuthHttpClient client, String phone) throws Exception {
        var challenge = expect(202, client.post("/recipient-auth/otp-challenges", Map.of("phone", phone), client.csrf()));
        long id = jdbc.sql("SELECT id FROM recipient_account WHERE normalized_phone=:phone").param("phone", phone)
                .query(Long.class).single();
        String otp = Files.readString(inbox.resolve(id + ".txt")).strip();
        expect(200, client.post("/recipient-auth/login", Map.of("phone", phone, "code", otp,
                "challengeId", challenge.path("challengeId").asText()), client.csrf()));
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

    private static Map<String, Object> confirm(AuthHttpClient driver, String path, String phase,
                                               Map<String, Object> input) throws Exception {
        var result = expect(200, driver.post(path + "/" + phase + "-confirmations", input, driver.csrf(), phase));
        var body = new LinkedHashMap<>(input);
        body.put("confirmationId", result.path("confirmationId").asText());
        return body;
    }

    private String driver(AuthHttpClient dispatcher, String name, String network) throws Exception {
        var id = expect(201, dispatcher.post("/staff/transfer-drivers", Map.of("workerNo", name, "displayName", name),
                dispatcher.csrf())).path("id").asText();
        account(name, "NETWORK_TRANSFER_DRIVER", network, id);
        return id;
    }

    private void account(String name, String role, String unit, String worker) {
        jdbc.sql("""
                INSERT INTO employee_account (unit_id,login_name,password_hash,role_code,worker_id,must_change_password)
                SELECT :unit,:name,password_hash,:role,:worker,FALSE FROM employee_account WHERE login_name='operator-xu'
                """).param("unit", unit).param("name", name).param("role", role).param("worker", worker).update();
    }

    private Map<String, String> parcel(String network, String point, String waybill) {
        jdbc.sql("""
                INSERT INTO parcel (network_id,waybill_no,recipient_phone,stage,holder_kind,holder_unit_id,created_at,updated_at)
                VALUES (:network,:waybill,:phone,'IN_STATION','NETWORK',:network,NOW(6),NOW(6))
                """).param("network", network).param("waybill", waybill).param("phone", PHONE).update();
        String id = jdbc.sql("SELECT id FROM parcel WHERE waybill_no=:waybill")
                .param("waybill", waybill).query(String.class).single();
        jdbc.sql("""
                INSERT INTO delivery_agreement (parcel_id,method,pickup_point_id,confirmation_source,confirmed_at)
                VALUES (:parcel,'PICKUP',:point,'DEMO',NOW(6))
                """).param("parcel", id).param("point", point).update();
        return Map.of("parcelId", id, "expectedParcelVersion", "0");
    }

    private String value(String sql) {
        return jdbc.sql(sql).query(String.class).single();
    }
}
