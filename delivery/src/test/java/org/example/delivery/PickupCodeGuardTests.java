package org.example.delivery;

import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.example.delivery.AuthHttpClient.expect;
import static org.example.delivery.InboundBatchTests.activate;
import static org.example.delivery.InboundBatchTests.login;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 取件码纵深防御验收：失败锁定（429 PICKUP_CODE_LOCKED）、过期码不可核销、
 * 妥投凭证对象键落库与非法键拒绝。对应审查报告 R6/R7。
 * 锁定计数按「网点+驿站+账号」进程内累计，故各用例使用互不相干的账号/驿站组合。
 */
@Import(TestcontainersConfiguration.class)
@ActiveProfiles({"identity-demo", "recipient-demo", "demo-showcase"})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"delivery.demo.temporary-password=Demo-Temporary-001",
                "delivery.pickup.code-lock-threshold=3", "delivery.pickup.code-ttl-hours=72"})
class PickupCodeGuardTests {
    @TempDir static Path inbox;
    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;

    @DynamicPropertySource
    static void demoSettings(DynamicPropertyRegistry properties) {
        properties.add("delivery.recipient.demo-inbox", () -> inbox.toString());
    }

    @Test
    void locksStationAccountAfterRepeatedCodeMismatch() throws Exception {
        activate(port, "station-leader-a");
        try (var leader = login(port, "station-leader-a")) {
            long station = jdbc.sql("SELECT id FROM org_unit WHERE code='PICKUP-DEMO-A'")
                    .query(Long.class).single();
            String base = "/staff/pickup-stations/" + station;
            var csrf = leader.csrf();
            for (int i = 0; i < 3; i++) {
                var response = expect(409, leader.post(base + "/pickup-confirmations",
                        Map.of("pickupCode", "00000" + i), csrf, "guard-miss-" + i));
                assertEquals("PICKUP_CODE_MISMATCH", response.path("code").asText());
            }
            var locked = expect(429, leader.post(base + "/pickup-confirmations",
                    Map.of("pickupCode", "000009"), csrf, "guard-locked"));
            assertEquals("PICKUP_CODE_LOCKED", locked.path("code").asText());
        }
    }

    @Test
    void expiredPickupCodeIsNotVerifiable() throws Exception {
        activate(port, "station-leader-b");
        long station = jdbc.sql("SELECT id FROM org_unit WHERE code='PICKUP-DEMO-B'")
                .query(Long.class).single();
        try (var dispatcher = showcaseLogin("dispatcher-zhou"); var leader = login(port, "station-leader-b")) {
            String point = expect(201, dispatcher.post("/staff/pickup-stations", Map.of("stationId", Long.toString(station),
                    "areaId", area(), "address", "守卫测试驿站地址"), dispatcher.csrf())).path("pickupPointId").asText();
            String driver = expect(201, dispatcher.post("/staff/transfer-drivers", Map.of(
                    "workerNo", "guard-driver", "displayName", "守卫测试司机"), dispatcher.csrf())).path("id").asText();
            atStation("000G9-Code-Expire", point, Long.toString(station), driver);
            String base = "/staff/pickup-stations/" + station;
            var csrf = leader.csrf();
            var shelved = expect(200, leader.post(base + "/shelvings",
                    Map.of("waybillNo", "000G9-Code-Expire"), csrf, "guard-expire-shelve"));
            String code = shelved.path("pickupCode").asText();
            assertTrue(code.matches("[0-9]{6}"));
            jdbc.sql("""
                    UPDATE delivery_result SET completed_at = DATE_SUB(NOW(), INTERVAL 73 HOUR)
                    WHERE pickup_code = :code AND kind = 'STATION_PICKUP_READY'
                    """).param("code", code).update();
            var mismatch = expect(409, leader.post(base + "/pickup-confirmations",
                    Map.of("pickupCode", code), csrf, "guard-expire-pick"));
            assertEquals("PICKUP_CODE_MISMATCH", mismatch.path("code").asText());
        }
    }

