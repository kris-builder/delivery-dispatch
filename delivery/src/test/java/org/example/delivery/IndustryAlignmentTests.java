package org.example.delivery;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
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
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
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
@ActiveProfiles({"identity-demo", "recipient-demo", "demo-showcase"})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "delivery.demo.temporary-password=Demo-Temporary-001")
class IndustryAlignmentTests {
    private static final String PHONE = "+8610000000101";
    private static final String OTHER_PHONE = "+8610000000102";
    private static final String PARCELS = "/staff/parcels";
    private static final String BATCH_ETA = "/staff/route-estimates:batch";
    private static final String PREFERENCES = "/recipient/preferences";

    @TempDir static Path inbox;
    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired ApplicationContext context;

    @DynamicPropertySource
    static void demoSettings(DynamicPropertyRegistry properties) {
        properties.add("delivery.recipient.demo-inbox", () -> inbox.toString());
        properties.add("delivery.proof-root", () -> inbox.resolve("proofs").toString());
    }

    @BeforeEach
    void prepareAccounts() throws Exception {
        for (String login : List.of("dispatcher-other", "station-leader-a")) {
            if (jdbc.sql("SELECT must_change_password FROM employee_account WHERE login_name=:login")
                    .param("login", login).query(Boolean.class).single()) {
                activate(port, login);
            }
        }
        jdbc.sql("DELETE FROM recipient_login_challenge").update();
    }

    @Test
    void demoShowcaseSeedsBrandSpecificGridTails() throws Exception {
        try (var dispatcher = showcaseLogin("dispatcher-zhou")) {
            var result = expect(200, dispatcher.get("/staff/area-grid-rules"));
            var mappings = new LinkedHashMap<String, String>();
            for (var rule : result.path("items")) {
                assertTrue(rule.path("active").asBoolean());
                mappings.put(rule.path("brandCode").asText() + ":" + rule.path("gridCode").asText(),
                        rule.path("areaName").asText());
            }
            assertEquals(Map.of("SF:03", "东片区", "ZTO:05", "西片区"), mappings);
        }
    }

