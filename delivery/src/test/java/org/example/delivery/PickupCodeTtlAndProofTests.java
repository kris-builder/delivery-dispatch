package org.example.delivery;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

import org.example.delivery.fulfillment.PickupCodeAttempts;
import org.example.delivery.fulfillment.StationPickupCodes;
import org.example.delivery.time.BeijingTime;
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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("identity-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "delivery.demo.temporary-password=Demo-Temporary-001",
        "delivery.pickup.code-ttl-hours=72",
        "delivery.pickup.code-lock-threshold=3",
        "delivery.sentinel.pickup-verify.qps=100"
})
class PickupCodeTtlAndProofTests {
    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired StationPickupCodes codes;
    @Autowired PickupCodeAttempts attempts;
    @Autowired PasswordEncoder passwords;

    @Test
    void expiredCodeIsRejectedForPickupWhileCollisionCheckStillProtectsIt() throws Exception {
        activateOnce("dispatcher-zhou");
        activateOnce("station-leader-a");
        long network = jdbc.sql("SELECT id FROM org_unit WHERE code='JIANGAN-DEMO'").query(Long.class).single();
        long station = jdbc.sql("SELECT id FROM org_unit WHERE code='PICKUP-DEMO-A'").query(Long.class).single();
        long leaderAccount = jdbc.sql("SELECT id FROM employee_account WHERE login_name='station-leader-a'")
                .query(Long.class).single();
        attempts.reset(network, station, leaderAccount);
        try (var dispatcher = login(port, "dispatcher-zhou"); var leader = login(port, "station-leader-a")) {
            long area = insert(jdbc.sql("""
                    INSERT INTO delivery_area (network_id, code, name)
                    VALUES (:network, :code, 'TTL测试片区')
                    """).param("network", network).param("code", "TTL-" + UUID.randomUUID().toString().substring(0, 8)));
            long point = insert(jdbc.sql("""
                    INSERT INTO pickup_point (network_id, site_unit_id, area_id, kind, name, address)
                    VALUES (:network, :station, :area, 'PICKUP_STATION', 'TTL测试驿站', 'TTL测试地址')
                    """).param("network", network).param("station", station).param("area", area));
            String waybill = "TTL-" + UUID.randomUUID().toString().substring(0, 8);
            long parcelId = atStation(waybill, point, station, network);

            String base = "/staff/pickup-stations/" + station;
            var shelved = expect(200, leader.post(base + "/shelvings",
                    Map.of("waybillNo", waybill, "shelf", "A-1"), leader.csrf(), "ttl-shelve-" + waybill));
            String code = shelved.path("pickupCode").asText();

            // 凭证携带真实有效截止时间（备货时间 + 配置 TTL），供页面在停留期间自行清码，不写死 72h。
            var freshCredential = codes.forAuthorizedParcel(parcelId).orElseThrow();
            assertEquals(freshCredential.readyAt().plusHours(72), freshCredential.expiresAt());

            // Age the ready record past the 72h pickup TTL.
            LocalDateTime expiredAt = BeijingTime.now().minusHours(73);
            jdbc.sql("UPDATE delivery_result SET completed_at=:at WHERE parcel_id=:parcel AND kind='STATION_PICKUP_READY'")
                    .param("at", expiredAt).param("parcel", parcelId).update();

            assertFalse(codes.forAuthorizedParcel(parcelId).isPresent());
            // Both code-only and waybillNo+code pickup must reject the expired code.
            assertEquals("PICKUP_CODE_MISMATCH", expect(409, leader.post(base + "/pickup-confirmations",
                    Map.of("pickupCode", code), leader.csrf(), "ttl-code-only-" + waybill)).path("code").asText());
            assertEquals("PICKUP_CODE_MISMATCH", expect(409, leader.post(base + "/pickup-confirmations",
                    Map.of("waybillNo", waybill, "pickupCode", code), leader.csrf(), "ttl-both-" + waybill)).path("code").asText());

            // Third invalid attempt locks out further verification attempts.
            assertEquals("PICKUP_CODE_MISMATCH", expect(409, leader.post(base + "/pickup-confirmations",
                    Map.of("pickupCode", "000000"), leader.csrf(), "ttl-lock-3-" + waybill)).path("code").asText());
            assertEquals("PICKUP_CODE_LOCKED", expect(429, leader.post(base + "/pickup-confirmations",
                    Map.of("pickupCode", code), leader.csrf(), "ttl-lock-4-" + waybill)).path("code").asText());

            // Expired in-station code must still be excluded from reuse on shelving another parcel.
            String freshWaybill = "TTL2-" + UUID.randomUUID().toString().substring(0, 8);
            atStation(freshWaybill, point, station, network);
            var allocated = expect(200, leader.post(base + "/shelvings",
                    Map.of("waybillNo", freshWaybill, "shelf", "A-2"), leader.csrf(), "ttl-shelve-" + freshWaybill));
            assertFalse(allocated.path("pickupCode").asText().isBlank());
            assertNotEquals(code, allocated.path("pickupCode").asText());

            // An authorized manual handover does not unlock the account's code budget.
            expect(200, leader.post(base + "/pickup-confirmations", Map.of("waybillNo", waybill, "manualVerified", true),
                    leader.csrf(), "ttl-manual-" + waybill));
            assertEquals("MANUAL_WAYBILL_PHONE", jdbc.sql("""
                    SELECT details->>'$.verificationMethod' FROM parcel_event
                    WHERE parcel_id=:id AND event_type='STATION_PICKED_UP'
                    """).param("id", parcelId).query(String.class).single());
            expect(429, leader.post(base + "/pickup-confirmations", Map.of("pickupCode", code),
                    leader.csrf(), "ttl-still-locked-" + waybill));
            // Successful code verification resets failures only upon commit.
            attempts.reset(network, station, leaderAccount);
            attempts.recordFailure(network, station, leaderAccount);
            attempts.recordFailure(network, station, leaderAccount);
            expect(200, leader.post(base + "/pickup-confirmations",
                    Map.of("pickupCode", allocated.path("pickupCode").asText()),
                    leader.csrf(), "ttl-ok-" + freshWaybill));
            attempts.requireNotLocked(network, station, leaderAccount);
            for (int i = 0; i < 3; i++) attempts.recordFailure(network, station, leaderAccount);
            expect(200, leader.post(base + "/pickup-confirmations",
                    Map.of("pickupCode", allocated.path("pickupCode").asText()),
                    leader.csrf(), "ttl-ok-" + freshWaybill));
        } finally {
            attempts.reset(network, station, leaderAccount);
        }
    }

