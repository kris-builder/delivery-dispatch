package org.example.delivery;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 新模型一次扫码回库：普通回库当天可再领；问题回库待两岗处理；旧领件事件不得误退新领件。 */
@Import(TestcontainersConfiguration.class)
@ActiveProfiles("identity-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"delivery.demo.temporary-password=Demo-Temporary-001",
                "spring.application.name=delivery-courier-loadreturn-tests"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CourierLoadReturnHttpTests {
    private static final String PICKUPS = "/staff/me/pickups";
    private static final String LOAD_RETURNS = "/staff/me/load-returns";
    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;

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
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, worker_id, login_name, password_hash, role_code, must_change_password)
                SELECT u.id, w.id, 'courier-chen-acc', a.password_hash, 'NETWORK_COURIER', FALSE
                FROM org_unit u JOIN worker_profile w ON w.unit_id=u.id AND w.worker_no='courier-chen'
                CROSS JOIN employee_account a WHERE u.code='JIANGAN-DEMO' AND a.login_name='operator-xu'
                """).update();
    }

    @Test
    void normalReturnRestoresSameDayPickupAndReplays() throws Exception {
        String wb = receiveHome("000LR00001", "LR-NORMAL");
        long received = pickup(wb, "lr-pk-1");
        try (var courier = login(port, "courier-chen-acc")) {
            var body = Map.of("waybillNo", wb, "reasonCode", "LOAD_RETURN", "receivedEventId", received);
            var result = expect(200, courier.post(LOAD_RETURNS, body, courier.csrf(), "lr-1"));
            assertEquals("IN_STATION", result.path("parcelStage").asText());
            assertTrue(result.path("restorable").asBoolean());
            var replay = expect(200, courier.post(LOAD_RETURNS, body, courier.csrf(), "lr-1"));
            assertEquals(result.path("closedEventId").asText(), replay.path("closedEventId").asText());
            assertEquals(201, courier.post(PICKUPS, Map.of("waybillNo", wb), courier.csrf(), "lr-pk-2").statusCode());
        }
        assertEquals(1, count("SELECT COUNT(*) FROM parcel_event WHERE parcel_id=(SELECT id FROM parcel WHERE waybill_no=:w) AND event_type='COURIER_LOAD_RETURNED'", wb));
    }

    @Test
    void problemReturnBlocksRepickupUntilTwoRoleResolution() throws Exception {
        String wb = receiveHome("000LR00002", "LR-PROBLEM");
        long received = pickup(wb, "lr-pk-3");
        try (var courier = login(port, "courier-chen-acc"); var dispatcher = login(port, "dispatcher-zhou")) {
            var result = expect(200, courier.post(LOAD_RETURNS,
                    Map.of("waybillNo", wb, "reasonCode", "RECIPIENT_UNREACHABLE", "receivedEventId", received),
                    courier.csrf(), "lr-prob"));
            assertFalse(result.path("restorable").asBoolean());
            assertEquals("PARCEL_HAS_OPEN_PROBLEM", expect(409,
                    courier.post(PICKUPS, Map.of("waybillNo", wb), courier.csrf(), "lr-pk-4")).path("code").asText());
            long problemId = jdbc.sql("SELECT id FROM parcel_exception WHERE parcel_id="
                    + "(SELECT id FROM parcel WHERE waybill_no=:w) AND kind='DELIVERY_PROBLEM' AND status='OPEN'")
                    .param("w", wb).query(Long.class).single();
            expect(200, dispatcher.post("/staff/delivery-problems/" + problemId + "/resolve",
                    Map.of("resultNote", "已联系收件人，可重新派送"), dispatcher.csrf(), "lr-resolve"));
            assertEquals(201, courier.post(PICKUPS, Map.of("waybillNo", wb), courier.csrf(), "lr-pk-5").statusCode());
        }
    }

    @Test
    void staleReceivedEventCannotReturnANewPickup() throws Exception {
        String wb = receiveHome("000LR00003", "LR-STALE");
        long first = pickup(wb, "lr-pk-6");
        try (var courier = login(port, "courier-chen-acc")) {
            expect(200, courier.post(LOAD_RETURNS,
                    Map.of("waybillNo", wb, "reasonCode", "LOAD_RETURN", "receivedEventId", first), courier.csrf(), "lr-ret-1"));
            long second = pickup(wb, "lr-pk-7");
            assertEquals("PARCEL_STATE_CONFLICT", expect(409, courier.post(LOAD_RETURNS,
                    Map.of("waybillNo", wb, "reasonCode", "LOAD_RETURN", "receivedEventId", first),
                    courier.csrf(), "lr-ret-stale")).path("code").asText());
            String path = "/staff/parcels/" + parcelId(wb);
            expect(409, courier.post(path + "/delivery-results", Map.of("receivedEventId", first), courier.csrf(), "lr-stale-sign"));
            expect(409, courier.post(path + "/delivery-attempts", Map.of("receivedEventId", first,
                    "reasonCode", "RECIPIENT_REFUSED"), courier.csrf(), "lr-stale-fail"));
            var batch = expect(200, courier.post("/staff/delivery-signoffs/batch", Map.of("items", List.of(
                    Map.of("parcelId", Long.toString(parcelId(wb)), "receivedEventId", first, "clientEventId", "lr-stale-b"))),
                    courier.csrf()));
            assertEquals("PARCEL_STATE_CONFLICT", batch.at("/failed/0/code").asText());
            var sync = expect(200, courier.post("/staff/scan-events/batch-sync", Map.of("events", List.of(
                    Map.of("waybillNo", wb, "clientEventId", "lr-stale-off", "action", "FAILURE",
                            "occurredAt", "2026-12-01T09:15:00+08:00",
                            "payload", Map.of("receivedEventId", first, "reasonCode", "WRONG_ADDRESS")))), courier.csrf()));
            assertEquals("PARCEL_STATE_CONFLICT", sync.at("/rejected/0/code").asText());
            expect(409, courier.post(LOAD_RETURNS, Map.of("waybillNo", wb), courier.csrf(), "lr-missing-id"));
            expect(409, courier.post(path + "/delivery-results", Map.of(), courier.csrf(), "lr-legacy"));
            assertEquals("OUT_FOR_DELIVERY", stage(wb));
            assertEquals(second, jdbc.sql("SELECT pickup_event_id FROM parcel WHERE waybill_no=:w")
                    .param("w", wb).query(Long.class).single());
        }
    }

    @Test
    void refusalRequiresReviewEvenIfAnotherAttemptIsReported() throws Exception {
        String wb = receiveHome("000LR00005", "LR-REFUSE");
        long received = pickup(wb, "lr-refused");
        String path = "/staff/parcels/" + parcelId(wb);
        try (var courier = login(port, "courier-chen-acc")) {
            expect(200, courier.post(path + "/delivery-attempts", Map.of("receivedEventId", received,
                    "reasonCode", "RECIPIENT_REFUSED"), courier.csrf(), "lr-refuse"));
            expect(409, courier.post(path + "/delivery-results", Map.of("receivedEventId", received),
                    courier.csrf(), "lr-no-sign"));
            assertEquals("OUT_FOR_DELIVERY", stage(wb));
            try (var operator = login(port, "operator-xu")) {
                long problem = jdbc.sql("SELECT id FROM parcel_exception WHERE parcel_id=:id AND kind='DELIVERY_PROBLEM'")
                        .param("id", parcelId(wb)).query(Long.class).single();
                assertFalse(expect(200, operator.get("/staff/delivery-problems")).toString().contains(wb));
                expect(404, operator.post("/staff/delivery-problems/" + problem + "/resolve",
                        Map.of("resultNote", "尚未交回"), operator.csrf(), "lr-early-review"));
            }
            expect(200, courier.post(LOAD_RETURNS, Map.of("waybillNo", wb, "receivedEventId", received,
                    "reasonCode", "RECIPIENT_REFUSED"), courier.csrf(), "lr-refused-ret"));
        }
    }

    @Test
    void blockedParcelCanBeProblemReturnedAfterFailedAttempt() throws Exception {
        String wb = receiveHome("000LR00004", "LR-BLOCKED");
        long received = pickup(wb, "lr-pk-8");
        long parcelId = parcelId(wb);
        try (var courier = login(port, "courier-chen-acc")) {
            // 登记受阻：仍由本人持有，不产生返站实收（任务书 15C）。
            var fail = expect(200, courier.post("/staff/parcels/" + parcelId + "/delivery-attempts",
                    Map.of("receivedEventId", received, "reasonCode", "RECIPIENT_UNREACHABLE"), courier.csrf(), "lr-fail-1"));
            assertEquals("OUT_FOR_DELIVERY", fail.path("parcelStage").asText());
            assertEquals("WORKER", fail.path("holderKind").asText());
            // 普通回库不能覆盖未解决问题。
            assertEquals("PARCEL_HAS_OPEN_PROBLEM", expect(409, courier.post(LOAD_RETURNS,
                    Map.of("waybillNo", wb, "reasonCode", "LOAD_RETURN", "receivedEventId", received),
                    courier.csrf(), "lr-normal-blocked")).path("code").asText());
            // 问题回库：受阻登记（DELIVERY_FAILED）不阻止本人扫码交回，一次完成交接。
            var result = expect(200, courier.post(LOAD_RETURNS,
                    Map.of("waybillNo", wb, "reasonCode", "RECIPIENT_UNREACHABLE", "receivedEventId", received),
                    courier.csrf(), "lr-prob-after-fail"));
            assertEquals("IN_STATION", result.path("parcelStage").asText());
            assertEquals("NETWORK", result.path("holderKind").asText());
            assertFalse(result.path("restorable").asBoolean());
            assertEquals(1, count("SELECT COUNT(*) FROM parcel_event WHERE parcel_id="
                    + "(SELECT id FROM parcel WHERE waybill_no=:w) AND event_type='COURIER_LOAD_RETURNED'", wb));
            // 问题未解决前不可再领。
            assertEquals("PARCEL_HAS_OPEN_PROBLEM", expect(409, courier.post(PICKUPS,
                    Map.of("waybillNo", wb), courier.csrf(), "lr-pk-9")).path("code").asText());
        }
    }

    @Test
    void endOfDayReturnsSeparateOrdinaryAndProblemItemsWithoutSignoff() throws Exception {
        var reasons = List.of("UNDELIVERED_TODAY", "UNDELIVERED_TODAY", "RECIPIENT_UNREACHABLE",
                "WRONG_ADDRESS", "RECIPIENT_REFUSED");
        try (var courier = login(port, "courier-chen-acc")) {
            var receipts = new long[reasons.size()];
            for (int i = 0; i < reasons.size(); i++) {
                String wb = receiveHome("000LR0001" + i, "LR-FIVE-" + i);
                receipts[i] = pickup(wb, "lr-five-pick-" + i);
            }
            for (int i = 0; i < reasons.size(); i++) {
                String wb = "000LR0001" + i;
                long received = receipts[i];
                var body = Map.of("waybillNo", wb, "receivedEventId", received, "reasonCode", reasons.get(i));
                var result = expect(200, courier.post(LOAD_RETURNS, body, courier.csrf(), "lr-five-" + i));
                assertEquals(i < 2, result.path("restorable").asBoolean());
                assertEquals("IN_STATION", stage(wb));
                assertEquals(i < 2 ? 0 : 1, count("""
                        SELECT COUNT(*) FROM parcel_exception x JOIN parcel p ON p.id=x.parcel_id
                        WHERE p.waybill_no=:w AND x.kind='DELIVERY_PROBLEM' AND x.status='OPEN'
                        """, wb));
                assertEquals(0, count("SELECT COUNT(*) FROM delivery_result d JOIN parcel p ON p.id=d.parcel_id WHERE p.waybill_no=:w", wb));
            }
        }
    }

    @Test
    void signingAndReturningHaveOneCommittedOutcome() throws Exception {
        String wb = receiveHome("000LR00006", "LR-RACE");
        long received = pickup(wb, "lr-race-pick");
        String path = "/staff/parcels/" + parcelId(wb) + "/delivery-results";
        try (var a = login(port, "courier-chen-acc"); var b = login(port, "courier-chen-acc");
             var pool = Executors.newFixedThreadPool(2)) {
            var start = new CyclicBarrier(2);
            var sign = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return a.post(path, Map.of("receivedEventId", received), a.csrf(), "lr-race-sign").statusCode();
            });
            var back = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return b.post(LOAD_RETURNS, Map.of("waybillNo", wb, "receivedEventId", received),
                        b.csrf(), "lr-race-back").statusCode();
            });
            int signed = sign.get(30, TimeUnit.SECONDS), returned = back.get(30, TimeUnit.SECONDS);
            assertTrue(signed == 200 && (returned == 403 || returned == 409 || returned == 404)
                    || returned == 200 && signed == 404, signed + "/" + returned);
            assertEquals(signed == 200 ? "DELIVERED" : "IN_STATION", stage(wb));
            assertEquals(1, count("""
                    SELECT COUNT(*) FROM parcel_event e JOIN parcel p ON e.parcel_id=p.id
                    WHERE p.waybill_no=:w AND e.event_type IN ('DELIVERED_TO_RECIPIENT','COURIER_LOAD_RETURNED')
                    """, wb));
        }
    }

    @Test
    void twoStaffResolvingTheSameProblemRecordOnlyTheWinner() throws Exception {
        String wb = receiveHome("000LR00007", "LR-RESOLVE");
        long received = pickup(wb, "lr-race-problem");
        try (var courier = login(port, "courier-chen-acc"); var dispatcher = login(port, "dispatcher-zhou");
             var operator = login(port, "operator-xu"); var pool = Executors.newFixedThreadPool(2)) {
            expect(200, courier.post(LOAD_RETURNS, Map.of("waybillNo", wb, "receivedEventId", received,
                    "reasonCode", "WRONG_PHONE"), courier.csrf(), "lr-race-issue"));
            long id = jdbc.sql("SELECT id FROM parcel_exception WHERE parcel_id=:p AND kind='DELIVERY_PROBLEM'")
                    .param("p", parcelId(wb)).query(Long.class).single();
            String path = "/staff/delivery-problems/" + id + "/resolve";
            var start = new CyclicBarrier(2);
            var first = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return dispatcher.post(path, Map.of("resultNote", "调度核实"), dispatcher.csrf(), "lr-first").statusCode();
            });
            var second = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return operator.post(path, Map.of("resultNote", "操作员核实"), operator.csrf(), "lr-second").statusCode();
            });
            var outcomes = List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));
            assertTrue(outcomes.containsAll(List.of(200, 409)), outcomes.toString());
            assertEquals(1, jdbc.sql("""
                    SELECT COUNT(*) FROM exception_action a JOIN parcel_event e ON e.id=a.event_id
                    WHERE a.exception_id=:id AND a.action_type='RESOLVED' AND a.actor_id=e.actor_employee_id
                    """).param("id", id).query(Integer.class).single());
        }
    }

    private long pickup(String wb, String key) throws Exception {
        try (var courier = login(port, "courier-chen-acc")) {
            return expect(201, courier.post(PICKUPS, Map.of("waybillNo", wb), courier.csrf(), key))
                    .path("receivedEventId").asLong();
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

    private String stage(String wb) {
        return jdbc.sql("SELECT stage FROM parcel WHERE waybill_no=:w").param("w", wb).query(String.class).single();
    }

    private long parcelId(String wb) {
        return jdbc.sql("SELECT id FROM parcel WHERE waybill_no=:w").param("w", wb).query(Long.class).single();
    }

    private int count(String sql, String wb) {
        return jdbc.sql(sql).param("w", wb).query(Integer.class).single();
    }
}