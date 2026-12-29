package org.example.delivery;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.example.delivery.governance.BusinessMetrics;
import org.example.delivery.messaging.OutboxRelay;
import org.example.delivery.time.BeijingTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import static org.example.delivery.AuthHttpClient.expect;
import static org.example.delivery.InboundBatchTests.activate;
import static org.example.delivery.InboundBatchTests.login;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies Batch 4 (P1-3 Business Observability):
 * - Real business events drive both /api/v1/staff/governance/observability and /api/v1/system/prometheus
 * - Pausing outbox consumption increases pending outbox count & lag, resuming drops backlog and records consume lag
 * - Dispatcher-only RBAC on observability + prometheus and strict per-network metric isolation
 */
@Import(TestcontainersConfiguration.class)
@ActiveProfiles("identity-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "delivery.demo.temporary-password=Demo-Temporary-001",
        "delivery.ops.fault-demo-enabled=true",
        "delivery.redis.distributed-lock.enabled=false",
        "delivery.rocketmq.poll-millis=200"
})
class ObservabilityMetricsHttpTests {
    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired PasswordEncoder passwords;
    @Autowired BusinessMetrics businessMetrics;
    @Autowired OutboxRelay outboxRelay;

    @AfterEach
    void resumeRelayIfPaused() {
        if (outboxRelay.isPaused()) {
            outboxRelay.resumeAndRelay();
        }
    }

