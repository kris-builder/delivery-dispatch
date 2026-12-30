package org.example.delivery;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.example.delivery.governance.TraceContext;
import org.example.delivery.messaging.OutboxMessage;
import org.example.delivery.messaging.OutboxRelay;
import org.example.delivery.messaging.RocketMqTransport;
import org.example.delivery.time.BeijingTime;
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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import static org.example.delivery.AuthHttpClient.expect;
import static org.example.delivery.InboundBatchTests.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles({"identity-demo", "recipient-demo"})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "delivery.demo.temporary-password=Demo-Temporary-001",
        "delivery.rocketmq.enabled=false",
        "delivery.sentinel.inbound-scan.min-requests=2",
        "delivery.sentinel.inbound-scan.error-ratio=0.2",
        "delivery.sentinel.settlement-query.qps=0.5"
})
class GovernanceTests {
    @TempDir static Path inbox;
    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired OutboxRelay relay;
    @Autowired Map<String, ThreadPoolExecutor> pools;
    @MockitoSpyBean RocketMqTransport transport;

    @DynamicPropertySource
    static void demoSettings(DynamicPropertyRegistry properties) {
        properties.add("delivery.recipient.demo-inbox", () -> inbox.toString());
    }

    @Test
    void recipientCannotReadStaffMetricsAndMissingParcelsNeverOpenCircuit() throws Exception {
        String phone = "+8610000000101";
        try (var recipient = new AuthHttpClient(port)) {
            var challenge = expect(202, recipient.post("/recipient-auth/otp-challenges", Map.of("phone", phone),
                    recipient.csrf())).path("challengeId").asText();
            long id = jdbc.sql("SELECT id FROM recipient_account WHERE normalized_phone = :phone")
                    .param("phone", phone).query(Long.class).single();
            String code = Files.readString(inbox.resolve(id + ".txt")).strip();
            expect(200, recipient.post("/recipient-auth/login", Map.of("phone", phone,
                    "challengeId", challenge, "code", code), recipient.csrf()));
            expect(403, recipient.get("/staff/governance/metrics"));
            for (int i = 0; i < 12; i++) {
                var body = expect(404, recipient.get("/me/parcels/999999"));
                assertEquals("RESOURCE_NOT_FOUND", body.path("code").asText());
                assertFalse(body.has("traceId"));
                assertFalse(body.has("requestId"));
            }
        }
    }

