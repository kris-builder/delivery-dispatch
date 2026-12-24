package org.example.delivery;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import org.example.delivery.time.BeijingTime;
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

@Import(TestcontainersConfiguration.class)
@ActiveProfiles({"identity-demo", "recipient-demo"})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "delivery.demo.temporary-password=Demo-Temporary-001")
class Wave1CrossTrackIntegrationTests {
    private static final String PHONE = "+8610000000101";
    private static final String DELIVERED = "000726040001";
    private static final String RETURNED = "000726040002";
    private static final String OTHER = "000726040003";
    private static final String STREET = "江岸联调街";
    private static final String COMMUNITY = "联调小区";
    private static final String PARCELS = "/me/parcels";
    private static final String PICKUPS = "/staff/me/pickups";
    private static final String PLANS = "/staff/delivery-plans";

    @TempDir static Path inbox;
    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;

    @DynamicPropertySource
    static void demoSettings(DynamicPropertyRegistry properties) {
        properties.add("delivery.recipient.demo-inbox", () -> inbox.toString());
    }

    @Test
    void recipientImmediatelySeesCourierDeliveryFailureAndOperatorReturn() throws Exception {
        activate(port, "dispatcher-zhou");
        activate(port, "operator-xu");
        String shiftId = createShiftAndCourier();
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu");
             var courier = login(port, "wave1-courier"); var recipient = new AuthHttpClient(port)) {
            String otherId = receiveAndReleaseParcels(dispatcher, operator, shiftId);
            var pickupA = expect(201, courier.post(PICKUPS, Map.of("waybillNo", DELIVERED),
                    courier.csrf(), "wave1-pick-a"));
            var pickupB = expect(201, courier.post(PICKUPS, Map.of("waybillNo", RETURNED),
                    courier.csrf(), "wave1-pick-b"));
            String tripId = pickupA.path("tripId").asText();
            assertEquals(tripId, pickupB.path("tripId").asText());
            String parcelA = pickupA.path("parcelId").asText();
            String parcelB = pickupB.path("parcelId").asText();

            var delivered = expect(200, courier.post("/staff/parcels/" + parcelA + "/delivery-results",
                    Map.of(), courier.csrf(), "wave1-deliver"));
            assertEquals("DELIVERED", delivered.path("parcelStage").asText());
            signInRecipient(recipient);
            assertEquals("SELF", delivered.path("signType").asText());
            assertTracked(recipient, delivered, "DELIVERED_TO_RECIPIENT", "本人签收");

            var failed = expect(200, courier.post("/staff/parcels/" + parcelB + "/delivery-attempts",
                    Map.of("reasonCode", "RECIPIENT_UNREACHABLE"), courier.csrf(), "wave1-fail"));
            assertEquals("PENDING_STATION_RETURN", failed.path("parcelStage").asText());
            assertTracked(recipient, failed, "DELIVERY_FAILED", "未妥投/返站中");

            var returned = expect(200, operator.post("/staff/station-returns", Map.of("waybillNo", RETURNED),
                    operator.csrf(), "wave1-return"));
            assertEquals("STATION_RETURNED", returned.path("parcelStage").asText());
            assertTracked(recipient, returned, "STATION_RETURN_RECEIVED", "网点已收回");
            expect(200, courier.post("/staff/delivery-trips/" + tripId + "/closures",
                    Map.of("expectedVersion", "0"), courier.csrf(), "wave1-close"));
            assertEquals("CLOSED", jdbc.sql("SELECT status FROM delivery_trip WHERE id = :id")
                    .param("id", Long.parseLong(tripId)).query(String.class).single());

            var inaccessible = recipient.get(PARCELS + "/" + otherId);
            var missing = recipient.get(PARCELS + "/" + Long.MAX_VALUE);
            assertEquals("RESOURCE_NOT_FOUND", expect(404, inaccessible).path("code").asText());
            expect(404, missing);
            assertEquals("application/problem+json", inaccessible.headers().firstValue("Content-Type").orElseThrow());
            assertEquals(missing.headers().firstValue("Content-Type"), inaccessible.headers().firstValue("Content-Type"));
            assertEquals(missing.body(), inaccessible.body());
        }
    }

    private String createShiftAndCourier() {
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, worker_id, login_name, password_hash, role_code, must_change_password)
                SELECT w.unit_id, w.id, 'wave1-courier', a.password_hash, 'NETWORK_COURIER', FALSE
                FROM employee_account a JOIN worker_profile w ON w.unit_id = a.unit_id
                WHERE a.login_name = 'operator-xu' AND w.worker_no = 'courier-chen'
                """).update();
        var now = BeijingTime.now();
        jdbc.sql("""
                INSERT INTO duty_shift (unit_id, service_date, code, starts_at, ends_at)
                SELECT id, :day, 'WAVE1', :start, :end FROM org_unit WHERE code = 'JIANGAN-DEMO'
                """).param("day", now.toLocalDate()).param("start", now.minusHours(1))
                .param("end", now.plusHours(4)).update();
        long shiftId = jdbc.sql("SELECT id FROM duty_shift WHERE code = 'WAVE1'").query(Long.class).single();
        jdbc.sql("""
                INSERT INTO shift_member (shift_id, worker_id, duty_status)
                SELECT :shift, worker_id, 'ON_DUTY' FROM employee_account WHERE login_name = 'wave1-courier'
                """).param("shift", shiftId).update();
        return Long.toString(shiftId);
    }

    private String receiveAndReleaseParcels(AuthHttpClient dispatcher, AuthHttpClient operator, String shiftId)
            throws Exception {
        var areas = expect(200, dispatcher.get("/staff/areas")).path("items");
        var east = areas.valueStream().filter(area -> "EAST".equals(area.path("code").asText()))
                .findFirst().orElseThrow();
        expect(201, dispatcher.post("/staff/area-rules",
                Map.of("street", STREET, "community", COMMUNITY, "areaId", east.path("id").asText()), dispatcher.csrf()));
        var parcels = List.of(DELIVERED, RETURNED, OTHER).stream()
                .map(waybill -> Map.of("waybillNo", waybill, "street", STREET, "community", COMMUNITY,
                        "recipientPhone", OTHER.equals(waybill) ? "+8610000000102" : PHONE)).toList();
        String batchId = expect(201, dispatcher.post(BATCHES,
                Map.of("targetNetworkCode", "JIANGAN-DEMO", "sourceBatchNo", "WAVE1", "parcels", parcels),
                dispatcher.csrf())).path("id").asText();
        for (String waybill : List.of(DELIVERED, RETURNED, OTHER)) {
            expect(201, operator.post(BATCHES + "/" + batchId + "/receipts", Map.of("waybillNo", waybill),
                    operator.csrf(), "wave1-receive-" + waybill));
        }
        DraftPlanHttpTests.confirmHome(jdbc, DELIVERED);
        DraftPlanHttpTests.confirmHome(jdbc, RETURNED);
        var plan = expect(201, dispatcher.post(PLANS,
                Map.of("batchId", batchId, "shiftId", shiftId, "at", BeijingTime.fromDatabase(BeijingTime.now()).toString()),
                dispatcher.csrf()));
        var selections = plan.path("groups").valueStream().flatMap(group -> group.path("items").valueStream())
                .map(item -> Map.of("parcelId", item.path("parcelId").asText(),
                        "expectedParcelVersion", item.path("parcelVersion").asText())).toList();
        assertEquals(2, selections.size());
        expect(200, dispatcher.post(PLANS + "/" + plan.path("id").asText() + "/releases",
                Map.of("expectedVersion", "0", "items", selections), dispatcher.csrf(), "wave1-release"));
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
        assertEquals(2, list.path("total").asInt());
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
        assertEquals(OffsetDateTime.parse(write.path("occurredAt").asText()), timestamp);
    }
}