    @Test
    void validatesAndPersistsProofUrlAlongsideSignType() throws Exception {
        activateOnce("dispatcher-zhou");
        long network = jdbc.sql("SELECT id FROM org_unit WHERE code='JIANGAN-DEMO'").query(Long.class).single();
        String loginName = "proof-courier-" + UUID.randomUUID().toString().substring(0, 6);
        String password = "Proof-Courier-001";
        long worker = insert(jdbc.sql("""
                INSERT INTO worker_profile (unit_id, worker_no, kind, display_name)
                VALUES (:network, :no, 'NETWORK_COURIER', '凭证测试配送员')
                """).param("network", network).param("no", loginName));
        insert(jdbc.sql("""
                INSERT INTO employee_account (unit_id, worker_id, login_name, password_hash, role_code, status, must_change_password)
                VALUES (:network, :worker, :login, :hash, 'NETWORK_COURIER', 'ACTIVE', FALSE)
                """).param("network", network).param("worker", worker).param("login", loginName)
                .param("hash", passwords.encode(password)));
        String waybill = "PRF-" + UUID.randomUUID().toString().substring(0, 8);
        String invalidWaybill = "PRF2-" + UUID.randomUUID().toString().substring(0, 8);
        long parcelId = outForDelivery(network, worker, waybill);
        long invalidParcelId = outForDelivery(network, worker, invalidWaybill);
        long eventId = AuthHttpClient.pickupEvent(jdbc, parcelId);

        try (var courier = new AuthHttpClient(port)) {
            expect(200, courier.post("/employee-auth/login",
                    Map.of("loginName", loginName, "password", password), courier.csrf()));
            expect(400, courier.post("/staff/parcels/" + invalidParcelId + "/delivery-results",
                    Map.of("receivedEventId", AuthHttpClient.pickupEvent(jdbc, invalidParcelId), "signType", "SELF", "proofUrl", "bad key with spaces!"), courier.csrf(), "proof-bad-" + waybill));
            for (String path : new String[]{"/absolute", "proof/../other", "proof//bad", "./key"}) {
                expect(400, courier.post("/staff/parcels/" + invalidParcelId + "/delivery-results",
                        Map.of("receivedEventId", AuthHttpClient.pickupEvent(jdbc, invalidParcelId), "signType", "SELF", "proofUrl", path), courier.csrf(), "proof-path-" + waybill));
            }
            assertNull(jdbc.sql("SELECT proof_url FROM delivery_result WHERE parcel_id=:p")
                    .param("p", invalidParcelId).query(String.class).optional().orElse(null));

            var delivered = expect(200, courier.post("/staff/parcels/" + parcelId + "/delivery-results",
                    Map.of("receivedEventId", eventId, "signType", "FAMILY", "proofUrl", "proof/2026/12/sign-001.jpg"),
                    courier.csrf(), "proof-ok-" + waybill));
            assertEquals("FAMILY", delivered.path("signType").asText());
            assertEquals("proof/2026/12/sign-001.jpg",
                    jdbc.sql("SELECT proof_url FROM delivery_result WHERE parcel_id=:p AND kind='DELIVERED_TO_RECIPIENT'")
                            .param("p", parcelId).query(String.class).single());
            assertEquals("IDEMPOTENCY_KEY_REUSED",
                    expect(409, courier.post("/staff/parcels/" + parcelId + "/delivery-results",
                            Map.of("receivedEventId", eventId, "signType", "FAMILY", "proofUrl", "proof/2026/12/other.jpg"),
                            courier.csrf(), "proof-ok-" + waybill)).path("code").asText());
        }
    }

