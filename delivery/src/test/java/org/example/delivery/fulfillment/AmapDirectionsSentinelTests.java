package org.example.delivery.fulfillment;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRule;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRuleManager;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRule;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRuleManager;
import com.sun.net.httpserver.HttpServer;
import org.example.delivery.eta.TripRoutes.Coordinates;
import org.example.delivery.governance.SentinelConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AmapDirectionsSentinelTests {
    private static List<FlowRule> previousFlowRules;
    private static List<DegradeRule> previousDegradeRules;

    @BeforeAll
    static void captureRules() {
        previousFlowRules = FlowRuleManager.getRules();
        previousDegradeRules = DegradeRuleManager.getRules();
    }

    @AfterAll
    static void restoreRules() {
        FlowRuleManager.loadRules(previousFlowRules);
        DegradeRuleManager.loadRules(previousDegradeRules);
    }

    @Test
    void unconfiguredKeySkipsSentinelAndHttpCalls() throws Exception {
        try (var server = new StubAmapServer();
             var context = startContext(server.baseUrl(), "", 100.0, 2, 0.5, 1)) {
            var maps = context.getBean(AmapDirections.class);
            var points = List.of(new Coordinates(114.30, 30.58), new Coordinates(114.31, 30.59));
            for (int i = 0; i < 5; i++) {
                assertNull(maps.route(points));
                assertNull(maps.address(points.getFirst()));
            }
            assertEquals(0, server.hits.get());
        }
    }

    @Test
    void tripsCircuitBreakerOnFailuresAndRecoversAfterTimeWindow() throws Exception {
        try (var server = new StubAmapServer();
             var context = startContext(server.baseUrl(), "test-key", 100.0, 3, 0.5, 1)) {
            var maps = context.getBean(AmapDirections.class);
            var points = List.of(new Coordinates(114.30, 30.58), new Coordinates(114.31, 30.59));

            server.mode.set(Mode.SERVER_ERROR);
            for (int i = 0; i < 3; i++) {
                assertNull(maps.route(points));
            }
            assertEquals(3, server.hits.get());

            server.mode.set(Mode.TIMEOUT);
            long started = System.nanoTime();
            assertNull(maps.route(points));
            assertNull(maps.address(points.getFirst()));
            long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
            assertEquals(3, server.hits.get(), "Circuit open must skip external HTTP requests");
            assertTrue(elapsedMs < 500, "Circuit open must fail fast without waiting for timeout, took " + elapsedMs + "ms");

            Thread.sleep(1150);
            server.mode.set(Mode.OK);

            var recovered = maps.route(points);
            assertNotNull(recovered, "Circuit should recover after time window");
            assertEquals(420, recovered.meters());
            assertEquals(95, recovered.seconds());
            assertTrue(server.hits.get() > 3);

            assertEquals("湖北省武汉市武昌区中南路", maps.address(points.getFirst()));
        }
    }

    @Test
    void flowLimitBlocksWithoutHttpCall() throws Exception {
        try (var server = new StubAmapServer();
             var context = startContext(server.baseUrl(), "test-key", 0.0, 10, 0.5, 1)) {
            var maps = context.getBean(AmapDirections.class);
            var points = List.of(new Coordinates(114.30, 30.58), new Coordinates(114.31, 30.59));
            assertNull(maps.route(points));
            assertEquals(0, server.hits.get());
        }
    }

    private static AnnotationConfigApplicationContext startContext(String baseUrl, String key, double qps,
                                                                   int minRequests, double errorRatio,
                                                                   int timeWindowSeconds) {
        var context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", java.util.Map.of(
                "delivery.presence.amap.base-url", baseUrl,
                "delivery.presence.amap.key", key,
                "delivery.sentinel.eta-amap.qps", qps,
                "delivery.sentinel.eta-amap.min-requests", minRequests,
                "delivery.sentinel.eta-amap.error-ratio", errorRatio,
                "delivery.sentinel.eta-amap.stat-interval-ms", 10000,
                "delivery.sentinel.eta-amap.time-window-seconds", timeWindowSeconds
        )));
        context.registerBean(ObjectMapper.class, () -> new ObjectMapper());
        context.register(SentinelConfig.class, AmapDirections.class);
        context.refresh();
        return context;
    }

    private enum Mode { OK, SERVER_ERROR, TIMEOUT }

    private static final class StubAmapServer implements AutoCloseable {
        final AtomicInteger hits = new AtomicInteger();
        final AtomicReference<Mode> mode = new AtomicReference<>(Mode.OK);
        private final HttpServer server;

        StubAmapServer() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.createContext("/", exchange -> {
                hits.incrementAndGet();
                if (mode.get() == Mode.SERVER_ERROR) {
                    exchange.sendResponseHeaders(500, -1);
                    exchange.close();
                    return;
                }
                if (mode.get() == Mode.TIMEOUT) {
                    try {
                        Thread.sleep(1500);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    exchange.close();
                    return;
                }
                String path = exchange.getRequestURI().getPath();
                String body = switch (path) {
                    case "/v3/assistant/coordinate/convert" -> {
                        String query = exchange.getRequestURI().getRawQuery();
                        int count = query != null && query.contains("%7C") ? 2 : 1;
                        String locations = count == 2 ? "114.300000,30.580000;114.310000,30.590000" : "114.300000,30.580000";
                        yield "{\"status\":\"1\",\"locations\":\"" + locations + "\"}";
                    }
                    case "/v5/direction/electrobike" ->
                            "{\"status\":\"1\",\"route\":{\"paths\":[{\"distance\":\"420\",\"cost\":{\"duration\":\"95\"}}]}}";
                    case "/v3/geocode/regeo" ->
                            "{\"status\":\"1\",\"regeocode\":{\"formatted_address\":\"湖北省武汉市武昌区中南路\"}}";
                    default -> "{\"status\":\"0\"}";
                };
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                try (var out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            });
            server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
