package org.example.delivery;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.example.delivery.eta.TripEta;
import org.example.delivery.eta.TripRoutes;
import org.example.delivery.eta.TripRoutes.StopRequest;
import org.example.delivery.fulfillment.CourierDelivery;
import org.example.delivery.fulfillment.CourierPickups;
import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import static org.example.delivery.AuthHttpClient.expect;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("recipient-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "spring.flyway.target=17.1")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TripEtaMySqlTests {
    @Autowired JdbcClient jdbc;
    @Autowired DataSource dataSource;
    @Autowired TripRoutes routes;
    @Autowired TripEta eta;
    @Autowired CourierDelivery delivery;
    @Autowired ObjectMapper json;
    @Autowired PlatformTransactionManager transactions;
    @Autowired CourierPickups pickups;
    @Autowired PasswordEncoder passwords;
    @LocalServerPort int port;
    private static Path inbox;

    @DynamicPropertySource
    static void demoSettings(DynamicPropertyRegistry properties) throws IOException {
        inbox = Files.createTempDirectory("trip-eta-otp-");
        properties.add("delivery.recipient.demo-inbox", () -> inbox.toString());
    }

    @AfterAll
    void cleanInbox() throws IOException {
        try (var files = Files.newDirectoryStream(inbox)) {
            for (var file : files) {
                Files.delete(file);
            }
        }
        Files.delete(inbox);
    }

    private Fixture legacy;
    private long target;

    @BeforeAll
    void upgradeExistingOpenTrip() {
        legacy = fixture();
        target = parcel(legacy);
        Flyway.configure().dataSource(dataSource).load().migrate();
    }

    @Test
    void upgradesExistingTripAndCountsStopsThenInvalidatesOnReorderAndSkip() {
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM flyway_schema_history WHERE version = '18' AND success = 1
                """).query(Integer.class).single());
        assertTrue(eta.current(legacy.trip(), target).isEmpty());
        assertEquals(0L, jdbc.sql("SELECT route_version FROM delivery_trip WHERE id = :trip")
                .param("trip", legacy.trip()).query(Long.class).single());

        long first = parcel(legacy);
        long sameStop = parcel(legacy);
        long second = parcel(legacy);
        long third = parcel(legacy);
        seedHistory(legacy, legacy.area(), BeijingTime.now().minusHours(4));

        var order = List.of(new StopRequest("楼栋", List.of(first, sameStop)), stop(second), stop(third), stop(target));
        assertEquals(1L, routes.confirm(legacy.courier(), legacy.trip(), 0, order, "confirm").routeVersion());
        assertEquals(1L, routes.confirm(legacy.courier(), legacy.trip(), 0, order, "confirm").routeVersion());
        assertThrows(ApiProblems.Failure.class,
                () -> routes.confirm(legacy.courier(), legacy.trip(), 0, order, "stale"));
        assertThrows(ApiProblems.Failure.class,
                () -> routes.skip(fixture().courier(), legacy.trip(), 1, 1, "foreign"));
        var estimate = eta.current(legacy.trip(), target).orElseThrow();
        assertEquals(3, estimate.remainingStops());
        assertEquals(1L, estimate.routeVersion());
        assertEquals("WIDE", estimate.fallbackLevel());
        assertEquals(ZoneOffset.ofHours(8), estimate.calculatedAt().getOffset());
        assertEquals(ZoneOffset.ofHours(8), estimate.from().getOffset());
        assertTrue(estimate.until().isAfter(estimate.from()));
        assertEquals(4, estimate.basis().path("stopNo").asInt());
        assertEquals(5, estimate.basis().path("wideSampleCount").asInt());
        assertEquals(eta.current(legacy.trip(), first).orElseThrow().from(),
                eta.current(legacy.trip(), sameStop).orElseThrow().from());
        assertThrows(DuplicateKeyException.class, () -> jdbc.sql("""
                INSERT INTO eta_estimate (trip_id, route_version, parcel_id, calculated_at, remaining_stops,
                                          availability_status, fallback_level, basis_json)
                VALUES (:trip, 1, :parcel, NOW(6), 0, 'UNAVAILABLE', 'UNAVAILABLE', '{}')
                """).param("trip", legacy.trip()).param("parcel", target).update());

        var reordered = List.of(stop(second), stop(target), order.getFirst(), stop(third));
        assertEquals(2L, routes.confirm(legacy.courier(), legacy.trip(), 1, reordered, "reorder").routeVersion());
        assertEquals(5, countSuperseded(legacy.trip(), 1));
        assertEquals(1, eta.current(legacy.trip(), target).orElseThrow().remainingStops());
        routes.skip(legacy.courier(), legacy.trip(), 2, 1, "skip");
        assertTrue(eta.current(legacy.trip(), second).isEmpty());
        assertEquals(0, eta.current(legacy.trip(), target).orElseThrow().remainingStops());
        assertEquals(5, countSuperseded(legacy.trip(), 2));
    }

    @Test
    void fulfillsMultiParcelStopAndRecordsOnlyActualDeliverySegments() {
        var f = fixture();
        long first = parcel(f);
        long sameStop = parcel(f);
        long second = parcel(f);
        long target = parcel(f);
        long afterTarget = parcel(f);
        routes.confirm(f.courier(), f.trip(), 0,
                List.of(new StopRequest("楼栋", List.of(first, sameStop)), stop(second), stop(target), stop(afterTarget)),
                "confirm");
        assertEquals("UNAVAILABLE", eta.current(f.trip(), target).orElseThrow().status());
        assertNull(eta.current(f.trip(), target).orElseThrow().from());

        var tx = new TransactionTemplate(transactions);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.executeWithoutResult(status -> {
            delivery.deliver(f.courier(), first, "rolled-back");
            assertTrue(eta.current(f.trip(), first).isEmpty());
            status.setRollbackOnly();
        });
        assertTrue(eta.current(f.trip(), first).isPresent());
        assertEquals(0, countSuperseded(f.trip(), 1));

        delivery.deliver(f.courier(), first, "deliver-first");
        assertTrue(eta.current(f.trip(), first).isEmpty());
        awaitEstimate(f, target, 2);
        assertEquals("PENDING", stopState(f, 1));

        delivery.deliver(f.courier(), sameStop, "deliver-same");
        awaitEstimate(f, target, 1);
        assertEquals("COMPLETED", stopState(f, 1));
        assertEquals(0, segmentCount(f.trip()));

        // Age the first real handoff to make the second leg deterministic without sleeping.
        jdbc.sql("UPDATE trip_stop SET completed_at = :previous WHERE trip_id = :trip AND stop_no = 1")
                .param("previous", BeijingTime.now().minusMinutes(3)).param("trip", f.trip()).update();
        delivery.deliver(f.courier(), second, "deliver-second");
        awaitEstimate(f, target, 0);
        assertEquals("COMPLETED", stopState(f, 2));
        assertEquals(1, segmentCount(f.trip()));

        delivery.fail(f.courier(), target, json.getNodeFactory().stringNode("ACCESS_BLOCKED"), "failed");
        assertTrue(eta.current(f.trip(), target).isEmpty());
        assertEquals("SKIPPED", stopState(f, 3));
        awaitEstimate(f, afterTarget, 0);
        int supersededBeforeReturn = countSuperseded(f.trip(), 1);
        delivery.receive(f.operator(), target, "return");
        awaitEstimate(f, afterTarget, 0);
        assertTrue(countSuperseded(f.trip(), 1) > supersededBeforeReturn);
        assertTrue(eta.current(f.trip(), target).isEmpty());
        assertEquals("STATION_RETURNED", jdbc.sql("SELECT stage FROM parcel WHERE id = :parcel")
                .param("parcel", target).query(String.class).single());
        assertEquals(1, segmentCount(f.trip()));
    }

    @Test
    void deliveryAndRefreshProceedWhileReorderWaitsOnAnotherParcel() throws Exception {
        var f = fixture();
        long first = parcel(f);
        long target = parcel(f);
        routes.confirm(f.courier(), f.trip(), 0, List.of(stop(first), stop(target)), "confirm");
        var executor = Executors.newFixedThreadPool(2);
        try {
            var tx = new TransactionTemplate(transactions);
            tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
            var reorder = tx.execute(status -> {
                jdbc.sql("SELECT id FROM parcel WHERE id = :parcel FOR UPDATE")
                        .param("parcel", target).query(Long.class).single();
                var pendingReorder = executor.submit(() ->
                        routes.confirm(f.courier(), f.trip(), 1, List.of(stop(target)), "reorder"));
                var delivered = executor.submit(() -> delivery.deliver(f.courier(), first, "deliver"));
                assertDoesNotThrow(() -> assertEquals("DELIVERED", delivered.get(10, TimeUnit.SECONDS).parcelStage()));
                awaitEstimate(f, target, 0);
                assertFalse(pendingReorder.isDone());
                return pendingReorder;
            });
            assertEquals(2L, reorder.get(10, TimeUnit.SECONDS).routeVersion());
            assertTrue(eta.current(f.trip(), first).isEmpty());
            assertEquals(2L, eta.current(f.trip(), target).orElseThrow().routeVersion());
            assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM eta_estimate WHERE trip_id = :trip AND superseded_at IS NULL")
                    .param("trip", f.trip()).query(Integer.class).single());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void httpSharesCurrentEstimateAndRejectsForeignReadsWithoutWrites() throws Exception {
        String phone = "+8610000000101";
        var f = fixture();
        long first = parcel(f);
        long target = parcel(f);
        jdbc.sql("UPDATE parcel SET recipient_phone = :phone WHERE id = :parcel")
                .param("phone", phone.substring(3)).param("parcel", target).update();
        seedHistory(f, f.area(), BeijingTime.now().minusHours(4));

        try (var courier = browserFor(f.courier()); var staff = browserFor(f.operator());
             var foreign = browserFor(fixture().operator()); var otherCourier = browserFor(fixture().courier());
             var owner = new AuthHttpClient(port); var other = new AuthHttpClient(port)) {
            loginRecipient(owner, phone);
            loginRecipient(other, "+8610000000102");
            String order = "/staff/delivery-trips/" + f.trip() + "/stop-orders";
            String internal = "/staff/parcels/" + target + "/route-estimate";
            String personal = "/me/parcels/" + target;
            var empty = expect(200, staff.get(internal));
            assertEquals("UNAVAILABLE", empty.path("availabilityStatus").asText());
            var initialRoute = expect(200, courier.get(order));
            assertEquals("0", initialRoute.path("routeVersion").asText());
            assertEquals(2, initialRoute.path("unassigned").size());
            expect(403, staff.get(order));
            expect(404, otherCourier.get(order));
            expect(404, otherCourier.get(internal));
            expect(404, foreign.get(internal));
            var denied = other.get(personal);
            var missing = other.get("/me/parcels/" + Long.MAX_VALUE);
            var problem = expect(404, denied);
            expect(404, missing);
            assertEquals("RESOURCE_NOT_FOUND", problem.path("code").asText());
            assertEquals(missing.body(), denied.body());
            assertFalse(problem.has("requestId"));
            assertTrue(denied.headers().firstValue("X-Request-Id").isPresent());
            assertTrue(estimateRows(f.trip()).isEmpty());

            var stops = List.of(httpStop(first), httpStop(target));
            var confirmation = Map.of("expectedRouteVersion", "0", "stops", stops);
            expect(404, otherCourier.post(order, confirmation, otherCourier.csrf(), "foreign"));
            assertEquals("1", expect(200, courier.post(order, confirmation, courier.csrf(), "confirm"))
                    .path("routeVersion").asText());
            var estimate = expect(200, staff.get(internal));
            assertEquals("1", estimate.path("routeVersion").asText());
            assertEquals("AVAILABLE", estimate.path("availabilityStatus").asText());
            assertEquals(1, estimate.path("remainingStops").asInt());
            assertTrue(estimate.path("basis").isObject());
            assertTrue(estimate.path("etaFrom").asText().endsWith("+08:00"));
            assertSharedEstimate(estimate, expect(200, owner.get(personal)).path("eta"));

            var beforeDenial = estimateRows(f.trip());
            assertEquals(2, beforeDenial.size());
            expect(404, foreign.get(internal));
            expect(404, other.get(personal));
            assertEquals(beforeDenial, estimateRows(f.trip()));

            var reordered = List.of(httpStop(target), httpStop(first));
            assertEquals("2", expect(200, courier.post(order, Map.of("expectedRouteVersion", "1", "stops", reordered),
                    courier.csrf(), "reorder")).path("routeVersion").asText());
            expect(409, courier.post(order, confirmation, courier.csrf(), "stale"));
            assertEquals(2, countSuperseded(f.trip(), 1));
            var updated = expect(200, staff.get(internal));
            assertEquals("2", updated.path("routeVersion").asText());
            assertEquals(0, updated.path("remainingStops").asInt());
            assertSharedEstimate(updated, expect(200, owner.get(personal)).path("eta"));

            expect(200, courier.post(order + "/skips", Map.of("expectedRouteVersion", "2", "stopNo", 2),
                    courier.csrf(), "skip"));
            assertTrue(eta.current(f.trip(), first).isEmpty());
            var routeAfterSkip = expect(200, courier.get(order));
            assertEquals("2", routeAfterSkip.path("routeVersion").asText());
            assertEquals(Long.toString(target), routeAfterSkip.at("/stops/0/parcels/0/parcelId").asText());
            assertEquals("SKIPPED", routeAfterSkip.at("/stops/1/state").asText());

            var delivered = expect(200, courier.post("/staff/parcels/" + target + "/delivery-results", Map.of(),
                    courier.csrf(), "deliver"));
            var deliveredStaff = expect(200, staff.get(internal));
            var deliveredOwner = expect(200, owner.get(personal));
            assertTrue(deliveredStaff.path("etaFrom").isNull());
            assertTrue(deliveredOwner.path("eta").isNull());
            assertEquals(delivered.path("occurredAt"), deliveredStaff.path("actualDelivery").path("deliveredAt"));
            assertEquals(deliveredStaff.path("actualDelivery"), deliveredOwner.path("actualDelivery"));
            assertEquals("测试地址", deliveredOwner.path("actualDelivery").path("destination").asText());
            assertTrue(eta.current(f.trip(), target).isEmpty());
        }
    }

    @Test
    void loadReturnAndCloseTripSupersedePersistedEstimates() {
        var f = fixture();
        long parcel = parcel(f);
        routes.confirm(f.courier(), f.trip(), 0, List.of(stop(parcel)), "confirm");
        String waybill = jdbc.sql("SELECT waybill_no FROM parcel WHERE id = :id").param("id", parcel)
                .query(String.class).single();
        var tx = new TransactionTemplate(transactions);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.executeWithoutResult(status -> {
            pickups.loadReturn(f.courier(), f.trip(), json.getNodeFactory().stringNode(waybill), "load-return");
            assertEquals(1, countSuperseded(f.trip(), 1));
            assertTrue(eta.current(f.trip(), parcel).isEmpty());

            // Seed a stale persisted row after the membership settles, before the after-commit refresh can run.
            var version = jdbc.sql("SELECT version FROM delivery_trip WHERE id = :trip")
                    .param("trip", f.trip()).query(String.class).single();
            assertEquals(1, jdbc.sql("UPDATE eta_estimate SET superseded_at = NULL WHERE trip_id = :trip")
                    .param("trip", f.trip()).update());
            pickups.closeTrip(f.courier(), f.trip(), json.getNodeFactory().stringNode(version), "close");
            assertEquals(1, countSuperseded(f.trip(), 1));
        });
        assertEquals("CLOSED", jdbc.sql("SELECT status FROM delivery_trip WHERE id = :trip")
                .param("trip", f.trip()).query(String.class).single());
        assertEquals(1, countSuperseded(f.trip(), 1));
    }

    private List<Map<String, Object>> estimateRows(long trip) {
        return jdbc.sql("SELECT * FROM eta_estimate WHERE trip_id = :trip ORDER BY id")
                .param("trip", trip).query().listOfRows();
    }

    private static Map<String, Object> httpStop(long parcel) {
        return Map.of("displayName", "停靠点", "parcelIds", List.of(Long.toString(parcel)));
    }

    private static void assertSharedEstimate(tools.jackson.databind.JsonNode staff, tools.jackson.databind.JsonNode owner) {
        for (String field : List.of("routeVersion", "calculatedAt", "remainingStops", "etaFrom", "etaUntil",
                "availabilityStatus")) {
            assertEquals(staff.path(field), owner.path(field), field);
        }
    }

    private AuthHttpClient browserFor(EmployeePrincipal employee) throws Exception {
        String password = "Eta-Synthetic-Test-001";
        var login = jdbc.sql("SELECT login_name FROM employee_account WHERE id = :actor")
                .param("actor", employee.accountId()).query(String.class).single();
        jdbc.sql("UPDATE employee_account SET password_hash = :hash, must_change_password = FALSE WHERE id = :actor")
                .param("hash", passwords.encode(password)).param("actor", employee.accountId()).update();
        var browser = new AuthHttpClient(port);
        expect(200, browser.login(login, password));
        return browser;
    }

    private void loginRecipient(AuthHttpClient browser, String phone) throws Exception {
        String challenge = expect(202, browser.post("/recipient-auth/otp-challenges",
                Map.of("phone", phone), browser.csrf())).path("challengeId").asText();
        long id = jdbc.sql("SELECT id FROM recipient_account WHERE normalized_phone = :phone")
                .param("phone", phone).query(Long.class).single();
        String otp = Files.readString(inbox.resolve(id + ".txt")).strip();
        expect(200, browser.post("/recipient-auth/login",
                Map.of("phone", phone, "challengeId", challenge, "code", otp), browser.csrf()));
    }

    private void awaitEstimate(Fixture f, long parcel, int remaining) {
        await().atMost(Duration.ofSeconds(10)).untilAsserted(
                () -> assertEquals(remaining, eta.current(f.trip(), parcel).map(TripEta.Estimate::remainingStops).orElse(-1)));
    }

    private int countSuperseded(long trip, long version) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM eta_estimate WHERE trip_id = :trip AND route_version = :version
                  AND superseded_at IS NOT NULL
                """).param("trip", trip).param("version", version).query(Integer.class).single();
    }

    private int segmentCount(long trip) {
        return jdbc.sql("SELECT COUNT(segment_seconds) FROM trip_stop WHERE trip_id = :trip")
                .param("trip", trip).query(Integer.class).single();
    }

    private String stopState(Fixture f, int stop) {
        return jdbc.sql("SELECT state FROM trip_stop WHERE trip_id = :trip AND route_version = 1 AND stop_no = :stop")
                .param("trip", f.trip()).param("stop", stop).query(String.class).single();
    }

    private void seedHistory(Fixture f, long area, LocalDateTime time) {
        long history = id(jdbc.sql("""
                INSERT INTO delivery_trip (origin_unit_id, worker_id, shift_id, opened_at, closed_at, status, route_version)
                VALUES (:unit, :worker, :shift, :opened, :at, 'CLOSED', 1)
                """).param("unit", f.courier().unitId()).param("worker", f.courier().workerId())
                .param("shift", f.shift()).param("opened", time.minusHours(1)).param("at", time));
        for (int index = 1; index <= 5; index++) {
            jdbc.sql("""
                    INSERT INTO trip_stop (trip_id, route_version, stop_no, display_name, state, confirmed_at,
                                           completed_at, area_id, multi_parcel, segment_seconds)
                    VALUES (:trip, 1, :stop, '历史样例', 'COMPLETED', :confirmed, :at, :area, FALSE, :seconds)
                    """).param("trip", history).param("stop", index).param("confirmed", time.minusHours(1))
                    .param("at", time.minusMinutes(index)).param("area", area).param("seconds", 60 * index).update();
        }
    }

    private Fixture fixture() {
        var suffix = UUID.randomUUID().toString().substring(0, 8);
        var now = BeijingTime.now();
        long unit = id(jdbc.sql("""
                INSERT INTO org_unit (kind, code, name, timezone) VALUES ('NETWORK', :code, 'ETA 网点', 'Asia/Shanghai')
                """).param("code", "ETA-" + suffix));
        long worker = id(jdbc.sql("""
                INSERT INTO worker_profile (unit_id, worker_no, kind, display_name)
                VALUES (:unit, 'courier', 'NETWORK_COURIER', '测试配送员')
                """).param("unit", unit));
        long area = id(jdbc.sql("""
                INSERT INTO delivery_area (network_id, code, name) VALUES (:unit, 'A', '甲片区')
                """).param("unit", unit));
        long shift = id(jdbc.sql("""
                INSERT INTO duty_shift (unit_id, service_date, code, starts_at, ends_at)
                VALUES (:unit, :day, 'ETA', :start, :end)
                """).param("unit", unit).param("day", now.toLocalDate())
                .param("start", now.minusHours(1)).param("end", now.plusHours(1)));
        long trip = id(jdbc.sql("""
                INSERT INTO delivery_trip (origin_unit_id, worker_id, shift_id, opened_at)
                VALUES (:unit, :worker, :shift, :now)
                """).param("unit", unit).param("worker", worker).param("shift", shift).param("now", now));
        var courier = employee(unit, worker, "NETWORK_COURIER", suffix);
        var operator = employee(unit, null, "NETWORK_OPERATOR", suffix);
        long op = id(jdbc.sql("""
                INSERT INTO operation_receipt (actor_type, actor_id, command, operation_key, request_hash, result, committed_at)
                VALUES ('EMPLOYEE', :actor, 'COURIER_PICKUP', 'seed', UNHEX(SHA2('seed', 256)), '{}', :now)
                """).param("actor", courier.accountId()).param("now", now));
        return new Fixture(courier, operator, trip, area, shift, op);
    }

    private EmployeePrincipal employee(long unit, Long worker, String role, String suffix) {
        long actor = id(jdbc.sql("""
                INSERT INTO employee_account (unit_id, worker_id, login_name, password_hash, role_code)
                VALUES (:unit, :worker, :login, 'test', :role)
                """).param("unit", unit).param("worker", worker).param("login", role + suffix).param("role", role));
        return new EmployeePrincipal(actor, role, unit, "ETA 网点", "Asia/Shanghai", unit, worker, false, 0);
    }

    private long parcel(Fixture f) {
        var now = BeijingTime.now();
        long parcel = id(jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, stage, holder_kind, holder_worker_id,
                                    address_area_id, created_at, updated_at)
                VALUES (:unit, :waybill, 'OUT_FOR_DELIVERY', 'WORKER', :worker, :area, :now, :now)
                """).param("unit", f.courier().unitId()).param("waybill", UUID.randomUUID().toString())
                .param("worker", f.courier().workerId()).param("area", f.area()).param("now", now));
        long event = id(jdbc.sql("""
                INSERT INTO parcel_event (parcel_id, event_type, actor_employee_id, actor_unit_id,
                                          operation_receipt_id, occurred_at, details)
                VALUES (:parcel, 'COURIER_PICKED_UP', :actor, :unit, :op, :now, '{}')
                """).param("parcel", parcel).param("actor", f.courier().accountId())
                .param("unit", f.courier().unitId()).param("op", f.operation()).param("now", now));
        jdbc.sql("INSERT INTO trip_parcel (trip_id, parcel_id, received_event_id) VALUES (:trip, :parcel, :event)")
                .param("trip", f.trip()).param("parcel", parcel).param("event", event).update();
        jdbc.sql("""
                INSERT INTO delivery_agreement (parcel_id, method, home_address, confirmation_source, confirmed_at)
                VALUES (:parcel, 'HOME', '测试地址', 'SYNTHETIC', :now)
                """).param("parcel", parcel).param("now", now).update();
        return parcel;
    }

    private static StopRequest stop(long parcel) {
        return new StopRequest("站点 " + parcel, List.of(parcel));
    }

    private static long id(JdbcClient.StatementSpec insert) {
        var key = new GeneratedKeyHolder();
        insert.update(key, "id");
        return key.getKey().longValue();
    }

    private record Fixture(EmployeePrincipal courier, EmployeePrincipal operator, long trip, long area, long shift,
                           long operation) {}
}
