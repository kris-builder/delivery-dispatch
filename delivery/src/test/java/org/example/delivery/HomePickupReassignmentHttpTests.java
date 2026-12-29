package org.example.delivery;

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

/** 新模型改派：未实领直接改 parcel 负责人；已实领拒绝；与本人领取并发只成立一个。 */
@Import(TestcontainersConfiguration.class)
@ActiveProfiles("identity-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"delivery.demo.temporary-password=Demo-Temporary-001",
                "spring.application.name=delivery-home-reassign-tests"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HomePickupReassignmentHttpTests {
    private static final String REASSIGN = "/staff/parcels/reassignments";
    private static final String PICKUPS = "/staff/me/pickups";
    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    private long chen;
    private long liu;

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
        liu = workerId("courier-liu");
    }

    @Test
    void reassignUncollectedParcelChangesHolderAndNewWorkerCanPickup() throws Exception {
        String wb = receiveHome("000RA00001", "RA-OK");
        long id = parcelId(wb);
        try (var dispatcher = login(port, "dispatcher-zhou"); var liuClient = login(port, "courier-liu-acc")) {
            var result = expect(200, dispatcher.post(REASSIGN, Map.of("targetWorkerId", liu, "reason", "调度平衡",
                    "items", List.of(Map.of("parcelId", id, "expectedParcelVersion", version(wb)))), dispatcher.csrf(), "ra-1"));
            assertEquals(1, result.path("reassignedCount").asInt());
            assertEquals(liu, assigned(wb));
            assertEquals(201, liuClient.post(PICKUPS, Map.of("waybillNo", wb), liuClient.csrf(), "ra-pk").statusCode());
        }
    }

    @Test
    void cannotReassignAfterActualPickup() throws Exception {
        String wb = receiveHome("000RA00002", "RA-PICKED");
        long id = parcelId(wb);
        try (var courier = login(port, "courier-chen-acc"); var dispatcher = login(port, "dispatcher-zhou")) {
            expect(201, courier.post(PICKUPS, Map.of("waybillNo", wb), courier.csrf(), "ra-pk-2"));
            var result = expect(200, dispatcher.post(REASSIGN, Map.of("targetWorkerId", liu, "reason", "调度平衡",
                    "items", List.of(Map.of("parcelId", id, "expectedParcelVersion", version(wb)))), dispatcher.csrf(), "ra-2"));
            assertEquals("PARCEL_ALREADY_PICKED_UP", result.path("failed").get(0).path("code").asText());
            assertEquals(chen, assigned(wb));
        }
    }

    @Test
    void concurrentReassignAndPickupResolveToOneConsistentHolder() throws Exception {
        String wb = receiveHome("000RA00003", "RA-RACE");
        long id = parcelId(wb);
        long ver = version(wb);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2);
             var dispatcher = login(port, "dispatcher-zhou"); var courier = login(port, "courier-chen-acc")) {
            var reassign = pool.submit(() -> { start.await(); return dispatcher.post(REASSIGN, Map.of(
                    "targetWorkerId", liu, "reason", "调度平衡",
                    "items", List.of(Map.of("parcelId", id, "expectedParcelVersion", ver))), dispatcher.csrf(), "ra-race"); });
            var pickup = pool.submit(() -> { start.await(); return courier.post(PICKUPS, Map.of("waybillNo", wb), courier.csrf(), "ra-pk-race"); });
            start.countDown();
            var ra = reassign.get(20, TimeUnit.SECONDS);
            var pk = pickup.get(20, TimeUnit.SECONDS);
            if (pk.statusCode() == 201) {
                assertEquals(chen, assigned(wb));
                assertTrue(ra.body().contains("\"reassignedCount\":0"), "领取成功则改派不得生效");
            } else {
                assertEquals(liu, assigned(wb));
                assertEquals(403, pk.statusCode());
            }
        }
    }

    private String receiveHome(String wb, String sourceBatch) throws Exception {
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu")) {
            var batch = expect(201, dispatcher.post(BATCHES, manifest(sourceBatch, List.of(
                    Map.of("waybillNo", wb, "street", "江岸配送街", "community", "东区直派小区"))), dispatcher.csrf()));
            InboundBatchTests.confirmHome(jdbc, wb);
            expect(201, operator.post(BATCHES + "/" + batch.path("id").asText() + "/receipts",
                    Map.of("waybillNo", wb), operator.csrf(), "recv-" + wb));
        }
        assertEquals(chen, assigned(wb));
        return wb;
    }

    private long parcelId(String wb) {
        return jdbc.sql("SELECT id FROM parcel WHERE waybill_no=:w").param("w", wb).query(Long.class).single();
    }

    private long version(String wb) {
        return jdbc.sql("SELECT version FROM parcel WHERE waybill_no=:w").param("w", wb).query(Long.class).single();
    }

    private long assigned(String wb) {
        return jdbc.sql("SELECT assigned_worker_id FROM parcel WHERE waybill_no=:w").param("w", wb).query(Long.class).single();
    }

    private long workerId(String no) {
        return jdbc.sql("SELECT w.id FROM worker_profile w JOIN org_unit u ON u.id=w.unit_id "
                + "WHERE u.code='JIANGAN-DEMO' AND w.worker_no=:n").param("n", no).query(Long.class).single();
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