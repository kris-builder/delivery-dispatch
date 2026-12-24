package org.example.delivery;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.example.delivery.fulfillment.PickupCodeAttempts;
import org.example.delivery.messaging.OutboxRelay;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import static org.example.delivery.AuthHttpClient.expect;
import static org.example.delivery.InboundBatchTests.activate;
import static org.example.delivery.InboundBatchTests.login;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end concurrency and multi-instance shared state verification on real MySQL 8.4.13 and Redis 7:
 * - A1: Multi-instance Redis Lua pickup-code brute-force guard + restart persistence
 * - A3: Multi-courier concurrent pickup, concurrent duplicate delivery (+ settlement fee), concurrent pickup-code redemption
 */
@Import(TestcontainersConfiguration.class)
@ActiveProfiles("identity-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "delivery.demo.temporary-password=Demo-Temporary-001",
        "delivery.pickup.code-ttl-hours=72",
        "delivery.pickup.code-lock-threshold=10",
        "delivery.sentinel.pickup-verify.qps=200",
        "delivery.rocketmq.enabled=false"
})
class CoreConcurrencyHttpTests {
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void redisProps(DynamicPropertyRegistry properties) {
        if (!REDIS.isRunning()) {
            REDIS.start();
        }
        properties.add("spring.data.redis.host", REDIS::getHost);
        properties.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @AfterAll
    static void stopRedis() {
        REDIS.stop();
    }

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired PasswordEncoder passwords;
    @Autowired StringRedisTemplate redis;
    @Autowired OutboxRelay outboxRelay;
    @Autowired PickupCodeAttempts attempts;

    @Test
    void twoInstancesSharePickupCodeLockStateInRedisAndSurviveRestart() throws Exception {
        String namespace = "multi-" + UUID.randomUUID().toString().substring(0, 8);
        var instanceA = new PickupCodeAttempts(redis, 4, 15, 60, namespace);
        var instanceB = new PickupCodeAttempts(redis, 4, 15, 60, namespace);
        long network = 101L, station = 202L, account = 303L;

        try {
            // Failures recorded across two independent backend instances share the exact same window.
            instanceA.recordFailure(network, station, account);
            instanceA.recordFailure(network, station, account);
            instanceB.recordFailure(network, station, account);

            // Remaining budget across BOTH instances is strictly 4 - 3 = 1.
            var ready = new CountDownLatch(12);
            var start = new CountDownLatch(1);
            var admitted = new AtomicInteger();
            var locked = new AtomicInteger();
            var reserved = new CopyOnWriteArrayList<PickupCodeAttempts.Reservation>();
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                var futures = new ArrayList<Future<?>>();
                for (int i = 0; i < 12; i++) {
                    var target = (i % 2 == 0) ? instanceA : instanceB;
                    futures.add(pool.submit(() -> {
                        ready.countDown();
                        assertTrue(start.await(5, TimeUnit.SECONDS));
                        try {
                            var r = target.reserve(network, station, account);
                            assertFalse(r.local(), "Must use shared Redis state");
                            reserved.add(r);
                            admitted.incrementAndGet();
                        } catch (ApiProblems.Failure ex) {
                            assertEquals("PICKUP_CODE_LOCKED", ex.code());
                            locked.incrementAndGet();
                        }
                        return null;
                    }));
                }
                assertTrue(ready.await(10, TimeUnit.SECONDS));
                start.countDown();
                for (var f : futures) {
                    f.get(10, TimeUnit.SECONDS);
                }
            }
            assertEquals(1, admitted.get(), "Strictly 1 concurrent attempt may consume the last budget slot");
            assertEquals(11, locked.get());

            // Simulate the 4th attempt failing and rolling back.
            instanceB.recordFailure(network, station, account);
            instanceA.finish(reserved.get(0), false);

            // Simulate JVM restart: a brand-new instance with an empty local map still sees the lock in Redis.
            var restarted = new PickupCodeAttempts(redis, 4, 15, 60, namespace);
            var restartLocked = assertThrows(ApiProblems.Failure.class,
                    () -> restarted.requireNotLocked(network, station, account));
            assertEquals("PICKUP_CODE_LOCKED", restartLocked.code());
            assertEquals(0L, instanceA.fallbackCount());
            assertEquals(0L, instanceB.fallbackCount());
            assertEquals(0L, restarted.fallbackCount());

            // Explicit reset clears shared lock for all instances.
            restarted.reset(network, station, account);
            assertDoesNotThrow(() -> instanceA.requireNotLocked(network, station, account));
            assertDoesNotThrow(() -> instanceB.requireNotLocked(network, station, account));

            // Committed verification on instanceB clears prior shared failures recorded by instanceA.
            instanceA.recordFailure(network, station, account);
            instanceA.recordFailure(network, station, account);
            var committedReservation = instanceB.reserve(network, station, account);
            assertFalse(committedReservation.local());
            instanceB.finish(committedReservation, true);
            for (int i = 0; i < 3; i++) {
                instanceA.recordFailure(network, station, account);
                assertDoesNotThrow(() -> instanceB.requireNotLocked(network, station, account));
            }
            instanceA.recordFailure(network, station, account);
            assertThrows(ApiProblems.Failure.class, () -> instanceB.requireNotLocked(network, station, account));
        } finally {
            instanceA.reset(network, station, account);
        }
    }

