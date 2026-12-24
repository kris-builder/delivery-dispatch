package org.example.delivery;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.example.delivery.messaging.OutboxRelay;
import org.example.delivery.redis.ReadCache;
import org.example.delivery.time.BeijingTime;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.example.delivery.AuthHttpClient.expect;
import static org.example.delivery.InboundBatchTests.activate;
import static org.example.delivery.InboundBatchTests.login;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reproducible 6-scenario concurrency & performance experiment harness against real MySQL 8.4.13 and Redis 7.
 * Named *Runner (not *Tests) so default CI builds compile it without running heavy load benchmarks; execute via:
 *   .\perf\run-experiments.ps1
 */
@Import(TestcontainersConfiguration.class)
@ActiveProfiles({"identity-demo", "recipient-demo"})
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "delivery.demo.temporary-password=Demo-Temporary-001",
        "delivery.ops.fault-demo-enabled=true",
        "delivery.cache.enabled=true",
        "delivery.redis.distributed-lock.enabled=false",
        "delivery.rocketmq.enabled=false",
        "delivery.sentinel.inbound-scan.qps=2000",
        "delivery.sentinel.tracking-recipient.qps=5000",
        "delivery.sentinel.pickup-verify.qps=2000",
        "delivery.sentinel.settlement-query.qps=2000"
})
class PerformanceExperimentRunner {
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);

    @TempDir
    static Path otpInbox;

    private static final Map<String, Object> REPORT = new LinkedHashMap<>();

    @DynamicPropertySource
    static void dynamicProps(DynamicPropertyRegistry properties) {
        if (!REDIS.isRunning()) {
            REDIS.start();
        }
        properties.add("spring.data.redis.host", REDIS::getHost);
        properties.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        properties.add("delivery.recipient.demo-inbox", () -> otpInbox.toAbsolutePath().toString());
    }

    @Autowired JdbcClient jdbc;
    @Autowired PasswordEncoder passwords;
    @Autowired OutboxRelay outboxRelay;
    @Autowired ReadCache readCache;
    @Autowired ObjectMapper json;
    @LocalServerPort int port;

    @AfterAll
    static void finishAndWriteReport() throws Exception {
        if (REDIS.isRunning()) {
            REDIS.stop();
        }
        String outPath = System.getProperty("perf.output.on", System.getenv("PERF_OUTPUT_ON"));
        if (outPath != null && !outPath.isBlank()) {
            Path target = Path.of(outPath);
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            new ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(target.toFile(), REPORT);
        }
        System.out.println("=== PERF_EXPERIMENT_REDIS_ON_JSON_START ===");
        System.out.println(new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(REPORT));
        System.out.println("=== PERF_EXPERIMENT_REDIS_ON_JSON_END ===");
    }

    @Test
    @Order(1)
    void scenario1_batchInboundScan() throws Exception {
        activateOnce("dispatcher-zhou");
        activateOnce("operator-xu");

        try (var dispatcher = login(port, "dispatcher-zhou");
             var operator = login(port, "operator-xu")) {
            // Warm up JVM + JDBC pool with 10 separate parcels (excluded from measured metrics).
            List<Map<String, Object>> warmupParcels = new ArrayList<>();
            List<String> warmupWaybills = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                String wb = "WARM-" + shortId() + "-" + i;
                warmupWaybills.add(wb);
                warmupParcels.add(Map.of(
                        "waybillNo", wb,
                        "recipientPhone", "+8610000000101",
                        "street", "性能预热路",
                        "community", "预热小区",
                        "address", "性能预热路 " + i + "号"));
            }
            String warmupBatchId = expect(201, dispatcher.post("/staff/inbound-batches", Map.of(
                    "targetNetworkCode", "JIANGAN-DEMO",
                    "sourceBatchNo", "WARM-B-" + shortId(),
                    "parcels", warmupParcels), dispatcher.csrf())).path("id").asText();
            for (String wb : warmupWaybills) {
                expect(201, operator.post("/staff/inbound-batches/" + warmupBatchId + "/receipts",
                        Map.of("waybillNo", wb), operator.csrf(), "warm-" + wb));
            }

            // Measured batch: 200 parcels scanned by 16 concurrent threads.
            int totalParcels = 200;
            int concurrency = 16;
            List<Map<String, Object>> parcels = new ArrayList<>(totalParcels);
            List<String> waybills = new ArrayList<>(totalParcels);
            for (int i = 0; i < totalParcels; i++) {
                String wb = "PERF-S1-" + shortId() + "-" + i;
                waybills.add(wb);
                parcels.add(Map.of(
                        "waybillNo", wb,
                        "recipientPhone", "+8610000000101",
                        "street", "兴业路",
                        "community", "海赋江城",
                        "address", "兴业路 88号 " + i + "室"));
            }
            String batchId = expect(201, dispatcher.post("/staff/inbound-batches", Map.of(
                    "targetNetworkCode", "JIANGAN-DEMO",
                    "sourceBatchNo", "PERF-S1-B-" + shortId(),
                    "parcels", parcels), dispatcher.csrf())).path("id").asText();

            List<AuthHttpClient> operatorSessions = new ArrayList<>(concurrency);
            for (int i = 0; i < concurrency; i++) {
                operatorSessions.add(login(port, "operator-xu"));
            }

            AtomicInteger cursor = new AtomicInteger();
            AtomicInteger successCount = new AtomicInteger();
            AtomicInteger failCount = new AtomicInteger();
            CopyOnWriteArrayList<Double> latenciesMs = new CopyOnWriteArrayList<>();
            CountDownLatch ready = new CountDownLatch(concurrency);
            CountDownLatch start = new CountDownLatch(1);
            var pool = Executors.newFixedThreadPool(concurrency);
            try {
                List<Future<?>> futures = new ArrayList<>(concurrency);
                for (int t = 0; t < concurrency; t++) {
                    final AuthHttpClient client = operatorSessions.get(t);
                    final JsonNode csrf = client.csrf();
                    futures.add(pool.submit(() -> {
                        ready.countDown();
                        try {
                            start.await(15, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                        while (true) {
                            int idx = cursor.getAndIncrement();
                            if (idx >= totalParcels) {
                                break;
                            }
                            String wb = waybills.get(idx);
                            long t0 = System.nanoTime();
                            try {
                                var resp = client.post("/staff/inbound-batches/" + batchId + "/receipts",
                                        Map.of("waybillNo", wb), csrf, "perf-s1-" + wb);
                                latenciesMs.add((System.nanoTime() - t0) / 1_000_000.0);
                                if (resp.statusCode() == 201) {
                                    successCount.incrementAndGet();
                                } else {
                                    failCount.incrementAndGet();
                                }
                            } catch (Exception ex) {
                                latenciesMs.add((System.nanoTime() - t0) / 1_000_000.0);
                                failCount.incrementAndGet();
                            }
                        }
                    }));
                }
                assertTrue(ready.await(15, TimeUnit.SECONDS));
                long wallStart = System.nanoTime();
                start.countDown();
                for (var f : futures) {
                    f.get(60, TimeUnit.SECONDS);
                }
                double wallSec = (System.nanoTime() - wallStart) / 1_000_000_000.0;

                long dbReceipts = jdbc.sql("""
                        SELECT COUNT(*) FROM inbound_receipt r
                        WHERE r.batch_id = :b AND r.voided_at IS NULL
                        """).param("b", Long.parseLong(batchId)).query(Long.class).single();

                assertEquals(totalParcels, successCount.get());
                assertEquals(0, failCount.get());
                assertEquals(totalParcels, dbReceipts);

                var stats = latencyStats(latenciesMs);
                Map<String, Object> s1 = new LinkedHashMap<>();
                s1.put("totalRequests", totalParcels);
                s1.put("concurrency", concurrency);
                s1.put("wallTimeMs", round2(wallSec * 1000.0));
                s1.put("throughputQps", round2(totalParcels / wallSec));
                s1.put("avgMs", stats.avg());
                s1.put("p50Ms", stats.p50());
                s1.put("p95Ms", stats.p95());
                s1.put("p99Ms", stats.p99());
                s1.put("failureRatePct", round4(100.0 * failCount.get() / totalParcels));
                s1.put("dbInboundReceipts", dbReceipts);
                REPORT.put("scenario1_batchInboundScan", s1);
            } finally {
                pool.shutdownNow();
                for (var c : operatorSessions) {
                    c.close();
                }
            }
        }
    }

    @Test
    @Order(2)
    void scenario2_sameWaybill100ConcurrentPickups() throws Exception {
        activateOnce("dispatcher-zhou");
        long network = jdbc.sql("SELECT id FROM org_unit WHERE code='JIANGAN-DEMO'").query(Long.class).single();
        var authCourier = createCourier(network, "ps2-auth-" + shortId());
        var rivalCourier = createCourier(network, "ps2-rival-" + shortId());
        String waybill = "PERF-S2-" + shortId();
        long parcelId = insertReadyForHomePickupParcel(network, authCourier.workerId(), authCourier.shiftId(), waybill);

        int totalRequests = 100;
        int authRequests = 50;
        List<AuthHttpClient> clients = new ArrayList<>(totalRequests);
        List<JsonNode> csrfs = new ArrayList<>(totalRequests);
        try (var seedAuth = loginAccount(authCourier.loginName());
             var seedRival = loginAccount(rivalCourier.loginName())) {
            String authSid = seedAuth.sessionId();
            JsonNode authCsrf = seedAuth.csrf();
            String rivalSid = seedRival.sessionId();
            JsonNode rivalCsrf = seedRival.csrf();
            for (int i = 0; i < totalRequests; i++) {
                if (i < authRequests) {
                    clients.add(AuthHttpClient.withSession(port, authSid));
                    csrfs.add(authCsrf);
                } else {
                    clients.add(AuthHttpClient.withSession(port, rivalSid));
                    csrfs.add(rivalCsrf);
                }
            }
        }

        long rowLockWaitsBefore = mysqlGlobalStatus("Innodb_row_lock_waits");
        AtomicInteger pickedUp201 = new AtomicInteger();
        AtomicInteger alreadyPickedUp200 = new AtomicInteger();
        AtomicInteger rejectedConflictOrForbidden = new AtomicInteger();
        AtomicInteger unexpectedOr5xx = new AtomicInteger();
        CopyOnWriteArrayList<Double> latenciesMs = new CopyOnWriteArrayList<>();
        CountDownLatch ready = new CountDownLatch(totalRequests);
        CountDownLatch start = new CountDownLatch(1);
        var burstPool = Executors.newFixedThreadPool(totalRequests);
        try {
            List<Future<?>> futures = new ArrayList<>(totalRequests);
            for (int i = 0; i < totalRequests; i++) {
                final AuthHttpClient client = clients.get(i);
                final JsonNode csrf = csrfs.get(i);
                final String key = "perf-s2-" + i + "-" + shortId();
                futures.add(burstPool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await(15, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    long t0 = System.nanoTime();
                    try {
                        var resp = client.post("/staff/me/pickups",
                                Map.of("waybillNo", waybill, "expectedAuthorizationVersion", "0"), csrf, key);
                        latenciesMs.add((System.nanoTime() - t0) / 1_000_000.0);
                        int code = resp.statusCode();
                        if (code == 201) {
                            pickedUp201.incrementAndGet();
                        } else if (code == 200) {
                            alreadyPickedUp200.incrementAndGet();
                        } else if (code == 403 || code == 409) {
                            rejectedConflictOrForbidden.incrementAndGet();
                        } else {
                            unexpectedOr5xx.incrementAndGet();
                        }
                    } catch (Exception ex) {
                        latenciesMs.add((System.nanoTime() - t0) / 1_000_000.0);
                        unexpectedOr5xx.incrementAndGet();
                    }
                }));
            }
            assertTrue(ready.await(15, TimeUnit.SECONDS));
            long wallStart = System.nanoTime();
            start.countDown();
            for (var f : futures) {
                f.get(60, TimeUnit.SECONDS);
            }
            double wallMs = (System.nanoTime() - wallStart) / 1_000_000.0;
            long rowLockWaitsDelta = mysqlGlobalStatus("Innodb_row_lock_waits") - rowLockWaitsBefore;

            String finalStage = jdbc.sql("SELECT stage FROM parcel WHERE id = :id")
                    .param("id", parcelId).query(String.class).single();
            Long finalHolderWorker = jdbc.sql("SELECT holder_worker_id FROM parcel WHERE id = :id")
                    .param("id", parcelId).query(Long.class).single();
            long activeTripParcels = jdbc.sql("SELECT COUNT(*) FROM trip_parcel WHERE parcel_id = :id AND closed_event_id IS NULL")
                    .param("id", parcelId).query(Long.class).single();
            long pickupEvents = jdbc.sql("SELECT COUNT(*) FROM parcel_event WHERE parcel_id = :id AND event_type = 'COURIER_PICKED_UP'")
                    .param("id", parcelId).query(Long.class).single();

            assertEquals(1, pickedUp201.get());
            assertEquals(authRequests - 1, alreadyPickedUp200.get());
            assertEquals(totalRequests - authRequests, rejectedConflictOrForbidden.get());
            assertEquals(0, unexpectedOr5xx.get());
            assertEquals("OUT_FOR_DELIVERY", finalStage);
            assertEquals(authCourier.workerId(), finalHolderWorker);
            assertEquals(1L, activeTripParcels);
            assertEquals(1L, pickupEvents);

            var stats = latencyStats(latenciesMs);
            Map<String, Object> s2 = new LinkedHashMap<>();
            s2.put("concurrentRequests", totalRequests);
            s2.put("authorizedCourierRequests", authRequests);
            s2.put("rivalCourierRequests", totalRequests - authRequests);
            s2.put("freshPickup201Count", pickedUp201.get());
            s2.put("idempotentAlreadyPickedUp200Count", alreadyPickedUp200.get());
            s2.put("rejectedConflictOrForbiddenCount", rejectedConflictOrForbidden.get());
            s2.put("unexpectedOr5xxCount", unexpectedOr5xx.get());
            s2.put("wallTimeMs", round2(wallMs));
            s2.put("p50Ms", stats.p50());
            s2.put("p95Ms", stats.p95());
            s2.put("p99Ms", stats.p99());
            s2.put("innodbRowLockWaitsDelta", rowLockWaitsDelta);
            s2.put("finalStage", finalStage);
            s2.put("activeTripParcelRows", activeTripParcels);
            s2.put("pickupEventRows", pickupEvents);
            REPORT.put("scenario2_sameWaybillConcurrentPickup", s2);
        } finally {
            burstPool.shutdownNow();
            for (var c : clients) {
                c.close();
            }
        }
    }

    @Test
    @Order(3)
    void scenario3_duplicateDeliveryAndScenario5_duplicateMessageRedelivery() throws Exception {
        activateOnce("dispatcher-zhou");
        long network = jdbc.sql("SELECT id FROM org_unit WHERE code='JIANGAN-DEMO'").query(Long.class).single();
        var courier = createCourier(network, "ps3-c-" + shortId());
        String waybill = "PERF-S3-" + shortId();
        long parcelId = insertOutForDeliveryParcel(network, courier.workerId(), waybill);

        // Scenario 3: 50 concurrent duplicate delivery attempts with DISTINCT idempotency keys.
        int concurrency = 50;
        List<AuthHttpClient> courierSessions = new ArrayList<>(concurrency);
        List<JsonNode> csrfs = new ArrayList<>(concurrency);
        try (var seedCourier = loginAccount(courier.loginName())) {
            String sid = seedCourier.sessionId();
            JsonNode sharedCsrf = seedCourier.csrf();
            for (int i = 0; i < concurrency; i++) {
                courierSessions.add(AuthHttpClient.withSession(port, sid));
                csrfs.add(sharedCsrf);
            }
        }

        AtomicInteger deliveredOk = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        AtomicInteger unexpectedOr5xx = new AtomicInteger();
        CopyOnWriteArrayList<Double> s3Latencies = new CopyOnWriteArrayList<>();
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(concurrency);
        try {
            List<Future<?>> futures = new ArrayList<>(concurrency);
            for (int i = 0; i < concurrency; i++) {
                final AuthHttpClient client = courierSessions.get(i);
                final JsonNode csrf = csrfs.get(i);
                final String key = "perf-s3-del-" + i + "-" + shortId();
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await(15, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    long t0 = System.nanoTime();
                    try {
                        var resp = client.post("/staff/parcels/" + parcelId + "/delivery-results",
                                Map.of("signType", "SELF"), csrf, key);
                        s3Latencies.add((System.nanoTime() - t0) / 1_000_000.0);
                        int code = resp.statusCode();
                        if (code == 200) {
                            deliveredOk.incrementAndGet();
                        } else if (code == 404 || code == 409) {
                            rejected.incrementAndGet();
                        } else {
                            unexpectedOr5xx.incrementAndGet();
                        }
                    } catch (Exception ex) {
                        s3Latencies.add((System.nanoTime() - t0) / 1_000_000.0);
                        unexpectedOr5xx.incrementAndGet();
                    }
                }));
            }
            assertTrue(ready.await(15, TimeUnit.SECONDS));
            start.countDown();
            for (var f : futures) {
                f.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
            for (var c : courierSessions) {
                c.close();
            }
        }

        // Drain all due outbox rows to trigger settlement accrual for this parcel.
        int relayed = 0;
        while (true) {
            int batchRelayed = outboxRelay.relayPending(network, BeijingTime.now().plusSeconds(1));
            relayed += batchRelayed;
            if (batchRelayed == 0) {
                break;
            }
        }
        assertTrue(relayed >= 1);

        long deliveryEvents = jdbc.sql("""
                SELECT COUNT(*) FROM parcel_event WHERE parcel_id = :id AND event_type = 'DELIVERED_TO_RECIPIENT'
                """).param("id", parcelId).query(Long.class).single();
        long deliveryResults = jdbc.sql("""
                SELECT COUNT(*) FROM delivery_result WHERE parcel_id = :id AND kind = 'DELIVERED_TO_RECIPIENT'
                """).param("id", parcelId).query(Long.class).single();
        long feeRows = jdbc.sql("""
                SELECT COUNT(*) FROM settlement_ledger WHERE parcel_id = :id AND biz_type = 'DELIVERY_FEE'
                """).param("id", parcelId).query(Long.class).single();

        assertEquals(1, deliveredOk.get());
        assertEquals(concurrency - 1, rejected.get());
        assertEquals(0, unexpectedOr5xx.get());
        assertEquals(1L, deliveryEvents);
        assertEquals(1L, deliveryResults);
        assertEquals(1L, feeRows);

        var s3Stats = latencyStats(s3Latencies);
        Map<String, Object> s3 = new LinkedHashMap<>();
        s3.put("concurrentRequests", concurrency);
        s3.put("successCount", deliveredOk.get());
        s3.put("rejectedCount", rejected.get());
        s3.put("unexpectedOr5xxCount", unexpectedOr5xx.get());
        s3.put("p50Ms", s3Stats.p50());
        s3.put("p95Ms", s3Stats.p95());
        s3.put("effectiveDeliveryEvents", deliveryEvents);
        s3.put("effectiveDeliveryResults", deliveryResults);
        s3.put("settlementFeeEntries", feeRows);
        REPORT.put("scenario3_duplicateDelivery", s3);

        // Scenario 5: Duplicate message redelivery (50 redeliveries: 20 sequential + 30 concurrent) on same outbox row.
        long outboxId = jdbc.sql("""
                SELECT id FROM outbox_event WHERE parcel_id = :id AND event_type = 'PARCEL_DELIVERED'
                ORDER BY id DESC LIMIT 1
                """).param("id", parcelId).query(Long.class).single();

        CopyOnWriteArrayList<Double> s5Latencies = new CopyOnWriteArrayList<>();
        AtomicInteger redeliverDone = new AtomicInteger();
        AtomicInteger redeliverFail = new AtomicInteger();

        try (var dispatcher = login(port, "dispatcher-zhou")) {
            JsonNode csrf = dispatcher.csrf();
            for (int i = 0; i < 20; i++) {
                long t0 = System.nanoTime();
                var res = expect(200, dispatcher.post("/staff/mq/outbox/" + outboxId + "/redeliver", Map.of(), csrf));
                s5Latencies.add((System.nanoTime() - t0) / 1_000_000.0);
                if ("DONE".equals(res.path("consumeResult").asText()) && res.path("deliveryFeeCount").asLong() == 1L) {
                    redeliverDone.incrementAndGet();
                } else {
                    redeliverFail.incrementAndGet();
                }
            }
        }

        int concurrentRedeliver = 30;
        List<AuthHttpClient> dispClients = new ArrayList<>(10);
        List<JsonNode> dispCsrfs = new ArrayList<>(10);
        try (var seedDisp = login(port, "dispatcher-zhou")) {
            String sid = seedDisp.sessionId();
            JsonNode csrf = seedDisp.csrf();
            for (int i = 0; i < 10; i++) {
                dispClients.add(AuthHttpClient.withSession(port, sid));
                dispCsrfs.add(csrf);
            }
        }
        CountDownLatch s5Ready = new CountDownLatch(10);
        CountDownLatch s5Start = new CountDownLatch(1);
        var s5Pool = Executors.newFixedThreadPool(10);
        try {
            List<Future<?>> futures = new ArrayList<>(10);
            for (int t = 0; t < 10; t++) {
                final AuthHttpClient client = dispClients.get(t);
                final JsonNode csrf = dispCsrfs.get(t);
                futures.add(s5Pool.submit(() -> {
                    s5Ready.countDown();
                    try {
                        s5Start.await(15, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    for (int k = 0; k < 3; k++) {
                        long t0 = System.nanoTime();
                        try {
                            var resp = client.post("/staff/mq/outbox/" + outboxId + "/redeliver", Map.of(), csrf);
                            s5Latencies.add((System.nanoTime() - t0) / 1_000_000.0);
                            if (resp.statusCode() == 200) {
                                JsonNode body = json.readTree(resp.body());
                                if ("DONE".equals(body.path("consumeResult").asText())
                                        && body.path("deliveryFeeCount").asLong() == 1L) {
                                    redeliverDone.incrementAndGet();
                                } else {
                                    redeliverFail.incrementAndGet();
                                }
                            } else {
                                redeliverFail.incrementAndGet();
                            }
                        } catch (Exception ex) {
                            s5Latencies.add((System.nanoTime() - t0) / 1_000_000.0);
                            redeliverFail.incrementAndGet();
                        }
                    }
                }));
            }
            assertTrue(s5Ready.await(15, TimeUnit.SECONDS));
            s5Start.countDown();
            for (var f : futures) {
                f.get(60, TimeUnit.SECONDS);
            }
        } finally {
            s5Pool.shutdownNow();
            for (var d : dispClients) {
                d.close();
            }
        }

        long feesAfterRedeliver = jdbc.sql("""
                SELECT COUNT(*) FROM settlement_ledger WHERE parcel_id = :id AND biz_type = 'DELIVERY_FEE'
                """).param("id", parcelId).query(Long.class).single();
        String dedupStatus = jdbc.sql("""
                SELECT consume_status FROM mq_consume_dedup WHERE biz_key = :k
                """).param("k", "outbox:" + outboxId).query(String.class).single();

        assertEquals(20 + concurrentRedeliver, redeliverDone.get());
        assertEquals(0, redeliverFail.get());
        assertEquals(1L, feesAfterRedeliver);
        assertEquals("DONE", dedupStatus);

        var s5Stats = latencyStats(s5Latencies);
        Map<String, Object> s5 = new LinkedHashMap<>();
        s5.put("totalDeliveriesIncludingInitial", 1 + 20 + concurrentRedeliver);
        s5.put("duplicateRedeliveries", 20 + concurrentRedeliver);
        s5.put("idempotentDoneCount", redeliverDone.get());
        s5.put("failedCount", redeliverFail.get());
        s5.put("avgMs", s5Stats.avg());
        s5.put("p95Ms", s5Stats.p95());
        s5.put("actualSettlementEntries", feesAfterRedeliver);
        s5.put("dedupStatus", dedupStatus);
        REPORT.put("scenario5_duplicateMessageRedelivery", s5);
    }

    @Test
    @Order(4)
    void scenario6_serviceFaultRecovery() throws Exception {
        activateOnce("dispatcher-zhou");
        long network = jdbc.sql("SELECT id FROM org_unit WHERE code='JIANGAN-DEMO'").query(Long.class).single();
        var courier = createCourier(network, "ps6-c-" + shortId());

        int backlogSize = 50;
        List<Long> parcelIds = new ArrayList<>(backlogSize);
        for (int i = 0; i < backlogSize; i++) {
            parcelIds.add(insertOutForDeliveryParcel(network, courier.workerId(), "PERF-S6-" + shortId() + "-" + i));
        }

        try (var dispatcher = login(port, "dispatcher-zhou");
             var courierClient = loginAccount(courier.loginName())) {
            // Drain any unrelated prior due pending outbox items so backlog measurement is isolated.
            while (outboxRelay.relayPending(network, BeijingTime.now().plusSeconds(1)) > 0) {
                // keep draining in batches
            }

            // 1. Pause message consumption (simulate consumer/MQ outage).
            expect(200, dispatcher.post("/staff/mq/relay/pause", Map.of(), dispatcher.csrf()));

            // 2. Deliver all 50 parcels while consumption is paused.
            JsonNode courierCsrf = courierClient.csrf();
            for (long pid : parcelIds) {
                expect(200, courierClient.post("/staff/parcels/" + pid + "/delivery-results",
                        Map.of("signType", "SELF"), courierCsrf, "perf-s6-del-" + pid));
            }

            // 3. Measure backlog & consistency audit BEFORE recovery.
            var obsBefore = expect(200, dispatcher.get("/staff/governance/observability")).path("business");
            long pendingBefore = obsBefore.path("outboxPendingCount").asLong();
            long feesBefore = jdbc.sql("""
                    SELECT COUNT(*) FROM settlement_ledger
                    WHERE parcel_id IN (:ids) AND biz_type = 'DELIVERY_FEE'
                    """).param("ids", parcelIds).query(Long.class).single();
            var auditBefore = expect(200, dispatcher.get("/staff/consistency/audit?limit=200"));
            long auditErrorsBefore = auditBefore.path("errorCount").asLong();
            long auditPendingBefore = auditBefore.path("pendingAsyncCount").asLong();

            assertEquals(backlogSize, pendingBefore);
            assertEquals(0L, feesBefore);
            assertEquals(0L, auditErrorsBefore);
            assertEquals(backlogSize, auditPendingBefore);
            assertFalse(auditBefore.path("healthy").asBoolean());

            // 4. Resume consumption and time full backlog drainage.
            long resumeStart = System.nanoTime();
            var resumeResp = expect(200, dispatcher.post("/staff/mq/relay/resume", Map.of(), dispatcher.csrf()));
            double recoveryMs = (System.nanoTime() - resumeStart) / 1_000_000.0;
            int relayedCount = resumeResp.path("relayedCount").asInt();

            // 5. Verify post-recovery data consistency.
            var obsAfter = expect(200, dispatcher.get("/staff/governance/observability")).path("business");
            long pendingAfter = obsAfter.path("outboxPendingCount").asLong();
            long feesAfter = jdbc.sql("""
                    SELECT COUNT(*) FROM settlement_ledger
                    WHERE parcel_id IN (:ids) AND biz_type = 'DELIVERY_FEE'
                    """).param("ids", parcelIds).query(Long.class).single();
            var auditAfter = expect(200, dispatcher.get("/staff/consistency/audit?limit=200"));

            assertEquals(backlogSize, relayedCount);
            assertEquals(0L, pendingAfter);
            assertEquals(backlogSize, feesAfter);
            assertEquals(0L, auditAfter.path("errorCount").asLong());
            assertEquals(0L, auditAfter.path("pendingAsyncCount").asLong());
            assertTrue(auditAfter.path("healthy").asBoolean());

            Map<String, Object> s6 = new LinkedHashMap<>();
            s6.put("backlogMessages", pendingBefore);
            s6.put("feesBeforeRecovery", feesBefore);
            s6.put("auditPendingAsyncBefore", auditPendingBefore);
            s6.put("auditErrorsBefore", auditErrorsBefore);
            s6.put("relayedMessages", relayedCount);
            s6.put("recoveryTimeMs", round2(recoveryMs));
            s6.put("recoveryThroughputMsgPerSec", round2(relayedCount / (recoveryMs / 1000.0)));
            s6.put("pendingAfterRecovery", pendingAfter);
            s6.put("feesAfterRecovery", feesAfter);
            s6.put("auditHealthyAfter", auditAfter.path("healthy").asBoolean());
            s6.put("auditErrorsAfter", auditAfter.path("errorCount").asLong());
            REPORT.put("scenario6_serviceFaultRecovery", s6);
        }
    }

    @Test
    @Order(5)
    void scenario4a_redisCacheOnAndScenario4c_redisOutageFallback() throws Exception {
        activateOnce("dispatcher-zhou");
        long network = jdbc.sql("SELECT id FROM org_unit WHERE code='JIANGAN-DEMO'").query(Long.class).single();
        long trackedParcelId = insertTrackedParcelWithTimeline(network, "+8610000000101", "PERF-S4-" + shortId());

        Map<String, Object> onMetrics = runReadCacheWorkload(
                port, jdbc, readCache, otpInbox, trackedParcelId, 16, 25);
        REPORT.put("scenario4a_redisCacheOn", onMetrics);

        // Scenario 4c: Stop live Redis container and verify 0% error rate graceful fallback to MySQL.
        REDIS.stop();
        try (var recipient = loginRecipient(port, jdbc, otpInbox, "+8610000000101")) {
            int probeCount = 50;
            int ok = 0;
            List<Double> outageLatencies = new ArrayList<>(probeCount);
            for (int i = 0; i < probeCount; i++) {
                long t0 = System.nanoTime();
                var resp = recipient.get("/me/parcels/" + trackedParcelId);
                outageLatencies.add((System.nanoTime() - t0) / 1_000_000.0);
                if (resp.statusCode() == 200) {
                    ok++;
                }
            }
            assertEquals(probeCount, ok);
            var stats = latencyStats(outageLatencies);
            Map<String, Object> s4c = new LinkedHashMap<>();
            s4c.put("requests", probeCount);
            s4c.put("http200Count", ok);
            s4c.put("errorRatePct", 0.0);
            s4c.put("avgMs", stats.avg());
            s4c.put("p95Ms", stats.p95());
            REPORT.put("scenario4c_redisOutageFallback", s4c);
        }
    }

    static Map<String, Object> runReadCacheWorkload(
            int port, JdbcClient jdbc, ReadCache readCache, Path otpInbox,
            long trackedParcelId, int concurrency, int loopsPerThread) throws Exception {
        int total = concurrency * loopsPerThread;

        // Workload A: GET /api/v1/me/parcels/{id} (Recipient tracking detail).
        List<AuthHttpClient> recipientClients = new ArrayList<>(concurrency);
        Map<String, Object> trackingResult;
        try {
            try (var seedRecipient = loginRecipient(port, jdbc, otpInbox, "+8610000000101")) {
                expect(200, seedRecipient.get("/me/parcels/" + trackedParcelId));
                String sessionId = seedRecipient.sessionId();
                for (int i = 0; i < concurrency; i++) {
                    recipientClients.add(AuthHttpClient.withSession(port, sessionId));
                }
            }
            // Symmetric unmeasured concurrent warm-up (16 x 3 = 48 requests) before capturing metrics.
            executeConcurrentGets(recipientClients, "/me/parcels/" + trackedParcelId, 3, jdbc, readCache);
            trackingResult = executeConcurrentGets(
                    recipientClients, "/me/parcels/" + trackedParcelId, loopsPerThread, jdbc, readCache);
        } finally {
            for (var c : recipientClients) {
                c.close();
            }
        }

        // Workload B: GET /api/v1/staff/areas?page=1&pageSize=20 (Station areas list).
        List<AuthHttpClient> staffClients = new ArrayList<>(concurrency);
        Map<String, Object> areasResult;
        try {
            try (var seedDispatcher = login(port, "dispatcher-zhou")) {
                expect(200, seedDispatcher.get("/staff/areas?page=1&pageSize=20"));
                String sessionId = seedDispatcher.sessionId();
                for (int i = 0; i < concurrency; i++) {
                    staffClients.add(AuthHttpClient.withSession(port, sessionId));
                }
            }
            executeConcurrentGets(staffClients, "/staff/areas?page=1&pageSize=20", 3, jdbc, readCache);
            areasResult = executeConcurrentGets(
                    staffClients, "/staff/areas?page=1&pageSize=20", loopsPerThread, jdbc, readCache);
        } finally {
            for (var c : staffClients) {
                c.close();
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("cacheEnabled", readCache.isEnabled());
        result.put("totalRequestsPerEndpoint", total);
        result.put("concurrency", concurrency);
        result.put("recipientTrackingDetail", trackingResult);
        result.put("staffStationAreas", areasResult);
        return result;
    }

    private static Map<String, Object> executeConcurrentGets(
            List<AuthHttpClient> clients, String path, int loopsPerThread,
            JdbcClient jdbc, ReadCache readCache) throws Exception {
        int concurrency = clients.size();
        int total = concurrency * loopsPerThread;
        long hitsBefore = readCache.hitCount();
        long missesBefore = readCache.missCount();
        long bypassBefore = readCache.bypassCount();
        long comSelectBefore = queryGlobalStatus(jdbc, "Com_select");

        AtomicInteger okCount = new AtomicInteger();
        AtomicInteger errCount = new AtomicInteger();
        CopyOnWriteArrayList<Double> latencies = new CopyOnWriteArrayList<>();
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(concurrency);
        try {
            List<Future<?>> futures = new ArrayList<>(concurrency);
            for (int t = 0; t < concurrency; t++) {
                final AuthHttpClient client = clients.get(t);
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await(15, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    for (int k = 0; k < loopsPerThread; k++) {
                        long t0 = System.nanoTime();
                        try {
                            var resp = client.get(path);
                            latencies.add((System.nanoTime() - t0) / 1_000_000.0);
                            if (resp.statusCode() == 200) {
                                okCount.incrementAndGet();
                            } else {
                                errCount.incrementAndGet();
                            }
                        } catch (Exception ex) {
                            latencies.add((System.nanoTime() - t0) / 1_000_000.0);
                            errCount.incrementAndGet();
                        }
                    }
                }));
            }
            assertTrue(ready.await(15, TimeUnit.SECONDS));
            long wallStart = System.nanoTime();
            start.countDown();
            for (var f : futures) {
                f.get(60, TimeUnit.SECONDS);
            }
            double wallSec = (System.nanoTime() - wallStart) / 1_000_000_000.0;
            // SHOW GLOBAL STATUS increments Com_show_status (not Com_select), so delta is exact.
            long comSelectDelta = Math.max(0L, queryGlobalStatus(jdbc, "Com_select") - comSelectBefore);
            long hitsDelta = readCache.hitCount() - hitsBefore;
            long missesDelta = readCache.missCount() - missesBefore;
            long bypassDelta = readCache.bypassCount() - bypassBefore;

            assertEquals(total, okCount.get());
            assertEquals(0, errCount.get());

            var stats = latencyStats(latencies);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("requests", total);
            m.put("throughputQps", round2(total / wallSec));
            m.put("avgMs", stats.avg());
            m.put("p50Ms", stats.p50());
            m.put("p95Ms", stats.p95());
            m.put("p99Ms", stats.p99());
            m.put("mysqlComSelectDelta", comSelectDelta);
            m.put("mysqlSelectsPerRequest", round2((double) comSelectDelta / total));
            m.put("cacheHits", hitsDelta);
            m.put("cacheMisses", missesDelta);
            m.put("cacheBypasses", bypassDelta);
            return m;
        } finally {
            pool.shutdownNow();
        }
    }

    static long insertTrackedParcelWithTimeline(JdbcClient jdbc, long network, String phone, String waybill) {
        LocalDateTime now = BeijingTime.now();
        long parcel = insert(jdbc, jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, recipient_phone, recipient_name, stage, holder_kind,
                    created_at, updated_at)
                VALUES (:n, :w, :p, '压测收件人', 'DELIVERED', 'RECIPIENT', :now, :now)
                """).param("n", network).param("w", waybill).param("p", phone).param("now", now));
        jdbc.sql("""
                INSERT INTO delivery_agreement (parcel_id, method, home_address, confirmation_source, confirmed_at)
                VALUES (:p, 'HOME', '兴业路 88号 1栋 101', 'SYNTHETIC', :now)
                """).param("p", parcel).param("now", now).update();
        for (String type : List.of("INBOUND_RECEIVED", "COURIER_PICKED_UP", "DELIVERED_TO_RECIPIENT")) {
            long op = insert(jdbc, jdbc.sql("""
                    INSERT INTO operation_receipt (actor_type, actor_id, command, operation_key, request_hash)
                    SELECT 'EMPLOYEE', id, 'PERF-SEED', :key, UNHEX(SHA2(:key, 256))
                    FROM employee_account WHERE login_name='dispatcher-zhou'
                    """).param("key", parcel + "-" + type + "-" + UUID.randomUUID()));
            jdbc.sql("""
                    INSERT INTO parcel_event (parcel_id, event_type, actor_employee_id, actor_unit_id,
                        operation_receipt_id, occurred_at, details)
                    SELECT :p, :t, id, unit_id, :op, :now, JSON_OBJECT()
                    FROM employee_account WHERE login_name='dispatcher-zhou'
                    """).param("p", parcel).param("t", type).param("op", op).param("now", now).update();
        }
        return parcel;
    }

    private long insertTrackedParcelWithTimeline(long network, String phone, String waybill) {
        return insertTrackedParcelWithTimeline(jdbc, network, phone, waybill);
    }

    static AuthHttpClient loginRecipient(int port, JdbcClient jdbc, Path otpInbox, String phone) throws Exception {
        jdbc.sql("DELETE FROM recipient_login_challenge").update();
        var client = new AuthHttpClient(port);
        var challenge = expect(202, client.post("/recipient-auth/otp-challenges",
                Map.of("phone", phone), client.csrf()));
        String challengeId = challenge.path("challengeId").asText();
        long recipientId = jdbc.sql("SELECT id FROM recipient_account WHERE normalized_phone = :p")
                .param("p", phone).query(Long.class).single();
        String code = Files.readString(otpInbox.resolve(recipientId + ".txt")).trim();
        expect(200, client.post("/recipient-auth/login",
                Map.of("phone", phone, "challengeId", challengeId, "code", code), client.csrf()));
        return client;
    }

    private long insertReadyForHomePickupParcel(long network, long workerId, long shiftId, String waybill) {
        LocalDateTime now = BeijingTime.now();
        long area = jdbc.sql("SELECT id FROM delivery_area WHERE network_id = :n ORDER BY id LIMIT 1")
                .param("n", network).query(Long.class).optional().orElseGet(() -> insert(jdbc.sql("""
                        INSERT INTO delivery_area (network_id, code, name, active)
                        VALUES (:n, :c, '压测片区', TRUE)
                        """).param("n", network).param("c", "PA-" + shortId())));
        long parcel = insert(jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, recipient_phone, address_area_id, stage, holder_kind,
                    holder_unit_id, created_at, updated_at)
                VALUES (:n, :w, '+8610000000101', :a, 'IN_STATION', 'NETWORK', :n, :now, :now)
                """).param("n", network).param("w", waybill).param("a", area).param("now", now));
        jdbc.sql("""
                INSERT INTO delivery_agreement (parcel_id, method, home_address, confirmation_source, confirmed_at)
                VALUES (:p, 'HOME', '并发抢领测试地址', 'SYNTHETIC', :now)
                """).param("p", parcel).param("now", now).update();
        long batch = insert(jdbc.sql("""
                INSERT INTO inbound_batch (network_id, source_system, source_batch_no, source_fingerprint, imported_by, imported_at)
                SELECT :n, 'SYNTHETIC', :src, UNHEX(SHA2(:src, 256)), id, :now
                FROM employee_account WHERE login_name='dispatcher-zhou'
                """).param("n", network).param("src", "PS2-B-" + shortId()).param("now", now));
        long scanEvent = event(parcel, "INBOUND_RECEIVED", "dispatcher-zhou");
        jdbc.sql("""
                INSERT INTO inbound_receipt (batch_id, parcel_id, scan_event_id, received_by, received_at, matched_area_id)
                SELECT :b, :p, :e, id, :now, :a
                FROM employee_account WHERE login_name='dispatcher-zhou'
                """).param("b", batch).param("p", parcel).param("e", scanEvent).param("now", now).param("a", area).update();
        long authOp = insert(jdbc.sql("""
                INSERT INTO operation_receipt (actor_type, actor_id, command, operation_key, request_hash)
                SELECT 'EMPLOYEE', id, 'PERF-AUTH', :key, UNHEX(SHA2(:key, 256))
                FROM employee_account WHERE login_name='dispatcher-zhou'
                """).param("key", "perf-auth-" + parcel));
        jdbc.sql("""
                INSERT INTO parcel_authorization
                    (parcel_id, kind, status, unit_id, authorized_worker_id, shift_id, auto_operation_id, valid_until, version)
                VALUES (:p, 'HOME_PICKUP', 'ACTIVE', :n, :w, :shift, :op, :until, 0)
                """).param("p", parcel).param("n", network).param("w", workerId)
                .param("shift", shiftId).param("op", authOp).param("until", now.plusHours(4)).update();
        return parcel;
    }

    private long insertOutForDeliveryParcel(long network, long worker, String waybill) {
        LocalDateTime now = BeijingTime.now();
        long parcel = insert(jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, recipient_phone, stage, holder_kind, holder_worker_id,
                    created_at, updated_at)
                VALUES (:n, :w, '+8610000000101', 'OUT_FOR_DELIVERY', 'WORKER', :worker, :now, :now)
                """).param("n", network).param("w", waybill).param("worker", worker).param("now", now));
        jdbc.sql("""
                INSERT INTO delivery_agreement (parcel_id, method, home_address, confirmation_source, confirmed_at)
                VALUES (:p, 'HOME', '性能签收地址', 'SYNTHETIC', :now)
                """).param("p", parcel).param("now", now).update();
        long shift = jdbc.sql("""
                SELECT s.id FROM duty_shift s JOIN shift_member m ON m.shift_id=s.id
                WHERE s.unit_id=:n AND m.worker_id=:w ORDER BY s.id DESC LIMIT 1
                """).param("n", network).param("w", worker).query(Long.class).single();
        long trip = jdbc.sql("SELECT id FROM delivery_trip WHERE worker_id=:w AND origin_unit_id=:u AND status='OPEN'")
                .param("w", worker).param("u", network).query(Long.class).optional().orElseGet(() ->
                        insert(jdbc.sql("""
                                INSERT INTO delivery_trip (origin_unit_id, shift_id, worker_id, status, opened_at, route_version)
                                VALUES (:u, :s, :w, 'OPEN', :now, 0)
                                """).param("u", network).param("s", shift).param("w", worker).param("now", now)));
        long pickedEvent = event(parcel, "COURIER_PICKED_UP", "dispatcher-zhou");
        jdbc.sql("INSERT INTO trip_parcel (trip_id, parcel_id, received_event_id) VALUES (:t, :p, :e)")
                .param("t", trip).param("p", parcel).param("e", pickedEvent).update();
        return parcel;
    }

    private record CourierFixture(String loginName, long workerId, long shiftId) {}

    private CourierFixture createCourier(long network, String loginName) {
        LocalDateTime now = BeijingTime.now();
        long worker = insert(jdbc.sql("""
                INSERT INTO worker_profile (unit_id, worker_no, kind, display_name)
                VALUES (:u, :no, 'NETWORK_COURIER', :name)
                """).param("u", network).param("no", "PW-" + shortId()).param("name", "性能配送员-" + loginName));
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, worker_id, login_name, password_hash, role_code, status,
                    must_change_password)
                VALUES (:u, :w, :login, :hash, 'NETWORK_COURIER', 'ACTIVE', FALSE)
                """).param("u", network).param("w", worker).param("login", loginName)
                .param("hash", passwords.encode("Perf-Pass-001")).update();
        LocalDateTime start = now.minusHours(1);
        long shift = insert(jdbc.sql("""
                INSERT INTO duty_shift (unit_id, service_date, code, starts_at, ends_at)
                VALUES (:u, :d, :code, :s, :e)
                """).param("u", network).param("d", start.toLocalDate())
                .param("code", "PS-" + shortId()).param("s", start).param("e", start.plusHours(8)));
        jdbc.sql("INSERT INTO shift_member (shift_id, worker_id, duty_status) VALUES (:s, :w, 'ON_DUTY')")
                .param("s", shift).param("w", worker).update();
        return new CourierFixture(loginName, worker, shift);
    }

    private AuthHttpClient loginAccount(String loginName) throws Exception {
        var client = new AuthHttpClient(port);
        expect(200, client.post("/employee-auth/login",
                Map.of("loginName", loginName, "password", "Perf-Pass-001"), client.csrf()));
        return client;
    }

    private long event(long parcel, String type, String loginName) {
        long operation = insert(jdbc.sql("""
                INSERT INTO operation_receipt (actor_type, actor_id, command, operation_key, request_hash)
                SELECT 'EMPLOYEE', id, 'PERF-TEST', :key, UNHEX(SHA2(:key, 256))
                FROM employee_account WHERE login_name=:login
                """).param("key", parcel + "-" + type + "-" + UUID.randomUUID()).param("login", loginName));
        return insert(jdbc.sql("""
                INSERT INTO parcel_event (parcel_id, event_type, actor_employee_id, actor_unit_id, operation_receipt_id,
                    occurred_at, details)
                SELECT :p, :t, id, unit_id, :op, :now, JSON_OBJECT()
                FROM employee_account WHERE login_name=:login
                """).param("p", parcel).param("t", type).param("op", operation)
                .param("now", BeijingTime.now()).param("login", loginName));
    }

    private long mysqlGlobalStatus(String name) {
        return queryGlobalStatus(jdbc, name);
    }

    static long queryGlobalStatus(JdbcClient jdbc, String name) {
        return jdbc.sql("SHOW GLOBAL STATUS WHERE Variable_name = :n")
                .param("n", name)
                .query((rs, rowNum) -> Long.parseLong(rs.getString("Value")))
                .single();
    }

    private void activateOnce(String loginName) throws Exception {
        activateOnce(port, jdbc, loginName);
    }

    static void activateOnce(int port, JdbcClient jdbc, String loginName) throws Exception {
        boolean mustChange = jdbc.sql("SELECT must_change_password FROM employee_account WHERE login_name=:login")
                .param("login", loginName).query(Boolean.class).single();
        if (mustChange) {
            activate(port, loginName);
        }
    }

    private long insert(JdbcClient.StatementSpec spec) {
        return insert(jdbc, spec);
    }

    private static long insert(JdbcClient ignored, JdbcClient.StatementSpec spec) {
        var key = new GeneratedKeyHolder();
        spec.update(key, "id");
        return key.getKey().longValue();
    }

    record LatencyStats(double avg, double p50, double p95, double p99) {}

    static LatencyStats latencyStats(List<Double> samples) {
        double[] arr = samples.stream().mapToDouble(Double::doubleValue).toArray();
        Arrays.sort(arr);
        double sum = 0.0;
        for (double v : arr) {
            sum += v;
        }
        return new LatencyStats(
                round2(sum / arr.length),
                round2(percentile(arr, 0.50)),
                round2(percentile(arr, 0.95)),
                round2(percentile(arr, 0.99)));
    }

    private static double percentile(double[] sorted, double p) {
        int idx = Math.max(0, Math.min(sorted.length - 1, (int) Math.ceil(p * sorted.length) - 1));
        return sorted[idx];
    }

    static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }
}
