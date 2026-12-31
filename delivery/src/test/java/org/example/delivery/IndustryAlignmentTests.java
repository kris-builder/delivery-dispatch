package org.example.delivery;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;

import static org.example.delivery.AuthHttpClient.expect;
import static org.example.delivery.InboundBatchTests.activate;
import static org.example.delivery.InboundBatchTests.login;
import static org.example.delivery.InboundBatchTests.manifest;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles({"identity-demo", "demo-showcase"})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "delivery.demo.temporary-password=Demo-Temporary-001")
class IndustryAlignmentTests {
    private static final String PHONE = "+8610000000101";
    private static final String OTHER_PHONE = "+8610000000102";
    private static final String PARCELS = "/staff/parcels";
    private static final String BATCH_OUTCOME = "/staff/delivery-outcomes:batch";

    @TempDir static Path proofRoot;
    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired ApplicationContext context;

    @DynamicPropertySource
    static void demoSettings(DynamicPropertyRegistry properties) {
        properties.add("delivery.proof-root", () -> proofRoot.toString());
    }

    @BeforeEach
    void prepareAccounts() throws Exception {
        for (String login : List.of("dispatcher-other", "station-leader-a")) {
            if (jdbc.sql("SELECT must_change_password FROM employee WHERE login_name=:login")
                    .param("login", login).query(Boolean.class).single()) {
                activate(port, login);
            }
        }
    }

    @Test
    void demoShowcaseSeedsAnExactAddressRule() throws Exception {
        try (var dispatcher = showcaseLogin("dispatcher-zhou")) {
            var result = expect(200, dispatcher.get("/staff/area-rules"));
            boolean found = false;
            for (var rule : result.path("items")) {
                if ("演示东路".equals(rule.path("street").asText()) && "江岸示范小区".equals(rule.path("community").asText())) {
                    assertTrue(rule.path("active").asBoolean());
                    assertEquals("东片区", rule.path("areaName").asText());
                    found = true;
                }
            }
            assertTrue(found);
        }
    }