    @Test
    void concurrentMultiCourierPickupsAllowStrictlyOneWinner() throws Exception {
        long network = jdbc.sql("SELECT id FROM org_unit WHERE code='JIANGAN-DEMO'").query(Long.class).single();
        var authCourier = createCourier(network, "conc-pick-a-" + shortId());
        var rivalCourier = createCourier(network, "conc-pick-b-" + shortId());
        String waybill = "CPK-" + shortId();
        long parcelId = inStationAuthorizedParcel(network, authCourier.workerId(), authCourier.shiftId(), waybill);

        var ready = new CountDownLatch(8);
        var start = new CountDownLatch(1);
        var outcomes = new CopyOnWriteArrayList<String>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<Future<?>>();
            for (int i = 0; i < 8; i++) {
                String loginName = (i < 5) ? authCourier.loginName() : rivalCourier.loginName();
                String key = "conc-pickup-" + waybill + "-" + i;
                futures.add(pool.submit(() -> {
                    boolean counted = false;
                    try (var client = loginCourier(loginName)) {
                        var csrf = client.csrf();
                        ready.countDown();
                        counted = true;
                        assertTrue(start.await(15, TimeUnit.SECONDS));
                        var resp = client.post("/staff/me/pickups",
                                Map.of("waybillNo", waybill, "expectedAuthorizationVersion", "0"),
                                csrf, key);
                        if (resp.statusCode() == 201 || resp.statusCode() == 200) {
                            String bodyStatus = expect(resp.statusCode(), resp).path("status").asText();
                            outcomes.add(resp.statusCode() + ":" + bodyStatus);
                        } else {
                            outcomes.add(Integer.toString(resp.statusCode()));
                        }
                    } catch (Throwable failure) {
                        if (!counted) ready.countDown();
                        throw failure;
                    }
                    return null;
                }));
            }
            assertTrue(ready.await(20, TimeUnit.SECONDS));
            start.countDown();
            for (var f : futures) {
                f.get(20, TimeUnit.SECONDS);
            }
        }

        long pickedUp = outcomes.stream().filter("201:PICKED_UP"::equals).count();
        long duplicateInTrip = outcomes.stream().filter("200:ALREADY_PICKED_UP"::equals).count();
        long forbidden = outcomes.stream().filter("403"::equals).count();
        assertEquals(1, pickedUp, "Outcomes: " + outcomes);
        assertEquals(4, duplicateInTrip, "Outcomes: " + outcomes);
        assertEquals(3, forbidden, "Outcomes: " + outcomes);