    @Test
    void deliveryProofKeyPersistsAndInvalidKeyRejected() throws Exception {
        String parcel = routeFixture("000G9-Proof");
        try (var courier = showcaseLogin("courier-chen")) {
            var csrf = courier.csrf();
            var delivered = expect(200, courier.post("/staff/parcels/" + parcel + "/delivery-results",
                    Map.of("proofUrl", "proofs/2026/12/guard-test.jpg"), csrf, "guard-proof-ok"));
            assertEquals("DELIVERED_TO_RECIPIENT", delivered.path("eventType").asText());
            assertEquals("proofs/2026/12/guard-test.jpg", jdbc.sql("""
                    SELECT proof_url FROM delivery_result WHERE parcel_id=:parcel AND kind='DELIVERED_TO_RECIPIENT'
                    ORDER BY id DESC LIMIT 1
                    """).param("parcel", parcel).query(String.class).single());
            var rejected = expect(400, courier.post("/staff/parcels/" + parcel + "/delivery-results",
                    Map.of("proofUrl", "https://evil.example/x?y=1"), csrf, "guard-proof-bad"));
            assertEquals("INVALID_REQUEST", rejected.path("code").asText());
        }
    }

    private AuthHttpClient showcaseLogin(String account) throws Exception {
        var client = new AuthHttpClient(port);
        try {
            expect(200, client.login(account, "Demo-Temporary-001"));
            return client;
        } catch (Exception | AssertionError failure) {
            client.close();
            throw failure;
        }
    }

    private String area() {
        jdbc.sql("""
                INSERT INTO delivery_area (network_id, code, name)
                SELECT id, 'GUARD-TEST', '守卫测试片区' FROM org_unit WHERE code='JIANGAN-DEMO'
                ON DUPLICATE KEY UPDATE id=delivery_area.id
                """).update();
        return jdbc.sql("SELECT id FROM delivery_area WHERE code='GUARD-TEST'").query(String.class).single();
    }

    private long event(String parcel, String type, String account) {
        long operation = insert(jdbc.sql("""
                INSERT INTO operation_receipt (actor_type, actor_id, command, operation_key, request_hash)
                SELECT 'EMPLOYEE', id, 'GUARD-TEST', :key, UNHEX(SHA2(:key, 256)) FROM employee_account WHERE login_name=:login
                """).param("key", parcel + "-" + type).param("login", account));
        return insert(jdbc.sql("""
                INSERT INTO parcel_event (parcel_id, event_type, actor_employee_id, actor_unit_id,
                                          operation_receipt_id, occurred_at, details)
                SELECT :parcel, :type, id, unit_id, :operation, NOW(6), JSON_OBJECT()
                FROM employee_account WHERE login_name=:login
                """).param("parcel", parcel).param("type", type).param("operation", operation).param("login", account));
    }

