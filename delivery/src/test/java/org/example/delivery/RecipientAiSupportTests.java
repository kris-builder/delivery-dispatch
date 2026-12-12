package org.example.delivery;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRuleManager;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.jdbc.Sql;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.example.delivery.AuthHttpClient.expect;
import static org.example.delivery.InboundBatchTests.activate;
import static org.junit.jupiter.api.Assertions.*;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles({"identity-demo", "recipient-demo"})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "delivery.demo.temporary-password=Demo-Temporary-001", "delivery.rocketmq.enabled=false",
        "delivery.ai-support.timeout-ms=2500", "delivery.ai-support.scope-ttl-seconds=5",
        "delivery.ai-support.enabled=true",
        "delivery.ai-support.internal-token=integration-test-agent-token-0001",
        "delivery.ai-support.scope-secret=integration-test-scope-secret-0002",
        "delivery.sentinel.ai-support.min-requests=3", "delivery.sentinel.ai-support.error-ratio=0.5",
        "delivery.sentinel.ai-support.time-window-seconds=30"
})
@Sql(scripts = "/recipient-tracking-fixtures.sql", executionPhase = Sql.ExecutionPhase.BEFORE_TEST_CLASS)
@Timeout(30)
class RecipientAiSupportTests {
    private static final String PHONE = "+8610000000101";
    private static final String OTHER = "+8610000000102";
    private static final String TOKEN = "integration-test-agent-token-0001";
    private static final String TRACKING = "/me/parcels/";
    private static final String INTERNAL = "/internal/ai-support/parcels/";
    private static final String PII_ADDRESS = "合成敏感地址";
    private static final String PII_CODE = "pickup-fixture-8975";
    private static final String PII_SHORT_CODE = "029417";
    private static final String PII_URL = "https://objects.example.test/private-proof";
    private static final Map<String, String> QUESTION = Map.of("question", "我的包裹到了吗？");
    private static final AtomicReference<Mode> MODE = new AtomicReference<>();
    private static final AtomicReference<Capture> LAST = new AtomicReference<>();
    private static final AtomicInteger CALLS = new AtomicInteger();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final ExecutorService AGENT_THREADS = Executors.newVirtualThreadPerTaskExecutor();
    private static final HttpServer AGENT = startAgent();
    private static volatile CountDownLatch release;
    private static volatile int javaPort;

    @TempDir static Path inbox;
    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired @Qualifier("crossLanguageExecutor") ThreadPoolExecutor crossLanguageExecutor;

    @DynamicPropertySource
    static void demoSettings(DynamicPropertyRegistry properties) {
        properties.add("delivery.recipient.demo-inbox", () -> inbox.toString());
        properties.add("delivery.ai-support.base-url", () -> base(AGENT.getAddress().getPort()));
    }

    @BeforeEach
    void reset() {
        javaPort = port;
        MODE.set(Mode.RETURN);
        LAST.set(null);
        CALLS.set(0);
        release = new CountDownLatch(1);
        var rules = DegradeRuleManager.getRules();
        DegradeRuleManager.loadRules(List.of());
        DegradeRuleManager.loadRules(rules);
        jdbc.sql("DELETE FROM recipient_login_challenge").update();
        jdbc.sql("""
                UPDATE parcel SET stage = 'STATION_RETURNED', holder_kind = 'NETWORK', holder_unit_id = network_id
                WHERE waybill_no = 'IDENTITY01-A'
                """).update();
    }

    @AfterAll
    static void stopAgent() {
        AGENT.stop(0);
        AGENT_THREADS.shutdownNow();
        HTTP.shutdownNow();
    }