    @Test
    void paginatesWithinNetworkAndReturnsDeliveryOutcomes() throws Exception {
        try (var dispatcher = showcaseLogin("dispatcher-zhou"); var outsider = login(port, "dispatcher-other");
             var courier = showcaseLogin("courier-chen"); var leader = login(port, "station-leader-a");
             var operator = showcaseLogin("operator-xu")) {
            var initial = Map.of("waybillNo", "000S9-Search-A");
            var named = Map.of("waybillNo", "000S9-Search-A", "recipientName", "吴女士");
            var a = manifest("S9-SEARCH", List.of(initial, Map.of("waybillNo", "000S9-Search-B",
                    "recipientName", "周先生", "recipientPhone", PHONE, "street", "测试街", "community", "样例小区")));
            var b = manifest("S9-SEARCH-NAMES", List.of(named, Map.of("waybillNo", "000S9-Search-B",
                    "recipientName", "周小小", "recipientPhone", PHONE, "street", "测试街", "community", "样例小区")));
            expect(201, dispatcher.post("/staff/inbound-batches", a, dispatcher.csrf()));
            var imported = expect(201, dispatcher.post("/staff/inbound-batches", b, dispatcher.csrf()));
            assertEquals(imported, expect(200, dispatcher.post("/staff/inbound-batches", b, dispatcher.csrf())));
            assertEquals(2, jdbc.sql("""
                    SELECT COUNT(*) FROM inbound_expected WHERE batch_id = :id
                      AND recipient_name IN ('吴女士', '周小小')
                    """).param("id", imported.path("id").asText()).query(Integer.class).single());
            String active = id("000S9-Search-A");
            String other = id("000S9-Search-B");
            String foreign = parcel("000S9-Search-Foreign", OTHER_PHONE, "IN_STATION", "OTHER-DEMO");
            routeFixture(active);

            var exact = expect(200, dispatcher.get(PARCELS + "?waybillNo=000S9-Search-A"));
            assertEquals(active, exact.path("parcelId").asText());
            assertEquals("吴女士", exact.path("recipientName").asText());
            expect(404, dispatcher.get(PARCELS + "?waybillNo=000s9-search-a"));

            var first = expect(200, dispatcher.get(PARCELS + "?q=000S9-Search&pageSize=1"));
            assertEquals(2, first.path("total").asInt());
            assertEquals(1, first.path("page").asInt());
            assertEquals(active, first.at("/items/0/parcelId").asText());
            assertEquals(other, expect(200, dispatcher.get(PARCELS + "?q=000S9-Search&pageSize=1&page=2"))
                    .at("/items/0/parcelId").asText());
            var route = expect(200, dispatcher.get(PARCELS + "?status=OUT_FOR_DELIVERY&area=" + area()));
            assertEquals(1, route.path("total").asInt());
            assertEquals(1, expect(200, dispatcher.get(PARCELS + "?area=" + encode("S9 测试片区")))
                    .path("total").asInt());
            for (String q : List.of("周先生", "0101", "测试街", "样例小区")) {
                var found = expect(200, dispatcher.get(PARCELS + "?q=" + encode(q) + "&status=EXPECTED"));
                assertEquals(other, found.at("/items/0/parcelId").asText());
                assertEquals("100****0101", found.at("/items/0/maskedPhone").asText());
                assertEquals("测试街 样例小区", found.at("/items/0/address").asText());
            }
            for (String page : List.of("1", "")) {
                assertEquals(1, expect(200, dispatcher.get(PARCELS + "?waybillNo=000S9-Search-A&page=" + page))
                        .path("total").asInt());
            }
            assertEquals(1, expect(200, outsider.get(PARCELS + "?q=000S9-Search")).path("total").asInt());
            expect(400, dispatcher.get(PARCELS + "?pageSize=101"));
            expect(403, leader.get(PARCELS));

            var batch = expect(200, dispatcher.post(BATCH_OUTCOME, Map.of("parcelIds", List.of(active, other, active)),
                    dispatcher.csrf()));
            assertEquals(2, batch.path("items").size());
            assertEquals("OUT_FOR_DELIVERY", batch.at("/items/" + active + "/parcelStage").asText());
            assertTrue(batch.at("/items/" + active + "/actualDelivery").isNull());
            assertEquals("EXPECTED", batch.at("/items/" + other + "/parcelStage").asText());
            expect(404, dispatcher.post(BATCH_OUTCOME, Map.of("parcelIds", List.of(active, foreign)), dispatcher.csrf()));
            expect(404, outsider.post(BATCH_OUTCOME, Map.of("parcelIds", List.of(active)), outsider.csrf()));
            expect(200, courier.post(BATCH_OUTCOME, Map.of("parcelIds", List.of(active)), courier.csrf()));
            expect(404, courier.post(BATCH_OUTCOME, Map.of("parcelIds", List.of(active, other)), courier.csrf()));
            expect(400, dispatcher.post(BATCH_OUTCOME, Map.of("parcelIds", List.of(1)), dispatcher.csrf()));
            expect(400, dispatcher.post(BATCH_OUTCOME, Map.of("parcelIds", java.util.Collections.nCopies(101, active)),
                    dispatcher.csrf()));

            expect(201, operator.post("/staff/inbound-batches/" + imported.path("id").asText() + "/receipts",
                    Map.of("waybillNo", "000S9-Search-B"), operator.csrf(), "s9-inbound-name"));
            var received = expect(200, operator.get(PARCELS + "?waybillNo=000S9-Search-B"));
            assertEquals("周小小", received.path("recipientName").asText());
            assertEquals("PENDING_AREA", received.path("status").asText());
            assertEquals("NETWORK_OPERATOR", received.at("/events/0/actorRole").asText());
        }
    }

