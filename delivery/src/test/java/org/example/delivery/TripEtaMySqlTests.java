package org.example.delivery;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.example.delivery.eta.EtaReplay;
import org.example.delivery.eta.TripEta;
import org.example.delivery.eta.TripRoutes;
import org.example.delivery.eta.TripRoutes.StopRequest;
import org.example.delivery.fulfillment.CourierDelivery;
import org.example.delivery.fulfillment.CourierPickups;
import org.example.delivery.fulfillment.TripPresence;
import org.example.delivery.fulfillment.TripPresence.EtaRoadSignal;
import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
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
import static org.mockito.Mockito.doReturn;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("recipient-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "spring.flyway.target=17.1")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TripEtaMySqlTests {
    @Autowired JdbcClient jdbc;
    @Autowired DataSource dataSource;
    @Autowired TripRoutes routes;
    @Autowired TripEta eta;
    @Autowired EtaReplay replay;
    @Autowired CourierDelivery delivery;
    @Autowired ObjectMapper json;
    @Autowired PlatformTransactionManager transactions;
    @Autowired CourierPickups pickups;
    @Autowired PasswordEncoder passwords;
    @MockitoSpyBean TripPresence presence;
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
    void pickupWithoutRouteImmediatelyServesRecipientAndStaffEstimates() throws Exception {
        var f = fixture();
        long target = parcel(f);
        var now = BeijingTime.now();
        String phone = "+8610000000101";
        long event = jdbc.sql("SELECT received_event_id FROM trip_parcel WHERE parcel_id=:parcel")
                .param("parcel", target).query(Long.class).single();
        jdbc.sql("DELETE FROM trip_parcel WHERE parcel_id=:parcel").param("parcel", target).update();
        jdbc.sql("UPDATE parcel_event SET event_type='INBOUND_RECEIVED' WHERE id=:event").param("event", event).update();
        jdbc.sql("""
                UPDATE parcel SET stage='IN_STATION', holder_kind='NETWORK', holder_unit_id=:unit,
                    holder_worker_id=NULL, recipient_phone=:phone WHERE id=:parcel
                """).param("unit", f.courier().unitId()).param("phone", phone.substring(3)).param("parcel", target).update();
        long batch = id(jdbc.sql("""
                INSERT INTO inbound_batch(network_id,source_system,source_batch_no,source_fingerprint,imported_by,imported_at)
                VALUES (:unit,'SYNTHETIC',:number,UNHEX(SHA2('eta',256)),:actor,:now)
                """).param("unit", f.courier().unitId()).param("number", "ETA-" + UUID.randomUUID())
                .param("actor", f.operator().accountId()).param("now", now));
        jdbc.sql("""
                INSERT INTO inbound_receipt(batch_id,parcel_id,scan_event_id,received_by,received_at,matched_area_id)
                VALUES (:batch,:parcel,:event,:actor,:now,:area)
                """).param("batch", batch).param("parcel", target).param("event", event)
                .param("actor", f.operator().accountId()).param("now", now).param("area", f.area()).update();
        jdbc.sql("INSERT INTO shift_member(shift_id,worker_id,duty_status) VALUES (:shift,:worker,'ON_DUTY')")
                .param("shift", f.shift()).param("worker", f.courier().workerId()).update();
        jdbc.sql("""
                INSERT INTO parcel_authorization(parcel_id,kind,status,unit_id,authorized_worker_id,shift_id,auto_operation_id,valid_until)
                VALUES (:parcel,'HOME_PICKUP','ACTIVE',:unit,:worker,:shift,:operation,:until)
                """).param("parcel", target).param("unit", f.courier().unitId()).param("worker", f.courier().workerId())
                .param("shift", f.shift()).param("operation", f.operation()).param("until", now.plusMinutes(30)).update();
        String waybill = jdbc.sql("SELECT waybill_no FROM parcel WHERE id=:parcel")
                .param("parcel", target).query(String.class).single();
        try (var courier = browserFor(f.courier()); var staff = browserFor(f.operator());
             var recipient = new AuthHttpClient(port)) {
            loginRecipient(recipient, phone);
            expect(201, courier.post("/staff/me/pickups", Map.of("waybillNo", waybill), courier.csrf(), "eta-auto-pickup"));
            var estimate = expect(200, staff.get("/staff/parcels/" + target + "/route-estimate"));
            var ownerEstimate = expect(200, recipient.get("/me/parcels/" + target)).path("eta");
            assertEquals("AVAILABLE", estimate.path("availabilityStatus").asText());
            assertEquals("AVAILABLE", ownerEstimate.path("availabilityStatus").asText());
            assertEquals(0, estimate.path("remainingStops").asInt());
            assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM trip_stop WHERE trip_id=:trip")
                    .param("trip", f.trip()).query(Integer.class).single());
        }
    }

    @Test
    void manualRouteWithoutHistoryReturnsRoughEstimate() throws Exception {
        var f = fixture();
        long target = parcel(f);
        routes.confirm(f.courier(), f.trip(), 0, List.of(stop(target)), "manual-without-history");
        try (var staff = browserFor(f.operator())) {
            var estimate = expect(200, staff.get("/staff/parcels/" + target + "/route-estimate"));
            assertEquals("AVAILABLE", estimate.path("availabilityStatus").asText());
            assertEquals("DEFAULT", estimate.path("fallbackLevel").asText());
            assertEquals("1", estimate.path("routeVersion").asText());
            assertTrue(estimate.path("etaFrom").asText().endsWith("+08:00"));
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
            assertEquals("AVAILABLE", empty.path("availabilityStatus").asText());
            assertTrue(empty.path("etaFrom").asText().endsWith("+08:00"));
            assertEquals("AVAILABLE", expect(200, owner.get(personal)).path("eta").path("availabilityStatus").asText());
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
            assertFalse(estimate.path("basis").has("replayHistory"));
            assertFalse(estimate.path("basis").has("replaySnapshotId"));
            assertTrue(estimate.path("etaFrom").asText().endsWith("+08:00"));
            assertSharedEstimate(estimate, expect(200, owner.get(personal)).path("eta"));

            var at = BeijingTime.fromDatabase(BeijingTime.now());
            doReturn(new EtaRoadSignal(f.trip(), 1, 1, 400, at.minusSeconds(5), at, at.plusMinutes(1)))
                    .when(presence).etaRoadSignal(f.operator().unitId(), target);
            var enhanced = expect(200, staff.get(internal));
            assertEquals("AMAP", enhanced.at("/basis/enhanced/source").asText());
            assertEquals(400, enhanced.at("/basis/enhanced/roadDurationSeconds").asInt());
            var ownerEta = expect(200, owner.get(personal)).path("eta");
            assertEquals("AVAILABLE", ownerEta.path("availabilityStatus").asText());
            assertFalse(ownerEta.has("basis"));
            assertFalse(ownerEta.toString().contains("positionCapturedAt"));
            assertFalse(ownerEta.toString().contains("longitude"));
            doReturn(new EtaRoadSignal(f.trip(), 2, 1, 400, at.minusSeconds(5), at, at.plusMinutes(1)))
                    .when(presence).etaRoadSignal(f.operator().unitId(), target);
            assertEquals(estimate, expect(200, staff.get(internal)));
            doReturn(new EtaRoadSignal(f.trip(), 1, 1, 400, at.minusMinutes(5), at, at.minusSeconds(1)))
                    .when(presence).etaRoadSignal(f.operator().unitId(), target);
            assertEquals(estimate, expect(200, staff.get(internal)));
            doReturn(null).when(presence).etaRoadSignal(f.operator().unitId(), target);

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
        var holdoutDate = jdbc.sql("SELECT DATE(opened_at) FROM delivery_trip WHERE id = :trip")
                .param("trip", f.trip()).query(LocalDate.class).single();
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
        var report = replay.evaluate(f.courier().unitId(), holdoutDate);
        assertEquals(1, report.points().size());
        assertEquals(parcel, report.points().getFirst().parcelId());
        assertEquals(EtaReplay.Bucket.RETURNED, report.points().getFirst().bucket());
        assertEquals(1L, report.buckets().get(EtaReplay.Bucket.RETURNED));
        assertEquals(0L, report.buckets().get(EtaReplay.Bucket.MISSING_DATA));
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

    @BeforeEach
    void clearRecipientChallenges() {
        jdbc.sql("DELETE FROM recipient_login_challenge").update();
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

    @Test
    void replaysCommittedHistoryAcrossDisjointBeijingTripDates() {
        var f = fixture();
        var day = BeijingTime.now().toLocalDate().minusDays(1);
        jdbc.sql("UPDATE delivery_trip SET opened_at = :opened WHERE id = :trip")
                .param("opened", day.atStartOfDay()).param("trip", f.trip()).update();
        var calibrationDate = day.minusDays(1);
        seedHistory(f, f.area(), calibrationDate.atTime(23, 0));
        seedHistory(f, f.area(), day.atTime(23, 0));
        long delivered = parcel(f);
        long pending = parcel(f);
        long returned = parcel(f);
        long missing = parcel(f);
        routes.confirm(f.courier(), f.trip(), 0,
                List.of(stop(delivered), stop(pending), stop(returned), stop(missing)), "replay-confirm");
        var unit = f.courier().unitId();
        var before = replay.evaluate(unit, day);
        assertEquals(before, replay.evaluate(unit, day));
        var point = before.points().stream().filter(p -> p.parcelId() == delivered).findFirst().orElseThrow();
        var t0 = point.at().toLocalDateTime();
        assertFalse(point.at().isBefore(eta.current(f.trip(), delivered).orElseThrow().calculatedAt()));
        assertEquals(1, point.routeVersion());
        assertEquals(0, point.remainingStops());
        assertEquals(1, point.calibrationTrips().size());
        assertEquals(calibrationDate, point.calibrationTrips().getFirst().date());
        assertFalse(point.calibrationTrips().stream().anyMatch(trip -> trip.id() == f.trip()));
        assertEquals(5, point.calibrationSamples());
        assertTrue(before.points().stream().allMatch(p -> p.calibrationSamples() == 5));
        assertTrue(point.at().toLocalDate().isAfter(day));

        replayOutcome(f, delivered, "DELIVERED_TO_RECIPIENT", t0.plusSeconds(120), true);
        replayOutcome(f, returned, "STATION_RETURN_RECEIVED", t0.plusMinutes(4), false);
        replayOutcome(f, missing, "DELIVERED_TO_RECIPIENT", t0.plusMinutes(5), false);
        jdbc.sql("""
                UPDATE trip_stop SET state = 'COMPLETED', completed_at = :later, segment_seconds = 600
                WHERE trip_id = :trip AND route_version = 1 AND stop_no = 1
                """).param("trip", f.trip()).param("later", t0.plusSeconds(120)).update();
        // Backdated history inserted after the prediction must also stay outside its captured inputs.
        seedHistory(f, f.area(), calibrationDate.atTime(21, 0));
        seedHistory(f, f.area(), t0.plusHours(2));
        routes.confirm(f.courier(), f.trip(), 1, List.of(stop(pending)), "replay-reorder");

        var after = replay.evaluate(unit, day);
        assertEquals(after, replay.evaluate(unit, day));
        var samePoint = after.points().stream().filter(p -> p.estimateId() == point.estimateId()).findFirst().orElseThrow();
        assertEquals(point.baseline(), samePoint.baseline());
        assertEquals(point.dynamic(), samePoint.dynamic());
        assertEquals(point.calibrationTrips(), samePoint.calibrationTrips());
        assertEquals(point.calibrationSamples(), samePoint.calibrationSamples());
        assertEquals(1, samePoint.routeVersion());
        assertEquals(1L, after.buckets().get(EtaReplay.Bucket.DELIVERED));
        assertEquals(2L, after.buckets().get(EtaReplay.Bucket.UNDELIVERED));
        assertEquals(1L, after.buckets().get(EtaReplay.Bucket.RETURNED));
        assertEquals(1L, after.buckets().get(EtaReplay.Bucket.MISSING_DATA));
        assertEquals(60.0, after.baseline().maeSeconds());
        assertEquals(1.0, after.baseline().coverageRate());
        assertEquals(120.0, after.baseline().averageWidthSeconds());
        assertEquals(30.0, after.dynamic().maeSeconds());
        assertEquals(1.0, after.dynamic().coverageRate());
        assertEquals(180.0, after.dynamic().averageWidthSeconds());
        assertEquals(1.0, after.baseline().availabilityRatio());
        assertEquals(1.0, after.dynamic().availabilityRatio());
        System.out.println("ETA_REPLAY " + json.writeValueAsString(after));
    }

    @Test
    void comparesEnhancedAndBasicAcrossStopsWithFrozenRoadInputs() {
        var f = fixture();
        var day = BeijingTime.now().toLocalDate();
        seedHistory(f, f.area(), day.minusDays(1).atTime(22, 0));
        var parcels = List.of(parcel(f), parcel(f), parcel(f), parcel(f), parcel(f));
        routes.confirm(f.courier(), f.trip(), 0, parcels.stream().map(id -> stop(id)).toList(), "enhanced-replay");
        var unit = f.operator().unitId();
        var points = replay.evaluate(unit, day).points();
        long[] actualSeconds = {120, 550, 450, 600, 750};
        for (var point : points) {
            int stop = point.remainingStops();
            if (stop == 2 || stop == 4) {
                continue;
            }
            var calculated = eta.current(f.trip(), point.parcelId()).orElseThrow().calculatedAt();
            writeRoadInput(point, new EtaRoadSignal(f.trip(), 1, stop, stop == 0 ? 45 : 400,
                    calculated.minusSeconds(10), calculated,
                    stop == 3 ? calculated : calculated.plusMinutes(5)));
        }
        for (var point : points) {
            replayOutcome(f, point.parcelId(), "DELIVERED_TO_RECIPIENT",
                    point.at().toLocalDateTime().plusSeconds(actualSeconds[point.remainingStops()]), true);
        }
        var report = replay.evaluate(unit, day);
        var future = points.stream().filter(point -> point.remainingStops() == 4).findFirst().orElseThrow();
        writeRoadInput(future, new EtaRoadSignal(f.trip(), 1, 4, 1,
                future.at().plusSeconds(1), future.at().plusSeconds(2), future.at().plusMinutes(5)));
        assertEquals(report, replay.evaluate(unit, day));
        assertEquals(5, report.enhanced().scored());
        assertEquals(0.0, report.enhanced().maeSeconds());
        assertEquals(1.0, report.enhanced().coverageRate());
        assertEquals(2, report.gain().enhancedSampleCount());
        assertEquals(3, report.gain().fallbackCount());
        assertTrue(report.gain().enhancedVsBasicMaeGainSeconds() > 0);
        assertTrue(report.gain().enhancedVsBasicWidthDeltaSeconds() < 0);
        System.out.println("ETA_ENHANCED_REPLAY " + json.writeValueAsString(report));
    }

    private void writeRoadInput(EtaReplay.Point point, EtaRoadSignal road) {
        jdbc.sql("""
                UPDATE eta_estimate SET basis_json = JSON_SET(basis_json, '$.replayRoadSignal', CAST(:road AS JSON))
                WHERE id = :id
                """).param("road", json.writeValueAsString(road)).param("id", point.estimateId()).update();
    }

    @Test
    void reportsUnavailableDynamicEtaAndLegacyMissingSnapshot() {
        var f = fixture();
        var unit = f.courier().unitId();
        var day = jdbc.sql("SELECT DATE(opened_at) FROM delivery_trip WHERE id = :trip")
                .param("trip", f.trip()).query(LocalDate.class).single();
        assertNull(replay.evaluate(unit, day).dynamic().availabilityRatio());
        long delivered = parcel(f);
        long legacyParcel = parcel(f);
        routes.confirm(f.courier(), f.trip(), 0, List.of(stop(delivered), stop(legacyParcel)), "replay-no-history");
        var t0 = replay.evaluate(unit, day).points().getFirst().at().toLocalDateTime();
        replayOutcome(f, delivered, "DELIVERED_TO_RECIPIENT", t0.plusSeconds(180), true);
        jdbc.sql("""
                UPDATE eta_estimate SET basis_json = JSON_REMOVE(basis_json, '$.replaySnapshotId')
                WHERE trip_id = :trip AND parcel_id = :parcel
                """).param("trip", f.trip()).param("parcel", legacyParcel).update();

        var report = replay.evaluate(unit, day);
        assertEquals(1L, report.buckets().get(EtaReplay.Bucket.DELIVERED));
        assertEquals(1L, report.buckets().get(EtaReplay.Bucket.MISSING_DATA));
        assertEquals(0.0, report.baseline().maeSeconds());
        assertEquals(1.0, report.baseline().availabilityRatio());
        assertEquals(0.0, report.dynamic().availabilityRatio());
        assertEquals(0, report.dynamic().scored());
        assertNull(report.dynamic().maeSeconds());
        assertNull(report.dynamic().coverageRate());
        assertNull(report.dynamic().averageWidthSeconds());
    }

    private void replayOutcome(Fixture f, long parcel, String outcome, LocalDateTime at, boolean hasResult) {
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            writeReplayOutcome(f, parcel, outcome, at, hasResult);
        });
    }

    private void writeReplayOutcome(Fixture f, long parcel, String outcome, LocalDateTime at, boolean hasResult) {
        long operation = id(jdbc.sql("""
                INSERT INTO operation_receipt (actor_type, actor_id, command, operation_key, request_hash, result, committed_at)
                VALUES ('EMPLOYEE', :actor, 'REPLAY_FIXTURE', :key, UNHEX(SHA2('seed', 256)), '{}', :at)
                """).param("actor", f.courier().accountId()).param("key", Long.toString(parcel)).param("at", at));
        long event = id(jdbc.sql("""
                INSERT INTO parcel_event (parcel_id, event_type, actor_employee_id, actor_unit_id,
                                          operation_receipt_id, occurred_at, details)
                VALUES (:parcel, :outcome, :actor, :unit, :op, :at, '{}')
                """).param("parcel", parcel).param("outcome", outcome).param("actor", f.courier().accountId())
                .param("unit", f.courier().unitId()).param("op", operation).param("at", at));
        jdbc.sql("""
                UPDATE trip_parcel SET closed_event_id = :event, outcome = :outcome
                WHERE trip_id = :trip AND parcel_id = :parcel
                """).param("event", event).param("outcome", outcome).param("trip", f.trip()).param("parcel", parcel).update();
        if (hasResult) {
            jdbc.sql("""
                    INSERT INTO delivery_result (parcel_id, event_id, kind, completed_at)
                    VALUES (:parcel, :event, :outcome, :at)
                    """).param("parcel", parcel).param("event", event).param("outcome", outcome).param("at", at).update();
        }
        jdbc.sql("UPDATE parcel SET stage = :stage, holder_kind = 'NETWORK', holder_worker_id = NULL, holder_unit_id = :unit WHERE id = :parcel")
                .param("stage", hasResult ? "DELIVERED" : "STATION_RETURNED")
                .param("unit", f.courier().unitId()).param("parcel", parcel).update();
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
