package org.example.delivery;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.example.delivery.redis.ReadCache;
import org.example.delivery.station.StationQueries;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Controlled multi-round benchmark for GET /api/v1/staff/areas comparing ReadCache ON vs OFF
 * across both the current small table (2 areas) and a larger area set (200 areas, paginated).
 *
 * Run with:
 *   ./mvnw.cmd -B -ntp -Duser.timezone=Asia/Shanghai -Dtest=StationAreasCacheBenchmarkRunner test
 */
@Import(TestcontainersConfiguration.class)
@ActiveProfiles("identity-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "delivery.demo.temporary-password=TempPass!2026",
        "delivery.ai-support.enabled=false",
        "delivery.rocketmq.enabled=false",
        "delivery.sentinel.inbound-scan.qps=2000",
        "delivery.sentinel.tracking-recipient.qps=2000",
        "delivery.sentinel.settlement-query.qps=2000"
})
class StationAreasCacheBenchmarkRunner {
    private static final String TEMP_PASSWORD = "TempPass!2026";
    private static final String LIVE_PASSWORD = "BenchPass!2026";

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired ObjectMapper json;
    @Autowired StationQueries stationQueries;
    @Autowired ReadCache defaultCache;

    @Test
    void measureSmallAndLargeAreaSetsCacheOnVsOff() throws Exception {
        activateDispatcher();
        long networkId = jdbc.sql("SELECT id FROM org_unit WHERE code='JIANGAN-DEMO'").query(Long.class).single();

        ReadCache cacheOn = new ReadCache(redis, json, "bench-on", true);
        ReadCache cacheOff = new ReadCache(redis, json, "bench-off", false);

        try {
            System.out.println("=== BENCHMARK: SMALL TABLE (2 areas, page=1&pageSize=20) ===");
            runRounds("SMALL_CACHE_ON", cacheOn, "/staff/areas?page=1&pageSize=20", 3);
            runRounds("SMALL_CACHE_OFF", cacheOff, "/staff/areas?page=1&pageSize=20", 3);

            // Seed 198 additional active areas (total 200) for the larger dataset comparison
            for (int i = 1; i <= 198; i++) {
                jdbc.sql("""
                        INSERT INTO delivery_area (network_id, code, name, active)
                        VALUES (:net, :code, :name, TRUE)
                        """)
                        .param("net", networkId)
                        .param("code", String.format("BENCH-%03d", i))
                        .param("name", String.format("基准片区-%03d", i))
                        .update();
            }
            ReadCache largeCacheOn = new ReadCache(redis, json, "bench-large-on", true);

            System.out.println("=== BENCHMARK: LARGE TABLE (200 areas, page=5&pageSize=20) ===");
            runRounds("LARGE_200_CACHE_ON", largeCacheOn, "/staff/areas?page=5&pageSize=20", 3);
            runRounds("LARGE_200_CACHE_OFF", cacheOff, "/staff/areas?page=5&pageSize=20", 3);
        } finally {
            ReflectionTestUtils.setField(stationQueries, "cache", defaultCache);
        }
    }