    @Test
    void authorizedStaffLookupRetainsOperationalRecipientFieldsAndProof() throws Exception {
        String own = parcel("S9-PREF", PHONE.substring(3), "DELIVERED", "JIANGAN-DEMO");
        update("UPDATE parcel SET recipient_name='赵女士', address='测试门牌 8 号', holder_kind='RECIPIENT' WHERE id=:id", own);
        long event = event(own, "DELIVERED_TO_RECIPIENT", "courier-chen");
        jdbc.sql("""
                INSERT INTO delivery_action (network_id, parcel_id, event_id, row_kind, action_kind, legacy_proof_ref, occurred_at)
                SELECT network_id, id, :event, 'RESULT', 'DELIVERED_TO_RECIPIENT', 'photos/sign.jpg', NOW(6)
                FROM parcel WHERE id=:id
                """).param("id", own).param("event", event).update();
        try (var employee = showcaseLogin("operator-xu"); var foreign = login(port, "dispatcher-other")) {
            var detail = expect(200, employee.get(PARCELS + "?waybillNo=S9-PREF"));
            assertEquals("赵女士", detail.path("recipientName").asText());
            assertEquals("100****0101", detail.path("maskedPhone").asText());
            assertEquals("测试门牌 8 号", detail.path("address").asText());
            var path = PARCELS + "/" + own + "/proof";
            expect(404, employee.get(path));
            Files.writeString(Files.createDirectories(proofRoot.resolve(own).resolve("photos"))
                    .resolve("sign.jpg"), "synthetic-proof");
            var outcome = expect(200, employee.get(PARCELS + "/" + own + "/delivery-outcome"));
            assertEquals("/api/v1" + path, outcome.at("/actualDelivery/proofUrl").asText());
            assertFalse(outcome.toString().contains("photos/sign.jpg"));
            assertEquals("/api/v1" + path, expect(200, employee.post(BATCH_OUTCOME, Map.of("parcelIds", List.of(own)),
                    employee.csrf())).at("/items/" + own + "/actualDelivery/proofUrl").asText());
            var response = employee.get(path);
            assertEquals(200, response.statusCode());
            assertEquals("synthetic-proof", response.body());
            expect(404, foreign.get(path));
        }
    }

