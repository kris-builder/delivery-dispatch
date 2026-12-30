package org.example.delivery;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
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
import static org.example.delivery.InboundBatchTests.BATCHES;
import static org.example.delivery.InboundBatchTests.activate;
import static org.example.delivery.InboundBatchTests.login;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** 跨链路：收件人实时看到配送员签收、受阻与回库（新模型无草案/班次/趟次/操作员返站）。 */
@Import(TestcontainersConfiguration.class)
@ActiveProfiles({"identity-demo", "recipient-demo"})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"delivery.demo.temporary-password=Demo-Temporary-001",
                "spring.application.name=delivery-wave1-cross-track-tests"})
class Wave1CrossTrackIntegrationTests {
    private static final String PHONE = "+8610000000101";
    private static final String DELIVERED = "000726040001";
    private static final String FAILED = "000726040002";
    private static final String RETURNED = "000726040004";
    private static final String OTHER = "000726040003";
    private static final String STREET = "江岸联调街";
    private static final String COMMUNITY = "联调小区";
    private static final String PARCELS = "/me/parcels";
    private static final String PICKUPS = "/staff/me/pickups";
    private static final String LOAD_RETURNS = "/staff/me/load-returns";

    @TempDir static Path inbox;
    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;

    @DynamicPropertySource
    static void demoSettings(DynamicPropertyRegistry properties) {
        properties.add("delivery.recipient.demo-inbox", () -> inbox.toString());
    }