    @Test
    void businessOperationsDriveObservabilityDashboardAndPrometheusMetrics() throws Exception {
        activateOnce("dispatcher-zhou");
        activateOnce("operator-xu");
        long network = jdbc.sql("SELECT id FROM org_unit WHERE code='JIANGAN-DEMO'").query(Long.class).single();
        var courier = createCourier(network, "obs-c-" + shortId());
        var foreignDispatcherLogin = createForeignNetworkDispatcher("OBS-OTHER-" + shortId());

        try (var anonymous = new AuthHttpClient(port);
             var dispatcher = login(port, "dispatcher-zhou");
             var foreignDispatcher = loginAccount(foreignDispatcherLogin);
             var operator = login(port, "operator-xu");
             var courierClient = loginAccount(courier.loginName())) {
            // Non-dispatchers and anonymous callers cannot read observability or Prometheus endpoints.
            expect(401, anonymous.get("/staff/governance/observability"));
            expect(401, anonymous.get("/system/prometheus"));
            expect(403, operator.get("/staff/governance/observability"));
            expect(403, courierClient.get("/staff/governance/observability"));
            expect(403, operator.get("/system/prometheus"));
            expect(403, courierClient.get("/system/prometheus"));

            var before = expect(200, dispatcher.get("/staff/governance/observability")).path("business");
            long beforeScanSuccess = before.path("inboundScanSuccessCount").asLong();
            long beforeScanDup = before.path("inboundDuplicateCount").asLong();
            long beforeScanErr = before.path("inboundErrorCount").asLong();
            long beforeDelSuccess = before.path("deliverySuccessCount").asLong();
            long beforeDelFail = before.path("deliveryFailureCount").asLong();

            // 1. Trigger inbound scan + duplicate scan + unlisted scan error.
            String waybill = "OBS-" + shortId();
            var batchResp = expect(201, dispatcher.post("/staff/inbound-batches", Map.of(
                    "targetNetworkCode", "JIANGAN-DEMO",
                    "sourceBatchNo", "OBSB-" + shortId(),
                    "parcels", List.of(Map.of(
                            "waybillNo", waybill,
                            "recipientPhone", "+8610000000101",
                            "street", "未匹配监控路",
                            "community", "未匹配监控小区",
                            "address", "未匹配监控路 1号楼"))), dispatcher.csrf()));
            String batchId = batchResp.path("id").asText();
            expect(201, operator.post("/staff/inbound-batches/" + batchId + "/receipts",
                    Map.of("waybillNo", waybill), operator.csrf(), "obs-scan-1-" + waybill));
            expect(200, operator.post("/staff/inbound-batches/" + batchId + "/receipts",
                    Map.of("waybillNo", waybill), operator.csrf(), "obs-scan-2-" + waybill));
            expect(409, operator.post("/staff/inbound-batches/" + batchId + "/receipts",
                    Map.of("waybillNo", "OBS-UNLISTED-" + shortId()), operator.csrf(), "obs-scan-err-" + waybill));

            // 2. Trigger a delivery failure -> increments pendingReturn & deliveryFailureCount.
            long failedParcel = outForDelivery(network, courier.workerId(), "OBSF-" + shortId());
            expect(200, courierClient.post("/staff/parcels/" + failedParcel + "/delivery-attempts",
                    Map.of("reasonCode", "RECIPIENT_UNREACHABLE"), courierClient.csrf(), "obs-fail-" + failedParcel));

            // 3. Pause outbox relay and deliver a parcel -> increments outboxPendingCount & deliverySuccessCount.
            expect(200, dispatcher.post("/staff/mq/relay/pause", Map.of(), dispatcher.csrf()));
            long deliveredParcel = outForDelivery(network, courier.workerId(), "OBSD-" + shortId());
            expect(200, courierClient.post("/staff/parcels/" + deliveredParcel + "/delivery-results",
                    Map.of("signType", "SELF"), courierClient.csrf(), "obs-del-" + deliveredParcel));

            var duringFault = expect(200, dispatcher.get("/staff/governance/observability"));
            var biz = duringFault.path("business");
            assertTrue(biz.path("inboundLastMinute").asLong() >= 1L);
            assertEquals(beforeScanSuccess + 1, biz.path("inboundScanSuccessCount").asLong());
            assertEquals(beforeScanDup + 1, biz.path("inboundDuplicateCount").asLong());
            assertEquals(beforeScanErr + 1, biz.path("inboundErrorCount").asLong());
            assertTrue(biz.path("inboundScanSuccessRate").asDouble() < 1.0);
            assertTrue(biz.path("pendingAreaCount").asLong() >= 1L);
            assertEquals(beforeDelSuccess + 1, biz.path("deliverySuccessCount").asLong());
            assertEquals(beforeDelFail + 1, biz.path("deliveryFailureCount").asLong());
            assertTrue(biz.path("deliveryFailureRate").asDouble() > 0.0);
            assertTrue(biz.path("pendingReturnCount").asLong() >= 1L);
            assertTrue(biz.path("relayPaused").asBoolean());
            assertTrue(biz.path("outboxPendingCount").asLong() >= 1L);
            assertTrue(biz.path("apiP95Ms").asDouble() > 0.0);
            assertEquals(3, duringFault.path("threadPools").size());
            // 5 个 Sentinel 资源：inbound:scan / tracking:recipient / webhook:intercept / settlement:query / pickup:verify。
            // eta:amap 随 B1 删 ETA 移除、ai:support 随 AI 客服移除移除（原 7 个）。
            assertEquals(5, duringFault.path("sentinelResources").size());

            // 3b. Verify strict per-network isolation: foreign network dispatcher sees 0 for all network-scoped KPIs.
            var foreignBiz = expect(200, foreignDispatcher.get("/staff/governance/observability")).path("business");
            assertEquals(0L, foreignBiz.path("inboundLastMinute").asLong());
            assertEquals(0L, foreignBiz.path("inboundToday").asLong());
            assertEquals(0L, foreignBiz.path("inboundScanSuccessCount").asLong());
            assertEquals(0L, foreignBiz.path("inboundDuplicateCount").asLong());
            assertEquals(0L, foreignBiz.path("inboundErrorCount").asLong());
            assertEquals(1.0, foreignBiz.path("inboundScanSuccessRate").asDouble());
            assertEquals(0L, foreignBiz.path("pendingAreaCount").asLong());
            assertEquals(0L, foreignBiz.path("deliverySuccessCount").asLong());
            assertEquals(0L, foreignBiz.path("deliveryFailureCount").asLong());
            assertEquals(0.0, foreignBiz.path("deliveryFailureRate").asDouble());
            assertEquals(0L, foreignBiz.path("pendingReturnCount").asLong());
            assertEquals(0L, foreignBiz.path("outboxPendingCount").asLong());
            assertEquals(0L, foreignBiz.path("outboxFailedCount").asLong());
            assertEquals(0L, foreignBiz.path("dlqCount").asLong());
            assertEquals(0.0, foreignBiz.path("outboxAvgLagMs").asDouble());
            assertEquals(0L, foreignBiz.path("openSettlementDiffCount").asLong());

            // 4. Verify Prometheus scrape endpoint exposes real non-zero custom business metrics & HTTP histogram buckets.
            businessMetrics.invalidateGaugeCache();
            var promResp = dispatcher.get("/system/prometheus");
            assertEquals(200, promResp.statusCode());
            String prom = promResp.body();
            assertTrue(metricValue(prom, "delivery_inbound_scans_total{outcome=\"success\"}") >= 1.0);
            assertTrue(metricValue(prom, "delivery_inbound_scans_total{outcome=\"duplicate\"}") >= 1.0);
            assertTrue(metricValue(prom, "delivery_inbound_scans_total{outcome=\"error\"}") >= 1.0);
            assertTrue(metricValue(prom, "delivery_courier_outcomes_total{outcome=\"delivered\"}") >= 1.0);
            assertTrue(metricValue(prom, "delivery_courier_outcomes_total{outcome=\"failed\"}") >= 1.0);
            assertTrue(metricValue(prom, "delivery_pending_area_parcels") >= 1.0);
            assertTrue(metricValue(prom, "delivery_pending_return_parcels") >= 1.0);
            assertTrue(metricValue(prom, "delivery_outbox_pending_messages") >= 1.0);
            assertTrue(metricValue(prom, "delivery_outbox_dlq_messages") >= 0.0);
            assertTrue(metricValue(prom, "delivery_settlement_open_diffs") >= 0.0);
            assertTrue(metricValue(prom, "delivery_pickup_guard_fallbacks") >= 0.0);
            assertTrue(prom.contains("http_server_requests_seconds_bucket{"),
                    "missing http_server_requests_seconds_bucket histogram");

            // 5. Resume outbox relay -> pending drops to 0 and consume lag sample count increments.
            expect(200, dispatcher.post("/staff/mq/relay/resume", Map.of(), dispatcher.csrf()));
            var recovered = expect(200, dispatcher.get("/staff/governance/observability")).path("business");
            assertFalse(recovered.path("relayPaused").asBoolean());
            assertEquals(0L, recovered.path("outboxPendingCount").asLong());
            businessMetrics.invalidateGaugeCache();
            var promAfter = dispatcher.get("/system/prometheus").body();
            assertTrue(metricValue(promAfter, "delivery_outbox_consume_lag_seconds_count") >= 1.0,
                    "expected delivery_outbox_consume_lag_seconds_count >= 1");
            assertEquals(0.0, metricValue(promAfter, "delivery_outbox_pending_messages"));
        }
    }