    private void runRounds(String label, ReadCache targetCache, String path, int rounds) throws Exception {
        ReflectionTestUtils.setField(stationQueries, "cache", targetCache);
        int concurrency = 16;
        int warmupPerThread = 3;
        int measurePerThread = 25; // 400 requests/round

        List<AuthHttpClient> clients = new ArrayList<>(concurrency);
        try (var seed = loginDispatcher()) {
            String sid = seed.sessionId();
            for (int i = 0; i < concurrency; i++) {
                clients.add(AuthHttpClient.withSession(port, sid));
            }
        }
        var pool = Executors.newFixedThreadPool(concurrency);
        try {
            // Symmetric warmup
            runBatch(pool, clients, path, warmupPerThread);

            for (int r = 1; r <= rounds; r++) {
                long selectsBefore = comSelect();
                long hitsBefore = targetCache.hitCount();
                long bypassBefore = targetCache.bypassCount();

                long t0 = System.nanoTime();
                var result = runBatch(pool, clients, path, measurePerThread);
                double wallMs = (System.nanoTime() - t0) / 1_000_000.0;

                long selectsDelta = comSelect() - selectsBefore;
                long hitsDelta = targetCache.hitCount() - hitsBefore;
                long bypassDelta = targetCache.bypassCount() - bypassBefore;
                double qps = result.latencies.size() / (wallMs / 1000.0);
                Collections.sort(result.latencies);
                double p50 = percentile(result.latencies, 0.50);
                double p95 = percentile(result.latencies, 0.95);
                double p99 = percentile(result.latencies, 0.99);
                double avg = result.latencies.stream().mapToDouble(Double::doubleValue).average().orElse(0);
                double errPct = (result.errors * 100.0) / Math.max(1, result.latencies.size());

                assertEquals(0, result.errors, label + " round " + r + " had errors");
                System.out.printf(
                        "%s round=%d reqs=%d qps=%.2f avg=%.2fms p50=%.2fms p95=%.2fms p99=%.2fms comSelect=%d (%.2f/req) hits=%d bypass=%d err=%.1f%%%n",
                        label, r, result.latencies.size(), qps, avg, p50, p95, p99,
                        selectsDelta, selectsDelta / (double) result.latencies.size(),
                        hitsDelta, bypassDelta, errPct);
            }
        } finally {
            pool.shutdownNow();
            for (var c : clients) c.close();
        }
    }

    private BatchRun runBatch(java.util.concurrent.ExecutorService pool, List<AuthHttpClient> clients,
                              String path, int loops) throws Exception {
        CountDownLatch ready = new CountDownLatch(clients.size());
        CountDownLatch start = new CountDownLatch(1);
        CopyOnWriteArrayList<Double> latencies = new CopyOnWriteArrayList<>();
        AtomicInteger errors = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        for (var client : clients) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                try {
                    start.await(15, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                for (int i = 0; i < loops; i++) {
                    long s = System.nanoTime();
                    try {
                        var resp = client.get(path);
                        latencies.add((System.nanoTime() - s) / 1_000_000.0);
                        if (resp.statusCode() != 200) errors.incrementAndGet();
                    } catch (Exception ex) {
                        latencies.add((System.nanoTime() - s) / 1_000_000.0);
                        errors.incrementAndGet();
                    }
                }
            }));
        }
        assertTrue(ready.await(15, TimeUnit.SECONDS));
        start.countDown();
        for (var f : futures) f.get(60, TimeUnit.SECONDS);
        return new BatchRun(new ArrayList<>(latencies), errors.get());
    }

    private long comSelect() {
        return jdbc.sql("SHOW GLOBAL STATUS WHERE Variable_name = 'Com_select'")
                .query((rs, idx) -> Long.parseLong(rs.getString("Value"))).single();
    }

    private static double percentile(List<Double> sorted, double p) {
        int idx = Math.min(sorted.size() - 1, Math.max(0, (int) Math.ceil(sorted.size() * p) - 1));
        return sorted.get(idx);
    }

    private void activateDispatcher() throws Exception {
        try (var c = new AuthHttpClient(port)) {
            var login = c.post("/employee-auth/login", Map.of("loginName", "dispatcher-zhou", "password", TEMP_PASSWORD), c.csrf());
            if (login.statusCode() == 200) {
                var body = json.readTree(login.body());
                if (body.path("mustChangePassword").asBoolean()) {
                    var changed = c.post("/employee-auth/password-changes",
                            Map.of("temporaryPassword", TEMP_PASSWORD, "newPassword", LIVE_PASSWORD), c.csrf());
                    assertEquals(200, changed.statusCode());
                }
            }
        }
    }

    private AuthHttpClient loginDispatcher() throws Exception {
        var c = new AuthHttpClient(port);
        var login = c.post("/employee-auth/login", Map.of("loginName", "dispatcher-zhou", "password", LIVE_PASSWORD), c.csrf());
        assertEquals(200, login.statusCode());
        return c;
    }

    private record BatchRun(List<Double> latencies, int errors) {}
}
