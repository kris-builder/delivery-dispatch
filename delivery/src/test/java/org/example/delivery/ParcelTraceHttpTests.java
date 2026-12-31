package org.example.delivery;

import java.net.http.HttpClient;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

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
import tools.jackson.databind.JsonNode;

import static org.example.delivery.AuthHttpClient.expect;
import static org.example.delivery.InboundBatchTests.activate;
import static org.example.delivery.InboundBatchTests.login;
import static org.example.delivery.InboundBatchTests.manifest;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("identity-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "delivery.demo.temporary-password=Demo-Temporary-001",
        "delivery.ecommerce-webhook.secret=Test-Webhook-Secret",
        "delivery.ecommerce-webhook.network-code=JIANGAN-DEMO"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ParcelTraceHttpTests {
    private static final String BATCHES = "/staff/inbound-batches";
    private static final String PRIVATE_ADDRESS = "追溯测试私密新地址";

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;

    @BeforeAll
    void prepareAccounts() throws Exception {
        for (String account : List.of("dispatcher-zhou", "operator-xu", "dispatcher-other", "station-leader-a")) {
            activate(port, account);
        }
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, worker_id, login_name, password_hash, role_code, must_change_password)
                SELECT a.unit_id, w.id, 'trace-courier', a.password_hash, 'NETWORK_COURIER', FALSE
                FROM employee_account a JOIN worker_profile w ON w.unit_id=a.unit_id AND w.worker_no='courier-chen'
                WHERE a.login_name='operator-xu'
                """).update();
    }

    @Test
    void readsActualPickupFailureAndInterceptFromMysql() throws Exception {
        String waybill = "000726081810";
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu");
             var courier = login(port, "trace-courier"); var webhook = HttpClient.newHttpClient()) {
            String areaId = null;
            for (var area : expect(200, dispatcher.get("/staff/areas")).path("items")) {
                if ("EAST".equals(area.path("code").asText())) areaId = area.path("id").asText();
            }
            expect(201, dispatcher.post("/staff/area-rules", Map.of("street", "追溯街", "community", "追溯小区",
                    "areaId", areaId), dispatcher.csrf()));
            receive(dispatcher, operator, waybill);
            String parcel = expect(200, dispatcher.get("/staff/parcels?waybillNo=" + waybill)).path("parcelId").asText();
            String path = "/staff/parcels/" + parcel;
            String worker = jdbc.sql("SELECT assigned_worker_id FROM parcel WHERE id=:id").param("id", parcel)
                    .query(String.class).single();
            var before = expect(200, dispatcher.get(path + "/trace"));
            assertEquals(parcel, before.path("parcelId").asText());
            assertEquals("NETWORK", before.path("currentHolder").path("kind").asText());
            assertTrue(before.path("authorization").isNull());
            assertTrue(before.path("handovers").isEmpty());

            var pickup = expect(201, courier.post("/staff/me/pickups", Map.of("waybillNo", waybill), courier.csrf(), "trace-pick"));
            var failure = expect(200, courier.post(path + "/delivery-attempts",
                    Map.of("receivedEventId", pickup.path("receivedEventId").asText(), "reasonCode", "RECIPIENT_UNREACHABLE"), courier.csrf(), "trace-failure"));
            var exception = expect(200, WebhookFixtures.sendIntercept(port, webhook,
                    """
                    {"waybillNo":"%s","kind":"REROUTE_REQUEST","newAddress":"%s"}
                    """.formatted(waybill, PRIVATE_ADDRESS), "trace-reroute", true));
            var response = operator.get(path + "/trace");
            assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
            var pending = expect(200, response);
            assertEquals(worker, pending.path("currentHolder").path("workerId").asText());
            assertTrue(pending.path("authorization").isNull());
            assertEquals(1, pending.path("handovers").size());
            assertEquals("NETWORK", pending.path("handovers").get(0).path("from").path("kind").asText());
            assertEquals(worker, pending.path("handovers").get(0).path("to").path("workerId").asText());
            assertEquals(1, pending.path("failedAttempts").size());
            var attempt = pending.path("failedAttempts").get(0);
            assertEquals("RECIPIENT_UNREACHABLE", attempt.path("reasonCode").asText());
            assertEquals(0, OffsetDateTime.parse(failure.path("occurredAt").asText())
                    .compareTo(OffsetDateTime.parse(attempt.path("attemptedAt").asText())));
            JsonNode caseRecord = null;
            for (var node : pending.path("exceptions")) {
                if ("REROUTE_REQUEST".equals(node.path("kind").asText())) caseRecord = node;
            }
            assertEquals("REROUTE_REQUEST", caseRecord.path("kind").asText());
            assertEquals(exception.path("exceptionId").asText(), caseRecord.path("id").asText());
            assertEquals("OPEN", caseRecord.path("status").asText());
            assertTrue(caseRecord.path("responsibleUnitId").isNull());
            assertTrue(caseRecord.path("responsibleWorkerId").isNull());
            assertEquals(before.path("currentHolder").path("unitId"), caseRecord.path("handlingUnitId"));
            var action = caseRecord.path("actions").get(0);
            assertEquals("WEBHOOK_RECEIVED", action.path("actionType").asText());
            assertEquals(3, action.size());
            assertTime(action, "actedAt", "SELECT acted_at FROM exception_action WHERE id=:id", action.path("id").asText());
            assertFalse(response.body().contains(PRIVATE_ADDRESS));
            for (String key : List.of("details", "reason", "recipientName", "recipientPhone", "pickupCode",
                    "requestHash", "newAddress", "evidence")) {
                assertFalse(response.body().contains("\"" + key + "\""), key);
            }
        }
    }

    @Test
    void tracesStationReceiptsAndRecordedResponsibilityForARejectedParcel() throws Exception {
        String network = jdbc.sql("SELECT id FROM org_unit WHERE code='JIANGAN-DEMO'").query(String.class).single();
        String station = jdbc.sql("SELECT id FROM org_unit WHERE code='PICKUP-DEMO-A'").query(String.class).single();
        String area = jdbc.sql("SELECT MIN(id) FROM delivery_area WHERE network_id=:unit")
                .param("unit", network).query(String.class).single();
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu");
             var leader = login(port, "station-leader-a")) {
            var publicPoint = expect(201, dispatcher.post("/staff/pickup-stations", Map.of("stationId", station,
                    "areaId", area, "address", "追溯测试驿站地址"), dispatcher.csrf())).path("pickupPointId").asText();
            assertEquals("station:" + station, publicPoint);
            String point = station;
            String acceptedWaybill = "000726081812";
            String damagedWaybill = "000726081813";
            var accepted = stationParcel(network, point, acceptedWaybill);
            var damaged = stationParcel(network, point, damagedWaybill);
            String acceptedTrace = "/staff/parcels/" + accepted.get("parcelId") + "/trace";
            String damagedTrace = "/staff/parcels/" + damaged.get("parcelId") + "/trace";

            String batch = expect(201, dispatcher.post("/staff/transfer-batches", Map.of(
                    "targetUnitId", station, "items", List.of(accepted, damaged)),
                    dispatcher.csrf(), "trace-transfer-publish")).path("id").asText();
            String staff = "/staff/transfer-batches/" + batch;
            var issued = expect(200, dispatcher.get(acceptedTrace)).path("authorization");
            assertEquals("ACTIVE", issued.path("status").asText());
            assertTrue(issued.path("workerId").isNull());
            assertEquals(station, issued.path("targetUnitId").asText());

            var send = List.of(Map.of("outcome", "SEND", "waybillNo", acceptedWaybill),
                    Map.of("outcome", "SEND", "waybillNo", damagedWaybill));
            expect(200, operator.post(staff + "/loads", Map.of("expectedVersion", "0", "items", send),
                    operator.csrf(), "trace-transfer-load"));
            var inTransfer = expect(200, dispatcher.get(damagedTrace));
            assertEquals("NETWORK", inTransfer.at("/currentHolder/kind").asText());
            assertTrue(inTransfer.at("/currentHolder/workerId").isNull());
            assertEquals("USED", inTransfer.at("/authorization/status").asText());

            var arrival = List.of(Map.of("outcome", "RECEIVE", "waybillNo", acceptedWaybill),
                    Map.of("outcome", "DAMAGED", "waybillNo", damagedWaybill, "evidence", PRIVATE_ADDRESS));
            var receipt = expect(200, leader.post(staff + "/receipts",
                    Map.of("expectedVersion", "1", "items", arrival), leader.csrf(), "trace-transfer-arrival"));
            var atStation = expect(200, operator.get(acceptedTrace));
            assertEquals(publicPoint, atStation.at("/currentHolder/pointId").asText());
            assertEquals(publicPoint, atStation.at("/authorization/pointId").asText());
            assertTrue(atStation.at("/authorization/workerId").isNull());
            assertEquals(publicPoint, atStation.at("/handovers/1/to/pointId").asText());

            var response = dispatcher.get(damagedTrace);
            var rejected = expect(200, response);
            var exception = rejected.at("/exceptions/0");
            assertEquals("NETWORK", rejected.at("/currentHolder/kind").asText());
            assertTrue(rejected.at("/currentHolder/workerId").isNull());
            assertEquals(1, rejected.path("handovers").size());
            assertEquals(receipt.at("/differences/0/exceptionId"), exception.path("id"));
            assertEquals(network, exception.path("responsibleUnitId").asText());
            assertTrue(exception.path("responsibleWorkerId").isNull());
            assertEquals(network, exception.path("handlingUnitId").asText());
            assertEquals("OPEN", exception.path("status").asText());
            assertEquals("STATION_ARRIVAL_REJECTED", exception.at("/actions/0/actionType").asText());
            assertFalse(response.body().contains(PRIVATE_ADDRESS));
        }
    }

    @Test
    void matchesEmployeeParcelScopeAndReturnsEmptyArrays() throws Exception {
        String waybill = "000726081811";
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu");
             var other = login(port, "dispatcher-other"); var station = login(port, "station-leader-a");
             var courier = login(port, "trace-courier"); var anonymous = new AuthHttpClient(port)) {
            receive(dispatcher, operator, waybill);
            String parcel = expect(200, dispatcher.get("/staff/parcels?waybillNo=" + waybill)).path("parcelId").asText();
            String path = "/staff/parcels/" + parcel + "/trace";
            var trace = expect(200, dispatcher.get(path));
            assertEquals(trace, expect(200, operator.get(path)));
            for (String field : List.of("handovers", "failedAttempts", "exceptions")) {
                assertTrue(trace.path(field).isArray() && trace.path(field).isEmpty(), field);
            }
            assertTrue(trace.path("authorization").isNull());
            expect(401, anonymous.get(path));
            expect(403, station.get(path));
            expect(403, courier.get(path));
            var foreign = expect(404, other.get(path));
            var missing = expect(404, other.get("/staff/parcels/" + Long.MAX_VALUE + "/trace"));
            for (String field : List.of("type", "title", "status", "code", "detail")) {
                assertEquals(missing.path(field), foreign.path(field), field);
            }
            assertEquals("PARCEL_NOT_FOUND", foreign.path("code").asText());
        }
    }

    private Map<String, String> stationParcel(String network, String point, String waybill) {
        jdbc.sql("""
                INSERT INTO parcel (network_id,waybill_no,stage,holder_kind,holder_unit_id,created_at,updated_at)
                VALUES (:network,:waybill,'IN_STATION','NETWORK',:network,:now,:now)
                """).param("network", network).param("waybill", waybill).param("now", BeijingTime.now()).update();
        String parcel = jdbc.sql("SELECT id FROM parcel WHERE network_id=:network AND waybill_no=:waybill")
                .param("network", network).param("waybill", waybill).query(String.class).single();
        jdbc.sql("""
                INSERT INTO delivery_agreement (parcel_id,method,pickup_station_id,confirmation_source,confirmed_at)
                VALUES (:parcel,'PICKUP',:point,'DEMO',:now)
                """).param("parcel", parcel).param("point", point).param("now", BeijingTime.now()).update();
        return Map.of("parcelId", parcel, "expectedParcelVersion", "0");
    }

    private String receive(AuthHttpClient dispatcher, AuthHttpClient operator, String waybill) throws Exception {
        var parcels = List.of(Map.of("waybillNo", waybill, "street", "追溯街", "community", "追溯小区"));
        String batch = expect(201, dispatcher.post(BATCHES, manifest("TRACE-" + waybill, parcels),
                dispatcher.csrf())).path("id").asText();
        InboundBatchTests.confirmHome(jdbc, waybill);
        expect(201, operator.post(BATCHES + "/" + batch + "/receipts", Map.of("waybillNo", waybill),
                operator.csrf(), "trace-in-" + waybill));
        return batch;
    }

    private void assertTime(JsonNode body, String field, String sql, String id) {
        var time = jdbc.sql(sql).param("id", id).query(LocalDateTime.class).single();
        assertEquals(BeijingTime.fromDatabase(time), OffsetDateTime.parse(body.path(field).asText()));
    }
}