    @Test
    void assignsCodesConcurrentlyAndValidatesBothStaffPickupModes() throws Exception {
        try (var dispatcher = showcaseLogin("dispatcher-zhou"); var leader = login(port, "station-leader-a");
             var secondLeader = login(port, "station-leader-a")) {
            String station = jdbc.sql("SELECT id FROM org_unit WHERE code='PICKUP-DEMO-A'").query(String.class).single();
            String base = "/staff/pickup-stations/" + station;
            String point = station;
            String oldAlias = jdbc.sql("SELECT id FROM org_unit WHERE code='PICKUP-DEMO-B'").query(String.class).single();
            jdbc.sql("UPDATE org_unit SET station_address='S9 station address', legacy_point_id=:alias WHERE id=:point")
                    .param("alias", oldAlias).param("point", point).update();
            String a = atStation("S9-CODE-A", point, station);
            String b = atStation("S9-CODE-B", station, station);
            String stale = atStation("S9-CODE-STALE", point, station);
            long priorReady = event(stale, "STATION_PICKUP_READY", "station-leader-a");
            jdbc.sql("""
                    INSERT INTO delivery_action (network_id, parcel_id, event_id, row_kind, action_kind, actual_station_id, occurred_at,
                                                 legacy_source, legacy_id)
                    SELECT network_id, id, :event, 'RESULT', 'STATION_PICKUP_READY', :point, NOW(6), 'DELIVERY_RESULT', :event
                    FROM parcel WHERE id=:id
                    """).param("id", stale).param("event", priorReady).param("point", point).update();
            long currentReceipt = event(stale, "STATION_TRANSFER_RECEIVED", "dispatcher-zhou");
            jdbc.sql("UPDATE transfer_item SET received_event_id=:event WHERE parcel_id=:id")
                    .param("id", stale).param("event", currentReceipt).update();
            var before = expect(200, dispatcher.get(PARCELS + "?waybillNo=S9-CODE-A"));
            assertEquals("AT_PICKUP_STATION", before.path("displayState").asText());
            assertEquals("PICKUP_STATION", before.at("/holder/kind").asText());
            assertFalse(before.at("/holder/name").asText().isBlank());
            JsonNode first;
            JsonNode second;
            var firstCsrf = leader.csrf();
            var secondCsrf = secondLeader.csrf();
            try (var scans = Executors.newFixedThreadPool(2)) {
                var one = scans.submit(() -> expect(200, leader.post(base + "/shelvings",
                        Map.of("waybillNo", "S9-CODE-A"), firstCsrf, "s9-shelve-a")));
                var two = scans.submit(() -> expect(200, secondLeader.post(base + "/shelvings",
                        Map.of("waybillNo", "S9-CODE-B"), secondCsrf, "s9-shelve-b")));
                first = one.get(15, TimeUnit.SECONDS);
                second = two.get(15, TimeUnit.SECONDS);
            }
            assertEquals(oldAlias, first.path("pickupPointId").asText());
            assertEquals(oldAlias, second.path("pickupPointId").asText());
            // The numeric legacy alias deliberately collides with another station's org ID.
            expect(404, leader.get("/staff/pickup-stations/" + oldAlias + "/inventory"));
            String codeA = first.path("pickupCode").asText();
            String codeB = second.path("pickupCode").asText();
            assertTrue(codeA.matches("[0-9]{6}"));
            assertTrue(codeB.matches("[0-9]{6}"));
            assertNotEquals(codeA, codeB);
            assertEquals(first, expect(200, leader.post(base + "/shelvings", Map.of("waybillNo", "S9-CODE-A"),
                    firstCsrf, "s9-shelve-a")));
            assertEquals(codeA, expect(200, leader.get(base + "/inventory?waybillNo=S9-CODE-A"))
                    .at("/items/0/pickupCode").asText());
            var found = expect(200, dispatcher.get(PARCELS + "?q=S9-CODE&status=AWAITING_PICKUP"));
            assertEquals(2, found.path("total").asInt());
            assertEquals(2, expect(200, dispatcher.get(PARCELS + "?q=S9-CODE&displayState=AWAITING_PICKUP"))
                    .path("total").asInt());
            assertEquals(1, expect(200, dispatcher.get(PARCELS + "?q=S9-CODE&displayState=AT_PICKUP_STATION"))
                    .path("total").asInt());
            var event = expect(200, dispatcher.get(PARCELS + "?waybillNo=S9-CODE-A"))
                    .path("events").get(1);
            assertEquals("STATION_PICKUP_READY", event.path("type").asText());
            assertEquals("PICKUP_STATION_LEADER", event.path("actorRole").asText());
            assertTrue(event.path("actorName").asText().matches(".[*]{2}"));

            var confirmation = base + "/pickup-confirmations";
            assertEquals("PICKUP_CODE_MISMATCH", expect(409, leader.post(confirmation,
                    Map.of("waybillNo", "S9-CODE-A", "pickupCode", codeB), firstCsrf, "s9-wrong")).path("code").asText());
            assertEquals("AT_PICKUP_STATION", jdbc.sql("SELECT stage FROM parcel WHERE id=:id")
                    .param("id", a).query(String.class).single());
            expect(200, leader.post(confirmation, Map.of("waybillNo", "S9-CODE-A", "pickupCode", codeA),
                    firstCsrf, "s9-pick-a"));
            var byCode = expect(200, leader.post(confirmation, Map.of("pickupCode", codeB), firstCsrf, "s9-pick-b"));
            assertEquals(b, byCode.path("parcelId").asText());
            assertEquals(byCode, expect(200, leader.post(confirmation, Map.of("pickupCode", codeB),
                    firstCsrf, "s9-pick-b")));
            assertEquals("PICKUP_CODE_MISMATCH", expect(409, leader.post(confirmation, Map.of("pickupCode", codeB),
                    firstCsrf, "s9-spent")).path("code").asText());
            assertEquals(0, expect(200, leader.get(base + "/inventory?waybillNo=S9-CODE-A")).path("total").asInt());
            assertEquals(2, jdbc.sql("SELECT COUNT(*) FROM parcel WHERE id IN (:ids) AND holder_kind='RECIPIENT'")
                    .param("ids", List.of(a, b)).query(Integer.class).single());
            String date = org.example.delivery.time.BeijingTime.now().toLocalDate().toString();
            assertEquals(2, expect(200, dispatcher.get(PARCELS + "?q=S9-CODE&activity=DELIVERED&businessDate=" + date))
                    .path("total").asInt());
            var pickedUp = expect(200, dispatcher.get(PARCELS + "?waybillNo=S9-CODE-A"));
            assertEquals("DELIVERED", pickedUp.path("displayState").asText());
            assertEquals("RECIPIENT", pickedUp.at("/holder/kind").asText());

            String legacy = atStation("S9-LEGACY-READY", point, station);
            long ready = event(legacy, "STATION_PICKUP_READY", "station-leader-a");
            jdbc.sql("""
                    INSERT INTO delivery_action (network_id, parcel_id, event_id, row_kind, action_kind, actual_station_id, occurred_at,
                                                 legacy_source, legacy_id)
                    SELECT network_id, id, :event, 'RESULT', 'STATION_PICKUP_READY', :point, NOW(6), 'DELIVERY_RESULT', :event
                    FROM parcel WHERE id=:id
                    """).param("id", legacy).param("event", ready).param("point", point).update();
            String inventory = base + "/inventory?waybillNo=S9-LEGACY-READY";
            assertTrue(expect(200, leader.get(inventory)).at("/items/0/pickupCode").isNull());
            var showcase = context.getBean("demoShowcaseData");
            ReflectionTestUtils.invokeMethod(showcase, "prepareShowcase");
            String backfilled = expect(200, leader.get(inventory)).at("/items/0/pickupCode").asText();
            assertTrue(backfilled.matches("[0-9]{6}"));
            ReflectionTestUtils.invokeMethod(showcase, "prepareShowcase");
            assertEquals(backfilled, expect(200, leader.get(inventory)).at("/items/0/pickupCode").asText());
        }
    }

