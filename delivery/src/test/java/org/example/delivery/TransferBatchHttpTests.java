package org.example.delivery;

import java.sql.Connection;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("identity-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"delivery.demo.temporary-password=Demo-Temporary-001", "spring.application.name=transfer-test"})
class TransferBatchHttpTests {
    private static final String STATIONS = "/staff/pickup-stations";
    private static final String DRIVERS = "/staff/transfer-drivers";
    private static final String BATCHES = "/staff/transfer-batches";

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired DataSource dataSource;

    @Test
    void publishesOnlyStationPickupWithOriginalCustodyAndAtomicReplay() throws Exception {
        String homeNetwork = id("SELECT id FROM org_unit WHERE code = 'JIANGAN-DEMO'");
        String station = id("SELECT id FROM org_unit WHERE code = 'PICKUP-DEMO-A'");
        String area = id("SELECT MIN(id) FROM delivery_area WHERE network_id = " + homeNetwork);
        for (String account : List.of("dispatcher-zhou", "dispatcher-other", "station-leader-a", "operator-xu")) {
            activate(port, account);
        }
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, login_name, password_hash, role_code, worker_id, must_change_password)
                SELECT a.unit_id, 'transfer-test-courier', a.password_hash, 'NETWORK_COURIER', w.id, FALSE
                FROM employee_account a JOIN worker_profile w ON w.unit_id = a.unit_id AND w.worker_no = 'courier-chen'
                WHERE a.login_name = 'operator-xu'
                """).update();
        try (var dispatcher = login(port, "dispatcher-zhou"); var foreign = login(port, "dispatcher-other");
             var leader = login(port, "station-leader-a"); var courier = login(port, "transfer-test-courier");
             var operator = login(port, "operator-xu")) {
            var stationInput = Map.of("stationId", station, "areaId", area, "address", "演示驿站地址");
            expect(404, foreign.post(STATIONS, stationInput, foreign.csrf()));
            expect(403, leader.post(STATIONS, stationInput, leader.csrf()));
            expect(403, courier.post(DRIVERS, Map.of("workerNo", "F", "displayName", "演示"), courier.csrf()));
            String point = expect(201, dispatcher.post(STATIONS, stationInput, dispatcher.csrf()))
                    .path("pickupPointId").asText();
            String driver = registerDriver(dispatcher, "TEST-DRIVER");
            String inactive = registerDriver(dispatcher, "TEST-INACTIVE");
            String external = registerDriver(foreign, "TEST-EXTERNAL");
            jdbc.sql("UPDATE worker_profile SET active = FALSE WHERE id = :id").param("id", inactive).update();
            var available = expect(200, dispatcher.get(DRIVERS + "?pageSize=100"));
            var ids = fieldValues(available, "id");
            String courierId = id("SELECT worker_id FROM employee_account WHERE login_name = 'transfer-test-courier'");
            assertTrue(ids.contains(driver));
            assertFalse(ids.contains(inactive));
            assertFalse(ids.contains(external));
            assertFalse(ids.contains(courierId));
            assertEquals(List.of(station), fieldValues(expect(200, dispatcher.get(STATIONS)), "id"));

            String inbound = "/staff/inbound-batches";
            expect(201, dispatcher.post("/staff/area-rules",
                    Map.of("street", "演示路", "community", "分拨样例", "areaId", area), dispatcher.csrf()));
            var waybills = List.of("V19-HOME", "V19-PICKUP1", "V19-PICKUP2", "V19-DAMAGED");
            String manifestId = expect(201, dispatcher.post(inbound, manifest("V19-FLOW", waybills.stream()
                    .map(waybill -> Map.of("waybillNo", waybill, "street", "演示路", "community", "分拨样例"))
                    .toList()), dispatcher.csrf())).path("id").asText();
            for (String waybill : waybills.subList(0, 3)) {
                expect(201, operator.post(inbound + "/" + manifestId + "/receipts",
                        Map.of("waybillNo", waybill), operator.csrf(), "scan-" + waybill));
            }
            expect(200, operator.post(inbound + "/" + manifestId + "/quarantines",
                    Map.of("waybillNo", "V19-DAMAGED", "kind", "DAMAGED", "note", "演示破损"),
                    operator.csrf(), "damage"));
            String home = agree("V19-HOME", null);
            String first = agree("V19-PICKUP1", point);
            String second = agree("V19-PICKUP2", point);
            String damaged = agree("V19-DAMAGED", point);
            assertEquals(List.of("V19-HOME"), fieldValues(expect(200, dispatcher.get(
                    inbound + "/" + manifestId + "/home-staging")), "waybillNo"));
            // Preserve the active quarantine while exercising the guard independently of the parcel stage.
            jdbc.sql("UPDATE parcel SET stage = 'IN_STATION' WHERE id = :id").param("id", damaged).update();
            var mixed = request(station, driver, home, first, second);
            var selected = request(station, driver, first, second);
            expect(403, leader.post(BATCHES, selected, leader.csrf(), "leader"));
            expect(403, courier.post(BATCHES, selected, courier.csrf(), "courier"));
            expect(404, foreign.post(BATCHES, selected, foreign.csrf(), "foreign"));
            expect(404, dispatcher.post(BATCHES, request(station, external, first), dispatcher.csrf(), "external"));
            expect(404, dispatcher.post(BATCHES, request(station, inactive, first), dispatcher.csrf(), "inactive"));
            expect(404, dispatcher.post(BATCHES, request(station, courierId, first), dispatcher.csrf(), "regular"));
            String otherStation = id("SELECT id FROM org_unit WHERE code = 'PICKUP-DEMO-B'");
            expect(404, dispatcher.post(BATCHES, request(otherStation, driver, first), dispatcher.csrf(), "wrong-target"));
            expect(409, dispatcher.post(BATCHES, mixed, dispatcher.csrf(), "mixed"));
            assertTrue(expect(409, dispatcher.post(BATCHES, request(station, driver, first, damaged),
                    dispatcher.csrf(), "quarantined")).path("detail").asText().contains("隔离待核"));
            assertEquals("0", id("SELECT COUNT(*) FROM transfer_batch"));
            String candidatePath = BATCHES + "/candidates?targetUnitId=" + station + "&waybillNo=V19-PICKUP1";
            expect(200, dispatcher.get(candidatePath));
            jdbc.sql("UPDATE parcel SET preference_home_only = TRUE WHERE id = :id").param("id", first).update();
            assertEquals("PREFERENCE_HOME_ONLY", expect(409, dispatcher.get(candidatePath)).path("code").asText());
            expect(404, foreign.get(candidatePath));
            assertEquals("PREFERENCE_HOME_ONLY", expect(409, dispatcher.post(BATCHES, selected,
                    dispatcher.csrf(), "publish")).path("code").asText());
            assertEquals("0", id("SELECT COUNT(*) FROM parcel_authorization"));
            assertEquals("0", id("SELECT COUNT(*) FROM transfer_batch"));
            jdbc.sql("UPDATE parcel SET preference_home_only = FALSE WHERE id = :id").param("id", first).update();
            expect(200, dispatcher.get(candidatePath));
            var custody = jdbc.sql("SELECT * FROM parcel ORDER BY id").query().listOfRows();
            var result = expect(201, dispatcher.post(BATCHES, selected, dispatcher.csrf(), "publish"));
            assertEquals(result, expect(201, dispatcher.post(BATCHES, selected, dispatcher.csrf(), "publish")));
            assertEquals("IDEMPOTENCY_KEY_REUSED", expect(409, dispatcher.post(BATCHES,
                    request(station, driver, first), dispatcher.csrf(), "publish")).path("code").asText());
            assertEquals(result, expect(200, dispatcher.get(BATCHES + "/" + result.path("id").asText())));
            expect(404, foreign.get(BATCHES + "/" + result.path("id").asText()));
            assertEquals(custody, jdbc.sql("SELECT * FROM parcel ORDER BY id").query().listOfRows());
            assertEquals("2", id("SELECT COUNT(*) FROM parcel_authorization WHERE kind = 'STATION_TRANSFER'"));
            assertEquals("2", id("SELECT COUNT(*) FROM parcel_event WHERE event_type = 'STATION_TRANSFER_AUTHORIZED'"));
            assertEquals("0", id("SELECT COUNT(*) FROM custody_handover"));
            assertEquals("1", id("SELECT COUNT(*) FROM operation_receipt WHERE command = 'STATION_TRANSFER_PUBLISH'"));
            expect(409, dispatcher.post(BATCHES, selected, dispatcher.csrf(), "new-key"));
            assertEquals(List.of("V19-HOME"), fieldValues(expect(200, dispatcher.get(
                    inbound + "/" + manifestId + "/home-staging")), "waybillNo"));

            String third = parcel("V19-PICKUP3", homeNetwork, point);
            String fourth = parcel("V19-PICKUP4", homeNetwork, point);
            try (var anotherSession = login(port, "dispatcher-zhou"); var pool = Executors.newFixedThreadPool(2);
                 var blocker = dataSource.getConnection()) {
                blocker.setAutoCommit(false);
                try (var statement = blocker.prepareStatement("SELECT id FROM parcel WHERE id = ? FOR UPDATE")) {
                    statement.setLong(1, Long.parseLong(third));
                    try (var rows = statement.executeQuery()) {
                        assertTrue(rows.next());
                    }
                }
                var start = new CountDownLatch(1);
                var csrf1 = dispatcher.csrf();
                var csrf2 = anotherSession.csrf();
                var input1 = request(station, driver, third, fourth);
                var input2 = request(station, driver, fourth, third);
                var left = pool.submit(() -> {
                    start.await();
                    return dispatcher.post(BATCHES, input1, csrf1, "race-a", Duration.ofSeconds(20));
                });
                var right = pool.submit(() -> {
                    start.await();
                    return anotherSession.post(BATCHES, input2, csrf2, "race-b", Duration.ofSeconds(20));
                });
                start.countDown();
                try {
                    awaitBothReservations();
                    assertFalse(left.isDone());
                    assertFalse(right.isDone());
                } finally {
                    blocker.rollback();
                }
                assertEquals(List.of(201, 409), List.of(left.get(15, TimeUnit.SECONDS).statusCode(),
                        right.get(15, TimeUnit.SECONDS).statusCode()).stream().sorted().toList());
                var rejection = left.get().statusCode() == 409 ? left.get() : right.get();
                assertEquals("TRANSFER_PARCEL_CONFLICT", expect(409, rejection).path("code").asText());
            }
            assertPublishCounts("2", "4");

            String fifth = parcel("V19-PICKUP5", homeNetwork, point);
            String sixth = parcel("V19-PICKUP6", homeNetwork, point);
            var retry = request(station, driver, fifth, sixth);
            jdbc.sql("""
                    ALTER TABLE parcel_event ADD CONSTRAINT fail_second_transfer_event
                    CHECK (event_type <> 'STATION_TRANSFER_AUTHORIZED' OR parcel_id <> %d)
                    """.formatted(Long.parseLong(sixth))).update();
            try {
                expect(500, dispatcher.post(BATCHES, retry, dispatcher.csrf(), "rollback"));
                assertPublishCounts("2", "4");
            } finally {
                jdbc.sql("ALTER TABLE parcel_event DROP CHECK fail_second_transfer_event").update();
            }
            expect(201, dispatcher.post(BATCHES, retry, dispatcher.csrf(), "rollback"));
            assertPublishCounts("3", "6");

            String receipt = jdbc.sql("SELECT id FROM inbound_receipt WHERE active_parcel_id = :parcel")
                    .param("parcel", first).query(String.class).single();
            String receiptPath = "/staff/inbound-receipts/" + receipt;
            String version = expect(200, dispatcher.get(receiptPath)).path("parcelVersion").asText();
            expect(409, dispatcher.post(receiptPath + "/voids",
                    Map.of("expectedVersion", version, "reason", "误录运单号"), dispatcher.csrf(), "void-transfer-active"));
            assertFalse(expect(200, dispatcher.get(receiptPath)).path("voided").asBoolean());

            jdbc.sql("UPDATE parcel_authorization SET status = 'REVOKED', version = 1 WHERE parcel_id = :parcel")
                    .param("parcel", first).update();
            expect(200, dispatcher.get(BATCHES + "/candidates?waybillNo=V19-PICKUP1&targetUnitId=" + station));
            expect(201, dispatcher.post(BATCHES, request(station, driver, first), dispatcher.csrf(), "republish-revoked"));
            assertEquals("2", jdbc.sql("SELECT version FROM parcel_authorization WHERE parcel_id = :parcel AND status = 'ACTIVE'")
                    .param("parcel", first).query(String.class).single());
        }
    }

    private void awaitBothReservations() throws Exception {
        try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement("""
                SELECT COUNT(*) FROM operation_receipt
                WHERE command = 'STATION_TRANSFER_PUBLISH' AND operation_key IN ('race-a', 'race-b')
                """)) {
            connection.setTransactionIsolation(Connection.TRANSACTION_READ_UNCOMMITTED);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            do {
                try (var rows = statement.executeQuery()) {
                    rows.next();
                    if (rows.getInt(1) == 2) {
                        return;
                    }
                }
                Thread.sleep(25);
            } while (System.nanoTime() < deadline);
            throw new AssertionError("Both transactions must reserve their operation before releasing the parcel lock");
        }
    }

    private void assertPublishCounts(String batches, String items) {
        assertEquals(batches, id("SELECT COUNT(*) FROM transfer_batch"));
        assertEquals(batches, id("SELECT COUNT(*) FROM operation_receipt WHERE command = 'STATION_TRANSFER_PUBLISH'"));
        assertEquals(items, id("SELECT COUNT(*) FROM transfer_item"));
        assertEquals(items, id("SELECT COUNT(*) FROM parcel_authorization WHERE kind = 'STATION_TRANSFER'"));
        assertEquals(items, id("SELECT COUNT(*) FROM parcel_event WHERE event_type = 'STATION_TRANSFER_AUTHORIZED'"));
    }

    private String registerDriver(AuthHttpClient client, String workerNo) throws Exception {
        return expect(201, client.post(DRIVERS, Map.of("workerNo", workerNo, "displayName", workerNo), client.csrf()))
                .path("id").asText();
    }

    private Map<String, ?> request(String station, String driver, String... parcels) {
        return Map.of("targetUnitId", station, "driverId", driver, "items",
                List.of(parcels).stream().map(id -> Map.of("parcelId", id, "expectedParcelVersion",
                        jdbc.sql("SELECT version FROM parcel WHERE id = :id")
                                .param("id", id).query(String.class).single())).toList());
    }

    private String parcel(String waybill, String network, String point) {
        jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, stage, holder_kind, holder_unit_id, created_at, updated_at)
                VALUES (:network, :waybill, 'IN_STATION', 'NETWORK', :network, NOW(6), NOW(6))
                """).param("network", network).param("waybill", waybill).update();
        return agree(waybill, point);
    }

    private String agree(String waybill, String point) {
        String parcelId = jdbc.sql("SELECT id FROM parcel WHERE waybill_no = :waybill")
                .param("waybill", waybill).query(String.class).single();
        jdbc.sql("""
                INSERT INTO delivery_agreement
                    (parcel_id, method, pickup_point_id, home_address, confirmation_source, confirmed_at)
                VALUES (:parcel, :method, :point, :address, 'DEMO', NOW(6))
                """).param("parcel", parcelId).param("method", point == null ? "HOME" : "PICKUP")
                .param("point", point).param("address", point == null ? "演示上门地址" : null).update();
        return parcelId;
    }

    private String id(String sql) {
        return jdbc.sql(sql).query(String.class).single();
    }

    private static List<String> fieldValues(JsonNode response, String name) {
        return response.findValues(name).stream().map(JsonNode::asText).toList();
    }
}
