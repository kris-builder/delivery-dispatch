package org.example.delivery;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import org.example.delivery.redis.ReadCache;
import org.junit.jupiter.api.AfterAll;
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
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Companion runner for Scenario 4B (Redis ReadCache disabled baseline) against the same MySQL 8.4.13 container.
 */
@Import(TestcontainersConfiguration.class)
@ActiveProfiles({"identity-demo", "recipient-demo"})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "delivery.demo.temporary-password=Demo-Temporary-001",
        "delivery.cache.enabled=false",
        "delivery.redis.distributed-lock.enabled=false",
        "delivery.rocketmq.enabled=false",
        "delivery.sentinel.tracking-recipient.qps=5000"
})
class PerformanceExperimentRedisOffRunner {
    @TempDir
    static Path otpInbox;

    private static final Map<String, Object> REPORT = new LinkedHashMap<>();

    @DynamicPropertySource
    static void dynamicProps(DynamicPropertyRegistry properties) {
        properties.add("delivery.recipient.demo-inbox", () -> otpInbox.toAbsolutePath().toString());
    }

    @Autowired JdbcClient jdbc;
    @Autowired ReadCache readCache;
    @LocalServerPort int port;

    @AfterAll
    static void writeReport() throws Exception {
        String outPath = System.getProperty("perf.output.off", System.getenv("PERF_OUTPUT_OFF"));
        if (outPath != null && !outPath.isBlank()) {
            Path target = Path.of(outPath);
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            new ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(target.toFile(), REPORT);
        }
        System.out.println("=== PERF_EXPERIMENT_REDIS_OFF_JSON_START ===");
        System.out.println(new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(REPORT));
        System.out.println("=== PERF_EXPERIMENT_REDIS_OFF_JSON_END ===");
    }

    @Test
    void scenario4b_redisCacheOffBaseline() throws Exception {
        assertFalse(readCache.isEnabled());
        PerformanceExperimentRunner.activateOnce(port, jdbc, "dispatcher-zhou");
        long network = jdbc.sql("SELECT id FROM org_unit WHERE code='JIANGAN-DEMO'").query(Long.class).single();
        long trackedParcelId = PerformanceExperimentRunner.insertTrackedParcelWithTimeline(
                jdbc, network, "+8610000000101", "PERF-S4OFF-" + PerformanceExperimentRunner.shortId());

        Map<String, Object> offMetrics = PerformanceExperimentRunner.runReadCacheWorkload(
                port, jdbc, readCache, otpInbox, trackedParcelId, 16, 25);
        REPORT.put("scenario4b_redisCacheOff", offMetrics);
    }
}