    @Test
    void deniedAndMissingParcelsMatchExistingTrackingResponse() throws Exception {
        try (var recipient = new AuthHttpClient(port); var other = new AuthHttpClient(port);
             var anonymous = new AuthHttpClient(port)) {
            login(recipient, PHONE);
            login(other, OTHER);
            var missing = recipient.get(TRACKING + "999999");
            expect(404, missing);
            for (String id : new String[]{parcel("IDENTITY01-B"), "999999"}) {
                for (String suffix : new String[]{"", "/stream"}) {
                    var response = recipient.post(support(id) + suffix, QUESTION, recipient.csrf());
                    assertMissing(missing, response);
                }
            }
            String owned = parcel("IDENTITY01-A");
            assertMissing(missing, other.post(support(owned), QUESTION, other.csrf()));
            expect(401, anonymous.post(support(owned), QUESTION, anonymous.csrf()));
            expect(403, recipient.post(support(owned), QUESTION, null));
            for (Object invalid : new Object[]{" ", "字".repeat(501), 12}) {
                assertEquals("INVALID_REQUEST", expect(400, recipient.post(support(owned),
                        Map.of("question", invalid), recipient.csrf())).path("code").asText());
            }
            assertEquals(0, CALLS.get());
        }
    }

    @Test
    void loopsBackThroughAllReadToolsAndKeepsSensitiveFieldsOut() throws Exception {
        String id = parcel("IDENTITY01-LOCAL");
        var localEvent = jdbc.sql("SELECT id FROM parcel_event WHERE parcel_id = :id")
                .param("id", id).query(Long.class).single();
        jdbc.sql("UPDATE parcel SET stage = 'DELIVERED', holder_kind = 'RECIPIENT', address = :address WHERE id = :id")
                .param("address", PII_ADDRESS).param("id", id).update();
        jdbc.sql("""
                UPDATE parcel_event SET event_type = 'STATION_PICKED_UP', details = JSON_OBJECT('proof', :proof)
                WHERE id = :id
                """).param("proof", PII_URL).param("id", localEvent).update();
        jdbc.sql("""
                INSERT INTO delivery_result (parcel_id, event_id, kind, destination_snapshot, pickup_reference, proof_url, completed_at)
                VALUES (:parcel, :event, 'STATION_PICKED_UP', :destination, :code, :proof, '2026-12-01 00:01:00')
                """).param("parcel", id).param("event", localEvent).param("destination", PII_ADDRESS)
                .param("code", PII_CODE).param("proof", PII_URL).update();

        try (var recipient = new AuthHttpClient(port)) {
            login(recipient, PHONE);
            var response = recipient.post(support(id), Map.of("question", "我的手机 " + PHONE + "，包裹到了吗？"),
                    recipient.csrf());
            var reply = expect(200, response);
            assertFalse(reply.path("degraded").asBoolean(true));
            assertEquals("包裹已领取。", reply.path("answer").asText());
            assertTrue(reply.path("manualSupport").path("verificationSummary").asText().contains("IDENTITY01-LOCAL"));
            assertNotEquals("伪造人工入口", reply.path("manualSupport").path("contactName").asText());
            var capture = LAST.get();
            assertEquals(id, capture.parcelId());
            assertEquals(response.headers().firstValue("X-Trace-Id").orElseThrow(), capture.trace());
            assertEquals(1, CALLS.get());
            assertPiiFree(capture.requestBody(), response.body());
            for (String tool : new String[]{"facts", "timeline", "eta", "pickup"}) {
                var internal = tool(id, tool, TOKEN, capture.scope(), capture.trace());
                assertPiiFree(internal.body());
                var facts = expect(200, internal);
                switch (tool) {
                    case "facts" -> assertEquals("STATION_PICKED_UP", facts.path("pickupStatus").asText());
                    case "timeline" -> assertEquals("STATION_PICKED_UP", facts.path("events").get(0).path("eventType").asText());
                    case "eta" -> {
                        assertTrue(facts.path("eta").isNull());
                        assertEquals("STATION_PICKED_UP", facts.path("actualDelivery").path("kind").asText());
                    }
                    case "pickup" -> assertEquals("STATION_PICKED_UP", facts.path("status").asText());
                }
            }
        }
    }

