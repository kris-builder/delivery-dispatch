package org.example.delivery;

import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.sql.Connection;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.example.delivery.time.BeijingTime;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;
import tools.jackson.databind.JsonNode;

import static org.example.delivery.AuthHttpClient.expect;
import static org.example.delivery.InboundBatchTests.BATCHES;
import static org.example.delivery.InboundBatchTests.activate;
import static org.example.delivery.InboundBatchTests.login;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Import({TestcontainersConfiguration.class, CourierLoadReturnHttpTests.TimeoutConfiguration.class})
@ActiveProfiles("identity-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"delivery.demo.temporary-password=Demo-Temporary-001"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CourierLoadReturnHttpTests {
    private static final String PICKUP_ITEMS = "/staff/me/pickup-items";
    private static final String CURRENT_TRIP = "/staff/me/delivery-trips/current";
    private static final String PICKUPS = "/staff/me/pickups";
    private static final String LOAD_RETURN_OP = "/operations/COURIER_LOAD_RETURN/";
    private static final String PLANS = "/staff/delivery-plans";

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired DataSource dataSource;
    @Autowired HoldLoadReturnResponse timeout;

    private final AtomicInteger seq = new AtomicInteger(1);
    private String jianganShiftId;
    private String otherShiftId;

    @BeforeAll
    void setupAccountsAndRules() throws Exception {
        for (String name : List.of("dispatcher-zhou", "dispatcher-other", "operator-xu", "station-leader-a")) {
            activate(port, name);
        }
        try (var dispatcher = login(port, "dispatcher-zhou"); var foreign = login(port, "dispatcher-other")) {
            var areas = expect(200, dispatcher.get("/staff/areas")).path("items");
            for (var area : areas) {
                String community = "EAST".equals(area.path("code").asText()) ? "回库东区小区" : "回库西区小区";
                expect(201, dispatcher.post("/staff/area-rules",
                        Map.of("street", "江岸回库街", "community", community, "areaId", area.path("id").asText()),
                        dispatcher.csrf()));
            }
            var otherArea = expect(200, foreign.get("/staff/areas")).path("items").get(0).path("id").asText();
            expect(201, foreign.post("/staff/area-rules",
                    Map.of("street", "外站回库街", "community", "外站回库小区", "areaId", otherArea),
                    foreign.csrf()));
        }

        addCourierAccount("lr-chen-acc", "JIANGAN-DEMO", "courier-chen");
        addCourierAccount("lr-liu-acc", "JIANGAN-DEMO", "courier-liu");
        addCourierAccount("lr-wang-acc", "OTHER-DEMO", "courier-wang");
        addOperatorAccount("lr-operator-other", "OTHER-DEMO");
        addNonCourierWorkerAccount("lr-driver-jiangan", "JIANGAN-DEMO", "lr-driver-01", "TRANSFER_DRIVER",
                "NETWORK_TRANSFER_DRIVER", "回库张司机");

        jianganShiftId = createActiveShift("JIANGAN-DEMO", "LR-NOW", List.of("courier-chen", "courier-liu"));
        otherShiftId = createActiveShift("OTHER-DEMO", "LR-OTHER-NOW", List.of("courier-wang"));
    }

    @Test
    void returnsPickedUpParcelToStationPreservesHistoryAndSupportsSubsequentPickup() throws Exception {
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, List.of(
                Map.of("waybillNo", "000726060001", "street", "江岸回库街", "community", "回库东区小区"),
                Map.of("waybillNo", "000726060002", "street", "江岸回库街", "community", "回库东区小区"),
                Map.of("waybillNo", "000726060003", "street", "江岸回库街", "community", "回库东区小区")
        ));

        try (var chen = login(port, "lr-chen-acc")) {
            var p1 = expect(201, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726060001", "expectedAuthorizationVersion", "0"),
                    chen.csrf(), "lr-pick-0001"));
            var p2 = expect(201, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726060002", "expectedAuthorizationVersion", "0"),
                    chen.csrf(), "lr-pick-0002"));
            String tripId = p1.path("tripId").asText();
            assertEquals(2, p2.path("pickedUpCount").asInt());
            assertEquals(1, expect(200, chen.get(PICKUP_ITEMS)).path("total").asInt());

            long quarantinesBefore = count("inbound_quarantine");
            var countsBefore = loadReturnCounts();

            var returned = expect(200, chen.post(loadReturnPath(tripId),
                    Map.of("waybillNo", "000726060002"),
                    chen.csrf(), "lr-return-0002"));
            assertEquals("LOAD_RETURNED", returned.path("status").asText());
            assertEquals(tripId, returned.path("tripId").asText());
            assertEquals("000726060002", returned.path("waybillNo").asText());
            assertEquals("IN_STATION", returned.path("parcelStage").asText());
            assertEquals("NETWORK", returned.path("holderKind").asText());
            assertEquals(p1.path("originUnitId").asText(), returned.path("holderUnitId").asText());
            assertEquals(1, returned.path("pickedUpCount").asInt());
            assertEquals(p2.path("receivedEventId").asText(), returned.path("receivedEventId").asText());
            assertNotEquals(p2.path("receivedEventId").asText(), returned.path("closedEventId").asText());
            assertTrue(returned.path("authorizationRestored").asBoolean());
            assertEquals("ACTIVE", returned.path("authorizationStatus").asText());
            assertEquals("2", returned.path("authorizationVersion").asText());
            assertTrue(returned.path("returnedAt").asText().endsWith("+08:00"));
            var returnedAt = OffsetDateTime.parse(returned.path("returnedAt").asText());
            assertEquals(ZoneOffset.ofHours(8), returnedAt.getOffset());

            // Verify MySQL state: custody restored, trip_parcel closed & preserved, events + handovers recorded, quarantine count unchanged.
            assertEquals(quarantinesBefore, count("inbound_quarantine"));
            assertLoadReturnDelta(countsBefore, 1, 1);

            var persisted = jdbc.sql("""
                    SELECT p.stage, p.holder_kind, p.holder_unit_id, p.holder_worker_id, p.version AS parcel_version,
                           a.status AS auth_status, a.version AS auth_version,
                           tp.received_event_id, tp.closed_event_id, tp.outcome, tp.active_parcel_id,
                           e.event_type, e.occurred_at, e.actor_employee_id,
                           h.from_kind, h.from_worker_id, h.to_kind, h.to_unit_id
                    FROM parcel p
                    JOIN parcel_authorization a ON a.parcel_id = p.id
                    JOIN trip_parcel tp ON tp.parcel_id = p.id AND tp.trip_id = :trip
                    JOIN parcel_event e ON e.id = tp.closed_event_id
                    JOIN custody_handover h ON h.event_id = e.id
                    WHERE p.waybill_no = '000726060002'
                    """).param("trip", Long.parseLong(tripId)).query().singleRow();
            assertEquals("IN_STATION", persisted.get("stage"));
            assertEquals("NETWORK", persisted.get("holder_kind"));
            assertEquals(Long.valueOf(p1.path("originUnitId").asText()), persisted.get("holder_unit_id"));
            assertNull(persisted.get("holder_worker_id"));
            assertEquals(Long.valueOf(returned.path("parcelVersion").asText()), persisted.get("parcel_version"));
            assertEquals("ACTIVE", persisted.get("auth_status"));
            assertEquals(2L, persisted.get("auth_version"));
            assertEquals(Long.valueOf(p2.path("receivedEventId").asText()), persisted.get("received_event_id"));
            assertEquals(Long.valueOf(returned.path("closedEventId").asText()), persisted.get("closed_event_id"));
            assertEquals("LOAD_RETURNED", persisted.get("outcome"));
            assertNull(persisted.get("active_parcel_id"));
            assertEquals("COURIER_LOAD_RETURNED", persisted.get("event_type"));
            assertEquals(returnedAt.toLocalDateTime(), persisted.get("occurred_at"));
            assertEquals(Long.valueOf(returned.path("returnedBy").asText()), persisted.get("actor_employee_id"));
            assertEquals("WORKER", persisted.get("from_kind"));
            assertEquals(Long.valueOf(p1.path("workerId").asText()), persisted.get("from_worker_id"));
            assertEquals("NETWORK", persisted.get("to_kind"));
            assertEquals(Long.valueOf(p1.path("originUnitId").asText()), persisted.get("to_unit_id"));

            // Original pickup event and pickup custody handover remain preserved.
            var eventTypes = jdbc.sql("""
                    SELECT e.event_type FROM parcel_event e JOIN parcel p ON p.id = e.parcel_id
                    WHERE p.waybill_no = '000726060002' AND e.event_type IN ('COURIER_PICKED_UP', 'COURIER_LOAD_RETURNED')
                    ORDER BY e.id
                    """).query(String.class).list();
            assertEquals(List.of("COURIER_PICKED_UP", "COURIER_LOAD_RETURNED"), eventTypes);

            // Current trip shows 1 remaining parcel; pending list hides the parcel returned from this open trip
            // so the courier is not misled into re-picking it into the same open trip.
            var currentTrip = expect(200, chen.get(CURRENT_TRIP)).path("trip");
            assertEquals(1, currentTrip.path("pickedUpCount").asInt());
            assertEquals(List.of("000726060001"),
                    currentTrip.path("items").findValues("waybillNo").stream().map(JsonNode::asText).toList());
            var pending = expect(200, chen.get(PICKUP_ITEMS));
            assertEquals(1, pending.path("total").asInt());
            assertEquals(List.of("000726060003"),
                    pending.path("items").findValues("waybillNo").stream().map(JsonNode::asText).toList());

            // Same open trip must reject re-picking the load-returned parcel (both without version and with current version "2"),
            // rolling back cleanly without mutating parcel, authorization, trip_parcel, events, or operation_receipt.
            var snapshotAfterReturn = parcelCustodySnapshot("000726060002");
            long pickupEventsBeforeReject = countParcelEvents("000726060002", "COURIER_PICKED_UP");
            long pickupHandoversBeforeReject = jdbc.sql("SELECT COUNT(*) FROM custody_handover WHERE from_kind = 'NETWORK' AND to_kind = 'WORKER'")
                    .query(Long.class).single();
            assertEquals("TRIP_LOAD_RETURNED_PARCEL_CONFLICT", expect(409, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726060002"),
                    chen.csrf(), "lr-same-trip-repick-no-ver")).path("code").asText());
            assertEquals("TRIP_LOAD_RETURNED_PARCEL_CONFLICT", expect(409, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726060002", "expectedAuthorizationVersion", "2"),
                    chen.csrf(), "lr-same-trip-repick-v2")).path("code").asText());
            expect(404, chen.get("/operations/COURIER_PICKUP/lr-same-trip-repick-no-ver"));
            expect(404, chen.get("/operations/COURIER_PICKUP/lr-same-trip-repick-v2"));
            assertEquals(snapshotAfterReturn, parcelCustodySnapshot("000726060002"));
            assertEquals(pickupEventsBeforeReject, countParcelEvents("000726060002", "COURIER_PICKED_UP"));
            assertEquals(pickupHandoversBeforeReject, jdbc.sql("SELECT COUNT(*) FROM custody_handover WHERE from_kind = 'NETWORK' AND to_kind = 'WORKER'")
                    .query(Long.class).single());
            assertEquals(1, expect(200, chen.get(CURRENT_TRIP)).path("trip").path("pickedUpCount").asInt());

            // Re-scanning old load-return on the still-open trip (same key and new key) does not change physical facts.
            var sameKeyReplay = expect(200, chen.post(loadReturnPath(tripId),
                    Map.of("waybillNo", "000726060002"), chen.csrf(), "lr-return-0002"));
            assertEquals(returned, sameKeyReplay);
            var diffKeyDup = expect(200, chen.post(loadReturnPath(tripId),
                    Map.of("waybillNo", "000726060002"), chen.csrf(), "lr-return-0002-dup-open"));
            assertEquals("ALREADY_LOAD_RETURNED", diffKeyDup.path("status").asText());
            assertEquals(returned.path("closedEventId"), diffKeyDup.path("closedEventId"));
            assertEquals(1, diffKeyDup.path("pickedUpCount").asInt());
            assertLoadReturnDelta(countsBefore, 1, 1);
            assertEquals(snapshotAfterReturn, parcelCustodySnapshot("000726060002"));

            // Simulate closing trip 1 (trip closure is out of scope); once closed, returned parcel reappears in pending
            // list and can be picked up into a subsequent trip with its valid restored authorization.
            jdbc.sql("UPDATE delivery_trip SET status = 'CLOSED', closed_at = :now WHERE id = :id")
                    .param("now", BeijingTime.now()).param("id", Long.parseLong(tripId)).update();

            var pendingAfterClose = expect(200, chen.get(PICKUP_ITEMS));
            assertEquals(2, pendingAfterClose.path("total").asInt());
            assertEquals(List.of("000726060002", "000726060003"),
                    pendingAfterClose.path("items").findValues("waybillNo").stream().map(JsonNode::asText).toList());

            // Stale version "0" from before pickup/return is rejected.
            assertEquals("AUTHORIZATION_VERSION_CONFLICT", expect(409, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726060002", "expectedAuthorizationVersion", "0"),
                    chen.csrf(), "lr-stale-next-pick")).path("code").asText());

            // Reusing the previously rolled-back key "lr-same-trip-repick-v2" succeeds cleanly on the new trip (T2),
            // confirming rollback left no stale operation receipt.
            var nextTripPickup = expect(201, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726060002", "expectedAuthorizationVersion", "2"),
                    chen.csrf(), "lr-same-trip-repick-v2"));
            assertTrue(nextTripPickup.path("tripCreated").asBoolean());
            assertNotEquals(tripId, nextTripPickup.path("tripId").asText());
            assertEquals(1, nextTripPickup.path("pickedUpCount").asInt());

            // Re-scanning old load-return on closed trip 1 (same key replays receipt; new key gets 409 TRIP_NOT_OPEN)
            // never affects T2 custody or writes extra events/handovers.
            var snapshotInT2 = parcelCustodySnapshot("000726060002");
            assertEquals(returned, expect(200, chen.post(loadReturnPath(tripId),
                    Map.of("waybillNo", "000726060002"), chen.csrf(), "lr-return-0002")));
            assertEquals("TRIP_NOT_OPEN", expect(409, chen.post(loadReturnPath(tripId),
                    Map.of("waybillNo", "000726060002"), chen.csrf(), "lr-return-0002-after-t2")).path("code").asText());
            assertLoadReturnDelta(countsBefore, 1, 1);
            assertEquals(snapshotInT2, parcelCustodySnapshot("000726060002"));

            // Both trip_parcel records exist in DB: T1 closed with LOAD_RETURNED, T2 active.
            var tripRows = jdbc.sql("""
                    SELECT tp.trip_id, tp.outcome, tp.closed_event_id IS NOT NULL AS is_closed
                    FROM trip_parcel tp JOIN parcel p ON p.id = tp.parcel_id
                    WHERE p.waybill_no = '000726060002' ORDER BY tp.id
                    """).query().listOfRows();
            assertEquals(2, tripRows.size());
            assertEquals("LOAD_RETURNED", tripRows.get(0).get("outcome"));
            assertEquals(1L, ((Number) tripRows.get(0).get("is_closed")).longValue());
            assertNull(tripRows.get(1).get("outcome"));
            assertEquals(0L, ((Number) tripRows.get(1).get("is_closed")).longValue());
        } finally {
            closeOpenTrips();
        }
    }

    @Test
    void doesNotCreateNewAuthorizationOrResurrectExpiredRevokedOrOffDutyAuthorization() throws Exception {
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, List.of(
                Map.of("waybillNo", "000726060011", "street", "江岸回库街", "community", "回库东区小区"), // revoked
                Map.of("waybillNo", "000726060012", "street", "江岸回库街", "community", "回库东区小区"), // expired
                Map.of("waybillNo", "000726060013", "street", "江岸回库街", "community", "回库东区小区"), // on leave
                Map.of("waybillNo", "000726060014", "street", "江岸回库街", "community", "回库东区小区")  // reassigned
        ));
        long liuWorkerId = jdbc.sql("""
                SELECT w.id FROM worker_profile w JOIN org_unit u ON u.id = w.unit_id
                WHERE u.code = 'JIANGAN-DEMO' AND w.worker_no = 'courier-liu'
                """).query(Long.class).single();

        try (var chen = login(port, "lr-chen-acc"); var liu = login(port, "lr-liu-acc")) {
            String tripId = null;
            for (String wb : List.of("000726060011", "000726060012", "000726060013", "000726060014")) {
                var picked = expect(201, chen.post(PICKUPS,
                        Map.of("waybillNo", wb, "expectedAuthorizationVersion", "0"),
                        chen.csrf(), "lr-inv-pick-" + wb));
                tripId = picked.path("tripId").asText();
            }

            // 1. Revoked authorization stays REVOKED after load-return.
            jdbc.sql("UPDATE parcel_authorization a JOIN parcel p ON p.id = a.parcel_id SET a.status = 'REVOKED' WHERE p.waybill_no = '000726060011'").update();
            var rRevoked = expect(200, chen.post(loadReturnPath(tripId),
                    Map.of("waybillNo", "000726060011"), chen.csrf(), "lr-ret-revoked"));
            assertEquals("LOAD_RETURNED", rRevoked.path("status").asText());
            assertFalse(rRevoked.path("authorizationRestored").asBoolean());
            assertEquals("REVOKED", rRevoked.path("authorizationStatus").asText());
            assertEquals(3, rRevoked.path("pickedUpCount").asInt());
            assertEquals("PICKUP_NOT_AUTHORIZED", expect(403, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726060011"), chen.csrf(), "lr-repick-revoked")).path("code").asText());

            // 2. Unscheduled day (no shift on today's Beijing date): physical return succeeds, auth NOT resurrected.
            jdbc.sql("""
                    UPDATE duty_shift SET service_date = :yesterday WHERE id = :shift
                    """).param("yesterday", BeijingTime.today().minusDays(1)).param("shift", jianganShiftId).update();
            try {
                var rExpired = expect(200, chen.post(loadReturnPath(tripId),
                        Map.of("waybillNo", "000726060012"), chen.csrf(), "lr-ret-expired"));
                assertEquals("LOAD_RETURNED", rExpired.path("status").asText());
                assertFalse(rExpired.path("authorizationRestored").asBoolean());
                assertEquals("USED", rExpired.path("authorizationStatus").asText());
                assertEquals(2, rExpired.path("pickedUpCount").asInt());
                assertEquals("PICKUP_NOT_AUTHORIZED", expect(403, chen.post(PICKUPS,
                        Map.of("waybillNo", "000726060012"), chen.csrf(), "lr-repick-expired")).path("code").asText());
            } finally {
                jdbc.sql("UPDATE duty_shift SET service_date = :today WHERE id = :shift")
                        .param("today", BeijingTime.today()).param("shift", jianganShiftId).update();
            }

            // 3. Courier ON_LEAVE during load-return: physical return succeeds, auth NOT resurrected.
            jdbc.sql("""
                    UPDATE shift_member m JOIN worker_profile w ON w.id = m.worker_id
                    SET m.duty_status = 'ON_LEAVE'
                    WHERE m.shift_id = :shift AND w.worker_no = 'courier-chen'
                    """).param("shift", jianganShiftId).update();
            try {
                var rLeave = expect(200, chen.post(loadReturnPath(tripId),
                        Map.of("waybillNo", "000726060013"), chen.csrf(), "lr-ret-leave"));
                assertEquals("LOAD_RETURNED", rLeave.path("status").asText());
                assertFalse(rLeave.path("authorizationRestored").asBoolean());
                assertEquals("USED", rLeave.path("authorizationStatus").asText());
                assertEquals(1, rLeave.path("pickedUpCount").asInt());
            } finally {
                jdbc.sql("""
                        UPDATE shift_member m JOIN worker_profile w ON w.id = m.worker_id
                        SET m.duty_status = 'ON_DUTY'
                        WHERE m.shift_id = :shift AND w.worker_no = 'courier-chen'
                        """).param("shift", jianganShiftId).update();
            }
            assertEquals("PICKUP_NOT_AUTHORIZED", expect(403, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726060013"), chen.csrf(), "lr-repick-after-leave")).path("code").asText());

            // 4. Reassigned authorization row is untouched by load-return; if Liu later gets ACTIVE auth, Liu can pick up.
            jdbc.sql("""
                    UPDATE parcel_authorization a JOIN parcel p ON p.id = a.parcel_id
                    SET a.authorized_worker_id = :liu, a.status = 'ACTIVE', a.version = a.version + 1
                    WHERE p.waybill_no = '000726060014'
                    """).param("liu", liuWorkerId).update();
            var rReassigned = expect(200, chen.post(loadReturnPath(tripId),
                    Map.of("waybillNo", "000726060014"), chen.csrf(), "lr-ret-reassigned"));
            assertEquals("LOAD_RETURNED", rReassigned.path("status").asText());
            assertFalse(rReassigned.path("authorizationRestored").asBoolean());
            assertEquals(0, rReassigned.path("pickedUpCount").asInt());
            // Chen cannot pick up Liu's parcel, while Liu CAN see and pick up with valid ACTIVE auth.
            assertEquals("PICKUP_NOT_AUTHORIZED", expect(403, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726060014"), chen.csrf(), "lr-chen-cannot-steal")).path("code").asText());
            var liuPickup = expect(201, liu.post(PICKUPS,
                    Map.of("waybillNo", "000726060014", "expectedAuthorizationVersion", "2"),
                    liu.csrf(), "lr-liu-picks-0014"));
            assertEquals("PICKED_UP", liuPickup.path("status").asText());
            // While Chen's original trip is still OPEN, re-scanning 000726060014 on Chen's trip is rejected even after Liu returns it.
            assertEquals("PARCEL_STATE_CONFLICT", expect(409, chen.post(loadReturnPath(tripId),
                    Map.of("waybillNo", "000726060014"), chen.csrf(), "lr-chen-stale-while-liu-holds")).path("code").asText());
            expect(200, liu.post(loadReturnPath(liuPickup.path("tripId").asText()),
                    Map.of("waybillNo", "000726060014"), liu.csrf(), "lr-liu-returns-0014"));
            assertEquals("PARCEL_STATE_CONFLICT", expect(409, chen.post(loadReturnPath(tripId),
                    Map.of("waybillNo", "000726060014"), chen.csrf(), "lr-chen-stale-after-liu-returns")).path("code").asText());
        } finally {
            closeOpenTrips();
        }
    }

    @Test
    void replaysSameKeyHandlesTimeoutReceiptLookupAndDeduplicatesDifferentKeyRescan() throws Exception {
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, List.of(
                Map.of("waybillNo", "000726060021", "street", "江岸回库街", "community", "回库东区小区"),
                Map.of("waybillNo", "000726060022", "street", "江岸回库街", "community", "回库东区小区")
        ));

        try (var chen = login(port, "lr-chen-acc"); var liu = login(port, "lr-liu-acc")) {
            var csrf = chen.csrf();
            var p1 = expect(201, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726060021", "expectedAuthorizationVersion", "0"),
                    csrf, "lr-idem-pick-21"));
            expect(201, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726060022", "expectedAuthorizationVersion", "0"),
                    csrf, "lr-idem-pick-22"));
            String tripId = p1.path("tripId").asText();

            var before = loadReturnCounts();
            timeout.reset();
            assertThrows(HttpTimeoutException.class, () -> chen.post(loadReturnPath(tripId),
                    Map.of("waybillNo", "000726060021"),
                    csrf, HoldLoadReturnResponse.KEY, Duration.ofMillis(300)));
            assertTrue(timeout.committed.await(5, TimeUnit.SECONDS));
            timeout.release.countDown();

            // Operation receipt lookup returns committed result for the actor only.
            var op = expect(200, chen.get(LOAD_RETURN_OP + HoldLoadReturnResponse.KEY));
            assertEquals(200, op.path("status").asInt());
            assertEquals("LOAD_RETURNED", op.path("result").path("status").asText());
            assertEquals("000726060021", op.path("result").path("waybillNo").asText());
            assertEquals(1, op.path("result").path("pickedUpCount").asInt());
            assertEquals("OPERATION_NOT_FOUND",
                    expect(404, liu.get(LOAD_RETURN_OP + HoldLoadReturnResponse.KEY)).path("code").asText());

            // Exact replay with same key & payload returns original result without extra writes.
            var replay = expect(200, chen.post(loadReturnPath(tripId),
                    Map.of("waybillNo", "000726060021"),
                    csrf, HoldLoadReturnResponse.KEY));
            assertEquals(op.path("result"), replay);

            // Reusing same key with different waybillNo OR different tripId is rejected with 409 IDEMPOTENCY_KEY_REUSED.
            assertEquals("IDEMPOTENCY_KEY_REUSED", expect(409, chen.post(loadReturnPath(tripId),
                    Map.of("waybillNo", "000726060022"),
                    csrf, HoldLoadReturnResponse.KEY)).path("code").asText());
            assertEquals("IDEMPOTENCY_KEY_REUSED", expect(409, chen.post(loadReturnPath(String.valueOf(Long.parseLong(tripId) + 1)),
                    Map.of("waybillNo", "000726060021"),
                    csrf, HoldLoadReturnResponse.KEY)).path("code").asText());

            // Different-key duplicate load-return returns 200 ALREADY_LOAD_RETURNED without extra writes or double decrement.
            var dup = expect(200, chen.post(loadReturnPath(tripId),
                    Map.of("waybillNo", "000726060021"),
                    csrf, "lr-diff-key-dup"));
            assertEquals("ALREADY_LOAD_RETURNED", dup.path("status").asText());
            assertEquals(replay.path("closedEventId"), dup.path("closedEventId"));
            assertEquals(replay.path("returnedAt"), dup.path("returnedAt"));
            assertEquals(1, dup.path("pickedUpCount").asInt());
            assertFalse(dup.path("authorizationRestored").asBoolean());
            assertEquals(dup, expect(200, chen.get(LOAD_RETURN_OP + "lr-diff-key-dup")).path("result"));

            // Exactly 1 COURIER_LOAD_RETURNED event and 1 WORKER->NETWORK handover.
            assertLoadReturnDelta(before, 1, 1);
            assertEquals(2L, jdbc.sql("SELECT a.version FROM parcel_authorization a JOIN parcel p ON p.id = a.parcel_id WHERE p.waybill_no = '000726060021'")
                    .query(Long.class).single());
        } finally {
            closeOpenTrips();
        }
    }

    @Test
    void rejectsCrossCourierCrossStationNonCourierClosedTripAndDeliveryOrReturnResults() throws Exception {
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, List.of(
                Map.of("waybillNo", "000726060031", "street", "江岸回库街", "community", "回库东区小区"), // Chen normal held
                Map.of("waybillNo", "000726060032", "street", "江岸回库街", "community", "回库东区小区"), // Chen unpicked
                Map.of("waybillNo", "000726060033", "street", "江岸回库街", "community", "回库东区小区"), // Chen DELIVERED stage
                Map.of("waybillNo", "000726060034", "street", "江岸回库街", "community", "回库东区小区"), // Chen RETURN_PENDING stage
                Map.of("waybillNo", "000726060035", "street", "江岸回库街", "community", "回库东区小区"), // Chen post-pickup DELIVERY_FAILED event
                Map.of("waybillNo", "000726060036", "street", "江岸回库街", "community", "回库西区小区")  // Liu held
        ));
        releaseParcels("OTHER-DEMO", "dispatcher-other", "lr-operator-other", otherShiftId, List.of(
                Map.of("waybillNo", "000726060037", "street", "外站回库街", "community", "外站回库小区")  // Wang held
        ));

        try (var chen = login(port, "lr-chen-acc"); var liu = login(port, "lr-liu-acc");
             var wang = login(port, "lr-wang-acc"); var dispatcher = login(port, "dispatcher-zhou");
             var operator = login(port, "operator-xu"); var leader = login(port, "station-leader-a");
             var driver = login(port, "lr-driver-jiangan")) {

            String chenTripId = expect(201, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726060031", "expectedAuthorizationVersion", "0"),
                    chen.csrf(), "lr-rej-pick-31")).path("tripId").asText();
            for (String wb : List.of("000726060033", "000726060034", "000726060035")) {
                expect(201, chen.post(PICKUPS,
                        Map.of("waybillNo", wb, "expectedAuthorizationVersion", "0"),
                        chen.csrf(), "lr-rej-pick-" + wb));
            }
            String liuTripId = expect(201, liu.post(PICKUPS,
                    Map.of("waybillNo", "000726060036", "expectedAuthorizationVersion", "0"),
                    liu.csrf(), "lr-rej-pick-36")).path("tripId").asText();
            String wangTripId = expect(201, wang.post(PICKUPS,
                    Map.of("waybillNo", "000726060037", "expectedAuthorizationVersion", "0"),
                    wang.csrf(), "lr-rej-pick-37")).path("tripId").asText();

            // Simulate delivery result, return pending stage, and post-pickup failure event.
            jdbc.sql("UPDATE parcel SET stage = 'DELIVERED' WHERE waybill_no = '000726060033'").update();
            jdbc.sql("UPDATE parcel SET stage = 'RETURN_PENDING' WHERE waybill_no = '000726060034'").update();
            jdbc.sql("""
                    INSERT INTO parcel_event (parcel_id, event_type, actor_employee_id, actor_unit_id, operation_receipt_id, occurred_at, details)
                    SELECT p.id, 'DELIVERY_FAILED', e.actor_employee_id, e.actor_unit_id, e.operation_receipt_id, :now, JSON_OBJECT('reason', 'UNREACHABLE')
                    FROM parcel p
                    JOIN trip_parcel tp ON tp.active_parcel_id = p.id
                    JOIN parcel_event e ON e.id = tp.received_event_id
                    WHERE p.waybill_no = '000726060035'
                    """).param("now", BeijingTime.now()).update();

            // Non-courier roles rejected with 403.
            for (var nonCourier : List.of(dispatcher, operator, leader, driver)) {
                expect(403, nonCourier.post(loadReturnPath(chenTripId),
                        Map.of("waybillNo", "000726060031"), nonCourier.csrf(), "lr-non-courier"));
                expect(403, nonCourier.get(LOAD_RETURN_OP + "lr-non-courier"));
            }

            // Missing CSRF -> 403 CSRF_INVALID.
            assertEquals("CSRF_INVALID", expect(403, chen.post(loadReturnPath(chenTripId),
                    Map.of("waybillNo", "000726060031"), null, "lr-no-csrf")).path("code").asText());

            // Malformed inputs -> 400 INVALID_REQUEST.
            expect(400, chen.post(loadReturnPath(chenTripId), Map.of("waybillNo", "000726060031"), chen.csrf())); // no key
            expect(400, chen.post(loadReturnPath("0"), Map.of("waybillNo", "000726060031"), chen.csrf(), "lr-bad-trip0"));
            expect(400, chen.post(loadReturnPath("abc"), Map.of("waybillNo", "000726060031"), chen.csrf(), "lr-bad-tripabc"));
            expect(400, chen.post(loadReturnPath(chenTripId), Map.of("waybillNo", 726060031), chen.csrf(), "lr-num-wb"));
            expect(400, chen.post(loadReturnPath(chenTripId), Map.of("waybillNo", "   "), chen.csrf(), "lr-blank-wb"));

            var countsBefore = loadReturnCounts();
            var parcelsBefore = parcelCustodySnapshot("00072606003%");

            // Non-leaking unified 403 LOAD_RETURN_NOT_AUTHORIZED for unknown, colleague, foreign, unpicked, other trip.
            var unknownErr = expect(403, chen.post(loadReturnPath(chenTripId), Map.of("waybillNo", "000999999998"), chen.csrf(), "lr-rej-unknown"));
            var unpickedErr = expect(403, chen.post(loadReturnPath(chenTripId), Map.of("waybillNo", "000726060032"), chen.csrf(), "lr-rej-unpicked"));
            var colleagueParcelErr = expect(403, chen.post(loadReturnPath(chenTripId), Map.of("waybillNo", "000726060036"), chen.csrf(), "lr-rej-colleague-p"));
            var foreignParcelErr = expect(403, chen.post(loadReturnPath(chenTripId), Map.of("waybillNo", "000726060037"), chen.csrf(), "lr-rej-foreign-p"));
            var colleagueTripErr = expect(403, chen.post(loadReturnPath(liuTripId), Map.of("waybillNo", "000726060031"), chen.csrf(), "lr-rej-colleague-t"));
            var foreignTripErr = expect(403, chen.post(loadReturnPath(wangTripId), Map.of("waybillNo", "000726060031"), chen.csrf(), "lr-rej-foreign-t"));
            var missingTripErr = expect(403, chen.post(loadReturnPath("999999999"), Map.of("waybillNo", "000726060031"), chen.csrf(), "lr-rej-missing-t"));
            var wangOnChenErr = expect(403, wang.post(loadReturnPath(chenTripId), Map.of("waybillNo", "000726060031"), wang.csrf(), "lr-rej-wang-chen"));
            var wangOwnOnChenTripErr = expect(403, wang.post(loadReturnPath(chenTripId), Map.of("waybillNo", "000726060037"), wang.csrf(), "lr-rej-wang-own-ct"));
            for (var err : List.of(unknownErr, unpickedErr, colleagueParcelErr, foreignParcelErr, colleagueTripErr,
                    foreignTripErr, missingTripErr, wangOnChenErr, wangOwnOnChenTripErr)) {
                assertEquals("LOAD_RETURN_NOT_AUTHORIZED", err.path("code").asText());
                assertEquals(unknownErr.path("detail").asText(), err.path("detail").asText());
            }

            // Delivery result / pending return / post-pickup failure event -> 409 PARCEL_STATE_CONFLICT.
            assertEquals("PARCEL_STATE_CONFLICT", expect(409, chen.post(loadReturnPath(chenTripId),
                    Map.of("waybillNo", "000726060033"), chen.csrf(), "lr-rej-delivered")).path("code").asText());
            assertEquals("PARCEL_STATE_CONFLICT", expect(409, chen.post(loadReturnPath(chenTripId),
                    Map.of("waybillNo", "000726060034"), chen.csrf(), "lr-rej-ret-pending")).path("code").asText());
            assertEquals("PARCEL_STATE_CONFLICT", expect(409, chen.post(loadReturnPath(chenTripId),
                    Map.of("waybillNo", "000726060035"), chen.csrf(), "lr-rej-failed-evt")).path("code").asText());

            // Inactive worker profile -> 403 FORBIDDEN.
            jdbc.sql("UPDATE worker_profile SET active = FALSE WHERE worker_no = 'courier-chen'").update();
            try {
                expect(403, chen.post(loadReturnPath(chenTripId),
                        Map.of("waybillNo", "000726060031"), chen.csrf(), "lr-rej-inactive"));
            } finally {
                jdbc.sql("UPDATE worker_profile SET active = TRUE WHERE worker_no = 'courier-chen'").update();
            }

            // Closed trip: check trip + parcel handover ownership BEFORE reporting trip status,
            // so unrelated in-station parcels and unknown waybills receive the identical 403 LOAD_RETURN_NOT_AUTHORIZED,
            // while parcels that actually belonged to this trip receive 409 TRIP_NOT_OPEN.
            jdbc.sql("UPDATE delivery_trip SET status = 'CLOSED', closed_at = :now WHERE id = :id")
                    .param("now", BeijingTime.now()).param("id", Long.parseLong(chenTripId)).update();

            var closedUnknownErr = expect(403, chen.post(loadReturnPath(chenTripId),
                    Map.of("waybillNo", "000999999998"), chen.csrf(), "lr-closed-unknown"));
            var closedUnpickedErr = expect(403, chen.post(loadReturnPath(chenTripId),
                    Map.of("waybillNo", "000726060032"), chen.csrf(), "lr-closed-unpicked"));
            var closedColleagueParcelErr = expect(403, chen.post(loadReturnPath(chenTripId),
                    Map.of("waybillNo", "000726060036"), chen.csrf(), "lr-closed-colleague-p"));
            var closedForeignParcelErr = expect(403, chen.post(loadReturnPath(chenTripId),
                    Map.of("waybillNo", "000726060037"), chen.csrf(), "lr-closed-foreign-p"));
            var closedOtherCourierErr = expect(403, liu.post(loadReturnPath(chenTripId),
                    Map.of("waybillNo", "000726060031"), liu.csrf(), "lr-closed-other-courier"));
            for (var err : List.of(closedUnknownErr, closedUnpickedErr, closedColleagueParcelErr,
                    closedForeignParcelErr, closedOtherCourierErr)) {
                assertEquals("LOAD_RETURN_NOT_AUTHORIZED", err.path("code").asText());
                assertEquals(unknownErr.path("detail").asText(), err.path("detail").asText());
            }

            // Parcel that belonged to this closed trip still gets 409 TRIP_NOT_OPEN.
            assertEquals("TRIP_NOT_OPEN", expect(409, chen.post(loadReturnPath(chenTripId),
                    Map.of("waybillNo", "000726060031"), chen.csrf(), "lr-rej-closed")).path("code").asText());

            // Zero load-return writes, zero stored receipts, custody intact.
            assertLoadReturnDelta(countsBefore, 0, 0);
            assertEquals(parcelsBefore, parcelCustodySnapshot("00072606003%"));
            expect(404, chen.get(LOAD_RETURN_OP + "lr-rej-delivered"));
            expect(404, chen.get(LOAD_RETURN_OP + "lr-rej-colleague-p"));
            expect(404, chen.get(LOAD_RETURN_OP + "lr-closed-unpicked"));
            expect(404, chen.get(LOAD_RETURN_OP + "lr-rej-closed"));

            // Also verify a parcel picked up by Chen in a LATER trip (T2) is rejected as 403 (not 409) against closed T1.
            var chenT2Pickup = expect(201, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726060032", "expectedAuthorizationVersion", "0"),
                    chen.csrf(), "lr-t2-pick-32"));
            assertNotEquals(chenTripId, chenT2Pickup.path("tripId").asText());
            var closedLaterTripParcelErr = expect(403, chen.post(loadReturnPath(chenTripId),
                    Map.of("waybillNo", "000726060032"), chen.csrf(), "lr-closed-t2-parcel"));
            assertEquals("LOAD_RETURN_NOT_AUTHORIZED", closedLaterTripParcelErr.path("code").asText());
            assertEquals(unknownErr.path("detail").asText(), closedLaterTripParcelErr.path("detail").asText());
        } finally {
            closeOpenTrips();
        }
    }

    @Test
    void handlesConcurrentLoadReturnsAndPostLockExpiryWithoutDuplicateWritesOrDeadlocks() throws Exception {
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, List.of(
                Map.of("waybillNo", "000726060041", "street", "江岸回库街", "community", "回库东区小区"), // same-key race
                Map.of("waybillNo", "000726060042", "street", "江岸回库街", "community", "回库东区小区"), // diff-key race
                Map.of("waybillNo", "000726060043", "street", "江岸回库街", "community", "回库东区小区"), // parallel diff parcel A
                Map.of("waybillNo", "000726060044", "street", "江岸回库街", "community", "回库东区小区"), // parallel diff parcel B
                Map.of("waybillNo", "000726060045", "street", "江岸回库街", "community", "回库东区小区"), // return vs pickup (with version) race
                Map.of("waybillNo", "000726060047", "street", "江岸回库街", "community", "回库东区小区"), // return vs pickup (no version) race
                Map.of("waybillNo", "000726060046", "street", "江岸回库街", "community", "回库东区小区")  // expire while waiting trip lock
        ));

        try (var sA = login(port, "lr-chen-acc"); var sB = login(port, "lr-chen-acc");
             var pool = Executors.newVirtualThreadPerTaskExecutor();
             Connection lockConn = dataSource.getConnection()) {
            var csrfA = sA.csrf();
            var csrfB = sB.csrf();
            String tripId = null;
            for (String wb : List.of("000726060041", "000726060042", "000726060043",
                    "000726060044", "000726060045", "000726060047", "000726060046")) {
                tripId = expect(201, sA.post(PICKUPS,
                        Map.of("waybillNo", wb, "expectedAuthorizationVersion", "0"),
                        csrfA, "lr-conc-pick-" + wb)).path("tripId").asText();
            }
            final String activeTripId = tripId;
            var before = loadReturnCounts();

            // 1. Concurrent same-key load-returns on 000726060041.
            var start1 = new CountDownLatch(1);
            var c1a = pool.submit(() -> {
                start1.await();
                return sA.post(loadReturnPath(activeTripId), Map.of("waybillNo", "000726060041"), csrfA, "lr-same-key");
            });
            var c1b = pool.submit(() -> {
                start1.await();
                return sB.post(loadReturnPath(activeTripId), Map.of("waybillNo", "000726060041"), csrfB, "lr-same-key");
            });
            start1.countDown();
            var r1a = expect(200, c1a.get(20, TimeUnit.SECONDS));
            var r1b = expect(200, c1b.get(20, TimeUnit.SECONDS));
            assertEquals(r1a, r1b);
            assertEquals("LOAD_RETURNED", r1a.path("status").asText());
            assertEquals(6, r1a.path("pickedUpCount").asInt());
            assertLoadReturnDelta(before, 1, 1);

            // 2. Concurrent different-key load-returns on 000726060042.
            var start2 = new CountDownLatch(1);
            var c2a = pool.submit(() -> {
                start2.await();
                return sA.post(loadReturnPath(activeTripId), Map.of("waybillNo", "000726060042"), csrfA, "lr-diff-a");
            });
            var c2b = pool.submit(() -> {
                start2.await();
                return sB.post(loadReturnPath(activeTripId), Map.of("waybillNo", "000726060042"), csrfB, "lr-diff-b");
            });
            start2.countDown();
            var r2a = expect(200, c2a.get(20, TimeUnit.SECONDS));
            var r2b = expect(200, c2b.get(20, TimeUnit.SECONDS));
            assertEquals(List.of("ALREADY_LOAD_RETURNED", "LOAD_RETURNED"),
                    List.of(r2a.path("status").asText(), r2b.path("status").asText()).stream().sorted().toList());
            assertEquals(r2a.path("closedEventId"), r2b.path("closedEventId"));
            assertEquals(5, r2a.path("pickedUpCount").asInt());
            assertEquals(5, r2b.path("pickedUpCount").asInt());
            assertLoadReturnDelta(before, 2, 2);

            // 3. Concurrent load-returns of two DIFFERENT parcels (000726060043 & 000726060044) serialize cleanly on trip lock.
            var start3 = new CountDownLatch(1);
            var c3a = pool.submit(() -> {
                start3.await();
                return sA.post(loadReturnPath(activeTripId), Map.of("waybillNo", "000726060043"), csrfA, "lr-par-43");
            });
            var c3b = pool.submit(() -> {
                start3.await();
                return sB.post(loadReturnPath(activeTripId), Map.of("waybillNo", "000726060044"), csrfB, "lr-par-44");
            });
            start3.countDown();
            var r3a = expect(200, c3a.get(20, TimeUnit.SECONDS));
            var r3b = expect(200, c3b.get(20, TimeUnit.SECONDS));
            assertEquals("LOAD_RETURNED", r3a.path("status").asText());
            assertEquals("LOAD_RETURNED", r3b.path("status").asText());
            assertEquals(List.of(3, 4),
                    List.of(r3a.path("pickedUpCount").asInt(), r3b.path("pickedUpCount").asInt()).stream().sorted().toList());
            assertLoadReturnDelta(before, 4, 4);

            // 4. Concurrent load-return + pickup on SAME parcel (000726060045) — identical lock order prevents deadlocks.
            var start4 = new CountDownLatch(1);
            var c4ret = pool.submit(() -> {
                start4.await();
                return sA.post(loadReturnPath(activeTripId), Map.of("waybillNo", "000726060045"), csrfA, "lr-race-ret-45");
            });
            var c4pick = pool.submit(() -> {
                start4.await();
                return sB.post(PICKUPS, Map.of("waybillNo", "000726060045", "expectedAuthorizationVersion", "0"),
                        csrfB, "lr-race-pick-45");
            });
            start4.countDown();
            var r4ret = expect(200, c4ret.get(20, TimeUnit.SECONDS));
            var r4pickRes = c4pick.get(20, TimeUnit.SECONDS);
            assertEquals("LOAD_RETURNED", r4ret.path("status").asText());
            // Either pickup ran first (200 ALREADY_PICKED_UP) or ran after load-return (409 AUTHORIZATION_VERSION_CONFLICT).
            assertTrue(r4pickRes.statusCode() == 200 || r4pickRes.statusCode() == 409,
                    "Unexpected pickup status during race: " + r4pickRes.statusCode());
            assertLoadReturnDelta(before, 5, 5);

            // 4b. Concurrent load-return + pickup WITHOUT expectedAuthorizationVersion on SAME parcel (000726060047):
            // must NEVER re-pick into activeTripId regardless of lock commit order.
            var start4b = new CountDownLatch(1);
            var c4bret = pool.submit(() -> {
                start4b.await();
                return sA.post(loadReturnPath(activeTripId), Map.of("waybillNo", "000726060047"), csrfA, "lr-race-ret-47");
            });
            var c4bpick = pool.submit(() -> {
                start4b.await();
                return sB.post(PICKUPS, Map.of("waybillNo", "000726060047"), csrfB, "lr-race-pick-47");
            });
            start4b.countDown();
            var r4bret = expect(200, c4bret.get(20, TimeUnit.SECONDS));
            var r4bpickRes = c4bpick.get(20, TimeUnit.SECONDS);
            assertEquals("LOAD_RETURNED", r4bret.path("status").asText());
            if (r4bpickRes.statusCode() == 200) {
                assertEquals("ALREADY_PICKED_UP", expect(200, r4bpickRes).path("status").asText());
            } else {
                assertEquals("TRIP_LOAD_RETURNED_PARCEL_CONFLICT", expect(409, r4bpickRes).path("code").asText());
            }
            assertEquals("IN_STATION", jdbc.sql("SELECT stage FROM parcel WHERE waybill_no = '000726060047'").query(String.class).single());
            assertEquals(1L, countParcelEvents("000726060047", "COURIER_PICKED_UP"));
            assertLoadReturnDelta(before, 6, 6);

            // 5. Business day crosses Beijing midnight while waiting on delivery_trip lock: return still succeeds, auth NOT resurrected.
            long parcel46 = jdbc.sql("SELECT id FROM parcel WHERE waybill_no = '000726060046'").query(Long.class).single();
            LocalDateTime beforeMidnight = BeijingTime.today().atTime(23, 59, 59);
            BeijingTime.useFixedClock(beforeMidnight);
            try {
                lockConn.setAutoCommit(false);
                try (var lockTrip = lockConn.prepareStatement("SELECT id FROM delivery_trip WHERE id = ? FOR UPDATE")) {
                    lockTrip.setLong(1, Long.parseLong(activeTripId));
                    try (var rs = lockTrip.executeQuery()) {
                        assertTrue(rs.next());
                    }
                }
                var ret46Future = pool.submit(() -> sA.post(loadReturnPath(activeTripId),
                        Map.of("waybillNo", "000726060046"), csrfA, "lr-expire-wait-46"));
                long deadlineMs = System.currentTimeMillis() + 5000;
                while (System.currentTimeMillis() < deadlineMs) {
                    try (Connection probe = dataSource.getConnection()) {
                        probe.setAutoCommit(false);
                        try (var ps = probe.prepareStatement("SELECT id FROM parcel WHERE id = ? FOR UPDATE NOWAIT")) {
                            ps.setLong(1, parcel46);
                            try (var rs = ps.executeQuery()) {
                                rs.next();
                            }
                        } finally {
                            probe.rollback();
                        }
                    } catch (java.sql.SQLException locked) {
                        break;
                    }
                    Thread.sleep(25);
                }
                BeijingTime.useFixedClock(beforeMidnight.plusSeconds(2));
                lockConn.commit();

                var r46 = expect(200, ret46Future.get(15, TimeUnit.SECONDS));
                assertEquals("LOAD_RETURNED", r46.path("status").asText());
                assertFalse(r46.path("authorizationRestored").asBoolean());
                assertEquals("USED", r46.path("authorizationStatus").asText());
                assertEquals(0, r46.path("pickedUpCount").asInt());
                assertLoadReturnDelta(before, 7, 7);
            } finally {
                BeijingTime.resetClock();
            }
        } finally {
            closeOpenTrips();
        }
    }

    @Test
    void rollsBackEntireLoadReturnTransactionWhenAnyWriteFails() throws Exception {
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, List.of(
                Map.of("waybillNo", "000726060051", "street", "江岸回库街", "community", "回库东区小区")
        ));
        long parcelId = jdbc.sql("SELECT id FROM parcel WHERE waybill_no = '000726060051'").query(Long.class).single();

        try (var chen = login(port, "lr-chen-acc")) {
            var csrf = chen.csrf();
            String tripId = expect(201, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726060051", "expectedAuthorizationVersion", "0"),
                    csrf, "lr-rb-pick-51")).path("tripId").asText();
            var before = loadReturnCounts();
            var constraints = List.of(
                    new String[]{"parcel_event", "event_type <> 'COURIER_LOAD_RETURNED' OR parcel_id <> " + parcelId},
                    new String[]{"custody_handover", "from_kind <> 'WORKER'"},
                    new String[]{"trip_parcel", "outcome IS NULL OR outcome <> 'LOAD_RETURNED' OR parcel_id <> " + parcelId}
            );
            for (var spec : constraints) {
                jdbc.sql("ALTER TABLE " + spec[0] + " ADD CONSTRAINT test_fail_lr CHECK (" + spec[1] + ")").update();
                try {
                    expect(500, chen.post(loadReturnPath(tripId),
                            Map.of("waybillNo", "000726060051"), csrf, "lr-rollback-51"));
                    expect(404, chen.get(LOAD_RETURN_OP + "lr-rollback-51"));
                    assertLoadReturnDelta(before, 0, 0);
                    assertEquals("OUT_FOR_DELIVERY", jdbc.sql("SELECT stage FROM parcel WHERE id = :id").param("id", parcelId).query(String.class).single());
                    assertEquals("WORKER", jdbc.sql("SELECT holder_kind FROM parcel WHERE id = :id").param("id", parcelId).query(String.class).single());
                    assertEquals("USED", jdbc.sql("SELECT status FROM parcel_authorization WHERE parcel_id = :id").param("id", parcelId).query(String.class).single());
                    assertEquals(1L, jdbc.sql("SELECT COUNT(*) FROM trip_parcel WHERE active_parcel_id = :id").param("id", parcelId).query(Long.class).single());
                } finally {
                    jdbc.sql("ALTER TABLE " + spec[0] + " DROP CHECK test_fail_lr").update();
                }
            }

            // Retry with same key succeeds once fault clears.
            var ok = expect(200, chen.post(loadReturnPath(tripId),
                    Map.of("waybillNo", "000726060051"), csrf, "lr-rollback-51"));
            assertEquals("LOAD_RETURNED", ok.path("status").asText());
            assertEquals(0, ok.path("pickedUpCount").asInt());
            assertLoadReturnDelta(before, 1, 1);
            assertNotNull(expect(200, chen.get(LOAD_RETURN_OP + "lr-rollback-51")).path("result"));
        } finally {
            closeOpenTrips();
        }
    }

    private static String loadReturnPath(String tripId) {
        return "/staff/delivery-trips/" + tripId + "/load-returns";
    }

    private JsonNode releaseParcels(String networkCode, String dispatcherName, String operatorName,
                                    String shiftId, List<Map<String, String>> parcels) throws Exception {
        int id = seq.getAndIncrement();
        try (var dispatcher = login(port, dispatcherName); var operator = login(port, operatorName)) {
            String batchId = expect(201, dispatcher.post(BATCHES, Map.of(
                    "targetNetworkCode", networkCode,
                    "sourceBatchNo", "LR-TEST-" + id,
                    "parcels", parcels), dispatcher.csrf())).path("id").asText();
            for (var parcel : parcels) {
                String waybill = parcel.get("waybillNo");
                expect(201, operator.post(BATCHES + "/" + batchId + "/receipts",
                        Map.of("waybillNo", waybill), operator.csrf(), "lr-in-" + id + "-" + waybill));
                DraftPlanHttpTests.confirmHome(jdbc, waybill);
            }
            var now = BeijingTime.fromDatabase(BeijingTime.now()).toString();
            var plan = expect(201, dispatcher.post(PLANS,
                    Map.of("batchId", batchId, "shiftId", shiftId, "at", now), dispatcher.csrf()));
            var selections = new java.util.ArrayList<Map<String, String>>();
            for (var group : plan.path("groups")) {
                for (var item : group.path("items")) {
                    if (!item.path("proposedWorkerId").isNull()) {
                        selections.add(Map.of(
                                "parcelId", item.path("parcelId").asText(),
                                "expectedParcelVersion", item.path("parcelVersion").asText()));
                    }
                }
            }
            return expect(200, dispatcher.post(PLANS + "/" + plan.path("id").asText() + "/releases",
                    Map.of("expectedVersion", "0", "items", selections), dispatcher.csrf(), "lr-rel-" + id));
        }
    }

    private void closeOpenTrips() {
        jdbc.sql("UPDATE delivery_trip SET status = 'CLOSED', closed_at = :now WHERE status = 'OPEN'")
                .param("now", BeijingTime.now()).update();
        jdbc.sql("UPDATE parcel_authorization SET status = 'REVOKED' WHERE status = 'ACTIVE'").update();
    }

    private List<Long> loadReturnCounts() {
        return List.of(
                jdbc.sql("SELECT COUNT(*) FROM parcel_event WHERE event_type = 'COURIER_LOAD_RETURNED'").query(Long.class).single(),
                jdbc.sql("SELECT COUNT(*) FROM custody_handover WHERE from_kind = 'WORKER' AND to_kind = 'NETWORK'").query(Long.class).single()
        );
    }

    private void assertLoadReturnDelta(List<Long> before, long events, long handovers) {
        assertEquals(List.of(before.get(0) + events, before.get(1) + handovers), loadReturnCounts());
    }

    private long count(String table) {
        return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Long.class).single();
    }

    private long countParcelEvents(String waybillNo, String eventType) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM parcel_event e JOIN parcel p ON p.id = e.parcel_id
                WHERE p.waybill_no = :waybill AND e.event_type = :type
                """).param("waybill", waybillNo).param("type", eventType).query(Long.class).single();
    }

    private List<Map<String, Object>> parcelCustodySnapshot(String likePattern) {
        return jdbc.sql("""
                SELECT p.waybill_no, p.stage, p.holder_kind, p.holder_unit_id, p.holder_worker_id, p.version,
                       a.status, a.version AS auth_version
                FROM parcel p LEFT JOIN parcel_authorization a ON a.parcel_id = p.id
                WHERE p.waybill_no LIKE :pattern ORDER BY p.waybill_no
                """).param("pattern", likePattern).query().listOfRows();
    }

    private void waitForParcelLockedBefore(long parcelId, LocalDateTime deadline) throws Exception {
        while (BeijingTime.now().isBefore(deadline.minus(Duration.ofMillis(100)))) {
            try (Connection probe = dataSource.getConnection()) {
                probe.setAutoCommit(false);
                try (var ps = probe.prepareStatement("SELECT id FROM parcel WHERE id = ? FOR UPDATE NOWAIT")) {
                    ps.setLong(1, parcelId);
                    try (var rs = ps.executeQuery()) {
                        rs.next();
                    }
                } finally {
                    probe.rollback();
                }
            } catch (java.sql.SQLException locked) {
                if (locked.getErrorCode() == 3572) {
                    return;
                }
                throw locked;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Load-return transaction did not acquire parcel lock before expiry window");
    }

    private static void sleepUntilPast(LocalDateTime target) throws InterruptedException {
        while (!BeijingTime.now().isAfter(target.plus(Duration.ofMillis(100)))) {
            Thread.sleep(30);
        }
    }

    private String createActiveShift(String unitCode, String shiftCode, List<String> workerNos) {
        var now = BeijingTime.now();
        jdbc.sql("""
                INSERT INTO duty_shift (unit_id, service_date, code, starts_at, ends_at)
                SELECT id, :day, :code, :start, :end FROM org_unit WHERE code = :unit
                """).param("day", now.toLocalDate()).param("code", shiftCode)
                .param("start", now.minusHours(1)).param("end", now.plusHours(4)).param("unit", unitCode).update();
        String shiftId = jdbc.sql("""
                SELECT CAST(s.id AS CHAR) FROM duty_shift s JOIN org_unit u ON u.id = s.unit_id
                WHERE u.code = :unit AND s.code = :code
                """).param("unit", unitCode).param("code", shiftCode).query(String.class).single();
        for (String workerNo : workerNos) {
            jdbc.sql("""
                    INSERT INTO shift_member (shift_id, worker_id, duty_status)
                    SELECT :shift, w.id, 'ON_DUTY'
                    FROM worker_profile w JOIN org_unit u ON u.id = w.unit_id
                    WHERE u.code = :unit AND w.worker_no = :worker
                    """).param("shift", shiftId).param("unit", unitCode).param("worker", workerNo).update();
        }
        return shiftId;
    }

    private void addCourierAccount(String loginName, String unitCode, String workerNo) {
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, worker_id, login_name, password_hash, role_code, must_change_password)
                SELECT u.id, w.id, :login, a.password_hash, 'NETWORK_COURIER', FALSE
                FROM org_unit u
                JOIN worker_profile w ON w.unit_id = u.id AND w.worker_no = :worker
                CROSS JOIN employee_account a
                WHERE u.code = :unit AND a.login_name = 'operator-xu'
                """).param("login", loginName).param("worker", workerNo).param("unit", unitCode).update();
    }

    private void addOperatorAccount(String loginName, String unitCode) {
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, login_name, password_hash, role_code, must_change_password)
                SELECT u.id, :login, a.password_hash, 'NETWORK_OPERATOR', FALSE
                FROM org_unit u CROSS JOIN employee_account a
                WHERE u.code = :unit AND a.login_name = 'operator-xu'
                """).param("login", loginName).param("unit", unitCode).update();
    }

    private void addNonCourierWorkerAccount(String loginName, String unitCode, String workerNo,
                                            String workerKind, String roleCode, String displayName) {
        jdbc.sql("""
                INSERT INTO worker_profile (unit_id, worker_no, kind, display_name)
                SELECT id, :worker, :kind, :name FROM org_unit WHERE code = :unit
                """).param("worker", workerNo).param("kind", workerKind).param("name", displayName)
                .param("unit", unitCode).update();
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, worker_id, login_name, password_hash, role_code, must_change_password)
                SELECT u.id, w.id, :login, a.password_hash, :role, FALSE
                FROM org_unit u
                JOIN worker_profile w ON w.unit_id = u.id AND w.worker_no = :worker
                CROSS JOIN employee_account a
                WHERE u.code = :unit AND a.login_name = 'operator-xu'
                """).param("login", loginName).param("worker", workerNo).param("role", roleCode)
                .param("unit", unitCode).update();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TimeoutConfiguration {
        @Bean
        HoldLoadReturnResponse holdLoadReturnResponse() {
            return new HoldLoadReturnResponse();
        }
    }

    static class HoldLoadReturnResponse extends OncePerRequestFilter {
        static final String KEY = "courier-lr-timeout-original";
        volatile CountDownLatch committed = new CountDownLatch(1);
        volatile CountDownLatch release = new CountDownLatch(1);
        private final AtomicBoolean held = new AtomicBoolean();

        void reset() {
            committed = new CountDownLatch(1);
            release = new CountDownLatch(1);
            held.set(false);
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            if (!KEY.equals(request.getHeader("Idempotency-Key")) || !held.compareAndSet(false, true)) {
                chain.doFilter(request, response);
                return;
            }
            var buffered = new ContentCachingResponseWrapper(response);
            chain.doFilter(request, buffered);
            committed.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new ServletException(failure);
            }
            buffered.copyBodyToResponse();
        }
    }
}
