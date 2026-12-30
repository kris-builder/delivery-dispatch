package org.example.delivery;

import java.util.List;
import java.util.Map;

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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B1～B3 核心闭环（任务书 05A/10A/11A/17B）：在职默认在岗 → 入库按片区生效负责人自动分配 →
 * 配送员本人扫码领取（无趟次/授权/班次）→ 签收；以及本人一次回库保留负责人、返站后当天可再领。
 */
@Import(TestcontainersConfiguration.class)
@ActiveProfiles("identity-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"delivery.demo.temporary-password=Demo-Temporary-001"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CourierCoreLoopTests {
    private static final String PICKUP_ITEMS = "/staff/me/pickup-items";
    private static final String CURRENT_WORK = "/staff/me/current-work";
    private static final String PICKUPS = "/staff/me/pickups";
    private static final String LOAD_RETURNS = "/staff/me/load-returns";

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    private long chenWorkerId;

    @BeforeAll
    void setup() throws Exception {
        for (String name : List.of("dispatcher-zhou", "operator-xu")) {
            activate(port, name);
        }
        try (var dispatcher = login(port, "dispatcher-zhou")) {
            var areas = expect(200, dispatcher.get("/staff/areas")).path("items");
            String east = null;
            for (var area : areas) {
                if ("EAST".equals(area.path("code").asText())) {
                    east = area.path("id").asText();
                }
            }
            assertNotNull(east);
            expect(201, dispatcher.post("/staff/area-rules",
                    Map.of("street", "江岸配送街", "community", "东区直派小区", "areaId", east), dispatcher.csrf()));
        }
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, worker_id, login_name, password_hash, role_code, must_change_password)
                SELECT u.id, w.id, 'courier-chen-acc', a.password_hash, 'NETWORK_COURIER', FALSE
                FROM org_unit u
                JOIN worker_profile w ON w.unit_id = u.id AND w.worker_no = 'courier-chen'
                CROSS JOIN employee_account a
                WHERE u.code = 'JIANGAN-DEMO' AND a.login_name = 'operator-xu'
                """).update();
        chenWorkerId = jdbc.sql("""
                SELECT w.id FROM worker_profile w JOIN org_unit u ON u.id = w.unit_id
                WHERE u.code = 'JIANGAN-DEMO' AND w.worker_no = 'courier-chen'
                """).query(Long.class).single();
    }

    private String receiveHome(String waybill, String sourceBatch) throws Exception {
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu")) {
            var batch = expect(201, dispatcher.post(BATCHES, manifest(sourceBatch, List.of(
                    Map.of("waybillNo", waybill, "street", "江岸配送街", "community", "东区直派小区"))),
                    dispatcher.csrf()));
            InboundBatchTests.confirmHome(jdbc, waybill);
            String scans = BATCHES + "/" + batch.path("id").asText() + "/receipts";
            expect(201, operator.post(scans, Map.of("waybillNo", waybill), operator.csrf(), "recv-" + waybill));
        }
        return waybill;
    }

    private long parcelId(String waybill) {
        return jdbc.sql("SELECT id FROM parcel WHERE waybill_no = :w").param("w", waybill).query(Long.class).single();
    }

    @Test
    void inboundAutoAssignsThenCourierPickupsAndSigns() throws Exception {
        String waybill = receiveHome("000CORE0001", "CORE-SIGN");
        assertEquals(chenWorkerId, jdbc.sql("SELECT assigned_worker_id FROM parcel WHERE waybill_no = :w")
                .param("w", waybill).query(Long.class).single(), "入库应按片区固定负责人自动分配");
        try (var courier = login(port, "courier-chen-acc")) {
            var items = expect(200, courier.get(PICKUP_ITEMS)).path("items");
            assertTrue(items.toString().contains(waybill), "本人待领清单应含该件");
            var pickup = expect(201, courier.post(PICKUPS, Map.of("waybillNo", waybill), courier.csrf(), "pick-" + waybill));
            long id = parcelId(waybill);
            assertEquals("WORKER", jdbc.sql("SELECT holder_kind FROM parcel WHERE id = :id").param("id", id)
                    .query(String.class).single());
            assertNotNull(jdbc.sql("SELECT pickup_event_id FROM parcel WHERE id = :id").param("id", id)
                    .query(Long.class).optional().orElse(null), "领取应记录本次领件事件");
            var work = expect(200, courier.get(CURRENT_WORK)).path("work");
            assertTrue(work.path("items").toString().contains(waybill), "当前手持应含该件");
            expect(200, courier.post("/staff/parcels/" + id + "/delivery-results",
                    Map.of("receivedEventId", pickup.path("receivedEventId").asText(), "signType", "SELF"), courier.csrf(), "sign-" + waybill));
            assertEquals("DELIVERED", jdbc.sql("SELECT stage FROM parcel WHERE id = :id").param("id", id)
                    .query(String.class).single());
            assertNull(jdbc.sql("SELECT pickup_event_id FROM parcel WHERE id = :id").param("id", id)
                    .query(Long.class).optional().orElse(null), "签收终态应结束本次领取");
        }
    }

    @Test
    void loadReturnKeepsAssignedAndAllowsSameDayRepickup() throws Exception {
        String waybill = receiveHome("000CORE0002", "CORE-RETURN");
        long id = parcelId(waybill);
        try (var courier = login(port, "courier-chen-acc")) {
            var pickup = expect(201, courier.post(PICKUPS, Map.of("waybillNo", waybill), courier.csrf(), "pick-" + waybill));
            var returned = expect(200, courier.post(LOAD_RETURNS,
                    Map.of("waybillNo", waybill, "reasonCode", "LOAD_RETURN", "receivedEventId", pickup.path("receivedEventId").asText()), courier.csrf(), "ret-" + waybill));
            assertEquals("IN_STATION", returned.path("parcelStage").asText(), "普通回库直接回到在库可领状态");
            assertTrue(returned.path("restorable").asBoolean(), "本人在岗且无拦截应可再领");
            assertEquals(Long.toString(chenWorkerId), returned.path("assignedWorkerId").asText());
            assertEquals("IN_STATION", jdbc.sql("SELECT stage FROM parcel WHERE id = :id")
                    .param("id", id).query(String.class).single());
            assertEquals(chenWorkerId, jdbc.sql("SELECT assigned_worker_id FROM parcel WHERE id = :id")
                    .param("id", id).query(Long.class).single(), "回库应保留负责人");
            assertNull(jdbc.sql("SELECT pickup_event_id FROM parcel WHERE id = :id").param("id", id)
                    .query(Long.class).optional().orElse(null), "回库应结束本次领取");
            // 当天本人可直接再领（无需操作员返站）。
            expect(201, courier.post(PICKUPS, Map.of("waybillNo", waybill), courier.csrf(), "repick-" + waybill));
            assertEquals("WORKER", jdbc.sql("SELECT holder_kind FROM parcel WHERE id = :id").param("id", id)
                    .query(String.class).single(), "回库后本人当天可再领");
            assertEquals("OUT_FOR_DELIVERY", jdbc.sql("SELECT stage FROM parcel WHERE id = :id").param("id", id)
                    .query(String.class).single());
        }
    }

    @Test
    void failedDeliveryKeepsParcelInHandAndCanStillBeDelivered() throws Exception {
        String waybill = receiveHome("000CORE0003", "CORE-FAIL");
        long id = parcelId(waybill);
        try (var courier = login(port, "courier-chen-acc")) {
            var pickup = expect(201, courier.post(PICKUPS, Map.of("waybillNo", waybill), courier.csrf(), "pick-" + waybill));
            var fail = expect(200, courier.post("/staff/parcels/" + id + "/delivery-attempts",
                    Map.of("receivedEventId", pickup.path("receivedEventId").asText(), "reasonCode", "ACCESS_BLOCKED"), courier.csrf(), "fail-" + waybill));
            assertEquals("OUT_FOR_DELIVERY", fail.path("parcelStage").asText(), "受阻仍手持，不强制回库");
            assertEquals("WORKER", jdbc.sql("SELECT holder_kind FROM parcel WHERE id = :id").param("id", id)
                    .query(String.class).single());
            assertEquals(1, openProblems(id));
            // 障碍解除后同一配送员直接签收，无需重新领取。
            var done = expect(200, courier.post("/staff/parcels/" + id + "/delivery-results",
                    Map.of("receivedEventId", pickup.path("receivedEventId").asText(), "signType", "SELF"), courier.csrf(), "sign-" + waybill));
            assertEquals("DELIVERED", done.path("parcelStage").asText());
            assertEquals(0, openProblems(id), "签收应自动关闭配送问题");
        }
    }

    private int openProblems(long parcelId) {
        return jdbc.sql("SELECT COUNT(*) FROM parcel_exception WHERE parcel_id = :id "
                + "AND kind = 'DELIVERY_PROBLEM' AND status = 'OPEN'").param("id", parcelId)
                .query(Integer.class).single();
    }
}