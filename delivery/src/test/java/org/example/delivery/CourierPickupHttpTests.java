package org.example.delivery;

import java.net.http.HttpClient;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

import static org.example.delivery.AuthHttpClient.expect;
import static org.example.delivery.InboundBatchTests.BATCHES;
import static org.example.delivery.InboundBatchTests.activate;
import static org.example.delivery.InboundBatchTests.login;
import static org.example.delivery.InboundBatchTests.manifest;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** 新模型领取契约：默认在岗 + 片区自动分配 + 本人扫码（无草案/授权/趟次）。 */
@Import(TestcontainersConfiguration.class)
@ActiveProfiles("identity-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"delivery.demo.temporary-password=Demo-Temporary-001",
                "spring.application.name=delivery-courier-pickup-tests",
                "delivery.ecommerce-webhook.secret=Test-Webhook-Secret",
                "delivery.ecommerce-webhook.network-code=JIANGAN-DEMO"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CourierPickupHttpTests {
    private static final String PICKUPS = "/staff/me/pickups";
    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    private long chen;

    @BeforeAll
    void setup() throws Exception {
        activate(port, "dispatcher-zhou");
        activate(port, "operator-xu");
        try (var dispatcher = login(port, "dispatcher-zhou")) {
            var areas = expect(200, dispatcher.get("/staff/areas")).path("items");
            String east = null;
            for (var area : areas) { if ("EAST".equals(area.path("code").asText())) east = area.path("id").asText(); }
            assertNotNull(east);
            expect(201, dispatcher.post("/staff/area-rules",
                    Map.of("street", "江岸配送街", "community", "东区直派小区", "areaId", east), dispatcher.csrf()));
        }
        addCourier("courier-chen", "courier-chen-acc");
        addCourier("courier-liu", "courier-liu-acc");
        chen = workerId("courier-chen");
    }

    @Test
    void pickupReplaysSameKeyAndDifferentKeyReturnsAlreadyPickedUp() throws Exception {
        String wb = receiveHome("000PK00001", "PK-REPLAY");
        try (var courier = login(port, "courier-chen-acc")) {
            var first = expect(201, courier.post(PICKUPS, Map.of("waybillNo", wb), courier.csrf(), "pk-1"));
            assertEquals("PICKED_UP", first.path("status").asText());
            var replay = expect(201, courier.post(PICKUPS, Map.of("waybillNo", wb), courier.csrf(), "pk-1"));
            assertEquals(first.path("receivedEventId").asText(), replay.path("receivedEventId").asText());
            var again = expect(200, courier.post(PICKUPS, Map.of("waybillNo", wb), courier.csrf(), "pk-2"));
            assertEquals("ALREADY_PICKED_UP", again.path("status").asText());
        }
        assertEquals(1, count("SELECT COUNT(*) FROM parcel_event WHERE parcel_id=(SELECT id FROM parcel WHERE waybill_no=:w) AND event_type='COURIER_PICKED_UP'", wb));
    }

    @Test
    void nonAssignedWorkerCannotPickup() throws Exception {
        String wb = receiveHome("000PK00002", "PK-OWNER");
        try (var liu = login(port, "courier-liu-acc")) {
            assertEquals("PICKUP_NOT_AUTHORIZED", expect(403,
                    liu.post(PICKUPS, Map.of("waybillNo", wb), liu.csrf(), "pk-liu")).path("code").asText());
        }
    }

    @Test
    void concurrentPickupCommitsOnePickupEvent() throws Exception {
        String wb = receiveHome("000PK00003", "PK-RACE");
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2);
             var a = login(port, "courier-chen-acc"); var b = login(port, "courier-chen-acc")) {
            var fa = pool.submit(() -> { start.await(); return a.post(PICKUPS, Map.of("waybillNo", wb), a.csrf(), "race-a"); });
            var fb = pool.submit(() -> { start.await(); return b.post(PICKUPS, Map.of("waybillNo", wb), b.csrf(), "race-b"); });
            start.countDown();
            int created = 0;
            for (var f : List.of(fa, fb)) { if (f.get(20, TimeUnit.SECONDS).statusCode() == 201) created++; }
            assertEquals(1, created);
        }
        assertEquals(1, count("SELECT COUNT(*) FROM parcel_event WHERE parcel_id=(SELECT id FROM parcel WHERE waybill_no=:w) AND event_type='COURIER_PICKED_UP'", wb));
    }

    @Test
    void ecommerceInterceptBlocksPickup() throws Exception {
        String wb = receiveHome("000PK00004", "PK-INT");
        try (var webhook = HttpClient.newHttpClient(); var courier = login(port, "courier-chen-acc")) {
            assertTrue(expect(200, courier.get("/staff/me/pickup-items")).toString().contains(wb));
            expect(200, WebhookFixtures.sendIntercept(port, webhook, WebhookFixtures.interceptBody(wb, "INTERCEPT_REFUND"), "int-1", true));
            assertFalse(expect(200, courier.get("/staff/me/pickup-items")).toString().contains(wb));
            assertEquals("PICKUP_NOT_AUTHORIZED", expect(403,
                    courier.post(PICKUPS, Map.of("waybillNo", wb), courier.csrf(), "pk-int")).path("code").asText());
        }
        assertEquals(0, count("SELECT COUNT(*) FROM parcel_event WHERE parcel_id=(SELECT id FROM parcel WHERE waybill_no=:w) AND event_type='COURIER_PICKED_UP'", wb));
    }

    private String receiveHome(String wb, String sourceBatch) throws Exception {
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu")) {
            var batch = expect(201, dispatcher.post(BATCHES, manifest(sourceBatch, List.of(
                    Map.of("waybillNo", wb, "street", "江岸配送街", "community", "东区直派小区"))), dispatcher.csrf()));
            InboundBatchTests.confirmHome(jdbc, wb);
            expect(201, operator.post(BATCHES + "/" + batch.path("id").asText() + "/receipts",
                    Map.of("waybillNo", wb), operator.csrf(), "recv-" + wb));
        }
        assertEquals(chen, jdbc.sql("SELECT assigned_worker_id FROM parcel WHERE waybill_no=:w")
                .param("w", wb).query(Long.class).single());
        return wb;
    }

    private long workerId(String no) {
        return jdbc.sql("SELECT w.id FROM worker_profile w JOIN org_unit u ON u.id=w.unit_id "
                + "WHERE u.code='JIANGAN-DEMO' AND w.worker_no=:n").param("n", no).query(Long.class).single();
    }

    private int count(String sql, String wb) {
        return jdbc.sql(sql).param("w", wb).query(Integer.class).single();
    }

    private void addCourier(String workerNo, String loginName) {
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, worker_id, login_name, password_hash, role_code, must_change_password)
                SELECT u.id, w.id, :login, a.password_hash, 'NETWORK_COURIER', FALSE
                FROM org_unit u JOIN worker_profile w ON w.unit_id=u.id AND w.worker_no=:no
                CROSS JOIN employee_account a WHERE u.code='JIANGAN-DEMO' AND a.login_name='operator-xu'
                """).param("login", loginName).param("no", workerNo).update();
    }
}