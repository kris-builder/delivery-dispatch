package org.example.delivery;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.example.delivery.time.BeijingTime;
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
    private static final String PASSWORD = "Synthetic-Presence-01";
    private static final Path INBOX = Path.of("target", "presence-test-otp-" + UUID.randomUUID()).toAbsolutePath();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry properties) {
        properties.add("spring.data.redis.host", REDIS::getHost);
        properties.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        properties.add("delivery.recipient.demo-inbox", INBOX::toString);
    }

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired PasswordEncoder passwords;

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
            expect(404, otherStaff.get(fixture.positionPath()));
            expect(403, courier.get(fixture.positionPath()));
            expect(400, courier.post(fixture.reportPath(), sample(Instant.now(), 181), courier.csrf()));
            expect(400, courier.post(fixture.reportPath(), sample(Instant.now().plusSeconds(60), 114.31), courier.csrf()));
            var eta = staff.get(fixture.parcelPath() + "/route-estimate");
            expect(200, eta);
            assertEquals("STORED", expect(200, courier.post(fixture.reportPath(), sample, courier.csrf())).path("status").asText());

            var response = staff.get(fixture.positionPath());
            assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
            var view = expect(200, response);
            assertEquals("测试配送员", view.path("courierName").asText());
            assertEquals(114.31, view.path("position").path("longitude").asDouble());
            assertTrue(view.path("position").path("capturedAt").asText().endsWith("+08:00"));
            assertTrue(view.path("position").path("receivedAt").asText().endsWith("+08:00"));
            assertEquals(eta.body(), staff.get(fixture.parcelPath() + "/route-estimate").body());

            loginRecipient(owner);
            expect(403, owner.get(fixture.positionPath()));
            var tracking = expect(200, owner.get("/me/parcels/" + fixture.parcel()));
            for (String field : new String[]{"position", "longitude", "latitude", "courierName", "capturedAt"}) {
                assertTrue(tracking.findValues(field).isEmpty(), field);
            }

            expect(200, courier.post(fixture.parcelPath() + "/delivery-attempts",
                    Map.of("reasonCode", "ACCESS_BLOCKED"), courier.csrf(), "presence-attempt"));
            var afterAttempt = expect(200, staff.get(fixture.positionPath()));
            assertEquals("NOT_IN_DELIVERY", afterAttempt.path("status").asText());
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
            assertEquals(eta.body(), staff.get(fixture.parcelPath() + "/route-estimate").body());
            expect(200, staff.get("/system/health"));
            assertEquals("PONG", redis("PING"));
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
        String reportPath() { return "/staff/delivery-trips/" + trip + "/positions"; }
        String lookupPath() { return "/staff/parcels?waybillNo=" + waybill; }
        String key() { return "delivery:presence:" + trip; }
    }
}
