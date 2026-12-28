package org.example.delivery;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.sql.Connection;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.example.delivery.time.BeijingTime;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;
import tools.jackson.databind.JsonNode;

import static org.example.delivery.AuthHttpClient.expect;
import static org.example.delivery.InboundBatchTests.BATCHES;
import static org.example.delivery.InboundBatchTests.activate;
import static org.example.delivery.InboundBatchTests.login;
import static org.example.delivery.InboundBatchTests.manifest;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Import({TestcontainersConfiguration.class, CourierPickupHttpTests.TimeoutConfiguration.class})
@ActiveProfiles("identity-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"delivery.demo.temporary-password=Demo-Temporary-001",
                "delivery.ecommerce-webhook.secret=Test-Webhook-Secret",
                "delivery.ecommerce-webhook.network-code=JIANGAN-DEMO"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CourierPickupHttpTests {
    private static final String PICKUP_ITEMS = "/staff/me/pickup-items";
    private static final String CURRENT_TRIP = "/staff/me/delivery-trips/current";
    private static final String PICKUPS = "/staff/me/pickups";
    private static final String RECEIPT_OP = "/operations/COURIER_PICKUP/";
    private static final String PLANS = "/staff/delivery-plans";

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired DataSource dataSource;
    @Autowired HoldPickupResponse timeout;

    private final AtomicInteger seq = new AtomicInteger(1);
    private String jianganShiftId;
    private String otherShiftId;

    @BeforeAll
    void setupAccountsAndRules() throws Exception {
        for (String name : List.of("dispatcher-zhou", "dispatcher-other", "operator-xu", "station-leader-a")) {
            activate(port, name);
        }
        try (var dispatcher = login(port, "dispatcher-zhou"); var foreign = login(port, "dispatcher-other")) {
            var areas = expect(200, dispatcher.get("/staff/areas")).path("items");
            for (var area : areas) {
                String community = "EAST".equals(area.path("code").asText()) ? "东区直派小区" : "西区直派小区";
                expect(201, dispatcher.post("/staff/area-rules",
                        Map.of("street", "江岸配送街", "community", community, "areaId", area.path("id").asText()),
                        dispatcher.csrf()));
            }
            var otherArea = expect(200, foreign.get("/staff/areas")).path("items").get(0).path("id").asText();
            expect(201, foreign.post("/staff/area-rules",
                    Map.of("street", "对照配送街", "community", "外站直派小区", "areaId", otherArea),
                    foreign.csrf()));
        }

        addCourierAccount("courier-chen-acc", "JIANGAN-DEMO", "courier-chen");
        addCourierAccount("courier-liu-acc", "JIANGAN-DEMO", "courier-liu");
        addCourierAccount("courier-wang-acc", "OTHER-DEMO", "courier-wang");
        addOperatorAccount("operator-other", "OTHER-DEMO");
        addNonCourierWorkerAccount("driver-jiangan", "JIANGAN-DEMO", "driver-01", "TRANSFER_DRIVER",
                "NETWORK_TRANSFER_DRIVER", "张司机");

        jianganShiftId = createActiveShift("JIANGAN-DEMO", "COURIER-NOW", List.of("courier-chen", "courier-liu"));
        otherShiftId = createActiveShift("OTHER-DEMO", "COURIER-OTHER-NOW", List.of("courier-wang"));
    }

    @Test
    void webhookRevokesUncollectedAuthorizationAndDeduplicatesConcurrentDelivery() throws Exception {
        String waybill = "000726059991";
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId,
                List.of(Map.of("waybillNo", waybill, "street", "江岸配送街", "community", "东区直派小区")));
        String body = interceptBody(waybill, "INTERCEPT_REFUND");
        String key = "refund-001";
        try (var client = HttpClient.newHttpClient();
             var tasks = Executors.newFixedThreadPool(10)) {
            var start = new CountDownLatch(1);
            var requests = new ArrayList<Future<HttpResponse<String>>>();
            for (int i = 0; i < 10; i++) {
                requests.add(tasks.submit(() -> {
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    return sendIntercept(client, body, key, true);
                }));
            }
            start.countDown();
            var result = expect(200, requests.getFirst().get(15, TimeUnit.SECONDS));
            for (var request : requests) {
                assertEquals(result, expect(200, request.get(15, TimeUnit.SECONDS)));
            }
            assertEquals(result, expect(200, sendIntercept(client, body, "refund-redelivery", true)));
            String changed = """
                    {"waybillNo":"000726059991","kind":"REROUTE_REQUEST","newAddress":"合成改址"}
                    """;
            assertEquals("IDEMPOTENCY_KEY_REUSED",
                    expect(409, sendIntercept(client, changed, key, true)).path("code").asText());
        }
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM parcel_exception x
                JOIN parcel p ON p.id=x.parcel_id
                JOIN exception_action a ON a.exception_id=x.id
                JOIN parcel_event e ON e.id=a.event_id
                JOIN operation_receipt o ON o.id=e.operation_receipt_id
                WHERE p.waybill_no=:waybill AND p.stage='IN_STATION' AND p.holder_kind='NETWORK'
                  AND x.kind='INTERCEPT_REFUND' AND x.status='OPEN' AND x.handling_unit_id=p.network_id
                  AND a.actor_id IS NULL AND e.actor_employee_id IS NULL AND o.actor_type='WEBHOOK'
                """).param("waybill", waybill).query(Integer.class).single());
        assertEquals("REVOKED", jdbc.sql("""
                SELECT a.status FROM parcel_authorization a JOIN parcel p ON p.id=a.parcel_id
                WHERE p.waybill_no=:waybill AND a.version=1
                """).param("waybill", waybill).query(String.class).single());
        try (var courier = login(port, "courier-chen-acc")) {
            assertEquals("PICKUP_NOT_AUTHORIZED", expect(403, courier.post(PICKUPS,
                    Map.of("waybillNo", waybill), courier.csrf(), "intercepted-pickup")).path("code").asText());
        }
    }

    @Test
    void webhookRejectsBadSignaturesForeignWaybillsAndTerminalStates() throws Exception {
        jdbc.sql("""
                INSERT INTO parcel (network_id,waybill_no,stage,created_at,updated_at)
                SELECT id,'000726059992','DELIVERED',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6)
                FROM org_unit WHERE code='JIANGAN-DEMO'
                UNION ALL
                SELECT id,'000726059993','EXPECTED',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6)
                FROM org_unit WHERE code='OTHER-DEMO'
                UNION ALL
                SELECT id,'000726059994','RETURNED_UPSTREAM',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6)
                FROM org_unit WHERE code='JIANGAN-DEMO'
                """).update();
        try (var client = HttpClient.newHttpClient(); var operator = login(port, "operator-xu")) {
            String body = interceptBody("000726059992", "INTERCEPT_REFUND");
            expect(401, sendIntercept(client, body, "bad-signature", false));
            expect(401, operator.post("/integrations/ecommerce/intercepts",
                    Map.of("waybillNo", "000726059992", "kind", "INTERCEPT_REFUND"), operator.csrf(), "no-signature"));
            assertEquals("PARCEL_STATE_CONFLICT",
                    expect(409, sendIntercept(client, body, "delivered", true)).path("code").asText());
            assertEquals("PARCEL_STATE_CONFLICT", expect(409, sendIntercept(client,
                    interceptBody("000726059994", "INTERCEPT_REFUND"), "returned", true)).path("code").asText());
            expect(404, sendIntercept(client, interceptBody("000726059993", "INTERCEPT_REFUND"), "foreign", true));
        }
        assertEquals(0, jdbc.sql("""
                SELECT COUNT(*) FROM operation_receipt
                WHERE operation_key IN ('bad-signature','no-signature','delivered','returned','foreign')
                """).query(Integer.class).single());
        assertEquals(0, jdbc.sql("""
                SELECT COUNT(*) FROM parcel_exception x JOIN parcel p ON p.id=x.parcel_id
                WHERE p.waybill_no IN ('000726059992','000726059993','000726059994')
                """).query(Integer.class).single());
    }

    @Test
    void webhookRequiresAnActiveBoundNetworkForNewRequestsAndReplays() throws Exception {
        String waybill = "000726058601";
        String replayWaybill = "000726058602";
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId,
                List.of(waybill, replayWaybill).stream()
                        .map(number -> Map.of("waybillNo", number, "street", "江岸配送街", "community", "东区直派小区"))
                        .toList());
        String body = interceptBody(waybill, "INTERCEPT_REFUND");
        String replayBody = interceptBody(replayWaybill, "INTERCEPT_REFUND");
        try (var client = HttpClient.newHttpClient()) {
            var original = expect(200, sendIntercept(client, replayBody, "bound-network-replay", true));
            var custody = parcelCustodySnapshot("00072605860%");
            assertEquals(2, custody.size());
            var tables = List.of("operation_receipt", "parcel_exception", "exception_action", "parcel_event");
            var counts = tables.stream().map(this::count).toList();
            try {
                jdbc.sql("UPDATE org_unit SET active=FALSE WHERE code='JIANGAN-DEMO'").update();
                assertEquals("FORBIDDEN", expect(403, sendIntercept(client, body, "inactive-network", true))
                        .path("code").asText());
                assertEquals("FORBIDDEN", expect(403, sendIntercept(client, replayBody, "bound-network-replay", true))
                        .path("code").asText());

                jdbc.sql("UPDATE org_unit SET code='JIANGAN-UNBOUND', active=TRUE WHERE code='JIANGAN-DEMO'").update();
                assertEquals("FORBIDDEN", expect(403, sendIntercept(client, body, "unbound-network", true))
                        .path("code").asText());
                assertEquals(counts, tables.stream().map(this::count).toList());
                assertEquals(custody, parcelCustodySnapshot("00072605860%"));
            } finally {
                jdbc.sql("UPDATE org_unit SET code='JIANGAN-DEMO', active=TRUE WHERE code IN ('JIANGAN-DEMO','JIANGAN-UNBOUND')")
                        .update();
            }
            assertEquals(original, expect(200, sendIntercept(client, replayBody, "bound-network-replay", true)));
        }
    }

    @Test
    void rerouteUsesBodyKeyAndAllowsPhysicalReturnWithoutRestoringAuthorization() throws Exception {
        String waybill = "000726059995";
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId,
                List.of(Map.of("waybillNo", waybill, "street", "江岸配送街", "community", "东区直派小区")));
        try (var courier = login(port, "courier-chen-acc"); var client = HttpClient.newHttpClient()) {
            String tripId = expect(201, courier.post(PICKUPS, Map.of("waybillNo", waybill),
                    courier.csrf(), "reroute-before-intercept")).path("tripId").asText();
            String body = """
                    {"waybillNo":"000726059995","kind":"REROUTE_REQUEST",
                     "newAddress":"合成改址一号","idempotencyKey":"reroute-body"}
                    """;
            expect(400, sendIntercept(client, body, "mismatched-header", true));
            var result = expect(200, sendIntercept(client, body, null, true));
            assertEquals(result, expect(200, sendIntercept(client, body, "reroute-body", true)));
            assertEquals("合成改址一号", jdbc.sql("""
                    SELECT JSON_UNQUOTE(JSON_EXTRACT(a.details, '$.newAddress'))
                    FROM exception_action a JOIN parcel_event e ON e.id=a.event_id JOIN parcel p ON p.id=e.parcel_id
                    WHERE e.id=:event AND p.stage='OUT_FOR_DELIVERY' AND p.holder_kind='WORKER'
                    """).param("event", Long.parseLong(result.path("eventId").asText())).query(String.class).single());
            var returned = expect(200, courier.post("/staff/delivery-trips/" + tripId + "/load-returns",
                    Map.of("waybillNo", waybill), courier.csrf(), "reroute-load-return"));
            assertEquals("NETWORK", returned.path("holderKind").asText());
            assertEquals("USED", returned.path("authorizationStatus").asText());
            assertFalse(returned.path("authorizationRestored").asBoolean());
        } finally {
            closeOpenTrips();
        }
    }

    @Test
    void courierInterceptStreamSignalsOnlyTheCurrentHolderAndReloadReadsMysql() throws Exception {
        String waybill = "000726059996";
        String path = "/staff/me/intercept-tasks";
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId,
                List.of(Map.of("waybillNo", waybill, "street", "江岸配送街", "community", "东区直派小区")));
        try (var holder = login(port, "courier-chen-acc"); var peer = login(port, "courier-liu-acc");
             var foreign = login(port, "courier-wang-acc"); var operator = login(port, "operator-xu");
             var anonymous = new AuthHttpClient(port); var client = HttpClient.newHttpClient();
             var readers = Executors.newVirtualThreadPerTaskExecutor()) {
            String trip = expect(201, holder.post(PICKUPS, Map.of("waybillNo", waybill),
                    holder.csrf(), "sse-pickup")).path("tripId").asText();
            expect(401, anonymous.get(path));
            expect(403, operator.get(path));
            expect(401, anonymous.get("/staff/me/intercept-events"));
            expect(403, operator.get("/staff/me/intercept-events"));
            assertTrue(expect(200, holder.get(path)).isEmpty());
            String body = interceptBody(waybill, "INTERCEPT_REFUND");
            try (var stream = interceptStream(client, holder); var peerStream = interceptStream(client, peer);
                 var foreignStream = interceptStream(client, foreign)) {
                var next = readers.submit(() -> nextStreamEvent(stream));
                var peerNext = readers.submit(() -> nextStreamEvent(peerStream));
                var foreignNext = readers.submit(() -> nextStreamEvent(foreignStream));
                expect(401, sendIntercept(client, body, "sse-refund", false));
                jdbc.sql("""
                        ALTER TABLE operation_receipt ADD CONSTRAINT test_sse_fail_receipt
                        CHECK (operation_key <> 'sse-rollback' OR committed_at IS NULL)
                        """).update();
                try {
                    expect(500, sendIntercept(client, body, "sse-rollback", true));
                    assertTrue(expect(200, holder.get(path)).isEmpty());
                    assertThrows(java.util.concurrent.TimeoutException.class, () -> next.get(400, TimeUnit.MILLISECONDS));
                } finally {
                    jdbc.sql("ALTER TABLE operation_receipt DROP CHECK test_sse_fail_receipt").update();
                }
                var result = expect(200, sendIntercept(client, body, "sse-refund", true));
                assertEquals("event:refresh", next.get(5, TimeUnit.SECONDS));
                var task = expect(200, holder.get(path)).get(0);
                assertEquals(waybill, task.path("waybillNo").asText());
                assertEquals("INTERCEPT_REFUND", task.path("kind").asText());
                assertEquals(result.path("exceptionId"), task.path("exceptionId"));
                assertEquals(waybill, expect(200, operator.get("/staff/parcels?waybillNo=" + waybill))
                        .path("waybillNo").asText());
                var duplicate = readers.submit(() -> nextStreamEvent(stream));
                assertEquals(result, expect(200, sendIntercept(client, body, "sse-refund", true)));
                assertThrows(java.util.concurrent.TimeoutException.class, () -> duplicate.get(400, TimeUnit.MILLISECONDS));
                assertFalse(peerNext.isDone());
                assertFalse(foreignNext.isDone());
            }
            assertTrue(expect(200, peer.get(path)).isEmpty());
            assertTrue(expect(200, foreign.get(path)).isEmpty());
            String reroute = """
                    {"waybillNo":"%s","kind":"REROUTE_REQUEST","newAddress":"合成改址"}
                    """.formatted(waybill);
            var changed = expect(200, sendIntercept(client, reroute, "sse-reroute", true));
            try (var reconnect = interceptStream(client, holder)) {
                assertEquals(2, expect(200, holder.get(path)).size());
                jdbc.sql("UPDATE parcel_exception SET status='RESOLVED' WHERE id=:id")
                        .param("id", changed.path("exceptionId").asLong()).update();
                assertEquals(1, expect(200, holder.get(path)).size());
                expect(200, holder.get(CURRENT_TRIP));

                long worker = jdbc.sql("SELECT worker_id FROM employee_account WHERE login_name='courier-chen-acc'")
                        .query(Long.class).single();
                jdbc.sql("""
                        UPDATE employee_account SET role_code='NETWORK_OPERATOR', worker_id=NULL
                        WHERE login_name='courier-chen-acc'
                        """).update();
                try {
                    var invalidated = readers.submit(() -> nextStreamEvent(reconnect));
                    expect(200, sendIntercept(client, reroute.replace("合成改址", "合成改址二号"),
                            "sse-after-role-change", true));
                    assertNull(invalidated.get(5, TimeUnit.SECONDS));
                    expect(401, holder.get(path));
                } finally {
                    jdbc.sql("""
                            UPDATE employee_account SET role_code='NETWORK_COURIER', worker_id=:worker
                            WHERE login_name='courier-chen-acc'
                            """).param("worker", worker).update();
                }
            }
            try (var loggedOut = login(port, "courier-chen-acc"); var stream = interceptStream(client, loggedOut)) {
                expect(204, loggedOut.post("/auth/logout", null, loggedOut.csrf()));
                var invalidated = readers.submit(() -> nextStreamEvent(stream));
                expect(200, sendIntercept(client, reroute.replace("合成改址", "合成改址三号"), "sse-after-logout", true));
                assertNull(invalidated.get(5, TimeUnit.SECONDS));
                expect(401, loggedOut.get(path));
            }
            try (var reauthenticated = login(port, "courier-chen-acc")) {
                expect(200, reauthenticated.post("/staff/delivery-trips/" + trip + "/load-returns",
                        Map.of("waybillNo", waybill), reauthenticated.csrf(), "sse-load-return"));
                try (var reconnect = interceptStream(client, reauthenticated)) {
                    assertTrue(expect(200, reauthenticated.get(path)).isEmpty());
                }
            }
        } finally {
            closeOpenTrips();
        }
    }

    private BufferedReader interceptStream(HttpClient client, AuthHttpClient employee) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + "/api/v1/staff/me/intercept-events"))
                .timeout(Duration.ofSeconds(5)).header("Accept", "text/event-stream")
                .header("Cookie", "JSESSIONID=" + employee.sessionId()).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200) {
            try (var body = response.body()) {
                assertEquals(200, response.statusCode(), new String(body.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8)) {
            @Override
            public void close() throws IOException {
                response.body().close();
            }
        };
    }

    private static String nextStreamEvent(BufferedReader stream) throws IOException {
        for (String line; (line = stream.readLine()) != null;) {
            if (line.startsWith("event:")) return line;
        }
        return null;
    }

    private static String interceptBody(String waybill, String kind) {
        return """
                {"waybillNo":"%s","kind":"%s"}
                """.formatted(waybill, kind);
    }

    private HttpResponse<String> sendIntercept(HttpClient client, String body, String key, boolean valid)
            throws Exception {
        return sendIntercept(port, client, body, key, valid);
    }

    static HttpResponse<String> sendIntercept(int port, HttpClient client, String body, String key, boolean valid)
            throws Exception {
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("Test-Webhook-Secret".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = valid ? HexFormat.of().formatHex(mac.doFinal(((key == null ? "" : key) + "\n" + body)
                .getBytes(StandardCharsets.UTF_8))) : "0".repeat(64);
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/integrations/ecommerce/intercepts"))
                .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                .header("X-Webhook-Signature", signature).POST(HttpRequest.BodyPublishers.ofString(body));
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void revokesAllUncollectedAuthorizationsAndReplaysTheResult() throws Exception {
        String first = "000726050801";
        String second = "000726050802";
        var release = releaseForRevocation(first, second);
        String path = PLANS + "/" + release.path("planId").asText() + "/revocations";
        var input = Map.of("expectedVersion", release.path("planVersion").asText());
        try (var dispatcher = login(port, "dispatcher-zhou"); var chen = login(port, "courier-chen-acc");
             var operator = login(port, "operator-xu"); var foreign = login(port, "dispatcher-other")) {
            expect(403, operator.post(path, input, operator.csrf(), "revoke-role"));
            expect(404, foreign.post(path, input, foreign.csrf(), "revoke-unit"));
            expect(409, dispatcher.post(path, Map.of("expectedVersion", "0"), dispatcher.csrf(), "revoke-stale"));
            expect(409, dispatcher.post(receiptVoidPath(first), receiptVoidInput(first), dispatcher.csrf(), "void-active"));
            assertTrue(expect(200, chen.get(PICKUP_ITEMS)).path("items").findValues("waybillNo")
                    .stream().map(JsonNode::asText).toList().contains(first));

            var result = expect(200, dispatcher.post(path, input, dispatcher.csrf(), "revoke-open"));
            assertEquals(2, result.path("revokedCount").asInt());
            assertEquals(result, expect(200, dispatcher.post(path, input, dispatcher.csrf(), "revoke-open")));
            assertEquals("IDEMPOTENCY_KEY_REUSED", expect(409, dispatcher.post(path, Map.of("expectedVersion", "0"),
                    dispatcher.csrf(), "revoke-open")).path("code").asText());
            assertEquals("REVOKED", planStatus(release));
            var pending = expect(200, chen.get(PICKUP_ITEMS)).path("items").findValues("waybillNo")
                    .stream().map(JsonNode::asText).toList();
            assertFalse(pending.contains(first));
            assertFalse(pending.contains(second));
            expect(403, chen.post(PICKUPS, Map.of("waybillNo", first, "expectedAuthorizationVersion", "0"),
                    chen.csrf(), "revoke-scan"));
            assertEquals(List.of("REVOKED", "REVOKED"), releaseAuthorizationStatuses(release));
            assertEquals(2, jdbc.sql("""
                    SELECT COUNT(*) FROM parcel_event
                    WHERE event_type = 'HOME_PICKUP_REVOKED' AND details->>'$.releaseId' = :release
                    """).param("release", release.path("releaseId").asText()).query(Integer.class).single());
            expect(200, dispatcher.post(receiptVoidPath(first), receiptVoidInput(first), dispatcher.csrf(), "void-revoked"));
            String batch = jdbc.sql("SELECT inbound_batch_id FROM delivery_plan WHERE id = :plan")
                    .param("plan", release.path("planId").asText()).query(String.class).single();
            var plan = expect(201, dispatcher.post(PLANS, Map.of("batchId", batch, "shiftId", jianganShiftId,
                    "at", BeijingTime.fromDatabase(BeijingTime.now()).toString()), dispatcher.csrf()));
            var item = plan.path("groups").get(0).path("items").get(0);
            String newPlanPath = PLANS + "/" + plan.path("id").asText();
            var next = expect(200, dispatcher.post(newPlanPath + "/releases",
                    Map.of("expectedVersion", plan.path("version").asText(), "items", List.of(Map.of(
                            "parcelId", item.path("parcelId").asText(),
                            "expectedParcelVersion", item.path("parcelVersion").asText()))),
                    dispatcher.csrf(), "release-after-revocation"));
            assertEquals(second, next.path("items").get(0).path("waybillNo").asText());
            assertEquals("AUTHORIZATION_VERSION_CONFLICT", expect(409, chen.post(PICKUPS,
                    Map.of("waybillNo", second, "expectedAuthorizationVersion", "0"),
                    chen.csrf(), "revoke-old-scan")).path("code").asText());
            expect(200, dispatcher.post(newPlanPath + "/revocations", Map.of("expectedVersion", next.path("planVersion").asText()),
                    dispatcher.csrf(), "revoke-released-again"));
        }
    }

    @Test
    void revocationAndPickupSerializeInBothOrders() throws Exception {
        for (boolean pickupFirst : List.of(false, true)) {
            String first = pickupFirst ? "000726050813" : "000726050811";
            String second = pickupFirst ? "000726050814" : "000726050812";
            var release = releaseForRevocation(first, second);
            String path = PLANS + "/" + release.path("planId").asText() + "/revocations";
            long parcel = Long.parseLong(release.path("items").get(1).path("parcelId").asText());
            try (var dispatcher = login(port, "dispatcher-zhou"); var chen = login(port, "courier-chen-acc");
                 var pool = Executors.newVirtualThreadPerTaskExecutor(); Connection gate = dataSource.getConnection()) {
                var dispatchCsrf = dispatcher.csrf();
                var courierCsrf = chen.csrf();
                var revokeInput = Map.of("expectedVersion", release.path("planVersion").asText());
                var pickupInput = Map.of("waybillNo", second, "expectedAuthorizationVersion", "0");
                Callable<HttpResponse<String>> revoke =
                        () -> dispatcher.post(path, revokeInput, dispatchCsrf, "race-plan-" + first);
                Callable<HttpResponse<String>> pickup =
                        () -> chen.post(PICKUPS, pickupInput, courierCsrf, "race-pickup-" + second);
                gate.setAutoCommit(false);
                var leading = pickupFirst ? pickup : revoke;
                var trailing = pickupFirst ? revoke : pickup;
                Future<HttpResponse<String>> lead;
                Future<HttpResponse<String>> follow;
                try {
                    try (var stmt = gate.prepareStatement("SELECT version FROM parcel_authorization WHERE parcel_id = ? FOR UPDATE")) {
                        stmt.setLong(1, parcel);
                        try (var rs = stmt.executeQuery()) {
                            assertTrue(rs.next());
                        }
                    }
                    lead = pool.submit(leading);
                    waitForParcelLockedBefore(parcel, BeijingTime.now().plusSeconds(5));
                    follow = pool.submit(trailing);
                    waitForConcurrentParcelQuery(pickupFirst
                            ? "SELECT id FROM parcel WHERE id = " + parcel : "waybill_no = '" + second + "'");
                } finally {
                    gate.rollback();
                }
                var leader = expect(pickupFirst ? 201 : 200, lead.get(15, TimeUnit.SECONDS));
                expect(pickupFirst ? 409 : 403, follow.get(15, TimeUnit.SECONDS));
                assertEquals(pickupFirst ? "DRAFT" : "REVOKED", planStatus(release));
                assertEquals(pickupFirst ? List.of("ACTIVE", "USED") : List.of("REVOKED", "REVOKED"),
                        releaseAuthorizationStatuses(release));
                if (pickupFirst) {
                    expect(409, dispatcher.post(receiptVoidPath(second), receiptVoidInput(second), dispatchCsrf, "void-taken"));
                    String trip = leader.path("tripId").asText();
                    expect(200, chen.post("/staff/delivery-trips/" + trip + "/load-returns",
                            Map.of("waybillNo", second), courierCsrf, "revoke-race-load-return"));
                    expect(200, dispatcher.post(path, revokeInput, dispatchCsrf, "race-plan-" + first));
                    expect(409, dispatcher.post(receiptVoidPath(second), receiptVoidInput(second), dispatchCsrf, "void-handed-over"));
                    assertEquals(1, jdbc.sql("""
                            SELECT COUNT(*) FROM inbound_receipt r JOIN sort_credit c ON c.receipt_id = r.id
                            JOIN parcel p ON p.id = r.parcel_id
                            WHERE p.waybill_no = :waybill AND r.voided_at IS NULL AND c.void_event_id IS NULL
                            """).param("waybill", second).query(Integer.class).single());
                }
            } finally {
                closeOpenTrips();
            }
        }
    }

    private void waitForConcurrentParcelQuery(String queryPart) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (System.nanoTime() < deadline) {
            var blocked = jdbc.sql("SHOW FULL PROCESSLIST").query((row, index) -> {
                String query = row.getString("Info");
                return query != null && query.contains(queryPart) && query.contains("FOR UPDATE");
            }).list();
            if (blocked.contains(true)) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Concurrent HTTP request did not reach the parcel lock");
    }

    private String receiptVoidPath(String waybill) {
        String receipt = jdbc.sql("""
                SELECT r.id FROM inbound_receipt r JOIN parcel p ON p.id = r.active_parcel_id
                WHERE p.waybill_no = :waybill
                """).param("waybill", waybill).query(String.class).single();
        return "/staff/inbound-receipts/" + receipt + "/voids";
    }

    private Map<String, String> receiptVoidInput(String waybill) {
        String version = jdbc.sql("SELECT version FROM parcel WHERE waybill_no = :waybill")
                .param("waybill", waybill).query(String.class).single();
        return Map.of("reason", "误录运单号", "expectedVersion", version);
    }

    private JsonNode releaseForRevocation(String first, String second) throws Exception {
        return releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId,
                List.of(first, second).stream().map(waybill -> Map.of("waybillNo", waybill,
                        "street", "江岸配送街", "community", "东区直派小区")).toList());
    }

    private String planStatus(JsonNode release) {
        return jdbc.sql("SELECT status FROM delivery_plan WHERE id = :id")
                .param("id", release.path("planId").asText()).query(String.class).single();
    }

    private List<String> releaseAuthorizationStatuses(JsonNode release) {
        return jdbc.sql("SELECT status FROM parcel_authorization WHERE release_id = :release ORDER BY parcel_id")
                .param("release", release.path("releaseId").asText()).query(String.class).list();
    }

    @Test
    void listsPendingAuthorizationsWithoutCreatingTripAndOpensTripOnFirstScan() throws Exception {
        var released = releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId,
                List.of(
                        Map.of("waybillNo", "000726050001", "street", "江岸配送街", "community", "东区直派小区"),
                        Map.of("waybillNo", "000726050002", "street", "江岸配送街", "community", "东区直派小区"),
                        Map.of("waybillNo", "000726050003", "street", "江岸配送街", "community", "东区直派小区"),
                        Map.of("waybillNo", "000726050004", "street", "江岸配送街", "community", "西区直派小区")
                ));
        assertEquals(4, released.path("items").size());

        try (var chen = login(port, "courier-chen-acc"); var liu = login(port, "courier-liu-acc")) {
            long tripsBefore = count("delivery_trip");
            var chenList = expect(200, chen.get(PICKUP_ITEMS));
            var liuList = expect(200, liu.get(PICKUP_ITEMS));
            var chenTripBefore = expect(200, chen.get(CURRENT_TRIP));

            assertEquals(tripsBefore, count("delivery_trip"));
            assertTrue(chenTripBefore.path("trip").isNull());
            assertEquals(List.of("000726050001", "000726050002", "000726050003"),
                    chenList.path("items").findValues("waybillNo").stream().map(JsonNode::asText).toList());
            assertEquals(3, chenList.path("total").asInt());
            var firstItem = chenList.path("items").get(0);
            assertEquals("东片区", firstItem.path("area").path("name").asText());
            assertEquals("0", firstItem.path("authorizationVersion").asText());
            assertEquals("HOME", firstItem.path("deliveryMethod").asText());
            assertTrue(firstItem.path("validUntil").asText().endsWith("+08:00"));
            assertEquals(List.of("000726050004"),
                    liuList.path("items").findValues("waybillNo").stream().map(JsonNode::asText).toList());

            // Parcel custody has not changed before actual scan.
            assertEquals("NETWORK", jdbc.sql("SELECT holder_kind FROM parcel WHERE waybill_no = '000726050001'")
                    .query(String.class).single());
            assertEquals("IN_STATION", jdbc.sql("SELECT stage FROM parcel WHERE waybill_no = '000726050001'")
                    .query(String.class).single());

            // First successful scan opens the trip and transfers custody in one transaction.
            var firstResponse = chen.post(PICKUPS,
                    Map.of("waybillNo", "000726050001", "expectedAuthorizationVersion", "0"),
                    chen.csrf(), "pickup-first-0001");
            var firstPickup = expect(201, firstResponse);
            assertEquals("/api/v1" + CURRENT_TRIP, firstResponse.headers().firstValue("Location").orElseThrow());
            assertEquals("PICKED_UP", firstPickup.path("status").asText());
            assertTrue(firstPickup.path("tripCreated").asBoolean());
            assertEquals("000726050001", firstPickup.path("waybillNo").asText());
            assertEquals(1, firstPickup.path("pickedUpCount").asInt());
            assertTrue(firstPickup.path("pickedUpAt").asText().endsWith("+08:00"));
            String tripId = firstPickup.path("tripId").asText();
            String eventId = firstPickup.path("receivedEventId").asText();

            // Verify persisted MySQL facts in Beijing time.
            var pickedAt = OffsetDateTime.parse(firstPickup.path("pickedUpAt").asText());
            assertEquals(ZoneOffset.ofHours(8), pickedAt.getOffset());
            var persisted = jdbc.sql("""
                    SELECT p.stage, p.holder_kind, p.holder_unit_id, p.holder_worker_id,
                           a.status AS auth_status, a.version AS auth_version,
                           t.status AS trip_status, t.opened_at,
                           e.event_type, e.occurred_at, e.actor_employee_id,
                           h.from_kind, h.from_unit_id, h.to_kind, h.to_worker_id
                    FROM parcel p
                    JOIN parcel_authorization a ON a.parcel_id = p.id
                    JOIN trip_parcel tp ON tp.active_parcel_id = p.id
                    JOIN delivery_trip t ON t.id = tp.trip_id
                    JOIN parcel_event e ON e.id = tp.received_event_id
                    JOIN custody_handover h ON h.event_id = e.id
                    WHERE p.waybill_no = '000726050001'
                    """).query().singleRow();
            assertEquals("OUT_FOR_DELIVERY", persisted.get("stage"));
            assertEquals("WORKER", persisted.get("holder_kind"));
            assertNull(persisted.get("holder_unit_id"));
            assertEquals(Long.valueOf(firstPickup.path("workerId").asText()), persisted.get("holder_worker_id"));
            assertEquals("USED", persisted.get("auth_status"));
            assertEquals(1L, persisted.get("auth_version"));
            assertEquals("OPEN", persisted.get("trip_status"));
            assertEquals(pickedAt.toLocalDateTime(), persisted.get("opened_at"));
            assertEquals("COURIER_PICKED_UP", persisted.get("event_type"));
            assertEquals(pickedAt.toLocalDateTime(), persisted.get("occurred_at"));
            assertEquals(Long.valueOf(firstPickup.path("pickedUpBy").asText()), persisted.get("actor_employee_id"));
            assertEquals("NETWORK", persisted.get("from_kind"));
            assertEquals(Long.valueOf(firstPickup.path("originUnitId").asText()), persisted.get("from_unit_id"));
            assertEquals("WORKER", persisted.get("to_kind"));
            assertEquals(Long.valueOf(firstPickup.path("workerId").asText()), persisted.get("to_worker_id"));

            // Second scan joins the same trip.
            var secondPickup = expect(201, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726050002", "expectedAuthorizationVersion", "0"),
                    chen.csrf(), "pickup-second-0002"));
            assertEquals("PICKED_UP", secondPickup.path("status").asText());
            assertFalse(secondPickup.path("tripCreated").asBoolean());
            assertEquals(tripId, secondPickup.path("tripId").asText());
            assertEquals(2, secondPickup.path("pickedUpCount").asInt());

            // Pending list shrinks; current trip reflects both parcels.
            var remaining = expect(200, chen.get(PICKUP_ITEMS));
            assertEquals(List.of("000726050003"),
                    remaining.path("items").findValues("waybillNo").stream().map(JsonNode::asText).toList());
            var trip = expect(200, chen.get(CURRENT_TRIP)).path("trip");
            assertEquals(tripId, trip.path("tripId").asText());
            assertEquals("OPEN", trip.path("status").asText());
            assertEquals(2, trip.path("pickedUpCount").asInt());
            assertEquals(List.of("000726050001", "000726050002"),
                    trip.path("items").findValues("waybillNo").stream().map(JsonNode::asText).toList());
            assertEquals(eventId, trip.path("items").get(0).path("receivedEventId").asText());
        } finally {
            closeOpenTrips();
        }
    }

    @Test
    void replaysSameKeyHandlesTimeoutReceiptLookupAndDeduplicatesDifferentKeyRescan() throws Exception {
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, List.of(
                Map.of("waybillNo", "000726050011", "street", "江岸配送街", "community", "东区直派小区"),
                Map.of("waybillNo", "000726050012", "street", "江岸配送街", "community", "东区直派小区")
        ));

        try (var chen = login(port, "courier-chen-acc"); var liu = login(port, "courier-liu-acc")) {
            var csrf = chen.csrf();
            var before = pickupCounts();
            timeout.reset();
            assertThrows(HttpTimeoutException.class, () -> chen.post(PICKUPS,
                    Map.of("waybillNo", "000726050011", "expectedAuthorizationVersion", "0"),
                    csrf, HoldPickupResponse.KEY, Duration.ofMillis(300)));
            assertTrue(timeout.committed.await(5, TimeUnit.SECONDS));
            timeout.release.countDown();

            // Operation receipt lookup returns committed result for the actor only.
            var op = expect(200, chen.get(RECEIPT_OP + HoldPickupResponse.KEY));
            assertEquals(201, op.path("status").asInt());
            assertEquals("PICKED_UP", op.path("result").path("status").asText());
            assertEquals("000726050011", op.path("result").path("waybillNo").asText());
            assertEquals("OPERATION_NOT_FOUND",
                    expect(404, liu.get(RECEIPT_OP + HoldPickupResponse.KEY)).path("code").asText());

            // Exact replay with same key & same payload returns original 201 result without extra writes.
            var replay = expect(201, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726050011", "expectedAuthorizationVersion", "0"),
                    csrf, HoldPickupResponse.KEY));
            assertEquals(op.path("result"), replay);

            // Reusing the same key with different payload is rejected with 409 IDEMPOTENCY_KEY_REUSED.
            assertEquals("IDEMPOTENCY_KEY_REUSED", expect(409, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726050012", "expectedAuthorizationVersion", "0"),
                    csrf, HoldPickupResponse.KEY)).path("code").asText());
            assertEquals("IDEMPOTENCY_KEY_REUSED", expect(409, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726050011", "expectedAuthorizationVersion", "1"),
                    csrf, HoldPickupResponse.KEY)).path("code").asText());

            // Different-key re-scan of already picked-up parcel returns 200 ALREADY_PICKED_UP without recounting.
            var rescan1 = expect(200, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726050011", "expectedAuthorizationVersion", "0"),
                    csrf, "rescan-diff-key-1"));
            assertEquals("ALREADY_PICKED_UP", rescan1.path("status").asText());
            assertFalse(rescan1.path("tripCreated").asBoolean());
            assertEquals(replay.path("tripId"), rescan1.path("tripId"));
            assertEquals(replay.path("receivedEventId"), rescan1.path("receivedEventId"));
            assertEquals(1, rescan1.path("pickedUpCount").asInt());

            var rescan2 = expect(200, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726050011"),
                    csrf, "rescan-diff-key-2"));
            assertEquals("ALREADY_PICKED_UP", rescan2.path("status").asText());
            assertEquals(1, rescan2.path("pickedUpCount").asInt());
            assertEquals(rescan2, expect(200, chen.get(RECEIPT_OP + "rescan-diff-key-2")).path("result"));

            // Verify exactly 1 trip, 1 trip_parcel, 1 COURIER_PICKED_UP event, 1 custody_handover.
            assertPickupDelta(before, 1, 1, 1, 1);
        } finally {
            closeOpenTrips();
        }
    }

    @Test
    void rejectsUnauthorizedForeignTransferExpiredStaleAndNonCourierWithoutWritingBusinessFacts() throws Exception {
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, List.of(
                Map.of("waybillNo", "000726050021", "street", "江岸配送街", "community", "东区直派小区"), // stale version
                Map.of("waybillNo", "000726050022", "street", "江岸配送街", "community", "东区直派小区"), // revoked
                Map.of("waybillNo", "000726050023", "street", "江岸配送街", "community", "东区直派小区"), // expired
                Map.of("waybillNo", "000726050024", "street", "江岸配送街", "community", "东区直派小区"), // transfer kind
                Map.of("waybillNo", "000726050025", "street", "江岸配送街", "community", "西区直派小区")  // colleague Liu
        ));
        releaseParcels("OTHER-DEMO", "dispatcher-other", "operator-other", otherShiftId, List.of(
                Map.of("waybillNo", "000726050026", "street", "对照配送街", "community", "外站直派小区")  // foreign station
        ));

        // Mutate isolated test fixtures for stale version, revoked, transfer kind.
        // 000726050023 has a past valid_until, which under daily capacity no longer blocks same-day pickup.
        jdbc.sql("UPDATE parcel_authorization a JOIN parcel p ON p.id = a.parcel_id SET a.version = 2 WHERE p.waybill_no = '000726050021'").update();
        jdbc.sql("UPDATE parcel_authorization a JOIN parcel p ON p.id = a.parcel_id SET a.status = 'REVOKED' WHERE p.waybill_no = '000726050022'").update();
        jdbc.sql("UPDATE parcel_authorization a JOIN parcel p ON p.id = a.parcel_id SET a.valid_until = :past WHERE p.waybill_no = '000726050023'")
                .param("past", BeijingTime.now().minusMinutes(5)).update();
        jdbc.sql("""
                INSERT INTO transfer_batch (network_id, target_unit_id, driver_id, batch_no, status, published_by, published_at)
                SELECT dispatcher.unit_id, station.id, driver.worker_id, 'COURIER-KIND-FIXTURE', 'PUBLISHED', dispatcher.id, :at
                FROM employee_account dispatcher
                JOIN org_unit station ON station.parent_id = dispatcher.unit_id AND station.code = 'PICKUP-DEMO-A'
                JOIN employee_account driver ON driver.unit_id = dispatcher.unit_id AND driver.login_name = 'driver-jiangan'
                WHERE dispatcher.login_name = 'dispatcher-zhou'
                """).param("at", BeijingTime.now()).update();
        jdbc.sql("""
                INSERT INTO transfer_item (batch_id, parcel_id)
                SELECT b.id, p.id FROM transfer_batch b JOIN parcel p ON p.network_id = b.network_id
                WHERE b.batch_no = 'COURIER-KIND-FIXTURE' AND p.waybill_no = '000726050024'
                """).update();
        // Keep Chen's worker ID so the denial specifically exercises the authorization kind guard.
        jdbc.sql("""
                UPDATE parcel_authorization a JOIN transfer_item i ON i.parcel_id = a.parcel_id
                JOIN transfer_batch b ON b.id = i.batch_id
                SET a.kind = 'STATION_TRANSFER', a.shift_id = NULL, a.release_id = NULL, a.valid_until = NULL,
                    a.target_unit_id = b.target_unit_id, a.transfer_item_id = i.id
                WHERE b.batch_no = 'COURIER-KIND-FIXTURE'
                """).update();

        try (var chen = login(port, "courier-chen-acc"); var liu = login(port, "courier-liu-acc");
             var wang = login(port, "courier-wang-acc"); var dispatcher = login(port, "dispatcher-zhou");
             var operator = login(port, "operator-xu"); var leader = login(port, "station-leader-a");
             var driver = login(port, "driver-jiangan")) {

            // Non-courier roles rejected with 403 on all endpoints.
            for (var nonCourier : List.of(dispatcher, operator, leader, driver)) {
                expect(403, nonCourier.get(PICKUP_ITEMS));
                expect(403, nonCourier.get(CURRENT_TRIP));
                expect(403, nonCourier.post(PICKUPS, Map.of("waybillNo", "000726050021"), nonCourier.csrf(), "non-courier"));
                expect(403, nonCourier.get(RECEIPT_OP + "non-courier"));
            }

            // Missing CSRF rejected with 403 CSRF_INVALID.
            assertEquals("CSRF_INVALID",
                    expect(403, chen.post(PICKUPS, Map.of("waybillNo", "000726050021"), null, "no-csrf")).path("code").asText());

            // Malformed inputs rejected with 400 INVALID_REQUEST.
            expect(400, chen.post(PICKUPS, Map.of("waybillNo", "000726050021"), chen.csrf())); // missing key
            expect(400, chen.post(PICKUPS, Map.of("waybillNo", 726050021), chen.csrf(), "num-waybill"));
            expect(400, chen.post(PICKUPS, Map.of("waybillNo", "   "), chen.csrf(), "blank-waybill"));
            expect(400, chen.post(PICKUPS, Map.of("waybillNo", "000726050021", "expectedAuthorizationVersion", 0),
                    chen.csrf(), "num-version"));
            expect(400, chen.get(PICKUP_ITEMS + "?page=0"));
            expect(400, chen.get(PICKUP_ITEMS + "?pageSize=101"));

            // Pending list includes active direct-delivery authorizations for self (including past shift-hour valid_until on same day).
            var chenPending = expect(200, chen.get(PICKUP_ITEMS)).path("items");
            assertEquals(List.of("000726050021", "000726050023"),
                    chenPending.findValues("waybillNo").stream().map(JsonNode::asText).toList());
            assertEquals("2", chenPending.get(0).path("authorizationVersion").asText());

            var before = pickupCounts();
            var parcelsBefore = parcelCustodySnapshot("00072605002%");

            // Non-leaking unified 403 PICKUP_NOT_AUTHORIZED for unknown, colleague, foreign, transfer, revoked.
            var unknownErr = expect(403, chen.post(PICKUPS, Map.of("waybillNo", "000999999999"), chen.csrf(), "rej-unknown"));
            var colleagueErr = expect(403, chen.post(PICKUPS, Map.of("waybillNo", "000726050025"), chen.csrf(), "rej-colleague"));
            var foreignErr = expect(403, chen.post(PICKUPS, Map.of("waybillNo", "000726050026"), chen.csrf(), "rej-foreign"));
            var foreignToLocalErr = expect(403, wang.post(PICKUPS, Map.of("waybillNo", "000726050021"), wang.csrf(), "rej-foreign-local"));
            var transferErr = expect(403, chen.post(PICKUPS, Map.of("waybillNo", "000726050024"), chen.csrf(), "rej-transfer"));
            var revokedErr = expect(403, chen.post(PICKUPS, Map.of("waybillNo", "000726050022"), chen.csrf(), "rej-revoked"));
            for (var err : List.of(unknownErr, colleagueErr, foreignErr, foreignToLocalErr, transferErr, revokedErr)) {
                assertEquals("PICKUP_NOT_AUTHORIZED", err.path("code").asText());
                assertEquals(unknownErr.path("detail").asText(), err.path("detail").asText());
            }

            // Stale version rejected with 409 AUTHORIZATION_VERSION_CONFLICT.
            assertEquals("AUTHORIZATION_VERSION_CONFLICT", expect(409, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726050021", "expectedAuthorizationVersion", "0"),
                    chen.csrf(), "rej-stale")).path("code").asText());

            // Unscheduled today rejected with 409 PICKUP_AUTHORIZATION_EXPIRED.
            jdbc.sql("UPDATE duty_shift SET service_date = :yesterday WHERE id = :shift")
                    .param("yesterday", BeijingTime.today().minusDays(1)).param("shift", jianganShiftId).update();
            try {
                assertEquals("PICKUP_AUTHORIZATION_EXPIRED", expect(409, chen.post(PICKUPS,
                        Map.of("waybillNo", "000726050023", "expectedAuthorizationVersion", "0"),
                        chen.csrf(), "rej-unscheduled")).path("code").asText());
            } finally {
                jdbc.sql("UPDATE duty_shift SET service_date = :today WHERE id = :shift")
                        .param("today", BeijingTime.today()).param("shift", jianganShiftId).update();
            }

            // Courier on leave rejected with 409 PICKUP_AUTHORIZATION_EXPIRED and sees empty pending list.
            jdbc.sql("""
                    UPDATE shift_member m JOIN worker_profile w ON w.id = m.worker_id
                    SET m.duty_status = 'ON_LEAVE'
                    WHERE m.shift_id = :shift AND w.worker_no = 'courier-chen'
                    """).param("shift", jianganShiftId).update();
            try {
                assertEquals(0, expect(200, chen.get(PICKUP_ITEMS)).path("total").asInt());
                assertEquals("PICKUP_AUTHORIZATION_EXPIRED", expect(409, chen.post(PICKUPS,
                        Map.of("waybillNo", "000726050021", "expectedAuthorizationVersion", "2"),
                        chen.csrf(), "rej-on-leave")).path("code").asText());
            } finally {
                jdbc.sql("""
                        UPDATE shift_member m JOIN worker_profile w ON w.id = m.worker_id
                        SET m.duty_status = 'ON_DUTY'
                        WHERE m.shift_id = :shift AND w.worker_no = 'courier-chen'
                        """).param("shift", jianganShiftId).update();
            }

            // Zero business facts written on any rejection.
            assertPickupDelta(before, 0, 0, 0, 0);
            assertEquals(parcelsBefore, parcelCustodySnapshot("00072605002%"));
            expect(404, chen.get(RECEIPT_OP + "rej-stale"));
            expect(404, chen.get(RECEIPT_OP + "rej-colleague"));

            // Inactive worker profile is rejected with 403 FORBIDDEN without DB writes.
            jdbc.sql("UPDATE worker_profile SET active = FALSE WHERE worker_no = 'courier-chen'").update();
            try {
                expect(403, chen.get(PICKUP_ITEMS));
                expect(403, chen.get(CURRENT_TRIP));
                expect(403, chen.post(PICKUPS, Map.of("waybillNo", "000726050021", "expectedAuthorizationVersion", "2"),
                        chen.csrf(), "rej-inactive-worker"));
            } finally {
                jdbc.sql("UPDATE worker_profile SET active = TRUE WHERE worker_no = 'courier-chen'").update();
            }

            // Once Liu picks up 000726050025, Chen scanning it still gets the identical non-leaking 403.
            expect(201, liu.post(PICKUPS, Map.of("waybillNo", "000726050025", "expectedAuthorizationVersion", "0"),
                    liu.csrf(), "liu-picks-0025"));
            var heldByOtherErr = expect(403, chen.post(PICKUPS, Map.of("waybillNo", "000726050025"),
                    chen.csrf(), "rej-held-by-colleague"));
            assertEquals(unknownErr.path("code").asText(), heldByOtherErr.path("code").asText());
            assertEquals(unknownErr.path("detail").asText(), heldByOtherErr.path("detail").asText());
        } finally {
            closeOpenTrips();
        }
    }

    @Test
    void handlesConcurrentSameParcelAndFirstTripCreationWithoutDuplicateCounts() throws Exception {
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, List.of(
                Map.of("waybillNo", "000726050031", "street", "江岸配送街", "community", "东区直派小区"),
                Map.of("waybillNo", "000726050032", "street", "江岸配送街", "community", "东区直派小区")
        ));

        long parcel1 = jdbc.sql("SELECT id FROM parcel WHERE waybill_no = '000726050031'").query(Long.class).single();
        long parcel2 = jdbc.sql("SELECT id FROM parcel WHERE waybill_no = '000726050032'").query(Long.class).single();
        long chenWorkerId = jdbc.sql("""
                SELECT w.id FROM worker_profile w JOIN org_unit u ON u.id = w.unit_id
                WHERE u.code = 'JIANGAN-DEMO' AND w.worker_no = 'courier-chen'
                """).query(Long.class).single();

        try (var sessionA = login(port, "courier-chen-acc"); var sessionB = login(port, "courier-chen-acc");
             var pool = Executors.newVirtualThreadPerTaskExecutor();
             Connection gateConn = dataSource.getConnection()) {
            var before = pickupCounts();
            var csrfA = sessionA.csrf();
            var csrfB = sessionB.csrf();

            // Hold worker_profile FOR UPDATE so BOTH requests pass parcel lock with zero open trips
            // and simultaneously race into the first-trip opening path when released.
            gateConn.setAutoCommit(false);
            try (var lockWorker = gateConn.prepareStatement("SELECT id FROM worker_profile WHERE id = ? FOR UPDATE")) {
                lockWorker.setLong(1, chenWorkerId);
                try (var rs = lockWorker.executeQuery()) {
                    assertTrue(rs.next());
                }
            }
            var f1 = pool.submit(() -> sessionA.post(PICKUPS,
                    Map.of("waybillNo", "000726050031", "expectedAuthorizationVersion", "0"),
                    csrfA, "conc-first-a"));
            var f2 = pool.submit(() -> sessionB.post(PICKUPS,
                    Map.of("waybillNo", "000726050032", "expectedAuthorizationVersion", "0"),
                    csrfB, "conc-first-b"));
            LocalDateTime gateDeadline = BeijingTime.now().plusSeconds(5);
            waitForParcelLockedBefore(parcel1, gateDeadline);
            waitForParcelLockedBefore(parcel2, gateDeadline);
            assertEquals(before.get(0), count("delivery_trip"));
            gateConn.commit();

            var r1 = expect(201, f1.get(20, TimeUnit.SECONDS));
            var r2 = expect(201, f2.get(20, TimeUnit.SECONDS));
            assertEquals(r1.path("tripId").asText(), r2.path("tripId").asText());
            assertEquals(List.of(false, true),
                    List.of(r1.path("tripCreated").asBoolean(), r2.path("tripCreated").asBoolean()).stream().sorted().toList());
            assertEquals(List.of(1, 2),
                    List.of(r1.path("pickedUpCount").asInt(), r2.path("pickedUpCount").asInt()).stream().sorted().toList());
            assertPickupDelta(before, 1, 2, 2, 2);

            // Concurrent different-key scans of the SAME parcel (000726050031 already picked up, or fresh 000726050033).
            releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, List.of(
                    Map.of("waybillNo", "000726050033", "street", "江岸配送街", "community", "东区直派小区")
            ));
            var startSame = new CountDownLatch(1);
            var s1 = pool.submit(() -> {
                startSame.await();
                return sessionA.post(PICKUPS, Map.of("waybillNo", "000726050033", "expectedAuthorizationVersion", "0"),
                        csrfA, "conc-same-a");
            });
            var s2 = pool.submit(() -> {
                startSame.await();
                return sessionB.post(PICKUPS, Map.of("waybillNo", "000726050033", "expectedAuthorizationVersion", "0"),
                        csrfB, "conc-same-b");
            });
            startSame.countDown();
            var resA = s1.get(20, TimeUnit.SECONDS);
            var resB = s2.get(20, TimeUnit.SECONDS);
            var statuses = List.of(resA.statusCode(), resB.statusCode()).stream().sorted().toList();
            assertEquals(List.of(200, 201), statuses);
            var winner = resA.statusCode() == 201 ? expect(201, resA) : expect(201, resB);
            var dup = resA.statusCode() == 200 ? expect(200, resA) : expect(200, resB);
            assertEquals("PICKED_UP", winner.path("status").asText());
            assertEquals("ALREADY_PICKED_UP", dup.path("status").asText());
            assertEquals(winner.path("receivedEventId"), dup.path("receivedEventId"));
            assertPickupDelta(before, 1, 3, 3, 3);
        } finally {
            closeOpenTrips();
        }
    }

    @Test
    void respectsPostLockAuthorizationReplacementInIsolatedMySqlLockFixture() throws Exception {
        // Isolated MySQL locking fixture simulating an authorization replacement:
        // holds parcel PK FOR UPDATE -> reassigns authorization to Liu & bumps version -> commits while Chen's scan waits.
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, List.of(
                Map.of("waybillNo", "000726050041", "street", "江岸配送街", "community", "东区直派小区")
        ));
        long parcelId = jdbc.sql("SELECT id FROM parcel WHERE waybill_no = '000726050041'").query(Long.class).single();
        long liuWorkerId = jdbc.sql("""
                SELECT w.id FROM worker_profile w JOIN org_unit u ON u.id = w.unit_id
                WHERE u.code = 'JIANGAN-DEMO' AND w.worker_no = 'courier-liu'
                """).query(Long.class).single();

        try (var chen = login(port, "courier-chen-acc"); var liu = login(port, "courier-liu-acc");
             var pool = Executors.newVirtualThreadPerTaskExecutor();
             Connection lockConn = dataSource.getConnection()) {
            var before = pickupCounts();
            lockConn.setAutoCommit(false);
            try (var lockParcel = lockConn.prepareStatement("SELECT version FROM parcel WHERE id = ? FOR UPDATE")) {
                lockParcel.setLong(1, parcelId);
                try (var rs = lockParcel.executeQuery()) {
                    assertTrue(rs.next());
                }
            }
            var csrf = chen.csrf();
            var chenScan = pool.submit(() -> chen.post(PICKUPS,
                    Map.of("waybillNo", "000726050041", "expectedAuthorizationVersion", "0"),
                    csrf, "race-stale-chen"));

            // Give Chen's request time to reach the parcel row lock before committing reassignment to Liu.
            Thread.sleep(300);
            try (var updateAuth = lockConn.prepareStatement(
                    "UPDATE parcel_authorization SET authorized_worker_id = ?, version = version + 1 WHERE parcel_id = ?")) {
                updateAuth.setLong(1, liuWorkerId);
                updateAuth.setLong(2, parcelId);
                assertEquals(1, updateAuth.executeUpdate());
            }
            lockConn.commit();

            // Chen wakes up after lock release, sees Liu now owns authorization, and is rejected without side effects.
            var rejected = expect(403, chenScan.get(15, TimeUnit.SECONDS));
            assertEquals("PICKUP_NOT_AUTHORIZED", rejected.path("code").asText());
            assertPickupDelta(before, 0, 0, 0, 0);
            assertEquals("IN_STATION", jdbc.sql("SELECT stage FROM parcel WHERE id = :id").param("id", parcelId).query(String.class).single());

            // Liu can now pick up with the updated authorization version "1".
            var liuPickup = expect(201, liu.post(PICKUPS,
                    Map.of("waybillNo", "000726050041", "expectedAuthorizationVersion", "1"),
                    liu.csrf(), "race-winner-liu"));
            assertEquals("PICKED_UP", liuPickup.path("status").asText());
            assertPickupDelta(before, 1, 1, 1, 1);

            // Reverse order: Chen's pickup commits first, then competing re-release checks post-lock state and sees OUT_FOR_DELIVERY / USED.
            releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, List.of(
                    Map.of("waybillNo", "000726050042", "street", "江岸配送街", "community", "东区直派小区")
            ));
            long parcel2 = jdbc.sql("SELECT id FROM parcel WHERE waybill_no = '000726050042'").query(Long.class).single();
            long versionBefore = jdbc.sql("SELECT version FROM parcel WHERE id = :id").param("id", parcel2).query(Long.class).single();
            var chenWins = expect(201, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726050042", "expectedAuthorizationVersion", "0"),
                    chen.csrf(), "race-chen-first"));
            assertEquals("PICKED_UP", chenWins.path("status").asText());
            try (var checkLock = lockConn.prepareStatement("""
                    SELECT p.version, p.stage, p.holder_kind, a.status
                    FROM parcel p JOIN parcel_authorization a ON a.parcel_id = p.id
                    WHERE p.id = ? FOR UPDATE
                    """)) {
                checkLock.setLong(1, parcel2);
                try (var rs = checkLock.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(versionBefore + 1, rs.getLong("version"));
                    assertEquals("OUT_FOR_DELIVERY", rs.getString("stage"));
                    assertEquals("WORKER", rs.getString("holder_kind"));
                    assertEquals("USED", rs.getString("status"));
                }
            }
            lockConn.commit();
        } finally {
            closeOpenTrips();
        }
    }

    @Test
    void rejectsWhenBusinessDayCrossesMidnightWhileWaitingForShiftOrTripLockWithoutWritingFacts() throws Exception {
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, List.of(
                Map.of("waybillNo", "000726050061", "street", "江岸配送街", "community", "东区直派小区"),
                Map.of("waybillNo", "000726050062", "street", "江岸配送街", "community", "东区直派小区"),
                Map.of("waybillNo", "000726050063", "street", "江岸配送街", "community", "东区直派小区")
        ));
        long parcel1 = jdbc.sql("SELECT id FROM parcel WHERE waybill_no = '000726050061'").query(Long.class).single();
        long parcel3 = jdbc.sql("SELECT id FROM parcel WHERE waybill_no = '000726050063'").query(Long.class).single();
        LocalDateTime beforeMidnight = BeijingTime.today().atTime(23, 59, 59);

        try (var chen = login(port, "courier-chen-acc");
             var pool = Executors.newVirtualThreadPerTaskExecutor();
             Connection lockConn = dataSource.getConnection()) {
            lockConn.setAutoCommit(false);

            // Case 1: No open trip yet; clock crosses Beijing midnight while waiting on duty_shift FOR SHARE lock.
            BeijingTime.useFixedClock(beforeMidnight);
            var beforeShiftWait = pickupCounts();
            var parcel1Before = parcelCustodySnapshot("000726050061");
            try (var lockShift = lockConn.prepareStatement("SELECT id FROM duty_shift WHERE id = ? FOR UPDATE")) {
                lockShift.setLong(1, Long.parseLong(jianganShiftId));
                try (var rs = lockShift.executeQuery()) {
                    assertTrue(rs.next());
                }
            }
            var csrf1 = chen.csrf();
            var scan1 = pool.submit(() -> chen.post(PICKUPS,
                    Map.of("waybillNo", "000726050061", "expectedAuthorizationVersion", "0"),
                    csrf1, "expire-wait-shift-lock"));
            waitForParcelLockedRealTime(parcel1);
            BeijingTime.useFixedClock(beforeMidnight.plusSeconds(2));
            lockConn.commit();

            assertEquals("PICKUP_AUTHORIZATION_EXPIRED", expect(409, scan1.get(15, TimeUnit.SECONDS)).path("code").asText());
            assertPickupDelta(beforeShiftWait, 0, 0, 0, 0);
            assertEquals(parcel1Before, parcelCustodySnapshot("000726050061"));
            expect(404, chen.get(RECEIPT_OP + "expire-wait-shift-lock"));

            // Case 2: Open trip exists; clock crosses Beijing midnight while waiting on delivery_trip FOR UPDATE lock.
            BeijingTime.useFixedClock(beforeMidnight);
            var opened = expect(201, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726050062", "expectedAuthorizationVersion", "0"),
                    chen.csrf(), "open-trip-for-wait"));
            long tripId = Long.parseLong(opened.path("tripId").asText());
            var beforeTripWait = pickupCounts();
            var parcel3Before = parcelCustodySnapshot("000726050063");
            try (var lockTrip = lockConn.prepareStatement("SELECT id FROM delivery_trip WHERE id = ? FOR UPDATE")) {
                lockTrip.setLong(1, tripId);
                try (var rs = lockTrip.executeQuery()) {
                    assertTrue(rs.next());
                }
            }
            var csrf3 = chen.csrf();
            var scan3 = pool.submit(() -> chen.post(PICKUPS,
                    Map.of("waybillNo", "000726050063", "expectedAuthorizationVersion", "0"),
                    csrf3, "expire-wait-trip-lock"));
            waitForParcelLockedRealTime(parcel3);
            BeijingTime.useFixedClock(beforeMidnight.plusSeconds(2));
            lockConn.commit();

            assertEquals("PICKUP_AUTHORIZATION_EXPIRED", expect(409, scan3.get(15, TimeUnit.SECONDS)).path("code").asText());
            assertPickupDelta(beforeTripWait, 0, 0, 0, 0);
            assertEquals(parcel3Before, parcelCustodySnapshot("000726050063"));
            expect(404, chen.get(RECEIPT_OP + "expire-wait-trip-lock"));
        } finally {
            BeijingTime.resetClock();
            closeOpenTrips();
        }
    }

    private void waitForParcelLockedRealTime(long parcelId) throws Exception {
        long deadlineMs = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadlineMs) {
            try (Connection probe = dataSource.getConnection()) {
                probe.setAutoCommit(false);
                try (var ps = probe.prepareStatement("SELECT id FROM parcel WHERE id = ? FOR UPDATE NOWAIT")) {
                    ps.setLong(1, parcelId);
                    try (var rs = ps.executeQuery()) {
                        rs.next();
                    }
                } finally {
                    probe.rollback();
                }
            } catch (java.sql.SQLException locked) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Parcel " + parcelId + " was not locked within 5s");
    }

    private void waitForParcelLockedBefore(long parcelId, LocalDateTime deadline) throws Exception {
        while (BeijingTime.now().isBefore(deadline.minus(Duration.ofMillis(100)))) {
            try (Connection probe = dataSource.getConnection()) {
                probe.setAutoCommit(false);
                try (var ps = probe.prepareStatement("SELECT id FROM parcel WHERE id = ? FOR UPDATE NOWAIT")) {
                    ps.setLong(1, parcelId);
                    try (var rs = ps.executeQuery()) {
                        rs.next();
                    }
                } finally {
                    probe.rollback();
                }
            } catch (java.sql.SQLException locked) {
                if (locked.getErrorCode() == 3572) {
                    return;
                }
                throw locked;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Pickup transaction did not acquire parcel lock before expiry window");
    }

    private static void sleepUntilPast(LocalDateTime target) throws InterruptedException {
        while (!BeijingTime.now().isAfter(target.plus(Duration.ofMillis(100)))) {
            Thread.sleep(30);
        }
    }

    @Test
    void rollsBackEntirePickupTransactionWhenAnyWriteFails() throws Exception {
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, List.of(
                Map.of("waybillNo", "000726050051", "street", "江岸配送街", "community", "东区直派小区")
        ));
        long parcelId = jdbc.sql("SELECT id FROM parcel WHERE waybill_no = '000726050051'").query(Long.class).single();

        try (var chen = login(port, "courier-chen-acc")) {
            var csrf = chen.csrf();
            var before = pickupCounts();
            long maxEventBefore = jdbc.sql("SELECT COALESCE(MAX(id), 0) FROM parcel_event").query(Long.class).single();
            var constraints = List.of(
                    new String[]{"parcel_event", "event_type <> 'COURIER_PICKED_UP' OR parcel_id <> " + parcelId},
                    new String[]{"custody_handover", "to_kind <> 'WORKER' OR event_id <= " + maxEventBefore},
                    new String[]{"trip_parcel", "parcel_id <> " + parcelId}
            );
            for (var spec : constraints) {
                jdbc.sql("ALTER TABLE " + spec[0] + " ADD CONSTRAINT test_fail_pickup CHECK (" + spec[1] + ")").update();
                try {
                    expect(500, chen.post(PICKUPS,
                            Map.of("waybillNo", "000726050051", "expectedAuthorizationVersion", "0"),
                            csrf, "rollback-pickup-0051"));
                    expect(404, chen.get(RECEIPT_OP + "rollback-pickup-0051"));
                    assertPickupDelta(before, 0, 0, 0, 0);
                    assertEquals("IN_STATION", jdbc.sql("SELECT stage FROM parcel WHERE id = :id").param("id", parcelId).query(String.class).single());
                    assertEquals("ACTIVE", jdbc.sql("SELECT status FROM parcel_authorization WHERE parcel_id = :id").param("id", parcelId).query(String.class).single());
                } finally {
                    jdbc.sql("ALTER TABLE " + spec[0] + " DROP CHECK test_fail_pickup").update();
                }
            }
            // Retry with the same key succeeds after failure is cleared.
            expect(201, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726050051", "expectedAuthorizationVersion", "0"),
                    csrf, "rollback-pickup-0051"));
            assertPickupDelta(before, 1, 1, 1, 1);
        } finally {
            closeOpenTrips();
        }
    }

    private JsonNode releaseParcels(String networkCode, String dispatcherName, String operatorName,
                                    String shiftId, List<Map<String, String>> parcels) throws Exception {
        int id = seq.getAndIncrement();
        try (var dispatcher = login(port, dispatcherName); var operator = login(port, operatorName)) {
            String batchId = expect(201, dispatcher.post(BATCHES, Map.of(
                    "targetNetworkCode", networkCode,
                    "sourceBatchNo", "COURIER-TEST-" + id,
                    "parcels", parcels), dispatcher.csrf())).path("id").asText();
            for (var parcel : parcels) {
                String waybill = parcel.get("waybillNo");
                expect(201, operator.post(BATCHES + "/" + batchId + "/receipts",
                        Map.of("waybillNo", waybill), operator.csrf(), "courier-in-" + id + "-" + waybill));
                DraftPlanHttpTests.confirmHome(jdbc, waybill);
            }
            var now = BeijingTime.fromDatabase(BeijingTime.now()).toString();
            var plan = expect(201, dispatcher.post(PLANS,
                    Map.of("batchId", batchId, "shiftId", shiftId, "at", now), dispatcher.csrf()));
            var selections = new java.util.ArrayList<Map<String, String>>();
            for (var group : plan.path("groups")) {
                for (var item : group.path("items")) {
                    if (!item.path("proposedWorkerId").isNull()) {
                        selections.add(Map.of(
                                "parcelId", item.path("parcelId").asText(),
                                "expectedParcelVersion", item.path("parcelVersion").asText()));
                    }
                }
            }
            return expect(200, dispatcher.post(PLANS + "/" + plan.path("id").asText() + "/releases",
                    Map.of("expectedVersion", "0", "items", selections), dispatcher.csrf(), "courier-rel-" + id));
        }
    }

    @Test
    void calculatesDefaultEtaAfterPickupWithoutManualStopOrder() throws Exception {
        closeOpenTrips();
        var parcels = List.of(
                Map.of("waybillNo", "000726059921", "street", "江岸配送街", "community", "东区直派小区"),
                Map.of("waybillNo", "000726059922", "street", "江岸配送街", "community", "东区直派小区"));
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, parcels);
        try (var courier = login(port, "courier-chen-acc"); var operator = login(port, "operator-xu")) {
            var first = expect(201, courier.post(PICKUPS, Map.of("waybillNo", "000726059921"),
                    courier.csrf(), "eta-default-first"));
            String firstPath = "/staff/parcels/" + first.path("parcelId").asText() + "/route-estimate";
            assertEquals("AVAILABLE", expect(200, operator.get(firstPath)).path("availabilityStatus").asText());
            var second = expect(201, courier.post(PICKUPS, Map.of("waybillNo", "000726059922"),
                    courier.csrf(), "eta-default-second"));
            var estimate = expect(200, operator.get("/staff/parcels/" + second.path("parcelId").asText() + "/route-estimate"));
            assertEquals("AVAILABLE", estimate.path("availabilityStatus").asText());
            assertEquals(1, estimate.path("remainingStops").asInt());
            assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM trip_stop WHERE trip_id=:trip")
                    .param("trip", first.path("tripId").asText()).query(Integer.class).single());
        } finally {
            closeOpenTrips();
        }
    }

    @Test
    void retainsEmptyCurrentTripAndClosesItWhenNextShiftStarts() throws Exception {
        closeOpenTrips();
        var parcels = List.of(
                Map.of("waybillNo", "000726059911", "street", "江岸配送街", "community", "东区直派小区"),
                Map.of("waybillNo", "000726059912", "street", "江岸配送街", "community", "东区直派小区"),
                Map.of("waybillNo", "000726059913", "street", "江岸配送街", "community", "东区直派小区"));
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, parcels);
        java.time.LocalDate tomorrow = BeijingTime.today().plusDays(1);
        String nextShift = createShiftForDate("JIANGAN-DEMO", "PICKUP-NEXT-EMPTY", tomorrow, List.of("courier-chen"));
        try (var courier = login(port, "courier-chen-acc")) {
            var first = expect(201, courier.post(PICKUPS, Map.of("waybillNo", "000726059911"),
                    courier.csrf(), "empty-shift-first"));
            expect(200, courier.post("/staff/parcels/" + first.path("parcelId").asText() + "/delivery-results",
                    Map.of(), courier.csrf(), "empty-shift-deliver-first"));
            var second = expect(201, courier.post(PICKUPS, Map.of("waybillNo", "000726059912"),
                    courier.csrf(), "empty-shift-second"));
            assertEquals(first.path("tripId"), second.path("tripId"));
            expect(200, courier.post("/staff/parcels/" + second.path("parcelId").asText() + "/delivery-results",
                    Map.of(), courier.csrf(), "empty-shift-deliver-second"));
            BeijingTime.useFixedClock(tomorrow.atTime(9, 0));
            var next = expect(201, courier.post(PICKUPS, Map.of("waybillNo", "000726059913"),
                    courier.csrf(), "empty-shift-next"));
            assertNotEquals(first.path("tripId"), next.path("tripId"));
            assertEquals("CLOSED", jdbc.sql("SELECT status FROM delivery_trip WHERE id=:id")
                    .param("id", first.path("tripId").asText()).query(String.class).single());
        } finally {
            BeijingTime.resetClock();
            closeOpenTrips();
            jdbc.sql("DELETE FROM shift_member WHERE shift_id=:shift").param("shift", nextShift).update();
        }
    }

    @Test
    void acceptsNextShiftWhilePreviousTripStillHasUnsettledParcel() throws Exception {
        closeOpenTrips();
        var parcels = List.of(
                Map.of("waybillNo", "000726059907", "street", "江岸配送街", "community", "东区直派小区"),
                Map.of("waybillNo", "000726059908", "street", "江岸配送街", "community", "东区直派小区"));
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, parcels);
        java.time.LocalDate tomorrow = BeijingTime.today().plusDays(1);
        String nextShift = createShiftForDate("JIANGAN-DEMO", "PICKUP-NEXT-SHIFT", tomorrow, List.of("courier-chen"));
        try (var courier = login(port, "courier-chen-acc")) {
            var first = expect(201, courier.post(PICKUPS, Map.of("waybillNo", "000726059907"),
                    courier.csrf(), "rollover-old"));
            BeijingTime.useFixedClock(tomorrow.atTime(9, 0));
            var second = expect(201, courier.post(PICKUPS, Map.of("waybillNo", "000726059908"),
                    courier.csrf(), "rollover-new"));
            assertNotEquals(first.path("tripId"), second.path("tripId"));
            assertEquals("WORKER", jdbc.sql("SELECT holder_kind FROM parcel WHERE waybill_no='000726059907'")
                    .query(String.class).single());
            assertTrue(expect(200, courier.get(CURRENT_TRIP)).path("trip").path("items").findValues("waybillNo")
                    .stream().anyMatch(no -> "000726059907".equals(no.asText())));
            String oldTrip = first.path("tripId").asText();
            long oldVersion = jdbc.sql("SELECT version FROM delivery_trip WHERE id=:id AND status='ROLLED_OVER'")
                    .param("id", oldTrip).query(Long.class).single();
            var blocked = expect(409, courier.post("/staff/delivery-trips/" + oldTrip + "/closures",
                    Map.of("expectedVersion", Long.toString(oldVersion)), courier.csrf(), "rollover-close-blocked"));
            assertEquals("TRIP_UNSETTLED_PARCELS", blocked.path("code").asText());
            assertEquals(1, blocked.path("conflicts").size());
            assertEquals(first.path("parcelId").asText(), blocked.at("/conflicts/0/parcelId").asText());
            assertEquals("000726059907", blocked.at("/conflicts/0/waybillNo").asText());
            assertEquals("UNSETTLED_IN_TRIP", blocked.at("/conflicts/0/reason").asText());
            try (var operator = login(port, "operator-xu")) {
                var estimate = expect(200, operator.get("/staff/parcels/" + first.path("parcelId").asText()
                        + "/route-estimate"));
                assertEquals("AVAILABLE", estimate.path("availabilityStatus").asText());
                assertEquals("DEFAULT", estimate.path("fallbackLevel").asText());
            }
            expect(200, courier.post("/staff/parcels/" + first.path("parcelId").asText() + "/delivery-results",
                    Map.of(), courier.csrf(), "rollover-old-deliver"));
            assertEquals("CLOSED", jdbc.sql("SELECT status FROM delivery_trip WHERE id=:id")
                    .param("id", first.path("tripId").asText()).query(String.class).single());
            var defaultSign = expect(200, courier.postWithoutBody(
                    "/staff/parcels/" + second.path("parcelId").asText() + "/delivery-results",
                    courier.csrf(), "rollover-new-deliver"));
            assertEquals("SELF", defaultSign.path("signType").asText());
            assertEquals("SELF", jdbc.sql("SELECT sign_type FROM delivery_result WHERE parcel_id=:parcel")
                    .param("parcel", second.path("parcelId").asText()).query(String.class).single());
            assertEquals("OPEN", jdbc.sql("SELECT status FROM delivery_trip WHERE id=:id")
                    .param("id", second.path("tripId").asText()).query(String.class).single());
        } finally {
            BeijingTime.resetClock();
            closeOpenTrips();
            jdbc.sql("DELETE FROM shift_member WHERE shift_id=:shift").param("shift", nextShift).update();
        }
    }

    private String createShiftForDate(String unitCode, String code, java.time.LocalDate day, List<String> workers) {
        LocalDateTime start = day.atTime(8, 0);
        LocalDateTime end = day.atTime(18, 0);
        jdbc.sql("""
                INSERT INTO duty_shift (unit_id, service_date, code, starts_at, ends_at)
                SELECT id, :day, :code, :start, :end FROM org_unit WHERE code = :unit
                """).param("day", day).param("code", code).param("start", start).param("end", end)
                .param("unit", unitCode).update();
        String shiftId = jdbc.sql("""
                SELECT CAST(s.id AS CHAR) FROM duty_shift s JOIN org_unit u ON u.id = s.unit_id
                WHERE u.code = :unit AND s.service_date = :day AND s.code = :code
                """).param("unit", unitCode).param("day", day).param("code", code).query(String.class).single();
        for (String worker : workers) {
            jdbc.sql("""
                    INSERT INTO shift_member (shift_id, worker_id, duty_status)
                    SELECT :shift, w.id, 'ON_DUTY' FROM worker_profile w JOIN org_unit u ON u.id = w.unit_id
                    WHERE u.code = :unit AND w.worker_no = :worker
                    """).param("shift", shiftId).param("unit", unitCode).param("worker", worker).update();
        }
        return shiftId;
    }

    @Test
    void skipsAutomaticAuthorizationWithoutAnyManuallyScheduledShift() throws Exception {
        String waybill = "000726059906";
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu")) {
            String batch = expect(201, dispatcher.post(BATCHES, Map.of(
                    "targetNetworkCode", "JIANGAN-DEMO", "sourceBatchNo", "AUTO-HOME-DEFAULT-SHIFT",
                    "parcels", List.of(Map.of("waybillNo", waybill, "street", "江岸配送街",
                            "community", "东区直派小区"))), dispatcher.csrf())).path("id").asText();
            DraftPlanHttpTests.confirmHome(jdbc, waybill);
            jdbc.sql("""
                    DELETE m FROM shift_member m JOIN worker_profile w ON w.id=m.worker_id
                    JOIN duty_shift s ON s.id=m.shift_id WHERE w.worker_no='courier-chen' AND s.id=:shift
                    """).param("shift", jianganShiftId).update();
            try {
                expect(201, operator.post(BATCHES + "/" + batch + "/receipts", Map.of("waybillNo", waybill),
                        operator.csrf(), "auto-home-default"));
                assertEquals(0, jdbc.sql("""
                        SELECT COUNT(*) FROM parcel_authorization a JOIN parcel p ON p.id=a.parcel_id
                        WHERE p.waybill_no=:waybill
                        AND a.status='ACTIVE'
                        """).param("waybill", waybill).query(Integer.class).single());
            } finally {
                jdbc.sql("""
                    INSERT INTO shift_member(shift_id,worker_id,duty_status)
                        SELECT :shift,id,'ON_DUTY' FROM worker_profile WHERE worker_no='courier-chen'
                        """).param("shift", jianganShiftId).update();
            }
        }
    }

    @Test
    void allowsSameDayEarlyAndLatePickupForLegacyEightToEighteenShiftAndBlocksMultiShiftLeaveConflict() throws Exception {
        closeOpenTrips();
        java.time.LocalDate testDay = BeijingTime.today().plusDays(10);
        String legacyShift = createShiftForDate("JIANGAN-DEMO", "LEGACY-08-18", testDay, List.of("courier-chen"));
        String secondShift = createShiftForDate("JIANGAN-DEMO", "LEGACY-EXTRA", testDay, List.of("courier-chen"));
        String earlyWb = "000726059931";
        String lateWb = "000726059932";
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu");
             var courier = login(port, "courier-chen-acc")) {
            BeijingTime.useFixedClock(testDay.atTime(7, 50));
            String batch = expect(201, dispatcher.post(BATCHES, Map.of(
                    "targetNetworkCode", "JIANGAN-DEMO", "sourceBatchNo", "DAILY-WINDOW-" + testDay,
                    "parcels", List.of(
                            Map.of("waybillNo", earlyWb, "street", "江岸配送街", "community", "东区直派小区"),
                            Map.of("waybillNo", lateWb, "street", "江岸配送街", "community", "东区直派小区"))),
                    dispatcher.csrf())).path("id").asText();
            DraftPlanHttpTests.confirmHome(jdbc, earlyWb);
            DraftPlanHttpTests.confirmHome(jdbc, lateWb);
            expect(201, operator.post(BATCHES + "/" + batch + "/receipts", Map.of("waybillNo", earlyWb),
                    operator.csrf(), "daily-0750-in-1"));
            expect(201, operator.post(BATCHES + "/" + batch + "/receipts", Map.of("waybillNo", lateWb),
                    operator.csrf(), "daily-0750-in-2"));

            // At 07:50 (before 08:00), both parcels appear once (no duplicate from 2 shifts) and early pickup succeeds.
            var pending0750 = expect(200, courier.get(PICKUP_ITEMS)).path("items");
            assertEquals(1, pending0750.findValues("waybillNo").stream().filter(n -> earlyWb.equals(n.asText())).count());
            assertEquals(1, pending0750.findValues("waybillNo").stream().filter(n -> lateWb.equals(n.asText())).count());
            var p1 = expect(201, courier.post(PICKUPS, Map.of("waybillNo", earlyWb), courier.csrf(), "daily-0750-pick"));
            assertTrue(p1.path("tripCreated").asBoolean());

            // At 18:05 (after 18:00), late pickup still succeeds in the SAME trip (no duplicate trip).
            BeijingTime.useFixedClock(testDay.atTime(18, 5));
            var batchDetail = expect(200, operator.get(BATCHES + "/" + batch));
            String lateProgress = null;
            for (var line : batchDetail.path("expected")) {
                if (lateWb.equals(line.path("waybillNo").asText())) {
                    lateProgress = line.path("progress").asText();
                }
            }
            assertEquals("READY", lateProgress);
            var p2 = expect(201, courier.post(PICKUPS, Map.of("waybillNo", lateWb), courier.csrf(), "daily-1805-pick"));
            assertEquals(p1.path("tripId").asText(), p2.path("tripId").asText());

            // Same-day conflicting ON_DUTY + ON_LEAVE conservatively blocks new pickup and hides from pending list.
            String conflictWb = "000726059933";
            String batch2 = expect(201, dispatcher.post(BATCHES, Map.of(
                    "targetNetworkCode", "JIANGAN-DEMO", "sourceBatchNo", "DAILY-CONFLICT-" + testDay,
                    "parcels", List.of(Map.of("waybillNo", conflictWb, "street", "江岸配送街", "community", "东区直派小区"))),
                    dispatcher.csrf())).path("id").asText();
            DraftPlanHttpTests.confirmHome(jdbc, conflictWb);
            expect(201, operator.post(BATCHES + "/" + batch2 + "/receipts", Map.of("waybillNo", conflictWb),
                    operator.csrf(), "daily-conflict-in"));
            jdbc.sql("UPDATE shift_member SET duty_status = 'ON_LEAVE' WHERE shift_id = :shift")
                    .param("shift", secondShift).update();
            assertFalse(expect(200, courier.get(PICKUP_ITEMS)).path("items").findValues("waybillNo").stream()
                    .map(JsonNode::asText).anyMatch(conflictWb::equals));
            assertEquals("PICKUP_AUTHORIZATION_EXPIRED", expect(409, courier.post(PICKUPS,
                    Map.of("waybillNo", conflictWb), courier.csrf(), "daily-conflict-pick")).path("code").asText());
        } finally {
            BeijingTime.resetClock();
            closeOpenTrips();
            jdbc.sql("DELETE FROM shift_member WHERE shift_id IN (:s1, :s2)")
                    .param("s1", legacyShift).param("s2", secondShift).update();
        }
    }

    @Test
    void skipsAutomaticAuthorizationWhenShiftIsOnPreviousDayAndAllowsSameDayEndedShift() throws Exception {
        String sameDayWb = "000726059914";
        String prevDayWb = "000726059915";
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu")) {
            String batch = expect(201, dispatcher.post(BATCHES, Map.of(
                    "targetNetworkCode", "JIANGAN-DEMO", "sourceBatchNo", "AUTO-HOME-ENDED-SHIFT",
                    "parcels", List.of(
                            Map.of("waybillNo", sameDayWb, "street", "江岸配送街", "community", "东区直派小区"),
                            Map.of("waybillNo", prevDayWb, "street", "江岸配送街", "community", "东区直派小区"))),
                    dispatcher.csrf())).path("id").asText();
            DraftPlanHttpTests.confirmHome(jdbc, sameDayWb);
            DraftPlanHttpTests.confirmHome(jdbc, prevDayWb);
            var originalEnd = jdbc.sql("SELECT ends_at FROM duty_shift WHERE id=:id")
                    .param("id", jianganShiftId).query(LocalDateTime.class).single();
            var originalDate = jdbc.sql("SELECT service_date FROM duty_shift WHERE id=:id")
                    .param("id", jianganShiftId).query(java.time.LocalDate.class).single();
            try {
                // Same day whose shift ends_at already passed still auto-authorizes.
                jdbc.sql("UPDATE duty_shift SET ends_at=:end WHERE id=:id")
                        .param("end", BeijingTime.now().minusMinutes(1)).param("id", jianganShiftId).update();
                expect(201, operator.post(BATCHES + "/" + batch + "/receipts",
                        Map.of("waybillNo", sameDayWb), operator.csrf(), "auto-home-ended"));
                assertEquals(1, jdbc.sql("""
                        SELECT COUNT(*) FROM parcel_authorization a JOIN parcel p ON p.id=a.parcel_id
                        WHERE p.waybill_no=:waybill AND a.status='ACTIVE'
                        """).param("waybill", sameDayWb).query(Integer.class).single());

                // Previous day shift does NOT auto-authorize today.
                jdbc.sql("UPDATE duty_shift SET service_date=:day WHERE id=:id")
                        .param("day", originalDate.minusDays(1)).param("id", jianganShiftId).update();
                expect(201, operator.post(BATCHES + "/" + batch + "/receipts",
                        Map.of("waybillNo", prevDayWb), operator.csrf(), "auto-home-prevday"));
                assertEquals(0, jdbc.sql("""
                        SELECT COUNT(*) FROM parcel_authorization a JOIN parcel p ON p.id=a.parcel_id
                        WHERE p.waybill_no=:waybill AND a.status='ACTIVE'
                        """).param("waybill", prevDayWb).query(Integer.class).single());
            } finally {
                jdbc.sql("UPDATE duty_shift SET ends_at=:end, service_date=:day WHERE id=:id")
                        .param("end", originalEnd).param("day", originalDate).param("id", jianganShiftId).update();
                jdbc.sql("UPDATE parcel_authorization a JOIN parcel p ON p.id=a.parcel_id SET a.status='REVOKED' WHERE p.waybill_no=:wb")
                        .param("wb", sameDayWb).update();
            }
        }
    }

    @Test
    void authorizesRegularCourierBeforeShiftStartsAndAllowsSameDayEarlyPickup() throws Exception {
        String waybill = "000726059905";
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu");
             var courier = login(port, "courier-chen-acc")) {
            String batch = expect(201, dispatcher.post(BATCHES, Map.of(
                    "targetNetworkCode", "JIANGAN-DEMO", "sourceBatchNo", "AUTO-HOME-BEFORE-SHIFT",
                    "parcels", List.of(Map.of("waybillNo", waybill, "street", "江岸配送街",
                            "community", "东区直派小区"))), dispatcher.csrf())).path("id").asText();
            DraftPlanHttpTests.confirmHome(jdbc, waybill);
            var originalStart = jdbc.sql("SELECT starts_at FROM duty_shift WHERE id = :id")
                    .param("id", jianganShiftId).query(java.time.LocalDateTime.class).single();
            try {
                jdbc.sql("UPDATE duty_shift SET starts_at = :start WHERE id = :id")
                        .param("start", BeijingTime.now().plusMinutes(10)).param("id", jianganShiftId).update();
                expect(201, operator.post(BATCHES + "/" + batch + "/receipts", Map.of("waybillNo", waybill),
                        operator.csrf(), "auto-home-before-shift"));
                assertEquals(1, jdbc.sql("""
                        SELECT COUNT(*) FROM parcel_authorization a JOIN parcel p ON p.id = a.parcel_id
                        WHERE p.waybill_no = :waybill AND a.status = 'ACTIVE' AND a.release_id IS NULL
                        """).param("waybill", waybill).query(Integer.class).single());
                // Under daily capacity, courier on duty today can see and pick up before shift starts_at.
                assertTrue(expect(200, courier.get(PICKUP_ITEMS)).path("items").findValues("waybillNo").stream()
                        .map(JsonNode::asText).anyMatch(waybill::equals));
                var picked = expect(201, courier.post(PICKUPS, Map.of("waybillNo", waybill),
                        courier.csrf(), "auto-home-before-shift-pickup"));
                assertEquals(waybill, picked.path("waybillNo").asText());
            } finally {
                jdbc.sql("UPDATE duty_shift SET starts_at = :start WHERE id = :id")
                        .param("start", originalStart).param("id", jianganShiftId).update();
            }
        } finally {
            closeOpenTrips();
        }
    }

    @Test
    void receivesAndAuthorizesOnlyTheOnDutyRegularCourierWithoutPlanRelease() throws Exception {
        closeOpenTrips();
        String duty = "000726059901";
        String leave = "000726059902";
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu");
             var courier = login(port, "courier-chen-acc")) {
            String batch = expect(201, dispatcher.post(BATCHES, Map.of(
                    "targetNetworkCode", "JIANGAN-DEMO", "sourceBatchNo", "AUTO-HOME-PICKUP",
                    "parcels", List.of(duty, leave).stream().map(no -> Map.of("waybillNo", no,
                            "street", "江岸配送街", "community", "东区直派小区")).toList()),
                    dispatcher.csrf())).path("id").asText();
            DraftPlanHttpTests.confirmHome(jdbc, duty);
            DraftPlanHttpTests.confirmHome(jdbc, leave);
            String path = BATCHES + "/" + batch + "/receipts";
            long releases = count("plan_release");
            expect(201, operator.post(path, Map.of("waybillNo", duty), operator.csrf(), "auto-home-duty"));
            assertEquals(1, jdbc.sql("""
                    SELECT COUNT(*) FROM parcel_authorization a JOIN parcel p ON p.id = a.parcel_id
                    JOIN operation_receipt o ON o.id = a.auto_operation_id
                    WHERE p.waybill_no = :waybill AND a.release_id IS NULL AND o.operation_key = 'auto-home-duty'
                    """).param("waybill", duty).query(Integer.class).single());
            expect(201, courier.post(PICKUPS, Map.of("waybillNo", duty), courier.csrf(), "auto-home-pickup"));
            try {
                setRegularCourierDuty("ON_LEAVE");
                expect(201, operator.post(path, Map.of("waybillNo", leave), operator.csrf(), "auto-home-leave"));
                assertEquals(0, jdbc.sql("""
                        SELECT COUNT(*) FROM parcel_authorization a JOIN parcel p ON p.id = a.parcel_id
                        WHERE p.waybill_no = :waybill
                        """).param("waybill", leave).query(Integer.class).single());
                var draft = expect(201, dispatcher.post(PLANS, Map.of("batchId", batch, "shiftId", jianganShiftId,
                        "at", BeijingTime.fromDatabase(BeijingTime.now()).toString()), dispatcher.csrf()));
                assertTrue(draft.findValues("pendingReason").stream()
                        .anyMatch(reason -> "REGULAR_WORKER_UNAVAILABLE".equals(reason.asText())));
            } finally {
                setRegularCourierDuty("ON_DUTY");
                closeOpenTrips();
            }
            assertEquals(releases, count("plan_release"));
        }
    }

    @Test
    void authorizesAfterManualAreaAssignmentAndQuarantineRelease() throws Exception {
        String manual = "000726059903";
        String released = "000726059904";
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu");
             var courier = login(port, "courier-chen-acc")) {
            String batch = expect(201, dispatcher.post(BATCHES, Map.of(
                    "targetNetworkCode", "JIANGAN-DEMO", "sourceBatchNo", "AUTO-HOME-ASSIGNMENTS",
                    "parcels", List.of(Map.of("waybillNo", manual), Map.of("waybillNo", released,
                            "street", "江岸配送街", "community", "东区直派小区"))), dispatcher.csrf())).path("id").asText();
            DraftPlanHttpTests.confirmHome(jdbc, manual);
            DraftPlanHttpTests.confirmHome(jdbc, released);
            var receipt = expect(201, operator.post(BATCHES + "/" + batch + "/receipts",
                    Map.of("waybillNo", manual), operator.csrf(), "auto-home-unassigned"));
            assertEquals("PENDING_AREA", receipt.path("status").asText());
            String parcel = jdbc.sql("SELECT id FROM parcel WHERE waybill_no = :waybill")
                    .param("waybill", manual).query(String.class).single();
            String east = jdbc.sql("""
                    SELECT a.id FROM delivery_area a JOIN org_unit u ON u.id = a.network_id
                    WHERE u.code = 'JIANGAN-DEMO' AND a.code = 'EAST'
                    """).query(String.class).single();
            expect(200, operator.post("/staff/parcels/" + parcel + "/area-assignments",
                    Map.of("areaId", east), operator.csrf(), "auto-home-manual"));
            String quarantines = BATCHES + "/" + batch + "/quarantines";
            var hold = expect(200, operator.post(quarantines, Map.of("kind", "MISSING_LABEL", "note", "面单不清"),
                    operator.csrf(), "auto-home-hold"));
            expect(200, dispatcher.post(quarantines + "/" + hold.path("id").asText() + "/reviews",
                    Map.of("decision", "RELEASE", "identityConfirmed", true, "targetBatchId", batch,
                            "evidence", "上游已核实", "waybillNo", released), dispatcher.csrf(), "auto-home-release"));
            var waybills = expect(200, courier.get(PICKUP_ITEMS)).path("items").findValues("waybillNo")
                    .stream().map(JsonNode::asText).toList();
            assertTrue(waybills.containsAll(List.of(manual, released)));
            jdbc.sql("""
                    UPDATE parcel_authorization a JOIN parcel p ON p.id = a.parcel_id
                    SET a.status = 'REVOKED' WHERE p.waybill_no IN (:manual, :released)
                    """).param("manual", manual).param("released", released).update();
        }
    }

    private void setRegularCourierDuty(String status) {
        jdbc.sql("""
                UPDATE shift_member m JOIN worker_profile w ON w.id = m.worker_id
                SET m.duty_status = :status WHERE m.shift_id = :shift AND w.worker_no = 'courier-chen'
                """).param("status", status).param("shift", jianganShiftId).update();
    }

    private void closeOpenTrips() {
        jdbc.sql("UPDATE delivery_trip SET status = 'CLOSED', closed_at = :now WHERE status = 'OPEN'")
                .param("now", BeijingTime.now()).update();
        jdbc.sql("UPDATE parcel_authorization SET status = 'REVOKED' WHERE status = 'ACTIVE'").update();
    }

    private List<Long> pickupCounts() {
        return List.of(
                count("delivery_trip"),
                count("trip_parcel"),
                jdbc.sql("SELECT COUNT(*) FROM parcel_event WHERE event_type = 'COURIER_PICKED_UP'").query(Long.class).single(),
                count("custody_handover")
        );
    }

    private void assertPickupDelta(List<Long> before, long trips, long tripParcels, long events, long handovers) {
        assertEquals(List.of(before.get(0) + trips, before.get(1) + tripParcels,
                before.get(2) + events, before.get(3) + handovers), pickupCounts());
    }

    private long count(String table) {
        return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Long.class).single();
    }

    private List<Map<String, Object>> parcelCustodySnapshot(String likePattern) {
        return jdbc.sql("""
                SELECT p.waybill_no, p.stage, p.holder_kind, p.holder_unit_id, p.holder_worker_id, p.version,
                       a.status, a.version AS auth_version
                FROM parcel p LEFT JOIN parcel_authorization a ON a.parcel_id = p.id
                WHERE p.waybill_no LIKE :pattern ORDER BY p.waybill_no
                """).param("pattern", likePattern).query().listOfRows();
    }

    private String createActiveShift(String unitCode, String shiftCode, List<String> workerNos) {
        var now = BeijingTime.now();
        jdbc.sql("""
                INSERT INTO duty_shift (unit_id, service_date, code, starts_at, ends_at)
                SELECT id, :day, :code, :start, :end FROM org_unit WHERE code = :unit
                """).param("day", now.toLocalDate()).param("code", shiftCode)
                .param("start", now.minusHours(1)).param("end", now.plusHours(4)).param("unit", unitCode).update();
        String shiftId = jdbc.sql("""
                SELECT CAST(s.id AS CHAR) FROM duty_shift s JOIN org_unit u ON u.id = s.unit_id
                WHERE u.code = :unit AND s.code = :code
                """).param("unit", unitCode).param("code", shiftCode).query(String.class).single();
        for (String workerNo : workerNos) {
            jdbc.sql("""
                    INSERT INTO shift_member (shift_id, worker_id, duty_status)
                    SELECT :shift, w.id, 'ON_DUTY'
                    FROM worker_profile w JOIN org_unit u ON u.id = w.unit_id
                    WHERE u.code = :unit AND w.worker_no = :worker
                    """).param("shift", shiftId).param("unit", unitCode).param("worker", workerNo).update();
        }
        return shiftId;
    }

    private void addCourierAccount(String loginName, String unitCode, String workerNo) {
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, worker_id, login_name, password_hash, role_code, must_change_password)
                SELECT u.id, w.id, :login, a.password_hash, 'NETWORK_COURIER', FALSE
                FROM org_unit u
                JOIN worker_profile w ON w.unit_id = u.id AND w.worker_no = :worker
                CROSS JOIN employee_account a
                WHERE u.code = :unit AND a.login_name = 'operator-xu'
                """).param("login", loginName).param("worker", workerNo).param("unit", unitCode).update();
    }

    private void addOperatorAccount(String loginName, String unitCode) {
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, login_name, password_hash, role_code, must_change_password)
                SELECT u.id, :login, a.password_hash, 'NETWORK_OPERATOR', FALSE
                FROM org_unit u CROSS JOIN employee_account a
                WHERE u.code = :unit AND a.login_name = 'operator-xu'
                """).param("login", loginName).param("unit", unitCode).update();
    }

    private void addNonCourierWorkerAccount(String loginName, String unitCode, String workerNo,
                                            String workerKind, String roleCode, String displayName) {
        jdbc.sql("""
                INSERT INTO worker_profile (unit_id, worker_no, kind, display_name)
                SELECT id, :worker, :kind, :name FROM org_unit WHERE code = :unit
                """).param("worker", workerNo).param("kind", workerKind).param("name", displayName)
                .param("unit", unitCode).update();
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, worker_id, login_name, password_hash, role_code, must_change_password)
                SELECT u.id, w.id, :login, a.password_hash, :role, FALSE
                FROM org_unit u
                JOIN worker_profile w ON w.unit_id = u.id AND w.worker_no = :worker
                CROSS JOIN employee_account a
                WHERE u.code = :unit AND a.login_name = 'operator-xu'
                """).param("login", loginName).param("worker", workerNo).param("role", roleCode)
                .param("unit", unitCode).update();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TimeoutConfiguration {
        @Bean
        HoldPickupResponse holdPickupResponse() {
            return new HoldPickupResponse();
        }
    }

    static class HoldPickupResponse extends OncePerRequestFilter {
        static final String KEY = "courier-timeout-original";
        volatile CountDownLatch committed = new CountDownLatch(1);
        volatile CountDownLatch release = new CountDownLatch(1);
        private final AtomicBoolean held = new AtomicBoolean();

        void reset() {
            committed = new CountDownLatch(1);
            release = new CountDownLatch(1);
            held.set(false);
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            if (!KEY.equals(request.getHeader("Idempotency-Key")) || !held.compareAndSet(false, true)) {
                chain.doFilter(request, response);
                return;
            }
            var buffered = new ContentCachingResponseWrapper(response);
            chain.doFilter(request, buffered);
            committed.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new ServletException(failure);
            }
            buffered.copyBodyToResponse();
        }
    }
}