    @Test
    void guardsRequestsAndCarriesTraceThroughCommittedOutbox() throws Exception {
        try (var anonymous = new AuthHttpClient(port)) {
            var denied = anonymous.get("/staff/governance/metrics");
            expect(401, denied);
            assertTrue(denied.headers().firstValue("X-Trace-Id").orElseThrow().matches("[0-9a-f]{32}"));
        }
        activate(port, "dispatcher-zhou");
        activate(port, "operator-xu");
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu");
             var http = HttpClient.newHttpClient()) {
            var metrics = expect(200, operator.get("/staff/governance/metrics"));
            assertEquals(3, metrics.path("threadPools").size());
            assertEquals(5, metrics.path("sentinelResources").size());
            var limited = operator.get("/staff/settlement/ledger");
            assertEquals("RATE_LIMITED", expect(429, limited).path("code").asText());
            assertTrue(limited.headers().firstValue("Content-Type").orElseThrow().startsWith("application/problem+json"));
            String waybill = "00070001";
            String batch = expect(201, dispatcher.post(BATCHES, manifest("S7-GOV", List.of(Map.of(
                    "waybillNo", waybill, "street", "测试街道", "community", "东"))), dispatcher.csrf())).path("id").asText();
            String path = BATCHES + "/" + batch + "/receipts";
            var csrf = operator.csrf();
            for (int i = 0; i < 3; i++) {
                expect(404, operator.post(BATCHES + "/999999/receipts", Map.of("waybillNo", waybill), csrf, "missing-" + i));
                expect(409, operator.post(path, Map.of("waybillNo", "00070002"), csrf, "conflict-" + i));
            }
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1" + path))
                    .timeout(Duration.ofSeconds(10))
                    .header("Cookie", "JSESSIONID=" + operator.sessionId())
                    .header(csrf.path("headerName").asText(), csrf.path("token").asText())
                    .header("Content-Type", "application/json")
                    .header("Idempotency-Key", "gov-trace")
                    .header("X-Trace-Id", "Inbound_7-test")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"waybillNo\":\"00070001\"}")).build();
            var received = http.send(request, HttpResponse.BodyHandlers.ofString());
            expect(201, received);
            assertEquals("Inbound_7-test", received.headers().firstValue("X-Trace-Id").orElseThrow());
            assertTrue(received.headers().firstValue("X-Request-Id").isPresent());
            assertEquals(List.of("Inbound_7-test"), jdbc.sql("SELECT trace_id FROM parcel_event")
                    .query(String.class).list());
            assertEquals(List.of("Inbound_7-test", "Inbound_7-test"),
                    jdbc.sql("SELECT trace_id FROM outbox_event").query(String.class).list());
            doAnswer(call -> {
                OutboxMessage message = call.getArgument(0);
                assertEquals("Inbound_7-test", message.traceId());
                assertEquals(message.traceId(), TraceContext.current());
                return call.callRealMethod();
            }).when(transport).send(any());
            var worker = pools.get("externalWebhookExecutor");
            assertEquals(1, worker.submit(() -> {
                assertNull(TraceContext.current());
                int processed = relay.relayPending(BeijingTime.now());
                assertNull(TraceContext.current());
                return processed;
            }).get(10, TimeUnit.SECONDS));
            assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM mq_consume_dedup WHERE consume_status = 'DONE'")
                    .query(Integer.class).single());

            String broken = expect(201, dispatcher.post(BATCHES, manifest("S7-BROKEN",
                    List.of(Map.of("waybillNo", "00070003"))), dispatcher.csrf())).path("id").asText();
            String brokenPath = BATCHES + "/" + broken + "/receipts";
            long brokenParcel = jdbc.sql("SELECT id FROM parcel WHERE waybill_no = '00070003'")
                    .query(Long.class).single();
            jdbc.sql("ALTER TABLE parcel_event ADD CONSTRAINT test_s7_reject_insert CHECK (parcel_id <> "
                    + brokenParcel + ")").update();
            int failures = 0;
            try {
                for (int i = 0; i < 10; i++) {
                    var response = operator.post(brokenPath, Map.of("waybillNo", "00070003"), csrf, "broken");
                    if (response.statusCode() == 503) {
                        break;
                    }
                    expect(500, response);
                    failures++;
                }
                assertTrue(failures >= 2);
            } finally {
                jdbc.sql("ALTER TABLE parcel_event DROP CHECK test_s7_reject_insert").update();
            }
            assertEquals("SERVICE_DEGRADED", expect(503,
                    operator.post(brokenPath, Map.of("waybillNo", "00070003"), csrf, "broken")).path("code").asText());
        }
    }

    @Test
    void boundedExecutorsApplyTheirOwnRejectionPolicyAndRestoreMdc() throws Exception {
        for (String name : List.of("batchInboundExecutor", "externalWebhookExecutor", "crossLanguageExecutor")) {
            var pool = pools.get(name);
            // 等待前序测试的异步任务排空，确保池空闲后再按 max+capacity 计算可提交上限。
            // CI 调度较慢时残留任务会占用线程/队列，使 limit 超计触发 RejectedExecution（测试隔离）。
            long idleDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while ((pool.getActiveCount() > 0 || !pool.getQueue().isEmpty()) && System.nanoTime() < idleDeadline) {
                Thread.sleep(20);
            }
            assertEquals(0, pool.getActiveCount(), name + " 应在空闲状态开始");
            assertTrue(pool.getQueue().isEmpty(), name + " 队列应已排空");
            int capacity = pool.getQueue().remainingCapacity();
            int limit = pool.getMaximumPoolSize() + capacity;
            var release = new CountDownLatch(1);
            var drained = new CountDownLatch(limit);
            try {
                for (int i = 0; i < limit; i++) {
                    pool.execute(() -> {
                        try {
                            release.await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        } finally {
                            drained.countDown();
                        }
                    });
                }
                assertEquals(capacity, pool.getQueue().size());
                if (name.equals("batchInboundExecutor")) {
                    var thread = new AtomicReference<Thread>();
                    try (var trace = TraceContext.bind("caller-runs")) {
                        pool.execute(() -> {
                            thread.set(Thread.currentThread());
                            assertEquals("caller-runs", TraceContext.current());
                            org.slf4j.MDC.put("traceId", "changed");
                        });
                        assertSame(Thread.currentThread(), thread.get());
                        assertEquals("caller-runs", TraceContext.current());
                    }
                } else {
                    assertThrows(RejectedExecutionException.class, () -> pool.execute(() -> fail("rejected")));
                }
            } finally {
                release.countDown();
            }
            assertTrue(drained.await(10, TimeUnit.SECONDS));
            try (var trace = TraceContext.bind("worker-task")) {
                assertEquals("worker-task", pool.submit(TraceContext::current).get(10, TimeUnit.SECONDS));
            }
            assertNull(pool.submit(TraceContext::current).get(10, TimeUnit.SECONDS));
        }
        activate(port, "dispatcher-other");
        try (var employee = login(port, "dispatcher-other")) {
            var metrics = expect(200, employee.get("/staff/governance/metrics"));
            var expectedCapacities = Map.of("batchInboundExecutor", 128,
                    "externalWebhookExecutor", 256, "crossLanguageExecutor", 64);
            for (var pool : metrics.path("threadPools")) {
                assertEquals(expectedCapacities.get(pool.path("poolName").asText()), pool.path("queueCapacity").asInt());
                assertEquals(1, pool.path("rejectedCount").asLong());
            }
        }
    }
}