    @Test
    @Sql("/ai-facade-contract-fixtures.sql")
    void capturesVersionedJavaFacadeHttpResponses() throws Exception {
        var document = JSON.createObjectNode().put("version", 1);
        var fixture = document.putObject("scenarios");
        try (var recipient = new AuthHttpClient(port)) {
            login(recipient, PHONE);
            var csrf = recipient.csrf();
            for (String scenario : List.of("HOME", "LOCKER", "ARRIVED", "READY", "COLLECTED",
                    "PENDING", "RETURNED", "ETA", "EMPTY", "DAMAGE-OPEN")) {
                String id = parcel("AI-" + scenario);
                expect(200, recipient.post(support(id), QUESTION, csrf));
                var capture = LAST.get();
                assertEquals(id, capture.parcelId());
                var views = fixture.putObject(scenario.toLowerCase(java.util.Locale.ROOT));
                // Keep the original JSON shape and types while replacing database-generated IDs.
                var ids = new LinkedHashMap<String, String>();
                ids.put(id, "42");
                for (String name : List.of("facts", "timeline", "eta", "pickup")) {
                    var response = tool(id, name, TOKEN, capture.scope(), capture.trace());
                    assertPiiFree(response.body());
                    var body = expect(200, response);
                    normalizeFixtureIds(body, ids);
                    views.set(name, body);
                }
            }
        }
        assertEquals("DELIVERED_TO_RECIPIENT", fixture.at("/home/facts/actualDelivery/kind").asText());
        assertEquals("LOCKER", fixture.at("/locker/eta/actualDelivery/kind").asText());
        assertTrue(fixture.at("/locker/pickup/actualDelivery").isMissingNode());
        assertEquals("APPROVED_CONTINUE", fixture.at("/ready/facts/damageResolution").asText());
        assertEquals("RECIPIENT_UNREACHABLE", fixture.at("/pending/facts/failureReason").asText());
        assertTrue(fixture.at("/eta/eta/eta").isNull());
        assertTrue(fixture.at("/empty/facts/latestEvent").isNull());
        String output = System.getProperty("ai.contract.output");
        if (output != null) {
            Files.writeString(Path.of(output), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(document) + "\n");
        } else {
            assertEquals(JSON.readTree(Files.readString(Path.of("../ai-agent-service/tests/fixtures/java-facade-v1.json"))),
                    document);
        }
    }

    private static void normalizeFixtureIds(JsonNode node, Map<String, String> ids) {
        if (node instanceof tools.jackson.databind.node.ObjectNode object) {
            object.properties().forEach(entry -> {
                if (entry.getKey().endsWith("Id") && entry.getValue().isTextual()) {
                    object.put(entry.getKey(), ids.computeIfAbsent(entry.getValue().asText(),
                            ignored -> Integer.toString(42 + ids.size())));
                } else {
                    normalizeFixtureIds(entry.getValue(), ids);
                }
            });
        } else if (node.isArray()) {
            node.forEach(item -> normalizeFixtureIds(item, ids));
        }
    }

    @Test
    void keepsVerifiedRuleAnswerWhenOptionalModelFails() throws Exception {
        MODE.set(Mode.VERIFIED_FALLBACK);
        try (var recipient = new AuthHttpClient(port)) {
            login(recipient, PHONE);
            var reply = expect(200, recipient.post(support(parcel("IDENTITY01-A")), QUESTION, recipient.csrf()));
            assertTrue(reply.path("degraded").asBoolean());
            assertEquals("AGENT_DEGRADED", reply.path("fallbackReason").asText());
            assertEquals("基于履约记录的确定性答复。", reply.path("answer").asText());
            assertTrue(reply.at("/manualSupport/verificationSummary").asText().contains("IDENTITY01-A"));
        }
    }

    @Test
    void checksBothInternalCredentialsAndReauthorizesAnIssuedScope() throws Exception {
        try (var recipient = new AuthHttpClient(port)) {
            login(recipient, PHONE);
            String id = parcel("IDENTITY01-A");
            String other = parcel("IDENTITY01-B");
            expect(200, recipient.post(support(id), QUESTION, recipient.csrf()));
            var capture = LAST.get();
            expect(200, tool(id, "facts", TOKEN, capture.scope(), capture.trace()));
            for (String internal : new String[]{null, "wrong-internal-token"}) {
                assertEquals("UNAUTHORIZED", expect(401, tool(id, "facts", internal, capture.scope(), capture.trace()))
                        .path("code").asText());
            }
            var missing = recipient.get(TRACKING + "999999");
            assertMissing(missing, tool(other, "facts", TOKEN, capture.scope(), capture.trace()));
            assertMissing(missing, tool(id, "facts", TOKEN, null, capture.trace()));
            int last = capture.scope().lastIndexOf('.') + 1;
            String signature = capture.scope().substring(last);
            String tampered = capture.scope().substring(0, last) + (signature.startsWith("A") ? "B" : "A")
                    + signature.substring(1);
            assertMissing(missing, tool(id, "pickup", TOKEN, tampered, capture.trace()));
            setPhone(id, OTHER);
            try {
                assertMissing(missing, tool(id, "timeline", TOKEN, capture.scope(), capture.trace()));
            } finally {
                setPhone(id, PHONE);
            }
            Thread.sleep(Duration.ofSeconds(5).plusMillis(100));
            assertMissing(missing, tool(id, "eta", TOKEN, capture.scope(), capture.trace()));
        }
    }