    @Test
    void paginatesWithinNetworkAndReturnsCurrentEtaWithTheLegacyExactShape() throws Exception {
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
            assertEquals("AVAILABLE", exact.at("/estimate/availabilityStatus").asText());
            expect(404, dispatcher.get(PARCELS + "?waybillNo=000s9-search-a"));

            var first = expect(200, dispatcher.get(PARCELS + "?q=000S9-Search&pageSize=1"));
            assertEquals(2, first.path("total").asInt());
            assertEquals(1, first.path("page").asInt());
            assertEquals(active, first.at("/items/0/parcelId").asText());
            assertEquals(other, expect(200, dispatcher.get(PARCELS + "?q=000S9-Search&pageSize=1&page=2"))
                    .at("/items/0/parcelId").asText());
            var route = expect(200, dispatcher.get(PARCELS + "?status=OUT_FOR_DELIVERY&area=" + area()));
            assertEquals(1, route.path("total").asInt());
            assertEquals(exact.path("estimate"), route.at("/items/0/estimate"));
            assertEquals(1, expect(200, dispatcher.get(PARCELS + "?area=" + encode("S9 测试片区")))
                    .path("total").asInt());
            for (String q : List.of("周先生", "0101", "测试街", "样例小区")) {
                var found = expect(200, dispatcher.get(PARCELS + "?q=" + encode(q) + "&status=EXPECTED"));
                assertEquals(other, found.at("/items/0/parcelId").asText());
                assertEquals("100****0101", found.at("/items/0/maskedPhone").asText());
                assertEquals("测试街 样例小区", found.at("/items/0/address").asText());
                assertTrue(found.at("/items/0/estimate").isNull());
            }
            for (String page : List.of("1", "")) {
                assertEquals(1, expect(200, dispatcher.get(PARCELS + "?waybillNo=000S9-Search-A&page=" + page))
                        .path("total").asInt());
            }
            assertEquals(1, expect(200, outsider.get(PARCELS + "?q=000S9-Search")).path("total").asInt());
            expect(400, dispatcher.get(PARCELS + "?pageSize=101"));
            expect(403, leader.get(PARCELS));

            var batch = expect(200, dispatcher.post(BATCH_ETA, Map.of("parcelIds", List.of(active, other, active)),
                    dispatcher.csrf()));
            assertEquals(2, batch.path("items").size());
            assertEquals("AVAILABLE", batch.at("/items/" + active + "/availabilityStatus").asText());
            assertEquals("UNAVAILABLE", batch.at("/items/" + other + "/availabilityStatus").asText());
            expect(404, dispatcher.post(BATCH_ETA, Map.of("parcelIds", List.of(active, foreign)), dispatcher.csrf()));
            expect(404, outsider.post(BATCH_ETA, Map.of("parcelIds", List.of(active)), outsider.csrf()));
            expect(200, courier.post(BATCH_ETA, Map.of("parcelIds", List.of(active)), courier.csrf()));
            expect(404, courier.post(BATCH_ETA, Map.of("parcelIds", List.of(active, other)), courier.csrf()));
            expect(400, dispatcher.post(BATCH_ETA, Map.of("parcelIds", List.of(1)), dispatcher.csrf()));
            expect(400, dispatcher.post(BATCH_ETA, Map.of("parcelIds", java.util.Collections.nCopies(101, active)),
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
    void servesOnlyTheCurrentRecipientsParcelScopedProof() throws Exception {
        String own = parcel("S9-PROOF", PHONE.substring(3), "DELIVERED", "JIANGAN-DEMO");
        long event = event(own, "DELIVERED_TO_RECIPIENT", "courier-chen");
        jdbc.sql("""
                INSERT INTO delivery_result (parcel_id, event_id, kind, proof_url, completed_at)
                VALUES (:id, :event, 'DELIVERED_TO_RECIPIENT', 'photos/sign.jpg', NOW(6))
                """).param("id", own).param("event", event).update();
        String path = "/me/parcels/" + own;
        try (var owner = new AuthHttpClient(port); var outsider = new AuthHttpClient(port)) {
            recipient(owner, PHONE);
            recipient(outsider, OTHER_PHONE);
            expect(404, owner.get(path + "/proof"));
            Files.writeString(Files.createDirectories(inbox.resolve("proofs").resolve(own).resolve("photos"))
                    .resolve("sign.jpg"), "synthetic-proof");
            var detail = expect(200, owner.get(path));
            assertEquals("/api/v1" + path + "/proof", detail.at("/actualDelivery/proofUrl").asText());
            assertFalse(detail.toString().contains("photos/sign.jpg"));
            var response = owner.get(path + "/proof");
            assertEquals(200, response.statusCode());
            assertEquals("synthetic-proof", response.body());
            expect(404, outsider.get(path + "/proof"));
        }
    }

    @Test
    void returnsRecipientFieldsAndProofAndPersistsStructuredPreferences() throws Exception {
        String own = parcel("S9-PREF", PHONE.substring(3), "DELIVERED", "JIANGAN-DEMO");
        update("UPDATE parcel SET recipient_name='赵女士', address='测试门牌 8 号', holder_kind='RECIPIENT' WHERE id=:id", own);
        long event = event(own, "DELIVERED_TO_RECIPIENT", "courier-chen");
        jdbc.sql("""
                INSERT INTO delivery_result (parcel_id, event_id, kind, proof_url, completed_at)
                VALUES (:id, :event, 'DELIVERED_TO_RECIPIENT', '/synthetic/proof-s9', NOW(6))
                """).param("id", own).param("event", event).update();
        try (var employee = showcaseLogin("operator-xu"); var owner = new AuthHttpClient(port)) {
            recipient(owner, PHONE);
            expect(403, owner.login("operator-xu", EmployeeSessionTests.TEMP));
            expect(403, employee.get("/me/parcels/" + own));
            var detail = expect(200, owner.get("/me/parcels/" + own));
            assertEquals("赵女士", detail.path("recipientName").asText());
            assertEquals("100****0101", detail.path("maskedPhone").asText());
            assertEquals("测试门牌 8 号", detail.path("address").asText());
            assertTrue(detail.at("/timeline/0/actorName").asText().matches(".[*]{2}"));
            assertEquals("NETWORK_COURIER", detail.at("/timeline/0/actorRole").asText());
            assertEquals("/synthetic/proof-s9", detail.at("/actualDelivery/proofUrl").asText());
            assertEquals("/synthetic/proof-s9", expect(200, employee.get(PARCELS + "/" + own + "/route-estimate"))
                    .at("/actualDelivery/proofUrl").asText());
            assertEquals("/synthetic/proof-s9", expect(200, employee.post(BATCH_ETA, Map.of("parcelIds", List.of(own)),
                    employee.csrf())).at("/items/" + own + "/actualDelivery/proofUrl").asText());

            var body = Map.of("parcelId", own, "homeOnly", true, "timeWindow", "18:00–20:00",
                    "leaveAtDoor", true, "contactPreference", "SMS_ONLY");
            var saved = expect(200, owner.put(PREFERENCES, body, owner.csrf()));
            assertEquals("SMS_ONLY", saved.path("contactPreference").asText());
            assertTrue(saved.path("leaveAtDoor").asBoolean());
            expect(200, owner.put(PREFERENCES, Map.of("parcelId", own, "homeOnly", false), owner.csrf()));
            detail = expect(200, owner.get("/me/parcels/" + own));
            assertFalse(detail.path("homeOnly").asBoolean());
            assertTrue(detail.path("preferenceLeaveAtDoor").asBoolean());
            assertEquals("18:00–20:00", detail.path("preferenceTimeWindow").asText());
            assertEquals("SMS_ONLY", detail.path("preferenceContactMode").asText());
            assertEquals("SMS_ONLY", jdbc.sql("SELECT preference_contact_mode FROM parcel WHERE id=:id")
                    .param("id", own).query(String.class).single());
            expect(400, owner.put(PREFERENCES, Map.of("parcelId", own, "homeOnly", false,
                    "contactPreference", "sms_only"), owner.csrf()));
            expect(400, owner.put(PREFERENCES, Map.of("parcelId", own, "homeOnly", false,
                    "timeWindow", "字".repeat(65)), owner.csrf()));
            var clear = new LinkedHashMap<String, Object>();
            clear.put("parcelId", own);
            clear.put("homeOnly", false);
            clear.put("timeWindow", null);
            clear.put("leaveAtDoor", false);
            clear.put("contactPreference", null);
            saved = expect(200, owner.put(PREFERENCES, clear, owner.csrf()));
            assertTrue(saved.path("timeWindow").isNull());
            assertTrue(saved.path("contactPreference").isNull());
            assertFalse(saved.path("leaveAtDoor").asBoolean());
        }
    }

    @Test
    void assignsCodesConcurrentlyAndValidatesOwnershipAndBothPickupModes() throws Exception {
        try (var dispatcher = showcaseLogin("dispatcher-zhou"); var leader = login(port, "station-leader-a");
             var secondLeader = login(port, "station-leader-a"); var owner = new AuthHttpClient(port);
             var outsider = new AuthHttpClient(port)) {
            String station = jdbc.sql("SELECT id FROM org_unit WHERE code='PICKUP-DEMO-A'").query(String.class).single();
            String base = "/staff/pickup-stations/" + station;
            String point = jdbc.sql("SELECT id FROM pickup_point WHERE site_unit_id=:station AND active ORDER BY id LIMIT 1")
                    .param("station", station).query(String.class).single();
            jdbc.sql("UPDATE pickup_point SET address='S9 驿站测试地址' WHERE id=:point").param("point", point).update();
            String anotherPoint = Long.toString(insert(jdbc.sql("""
                    INSERT INTO pickup_point (network_id, site_unit_id, area_id, kind, name, address)
                    SELECT network_id, site_unit_id, area_id, kind, name, 'S9 同站另一测试地址'
                    FROM pickup_point WHERE id=:id
                    """).param("id", point)));
            String driver = expect(201, dispatcher.post("/staff/transfer-drivers", Map.of(
                    "workerNo", "s9-driver", "displayName", "测试司机"), dispatcher.csrf())).path("id").asText();
            String a = atStation("S9-CODE-A", point, station, driver);
            String b = atStation("S9-CODE-B", anotherPoint, station, driver);
            String stale = atStation("S9-CODE-STALE", point, station, driver);
            long priorReady = event(stale, "STATION_PICKUP_READY", "station-leader-a");
            jdbc.sql("""
                    INSERT INTO delivery_result (parcel_id, event_id, kind, actual_point_id, completed_at)
                    VALUES (:id, :event, 'STATION_PICKUP_READY', :point, NOW(6))
                    """).param("id", stale).param("event", priorReady).param("point", point).update();
            long currentReceipt = event(stale, "STATION_TRANSFER_RECEIVED", "dispatcher-zhou");
            jdbc.sql("UPDATE transfer_item SET received_event_id=:event WHERE parcel_id=:id")
                    .param("id", stale).param("event", currentReceipt).update();
            var before = expect(200, dispatcher.get(PARCELS + "?waybillNo=S9-CODE-A"));
            assertEquals("AT_PICKUP_STATION", before.path("displayState").asText());
            assertEquals("PICKUP_STATION", before.at("/holder/kind").asText());
            assertFalse(before.at("/holder/name").asText().isBlank());
            recipient(owner, PHONE);
            recipient(outsider, OTHER_PHONE);
            String path = "/me/parcels/" + a + "/pickup-code";
            assertEquals("PICKUP_CODE_UNAVAILABLE", expect(409, owner.get(path)).path("code").asText());
            var missing = outsider.get("/me/parcels/" + Long.MAX_VALUE + "/pickup-code");
            var denied = outsider.get(path);
            assertEquals("RESOURCE_NOT_FOUND", expect(404, denied).path("code").asText());
            assertEquals(missing.body(), denied.body());
            expect(403, leader.get(path));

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
            String codeA = first.path("pickupCode").asText();
            String codeB = second.path("pickupCode").asText();
            assertTrue(codeA.matches("[0-9]{6}"));
            assertTrue(codeB.matches("[0-9]{6}"));
            assertNotEquals(codeA, codeB);
            assertEquals(first, expect(200, leader.post(base + "/shelvings", Map.of("waybillNo", "S9-CODE-A"),
                    firstCsrf, "s9-shelve-a")));
            var credential = expect(200, owner.get(path));
            assertEquals(codeA, credential.path("pickupCode").asText());
            assertEquals("S9 驿站测试地址", credential.path("stationAddress").asText());
            assertTrue(credential.path("readyAt").asText().endsWith("+08:00"));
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
            assertEquals("PICKUP_CODE_UNAVAILABLE", expect(409, owner.get(path)).path("code").asText());
            assertEquals(2, jdbc.sql("SELECT COUNT(*) FROM parcel WHERE id IN (:ids) AND holder_kind='RECIPIENT'")
                    .param("ids", List.of(a, b)).query(Integer.class).single());
            String date = org.example.delivery.time.BeijingTime.now().toLocalDate().toString();
            assertEquals(2, expect(200, dispatcher.get(PARCELS + "?q=S9-CODE&activity=DELIVERED&businessDate=" + date))
                    .path("total").asInt());
            var pickedUp = expect(200, dispatcher.get(PARCELS + "?waybillNo=S9-CODE-A"));
            assertEquals("DELIVERED", pickedUp.path("displayState").asText());
            assertEquals("RECIPIENT", pickedUp.at("/holder/kind").asText());

            String legacy = atStation("S9-LEGACY-READY", point, station, driver);
            long ready = event(legacy, "STATION_PICKUP_READY", "station-leader-a");
            jdbc.sql("""
                    INSERT INTO delivery_result (parcel_id, event_id, kind, actual_point_id, completed_at)
                    VALUES (:id, :event, 'STATION_PICKUP_READY', :point, NOW(6))
                    """).param("id", legacy).param("event", ready).param("point", point).update();
            String legacyPath = "/me/parcels/" + legacy + "/pickup-code";
            expect(409, owner.get(legacyPath));
            var showcase = context.getBean("demoShowcaseData");
            ReflectionTestUtils.invokeMethod(showcase, "prepareShowcase");
            var backfilled = expect(200, owner.get(legacyPath));
            assertTrue(backfilled.path("pickupCode").asText().matches("[0-9]{6}"));
            assertEquals("S9 驿站测试地址", backfilled.path("stationAddress").asText());
            ReflectionTestUtils.invokeMethod(showcase, "prepareShowcase");
            assertEquals(backfilled, expect(200, owner.get(legacyPath)));
        }
    }

    @Test
    void showcasePreparesSuccessiveBeijingDaysAndKeepsExistingDutyStatus() {
        var showcase = context.getBean("demoShowcaseData");
        assertTrue(context.getBean(ScheduledAnnotationBeanPostProcessor.class).getScheduledTasks().stream()
                .anyMatch(task -> task.toString().endsWith(".prepareTodayShift")));
        LocalDate day = LocalDate.of(2030, 12, 31);
        ReflectionTestUtils.invokeMethod(showcase, "prepareShift", day);
        jdbc.sql("""
                UPDATE shift_member m JOIN duty_shift s ON s.id = m.shift_id
                SET m.duty_status = 'ON_LEAVE'
                WHERE s.code = 'SHOWCASE' AND s.service_date = :day
                """).param("day", day).update();
        ReflectionTestUtils.invokeMethod(showcase, "prepareShift", day);
        ReflectionTestUtils.invokeMethod(showcase, "prepareShift", day.plusDays(1));
        assertEquals(2, jdbc.sql("""
                SELECT COUNT(*) FROM shift_member m JOIN duty_shift s ON s.id = m.shift_id
                WHERE s.code = 'SHOWCASE' AND s.service_date = :day AND m.duty_status = 'ON_LEAVE'
                """).param("day", day).query(Integer.class).single());
        assertEquals(List.of(day.atStartOfDay(), day.plusDays(1).atStartOfDay()), jdbc.sql("""
                SELECT starts_at FROM duty_shift WHERE code = 'SHOWCASE' AND service_date IN (:day, :next) ORDER BY starts_at
                """).param("day", day).param("next", day.plusDays(1)).query(LocalDateTime.class).list());
        assertEquals(day.plusDays(1).atStartOfDay(), jdbc.sql("""
                SELECT ends_at FROM duty_shift WHERE code = 'SHOWCASE' AND service_date = :day
                """).param("day", day).query(LocalDateTime.class).single());
    }

    @Test
    void showcaseBackfillsOnlyDemoParcelsAndKeepsExistingValues() {
        String mine = parcel("S9-DEMO-PROOF", PHONE, "DELIVERED", "JIANGAN-DEMO");
        String foreign = parcel("S9-DEMO-FOREIGN", PHONE, "DELIVERED", "OTHER-DEMO");
        long delivery = event(mine, "DELIVERED_TO_RECIPIENT", "operator-xu");
        long foreignDelivery = event(foreign, "DELIVERED_TO_RECIPIENT", "dispatcher-other");
        for (long id : List.of(delivery, foreignDelivery)) {
            jdbc.sql("""
                    INSERT INTO delivery_result (parcel_id, event_id, kind, completed_at)
                    SELECT parcel_id, id, event_type, occurred_at FROM parcel_event WHERE id=:event
                    """).param("event", id).update();
        }
        var showcase = context.getBean("demoShowcaseData");
        ReflectionTestUtils.invokeMethod(showcase, "prepareShowcase");
        assertEquals("张先生", jdbc.sql("SELECT recipient_name FROM parcel WHERE id=:id").param("id", mine)
                .query(String.class).single());
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM delivery_result WHERE event_id=:event AND proof_url IS NULL")
                .param("event", delivery).query(Integer.class).single());
        update("UPDATE parcel SET recipient_name='既有演示姓名' WHERE id=:id", mine);
        ReflectionTestUtils.invokeMethod(showcase, "prepareShowcase");
        assertEquals("既有演示姓名", jdbc.sql("SELECT recipient_name FROM parcel WHERE id=:id").param("id", mine)
                .query(String.class).single());
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM parcel WHERE id=:id AND recipient_name IS NULL")
                .param("id", foreign).query(Integer.class).single());
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM delivery_result WHERE event_id=:event AND proof_url IS NULL")
                .param("event", foreignDelivery).query(Integer.class).single());
        assertEquals("2h", context.getEnvironment().getProperty("delivery.employee.session-timeout"));
        assertEquals("2h", context.getEnvironment().getProperty("delivery.recipient.session-timeout"));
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

    private void recipient(AuthHttpClient client, String phone) throws Exception {
        var otp = expect(202, client.post("/recipient-auth/otp-challenges", Map.of("phone", phone), client.csrf()));
        long id = jdbc.sql("SELECT id FROM recipient_account WHERE normalized_phone=:phone").param("phone", phone)
                .query(Long.class).single();
        expect(200, client.post("/recipient-auth/login", Map.of("phone", phone,
                "challengeId", otp.path("challengeId").asText(), "code", Files.readString(inbox.resolve(id + ".txt")).strip()),
                client.csrf()));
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
                SELECT 'EMPLOYEE', id, 'S9-TEST', :key, UNHEX(SHA2(:key, 256)) FROM employee_account WHERE login_name=:login
                """).param("key", parcel + "-" + type).param("login", login));
        return insert(jdbc.sql("""
                INSERT INTO parcel_event (parcel_id, event_type, actor_employee_id, actor_unit_id,
                                          operation_receipt_id, occurred_at, details)
                SELECT :parcel, :type, id, unit_id, :operation, NOW(6), JSON_OBJECT()
                FROM employee_account WHERE login_name=:login
                """).param("parcel", parcel).param("type", type).param("operation", operation).param("login", login));
    }

    private void routeFixture(String parcel) {
        jdbc.sql("""
                UPDATE parcel p JOIN worker_profile w ON w.unit_id=p.network_id AND w.worker_no='courier-chen'
                SET p.stage='OUT_FOR_DELIVERY', p.holder_kind='WORKER', p.holder_worker_id=w.id,
                    p.address_area_id=:area, p.address_area_name='S9 测试片区', p.updated_at=NOW(6)
                WHERE p.id=:id
                """).param("id", parcel).param("area", area()).update();
        long event = event(parcel, "COURIER_PICKED_UP", "courier-chen");
        long trip = insert(jdbc.sql("""
                INSERT INTO delivery_trip (origin_unit_id, worker_id, shift_id, opened_at, route_version)
                SELECT p.network_id, p.holder_worker_id, s.id, NOW(6), 1 FROM parcel p
                JOIN duty_shift s ON s.unit_id=p.network_id AND s.service_date=CURDATE() AND s.code='SHOWCASE'
                WHERE p.id=:id
                """).param("id", parcel));
        jdbc.sql("INSERT INTO trip_parcel (trip_id, parcel_id, received_event_id) VALUES (:trip, :id, :event)")
                .param("trip", trip).param("id", parcel).param("event", event).update();
        jdbc.sql("""
                INSERT INTO trip_stop (trip_id, route_version, stop_no, display_name, confirmed_at, multi_parcel)
                VALUES (:trip, 1, 1, 'S9', NOW(6), FALSE)
                """).param("trip", trip).update();
        jdbc.sql("INSERT INTO trip_stop_item VALUES (:trip, 1, 1, :id)")
                .param("trip", trip).param("id", parcel).update();
        jdbc.sql("""
                INSERT INTO eta_estimate (trip_id, route_version, parcel_id, calculated_at, remaining_stops, eta_from,
                                          eta_until, availability_status, fallback_level, basis_json)
                VALUES (:trip, 1, :id, NOW(6), 1, NOW(6), NOW(6)+INTERVAL 15 MINUTE, 'AVAILABLE', 'NARROW', JSON_OBJECT())
                """).param("trip", trip).param("id", parcel).update();
    }

    private String atStation(String waybill, String point, String station, String driver) {
        String parcel = parcel(waybill, PHONE, "AT_PICKUP_STATION", "JIANGAN-DEMO");
        jdbc.sql("UPDATE parcel SET holder_kind='PICKUP_STATION', holder_point_id=:point WHERE id=:id")
                .param("point", point).param("id", parcel).update();
        jdbc.sql("""
                INSERT INTO delivery_agreement (parcel_id, method, pickup_point_id, confirmation_source, confirmed_at)
                VALUES (:id, 'PICKUP', :point, 'TEST', NOW(6))
                """).param("id", parcel).param("point", point).update();
        long event = event(parcel, "STATION_TRANSFER_RECEIVED", "station-leader-a");
        jdbc.sql("""
                INSERT INTO custody_handover (event_id, from_kind, from_worker_id, to_kind, to_point_id, condition_code)
                VALUES (:event, 'WORKER', :driver, 'PICKUP_STATION', :point, 'NORMAL')
                """).param("event", event).param("driver", driver).param("point", point).update();
        long batch = insert(jdbc.sql("""
                INSERT INTO transfer_batch (network_id, target_unit_id, driver_id, batch_no, status, published_by, published_at)
                SELECT unit_id, :station, :driver, :waybill, 'CLOSED', id, NOW(6)
                FROM employee_account WHERE login_name='dispatcher-zhou'
                """).param("station", station).param("driver", driver).param("waybill", waybill));
        long item = insert(jdbc.sql("""
                INSERT INTO transfer_item (batch_id, parcel_id, received_event_id) VALUES (:batch, :id, :event)
                """).param("batch", batch).param("id", parcel).param("event", event));
        jdbc.sql("""
                INSERT INTO parcel_authorization (parcel_id, kind, status, unit_id, authorized_worker_id,
                                                  target_unit_id, transfer_item_id)
                SELECT id, 'STATION_TRANSFER', 'USED', network_id, :driver, :station, :item
                FROM parcel WHERE id=:id
                """).param("id", parcel).param("driver", driver).param("station", station).param("item", item).update();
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
