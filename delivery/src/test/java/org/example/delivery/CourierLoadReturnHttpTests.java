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
            assertEquals("OUT_FOR_DELIVERY", stage(wb));
            assertEquals(second, jdbc.sql("SELECT pickup_event_id FROM parcel WHERE waybill_no=:w")
                    .param("w", wb).query(Long.class).single());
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
                    Map.of("reasonCode", "RECIPIENT_UNREACHABLE"), courier.csrf(), "lr-fail-1"));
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