    /** 与 IndustryAlignmentTests.atStation 同构的最小驿站持有夹具。 */
    private void atStation(String waybill, String point, String station, String driver) {
        jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, recipient_phone, stage, holder_kind, holder_point_id,
                                    created_at, updated_at)
                SELECT id, :waybill, '+8610000000101', 'AT_PICKUP_STATION', 'PICKUP_STATION', :point, NOW(6), NOW(6)
                FROM org_unit WHERE code='JIANGAN-DEMO'
                """).param("waybill", waybill).param("point", point).update();
        String parcel = jdbc.sql("SELECT id FROM parcel WHERE waybill_no=:waybill")
                .param("waybill", waybill).query(String.class).single();
        jdbc.sql("""
                INSERT INTO delivery_agreement (parcel_id, method, pickup_point_id, confirmation_source, confirmed_at)
                VALUES (:id, 'PICKUP', :point, 'TEST', NOW(6))
                """).param("id", parcel).param("point", point).update();
        long received = event(parcel, "STATION_TRANSFER_RECEIVED", "station-leader-b");
        jdbc.sql("""
                INSERT INTO custody_handover (event_id, from_kind, from_worker_id, to_kind, to_point_id, condition_code)
                VALUES (:event, 'WORKER', :driver, 'PICKUP_STATION', :point, 'NORMAL')
                """).param("event", received).param("driver", driver).param("point", point).update();
        long batch = insert(jdbc.sql("""
                INSERT INTO transfer_batch (network_id, target_unit_id, driver_id, batch_no, status, published_by, published_at)
                SELECT unit_id, :station, :driver, :waybill, 'CLOSED', id, NOW(6)
                FROM employee_account WHERE login_name='dispatcher-zhou'
                """).param("station", station).param("driver", driver).param("waybill", waybill));
        long item = insert(jdbc.sql("""
                INSERT INTO transfer_item (batch_id, parcel_id, received_event_id) VALUES (:batch, :id, :event)
                """).param("batch", batch).param("id", parcel).param("event", received));
        jdbc.sql("""
                INSERT INTO parcel_authorization (parcel_id, kind, status, unit_id, authorized_worker_id,
                                                  target_unit_id, transfer_item_id)
                SELECT id, 'STATION_TRANSFER', 'USED', network_id, :driver, :station, :item
                FROM parcel WHERE id=:id
                """).param("id", parcel).param("driver", driver).param("station", station).param("item", item).update();
    }

    /** 与 IndustryAlignmentTests.routeFixture 同构的最小派送中夹具（含行程与 HOME 协议）。 */
    private String routeFixture(String waybill) {
        jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, recipient_phone, stage, created_at, updated_at)
                SELECT id, :waybill, '+8610000000101', 'RECEIVED', NOW(6), NOW(6) FROM org_unit WHERE code='JIANGAN-DEMO'
                """).param("waybill", waybill).update();
        String parcel = jdbc.sql("SELECT id FROM parcel WHERE waybill_no=:waybill")
                .param("waybill", waybill).query(String.class).single();
        jdbc.sql("""
                INSERT INTO delivery_agreement (parcel_id, method, home_address, confirmation_source, confirmed_at)
                VALUES (:id, 'HOME', '守卫测试路 1 号', 'TEST', NOW(6))
                """).param("id", parcel).update();
        jdbc.sql("""
                UPDATE parcel p JOIN worker_profile w ON w.unit_id=p.network_id AND w.worker_no='courier-chen'
                SET p.stage='OUT_FOR_DELIVERY', p.holder_kind='WORKER', p.holder_worker_id=w.id,
                    p.address_area_id=:area, p.address_area_name='守卫测试片区', p.updated_at=NOW(6)
                WHERE p.id=:id
                """).param("id", parcel).param("area", area()).update();
        long picked = event(parcel, "COURIER_PICKED_UP", "courier-chen");
        long trip = insert(jdbc.sql("""
                INSERT INTO delivery_trip (origin_unit_id, worker_id, shift_id, opened_at, route_version)
                SELECT p.network_id, p.holder_worker_id, s.id, NOW(6), 1 FROM parcel p
                JOIN duty_shift s ON s.unit_id=p.network_id AND s.service_date=CURDATE() AND s.code='MORNING'
                WHERE p.id=:id
                """).param("id", parcel));
        jdbc.sql("INSERT INTO trip_parcel (trip_id, parcel_id, received_event_id) VALUES (:trip, :id, :event)")
                .param("trip", trip).param("id", parcel).param("event", picked).update();
        jdbc.sql("""
                INSERT INTO trip_stop (trip_id, route_version, stop_no, display_name, confirmed_at, multi_parcel)
                VALUES (:trip, 1, 1, '守卫', NOW(6), FALSE)
                """).param("trip", trip).update();
        jdbc.sql("INSERT INTO trip_stop_item VALUES (:trip, 1, 1, :id)")
                .param("trip", trip).param("id", parcel).update();
        return parcel;
    }

    private static long insert(JdbcClient.StatementSpec sql) {
        var key = new GeneratedKeyHolder();
        sql.update(key, "id");
        return key.getKey().longValue();
    }
}