    @Test
    void showcaseBackfillsOnlyDemoParcelsAndKeepsExistingValues() {
        String mine = parcel("S9-DEMO-PROOF", PHONE, "DELIVERED", "JIANGAN-DEMO");
        String foreign = parcel("S9-DEMO-FOREIGN", PHONE, "DELIVERED", "OTHER-DEMO");
        long delivery = event(mine, "DELIVERED_TO_RECIPIENT", "operator-xu");
        long foreignDelivery = event(foreign, "DELIVERED_TO_RECIPIENT", "dispatcher-other");
        for (long id : List.of(delivery, foreignDelivery)) {
            jdbc.sql("""
                    INSERT INTO delivery_action (network_id, parcel_id, event_id, row_kind, action_kind, occurred_at)
                    SELECT p.network_id, e.parcel_id, e.id, 'RESULT', e.event_type, e.occurred_at
                    FROM parcel_event e JOIN parcel p ON p.id=e.parcel_id WHERE e.id=:event
                    """).param("event", id).update();
        }
        var showcase = context.getBean("demoShowcaseData");
        ReflectionTestUtils.invokeMethod(showcase, "prepareShowcase");
        assertEquals("张先生", jdbc.sql("SELECT recipient_name FROM parcel WHERE id=:id").param("id", mine)
                .query(String.class).single());
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM delivery_action WHERE row_kind='RESULT' AND event_id=:event AND legacy_proof_ref IS NULL AND proof_id IS NULL")
                .param("event", delivery).query(Integer.class).single());
        update("UPDATE parcel SET recipient_name='既有演示姓名' WHERE id=:id", mine);
        ReflectionTestUtils.invokeMethod(showcase, "prepareShowcase");
        assertEquals("既有演示姓名", jdbc.sql("SELECT recipient_name FROM parcel WHERE id=:id").param("id", mine)
                .query(String.class).single());
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM parcel WHERE id=:id AND recipient_name IS NULL")
                .param("id", foreign).query(Integer.class).single());
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM delivery_action WHERE row_kind='RESULT' AND event_id=:event AND legacy_proof_ref IS NULL AND proof_id IS NULL")
                .param("event", foreignDelivery).query(Integer.class).single());
        assertEquals("2h", context.getEnvironment().getProperty("delivery.employee.session-timeout"));
    }

    private AuthHttpClient showcaseLogin(String account) throws Exception {
        var client = new AuthHttpClient(port);
        try {
            expect(200, client.login(account, EmployeeSessionTests.TEMP));
            return client;
        } catch (Exception | AssertionError failure) {
            client.close();
            throw failure;
        }
    }

    private String area() {
        jdbc.sql("""
                INSERT INTO delivery_area (network_id, code, name)
                SELECT id, 'S9-TEST', 'S9 测试片区' FROM org_unit WHERE code='JIANGAN-DEMO'
                ON DUPLICATE KEY UPDATE id=delivery_area.id
                """).update();
        return jdbc.sql("SELECT id FROM delivery_area WHERE code='S9-TEST'").query(String.class).single();
    }

    private String id(String waybill) {
        return jdbc.sql("SELECT id FROM parcel WHERE waybill_no=:waybill")
                .param("waybill", waybill).query(String.class).single();
    }

    private String parcel(String waybill, String phone, String stage, String network) {
        jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, recipient_phone, stage, created_at, updated_at)
                SELECT id, :waybill, :phone, :stage, NOW(6), NOW(6) FROM org_unit WHERE code=:network
                """).param("waybill", waybill).param("phone", phone).param("stage", stage).param("network", network).update();
        return id(waybill);
    }

    private long event(String parcel, String type, String login) {
        long operation = insert(jdbc.sql("""
                INSERT INTO operation_receipt (actor_type, actor_id, command, operation_key, request_hash)
                SELECT 'EMPLOYEE', id, 'S9-TEST', :key, UNHEX(SHA2(:key, 256)) FROM employee WHERE login_name=:login
                """).param("key", parcel + "-" + type).param("login", login));
        return insert(jdbc.sql("""
                INSERT INTO parcel_event (parcel_id, event_type, actor_employee_id, actor_unit_id,
                                          operation_receipt_id, occurred_at, details)
                SELECT :parcel, :type, id, unit_id, :operation, NOW(6), JSON_OBJECT()
                FROM employee WHERE login_name=:login
                """).param("parcel", parcel).param("type", type).param("operation", operation).param("login", login));
    }

    private void routeFixture(String parcel) {
        jdbc.sql("""
                UPDATE parcel p JOIN employee w ON w.unit_id=p.network_id AND w.employee_no='courier-chen'
                SET p.stage='OUT_FOR_DELIVERY', p.holder_kind='WORKER', p.holder_employee_id=w.id,
                    p.assigned_employee_id=w.id, p.address_area_id=:area, p.address_area_name='S9 测试片区', p.updated_at=NOW(6)
                WHERE p.id=:id
                """).param("id", parcel).param("area", area()).update();
        long event = event(parcel, "COURIER_PICKED_UP", "courier-chen");
        jdbc.sql("UPDATE parcel SET pickup_event_id=:e WHERE id=:id").param("e", event).param("id", parcel).update();
        jdbc.sql("""
                INSERT INTO custody_handover (event_id, from_kind, from_unit_id, to_kind, to_employee_id)
                SELECT :e, 'NETWORK', network_id, 'WORKER', holder_employee_id FROM parcel WHERE id=:id
                """).param("e", event).param("id", parcel).update();
    }

    private String atStation(String waybill, String point, String station) {
        String parcel = parcel(waybill, PHONE, "AT_PICKUP_STATION", "JIANGAN-DEMO");
        jdbc.sql("UPDATE parcel SET holder_kind='PICKUP_STATION', holder_station_id=:point WHERE id=:id")
                .param("point", point).param("id", parcel).update();
        TaskFixtures.synthetic(jdbc, parcel, "PICKUP", point, null, null, null);
        long event = event(parcel, "STATION_TRANSFER_RECEIVED", "station-leader-a");
        jdbc.sql("""
                INSERT INTO custody_handover (event_id, from_kind, from_unit_id, to_kind, to_station_id, condition_code)
                SELECT :event, 'NETWORK', network_id, 'PICKUP_STATION', :point, 'NORMAL'
                FROM parcel WHERE id=:id
                """).param("event", event).param("point", point).param("id", parcel).update();
        long batch = insert(jdbc.sql("""
                INSERT INTO transfer_batch (network_id, target_unit_id, batch_no, status, published_by, published_at)
                SELECT unit_id, :station, :waybill, 'CLOSED', id, NOW(6)
                FROM employee WHERE login_name='dispatcher-zhou'
                """).param("station", station).param("waybill", waybill));
        long item = insert(jdbc.sql("""
                INSERT INTO transfer_item (batch_id, parcel_id, received_event_id) VALUES (:batch, :id, :event)
                """).param("batch", batch).param("id", parcel).param("event", event));
        jdbc.sql("""
                INSERT INTO parcel_authorization (parcel_id, kind, status, unit_id, authorized_employee_id,
                                                  target_unit_id, transfer_item_id)
                SELECT id, 'STATION_TRANSFER', 'USED', network_id, NULL, :station, :item
                FROM parcel WHERE id=:id
                """).param("id", parcel).param("station", station).param("item", item).update();
        return parcel;
    }

    private void update(String sql, String parcel) {
        jdbc.sql(sql).param("id", parcel).update();
    }

    private static long insert(JdbcClient.StatementSpec sql) {
        var key = new GeneratedKeyHolder();
        sql.update(key, "id");
        return key.getKey().longValue();
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }
}