    @Test
    void recipientImmediatelySeesCourierDeliveryFailureAndLoadReturn() throws Exception {
        activate(port, "dispatcher-zhou");
        activate(port, "operator-xu");
        createCourier();
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu");
             var courier = login(port, "wave1-courier"); var recipient = new AuthHttpClient(port)) {
            String otherId = receiveParcels(dispatcher, operator);
            var pickupA = expect(201, courier.post(PICKUPS, Map.of("waybillNo", DELIVERED), courier.csrf(), "wave1-pick-a"));
            var pickupB = expect(201, courier.post(PICKUPS, Map.of("waybillNo", FAILED), courier.csrf(), "wave1-pick-b"));
            var pickupC = expect(201, courier.post(PICKUPS, Map.of("waybillNo", RETURNED), courier.csrf(), "wave1-pick-c"));
            String parcelA = pickupA.path("parcelId").asText();
            String parcelB = pickupB.path("parcelId").asText();

            var delivered = expect(200, courier.post("/staff/parcels/" + parcelA + "/delivery-results",
                    Map.of("receivedEventId", pickupA.path("receivedEventId").asText()), courier.csrf(), "wave1-deliver"));
            assertEquals("DELIVERED", delivered.path("parcelStage").asText());
            signInRecipient(recipient);
            assertEquals("SELF", delivered.path("signType").asText());
            assertTracked(recipient, delivered, "DELIVERED_TO_RECIPIENT", "本人签收");

            var failed = expect(200, courier.post("/staff/parcels/" + parcelB + "/delivery-attempts",
                    Map.of("receivedEventId", pickupB.path("receivedEventId").asText(), "reasonCode", "RECIPIENT_UNREACHABLE"), courier.csrf(), "wave1-fail"));
            assertEquals("OUT_FOR_DELIVERY", failed.path("parcelStage").asText(), "受阻仍手持");
            assertTracked(recipient, failed, "DELIVERY_FAILED", "未妥投/返站中");

            var returned = expect(200, courier.post(LOAD_RETURNS,
                    Map.of("waybillNo", RETURNED, "reasonCode", "LOAD_RETURN",
                            "receivedEventId", pickupC.path("receivedEventId").asLong()),
                    courier.csrf(), "wave1-return"));
            assertEquals("IN_STATION", returned.path("parcelStage").asText());
            assertTracked(recipient, returned, "COURIER_LOAD_RETURNED", "配送员已回库");

            var inaccessible = recipient.get(PARCELS + "/" + otherId);
            var missing = recipient.get(PARCELS + "/" + Long.MAX_VALUE);
            assertEquals("RESOURCE_NOT_FOUND", expect(404, inaccessible).path("code").asText());
            expect(404, missing);
            assertEquals("application/problem+json", inaccessible.headers().firstValue("Content-Type").orElseThrow());
            assertEquals(missing.headers().firstValue("Content-Type"), inaccessible.headers().firstValue("Content-Type"));
            assertEquals(missing.body(), inaccessible.body());
        }
    }

    private void createCourier() {
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, worker_id, login_name, password_hash, role_code, must_change_password)
                SELECT w.unit_id, w.id, 'wave1-courier', a.password_hash, 'NETWORK_COURIER', FALSE
                FROM employee_account a JOIN worker_profile w ON w.unit_id = a.unit_id
                WHERE a.login_name = 'operator-xu' AND w.worker_no = 'courier-chen'
                """).update();
    }

    private String receiveParcels(AuthHttpClient dispatcher, AuthHttpClient operator) throws Exception {
        var areas = expect(200, dispatcher.get("/staff/areas")).path("items");
        var east = areas.valueStream().filter(area -> "EAST".equals(area.path("code").asText()))
                .findFirst().orElseThrow();
        expect(201, dispatcher.post("/staff/area-rules",
                Map.of("street", STREET, "community", COMMUNITY, "areaId", east.path("id").asText()), dispatcher.csrf()));
        var parcels = List.of(DELIVERED, FAILED, RETURNED, OTHER).stream()
                .map(waybill -> Map.of("waybillNo", waybill, "street", STREET, "community", COMMUNITY,
                        "recipientPhone", OTHER.equals(waybill) ? "+8610000000102" : PHONE)).toList();
        String batchId = expect(201, dispatcher.post(BATCHES,
                Map.of("targetNetworkCode", "JIANGAN-DEMO", "sourceBatchNo", "WAVE1", "parcels", parcels),
                dispatcher.csrf())).path("id").asText();
        for (String waybill : List.of(DELIVERED, FAILED, RETURNED)) {
            InboundBatchTests.confirmHome(jdbc, waybill);
        }
        for (String waybill : List.of(DELIVERED, FAILED, RETURNED, OTHER)) {
            expect(201, operator.post(BATCHES + "/" + batchId + "/receipts", Map.of("waybillNo", waybill),
                    operator.csrf(), "wave1-receive-" + waybill));
        }
        return jdbc.sql("SELECT id FROM parcel WHERE waybill_no = :waybill")
                .param("waybill", OTHER).query(Long.class).single().toString();
    }

    private void signInRecipient(AuthHttpClient recipient) throws Exception {
        var challenge = expect(202, recipient.post("/recipient-auth/otp-challenges", Map.of("phone", PHONE),
                recipient.csrf()));
        long id = jdbc.sql("SELECT id FROM recipient_account WHERE normalized_phone = :phone")
                .param("phone", PHONE).query(Long.class).single();
        String otp = Files.readString(inbox.resolve(id + ".txt")).strip();
        var session = expect(200, recipient.post("/recipient-auth/login", Map.of("phone", PHONE,
                "challengeId", challenge.path("challengeId").asText(), "code", otp), recipient.csrf()));
        assertEquals("RECIPIENT", session.path("type").asText());
    }

    private static void assertTracked(AuthHttpClient recipient, JsonNode write, String eventType, String label)
            throws Exception {
        String parcelId = write.path("parcelId").asText();
        var list = expect(200, recipient.get(PARCELS));
        assertEquals(3, list.path("total").asInt());
        var listed = list.path("items").valueStream().filter(item -> parcelId.equals(item.path("parcelId").asText()))
                .findFirst().orElseThrow();
        assertEquals(write.path("waybillNo").asText(), listed.path("waybillNo").asText());
        var detail = expect(200, recipient.get(PARCELS + "/" + parcelId));
        assertEquals("HOME", detail.path("agreedMethod").asText());
        var timeline = detail.path("timeline");
        var latest = timeline.get(timeline.size() - 1);
        assertEquals(latest, listed.path("latestEvent"));
        assertEquals(eventType, latest.path("eventType").asText());
        assertEquals(label, latest.path("label").asText());
        var timestamp = OffsetDateTime.parse(latest.path("occurredAt").asText());
        assertEquals(ZoneOffset.ofHours(8), timestamp.getOffset());
        String writeTime = write.hasNonNull("occurredAt") ? write.path("occurredAt").asText()
                : write.path("returnedAt").asText();
        assertEquals(OffsetDateTime.parse(writeTime), timestamp);
    }
}