        assertEquals(1L, jdbc.sql("SELECT COUNT(*) FROM delivery_trip WHERE worker_id=:w")
                .param("w", authCourier.workerId()).query(Long.class).single());
        assertEquals(1L, jdbc.sql("SELECT COUNT(*) FROM trip_parcel WHERE parcel_id=:p")
                .param("p", parcelId).query(Long.class).single());
        assertEquals(1L, jdbc.sql("SELECT COUNT(*) FROM parcel_event WHERE parcel_id=:p AND event_type='COURIER_PICKED_UP'")
                .param("p", parcelId).query(Long.class).single());
        var state = jdbc.sql("SELECT stage, holder_kind, holder_worker_id FROM parcel WHERE id=:p")
                .param("p", parcelId).query().singleRow();
        assertEquals("OUT_FOR_DELIVERY", state.get("stage"));
        assertEquals("WORKER", state.get("holder_kind"));
        assertEquals(authCourier.workerId(), ((Number) state.get("holder_worker_id")).longValue());
    }

    @Test
    void concurrentDuplicateDeliveriesCommitOnceAndAccrueSingleFee() throws Exception {
        long network = jdbc.sql("SELECT id FROM org_unit WHERE code='JIANGAN-DEMO'").query(Long.class).single();
        var courier = createCourier(network, "conc-del-" + shortId());
        String waybill = "CDL-" + shortId();
        long parcelId = outForDelivery(network, courier.workerId(), waybill);

        var ready = new CountDownLatch(8);
        var start = new CountDownLatch(1);
        var statuses = new CopyOnWriteArrayList<Integer>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<Future<?>>();
            for (int i = 0; i < 8; i++) {
                String key = "conc-deliver-" + waybill + "-" + i;
                futures.add(pool.submit(() -> {
                    boolean counted = false;
                    try (var client = loginCourier(courier.loginName())) {
                        var csrf = client.csrf();
                        ready.countDown();
                        counted = true;
                        assertTrue(start.await(15, TimeUnit.SECONDS));
                        var resp = client.post("/staff/parcels/" + parcelId + "/delivery-results",
                                Map.of("signType", "SELF"), csrf, key);
                        statuses.add(resp.statusCode());
                    } catch (Throwable failure) {
                        if (!counted) ready.countDown();
                        throw failure;
                    }
                    return null;
                }));
            }
            assertTrue(ready.await(20, TimeUnit.SECONDS));
            start.countDown();
            for (var f : futures) {
                f.get(20, TimeUnit.SECONDS);
            }
        }

        long succeeded = statuses.stream().filter(s -> s == 200).count();
        // Once the winner delivers, holder_worker_id becomes NULL so waiting threads fail ownership check with 404.
        long rejected = statuses.stream().filter(s -> s == 404 || s == 409).count();
        assertEquals(1, succeeded, "Statuses: " + statuses);
        assertEquals(7, rejected, "Statuses: " + statuses);

        assertEquals(1L, jdbc.sql("SELECT COUNT(*) FROM delivery_result WHERE parcel_id=:p AND kind='DELIVERED_TO_RECIPIENT'")
                .param("p", parcelId).query(Long.class).single());
        assertEquals(1L, jdbc.sql("SELECT COUNT(*) FROM parcel_event WHERE parcel_id=:p AND event_type='DELIVERED_TO_RECIPIENT'")
                .param("p", parcelId).query(Long.class).single());
        assertEquals(1L, jdbc.sql("SELECT COUNT(*) FROM outbox_event WHERE parcel_id=:p AND event_type='PARCEL_DELIVERED'")
                .param("p", parcelId).query(Long.class).single());

        // Relay outbox and verify strictly one settlement ledger fee row.
        outboxRelay.relayPending(BeijingTime.now().plusSeconds(1));
        assertEquals(1L, jdbc.sql("""
                SELECT COUNT(*) FROM settlement_ledger
                WHERE network_id=:n AND parcel_id=:p AND biz_type='DELIVERY_FEE'
                """).param("n", network).param("p", parcelId).query(Long.class).single());
    }

    @Test
    void concurrentStationPickupCodeRedemptionsCommitStrictlyOnce() throws Exception {
        activateOnce("dispatcher-zhou");
        activateOnce("station-leader-a");
        long network = jdbc.sql("SELECT id FROM org_unit WHERE code='JIANGAN-DEMO'").query(Long.class).single();
        long station = jdbc.sql("SELECT id FROM org_unit WHERE code='PICKUP-DEMO-A'").query(Long.class).single();
        long leaderAccount = jdbc.sql("SELECT id FROM employee_account WHERE login_name='station-leader-a'")
                .query(Long.class).single();
        attempts.reset(network, station, leaderAccount);

        try {
            long area = insert(jdbc.sql("""
                    INSERT INTO delivery_area (network_id, code, name)
                    VALUES (:network, :code, '并发核销片区')
                    """).param("network", network).param("code", "CONC-" + shortId()));
            long point = insert(jdbc.sql("""
                    INSERT INTO pickup_point (network_id, site_unit_id, area_id, kind, name, address)
                    VALUES (:network, :station, :area, 'PICKUP_STATION', '并发核销驿站', '并发核销地址')
                    """).param("network", network).param("station", station).param("area", area));
            String driver;
            String code;
            String waybill = "CST-" + shortId();
            long parcelId;
            try (var dispatcher = login(port, "dispatcher-zhou"); var leader = login(port, "station-leader-a")) {
                driver = expect(201, dispatcher.post("/staff/transfer-drivers", Map.of(
                        "workerNo", "conc-drv-" + shortId(), "displayName", "并发测试司机"), dispatcher.csrf()))
                        .path("id").asText();
                parcelId = atStation(waybill, point, station, driver, network);
                code = expect(200, leader.post("/staff/pickup-stations/" + station + "/shelvings",
                        Map.of("waybillNo", waybill, "shelf", "C-1"), leader.csrf(), "conc-shelve-" + waybill))
                        .path("pickupCode").asText();
            }

            var ready = new CountDownLatch(8);
            var start = new CountDownLatch(1);
            var statuses = new CopyOnWriteArrayList<Integer>();
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                var futures = new ArrayList<Future<?>>();
                for (int i = 0; i < 8; i++) {
                    String key = "conc-redeem-" + waybill + "-" + i;
                    futures.add(pool.submit(() -> {
                        boolean counted = false;
                        try (var leader = login(port, "station-leader-a")) {
                            var csrf = leader.csrf();
                            ready.countDown();
                            counted = true;
                            assertTrue(start.await(15, TimeUnit.SECONDS));
                            var resp = leader.post("/staff/pickup-stations/" + station + "/pickup-confirmations",
                                    Map.of("pickupCode", code), csrf, key);
                            statuses.add(resp.statusCode());
                        } catch (Throwable failure) {
                            if (!counted) ready.countDown();
                            throw failure;
                        }
                        return null;
                    }));
                }
                assertTrue(ready.await(20, TimeUnit.SECONDS));
                start.countDown();
                for (var f : futures) {
                    f.get(20, TimeUnit.SECONDS);
                }
            }

            long succeeded = statuses.stream().filter(s -> s == 200).count();
            long rejected = statuses.stream().filter(s -> s == 409 || s == 429).count();
            assertEquals(1, succeeded, "Statuses: " + statuses);
            assertEquals(7, rejected, "Statuses: " + statuses);

            assertEquals(1L, jdbc.sql("SELECT COUNT(*) FROM delivery_result WHERE parcel_id=:p AND kind='STATION_PICKED_UP'")
                    .param("p", parcelId).query(Long.class).single());
            assertEquals(1L, jdbc.sql("SELECT COUNT(*) FROM parcel_event WHERE parcel_id=:p AND event_type='STATION_PICKED_UP'")
                    .param("p", parcelId).query(Long.class).single());
            assertEquals("DELIVERED", jdbc.sql("SELECT stage FROM parcel WHERE id=:p")
                    .param("p", parcelId).query(String.class).single());
            assertEquals(0L, jdbc.sql("SELECT COUNT(*) FROM parcel_authorization WHERE parcel_id=:p")
                    .param("p", parcelId).query(Long.class).single());
        } finally {
            attempts.reset(network, station, leaderAccount);
        }
    }

    private record CourierFixture(String loginName, long workerId, long shiftId) {}

    private AuthHttpClient loginCourier(String loginName) throws Exception {
        var client = new AuthHttpClient(port);
        expect(200, client.post("/employee-auth/login",
                Map.of("loginName", loginName, "password", "Conc-Pass-001"), client.csrf()));
        return client;
    }

    private CourierFixture createCourier(long network, String loginName) {
        LocalDateTime now = BeijingTime.now();
        long worker = insert(jdbc.sql("""
                INSERT INTO worker_profile (unit_id, worker_no, kind, display_name)
                VALUES (:u, :no, 'NETWORK_COURIER', :name)
                """).param("u", network).param("no", "W-" + shortId()).param("name", "并发配送员-" + loginName));
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, worker_id, login_name, password_hash, role_code, status,
                    must_change_password)
                VALUES (:u, :w, :login, :hash, 'NETWORK_COURIER', 'ACTIVE', FALSE)
                """).param("u", network).param("w", worker).param("login", loginName)
                .param("hash", passwords.encode("Conc-Pass-001")).update();
        LocalDateTime start = now.minusHours(1);
        long shift = insert(jdbc.sql("""
                INSERT INTO duty_shift (unit_id, service_date, code, starts_at, ends_at)
                VALUES (:u, :d, :code, :s, :e)
                """).param("u", network).param("d", start.toLocalDate())
                .param("code", "CS-" + shortId()).param("s", start).param("e", start.plusHours(8)));
        jdbc.sql("INSERT INTO shift_member (shift_id, worker_id, duty_status) VALUES (:s, :w, 'ON_DUTY')")
                .param("s", shift).param("w", worker).update();
        return new CourierFixture(loginName, worker, shift);
    }

    private long inStationAuthorizedParcel(long network, long workerId, long shiftId, String waybill) {
        LocalDateTime now = BeijingTime.now();
        long area = insert(jdbc.sql("""
                INSERT INTO delivery_area (network_id, code, name)
                VALUES (:n, :c, '并发领件片区')
                """).param("n", network).param("c", "PKA-" + shortId()));
        long parcel = insert(jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, recipient_phone, address_area_id, stage,
                    holder_kind, holder_unit_id, created_at, updated_at)
                VALUES (:n, :w, '+8610000000101', :a, 'IN_STATION', 'NETWORK', :n, :now, :now)
                """).param("n", network).param("w", waybill).param("a", area).param("now", now));
        jdbc.sql("""
                INSERT INTO delivery_agreement (parcel_id, method, home_address, confirmation_source, confirmed_at)
                VALUES (:p, 'HOME', '并发领件测试地址', 'SYNTHETIC', :now)
                """).param("p", parcel).param("now", now).update();
        long batch = insert(jdbc.sql("""
                INSERT INTO inbound_batch (network_id, source_system, source_batch_no, source_fingerprint, imported_by, imported_at)
                SELECT :n, 'SYNTHETIC', :src, UNHEX(SHA2(:src, 256)), id, :now
                FROM employee_account WHERE login_name='dispatcher-zhou'
                """).param("n", network).param("src", "CB-" + waybill).param("now", now));
        long scanEvent = event(parcel, "INBOUND_RECEIVED", "dispatcher-zhou");
        jdbc.sql("""
                INSERT INTO inbound_receipt (batch_id, parcel_id, scan_event_id, received_by, received_at, matched_area_id)
                SELECT :b, :p, :e, id, :now, :a
                FROM employee_account WHERE login_name='dispatcher-zhou'
                """).param("b", batch).param("p", parcel).param("e", scanEvent).param("now", now).param("a", area).update();
        long autoOp = insert(jdbc.sql("""
                INSERT INTO operation_receipt (actor_type, actor_id, command, operation_key, request_hash)
                SELECT 'EMPLOYEE', id, 'AUTO_AUTH_TEST', :key, UNHEX(SHA2(:key, 256))
                FROM employee_account WHERE login_name='dispatcher-zhou'
                """).param("key", "auto-auth-" + waybill));
        jdbc.sql("""
                INSERT INTO parcel_authorization
                    (parcel_id, kind, status, unit_id, authorized_worker_id, shift_id, auto_operation_id, valid_until, version)
                VALUES (:p, 'HOME_PICKUP', 'ACTIVE', :n, :w, :shift, :op, :until, 0)
                """).param("p", parcel).param("n", network).param("w", workerId)
                .param("shift", shiftId).param("op", autoOp).param("until", now.plusHours(4)).update();
        return parcel;
    }

    private long outForDelivery(long network, long worker, String waybill) {
        LocalDateTime now = BeijingTime.now();
        long parcel = insert(jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, recipient_phone, stage, holder_kind, holder_worker_id, created_at, updated_at)
                VALUES (:n, :w, '+8610000000101', 'OUT_FOR_DELIVERY', 'WORKER', :worker, :now, :now)
                """).param("n", network).param("w", waybill).param("worker", worker).param("now", now));
        jdbc.sql("""
                INSERT INTO delivery_agreement (parcel_id, method, home_address, confirmation_source, confirmed_at)
                VALUES (:p, 'HOME', '并发签收测试地址', 'SYNTHETIC', :now)
                """).param("p", parcel).param("now", now).update();
        long shift = jdbc.sql("""
                SELECT s.id FROM duty_shift s JOIN shift_member m ON m.shift_id=s.id
                WHERE s.unit_id=:n AND m.worker_id=:w ORDER BY s.id DESC LIMIT 1
                """).param("n", network).param("w", worker).query(Long.class).single();
        long trip = insert(jdbc.sql("""
                INSERT INTO delivery_trip (origin_unit_id, shift_id, worker_id, status, opened_at, route_version)
                VALUES (:u, :s, :w, 'OPEN', :now, 0)
                """).param("u", network).param("s", shift).param("w", worker).param("now", now));
        long pickedEvent = event(parcel, "COURIER_PICKED_UP", "dispatcher-zhou");
        jdbc.sql("INSERT INTO trip_parcel (trip_id, parcel_id, received_event_id) VALUES (:t, :p, :e)")
                .param("t", trip).param("p", parcel).param("e", pickedEvent).update();
        return parcel;
    }

    private long atStation(String waybill, long point, long station, String driver, long network) {
        LocalDateTime now = BeijingTime.now();
        long parcel = insert(jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, recipient_phone, stage, holder_kind, holder_point_id, created_at, updated_at)
                VALUES (:n, :w, '+8610000000101', 'AT_PICKUP_STATION', 'PICKUP_STATION', :pt, :now, :now)
                """).param("n", network).param("w", waybill).param("pt", point).param("now", now));
        jdbc.sql("""
                INSERT INTO delivery_agreement (parcel_id, method, pickup_point_id, confirmation_source, confirmed_at)
                VALUES (:p, 'PICKUP', :pt, 'SYNTHETIC', :now)
                """).param("p", parcel).param("pt", point).param("now", now).update();
        long receivedEvent = event(parcel, "STATION_TRANSFER_RECEIVED", "station-leader-a");
        jdbc.sql("""
                INSERT INTO custody_handover (event_id, from_kind, from_worker_id, to_kind, to_point_id, condition_code)
                VALUES (:e, 'WORKER', :d, 'PICKUP_STATION', :pt, 'NORMAL')
                """).param("e", receivedEvent).param("d", driver).param("pt", point).update();
        long transferBatch = insert(jdbc.sql("""
                INSERT INTO transfer_batch (network_id, target_unit_id, driver_id, batch_no, status, published_by, published_at)
                SELECT :n, :st, :d, :no, 'CLOSED', id, :now
                FROM employee_account WHERE login_name='dispatcher-zhou'
                """).param("n", network).param("st", station).param("d", driver)
                .param("no", "TB-" + waybill).param("now", now));
        long item = insert(jdbc.sql("""
                INSERT INTO transfer_item (batch_id, parcel_id, received_event_id)
                VALUES (:b, :p, :e)
                """).param("b", transferBatch).param("p", parcel).param("e", receivedEvent));
        jdbc.sql("""
                INSERT INTO parcel_authorization
                    (parcel_id, kind, status, unit_id, authorized_worker_id, target_unit_id, transfer_item_id)
                VALUES (:p, 'STATION_TRANSFER', 'USED', :n, :d, :st, :i)
                """).param("p", parcel).param("n", network).param("d", driver)
                .param("st", station).param("i", item).update();
        return parcel;
    }

    private long event(long parcel, String type, String loginName) {
        long operation = insert(jdbc.sql("""
                INSERT INTO operation_receipt (actor_type, actor_id, command, operation_key, request_hash)
                SELECT 'EMPLOYEE', id, 'CONC-TEST', :key, UNHEX(SHA2(:key, 256))
                FROM employee_account WHERE login_name=:login
                """).param("key", parcel + "-" + type + "-" + UUID.randomUUID()).param("login", loginName));
        return insert(jdbc.sql("""
                INSERT INTO parcel_event (parcel_id, event_type, actor_employee_id, actor_unit_id, operation_receipt_id, occurred_at, details)
                SELECT :p, :t, id, unit_id, :op, :now, JSON_OBJECT()
                FROM employee_account WHERE login_name=:login
                """).param("p", parcel).param("t", type).param("op", operation)
                .param("now", BeijingTime.now()).param("login", loginName));
    }

    private void activateOnce(String loginName) throws Exception {
        boolean mustChange = jdbc.sql("SELECT must_change_password FROM employee_account WHERE login_name=:login")
                .param("login", loginName).query(Boolean.class).single();
        if (mustChange) {
            activate(port, loginName);
        }
    }

    private long insert(JdbcClient.StatementSpec spec) {
        var key = new GeneratedKeyHolder();
        spec.update(key, "id");
        return key.getKey().longValue();
    }

    private static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }
}
