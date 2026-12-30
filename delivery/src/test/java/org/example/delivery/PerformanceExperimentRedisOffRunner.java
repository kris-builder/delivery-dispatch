package org.example.delivery;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import org.example.delivery.redis.ReadCache;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Companion runner for Scenario 4B (Redis ReadCache disabled baseline) against the same MySQL 8.4.13 container.
 */
@Import(TestcontainersConfiguration.class)
@ActiveProfiles({"identity-demo"})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "delivery.demo.temporary-password=Demo-Temporary-001",
        "delivery.cache.enabled=false",
        "delivery.redis.distributed-lock.enabled=false",
        "delivery.rocketmq.enabled=false"
})
class PerformanceExperimentRedisOffRunner {
    private static final Map<String, Object> REPORT = new LinkedHashMap<>();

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
        Map<String, Object> offMetrics = PerformanceExperimentRunner.runReadCacheWorkload(
                port, jdbc, readCache, 16, 25);
        REPORT.put("scenario4b_redisCacheOff", offMetrics);
    }
}
