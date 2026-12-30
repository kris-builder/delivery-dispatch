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
        assertEquals(chen, assigned(wb));
        long id = parcelId(wb);
        try (var dispatcher = login(port, "dispatcher-zhou"); var liuClient = login(port, "courier-liu-acc")) {
            var result = expect(200, dispatcher.post(REASSIGN, Map.of("targetWorkerId", liu, "reason", "调度平衡",
                    "items", List.of(Map.of("parcelId", id, "expectedParcelVersion", version(wb)))), dispatcher.csrf(), "ra-1"));
            assertEquals(1, result.path("reassignedCount").asInt());
            assertEquals(liu, assigned(wb));
            assertEquals(1, jdbc.sql("""
                    SELECT COUNT(*) FROM parcel p JOIN parcel_event e ON e.id=p.assigned_event_id
                    WHERE p.id=:id AND e.parcel_id=p.id AND e.event_type='HOME_PICKUP_REASSIGNED'
                    """).param("id", id).query(Integer.class).single());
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
            expect(200, courier.post("/staff/me/load-returns", Map.of("waybillNo", wb, "reasonCode", "LOAD_RETURN",
                    "receivedEventId", AuthHttpClient.pickupEvent(jdbc, id)), courier.csrf(), "ra-return"));
            var afterReturn = expect(200, dispatcher.post(REASSIGN, Map.of("targetWorkerId", liu, "reason", "交回后改派",
                    "items", List.of(Map.of("parcelId", id, "expectedParcelVersion", version(wb)))), dispatcher.csrf(), "ra-after"));
            assertEquals(1, afterReturn.path("reassignedCount").asInt());
            expect(403, courier.post(PICKUPS, Map.of("waybillNo", wb), courier.csrf(), "ra-old"));
            try (var next = login(port, "courier-liu-acc")) {
                expect(201, next.post(PICKUPS, Map.of("waybillNo", wb), next.csrf(), "ra-new"));
            }
        }
    }

    @Test
    void leaveOnlyChangesNewAssignmentsAndWorkloadLinksMatchTheirRows() throws Exception {
        String old = receiveHome("000RA00004", "RA-OLD");
        String day = org.example.delivery.time.BeijingTime.today().toString();
        long area = jdbc.sql("SELECT address_area_id FROM parcel WHERE waybill_no=:wb")
                .param("wb", old).query(Long.class).single();
        try (var dispatcher = login(port, "dispatcher-zhou"); var courier = login(port, "courier-chen-acc")) {
            expect(200, dispatcher.post("/staff/courier-leaves", Map.of("workerId", Long.toString(chen),
                    "startDate", day, "endDate", day, "reason", "临时请假"), dispatcher.csrf()));
            assertEquals(chen, assigned(old));
            assertTrue(expect(200, dispatcher.get("/staff/parcels?onLeaveUncollected=true")).toString().contains(old));
            assertEquals(0, expect(200, courier.get("/staff/me/pickup-items")).path("items").size());
            String unassigned = receiveHome("000RA00005", "RA-UNASSIGNED");
            assertTrue(jdbc.sql("SELECT assigned_worker_id IS NULL FROM parcel WHERE waybill_no=:wb")
                    .param("wb", unassigned).query(Boolean.class).single());
            // Historic station home request is audit-only; it must not hide an otherwise unassigned parcel.
            jdbc.sql("""
                    INSERT INTO parcel_exception (network_id,parcel_id,kind,discovered_phase,discovered_unit_id,
                        handling_unit_id,status,discovered_at)
                    SELECT network_id,id,'HOME_DELIVERY_REQUESTED','STATION_PICKUP',network_id,network_id,'OPEN',NOW(6)
                    FROM parcel WHERE waybill_no=:waybill
                    """).param("waybill", unassigned).update();
            String unassignedPath = "/staff/parcels?status=UNASSIGNED";
            var historicOnly = expect(200, dispatcher.get(unassignedPath));
            assertTrue(historicOnly.path("items").valueStream()
                    .anyMatch(row -> unassigned.equals(row.path("waybillNo").asText())));
            long beforeIntercept = expect(200, dispatcher.get("/staff/dashboard/overview"))
                    .path("unassignedCount").asLong();

            // A real OPEN upstream intercept must still block eligibility despite the coexisting legacy request.
            jdbc.sql("""
                    INSERT INTO parcel_exception (network_id,parcel_id,kind,discovered_phase,discovered_unit_id,
                        handling_unit_id,status,discovered_at)
                    SELECT network_id,id,'INTERCEPT_REFUND','IN_STATION',network_id,network_id,'OPEN',NOW(6)
                    FROM parcel WHERE waybill_no=:waybill
                    """).param("waybill", unassigned).update();
            var withIntercept = expect(200, dispatcher.get(unassignedPath));
            assertTrue(withIntercept.path("items").valueStream()
                    .noneMatch(row -> unassigned.equals(row.path("waybillNo").asText())));
            assertEquals(historicOnly.path("total").asLong() - 1, withIntercept.path("total").asLong());
            assertEquals(beforeIntercept - 1, expect(200, dispatcher.get("/staff/dashboard/overview"))
                    .path("unassignedCount").asLong());

            // Simulate resolution in this test fixture only; the real signed-intercept lifecycle is unchanged.
            assertEquals(1, jdbc.sql("""
                    UPDATE parcel_exception x JOIN parcel p ON p.id=x.parcel_id
                    SET x.status='RESOLVED' WHERE p.waybill_no=:waybill AND x.kind='INTERCEPT_REFUND' AND x.status='OPEN'
                    """).param("waybill", unassigned).update());
            assertTrue(expect(200, dispatcher.get(unassignedPath)).path("items").valueStream()
                    .anyMatch(row -> unassigned.equals(row.path("waybillNo").asText())));
            assertEquals(beforeIntercept, expect(200, dispatcher.get("/staff/dashboard/overview"))
                    .path("unassignedCount").asLong());
            expect(200, dispatcher.post("/staff/area-substitutes", Map.of("areaId", Long.toString(area),
                    "workerId", Long.toString(liu), "serviceDate", day), dispatcher.csrf()));
            String substitute = receiveHome("000RA00006", "RA-SUBSTITUTE");
            assertEquals(liu, assigned(substitute));
            assertEquals(chen, assigned(old));
            var overview = expect(200, dispatcher.get("/staff/dashboard/overview"));
            assertEquals(1, overview.path("unassignedCount").asInt());
            assertTrue(overview.path("onLeaveUncollectedCount").asInt() >= 1);
            assertTrue(overview.path("workers").size() >= 2);
            for (var worker : overview.path("workers")) {
                for (var field : List.of("ready", "carrying", "blocked", "signed")) {
                    var rows = expect(200, dispatcher.get("/staff/parcels?workerId=" + worker.path("workerId").asText()
                            + "&workload=" + field.toUpperCase(java.util.Locale.ROOT)));
                    assertEquals(worker.path(field).asInt(), rows.path("total").asInt(), field);
                    if (worker.path("workerId").asLong() == liu && field.equals("ready")) {
                        assertTrue(rows.toString().contains(substitute));
                    }
                }
            }
            var result = expect(200, dispatcher.post(REASSIGN, Map.of("targetWorkerId", liu, "reason", "临时请假",
                    "items", List.of(Map.of("parcelId", parcelId(old), "expectedParcelVersion", version(old)),
                            Map.of("parcelId", parcelId(unassigned), "expectedParcelVersion", version(unassigned)))),
                    dispatcher.csrf(), "ra-leave"));
            assertEquals(2, result.path("reassignedCount").asInt());
            assertEquals(liu, assigned(old));
            assertEquals(liu, assigned(unassigned));
        } finally {
            jdbc.sql("DELETE FROM area_substitute WHERE area_id=:area").param("area", area).update();
            jdbc.sql("UPDATE courier_leave SET status='CANCELLED' WHERE worker_id=:worker").param("worker", chen).update();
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