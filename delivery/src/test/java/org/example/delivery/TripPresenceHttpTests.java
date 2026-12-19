package org.example.delivery;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import com.sun.net.httpserver.HttpServer;
import org.example.delivery.time.BeijingTime;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import static org.example.delivery.AuthHttpClient.expect;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.awaitility.Awaitility.await;
import static java.time.Duration.ofSeconds;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("recipient-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "delivery.presence.ttl=10s")
@Testcontainers
class TripPresenceHttpTests {
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);
    private static final MapStub MAP = new MapStub();
    private static final String PASSWORD = "Synthetic-Presence-01";
    private static final Path INBOX = Path.of("target", "presence-test-otp-" + UUID.randomUUID()).toAbsolutePath();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry properties) {
        properties.add("spring.data.redis.host", REDIS::getHost);
        properties.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        properties.add("delivery.recipient.demo-inbox", INBOX::toString);
        properties.add("delivery.presence.amap.base-url", MAP::baseUrl);
        properties.add("delivery.presence.amap.key", () -> "local-stub");
    }

    @AfterAll
    static void stopMap() {
        MAP.server.stop(0);
    }

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired PasswordEncoder passwords;
    @Autowired org.example.delivery.redis.ReadCache cache;
    @Autowired org.springframework.data.redis.core.StringRedisTemplate redis;
    @Autowired tools.jackson.databind.ObjectMapper json;

    private void assertSameEta(String expectedJson, String actualJson) {
        assertSameEta(json.readTree(expectedJson), json.readTree(actualJson));
    }

    private void assertSameEta(tools.jackson.databind.JsonNode expected, tools.jackson.databind.JsonNode actual) {
        if (expected.hasNonNull("calculatedAt") && actual.hasNonNull("calculatedAt")) {
            var expectedAt = OffsetDateTime.parse(expected.path("calculatedAt").asText());
            var actualAt = OffsetDateTime.parse(actual.path("calculatedAt").asText());
            assertTrue(expected.path("calculatedAt").asText().endsWith("+08:00"));
            assertTrue(actual.path("calculatedAt").asText().endsWith("+08:00"));
            if (expected.hasNonNull("etaFrom") && actual.hasNonNull("etaFrom")) {
                assertEquals(Duration.between(expectedAt, OffsetDateTime.parse(expected.path("etaFrom").asText())),
                        Duration.between(actualAt, OffsetDateTime.parse(actual.path("etaFrom").asText())));
            }
            if (expected.hasNonNull("etaUntil") && actual.hasNonNull("etaUntil")) {
                assertEquals(Duration.between(expectedAt, OffsetDateTime.parse(expected.path("etaUntil").asText())),
                        Duration.between(actualAt, OffsetDateTime.parse(actual.path("etaUntil").asText())));
            }
            var expectedCopy = ((tools.jackson.databind.node.ObjectNode) expected.deepCopy());
            var actualCopy = ((tools.jackson.databind.node.ObjectNode) actual.deepCopy());
            expectedCopy.remove(List.of("calculatedAt", "etaFrom", "etaUntil"));
            actualCopy.remove(List.of("calculatedAt", "etaFrom", "etaUntil"));
            assertEquals(expectedCopy, actualCopy);
            return;
        }
        assertEquals(expected, actual);
    }

    @Test
    void checksStaffAndRecipientBoundariesAndCommittedFulfillmentState() throws Exception {
        var fixture = seed(true);
        var foreign = seed(false);
        try (var courier = login(fixture.courier()); var staff = login(fixture.operator());
             var otherCourier = login(foreign.courier()); var otherStaff = login(foreign.operator());
             var owner = new AuthHttpClient(port)) {
            var sample = sample(Instant.now(), 114.31);
            expect(403, staff.post(fixture.reportPath(), sample, staff.csrf()));
            expect(403, courier.post(fixture.reportPath(), sample, null));
            expect(404, otherCourier.post(fixture.reportPath(), sample, otherCourier.csrf()));
            expect(404, otherStaff.get(fixture.positionPath() + "?details=true"));
            expect(404, otherStaff.get(fixture.routePath()));
            expect(403, courier.get(fixture.routePath()));
            expect(403, courier.get(fixture.positionPath()));
            expect(400, courier.post(fixture.reportPath(), sample(Instant.now(), 181), courier.csrf()));
            expect(400, courier.post(fixture.reportPath(), sample(Instant.now().plusSeconds(60), 114.31), courier.csrf()));
            var eta = staff.get(fixture.parcelPath() + "/route-estimate");
            expect(200, eta);
            assertEquals("STORED", expect(200, courier.post(fixture.reportPath(), sample, courier.csrf())).path("status").asText());

            assertEquals("NO_CONFIRMED_STOP", expect(200, staff.get(fixture.parcelPath() + "/remaining-route"))
                    .path("routeStatus").asText());
            var response = staff.get(fixture.positionPath());
            assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
            var view = expect(200, response);
            assertEquals("测试配送员", view.path("courierName").asText());
            assertEquals(114.31, view.path("position").path("longitude").asDouble());
            assertTrue(view.path("position").path("capturedAt").asText().endsWith("+08:00"));
            assertTrue(view.path("position").path("receivedAt").asText().endsWith("+08:00"));
            assertSameEta(eta.body(), staff.get(fixture.parcelPath() + "/route-estimate").body());

            loginRecipient(owner);
            expect(403, owner.get(fixture.positionPath() + "?details=true"));
            expect(403, owner.get(fixture.routePath()));
            String trackingScope = cache.scope("parcel:" + fixture.parcel());
            redis.opsForValue().set(trackingScope + "0", "{\"method\":null,\"timeline\":[]}", ofSeconds(30));
            var tracking = expect(200, owner.get("/me/parcels/" + fixture.parcel()));
            assertFalse(tracking.path("timeline").isEmpty());
            assertEquals(2, redis.keys(trackingScope + "*").size());
            var repeated = expect(200, owner.get("/me/parcels/" + fixture.parcel()));
            assertSameEta(tracking.path("eta"), repeated.path("eta"));
            var trackingCopy = ((tools.jackson.databind.node.ObjectNode) tracking.deepCopy());
            var repeatedCopy = ((tools.jackson.databind.node.ObjectNode) repeated.deepCopy());
            trackingCopy.remove("eta");
            repeatedCopy.remove("eta");
            assertEquals(trackingCopy, repeatedCopy);
            expect(404, owner.get("/me/parcels/" + foreign.parcel()));
            for (String field : new String[]{"position", "longitude", "latitude", "courierName", "capturedAt"}) {
                assertTrue(tracking.findValues(field).isEmpty(), field);
            }

            expect(200, courier.post(fixture.parcelPath() + "/delivery-attempts",
                    Map.of("reasonCode", "ACCESS_BLOCKED"), courier.csrf(), "presence-attempt"));
            assertFalse(trackingScope.equals(cache.scope("parcel:" + fixture.parcel())));
            assertTrue(expect(200, owner.get("/me/parcels/" + fixture.parcel())).path("timeline")
                    .toString().contains("DELIVERY_FAILED"));
            var afterAttempt = expect(200, staff.get(fixture.positionPath()));
            assertEquals("NOT_IN_DELIVERY", afterAttempt.path("status").asText());
            assertTrue(expect(200, staff.get(fixture.routePath())).path("route").isNull());
            assertTrue(afterAttempt.path("position").isNull());
            assertTrue(Long.parseLong(redis("PTTL", fixture.key())) > 0);
            assertTrue(expect(200, staff.get(fixture.lookupPath())).path("events").toString().contains("DELIVERY_FAILED"));
            var currentTrip = expect(200, courier.get("/staff/me/delivery-trips/current")).path("trip");
            assertFalse(currentTrip.isNull());
            expect(200, staff.post(fixture.parcelPath() + "/station-returns", Map.of(), staff.csrf(), "presence-return"));
            var readyToClose = expect(200, courier.get("/staff/me/delivery-trips/current")).path("trip");
            expect(200, courier.post("/staff/delivery-trips/" + fixture.trip() + "/closures",
                    Map.of("expectedVersion", readyToClose.path("version").asText()), courier.csrf(), "presence-close"));
            expect(404, courier.post(fixture.reportPath(), sample(Instant.now(), 114.32), courier.csrf()));
        }
    }

    @Test
    void realRedisOrdersConcurrentSamplesAndExpiresAtCaptureDeadline() throws Exception {
        var fixture = seed(false);
        try (var courier = login(fixture.courier()); var staff = login(fixture.operator());
             var tasks = Executors.newFixedThreadPool(6)) {
            var csrf = courier.csrf();
            var capture = Instant.now().truncatedTo(ChronoUnit.MILLIS).minusSeconds(3);
            var sample = sample(capture, 114.31);
            assertEquals("STORED", expect(200, courier.post(fixture.reportPath(), sample, csrf)).path("status").asText());
            long expiry = capture.plusSeconds(10).toEpochMilli();
            assertEquals(Long.toString(expiry), redis("PEXPIRETIME", fixture.key()));
            for (var stale : new Instant[]{capture, capture.minusMillis(1), capture.minusSeconds(10)}) {
                var expected = stale.equals(capture.minusSeconds(10)) ? "EXPIRED" : "NOT_NEWER";
                assertEquals(expected, expect(200, courier.post(fixture.reportPath(), sample(stale, 1), csrf))
                        .path("status").asText());
                assertEquals(Long.toString(expiry), redis("PEXPIRETIME", fixture.key()));
            }

            var requests = IntStream.rangeClosed(1, 12).mapToObj(index -> tasks.submit(() ->
                    expect(200, courier.post(fixture.reportPath(), sample(capture.plusMillis(index * 100L), index), csrf))
                            .path("status").asText())).toList();
            assertEquals("STORED", requests.getLast().get(10, TimeUnit.SECONDS));
            for (var request : requests) request.get(10, TimeUnit.SECONDS);
            assertEquals(12, expect(200, staff.get(fixture.positionPath())).path("position").path("longitude").asInt());
            assertEquals(Long.toString(expiry + 1200), redis("PEXPIRETIME", fixture.key()));
            await().atMost(ofSeconds(12)).until(() -> "0".equals(redis("EXISTS", fixture.key())));
            assertEquals("UNAVAILABLE", expect(200, staff.get(fixture.positionPath())).path("status").asText());
        }
    }

    @Test
    void redisTimeoutDegradesOnlyLocation() throws Exception {
        var fixture = seed(false);
        try (var courier = login(fixture.courier()); var staff = login(fixture.operator())) {
            var csrf = courier.csrf();
            var sample = sample(Instant.now(), 114.31);
            expect(200, courier.post(fixture.reportPath(), sample, csrf));
            var eta = staff.get(fixture.parcelPath() + "/route-estimate");
            expect(200, eta);
            assertEquals("OK", redis("CLIENT", "PAUSE", "6500", "ALL"));
            var view = expect(200, staff.get(fixture.positionPath()));
            assertEquals("UNAVAILABLE", view.path("status").asText());
            assertTrue(view.path("position").isNull());
            expect(503, courier.post(fixture.reportPath(), sample, csrf));
            expect(200, staff.get(fixture.lookupPath()));
            assertSameEta(eta.body(), staff.get(fixture.parcelPath() + "/route-estimate").body());
            expect(200, staff.get("/system/health"));
            assertEquals("PONG", redis("PING"));
        }
    }

    @Test
    void orderedSegmentsMapFallbackAndCommittedStopProgress() throws Exception {
        var fixture = seed(false);
        long a1 = addParcel(fixture), a2 = addParcel(fixture), b = addParcel(fixture);
        var aStop = stop("A", 114.32, a1, a2);
        var bStop = stop("B", 114.33, b);
        var target = stop("目标", 114.34, fixture.parcel());
        try (var courier = login(fixture.courier()); var staff = login(fixture.operator())) {
            MAP.calls.clear();
            confirm(courier, fixture, "0", List.of(aStop, bStop, target));
            expect(200, courier.post(fixture.reportPath(), sample(Instant.now(), 114.3100004), courier.csrf()));
            var expiry = redis("PEXPIRETIME", fixture.key());
            var eta = staff.get(fixture.parcelPath() + "/route-estimate").body();
            expect(200, staff.get(fixture.lookupPath()));
            assertEquals(2, expect(200, staff.get(fixture.positionPath())).path("remainingStops").asInt());
            assertTrue(MAP.calls.isEmpty());
            assertEquals("合成区样例路8号", expect(200, staff.get(fixture.positionPath() + "?details=true"))
                    .path("nearbyAddress").asText());
            assertEquals(List.of("/v3/assistant/coordinate/convert:114.310000,30.620000",
                    "/v3/geocode/regeo:115.310000,30.620000"), MAP.calls);

            MAP.calls.clear();
            var response = staff.get(fixture.routePath());
            assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
            var result = expect(200, response);
            assertEquals("AVAILABLE", result.path("routeStatus").asText());
            var route = result.path("route");
            assertEquals(4000, route.path("distanceMeters").asLong());
            assertEquals(900, route.path("roadSeconds").asLong());
            assertEquals("1", route.path("routeVersion").asText());
            assertEquals(result.path("progress").path("position").path("capturedAt"), route.path("capturedAt"));
            assertTrue(route.path("calculatedAt").asText().endsWith("+08:00"));
            assertEquals(List.of(
                    "/v3/assistant/coordinate/convert:114.310000,30.620000|114.320000,30.620000|114.330000,30.620000|114.340000,30.620000",
                    "/v5/direction/electrobike:115.310000,30.620000>115.320000,30.620000",
                    "/v5/direction/electrobike:115.320000,30.620000>115.330000,30.620000",
                    "/v5/direction/electrobike:115.330000,30.620000>115.340000,30.620000"), MAP.calls);
            MAP.failAddress = true;
            var details = expect(200, staff.get(fixture.positionPath() + "?details=true"));
            assertTrue(details.path("nearbyAddress").isNull());
            assertTrue(details.path("position").isObject());
            MAP.failAddress = false;
            MAP.missingCost = true;
            var unavailable = expect(200, staff.get(fixture.routePath()));
            MAP.missingCost = false;
            assertEquals("MAP_UNAVAILABLE", unavailable.path("routeStatus").asText());
            assertEquals(2, unavailable.path("progress").path("remainingStops").asInt());
            assertTrue(unavailable.path("progress").path("position").isObject());
            assertEquals(expiry, redis("PEXPIRETIME", fixture.key()));
            assertSameEta(eta, staff.get(fixture.parcelPath() + "/route-estimate").body());

            deliver(courier, a1);
            assertEquals(2, expect(200, staff.get(fixture.positionPath())).path("remainingStops").asInt());
            deliver(courier, a2);
            assertEquals(1, expect(200, staff.get(fixture.positionPath())).path("remainingStops").asInt());
            expect(200, courier.post(fixture.orderPath() + "/skips", Map.of("expectedRouteVersion", "1", "stopNo", 2),
                    courier.csrf(), "skip-b"));
            assertEquals(0, expect(200, staff.get(fixture.positionPath())).path("remainingStops").asInt());
            confirm(courier, fixture, "1", List.of(bStop, target));
            assertEquals(1, expect(200, staff.get(fixture.positionPath())).path("remainingStops").asInt());

            MAP.calls.clear();
            confirm(courier, fixture, "2", List.of(bStop, Map.of("displayName", "缺坐标",
                    "parcelIds", List.of(Long.toString(fixture.parcel())))));
            var missing = expect(200, staff.get(fixture.routePath()));
            assertEquals("MAP_UNAVAILABLE", missing.path("routeStatus").asText());
            assertTrue(MAP.calls.isEmpty());
        } finally {
            MAP.failAddress = false;
            MAP.missingCost = false;
        }
    }

    @Test
    void rejectsInFlightRouteAfterOrderSkipNewPointExpiryAndDelivery() throws Exception {
        var fixture = seed(false);
        long a = addParcel(fixture);
        var aStop = stop("A", 114.32, a);
        var target = stop("目标", 114.34, fixture.parcel());
        try (var courier = login(fixture.courier()); var staff = login(fixture.operator())) {
            confirm(courier, fixture, "0", List.of(aStop, target));
            expect(200, courier.post(fixture.reportPath(), sample(Instant.now(), 114.31), courier.csrf()));

            MAP.onSegment.set(() -> confirm(courier, fixture, "1", List.of(target, aStop)));
            assertEquals(0, assertStale(staff, fixture).path("remainingStops").asInt());
            confirm(courier, fixture, "2", List.of(aStop, target));
            MAP.onSegment.set(() -> expect(200, courier.post(fixture.orderPath() + "/skips",
                    Map.of("expectedRouteVersion", "3", "stopNo", 1), courier.csrf(), "skip-in-flight")));
            assertEquals(0, assertStale(staff, fixture).path("remainingStops").asInt());

            MAP.onSegment.set(() -> expect(200, courier.post(fixture.reportPath(), sample(Instant.now(), 114.35), courier.csrf())));
            assertEquals(114.35, assertStale(staff, fixture).path("position").path("longitude").asDouble());
            MAP.onSegment.set(() -> assertEquals("1", redis("PEXPIREAT", fixture.key(), "1")));
            assertTrue(assertStale(staff, fixture).path("position").isNull());
            assertEquals("NO_POSITION", expect(200, staff.get(fixture.routePath())).path("routeStatus").asText());

            expect(200, courier.post(fixture.reportPath(), sample(Instant.now(), 114.31), courier.csrf()));
            MAP.onSegment.set(() -> deliver(courier, fixture.parcel()));
            var delivered = assertStale(staff, fixture);
            assertEquals("NOT_IN_DELIVERY", delivered.path("status").asText());
            assertTrue(delivered.path("remainingStops").isNull());
        } finally {
            MAP.onSegment.set(null);
        }
    }

    private static tools.jackson.databind.JsonNode assertStale(AuthHttpClient staff, Fixture fixture) throws Exception {
        var result = expect(200, staff.get(fixture.routePath()));
        assertEquals("STALE", result.path("routeStatus").asText(), result::toString);
        assertTrue(result.path("route").isNull());
        assertNull(MAP.failure.getAndSet(null));
        return result.path("progress");
    }

    private static Map<String, Object> stop(String label, double longitude, long... parcels) {
        return Map.of("displayName", label, "parcelIds", java.util.Arrays.stream(parcels).mapToObj(Long::toString).toList(),
                "coordinates", Map.of("longitude", longitude, "latitude", 30.62));
    }

    private static void confirm(AuthHttpClient courier, Fixture fixture, String version,
                                List<Map<String, Object>> stops) throws Exception {
        expect(200, courier.post(fixture.orderPath(), Map.of("expectedRouteVersion", version, "stops", stops),
                courier.csrf(), "confirm-" + version));
    }

    private static void deliver(AuthHttpClient courier, long parcel) throws Exception {
        expect(200, courier.post("/staff/parcels/" + parcel + "/delivery-results", Map.of(), courier.csrf(), "deliver-" + parcel));
    }

    private long addParcel(Fixture fixture) {
        long parcel = id(jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, stage, holder_kind, holder_worker_id, created_at, updated_at)
                SELECT network_id, :waybill, stage, holder_kind, holder_worker_id, created_at, updated_at
                FROM parcel WHERE id = :original
                """).param("waybill", "PRESENCE-" + UUID.randomUUID()).param("original", fixture.parcel()));
        long event = id(jdbc.sql("""
                INSERT INTO parcel_event (parcel_id, event_type, actor_employee_id, actor_unit_id,
                                          operation_receipt_id, occurred_at, details)
                SELECT :parcel, e.event_type, e.actor_employee_id, e.actor_unit_id, e.operation_receipt_id, e.occurred_at, e.details
                FROM trip_parcel tp JOIN parcel_event e ON e.id = tp.received_event_id WHERE tp.parcel_id = :original
                """).param("parcel", parcel).param("original", fixture.parcel()));
        jdbc.sql("INSERT INTO trip_parcel (trip_id, parcel_id, received_event_id) VALUES (:trip, :parcel, :event)")
                .param("trip", fixture.trip()).param("parcel", parcel).param("event", event).update();
        jdbc.sql("""
                INSERT INTO delivery_agreement (parcel_id, method, home_address, confirmation_source, confirmed_at)
                VALUES (:parcel, 'HOME', '合成地址', 'SYNTHETIC', :now)
                """).param("parcel", parcel).param("now", BeijingTime.now()).update();
        return parcel;
    }

    @FunctionalInterface
    private interface MapCallback {
        void run() throws Exception;
    }

    private static final class MapStub {
        final HttpServer server;
        final List<String> calls = new CopyOnWriteArrayList<>();
        final AtomicReference<MapCallback> onSegment = new AtomicReference<>();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        volatile boolean missingCost;
        volatile boolean failAddress;

        MapStub() {
            try {
                server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                server.createContext("/", exchange -> {
                    String path = exchange.getRequestURI().getPath();
                    var query = new LinkedHashMap<String, String>();
                    for (String entry : exchange.getRequestURI().getRawQuery().split("&")) {
                        var pair = entry.split("=", 2);
                        query.put(pair[0], URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
                    }
                    String body;
                    try {
                        assertEquals("local-stub", query.get("key"));
                        assertEquals("json", query.get("output"));
                        body = response(path, query);
                    } catch (Exception | AssertionError ex) {
                        failure.set(ex);
                        body = "{\"status\":\"0\"}";
                    }
                    var bytes = body.getBytes(StandardCharsets.UTF_8);
                    try (exchange) {
                        exchange.sendResponseHeaders(200, bytes.length);
                        exchange.getResponseBody().write(bytes);
                    }
                });
                server.start();
            } catch (IOException ex) {
                throw new ExceptionInInitializerError(ex);
            }
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        private String response(String path, Map<String, String> query) throws Exception {
            return switch (path) {
                case "/v3/assistant/coordinate/convert" -> {
                    assertEquals("gps", query.get("coordsys"));
                    var locations = query.get("locations");
                    calls.add(path + ":" + locations);
                    yield """
                            {"status":"1","locations":"%s"}
                            """.formatted(locations.replace("114.", "115.").replace('|', ';'));
                }
                case "/v3/geocode/regeo" -> {
                    assertEquals("base", query.get("extensions"));
                    calls.add(path + ":" + query.get("location"));
                    yield failAddress ? """
                            {"status":"0"}
                            """ : """
                            {"status":"1","regeocode":{"addressComponent":{"city":[],"district":"合成区",
                              "streetNumber":{"street":"样例路","number":"8号"}}}}
                            """;
                }
                case "/v5/direction/electrobike" -> {
                    assertEquals("cost", query.get("show_fields"));
                    calls.add(path + ":" + query.get("origin") + ">" + query.get("destination"));
                    var callback = onSegment.getAndSet(null);
                    if (callback != null) callback.run();
                    boolean middle = query.get("destination").startsWith("115.330000,");
                    yield missingCost ? """
                            {"status":"1","route":{"paths":[{"distance":"1000"}]}}
                            """ : """
                            {"status":"1","route":{"paths":[{"distance":"%d","cost":{"duration":"%d"}}]}}
                            """.formatted(middle ? 2000 : 1000, middle ? 420 : 240);
                }
                default -> throw new AssertionError(path);
            };
        }
    }

    private static Map<String, Object> sample(Instant captured, double longitude) {
        return Map.of("longitude", longitude, "latitude", 30.62, "accuracyMeters", 8,
                "coordinateSystem", "WGS84", "capturedAt", captured.toString());
    }

    private static String redis(String... args) throws Exception {
        var command = new String[args.length + 1];
        command[0] = "redis-cli";
        System.arraycopy(args, 0, command, 1, args.length);
        var result = REDIS.execInContainer(command);
        assertEquals(0, result.getExitCode(), result.getStderr());
        return result.getStdout().strip();
    }

    private AuthHttpClient login(String user) throws Exception {
        var client = new AuthHttpClient(port);
        expect(200, client.login(user, PASSWORD));
        return client;
    }

    private void loginRecipient(AuthHttpClient owner) throws Exception {
        String phone = "+8610000000101";
        var challenge = expect(202, owner.post("/recipient-auth/otp-challenges", Map.of("phone", phone), owner.csrf()))
                .path("challengeId").asText();
        long account = jdbc.sql("SELECT id FROM recipient_account WHERE normalized_phone = :phone")
                .param("phone", phone).query(Long.class).single();
        String code = Files.readString(INBOX.resolve(account + ".txt")).strip();
        expect(200, owner.post("/recipient-auth/login",
                Map.of("phone", phone, "challengeId", challenge, "code", code), owner.csrf()));
    }

    private Fixture seed(boolean recipient) {
        String waybill = "PRESENCE-" + UUID.randomUUID();
        String courier = "courier-" + waybill;
        String operator = "operator-" + waybill;
        var now = BeijingTime.now();
        var hash = passwords.encode(PASSWORD);
        long unit = id(jdbc.sql("INSERT INTO org_unit (kind, code, name, timezone) VALUES ('NETWORK', :code, '测试网点', 'Asia/Shanghai')")
                .param("code", waybill.substring(0, 25)));
        long worker = id(jdbc.sql("""
                INSERT INTO worker_profile (unit_id, worker_no, kind, display_name)
                VALUES (:unit, 'courier', 'NETWORK_COURIER', '测试配送员')
                """).param("unit", unit));
        long employee = id(jdbc.sql("""
                INSERT INTO employee_account (unit_id, worker_id, login_name, password_hash, role_code, must_change_password)
                VALUES (:unit, :worker, :login, :hash, 'NETWORK_COURIER', FALSE)
                """).param("unit", unit).param("worker", worker).param("login", courier).param("hash", hash));
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, login_name, password_hash, role_code, must_change_password)
                VALUES (:unit, :login, :hash, 'NETWORK_OPERATOR', FALSE)
                """).param("unit", unit).param("login", operator).param("hash", hash).update();
        long shift = id(jdbc.sql("""
                INSERT INTO duty_shift (unit_id, service_date, code, starts_at, ends_at)
                VALUES (:unit, :date, 'PRESENCE', :start, :end)
                """).param("unit", unit).param("date", now.toLocalDate())
                .param("start", now.minusHours(1)).param("end", now.plusHours(1)));
        long trip = id(jdbc.sql("""
                INSERT INTO delivery_trip (origin_unit_id, worker_id, shift_id, opened_at)
                VALUES (:unit, :worker, :shift, :now)
                """).param("unit", unit).param("worker", worker).param("shift", shift).param("now", now));
        long parcel = id(jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, stage, holder_kind, holder_worker_id,
                                    recipient_phone, created_at, updated_at)
                VALUES (:unit, :waybill, 'OUT_FOR_DELIVERY', 'WORKER', :worker, :phone, :now, :now)
                """).param("unit", unit).param("waybill", waybill).param("worker", worker)
                .param("phone", recipient ? "10000000101" : null).param("now", now));
        long operation = id(jdbc.sql("""
                INSERT INTO operation_receipt (actor_type, actor_id, command, operation_key, request_hash, result, committed_at)
                VALUES ('EMPLOYEE', :actor, 'COURIER_PICKUP', 'seed', UNHEX(SHA2('seed', 256)), '{}', :now)
                """).param("actor", employee).param("now", now));
        long event = id(jdbc.sql("""
                INSERT INTO parcel_event (parcel_id, event_type, actor_employee_id, actor_unit_id,
                                          operation_receipt_id, occurred_at, details)
                VALUES (:parcel, 'COURIER_PICKED_UP', :actor, :unit, :op, :now, '{}')
                """).param("parcel", parcel).param("actor", employee).param("unit", unit).param("op", operation).param("now", now));
        jdbc.sql("INSERT INTO trip_parcel (trip_id, parcel_id, received_event_id) VALUES (:trip, :parcel, :event)")
                .param("trip", trip).param("parcel", parcel).param("event", event).update();
        jdbc.sql("""
                INSERT INTO delivery_agreement (parcel_id, method, home_address, confirmation_source, confirmed_at)
                VALUES (:parcel, 'HOME', '合成地址', 'SYNTHETIC', :now)
                """).param("parcel", parcel).param("now", now).update();
        return new Fixture(waybill, courier, operator, trip, parcel);
    }

    private static long id(JdbcClient.StatementSpec insert) {
        var key = new org.springframework.jdbc.support.GeneratedKeyHolder();
        insert.update(key, "id");
        return key.getKey().longValue();
    }

    record Fixture(String waybill, String courier, String operator, long trip, long parcel) {
        String parcelPath() { return "/staff/parcels/" + parcel; }
        String positionPath() { return parcelPath() + "/trip-position"; }
        String routePath() { return parcelPath() + "/remaining-route"; }
        String orderPath() { return "/staff/delivery-trips/" + trip + "/stop-orders"; }
        String reportPath() { return "/staff/delivery-trips/" + trip + "/positions"; }
        String lookupPath() { return "/staff/parcels?waybillNo=" + waybill; }
        String key() { return "delivery:presence:" + trip; }
    }
}
