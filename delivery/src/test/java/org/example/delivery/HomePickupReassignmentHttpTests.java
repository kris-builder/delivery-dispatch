package org.example.delivery;

import java.sql.Connection;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

import org.example.delivery.time.BeijingTime;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;

import static org.example.delivery.AuthHttpClient.expect;
import static org.example.delivery.EmployeeSessionTests.TEMP;
import static org.example.delivery.EmployeeSessionTests.UPDATED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("identity-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"delivery.demo.temporary-password=Demo-Temporary-001", "delivery.employee.session-timeout=31m"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HomePickupReassignmentHttpTests {
    private static final String BATCHES = "/staff/inbound-batches";
    private static final String PICKUPS = "/staff/me/pickups";
    private static final String PICKUP_ITEMS = "/staff/me/pickup-items";
    private static final String REASSIGNMENTS = "/staff/parcels/reassignments";

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired DataSource dataSource;
    @Autowired PasswordEncoder passwords;

    private String jianganShiftId;
    private String chenWorkerId;
    private String liuWorkerId;
    private String foreignWorkerId;

    @BeforeAll
    void setupAccountsAndRules() throws Exception {
        for (String name : new String[]{"dispatcher-zhou", "operator-xu", "dispatcher-other"}) {
            try (var client = new AuthHttpClient(port)) {
                expect(200, client.login(name, TEMP));
                expect(200, client.post("/employee-auth/password-changes",
                        Map.of("temporaryPassword", TEMP, "newPassword", UPDATED), client.csrf()));
            }
        }
        addCourierAccount("ra-chen-acc", "JIANGAN-DEMO", "courier-chen");
        addCourierAccount("ra-liu-acc", "JIANGAN-DEMO", "courier-liu");

        chenWorkerId = workerId("JIANGAN-DEMO", "courier-chen");
        liuWorkerId = workerId("JIANGAN-DEMO", "courier-liu");
        foreignWorkerId = workerId("OTHER-DEMO", "courier-wang");

        try (var dispatcher = login("dispatcher-zhou")) {
            expect(201, dispatcher.post("/staff/area-rules", Map.of(
                    "street", "江岸改派街", "community", "改派东区小区", "areaId", areaId("JIANGAN-DEMO", "EAST")),
                    dispatcher.csrf()));
        }
        jianganShiftId = createShiftForDate("JIANGAN-DEMO", "RA-BASE", BeijingTime.today(),
                List.of("courier-chen", "courier-liu"));
    }

    @Test
    void reassigns30Of100ParcelsToSupportCourierLeaving70AndAreaDutyUnchanged() throws Exception {
        LocalDate dayD = BeijingTime.today();
        LocalDate dayD1 = dayD.plusDays(1);
        String nextShift = createShiftForDate("JIANGAN-DEMO", "RA-100-NEXT", dayD1,
                List.of("courier-chen", "courier-liu"));
        var parcelsInput = new ArrayList<Map<String, String>>();
        var allWaybills = new ArrayList<String>();
        for (int i = 1; i <= 100; i++) {
            String wb = String.format("00072608%04d", i);
            allWaybills.add(wb);
            parcelsInput.add(Map.of("waybillNo", wb, "street", "江岸改派街", "community", "改派东区小区"));
        }

        try (var dispatcher = login("dispatcher-zhou"); var operator = login("operator-xu");
             var chen = login("ra-chen-acc"); var liu = login("ra-liu-acc")) {
            String batchId = expect(201, dispatcher.post(BATCHES, Map.of(
                    "targetNetworkCode", "JIANGAN-DEMO", "sourceBatchNo", "RA-BATCH-100",
                    "parcels", parcelsInput), dispatcher.csrf())).path("id").asText();
            for (String wb : allWaybills) {
                DraftPlanHttpTests.confirmHome(jdbc, wb);
                expect(201, operator.post(BATCHES + "/" + batchId + "/receipts",
                        Map.of("waybillNo", wb), operator.csrf(), "ra-100-in-" + wb));
            }

            // Put Chen ON_LEAVE today: his 100 parcels stay assigned to Chen, not pickup-able, flagged by onLeaveUncollected.
            setChenDuty(jianganShiftId, "ON_LEAVE");
            assertEquals(0, expect(200, chen.get(PICKUP_ITEMS)).path("total").asInt());
            var leaveList = expect(200, dispatcher.get("/staff/parcels?onLeaveUncollected=true&pageSize=100"));
            assertTrue(leaveList.path("total").asInt() >= 100);
            assertTrue(expect(200, dispatcher.get("/staff/dashboard/overview")).path("onLeaveUncollectedCount").asInt() >= 100);

            // Reassign exactly 30 parcels to Liu.
            var selected30 = new ArrayList<Map<String, String>>();
            Set<String> wbs30 = new HashSet<>();
            Set<String> wbs70 = new HashSet<>();
            for (int i = 0; i < 100; i++) {
                String wb = allWaybills.get(i);
                if (i < 30) {
                    wbs30.add(wb);
                    String pid = jdbc.sql("SELECT CAST(id AS CHAR) FROM parcel WHERE waybill_no = :wb")
                            .param("wb", wb).query(String.class).single();
                    selected30.add(Map.of("parcelId", pid));
                } else {
                    wbs70.add(wb);
                }
            }
            var res = expect(200, dispatcher.post(REASSIGNMENTS, Map.of(
                    "targetWorkerId", liuWorkerId,
                    "reason", "小陈请假，小李支援东片区30票",
                    "items", selected30), dispatcher.csrf(), "ra-100-30"));
            assertEquals(30, res.path("reassignedCount").asInt());
            assertEquals(0, res.path("failedCount").asInt());

            // Verify disjoint 70/30 ownership in DB and unchanged area_duty.
            Set<String> chenActual = new HashSet<>(jdbc.sql("""
                    SELECT p.waybill_no FROM parcel_authorization a JOIN parcel p ON p.id = a.parcel_id
                    WHERE p.waybill_no IN (:wbs) AND a.authorized_worker_id = :worker AND a.status = 'ACTIVE'
                    """).param("wbs", allWaybills).param("worker", chenWorkerId).query(String.class).list());
            Set<String> liuActual = new HashSet<>(jdbc.sql("""
                    SELECT p.waybill_no FROM parcel_authorization a JOIN parcel p ON p.id = a.parcel_id
                    WHERE p.waybill_no IN (:wbs) AND a.authorized_worker_id = :worker AND a.status = 'ACTIVE'
                    """).param("wbs", allWaybills).param("worker", liuWorkerId).query(String.class).list());
            assertEquals(wbs70, chenActual);
            assertEquals(wbs30, liuActual);
            assertEquals(chenWorkerId, jdbc.sql("""
                    SELECT CAST(d.worker_id AS CHAR) FROM area_duty d JOIN delivery_area a ON a.id = d.area_id
                    JOIN org_unit u ON u.id = a.network_id WHERE u.code = 'JIANGAN-DEMO' AND a.code = 'EAST'
                    """).query(String.class).single());

            // Today: Liu sees his 30, Chen still sees 0 (on leave).
            var liuToday = expect(200, liu.get(PICKUP_ITEMS + "?pageSize=100")).path("items")
                    .findValues("waybillNo").stream().map(JsonNode::asText).filter(allWaybills::contains).toList();
            assertEquals(30, liuToday.size());
            assertEquals(0, expect(200, chen.get(PICKUP_ITEMS)).path("total").asInt());

            // Tomorrow (D+1): Chen back on duty sees his 70, Liu sees his 30.
            BeijingTime.useFixedClock(dayD1.atTime(8, 30));
            var chenTomorrow = expect(200, chen.get(PICKUP_ITEMS + "?pageSize=100")).path("items")
                    .findValues("waybillNo").stream().map(JsonNode::asText).filter(allWaybills::contains).toList();
            assertEquals(70, chenTomorrow.size());
            assertTrue(chenTomorrow.stream().noneMatch(wbs30::contains));
        } finally {
            BeijingTime.resetClock();
            setChenDuty(jianganShiftId, "ON_DUTY");
            closeOpenTrips();
            jdbc.sql("DELETE FROM shift_member WHERE shift_id = :s").param("s", nextShift).update();
        }
    }

    @Test
    void preservesEarliestPickupDateHandlesMixedBatchReplayAndAuthChecks() throws Exception {
        LocalDate dayD = BeijingTime.today();
        LocalDate dayD1 = dayD.plusDays(1);
        String nextShift = createShiftForDate("JIANGAN-DEMO", "RA-MIX-NEXT", dayD1, List.of("courier-chen", "courier-liu"));
        String wbPicked = "000726089001";
        String wbUncollected = "000726089002";
        String wbStale = "000726089003";
        String wbDeferred = "000726089004";
        List<String> wbs = List.of(wbPicked, wbUncollected, wbStale, wbDeferred);

        try (var dispatcher = login("dispatcher-zhou"); var operator = login("operator-xu");
             var foreign = login("dispatcher-other");
             var chen = login("ra-chen-acc"); var liu = login("ra-liu-acc")) {
            String batchId = expect(201, dispatcher.post(BATCHES, Map.of(
                    "targetNetworkCode", "JIANGAN-DEMO", "sourceBatchNo", "RA-BATCH-MIX",
                    "parcels", wbs.stream().map(wb -> Map.of("waybillNo", wb, "street", "江岸改派街", "community", "改派东区小区")).toList()),
                    dispatcher.csrf())).path("id").asText();
            for (String wb : wbs) {
                DraftPlanHttpTests.confirmHome(jdbc, wb);
                expect(201, operator.post(BATCHES + "/" + batchId + "/receipts",
                        Map.of("waybillNo", wb), operator.csrf(), "ra-mix-in-" + wb));
            }

            // Pick up wbPicked (stays out for delivery) and wbDeferred (defer to D+1).
            var picked1 = expect(201, chen.post(PICKUPS, Map.of("waybillNo", wbPicked), chen.csrf(), "ra-mix-p1"));
            var picked4 = expect(201, chen.post(PICKUPS, Map.of("waybillNo", wbDeferred), chen.csrf(), "ra-mix-p4"));
            expect(200, chen.post("/staff/delivery-trips/" + picked4.path("tripId").asText() + "/load-returns",
                    Map.of("waybillNo", wbDeferred, "reasonCode", "DEFER_NEXT_DAY"), chen.csrf(), "ra-mix-def4"));

            // Non-dispatchers & foreign dispatcher rejected with 403; foreign target worker rejected with 409.
            String pidUncollected = parcelId(wbUncollected);
            var singleReq = Map.of("targetWorkerId", liuWorkerId, "reason", "越权测试",
                    "items", List.of(Map.of("parcelId", pidUncollected)));
            expect(403, operator.post(REASSIGNMENTS, singleReq, operator.csrf(), "ra-forbid-op"));
            expect(403, chen.post(REASSIGNMENTS, singleReq, chen.csrf(), "ra-forbid-courier"));
            // Foreign dispatcher cannot target another network's courier or parcel.
            assertEquals("TARGET_WORKER_UNAVAILABLE", expect(409, foreign.post(REASSIGNMENTS, singleReq,
                    foreign.csrf(), "ra-forbid-foreign-worker")).path("code").asText());
            var foreignParcelAttempt = expect(200, foreign.post(REASSIGNMENTS,
                    Map.of("targetWorkerId", foreignWorkerId, "reason", "跨网点包裹",
                            "items", List.of(Map.of("parcelId", pidUncollected))),
                    foreign.csrf(), "ra-forbid-foreign-parcel"));
            assertEquals(0, foreignParcelAttempt.path("reassignedCount").asInt());
            assertEquals("PARCEL_NOT_FOUND", foreignParcelAttempt.at("/failed/0/code").asText());
            assertEquals("TARGET_WORKER_UNAVAILABLE", expect(409, dispatcher.post(REASSIGNMENTS,
                    Map.of("targetWorkerId", foreignWorkerId, "reason", "外网点人员",
                            "items", List.of(Map.of("parcelId", pidUncollected))),
                    dispatcher.csrf(), "ra-foreign-target")).path("code").asText());

            // Mixed batch: wbPicked (already picked up), wbUncollected (OK), wbStale (wrong version), wbDeferred (OK, keeps D+1).
            var mixPayload = Map.of(
                    "targetWorkerId", liuWorkerId,
                    "reason", "混合改派核验",
                    "items", List.of(
                            Map.of("parcelId", parcelId(wbPicked)),
                            Map.of("parcelId", pidUncollected),
                            Map.of("parcelId", parcelId(wbStale), "expectedParcelVersion", "999"),
                            Map.of("parcelId", parcelId(wbDeferred))));
            var mixRes = expect(200, dispatcher.post(REASSIGNMENTS, mixPayload, dispatcher.csrf(), "ra-mix-key"));
            assertEquals(2, mixRes.path("reassignedCount").asInt());
            assertEquals(2, mixRes.path("failedCount").asInt());

            // Exact idempotency replay returns identical response without duplicate events.
            assertEquals(mixRes, expect(200, dispatcher.post(REASSIGNMENTS, mixPayload, dispatcher.csrf(), "ra-mix-key")));
            assertEquals(1, jdbc.sql("""
                    SELECT COUNT(*) FROM parcel_event e JOIN parcel p ON p.id = e.parcel_id
                    WHERE p.waybill_no = :wb AND e.event_type = 'HOME_PICKUP_REASSIGNED'
                    """).param("wb", wbUncollected).query(Integer.class).single());

            // Deferred parcel reassigned to Liu still cannot be picked up on Day D, succeeds on Day D+1.
            assertEquals("PICKUP_DEFERRED_UNTIL_NEXT_DAY", expect(409, liu.post(PICKUPS,
                    Map.of("waybillNo", wbDeferred), liu.csrf(), "ra-def-same-day")).path("code").asText());
            BeijingTime.useFixedClock(dayD1.atTime(9, 0));
            expect(201, liu.post(PICKUPS, Map.of("waybillNo", wbDeferred), liu.csrf(), "ra-def-next-day"));
        } finally {
            BeijingTime.resetClock();
            closeOpenTrips();
            jdbc.sql("DELETE FROM shift_member WHERE shift_id = :s").param("s", nextShift).update();
        }
    }

    @Test
    void serializesPickupAndReassignmentInBothOrdersWithoutDoublePickupOrWrongCustody() throws Exception {
        String wbOrderA = "000726089101";
        String wbOrderB = "000726089102";
        try (var dispatcher = login("dispatcher-zhou"); var operator = login("operator-xu");
             var chen = login("ra-chen-acc"); var liu = login("ra-liu-acc");
             var pool = Executors.newVirtualThreadPerTaskExecutor();
             Connection lockConn = dataSource.getConnection()) {
            String batchId = expect(201, dispatcher.post(BATCHES, Map.of(
                    "targetNetworkCode", "JIANGAN-DEMO", "sourceBatchNo", "RA-BATCH-RACE",
                    "parcels", List.of(
                            Map.of("waybillNo", wbOrderA, "street", "江岸改派街", "community", "改派东区小区"),
                            Map.of("waybillNo", wbOrderB, "street", "江岸改派街", "community", "改派东区小区"))),
                    dispatcher.csrf())).path("id").asText();
            for (String wb : List.of(wbOrderA, wbOrderB)) {
                DraftPlanHttpTests.confirmHome(jdbc, wb);
                expect(201, operator.post(BATCHES + "/" + batchId + "/receipts",
                        Map.of("waybillNo", wb), operator.csrf(), "ra-race-in-" + wb));
            }

            // Order A: Pickup wins first, then concurrent reassignment sees PARCEL_ALREADY_PICKED_UP.
            long pidA = Long.parseLong(parcelId(wbOrderA));
            var pA = expect(201, chen.post(PICKUPS, Map.of("waybillNo", wbOrderA), chen.csrf(), "ra-race-a-pick"));
            assertEquals("PICKED_UP", pA.path("status").asText());
            var rA = expect(200, dispatcher.post(REASSIGNMENTS, Map.of(
                    "targetWorkerId", liuWorkerId, "reason", "竞争顺序A",
                    "items", List.of(Map.of("parcelId", Long.toString(pidA)))),
                    dispatcher.csrf(), "ra-race-a-reassign"));
            assertEquals(0, rA.path("reassignedCount").asInt());
            assertEquals("PARCEL_ALREADY_PICKED_UP", rA.at("/failed/0/code").asText());
            assertEquals("WORKER", jdbc.sql("SELECT holder_kind FROM parcel WHERE id = :id").param("id", pidA).query(String.class).single());
            assertEquals(chenWorkerId, jdbc.sql("SELECT CAST(holder_worker_id AS CHAR) FROM parcel WHERE id = :id").param("id", pidA).query(String.class).single());

            // Order B: Reassignment holds parcel lock and wins first, then waiting pickup by Chen fails 403 PICKUP_NOT_AUTHORIZED.
            long pidB = Long.parseLong(parcelId(wbOrderB));
            lockConn.setAutoCommit(false);
            try (var ps = lockConn.prepareStatement("SELECT id FROM parcel WHERE id = ? FOR UPDATE")) {
                ps.setLong(1, pidB);
                try (var rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                }
            }
            var dispCsrf = dispatcher.csrf();
            var chenCsrf = chen.csrf();
            var reassignFuture = pool.submit(() -> dispatcher.post(REASSIGNMENTS, Map.of(
                    "targetWorkerId", liuWorkerId, "reason", "竞争顺序B",
                    "items", List.of(Map.of("parcelId", Long.toString(pidB)))), dispCsrf, "ra-race-b-reassign"));
            Thread.sleep(150);
            lockConn.commit();
            var rB = expect(200, reassignFuture.get(15, TimeUnit.SECONDS));
            assertEquals(1, rB.path("reassignedCount").asInt());

            assertEquals("PICKUP_NOT_AUTHORIZED", expect(403, chen.post(PICKUPS,
                    Map.of("waybillNo", wbOrderB), chenCsrf, "ra-race-b-pick")).path("code").asText());
            assertEquals("NETWORK", jdbc.sql("SELECT holder_kind FROM parcel WHERE id = :id").param("id", pidB).query(String.class).single());
            assertEquals(liuWorkerId, jdbc.sql("SELECT CAST(authorized_worker_id AS CHAR) FROM parcel_authorization WHERE parcel_id = :id").param("id", pidB).query(String.class).single());
            assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM trip_parcel WHERE parcel_id = :id").param("id", pidB).query(Integer.class).single());
            // Liu can pick it up cleanly.
            var liuPick = expect(201, liu.post(PICKUPS, Map.of("waybillNo", wbOrderB), liu.csrf(), "ra-race-b-liu-pick"));
            assertEquals(liuWorkerId, liuPick.path("workerId").asText());
        } finally {
            closeOpenTrips();
        }
    }

    private AuthHttpClient login(String username) throws Exception {
        var client = new AuthHttpClient(port);
        expect(200, client.login(username, UPDATED));
        return client;
    }

    private void addCourierAccount(String loginName, String unitCode, String workerNo) {
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, worker_id, login_name, password_hash, role_code, status, must_change_password)
                SELECT u.id, w.id, :login, :hash, 'NETWORK_COURIER', 'ACTIVE', FALSE
                FROM org_unit u JOIN worker_profile w ON w.unit_id = u.id
                WHERE u.code = :unit AND w.worker_no = :worker
                """).param("login", loginName).param("hash", passwords.encode(UPDATED))
                .param("unit", unitCode).param("worker", workerNo).update();
    }

    private String workerId(String unitCode, String workerNo) {
        return jdbc.sql("""
                SELECT CAST(w.id AS CHAR) FROM worker_profile w JOIN org_unit u ON u.id = w.unit_id
                WHERE u.code = :unit AND w.worker_no = :worker
                """).param("unit", unitCode).param("worker", workerNo).query(String.class).single();
    }

    private String areaId(String unitCode, String areaCode) {
        return jdbc.sql("""
                SELECT CAST(a.id AS CHAR) FROM delivery_area a JOIN org_unit u ON u.id = a.network_id
                WHERE u.code = :unit AND a.code = :area
                """).param("unit", unitCode).param("area", areaCode).query(String.class).single();
    }

    private String parcelId(String waybillNo) {
        return jdbc.sql("SELECT CAST(id AS CHAR) FROM parcel WHERE waybill_no = :wb")
                .param("wb", waybillNo).query(String.class).single();
    }

    private void setChenDuty(String shiftId, String status) {
        jdbc.sql("""
                UPDATE shift_member m JOIN worker_profile w ON w.id = m.worker_id
                SET m.duty_status = :status WHERE m.shift_id = :shift AND w.worker_no = 'courier-chen'
                """).param("status", status).param("shift", shiftId).update();
    }

    private void closeOpenTrips() {
        jdbc.sql("UPDATE delivery_trip SET status = 'CLOSED', closed_at = :now WHERE status IN ('OPEN', 'ROLLED_OVER')")
                .param("now", BeijingTime.now()).update();
    }

    private String createShiftForDate(String unitCode, String code, LocalDate day, List<String> workers) {
        LocalDateTime start = day.atTime(8, 0);
        LocalDateTime end = day.atTime(18, 0);
        jdbc.sql("""
                INSERT INTO duty_shift (unit_id, service_date, code, starts_at, ends_at)
                SELECT id, :day, :code, :start, :end FROM org_unit WHERE code = :unit
                """).param("day", day).param("code", code).param("start", start).param("end", end)
                .param("unit", unitCode).update();
        String shiftId = jdbc.sql("""
                SELECT CAST(s.id AS CHAR) FROM duty_shift s JOIN org_unit u ON u.id = s.unit_id
                WHERE u.code = :unit AND s.service_date = :day AND s.code = :code
                """).param("unit", unitCode).param("day", day).param("code", code).query(String.class).single();
        for (String worker : workers) {
            jdbc.sql("""
                    INSERT INTO shift_member (shift_id, worker_id, duty_status)
                    SELECT :shift, w.id, 'ON_DUTY' FROM worker_profile w JOIN org_unit u ON u.id = w.unit_id
                    WHERE u.code = :unit AND w.worker_no = :worker
                    """).param("shift", shiftId).param("unit", unitCode).param("worker", worker).update();
        }
        return shiftId;
    }
}