    private static double metricValue(String exposition, String exactPrefix) {
        for (String line : exposition.split("\\R")) {
            if (line.startsWith("#") || line.isBlank()) {
                continue;
            }
            if (line.startsWith(exactPrefix + " ")) {
                return Double.parseDouble(line.substring(exactPrefix.length()).trim());
            }
        }
        throw new AssertionError("Metric not found in Prometheus exposition: " + exactPrefix);
    }

    private record CourierFixture(String loginName, long workerId) {}

    private String createForeignNetworkDispatcher(String unitCode) {
        long foreignNetwork = insert(jdbc.sql("""
                INSERT INTO org_unit (kind, code, name, timezone)
                VALUES ('NETWORK', :code, :name, 'Asia/Shanghai')
                """).param("code", unitCode).param("name", "隔离测试网点-" + unitCode));
        String loginName = "obs-fd-" + shortId();
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, login_name, password_hash, role_code, status, must_change_password)
                VALUES (:u, :login, :hash, 'NETWORK_DISPATCHER', 'ACTIVE', FALSE)
                """).param("u", foreignNetwork).param("login", loginName)
                .param("hash", passwords.encode("Obs-Pass-001")).update();
        return loginName;
    }

    private CourierFixture createCourier(long network, String loginName) {
        LocalDateTime now = BeijingTime.now();
        long worker = insert(jdbc.sql("""
                INSERT INTO worker_profile (unit_id, worker_no, kind, display_name)
                VALUES (:u, :no, 'NETWORK_COURIER', :name)
                """).param("u", network).param("no", "OW-" + shortId()).param("name", "监控配送员-" + loginName));
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, worker_id, login_name, password_hash, role_code, status,
                    must_change_password)
                VALUES (:u, :w, :login, :hash, 'NETWORK_COURIER', 'ACTIVE', FALSE)
                """).param("u", network).param("w", worker).param("login", loginName)
                .param("hash", passwords.encode("Obs-Pass-001")).update();
        LocalDateTime start = now.minusHours(1);
        long shift = insert(jdbc.sql("""
                INSERT INTO duty_shift (unit_id, service_date, code, starts_at, ends_at)
                VALUES (:u, :d, :code, :s, :e)
                """).param("u", network).param("d", start.toLocalDate())
                .param("code", "OS-" + shortId()).param("s", start).param("e", start.plusHours(8)));
        jdbc.sql("INSERT INTO shift_member (shift_id, worker_id, duty_status) VALUES (:s, :w, 'ON_DUTY')")
                .param("s", shift).param("w", worker).update();
        return new CourierFixture(loginName, worker);
    }

    private AuthHttpClient loginAccount(String loginName) throws Exception {
        var client = new AuthHttpClient(port);
        expect(200, client.post("/employee-auth/login",
                Map.of("loginName", loginName, "password", "Obs-Pass-001"), client.csrf()));
        return client;
    }

    private long outForDelivery(long network, long worker, String waybill) {
        LocalDateTime now = BeijingTime.now();
        long parcel = insert(jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, recipient_phone, stage, holder_kind, holder_worker_id, created_at, updated_at)
                VALUES (:n, :w, '+8610000000101', 'OUT_FOR_DELIVERY', 'WORKER', :worker, :now, :now)
                """).param("n", network).param("w", waybill).param("worker", worker).param("now", now));
        jdbc.sql("""
                INSERT INTO delivery_agreement (parcel_id, method, home_address, confirmation_source, confirmed_at)
                VALUES (:p, 'HOME', '监控测试上门地址', 'SYNTHETIC', :now)
                """).param("p", parcel).param("now", now).update();
        long shift = jdbc.sql("""
                SELECT s.id FROM duty_shift s JOIN shift_member m ON m.shift_id=s.id
                WHERE s.unit_id=:n AND m.worker_id=:w ORDER BY s.id DESC LIMIT 1
                """).param("n", network).param("w", worker).query(Long.class).single();
        long trip = jdbc.sql("SELECT id FROM delivery_trip WHERE worker_id=:w AND origin_unit_id=:u AND status='OPEN'")
                .param("w", worker).param("u", network).query(Long.class).optional().orElseGet(() ->
                        insert(jdbc.sql("""
                                INSERT INTO delivery_trip (origin_unit_id, shift_id, worker_id, status, opened_at)
                                VALUES (:u, :s, :w, 'OPEN', :now)
                                """).param("u", network).param("s", shift).param("w", worker).param("now", now)));
        long pickedEvent = event(parcel, "COURIER_PICKED_UP", "dispatcher-zhou");
        jdbc.sql("INSERT INTO trip_parcel (trip_id, parcel_id, received_event_id) VALUES (:t, :p, :e)")
                .param("t", trip).param("p", parcel).param("e", pickedEvent).update();
        return parcel;
    }

    private long event(long parcel, String type, String loginName) {
        long operation = insert(jdbc.sql("""
                INSERT INTO operation_receipt (actor_type, actor_id, command, operation_key, request_hash)
                SELECT 'EMPLOYEE', id, 'OBS-TEST', :key, UNHEX(SHA2(:key, 256))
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