    private void activateOnce(String loginName) throws Exception {
        boolean mustChange = jdbc.sql("SELECT must_change_password FROM employee_account WHERE login_name=:login")
                .param("login", loginName).query(Boolean.class).single();
        if (mustChange) {
            activate(port, loginName);
        }
    }

    private long outForDelivery(long network, long worker, String waybill) {
        LocalDateTime now = BeijingTime.now();
        long parcel = insert(jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, recipient_phone, stage, holder_kind, holder_worker_id, created_at, updated_at)
                VALUES (:network, :waybill, '+8610000000101', 'OUT_FOR_DELIVERY', 'WORKER', :worker, :now, :now)
                """).param("network", network).param("waybill", waybill).param("worker", worker).param("now", now));
        jdbc.sql("""
                INSERT INTO delivery_agreement (parcel_id, method, home_address, confirmation_source, confirmed_at)
                VALUES (:parcel, 'HOME', '凭证测试上门地址', 'SYNTHETIC', :now)
                """).param("parcel", parcel).param("now", now).update();
        long pickedEvent = event(parcel, "COURIER_PICKED_UP", "dispatcher-zhou");
        jdbc.sql("UPDATE parcel SET assigned_worker_id=:w, pickup_event_id=:e WHERE id=:p")
                .param("w", worker).param("e", pickedEvent).param("p", parcel).update();
        jdbc.sql("""
                INSERT INTO custody_handover (event_id, from_kind, from_unit_id, to_kind, to_worker_id)
                VALUES (:e, 'NETWORK', :n, 'WORKER', :w)
                """).param("e", pickedEvent).param("n", network).param("w", worker).update();
        return parcel;
    }

    private long atStation(String waybill, long point, long station, long network) {
        LocalDateTime now = BeijingTime.now();
        long parcel = insert(jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, recipient_phone, stage, holder_kind, holder_point_id, created_at, updated_at)
                VALUES (:network, :waybill, '+8610000000101', 'AT_PICKUP_STATION', 'PICKUP_STATION', :point, :now, :now)
                """).param("network", network).param("waybill", waybill).param("point", point).param("now", now));
        jdbc.sql("""
                INSERT INTO delivery_agreement (parcel_id, method, pickup_point_id, confirmation_source, confirmed_at)
                VALUES (:parcel, 'PICKUP', :point, 'SYNTHETIC', :now)
                """).param("parcel", parcel).param("point", point).param("now", now).update();
        long receivedEvent = event(parcel, "STATION_TRANSFER_RECEIVED", "station-leader-a");
        jdbc.sql("""
                INSERT INTO custody_handover (event_id, from_kind, from_unit_id, to_kind, to_point_id, condition_code)
                VALUES (:event, 'NETWORK', :network, 'PICKUP_STATION', :point, 'NORMAL')
                """).param("event", receivedEvent).param("network", network).param("point", point).update();
        long transferBatch = insert(jdbc.sql("""
                INSERT INTO transfer_batch (network_id, target_unit_id, batch_no, status, published_by, published_at)
                SELECT :network, :station, :no, 'CLOSED', id, :now
                FROM employee_account WHERE login_name='dispatcher-zhou'
                """).param("network", network).param("station", station)
                .param("no", "TB-" + waybill).param("now", now));
        long item = insert(jdbc.sql("""
                INSERT INTO transfer_item (batch_id, parcel_id, received_event_id)
                VALUES (:batch, :parcel, :event)
                """).param("batch", transferBatch).param("parcel", parcel).param("event", receivedEvent));
        jdbc.sql("""
                INSERT INTO parcel_authorization
                    (parcel_id, kind, status, unit_id, authorized_worker_id, target_unit_id, transfer_item_id)
                VALUES (:parcel, 'STATION_TRANSFER', 'USED', :network, NULL, :station, :item)
                """).param("parcel", parcel).param("network", network)
                .param("station", station).param("item", item).update();
        return parcel;
    }

    private long event(long parcel, String type, String login) {
        long operation = insert(jdbc.sql("""
                INSERT INTO operation_receipt (actor_type, actor_id, command, operation_key, request_hash)
                SELECT 'EMPLOYEE', id, 'TTL-TEST', :key, UNHEX(SHA2(:key, 256))
                FROM employee_account WHERE login_name=:login
                """).param("key", parcel + "-" + type + "-" + UUID.randomUUID()).param("login", login));
        return insert(jdbc.sql("""
                INSERT INTO parcel_event (parcel_id, event_type, actor_employee_id, actor_unit_id, operation_receipt_id, occurred_at, details)
                SELECT :parcel, :type, id, unit_id, :op, :now, JSON_OBJECT()
                FROM employee_account WHERE login_name=:login
                """).param("parcel", parcel).param("type", type).param("op", operation)
                .param("now", BeijingTime.now()).param("login", login));
    }

    private long insert(JdbcClient.StatementSpec spec) {
        var key = new GeneratedKeyHolder();
        spec.update(key, "id");
        return key.getKey().longValue();
    }
}