    @Test
    void distinguishesStationArrivalFromReadyAndKeepsAgreementOnReroute() throws Exception {
        jdbc.sql("""
                INSERT INTO delivery_area (network_id, code, name)
                SELECT id, 'AI-IT', 'AI 测试片区' FROM org_unit WHERE code = 'JIANGAN-DEMO'
                """).update();
        jdbc.sql("""
                INSERT INTO pickup_point (network_id, area_id, kind, name, address, business_phone)
                SELECT network_id, id, 'PICKUP_STATION', 'AI 测试驿站', :address, '027-80001234'
                FROM delivery_area WHERE code = 'AI-IT'
                """).param("address", PII_ADDRESS).update();
        long point = jdbc.sql("SELECT id FROM pickup_point WHERE name = 'AI 测试驿站'").query(Long.class).single();
        jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, recipient_phone, stage, holder_kind, holder_point_id,
                                    created_at, updated_at)
                SELECT network_id, 'AI-IT-STATION', :phone, 'AT_PICKUP_STATION', 'PICKUP_STATION', id, NOW(), NOW()
                FROM pickup_point WHERE id = :point
                """).param("phone", PHONE).param("point", point).update();
        String id = parcel("AI-IT-STATION");
        jdbc.sql("""
                INSERT INTO delivery_agreement (parcel_id, method, pickup_point_id, confirmation_source, confirmed_at)
                VALUES (:id, 'PICKUP', :point, 'TEST', NOW())
                """).param("id", id).param("point", point).update();
        stationEvent(id, "STATION_TRANSFER_RECEIVED");
        try (var recipient = new AuthHttpClient(port)) {
            login(recipient, PHONE);
            var csrf = recipient.csrf();
            var arrived = expect(200, recipient.post(support(id), QUESTION, csrf));
            assertEquals("STATION_ARRIVED", arrived.path("facts").path("pickupStatus").asText());
            assertEquals("STATION_ARRIVED", arrived.path("facts").path("latestEvent").path("eventType").asText());

            stationEvent(id, "STATION_PICKUP_READY");
            jdbc.sql("""
                    INSERT INTO delivery_result (parcel_id, event_id, kind, actual_point_id, pickup_reference, pickup_code, completed_at)
                    SELECT parcel_id, id, event_type, :point, :code, :shortCode, occurred_at
                    FROM parcel_event WHERE parcel_id = :id AND event_type = 'STATION_PICKUP_READY'
                    """).param("id", id).param("point", point).param("code", PII_CODE).param("shortCode", PII_SHORT_CODE).update();
            jdbc.sql("""
                    INSERT INTO parcel_exception (network_id, parcel_id, kind, discovered_phase, discovered_unit_id,
                                                  handling_unit_id, status, discovered_at)
                    SELECT network_id, id, 'HOME_DELIVERY_REQUESTED', 'STATION_PICKUP', network_id,
                           network_id, 'OPEN', NOW() FROM parcel WHERE id = :id
                    """).param("id", id).update();

            var ready = expect(200, recipient.post(support(id), QUESTION, csrf));
            var capture = LAST.get();
            var pickup = tool(id, "pickup", TOKEN, capture.scope(), capture.trace());
            var view = expect(200, pickup);
            assertEquals("STATION_PICKUP_READY", view.path("status").asText());
            assertEquals("PICKUP", view.path("agreedMethod").asText());
            assertTrue(view.path("rerouteRequested").asBoolean());
            assertEquals("PICKUP_STATION", ready.path("facts").path("holderKind").asText());
            assertEquals("REROUTE_REQUEST", ready.path("facts").path("openExceptions").get(0).asText());
            assertEquals("027-80001234", ready.path("manualSupport").path("contactPhone").asText());
            assertTrue(ready.path("facts").path("statusSummary").asText().contains("仍按原自取约定"));
            assertPiiFree(pickup.body(), ready.toString());
        }
    }

    @Test
    void slowDownstreamBodyFallsBackWithCurrentStatusWithinBudget() throws Exception {
        MODE.set(Mode.SLOW_BODY);
        try (var recipient = new AuthHttpClient(port)) {
            login(recipient, PHONE);
            var csrf = recipient.csrf();
            long start = System.nanoTime();
            var reply = expect(200, recipient.post(support(parcel("IDENTITY01-A")), QUESTION, csrf));
            assertEquals("TIMEOUT", reply.path("fallbackReason").asText());
            assertFallback(reply);
            assertEquals(1, CALLS.get());
            assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(5)) < 0);
            var freeWorkers = new CountDownLatch(crossLanguageExecutor.getCorePoolSize());
            var finishProbes = new CountDownLatch(1);
            try {
                for (int i = 0; i < crossLanguageExecutor.getCorePoolSize(); i++) {
                    crossLanguageExecutor.execute(() -> {
                        freeWorkers.countDown();
                        try {
                            finishProbes.await(2, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    });
                }
                assertTrue(freeWorkers.await(2, TimeUnit.SECONDS), "timed-out body must release the worker");
            } finally {
                finishProbes.countDown();
            }
        } finally {
            release.countDown();
        }
    }

    @Test
    void saturatedCrossLanguagePoolFallsBackWithoutCallingAgent() throws Exception {
        var unblock = new CountDownLatch(1);
        try (var recipient = new AuthHttpClient(port)) {
            login(recipient, PHONE);
            var csrf = recipient.csrf();
            String path = support(parcel("IDENTITY01-A"));
            int capacity = crossLanguageExecutor.getQueue().remainingCapacity() + crossLanguageExecutor.getMaximumPoolSize();
            for (int i = 0; i < capacity; i++) {
                crossLanguageExecutor.execute(() -> {
                    try {
                        unblock.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            var reply = expect(200, recipient.post(path, QUESTION, csrf));
            assertEquals("EXECUTOR_REJECTED", reply.path("fallbackReason").asText());
            assertFallback(reply);
            assertEquals(0, CALLS.get());
        } finally {
            unblock.countDown();
        }
    }

    @Test
    void repeated4xxDoesNotOpenCircuitButConsecutive5xxDoesAndIsVisibleInMetrics() throws Exception {
        try (var recipient = new AuthHttpClient(port)) {
            login(recipient, PHONE);
            String path = support(parcel("IDENTITY01-A"));
            var csrf = recipient.csrf();
            MODE.set(Mode.CLIENT_ERROR);
            for (int i = 0; i < 4; i++) {
                var reply = expect(200, recipient.post(path, QUESTION, csrf));
                assertEquals("DOWNSTREAM_REJECTED", reply.path("fallbackReason").asText());
                assertFallback(reply);
            }
            MODE.set(Mode.SERVER_ERROR);
            int receivedErrors = 0;
            for (int i = 0; i < 10; i++) {
                var reply = expect(200, recipient.post(path, QUESTION, csrf));
                assertFallback(reply);
                if ("SENTINEL_BLOCKED".equals(reply.path("fallbackReason").asText())) {
                    break;
                }
                assertEquals("DOWNSTREAM_5XX", reply.path("fallbackReason").asText());
                receivedErrors++;
            }
            assertTrue(receivedErrors >= 3 && receivedErrors < 10);
            assertEquals(4 + receivedErrors, CALLS.get());
            MODE.set(Mode.RETURN);
            assertEquals("SENTINEL_BLOCKED",
                    expect(200, recipient.post(path, QUESTION, csrf)).path("fallbackReason").asText());
            assertEquals(4 + receivedErrors, CALLS.get());
            activate(port, "operator-xu");
            try (var employee = InboundBatchTests.login(port, "operator-xu")) {
                JsonNode metric = null;
                for (var resource : expect(200, employee.get("/staff/governance/metrics")).path("sentinelResources")) {
                    if ("ai:support".equals(resource.path("resource").asText())) {
                        metric = resource;
                    }
                }
                assertNotNull(metric);
                assertTrue(metric.path("passedCount").asLong() >= CALLS.get());
                assertTrue(metric.path("blockedCount").asLong() >= 2);
                assertTrue(metric.path("degradedCount").asLong() >= CALLS.get() + 2);
            }
        }
    }

    @Test
    void streamsMetaBeforeAgentFinishesAndCompletesSuccessAndFallback() throws Exception {
        MODE.set(Mode.WAIT_FOR_META);
        try (var recipient = new AuthHttpClient(port)) {
            login(recipient, PHONE);
            var path = support(parcel("IDENTITY01-A")) + "/stream";
            var csrf = recipient.csrf();
            var request = HttpRequest.newBuilder(URI.create(base(port) + "/api/v1" + path))
                    .timeout(Duration.ofSeconds(8))
                    .header("Cookie", "JSESSIONID=" + recipient.sessionId())
                    .header(csrf.path("headerName").asText(), csrf.path("token").asText())
                    .header("Accept", "text/event-stream")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(QUESTION))).build();
            var stream = HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, stream.statusCode());
            assertTrue(stream.headers().firstValue("Content-Type").orElseThrow().startsWith("text/event-stream"));
            try (var lines = new BufferedReader(new InputStreamReader(stream.body(), StandardCharsets.UTF_8))) {
                assertEquals("event:meta", lines.readLine());
                assertTrue(lines.readLine().startsWith("data:"));
                release.countDown();
                String rest = String.join("\n", lines.lines().toList());
                assertTrue(rest.indexOf("event:delta") >= 0 && rest.indexOf("event:done") > rest.indexOf("event:delta"));
                assertTrue(rest.contains("\"degraded\":false"), rest);
            } finally {
                release.countDown();
            }
            MODE.set(Mode.SERVER_ERROR);
            var fallback = recipient.post(path, QUESTION, csrf);
            assertEquals(200, fallback.statusCode());
            assertTrue(fallback.body().contains("event:done"));
            assertTrue(fallback.body().contains("\"degraded\":true"));
            assertTrue(fallback.body().contains("\"manualSupport\""));
        }
    }

    private static HttpServer startAgent() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/v1/agent/support/query", RecipientAiSupportTests::agent);
            server.setExecutor(AGENT_THREADS);
            server.start();
            return server;
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static void agent(HttpExchange exchange) throws IOException {
        try (exchange) {
            CALLS.incrementAndGet();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            var input = JSON.readTree(body);
            var headers = exchange.getRequestHeaders();
            var captured = new Capture(input.path("parcelId").asText(), input.path("scopeToken").asText(),
                    input.path("traceId").asText(), body);
            if (!"POST".equals(exchange.getRequestMethod()) || !TOKEN.equals(headers.getFirst("X-Internal-Service-Token"))
                    || !captured.scope().equals(headers.getFirst("X-Parcel-Scope-Token"))
                    || !captured.trace().equals(headers.getFirst("X-Trace-Id"))) {
                exchange.sendResponseHeaders(400, -1);
                return;
            }
            LAST.set(captured);
            switch (MODE.get()) {
                case CLIENT_ERROR -> exchange.sendResponseHeaders(422, -1);
                case SERVER_ERROR -> exchange.sendResponseHeaders(503, -1);
                case SLOW_BODY -> {
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody().write('{');
                    exchange.getResponseBody().flush();
                    release.await(8, TimeUnit.SECONDS);
                }
                case WAIT_FOR_META, RETURN, VERIFIED_FALLBACK -> {
                    if (MODE.get() == Mode.WAIT_FOR_META && !release.await(8, TimeUnit.SECONDS)) {
                        exchange.sendResponseHeaders(503, -1);
                        return;
                    }
                    var result = tool(captured.parcelId(), "facts", TOKEN, captured.scope(), captured.trace());
                    if (result.statusCode() != 200 || !captured.trace().equals(
                            result.headers().firstValue("X-Trace-Id").orElseThrow())) {
                        exchange.sendResponseHeaders(503, -1);
                        return;
                    }
                    var facts = JSON.readTree(result.body());
                    String answer = "STATION_PICKED_UP".equals(facts.path("pickupStatus").asText())
                            ? "包裹已领取。" : facts.path("statusSummary").asText();
                    boolean verifiedFallback = MODE.get() == Mode.VERIFIED_FALLBACK;
                    if (verifiedFallback) {
                        answer = "基于履约记录的确定性答复。";
                    }
                    byte[] reply = JSON.writeValueAsBytes(Map.of("answer", answer, "degraded", verifiedFallback,
                            "verifiedFallback", verifiedFallback,
                            "manualSupport", Map.of("contactName", "伪造人工入口")));
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, reply.length);
                    exchange.getResponseBody().write(reply);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static HttpResponse<String> tool(String id, String tool, String internal, String scope, String trace)
            throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create(base(javaPort) + "/api/v1" + INTERNAL + id + "/" + tool))
                .timeout(Duration.ofSeconds(5)).header("X-Trace-Id", trace);
        if (internal != null) {
            request.header("X-Internal-Service-Token", internal);
        }
        if (scope != null) {
            request.header("X-Parcel-Scope-Token", scope);
        }
        return HTTP.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String base(int port) {
        return "http://127.0.0.1:" + port;
    }

    private static String support(String id) {
        return TRACKING + id + "/support-messages";
    }

    private static void assertMissing(HttpResponse<String> baseline, HttpResponse<String> response) {
        expect(404, response);
        assertEquals(baseline.body(), response.body());
        assertTrue(response.headers().firstValue("X-Request-Id").isPresent());
        assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith("application/problem+json"));
    }

    private static void assertFallback(JsonNode reply) {
        assertTrue(reply.path("degraded").asBoolean());
        assertEquals("STATION_RETURNED", reply.path("facts").path("stage").asText());
        assertTrue(reply.path("answer").asText().contains("网点已实际收回"));
        assertTrue(reply.path("manualSupport").path("verificationSummary").asText().contains("IDENTITY01-A"));
        assertFalse(reply.path("manualSupport").path("contactPhone").asText().isBlank());
    }

    private static void assertPiiFree(String... json) {
        for (String body : json) {
            for (String sensitive : new String[]{PII_ADDRESS, PHONE, PHONE.substring(3), PII_CODE, PII_SHORT_CODE, PII_URL}) {
                assertFalse(body.contains(sensitive), body);
            }
        }
    }

    private String parcel(String waybill) {
        return jdbc.sql("SELECT id FROM parcel WHERE waybill_no = :waybill").param("waybill", waybill)
                .query(String.class).single();
    }

    private void setPhone(String parcelId, String phone) {
        jdbc.sql("UPDATE parcel SET recipient_phone = :phone WHERE id = :id")
                .param("phone", phone).param("id", parcelId).update();
    }

    private void stationEvent(String parcelId, String type) {
        jdbc.sql("""
                INSERT INTO parcel_event (parcel_id, event_type, actor_employee_id, actor_unit_id,
                                          operation_receipt_id, occurred_at, details)
                SELECT p.id, :type, o.actor_id, p.network_id, o.id, NOW(6), JSON_OBJECT()
                FROM parcel p JOIN operation_receipt o ON o.operation_key = 'identity01-fixture' WHERE p.id = :id
                """).param("id", parcelId).param("type", type).update();
    }

    private void login(AuthHttpClient recipient, String phone) throws Exception {
        String challenge = expect(202, recipient.post("/recipient-auth/otp-challenges", Map.of("phone", phone),
                recipient.csrf())).path("challengeId").asText();
        long id = jdbc.sql("SELECT id FROM recipient_account WHERE normalized_phone = :phone")
                .param("phone", phone).query(Long.class).single();
        String code = Files.readString(inbox.resolve(id + ".txt")).strip();
        expect(200, recipient.post("/recipient-auth/login", Map.of("phone", phone,
                "challengeId", challenge, "code", code), recipient.csrf()));
    }

    private enum Mode { RETURN, WAIT_FOR_META, SLOW_BODY, CLIENT_ERROR, SERVER_ERROR, VERIFIED_FALLBACK }
    private record Capture(String parcelId, String scope, String trace, String requestBody) {}
}
