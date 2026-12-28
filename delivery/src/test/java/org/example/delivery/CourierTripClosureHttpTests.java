package org.example.delivery;

import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.sql.Connection;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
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

@Import({TestcontainersConfiguration.class, CourierTripClosureHttpTests.TimeoutConfiguration.class})
@ActiveProfiles("identity-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"delivery.demo.temporary-password=Demo-Temporary-001"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CourierTripClosureHttpTests {
    private static final String PICKUP_ITEMS = "/staff/me/pickup-items";
    private static final String CURRENT_TRIP = "/staff/me/delivery-trips/current";
    private static final String PICKUPS = "/staff/me/pickups";
    private static final String TRIP_CLOSURE_OP = "/operations/COURIER_TRIP_CLOSURE/";
    private static final String PLANS = "/staff/delivery-plans";

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired DataSource dataSource;
    @Autowired HoldClosureResponse timeout;
    @Autowired org.example.delivery.messaging.MqDedupStore messageConsumer;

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
                String community = "EAST".equals(area.path("code").asText()) ? "关趟东区小区" : "关趟西区小区";
                expect(201, dispatcher.post("/staff/area-rules",
                        Map.of("street", "江岸关趟街", "community", community, "areaId", area.path("id").asText()),
                        dispatcher.csrf()));
            }
            var otherArea = expect(200, foreign.get("/staff/areas")).path("items").get(0).path("id").asText();
            expect(201, foreign.post("/staff/area-rules",
                    Map.of("street", "外站关趟街", "community", "外站关趟小区", "areaId", otherArea),
                    foreign.csrf()));
        }

        addCourierAccount("tc-chen-acc", "JIANGAN-DEMO", "courier-chen");
        addCourierAccount("tc-liu-acc", "JIANGAN-DEMO", "courier-liu");
        addCourierAccount("tc-wang-acc", "OTHER-DEMO", "courier-wang");
        addOperatorAccount("tc-operator-other", "OTHER-DEMO");
        addNonCourierWorkerAccount("tc-driver-jiangan", "JIANGAN-DEMO", "tc-driver-01", "TRANSFER_DRIVER",
                "NETWORK_TRANSFER_DRIVER", "关趟张司机");

        jianganShiftId = createActiveShift("JIANGAN-DEMO", "TC-NOW", List.of("courier-chen", "courier-liu"));
        otherShiftId = createActiveShift("OTHER-DEMO", "TC-OTHER-NOW", List.of("courier-wang"));
    }

    @Test
    void deliversAndReceivesFailedParcelsThroughSeparateCustodyTransitions() throws Exception {
        String deliveredWaybill = "000726070091";
        String failedWaybill = "000726070092";
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, List.of(
                Map.of("waybillNo", deliveredWaybill, "street", "江岸关趟街", "community", "关趟东区小区"),
                Map.of("waybillNo", failedWaybill, "street", "江岸关趟街", "community", "关趟东区小区")));
        try (var chen = login(port, "tc-chen-acc"); var liu = login(port, "tc-liu-acc");
             var foreign = login(port, "tc-wang-acc"); var operator = login(port, "operator-xu");
             var foreignOperator = login(port, "tc-operator-other"); var dispatcher = login(port, "dispatcher-zhou")) {
            var successPickup = expect(201, chen.post(PICKUPS, Map.of("waybillNo", deliveredWaybill),
                    chen.csrf(), "result-pick-success"));
            var failedPickup = expect(201, chen.post(PICKUPS, Map.of("waybillNo", failedWaybill),
                    chen.csrf(), "result-pick-failure"));
            String tripId = successPickup.path("tripId").asText();
            String success = "/staff/parcels/" + successPickup.path("parcelId").asText();
            String failed = "/staff/parcels/" + failedPickup.path("parcelId").asText();
            var reason = Map.of("reasonCode", "ACCESS_BLOCKED");
            for (var unauthorized : List.of(operator, dispatcher)) {
                var csrf = unauthorized.csrf();
                expect(403, unauthorized.post(success + "/delivery-results", Map.of(), csrf, "role-delivery"));
                expect(403, unauthorized.post(failed + "/delivery-attempts", reason, csrf, "role-attempt"));
            }
            for (var unauthorized : List.of(chen, dispatcher)) {
                var csrf = unauthorized.csrf();
                expect(403, unauthorized.post(failed + "/station-returns", Map.of(), csrf, "role-return"));
                expect(403, unauthorized.post("/staff/station-returns", Map.of("waybillNo", failedWaybill),
                        csrf, "role-scan-return"));
            }
            expect(400, chen.post(failed + "/delivery-attempts", Map.of("reasonCode", "INVALID_REASON"),
                    chen.csrf(), "invalid-reason"));
            expect(400, chen.post(failed + "/delivery-attempts", reason, chen.csrf()));
            expect(400, chen.post(success + "/delivery-results", Map.of(), chen.csrf()));
            expect(404, liu.post(success + "/delivery-results", Map.of(), liu.csrf(), "other-worker"));
            expect(404, foreign.post(success + "/delivery-results", Map.of(), foreign.csrf(), "other-network"));
            expect(409, operator.post(failed + "/station-returns", Map.of(), operator.csrf(), "too-early"));
            String expectedAddress = expect(200, chen.get(CURRENT_TRIP)).path("trip").path("items").valueStream()
                    .filter(item -> deliveredWaybill.equals(item.path("waybillNo").asText()))
                    .findFirst().orElseThrow().path("homeAddress").asText();
            assertFalse(expectedAddress.isBlank());
            var delivered = expect(200, chen.post(success + "/delivery-results", Map.of("signType", "FAMILY"),
                    chen.csrf(), "result-success"));
            assertEquals("FAMILY", delivered.path("signType").asText());
            assertEquals("RECIPIENT", delivered.path("holderKind").asText());
            assertTrue(delivered.path("occurredAt").asText().endsWith("+08:00"));
            assertEquals(delivered, expect(200, chen.post(success + "/delivery-results", Map.of("signType", "FAMILY"),
                    chen.csrf(), "result-success")));
            long outboxId = jdbc.sql("""
                    SELECT id FROM outbox_event WHERE parcel_id=:parcel AND event_type='PARCEL_DELIVERED'
                    """).param("parcel", successPickup.path("parcelId").asLong()).query(Long.class).single();
            var message = new org.example.delivery.messaging.OutboxMessage(outboxId, Long.parseLong(delivered.path("originUnitId").asText()),
                    successPickup.path("parcelId").asLong(), deliveredWaybill, "PARCEL_DELIVERED",
                    "fulfillment-events", deliveredWaybill, "{}");
            assertEquals(org.example.delivery.messaging.RocketMqTransport.Result.DONE, messageConsumer.consume(message));
            assertEquals(org.example.delivery.messaging.RocketMqTransport.Result.DONE, messageConsumer.consume(message));
            var manualFee = expect(200, dispatcher.post("/staff/settlement/accrue",
                    Map.of("waybillNo", deliveredWaybill), dispatcher.csrf(), "settlement-after-sign"));
            assertEquals("1.50", manualFee.path("amount").asText());
            assertEquals(1, jdbc.sql("""
                    SELECT COUNT(*) FROM settlement_ledger WHERE parcel_id=:parcel AND biz_type='DELIVERY_FEE'
                    """).param("parcel", successPickup.path("parcelId").asLong()).query(Integer.class).single());
            assertEquals("IDEMPOTENCY_KEY_REUSED", expect(409, chen.post(success + "/delivery-results",
                    Map.of("signType", "GUARD"), chen.csrf(), "result-success")).path("code").asText());
            assertEquals("FAMILY", jdbc.sql("""
                    SELECT JSON_UNQUOTE(JSON_EXTRACT(e.details, '$.signType')) FROM parcel_event e
                    JOIN delivery_result r ON r.event_id=e.id WHERE r.parcel_id=:parcel
                    """).param("parcel", successPickup.path("parcelId").asLong()).query(String.class).single());

            jdbc.sql("""
                    SELECT kind, destination_snapshot, completed_at, sign_type FROM delivery_result WHERE parcel_id = :parcel
                    """).param("parcel", successPickup.path("parcelId").asLong()).query((row, index) -> {
                assertEquals("DELIVERED_TO_RECIPIENT", row.getString("kind"));
                assertEquals("FAMILY", row.getString("sign_type"));
                assertEquals(expectedAddress, row.getString("destination_snapshot"));
                assertEquals(OffsetDateTime.parse(delivered.path("occurredAt").asText()).toLocalDateTime(),
                        row.getObject("completed_at", LocalDateTime.class));
                return true;
            }).single();
            jdbc.sql("""
                    ALTER TABLE operation_receipt ADD CONSTRAINT test_fail_delivery_receipt
                    CHECK (operation_key <> 'result-failure' OR result IS NULL)
                    """).update();
            try {
                expect(500, chen.post(failed + "/delivery-attempts", reason, chen.csrf(), "result-failure"));
                assertEquals(0, jdbc.sql("""
                        SELECT COUNT(*) FROM parcel_event WHERE parcel_id = :parcel AND event_type = 'DELIVERY_FAILED'
                        """).param("parcel", failedPickup.path("parcelId").asLong()).query(Integer.class).single());
                assertEquals("OUT_FOR_DELIVERY", jdbc.sql("SELECT stage FROM parcel WHERE id = :parcel")
                        .param("parcel", failedPickup.path("parcelId").asLong()).query(String.class).single());
            } finally {
                jdbc.sql("ALTER TABLE operation_receipt DROP CHECK test_fail_delivery_receipt").update();
            }
            var failure = expect(200, chen.post(failed + "/delivery-attempts", reason,
                    chen.csrf(), "result-failure"));
            assertEquals("WORKER", failure.path("holderKind").asText());
            assertEquals("PENDING_STATION_RETURN", failure.path("parcelStage").asText());
            assertEquals(failure, expect(200, chen.post(failed + "/delivery-attempts", reason,
                    chen.csrf(), "result-failure")));
            var current = expect(200, chen.get(CURRENT_TRIP)).path("trip");
            assertEquals("PENDING_STATION_RETURN", current.path("items").get(0).path("stage").asText());
            assertEquals(1, current.path("items").get(0).path("attemptCount").asInt());
            assertEquals("DELIVERED_TO_RECIPIENT", current.path("processedItems").get(0).path("outcome").asText());
            var mismatch = expect(409, chen.post(failed + "/delivery-attempts",
                    Map.of("reasonCode", "RECIPIENT_UNREACHABLE"), chen.csrf(), "result-failure"));
            assertEquals("IDEMPOTENCY_KEY_REUSED", mismatch.path("code").asText());
            var blocked = expect(409, chen.post(closurePath(tripId), Map.of("expectedVersion", "0"),
                    chen.csrf(), "result-blocked"));
            assertEquals(failedWaybill, blocked.path("conflicts").get(0).path("waybillNo").asText());
            expect(409, chen.post(loadReturnPath(tripId), Map.of("waybillNo", failedWaybill),
                    chen.csrf(), "result-load-return"));
            expect(404, foreignOperator.post(failed + "/station-returns", Map.of(),
                    foreignOperator.csrf(), "other-station-return"));
            expect(400, operator.post(failed + "/station-returns", Map.of(), operator.csrf()));
            expect(400, operator.post("/staff/station-returns", Map.of("waybillNo", failedWaybill), operator.csrf()));

            var returned = expect(200, operator.post("/staff/station-returns", Map.of("waybillNo", failedWaybill),
                    operator.csrf(), "result-return"));
            assertEquals("NETWORK", returned.path("holderKind").asText());
            assertEquals(returned, expect(200, operator.post(failed + "/station-returns", Map.of(),
                    operator.csrf(), "result-return")));
            expect(409, operator.post(failed + "/station-returns", Map.of(), operator.csrf(), "result-return-new"));
            expect(200, chen.post(closurePath(tripId), Map.of("expectedVersion", "0"),
                    chen.csrf(), "result-closed"));
            assertEquals(failure, expect(200, chen.post(failed + "/delivery-attempts", reason,
                    chen.csrf(), "result-failure")));

            for (var entry : Map.of(delivered, "RECIPIENT", returned, "NETWORK").entrySet()) {
                assertEquals(1, jdbc.sql("""
                        SELECT COUNT(*) FROM custody_handover c JOIN parcel_event e ON e.id = c.event_id
                        JOIN trip_parcel tp ON tp.closed_event_id = e.id JOIN parcel p ON p.id = e.parcel_id
                        WHERE e.parcel_id = :parcel AND e.event_type = :event
                          AND c.from_kind = 'WORKER' AND c.to_kind = :holder AND p.holder_kind = :holder
                        """).param("parcel", entry.getKey().path("parcelId").asLong())
                        .param("event", entry.getKey().path("eventType").asText()).param("holder", entry.getValue())
                        .query(Integer.class).single());
            }
            assertEquals("ACCESS_BLOCKED", jdbc.sql("SELECT reason_code FROM delivery_attempt WHERE parcel_id = :parcel")
                    .param("parcel", failedPickup.path("parcelId").asLong()).query(String.class).single());
        } finally {
            closeOpenTrips();
        }
    }

    @Test
    void stationReturnAndResultReplayCommitInBothOrders() throws Exception {
        var waybills = List.of("000726070093", "000726070094");
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, waybills.stream()
                .map(waybill -> Map.of("waybillNo", waybill, "street", "江岸关趟街", "community", "关趟东区小区"))
                .toList());
        try (var chen = login(port, "tc-chen-acc"); var operator = login(port, "operator-xu");
             var pool = Executors.newSingleThreadExecutor()) {
            var courierCsrf = chen.csrf();
            var operatorCsrf = operator.csrf();
            var reason = Map.of("reasonCode", "RECIPIENT_UNREACHABLE");
            for (boolean returnFirst : List.of(false, true)) {
                String suffix = returnFirst ? "return-first" : "replay-first";
                var pickup = expect(201, chen.post(PICKUPS,
                        Map.of("waybillNo", waybills.get(returnFirst ? 1 : 0)), courierCsrf, "pick-" + suffix));
                long parcel = pickup.path("parcelId").asLong();
                String path = "/staff/parcels/" + parcel;
                String failureKey = "fail-" + suffix;
                String returnKey = "receive-" + suffix;
                String delayedKey = returnFirst ? failureKey : returnKey;
                var original = expect(200, chen.post(path + "/delivery-attempts", reason, courierCsrf, failureKey));
                try (Connection gate = dataSource.getConnection()) {
                    if (returnFirst) {
                        gate.setAutoCommit(false);
                        try (var lock = gate.prepareStatement("""
                                SELECT id FROM operation_receipt
                                WHERE actor_type = 'EMPLOYEE' AND actor_id = (
                                    SELECT id FROM employee_account WHERE login_name = 'tc-chen-acc'
                                ) AND command = 'DELIVERY_FAILED' AND operation_key = ? FOR UPDATE
                                """)) {
                            lock.setString(1, failureKey);
                            try (var rows = lock.executeQuery()) {
                                assertTrue(rows.next());
                            }
                        }
                    } else {
                        holdReceiptKey(gate, "STATION_RETURN_RECEIVED", returnKey, "operator-xu");
                    }
                    var delayed = pool.submit(() -> returnFirst
                            ? chen.post(path + "/delivery-attempts", reason, courierCsrf, failureKey)
                            : operator.post(path + "/station-returns", Map.of(), operatorCsrf, returnKey));
                    try {
                        awaitReceiptInsert(delayedKey);
                        assertFalse(delayed.isDone());
                        if (returnFirst) {
                            expect(200, operator.post(path + "/station-returns", Map.of(), operatorCsrf, returnKey));
                        } else {
                            assertEquals(original, expect(200,
                                    chen.post(path + "/delivery-attempts", reason, courierCsrf, failureKey)));
                        }
                    } finally {
                        gate.rollback();
                    }
                    var response = expect(200, delayed.get(10, TimeUnit.SECONDS));
                    if (returnFirst) {
                        assertEquals(original, response);
                    } else {
                        assertEquals("STATION_RETURN_RECEIVED", response.path("eventType").asText());
                    }
                }
                expect(404, chen.post(path + "/delivery-results", Map.of(), courierCsrf, "new-result-" + suffix));
                assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM delivery_attempt WHERE parcel_id = :parcel")
                        .param("parcel", parcel).query(Integer.class).single());
                assertEquals(1, jdbc.sql("""
                        SELECT COUNT(*) FROM custody_handover c JOIN parcel_event e ON e.id = c.event_id
                        WHERE e.parcel_id = :parcel AND e.event_type = 'STATION_RETURN_RECEIVED'
                        """).param("parcel", parcel).query(Integer.class).single());
                expect(200, chen.post(closurePath(pickup.path("tripId").asText()), Map.of("expectedVersion", "0"),
                        courierCsrf, "close-" + suffix));
            }
        } finally {
            closeOpenTrips();
        }
    }

    @Test
    void competingNewDeliveryKeysSerializeOnTheParcelRow() throws Exception {
        var waybills = List.of("000726070096", "000726070097", "000726070098");
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, waybills.stream()
                .map(waybill -> Map.of("waybillNo", waybill, "street", "江岸关趟街", "community", "关趟东区小区"))
                .toList());
        try (var chen = login(port, "tc-chen-acc"); var operator = login(port, "operator-xu");
             var pool = Executors.newFixedThreadPool(2)) {
            var courierCsrf = chen.csrf();
            var operatorCsrf = operator.csrf();
            var reason = Map.of("reasonCode", "RECIPIENT_UNREACHABLE");
            record Race(String winnerAction, String loserAction, String event, int loserStatus,
                        int attempts, int results, int handovers) {}
            var races = List.of(
                    new Race("station-returns", "delivery-results", "STATION_RETURN_RECEIVED", 404, 1, 0, 1),
                    new Race("delivery-results", "delivery-attempts", "DELIVERED_TO_RECIPIENT", 404, 0, 1, 1),
                    new Race("delivery-attempts", "delivery-results", "DELIVERY_FAILED", 409, 1, 0, 0));
            for (int i = 0; i < races.size(); i++) {
                var race = races.get(i);
                String suffix = "-" + i;
                var pickup = expect(201, chen.post(PICKUPS, Map.of("waybillNo", waybills.get(i)),
                        courierCsrf, "race-pick" + suffix));
                long parcel = pickup.path("parcelId").asLong();
                String path = "/staff/parcels/" + parcel + "/";
                boolean stationWins = race.winnerAction().equals("station-returns");
                if (stationWins) {
                    expect(200, chen.post(path + "delivery-attempts", reason, courierCsrf, "race-setup" + suffix));
                }

                var winnerClient = stationWins ? operator : chen;
                var winnerCsrf = stationWins ? operatorCsrf : courierCsrf;
                Map<String, String> winnerBody = race.winnerAction().equals("delivery-attempts") ? reason : Map.of();
                Map<String, String> loserBody = race.loserAction().equals("delivery-attempts") ? reason : Map.of();
                try (Connection gate = dataSource.getConnection()) {
                    gate.setAutoCommit(false);
                    try (var lock = gate.prepareStatement("SELECT id FROM worker_profile WHERE id = ? FOR UPDATE")) {
                        lock.setLong(1, pickup.path("workerId").asLong());
                        try (var rows = lock.executeQuery()) {
                            assertTrue(rows.next());
                        }
                    }
                    var winner = pool.submit(() -> winnerClient.post(path + race.winnerAction(), winnerBody,
                            winnerCsrf, "race-winner" + suffix));
                    try {
                        // The first request has locked the parcel when it reaches the worker lock.
                        awaitRunningSql("SELECT id FROM worker_profile WHERE id = ", "FOR UPDATE");
                        var loser = pool.submit(() -> chen.post(path + race.loserAction(), loserBody,
                                courierCsrf, "race-loser" + suffix));
                        awaitRunningSql("FROM parcel WHERE id = " + parcel + " AND network_id = ", "FOR UPDATE");
                        assertFalse(winner.isDone());
                        assertFalse(loser.isDone());
                        gate.rollback();

                        var committed = expect(200, winner.get(10, TimeUnit.SECONDS));
                        assertEquals(race.event(), committed.path("eventType").asText());
                        expect(race.loserStatus(), loser.get(10, TimeUnit.SECONDS));
                    } finally {
                        gate.rollback();
                    }
                }

                assertEquals(race.attempts(), jdbc.sql("SELECT COUNT(*) FROM delivery_attempt WHERE parcel_id = :parcel")
                        .param("parcel", parcel).query(Integer.class).single());
                assertEquals(race.results(), jdbc.sql("SELECT COUNT(*) FROM delivery_result WHERE parcel_id = :parcel")
                        .param("parcel", parcel).query(Integer.class).single());
                assertEquals(race.handovers(), jdbc.sql("""
                        SELECT COUNT(*) FROM custody_handover c JOIN parcel_event e ON e.id = c.event_id
                        WHERE e.parcel_id = :parcel AND e.event_type IN ('STATION_RETURN_RECEIVED', 'DELIVERED_TO_RECIPIENT')
                        """).param("parcel", parcel).query(Integer.class).single());
                if (race.event().equals("DELIVERY_FAILED")) {
                    expect(200, operator.post(path + "station-returns", Map.of(), operatorCsrf, "race-receive" + suffix));
                }
                expect(200, chen.post(closurePath(pickup.path("tripId").asText()), Map.of("expectedVersion", "0"),
                        courierCsrf, "race-close" + suffix));
            }
        } finally {
            closeOpenTrips();
        }
    }

    @Test
    void blocksUnsettledParcelsWithConflictsClosesAfterLoadReturnAndRestoresCandidatesForNextTrip() throws Exception {
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, List.of(
                Map.of("waybillNo", "000726070001", "street", "江岸关趟街", "community", "关趟东区小区"),
                Map.of("waybillNo", "000726070002", "street", "江岸关趟街", "community", "关趟东区小区"),
                Map.of("waybillNo", "000726070003", "street", "江岸关趟街", "community", "关趟东区小区")
        ));

        try (var chen = login(port, "tc-chen-acc")) {
            var p1 = expect(201, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726070001", "expectedAuthorizationVersion", "0"),
                    chen.csrf(), "tc-pick-0001"));
            var p2 = expect(201, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726070002", "expectedAuthorizationVersion", "0"),
                    chen.csrf(), "tc-pick-0002"));
            String tripId = p1.path("tripId").asText();
            assertEquals(2, p2.path("pickedUpCount").asInt());

            // Attempting to close with 2 unsettled parcels returns 409 TRIP_UNSETTLED_PARCELS with both conflicts.
            var blocked = expect(409, chen.post(closurePath(tripId),
                    Map.of("expectedVersion", "0"), chen.csrf(), "tc-close-blocked-2"));
            assertEquals("TRIP_UNSETTLED_PARCELS", blocked.path("code").asText());
            assertEquals(2, blocked.path("conflicts").size());
            assertEquals(p1.path("parcelId").asText(), blocked.path("conflicts").get(0).path("parcelId").asText());
            assertEquals("000726070001", blocked.path("conflicts").get(0).path("waybillNo").asText());
            assertEquals("UNSETTLED_IN_TRIP", blocked.path("conflicts").get(0).path("reason").asText());
            assertEquals(p2.path("parcelId").asText(), blocked.path("conflicts").get(1).path("parcelId").asText());
            assertEquals("000726070002", blocked.path("conflicts").get(1).path("waybillNo").asText());
            assertEquals("UNSETTLED_IN_TRIP", blocked.path("conflicts").get(1).path("reason").asText());
            expect(404, chen.get(TRIP_CLOSURE_OP + "tc-close-blocked-2"));

            // Trip remains OPEN in DB with version 0 and active_worker_id set.
            var openRow = readTripRow(Long.parseLong(tripId));
            assertEquals("OPEN", openRow.get("status"));
            assertNull(openRow.get("closed_at"));
            assertEquals(0L, ((Number) openRow.get("version")).longValue());
            assertNotNull(openRow.get("active_worker_id"));

            // Load-return first parcel; second parcel still blocks closure.
            expect(200, chen.post(loadReturnPath(tripId),
                    Map.of("waybillNo", "000726070001"), chen.csrf(), "tc-lr-0001"));
            var blockedOne = expect(409, chen.post(closurePath(tripId),
                    Map.of("expectedVersion", "0"), chen.csrf(), "tc-close-blocked-1"));
            assertEquals("TRIP_UNSETTLED_PARCELS", blockedOne.path("code").asText());
            assertEquals(1, blockedOne.path("conflicts").size());
            assertEquals("000726070002", blockedOne.path("conflicts").get(0).path("waybillNo").asText());
            assertEquals("UNSETTLED_IN_TRIP", blockedOne.path("conflicts").get(0).path("reason").asText());

            // Load-return second parcel; now all parcels are settled, closure succeeds.
            expect(200, chen.post(loadReturnPath(tripId),
                    Map.of("waybillNo", "000726070002"), chen.csrf(), "tc-lr-0002"));
            assertEquals(0, expect(200, chen.get(CURRENT_TRIP)).path("trip").path("pickedUpCount").asInt());
            // While trip is still OPEN, load-returned parcels remain hidden from candidate list.
            assertEquals(List.of("000726070003"),
                    expect(200, chen.get(PICKUP_ITEMS)).path("items").findValues("waybillNo").stream()
                            .map(JsonNode::asText).toList());

            var closed = expect(200, chen.post(closurePath(tripId),
                    Map.of("expectedVersion", "0"), chen.csrf(), "tc-close-ok-1"));
            assertEquals("CLOSED", closed.path("status").asText());
            assertEquals(tripId, closed.path("tripId").asText());
            assertEquals(p1.path("originUnitId").asText(), closed.path("originUnitId").asText());
            assertEquals(p1.path("workerId").asText(), closed.path("workerId").asText());
            assertEquals(jianganShiftId, closed.path("shiftId").asText());
            assertEquals("1", closed.path("version").asText());
            assertEquals(2, closed.path("settledParcelCount").asInt());
            assertEquals(2, closed.path("loadReturnedCount").asInt());
            assertTrue(closed.path("closedAt").asText().endsWith("+08:00"));
            var closedAt = OffsetDateTime.parse(closed.path("closedAt").asText());
            assertEquals(ZoneOffset.ofHours(8), closedAt.getOffset());

            // Verify MySQL delivery_trip and operation_receipt state.
            var closedRow = readTripRow(Long.parseLong(tripId));
            assertEquals("CLOSED", closedRow.get("status"));
            assertEquals(closedAt.toLocalDateTime(), closedRow.get("closed_at"));
            assertEquals(1L, ((Number) closedRow.get("version")).longValue());
            assertNull(closedRow.get("active_worker_id"));

            var receipt = expect(200, chen.get(TRIP_CLOSURE_OP + "tc-close-ok-1"));
            assertEquals(200, receipt.path("status").asInt());
            assertEquals(closed, receipt.path("result"));

            // Current trip is now empty; previously load-returned parcels reappear in candidate list.
            assertTrue(expect(200, chen.get(CURRENT_TRIP)).path("trip").isNull());
            var pendingAfterClose = expect(200, chen.get(PICKUP_ITEMS));
            assertEquals(3, pendingAfterClose.path("total").asInt());
            assertEquals(List.of("000726070001", "000726070002", "000726070003"),
                    pendingAfterClose.path("items").findValues("waybillNo").stream()
                            .map(JsonNode::asText).toList());

            // Courier can open a new trip by picking up a restored parcel.
            var nextPickup = expect(201, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726070001", "expectedAuthorizationVersion", "2"),
                    chen.csrf(), "tc-repick-new-trip-0001"));
            assertTrue(nextPickup.path("tripCreated").asBoolean());
            assertNotEquals(tripId, nextPickup.path("tripId").asText());
            assertEquals(1, nextPickup.path("pickedUpCount").asInt());
        } finally {
            closeOpenTrips();
        }
    }

    @Test
    void validatesExpectedVersionInputsVersionConflictAndNumericExpectedVersion() throws Exception {
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, List.of(
                Map.of("waybillNo", "000726070011", "street", "江岸关趟街", "community", "关趟东区小区")
        ));

        try (var chen = login(port, "tc-chen-acc")) {
            var p1 = expect(201, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726070011", "expectedAuthorizationVersion", "0"),
                    chen.csrf(), "tc-val-pick-11"));
            String tripId = p1.path("tripId").asText();
            expect(200, chen.post(loadReturnPath(tripId),
                    Map.of("waybillNo", "000726070011"), chen.csrf(), "tc-val-lr-11"));

            // Missing Idempotency-Key -> 400 INVALID_REQUEST
            assertEquals("INVALID_REQUEST", expect(400, chen.post(closurePath(tripId),
                    Map.of("expectedVersion", "0"), chen.csrf(), null)).path("code").asText());
            // Invalid Idempotency-Key -> 400 INVALID_REQUEST
            assertEquals("INVALID_REQUEST", expect(400, chen.post(closurePath(tripId),
                    Map.of("expectedVersion", "0"), chen.csrf(), "bad key with spaces")).path("code").asText());
            // Invalid tripId -> 400 INVALID_REQUEST
            assertEquals("INVALID_REQUEST", expect(400, chen.post(closurePath("0"),
                    Map.of("expectedVersion", "0"), chen.csrf(), "tc-bad-id-0")).path("code").asText());

            // Missing or malformed expectedVersion -> 400 INVALID_REQUEST
            assertEquals("INVALID_REQUEST", expect(400, chen.post(closurePath(tripId),
                    Map.of(), chen.csrf(), "tc-val-missing")).path("code").asText());
            var nullBody = new HashMap<String, Object>();
            nullBody.put("expectedVersion", null);
            assertEquals("INVALID_REQUEST", expect(400, chen.post(closurePath(tripId),
                    nullBody, chen.csrf(), "tc-val-null")).path("code").asText());
            for (Object bad : List.of("", " ", "abc", "-1", "01", -1, 1.5, true, List.of("0"))) {
                assertEquals("INVALID_REQUEST", expect(400, chen.post(closurePath(tripId),
                        Map.of("expectedVersion", bad), chen.csrf(), "tc-val-bad-" + seq.getAndIncrement()))
                        .path("code").asText(), "Expected 400 for expectedVersion=" + bad);
            }

            // Version mismatch on open trip -> 409 VERSION_CONFLICT
            assertEquals("VERSION_CONFLICT", expect(409, chen.post(closurePath(tripId),
                    Map.of("expectedVersion", "1"), chen.csrf(), "tc-val-mismatch-str")).path("code").asText());
            assertEquals("VERSION_CONFLICT", expect(409, chen.post(closurePath(tripId),
                    Map.of("expectedVersion", 9), chen.csrf(), "tc-val-mismatch-num")).path("code").asText());
            expect(404, chen.get(TRIP_CLOSURE_OP + "tc-val-mismatch-str"));
            assertEquals("OPEN", readTripRow(Long.parseLong(tripId)).get("status"));

            // Numeric expectedVersion 0 succeeds -> 200 CLOSED
            var closed = expect(200, chen.post(closurePath(tripId),
                    Map.of("expectedVersion", 0), chen.csrf(), "tc-val-num-ok"));
            assertEquals("CLOSED", closed.path("status").asText());
            assertEquals("1", closed.path("version").asText());
        } finally {
            closeOpenTrips();
        }
    }

    @Test
    void enforcesRoleCsrfAndNonLeakingResourceOwnership() throws Exception {
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, List.of(
                Map.of("waybillNo", "000726070021", "street", "江岸关趟街", "community", "关趟东区小区")
        ));

        try (var anon = new AuthHttpClient(port);
             var chen = login(port, "tc-chen-acc");
             var liu = login(port, "tc-liu-acc");
             var wang = login(port, "tc-wang-acc");
             var dispatcher = login(port, "dispatcher-zhou");
             var operator = login(port, "operator-xu");
             var driver = login(port, "tc-driver-jiangan");
             var stationLeader = login(port, "station-leader-a")) {

            var p1 = expect(201, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726070021", "expectedAuthorizationVersion", "0"),
                    chen.csrf(), "tc-sec-pick-21"));
            String tripId = p1.path("tripId").asText();
            expect(200, chen.post(loadReturnPath(tripId),
                    Map.of("waybillNo", "000726070021"), chen.csrf(), "tc-sec-lr-21"));

            // Unauthenticated -> 401
            assertEquals("SESSION_REQUIRED", expect(401, anon.post(closurePath(tripId),
                    Map.of("expectedVersion", "0"), anon.csrf(), "tc-sec-anon")).path("code").asText());
            assertEquals("SESSION_REQUIRED", expect(401, anon.get(TRIP_CLOSURE_OP + "tc-sec-anon")).path("code").asText());

            // Missing CSRF -> 403 CSRF_INVALID
            assertEquals("CSRF_INVALID", expect(403, chen.post(closurePath(tripId),
                    Map.of("expectedVersion", "0"), null, "tc-sec-nocsrf")).path("code").asText());

            // Non-NETWORK_COURIER roles -> 403 FORBIDDEN on both closure & operation receipt query
            for (var nonCourier : List.of(dispatcher, operator, driver, stationLeader)) {
                assertEquals("FORBIDDEN", expect(403, nonCourier.post(closurePath(tripId),
                        Map.of("expectedVersion", "0"), nonCourier.csrf(), "tc-sec-role-" + seq.getAndIncrement()))
                        .path("code").asText());
                assertEquals("FORBIDDEN", expect(403, nonCourier.get(TRIP_CLOSURE_OP + "tc-sec-ok"))
                        .path("code").asText());
            }

            // Other courier (same unit), foreign courier (other unit), and non-existent trip -> uniform 404 RESOURCE_NOT_FOUND
            // Check BEFORE closure (OPEN trip, both matching & mismatched versions) so status/version never leak.
            assertEquals("RESOURCE_NOT_FOUND", expect(404, chen.post(closurePath("999999999"),
                    Map.of("expectedVersion", "0"), chen.csrf(), "tc-sec-missing")).path("code").asText());
            assertEquals("RESOURCE_NOT_FOUND", expect(404, liu.post(closurePath(tripId),
                    Map.of("expectedVersion", "0"), liu.csrf(), "tc-sec-liu-open")).path("code").asText());
            assertEquals("RESOURCE_NOT_FOUND", expect(404, liu.post(closurePath(tripId),
                    Map.of("expectedVersion", "99"), liu.csrf(), "tc-sec-liu-open-v99")).path("code").asText());
            assertEquals("RESOURCE_NOT_FOUND", expect(404, wang.post(closurePath(tripId),
                    Map.of("expectedVersion", "0"), wang.csrf(), "tc-sec-wang-open")).path("code").asText());

            try (var pool = Executors.newFixedThreadPool(2);
                 Connection tripLocker = dataSource.getConnection()) {
                tripLocker.setAutoCommit(false);
                try (var query = tripLocker.prepareStatement("SELECT id FROM delivery_trip WHERE id = ? FOR UPDATE")) {
                    query.setLong(1, Long.parseLong(tripId));
                    try (var rows = query.executeQuery()) {
                        assertTrue(rows.next());
                    }
                }
                var liuCsrf = liu.csrf();
                var wangCsrf = wang.csrf();
                var sameUnit = pool.submit(() -> liu.post(closurePath(tripId),
                        Map.of("expectedVersion", "0"), liuCsrf, "tc-sec-locked-liu"));
                var otherUnit = pool.submit(() -> wang.post(closurePath(tripId),
                        Map.of("expectedVersion", "0"), wangCsrf, "tc-sec-locked-wang"));
                try {
                    for (var response : List.of(sameUnit, otherUnit)) {
                        assertEquals("RESOURCE_NOT_FOUND",
                                expect(404, response.get(4, TimeUnit.SECONDS)).path("code").asText());
                    }
                } finally {
                    tripLocker.rollback();
                }
            }

            // Owner closes successfully.
            expect(200, chen.post(closurePath(tripId),
                    Map.of("expectedVersion", "0"), chen.csrf(), "tc-sec-ok"));

            // Check AFTER closure (CLOSED trip): other couriers still get uniform 404 RESOURCE_NOT_FOUND (no existence/status leak).
            assertEquals("RESOURCE_NOT_FOUND", expect(404, liu.post(closurePath(tripId),
                    Map.of("expectedVersion", "0"), liu.csrf(), "tc-sec-liu-closed")).path("code").asText());
            assertEquals("RESOURCE_NOT_FOUND", expect(404, wang.post(closurePath(tripId),
                    Map.of("expectedVersion", "1"), wang.csrf(), "tc-sec-wang-closed")).path("code").asText());

            // Other couriers cannot read Chen's committed receipt.
            assertEquals("OPERATION_NOT_FOUND", expect(404, liu.get(TRIP_CLOSURE_OP + "tc-sec-ok")).path("code").asText());
            assertEquals("OPERATION_NOT_FOUND", expect(404, wang.get(TRIP_CLOSURE_OP + "tc-sec-ok")).path("code").asText());
        } finally {
            closeOpenTrips();
        }
    }

    @Test
    void supportsTimeoutReceiptRecoveryIdempotentReplayKeyReuseRejectionAndAlreadyClosedNewKey() throws Exception {
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, List.of(
                Map.of("waybillNo", "000726070031", "street", "江岸关趟街", "community", "关趟东区小区")
        ));

        timeout.reset();
        try (var chen = login(port, "tc-chen-acc")) {
            var p1 = expect(201, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726070031", "expectedAuthorizationVersion", "0"),
                    chen.csrf(), "tc-idem-pick-31"));
            String tripId = p1.path("tripId").asText();
            expect(200, chen.post(loadReturnPath(tripId),
                    Map.of("waybillNo", "000726070031"), chen.csrf(), "tc-idem-lr-31"));

            // Simulate client timeout after server commits closure.
            var csrf = chen.csrf();
            assertThrows(HttpTimeoutException.class, () -> chen.post(closurePath(tripId),
                    Map.of("expectedVersion", "0"), csrf, HoldClosureResponse.KEY, Duration.ofMillis(350)));
            assertTrue(timeout.committed.await(5, TimeUnit.SECONDS));
            timeout.release.countDown();

            // Receipt query returns committed 200 result.
            var receipt = expect(200, chen.get(TRIP_CLOSURE_OP + HoldClosureResponse.KEY));
            assertEquals(200, receipt.path("status").asInt());
            var committedResult = receipt.path("result");
            assertEquals("CLOSED", committedResult.path("status").asText());
            assertEquals("1", committedResult.path("version").asText());

            // Same key + same tripId + same expectedVersion replays original 200 even though trip is now CLOSED!
            var replayed = expect(200, chen.post(closurePath(tripId),
                    Map.of("expectedVersion", "0"), chen.csrf(), HoldClosureResponse.KEY));
            assertEquals(committedResult, replayed);

            // Same key + different expectedVersion -> 409 IDEMPOTENCY_KEY_REUSED
            assertEquals("IDEMPOTENCY_KEY_REUSED", expect(409, chen.post(closurePath(tripId),
                    Map.of("expectedVersion", "1"), chen.csrf(), HoldClosureResponse.KEY)).path("code").asText());

            // Same key + different tripId -> 409 IDEMPOTENCY_KEY_REUSED
            assertEquals("IDEMPOTENCY_KEY_REUSED", expect(409, chen.post(closurePath(Long.toString(Long.parseLong(tripId) + 1)),
                    Map.of("expectedVersion", "0"), chen.csrf(), HoldClosureResponse.KEY)).path("code").asText());

            // New key closing an already-closed trip -> 409 TRIP_ALREADY_CLOSED (both old & new expectedVersion)
            assertEquals("TRIP_ALREADY_CLOSED", expect(409, chen.post(closurePath(tripId),
                    Map.of("expectedVersion", "0"), chen.csrf(), "tc-idem-new-key-v0")).path("code").asText());
            assertEquals("TRIP_ALREADY_CLOSED", expect(409, chen.post(closurePath(tripId),
                    Map.of("expectedVersion", "1"), chen.csrf(), "tc-idem-new-key-v1")).path("code").asText());
            expect(404, chen.get(TRIP_CLOSURE_OP + "tc-idem-new-key-v0"));
            expect(404, chen.get(TRIP_CLOSURE_OP + "tc-idem-new-key-v1"));
            assertEquals(1L, ((Number) readTripRow(Long.parseLong(tripId)).get("version")).longValue());
        } finally {
            timeout.release.countDown();
            closeOpenTrips();
        }
    }

    @Test
    void handlesConcurrentDualKeyClosureAndConcurrentClosureVsLoadReturnAndPickupWithoutDeadlock() throws Exception {
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, List.of(
                Map.of("waybillNo", "000726070041", "street", "江岸关趟街", "community", "关趟东区小区"),
                Map.of("waybillNo", "000726070042", "street", "江岸关趟街", "community", "关趟东区小区"),
                Map.of("waybillNo", "000726070043", "street", "江岸关趟街", "community", "关趟东区小区"),
                Map.of("waybillNo", "000726070044", "street", "江岸关趟街", "community", "关趟东区小区")
        ));

        var pool = Executors.newFixedThreadPool(2);
        try (var chenA = login(port, "tc-chen-acc"); var chenB = login(port, "tc-chen-acc")) {
            // 1. Dual-key concurrent closure on a settled open trip: exactly one 200 CLOSED, one 409 TRIP_ALREADY_CLOSED.
            String trip1 = expect(201, chenA.post(PICKUPS,
                    Map.of("waybillNo", "000726070041", "expectedAuthorizationVersion", "0"),
                    chenA.csrf(), "tc-conc-pick-41")).path("tripId").asText();
            expect(200, chenA.post(loadReturnPath(trip1),
                    Map.of("waybillNo", "000726070041"), chenA.csrf(), "tc-conc-lr-41"));

            var csrfA1 = chenA.csrf();
            var csrfB1 = chenB.csrf();
            var startDual = new CountDownLatch(1);
            var fA = pool.submit(() -> {
                startDual.await(5, TimeUnit.SECONDS);
                return chenA.post(closurePath(trip1), Map.of("expectedVersion", "0"), csrfA1, "tc-conc-close-A");
            });
            var fB = pool.submit(() -> {
                startDual.await(5, TimeUnit.SECONDS);
                return chenB.post(closurePath(trip1), Map.of("expectedVersion", "0"), csrfB1, "tc-conc-close-B");
            });
            startDual.countDown();
            var rA = fA.get(15, TimeUnit.SECONDS);
            var rB = fB.get(15, TimeUnit.SECONDS);
            var statuses = List.of(rA.statusCode(), rB.statusCode()).stream().sorted().toList();
            assertEquals(List.of(200, 409), statuses, () -> "A=" + rA.body() + " B=" + rB.body());
            var loser = rA.statusCode() == 409 ? rA : rB;
            assertEquals("TRIP_ALREADY_CLOSED", expect(409, loser).path("code").asText());
            var row1 = readTripRow(Long.parseLong(trip1));
            assertEquals("CLOSED", row1.get("status"));
            assertEquals(1L, ((Number) row1.get("version")).longValue());
            assertNull(row1.get("active_worker_id"));

            // 2. Concurrent closure vs load-return on an open trip with 1 unsettled parcel (no deadlock even when parcel is locked).
            var pick42 = expect(201, chenA.post(PICKUPS,
                    Map.of("waybillNo", "000726070042", "expectedAuthorizationVersion", "0"),
                    chenA.csrf(), "tc-conc-pick-42"));
            String trip2 = pick42.path("tripId").asText();
            long parcel42Id = Long.parseLong(pick42.path("parcelId").asText());

            // Hold FOR UPDATE on parcel 42 in a separate DB connection while closure runs -> proves closure does NOT block on parcel lock (no lock inversion / deadlock).
            try (Connection parcelLocker = dataSource.getConnection()) {
                parcelLocker.setAutoCommit(false);
                try (var ps = parcelLocker.prepareStatement("SELECT id FROM parcel WHERE id = ? FOR UPDATE")) {
                    ps.setLong(1, parcel42Id);
                    try (var rs = ps.executeQuery()) {
                        assertTrue(rs.next());
                    }
                }
                var blockedWhileParcelLocked = expect(409, chenA.post(closurePath(trip2),
                        Map.of("expectedVersion", "0"), chenA.csrf(), "tc-conc-parcel-locked"));
                assertEquals("TRIP_UNSETTLED_PARCELS", blockedWhileParcelLocked.path("code").asText());
                assertEquals("000726070042", blockedWhileParcelLocked.path("conflicts").get(0).path("waybillNo").asText());
                parcelLocker.rollback();
            }

            // Now race load-return vs closure concurrently.
            var csrfA2 = chenA.csrf();
            var csrfB2 = chenB.csrf();
            var startLrRace = new CountDownLatch(1);
            var fLr = pool.submit(() -> {
                startLrRace.await(5, TimeUnit.SECONDS);
                return chenA.post(loadReturnPath(trip2), Map.of("waybillNo", "000726070042"), csrfA2, "tc-conc-lr-42");
            });
            var fClose2 = pool.submit(() -> {
                startLrRace.await(5, TimeUnit.SECONDS);
                return chenB.post(closurePath(trip2), Map.of("expectedVersion", "0"), csrfB2, "tc-conc-close-2");
            });
            startLrRace.countDown();
            var resLr = fLr.get(15, TimeUnit.SECONDS);
            var resClose2 = fClose2.get(15, TimeUnit.SECONDS);
            assertEquals(200, resLr.statusCode(), resLr.body());
            if (resClose2.statusCode() == 200) {
                assertEquals("CLOSED", readTripRow(Long.parseLong(trip2)).get("status"));
                assertNull(readTripRow(Long.parseLong(trip2)).get("active_worker_id"));
            } else {
                var problem = expect(409, resClose2);
                assertEquals("TRIP_UNSETTLED_PARCELS", problem.path("code").asText());
                assertEquals("OPEN", readTripRow(Long.parseLong(trip2)).get("status"));
                // Close cleanly after load-return committed.
                expect(200, chenB.post(closurePath(trip2), Map.of("expectedVersion", "0"), chenB.csrf(), "tc-conc-close-2-after"));
            }

            // 3. Concurrent closure vs pickup on a settled open trip (0 unsettled parcels) with another candidate parcel.
            String trip3 = expect(201, chenA.post(PICKUPS,
                    Map.of("waybillNo", "000726070043", "expectedAuthorizationVersion", "0"),
                    chenA.csrf(), "tc-conc-pick-43")).path("tripId").asText();
            expect(200, chenA.post(loadReturnPath(trip3),
                    Map.of("waybillNo", "000726070043"), chenA.csrf(), "tc-conc-lr-43"));

            var csrfA3 = chenA.csrf();
            var csrfB3 = chenB.csrf();
            var startPickRace = new CountDownLatch(1);
            var fClose3 = pool.submit(() -> {
                startPickRace.await(5, TimeUnit.SECONDS);
                return chenA.post(closurePath(trip3), Map.of("expectedVersion", "0"), csrfA3, "tc-conc-close-3");
            });
            var fPick44 = pool.submit(() -> {
                startPickRace.await(5, TimeUnit.SECONDS);
                return chenB.post(PICKUPS, Map.of("waybillNo", "000726070044", "expectedAuthorizationVersion", "0"),
                        csrfB3, "tc-conc-pick-44");
            });
            startPickRace.countDown();
            var resClose3 = fClose3.get(15, TimeUnit.SECONDS);
            var resPick44 = fPick44.get(15, TimeUnit.SECONDS);
            var pick44Body = expect(201, resPick44);
            if (resClose3.statusCode() == 200) {
                // Closure won: trip3 is CLOSED, and pickup 44 opened a brand-new trip4!
                assertEquals("CLOSED", readTripRow(Long.parseLong(trip3)).get("status"));
                assertTrue(pick44Body.path("tripCreated").asBoolean());
                assertNotEquals(trip3, pick44Body.path("tripId").asText());
            } else {
                // Pickup won: parcel 44 joined trip3, so closure was rejected with 409 TRIP_UNSETTLED_PARCELS listing 000726070044!
                var problem = expect(409, resClose3);
                assertEquals("TRIP_UNSETTLED_PARCELS", problem.path("code").asText());
                assertEquals("000726070044", problem.path("conflicts").get(0).path("waybillNo").asText());
                assertFalse(pick44Body.path("tripCreated").asBoolean());
                assertEquals(trip3, pick44Body.path("tripId").asText());
                assertEquals("OPEN", readTripRow(Long.parseLong(trip3)).get("status"));
            }
        } finally {
            pool.shutdownNow();
            closeOpenTrips();
        }
    }

    @Test
    void observesBothCommitOrdersForClosureRacingPickupAndLoadReturn() throws Exception {
        var waybills = List.of("000726070061", "000726070062", "000726070063", "000726070064",
                "000726070065", "000726070066");
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, waybills.stream()
                .map(waybill -> Map.of("waybillNo", waybill, "street", "江岸关趟街", "community", "关趟东区小区"))
                .toList());

        try (var chen = login(port, "tc-chen-acc"); var otherSession = login(port, "tc-chen-acc");
             var pool = Executors.newSingleThreadExecutor()) {
            var csrf = chen.csrf();
            var otherCsrf = otherSession.csrf();
            var version = Map.of("expectedVersion", "0");
            for (int scenario = 0; scenario < 4; scenario++) {
                String waybill = waybills.get(scenario);
                String tripId = expect(201, chen.post(PICKUPS,
                        Map.of("waybillNo", waybill, "expectedAuthorizationVersion", "0"),
                        csrf, "tc-order-start-" + scenario)).path("tripId").asText();
                boolean pickupRace = scenario < 2;
                boolean closeFirst = scenario % 2 == 0;
                String nextWaybill = waybills.get(scenario % 2 + 4);
                if (pickupRace || closeFirst) {
                    expect(200, chen.post(loadReturnPath(tripId), Map.of("waybillNo", waybill),
                            csrf, "tc-order-settle-" + scenario));
                }
                String scanPath = pickupRace ? PICKUPS : loadReturnPath(tripId);
                var scanBody = pickupRace
                        ? Map.of("waybillNo", nextWaybill, "expectedAuthorizationVersion", "0")
                        : Map.of("waybillNo", waybill);
                String scanCommand = pickupRace ? "COURIER_PICKUP" : "COURIER_LOAD_RETURN";
                String closeKey = "tc-order-close-" + scenario;
                String scanKey = "tc-order-scan-" + scenario;
                String delayedKey = closeFirst ? scanKey : closeKey;
                try (Connection gate = dataSource.getConnection()) {
                    holdReceiptKey(gate, closeFirst ? scanCommand : "COURIER_TRIP_CLOSURE", delayedKey);
                    var delayed = pool.submit(() -> closeFirst
                            ? otherSession.post(scanPath, scanBody, otherCsrf, scanKey)
                            : otherSession.post(closurePath(tripId), version, otherCsrf, closeKey));
                    try {
                        awaitReceiptInsert(delayedKey);
                        assertFalse(delayed.isDone());
                        if (closeFirst) {
                            expect(200, chen.post(closurePath(tripId), version, csrf, closeKey));
                            assertEquals("CLOSED", readTripRow(Long.parseLong(tripId)).get("status"));
                        } else {
                            expect(pickupRace ? 201 : 200, chen.post(scanPath, scanBody, csrf, scanKey));
                            int outstanding = pickupRace ? 1 : 0;
                            assertEquals(outstanding, expect(200, chen.get(CURRENT_TRIP))
                                    .path("trip").path("pickedUpCount").asInt(-1));
                        }
                    } finally {
                        gate.rollback();
                    }
                    var response = delayed.get(10, TimeUnit.SECONDS);
                    if (closeFirst && pickupRace) {
                        var pickup = expect(201, response);
                        assertTrue(pickup.path("tripCreated").asBoolean());
                        assertNotEquals(tripId, pickup.path("tripId").asText());
                    } else if (closeFirst) {
                        assertEquals("TRIP_NOT_OPEN", expect(409, response).path("code").asText());
                    } else if (pickupRace) {
                        var conflict = expect(409, response);
                        assertEquals("TRIP_UNSETTLED_PARCELS", conflict.path("code").asText());
                        assertEquals(nextWaybill, conflict.path("conflicts").get(0).path("waybillNo").asText());
                        assertEquals("OPEN", readTripRow(Long.parseLong(tripId)).get("status"));
                    } else {
                        assertEquals(1, expect(200, response).path("loadReturnedCount").asInt());
                        assertEquals("CLOSED", readTripRow(Long.parseLong(tripId)).get("status"));
                    }
                }
                // Keep the other fixtures' authorizations available for the next ordering.
                jdbc.sql("UPDATE delivery_trip SET status = 'CLOSED', closed_at = :now WHERE status = 'OPEN'")
                        .param("now", BeijingTime.now()).update();
            }
        } finally {
            closeOpenTrips();
        }
    }

    private void holdReceiptKey(Connection gate, String command, String key) throws Exception {
        holdReceiptKey(gate, command, key, "tc-chen-acc");
    }

    private void holdReceiptKey(Connection gate, String command, String key, String loginName) throws Exception {
        gate.setAutoCommit(false);
        try (var insert = gate.prepareStatement("""
                INSERT INTO operation_receipt (actor_type, actor_id, command, operation_key, request_hash)
                SELECT 'EMPLOYEE', id, ?, ?, UNHEX(REPEAT('00', 32))
                FROM employee_account WHERE login_name = ?
                """)) {
            insert.setString(1, command);
            insert.setString(2, key);
            insert.setString(3, loginName);
            assertEquals(1, insert.executeUpdate());
        }
    }

    private void awaitReceiptInsert(String key) throws Exception {
        awaitRunningSql("INSERT INTO operation_receipt", key);
    }

    private void awaitRunningSql(String fragment, String detail) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        try (Connection observer = dataSource.getConnection(); var statement = observer.createStatement()) {
            do {
                try (var processes = statement.executeQuery("SHOW FULL PROCESSLIST")) {
                    while (processes.next()) {
                        String sql = processes.getString("Info");
                        if (sql != null && sql.contains(fragment) && sql.contains(detail)) {
                            return;
                        }
                    }
                }
                Thread.sleep(20);
            } while (System.nanoTime() < deadline);
        }
        throw new AssertionError("未观察到等待行锁的 SQL：" + fragment + " / " + detail);
    }

    @Test
    void rollsBackEntireTripClosureTransactionWhenAnyWriteFails() throws Exception {
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, List.of(
                Map.of("waybillNo", "000726070051", "street", "江岸关趟街", "community", "关趟东区小区")
        ));

        try (var chen = login(port, "tc-chen-acc")) {
            var csrf = chen.csrf();
            String tripId = expect(201, chen.post(PICKUPS,
                    Map.of("waybillNo", "000726070051", "expectedAuthorizationVersion", "0"),
                    csrf, "tc-rb-pick-51")).path("tripId").asText();
            expect(200, chen.post(loadReturnPath(tripId),
                    Map.of("waybillNo", "000726070051"), csrf, "tc-rb-lr-51"));

            var openedAt = (LocalDateTime) readTripRow(Long.parseLong(tripId)).get("opened_at");
            var constraints = List.of(
                    new String[]{"delivery_trip", "status <> 'CLOSED' OR opened_at <> '" + openedAt.toString().replace('T', ' ') + "'"},
                    new String[]{"operation_receipt", "operation_key <> 'tc-rollback-51' OR result IS NULL"}
            );
            for (var spec : constraints) {
                jdbc.sql("ALTER TABLE " + spec[0] + " ADD CONSTRAINT test_fail_tc CHECK (" + spec[1] + ")").update();
                try {
                    expect(500, chen.post(closurePath(tripId),
                            Map.of("expectedVersion", "0"), csrf, "tc-rollback-51"));
                    expect(404, chen.get(TRIP_CLOSURE_OP + "tc-rollback-51"));
                    assertEquals(0L, jdbc.sql("""
                            SELECT COUNT(*) FROM operation_receipt
                            WHERE actor_type = 'EMPLOYEE' AND actor_id = (
                                SELECT id FROM employee_account WHERE login_name = 'tc-chen-acc'
                            ) AND command = 'COURIER_TRIP_CLOSURE' AND operation_key = 'tc-rollback-51'
                            """).query(Long.class).single());
                    var row = readTripRow(Long.parseLong(tripId));
                    assertEquals("OPEN", row.get("status"));
                    assertNull(row.get("closed_at"));
                    assertEquals(0L, ((Number) row.get("version")).longValue());
                    assertNotNull(row.get("active_worker_id"));
                } finally {
                    jdbc.sql("ALTER TABLE " + spec[0] + " DROP CHECK test_fail_tc").update();
                }
            }

            // Retry with the same key succeeds cleanly once fault clears.
            var ok = expect(200, chen.post(closurePath(tripId),
                    Map.of("expectedVersion", "0"), csrf, "tc-rollback-51"));
            assertEquals("CLOSED", ok.path("status").asText());
            assertEquals("1", ok.path("version").asText());
            assertNotNull(expect(200, chen.get(TRIP_CLOSURE_OP + "tc-rollback-51")).path("result"));
        } finally {
            closeOpenTrips();
        }
    }

    @Test
    void defersNextDayPreservingAssigneeAndEarliestPickupDateAndClosesTrip() throws Exception {
        String deferWaybill = "000726070081";
        String failedWaybill = "000726070082";
        java.time.LocalDate today = BeijingTime.today();
        java.time.LocalDate tomorrow = today.plusDays(1);
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, List.of(
                Map.of("waybillNo", deferWaybill, "street", "江岸关趟街", "community", "关趟东区小区"),
                Map.of("waybillNo", failedWaybill, "street", "江岸关趟街", "community", "关趟东区小区")));
        String nextShiftId = createShiftForDate("JIANGAN-DEMO", "TC-NEXT-DAY-" + seq.getAndIncrement(),
                tomorrow, List.of("courier-chen"));

        try (var chen = login(port, "tc-chen-acc"); var operator = login(port, "operator-xu");
             var dispatcher = login(port, "dispatcher-zhou")) {
            var pDefer = expect(201, chen.post(PICKUPS,
                    Map.of("waybillNo", deferWaybill, "expectedAuthorizationVersion", "0"),
                    chen.csrf(), "tc-defer-pick-81"));
            var pFail = expect(201, chen.post(PICKUPS,
                    Map.of("waybillNo", failedWaybill, "expectedAuthorizationVersion", "0"),
                    chen.csrf(), "tc-defer-pick-82"));
            String tripId = pDefer.path("tripId").asText();
            long deferParcelId = pDefer.path("parcelId").asLong();

            // Register delivery failure on second parcel; deferring a failed parcel must still be rejected.
            expect(200, chen.post("/staff/parcels/" + pFail.path("parcelId").asText() + "/delivery-attempts",
                    Map.of("reasonCode", "RECIPIENT_UNREACHABLE"), chen.csrf(), "tc-defer-fail-82"));
            assertEquals("INVALID_REQUEST", expect(400, chen.post(loadReturnPath(tripId),
                    Map.of("waybillNo", deferWaybill, "reasonCode", "INVALID_REASON"),
                    chen.csrf(), "tc-defer-invalid-reason")).path("code").asText());
            assertEquals("PARCEL_STATE_CONFLICT", expect(409, chen.post(loadReturnPath(tripId),
                    Map.of("waybillNo", failedWaybill, "reasonCode", "DEFER_NEXT_DAY"),
                    chen.csrf(), "tc-defer-on-failed")).path("code").asText());

            // Mark first parcel as DEFER_NEXT_DAY: returns custody to NETWORK/IN_STATION, keeps ACTIVE assignee with earliest_pickup_date = tomorrow.
            var deferred = expect(200, chen.post(loadReturnPath(tripId),
                    Map.of("waybillNo", deferWaybill, "reasonCode", "DEFER_NEXT_DAY"),
                    chen.csrf(), "tc-defer-81"));
            assertEquals("LOAD_RETURNED", deferred.path("status").asText());
            assertEquals("DEFER_NEXT_DAY", deferred.path("reasonCode").asText());
            assertEquals("IN_STATION", deferred.path("parcelStage").asText());
            assertEquals("NETWORK", deferred.path("holderKind").asText());
            assertFalse(deferred.path("authorizationRestored").asBoolean());
            assertEquals("ACTIVE", deferred.path("authorizationStatus").asText());
            assertEquals("2", deferred.path("authorizationVersion").asText());
            assertEquals(tomorrow.toString(), deferred.path("earliestPickupDate").asText());

            // Same key replays identically; mutating reasonCode under same key is rejected.
            assertEquals(deferred, expect(200, chen.post(loadReturnPath(tripId),
                    Map.of("waybillNo", deferWaybill, "reasonCode", "DEFER_NEXT_DAY"),
                    chen.csrf(), "tc-defer-81")));
            assertEquals("IDEMPOTENCY_KEY_REUSED", expect(409, chen.post(loadReturnPath(tripId),
                    Map.of("waybillNo", deferWaybill, "reasonCode", "LOAD_RETURN"),
                    chen.csrf(), "tc-defer-81")).path("code").asText());

            // Verify MySQL state: custody back to NETWORK/IN_STATION, auth ACTIVE with earliest_pickup_date = tomorrow, no attempt/fee.
            assertEquals("IN_STATION", jdbc.sql("SELECT stage FROM parcel WHERE id = :id")
                    .param("id", deferParcelId).query(String.class).single());
            assertEquals("NETWORK", jdbc.sql("SELECT holder_kind FROM parcel WHERE id = :id")
                    .param("id", deferParcelId).query(String.class).single());
            assertEquals("ACTIVE", jdbc.sql("SELECT status FROM parcel_authorization WHERE parcel_id = :id")
                    .param("id", deferParcelId).query(String.class).single());
            assertEquals(tomorrow, jdbc.sql("SELECT earliest_pickup_date FROM parcel_authorization WHERE parcel_id = :id")
                    .param("id", deferParcelId).query(java.time.LocalDate.class).single());
            assertEquals("DEFER_NEXT_DAY", jdbc.sql("""
                    SELECT JSON_UNQUOTE(JSON_EXTRACT(details, '$.reasonCode')) FROM parcel_event
                    WHERE parcel_id = :id AND event_type = 'COURIER_LOAD_RETURNED' ORDER BY id DESC LIMIT 1
                    """).param("id", deferParcelId).query(String.class).single());
            assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM delivery_attempt WHERE parcel_id = :id")
                    .param("id", deferParcelId).query(Integer.class).single());
            assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM settlement_ledger WHERE parcel_id = :id")
                    .param("id", deferParcelId).query(Integer.class).single());

            // Operator receives failed parcel; courier can now close the trip cleanly.
            expect(200, operator.post("/staff/station-returns", Map.of("waybillNo", failedWaybill),
                    operator.csrf(), "tc-defer-return-82"));
            var closed = expect(200, chen.post(closurePath(tripId),
                    Map.of("expectedVersion", "0"), chen.csrf(), "tc-defer-close"));
            assertEquals("CLOSED", closed.path("status").asText());
            assertEquals(2, closed.path("settledParcelCount").asInt());
            assertEquals(1, closed.path("loadReturnedCount").asInt());

            // Deferred parcel does NOT pop into today's pickup items, appears in deferredItems, and same-day scan is rejected.
            var todayList = expect(200, chen.get(PICKUP_ITEMS));
            assertFalse(todayList.path("items").findValues("waybillNo").stream()
                    .map(JsonNode::asText).anyMatch(deferWaybill::equals));
            assertTrue(todayList.path("deferredItems").findValues("waybillNo").stream()
                    .map(JsonNode::asText).anyMatch(deferWaybill::equals));
            assertEquals("PICKUP_DEFERRED_UNTIL_NEXT_DAY", expect(409, chen.post(PICKUPS,
                    Map.of("waybillNo", deferWaybill), chen.csrf(), "tc-defer-same-day-rescan")).path("code").asText());

            // Cross-domain consistency audit remains completely healthy for the deferred parcel.
            var audit = expect(200, dispatcher.get("/staff/consistency/audit?waybillNo=" + deferWaybill));
            assertTrue(audit.path("healthy").asBoolean());
            assertEquals(0, audit.path("errorCount").asInt());

            // Advance Beijing clock across midnight WITHOUT creating/releasing any new plan or touching parcel_authorization.
            BeijingTime.useFixedClock(tomorrow.atTime(8, 30));
            assertTrue(expect(200, chen.get(PICKUP_ITEMS)).path("items").findValues("waybillNo").stream()
                    .map(JsonNode::asText).anyMatch(deferWaybill::equals));
            var nextPickup = expect(201, chen.post(PICKUPS,
                    Map.of("waybillNo", deferWaybill), chen.csrf(), "tc-defer-repick-next"));
            assertTrue(nextPickup.path("tripCreated").asBoolean());
            assertEquals(nextShiftId, nextPickup.path("shiftId").asText());
        } finally {
            BeijingTime.resetClock();
            closeOpenTrips();
            jdbc.sql("DELETE FROM shift_member WHERE shift_id = :shift").param("shift", nextShiftId).update();
        }
    }

    @Test
    void fiveDeferredParcelsReappearNextDayWithoutReleasingPlanAndRespectLeaveAndAreaChange() throws Exception {
        java.time.LocalDate dayD = BeijingTime.today().plusDays(20);
        java.time.LocalDate dayD1 = dayD.plusDays(1);
        java.time.LocalDate dayD2 = dayD.plusDays(2);
        String shiftD = createShiftForDate("JIANGAN-DEMO", "DEFER5-D", dayD, List.of("courier-chen", "courier-liu"));
        String shiftD1 = createShiftForDate("JIANGAN-DEMO", "DEFER5-D1", dayD1, List.of("courier-chen", "courier-liu"));
        String shiftD2 = createShiftForDate("JIANGAN-DEMO", "DEFER5-D2", dayD2, List.of("courier-chen", "courier-liu"));
        List<String> waybills = List.of("000726079101", "000726079102", "000726079103", "000726079104", "000726079105");
        Long originalEastWorkerId = jdbc.sql("""
                SELECT d.worker_id FROM area_duty d JOIN delivery_area a ON a.id = d.area_id
                JOIN org_unit u ON u.id = a.network_id
                WHERE u.code = 'JIANGAN-DEMO' AND a.code = 'EAST'
                """).query(Long.class).single();
        Long liuWorkerId = jdbc.sql("""
                SELECT w.id FROM worker_profile w JOIN org_unit u ON u.id = w.unit_id
                WHERE u.code = 'JIANGAN-DEMO' AND w.worker_no = 'courier-liu'
                """).query(Long.class).single();

        try (var chen = login(port, "tc-chen-acc"); var liu = login(port, "tc-liu-acc")) {
            BeijingTime.useFixedClock(dayD.atTime(9, 0));
            releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", shiftD,
                    waybills.stream().map(wb -> Map.of("waybillNo", wb, "street", "江岸关趟街", "community", "关趟东区小区")).toList());

            // Day D: Chen picks up all 5 parcels, defers all 5, and closes the trip.
            String tripD = null;
            for (String wb : waybills) {
                var picked = expect(201, chen.post(PICKUPS, Map.of("waybillNo", wb), chen.csrf(), "d5-pick-" + wb));
                tripD = picked.path("tripId").asText();
            }
            for (String wb : waybills) {
                var def = expect(200, chen.post(loadReturnPath(tripD),
                        Map.of("waybillNo", wb, "reasonCode", "DEFER_NEXT_DAY"), chen.csrf(), "d5-defer-" + wb));
                assertEquals("ACTIVE", def.path("authorizationStatus").asText());
                assertEquals(dayD1.toString(), def.path("earliestPickupDate").asText());
            }
            expect(200, chen.post(closurePath(tripD), Map.of("expectedVersion", "0"), chen.csrf(), "d5-close-d"));

            // Day D: re-scanning any deferred parcel fails; none in today's items, all 5 in deferredItems.
            assertEquals("PICKUP_DEFERRED_UNTIL_NEXT_DAY", expect(409, chen.post(PICKUPS,
                    Map.of("waybillNo", waybills.get(0)), chen.csrf(), "d5-same-day-fail")).path("code").asText());
            var dList = expect(200, chen.get(PICKUP_ITEMS));
            assertEquals(0, dList.path("items").findValues("waybillNo").stream()
                    .map(JsonNode::asText).filter(waybills::contains).count());
            assertEquals(5, dList.path("deferredItems").findValues("waybillNo").stream()
                    .map(JsonNode::asText).filter(waybills::contains).count());

            // Change EAST area regular courier to Liu — existing assignments must NOT be overwritten.
            jdbc.sql("""
                    UPDATE area_duty d JOIN delivery_area a ON a.id = d.area_id JOIN org_unit u ON u.id = a.network_id
                    SET d.worker_id = :liu WHERE u.code = 'JIANGAN-DEMO' AND a.code = 'EAST'
                    """).param("liu", liuWorkerId).update();

            // Advance clock across Beijing midnight to Day D+1 (NO plan creation, NO auth write, NO seed).
            // Variant: Chen is ON_LEAVE on D+1 -> assignee stays Chen, Chen cannot pick up, Liu cannot see them.
            jdbc.sql("""
                    UPDATE shift_member m JOIN worker_profile w ON w.id = m.worker_id
                    SET m.duty_status = 'ON_LEAVE' WHERE m.shift_id = :shift AND w.worker_no = 'courier-chen'
                    """).param("shift", shiftD1).update();
            BeijingTime.useFixedClock(dayD1.atTime(8, 30));
            assertEquals(0, expect(200, chen.get(PICKUP_ITEMS)).path("items").findValues("waybillNo").stream()
                    .map(JsonNode::asText).filter(waybills::contains).count());
            assertEquals("PICKUP_AUTHORIZATION_EXPIRED", expect(409, chen.post(PICKUPS,
                    Map.of("waybillNo", waybills.get(0)), chen.csrf(), "d5-d1-leave-fail")).path("code").asText());
            assertEquals(0, expect(200, liu.get(PICKUP_ITEMS)).path("items").findValues("waybillNo").stream()
                    .map(JsonNode::asText).filter(waybills::contains).count());
            assertEquals(5, jdbc.sql("""
                    SELECT COUNT(*) FROM parcel_authorization a JOIN parcel p ON p.id = a.parcel_id
                    WHERE p.waybill_no IN (:wbs) AND a.authorized_worker_id = :chen AND a.status = 'ACTIVE'
                    """).param("wbs", waybills).param("chen", originalEastWorkerId).query(Integer.class).single());

            // Advance clock to Day D+2 where Chen is ON_DUTY -> all 5 automatically appear in Chen's pickup list.
            BeijingTime.useFixedClock(dayD2.atTime(8, 30));
            var d2ChenList = expect(200, chen.get(PICKUP_ITEMS)).path("items").findValues("waybillNo").stream()
                    .map(JsonNode::asText).filter(waybills::contains).toList();
            assertEquals(5, d2ChenList.size());
            assertEquals(0, expect(200, liu.get(PICKUP_ITEMS)).path("items").findValues("waybillNo").stream()
                    .map(JsonNode::asText).filter(waybills::contains).count());

            // Custody is still NETWORK before actual scan.
            assertEquals(5, jdbc.sql("SELECT COUNT(*) FROM parcel WHERE waybill_no IN (:wbs) AND holder_kind = 'NETWORK'")
                    .param("wbs", waybills).query(Integer.class).single());

            // Chen scans all 5 on D+2 -> custody moves to WORKER, handover history intact, 0 settlement fees before delivery.
            for (String wb : waybills) {
                var repick = expect(201, chen.post(PICKUPS, Map.of("waybillNo", wb), chen.csrf(), "d5-d2-pick-" + wb));
                assertEquals(shiftD2, repick.path("shiftId").asText());
            }
            assertEquals(5, jdbc.sql("SELECT COUNT(*) FROM parcel WHERE waybill_no IN (:wbs) AND holder_kind = 'WORKER'")
                    .param("wbs", waybills).query(Integer.class).single());
            assertEquals(0, jdbc.sql("""
                    SELECT COUNT(*) FROM settlement_ledger sl JOIN parcel p ON p.id = sl.parcel_id
                    WHERE p.waybill_no IN (:wbs)
                    """).param("wbs", waybills).query(Integer.class).single());
            for (String wb : waybills) {
                int handovers = jdbc.sql("""
                        SELECT COUNT(*) FROM custody_handover h JOIN parcel_event e ON e.id = h.event_id
                        JOIN parcel p ON p.id = e.parcel_id WHERE p.waybill_no = :wb
                        """).param("wb", wb).query(Integer.class).single();
                assertTrue(handovers >= 3, "Expected pickup -> defer return -> next-day pickup handovers for " + wb);
            }
        } finally {
            BeijingTime.resetClock();
            closeOpenTrips();
            jdbc.sql("""
                    UPDATE area_duty d JOIN delivery_area a ON a.id = d.area_id JOIN org_unit u ON u.id = a.network_id
                    SET d.worker_id = :orig WHERE u.code = 'JIANGAN-DEMO' AND a.code = 'EAST'
                    """).param("orig", originalEastWorkerId).update();
            jdbc.sql("DELETE FROM shift_member WHERE shift_id IN (:s1, :s2, :s3)")
                    .param("s1", shiftD).param("s2", shiftD1).param("s3", shiftD2).update();
        }
    }

    private String createShiftForDate(String unitCode, String code, java.time.LocalDate day, List<String> workers) {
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

    @Test
    void offlineSyncCommitsInQueueOrderWithAnExactReplayAndAnIllegalState() throws Exception {
        var waybills = List.of("000726049001", "000726049002");
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, batchParcels(waybills));
        var pickup = offline("s4-off-pick-01", waybills.get(0), "PICKUP");
        var input = Map.of("events", List.of(pickup, pickup,
                offline("s4-off-pick-02", waybills.get(1), "PICKUP"),
                offline("s4-off-fail-02", waybills.get(1), "FAILURE"),
                offline("s4-off-invalid", waybills.get(1), "SIGNOFF")));
        var path = "/staff/scan-events/batch-sync";
        try (var chen = login(port, "tc-chen-acc"); var operator = login(port, "operator-xu")) {
            expect(403, operator.post(path, input, operator.csrf()));
            expect(403, chen.post(path, input, null));
            var response = expect(200, chen.post(path, input, chen.csrf()));
            assertEquals(List.of("s4-off-pick-01", "s4-off-pick-02", "s4-off-fail-02"),
                    java.util.stream.StreamSupport.stream(response.path("accepted").spliterator(), false)
                            .map(JsonNode::asText).toList());
            assertEquals(1, response.path("rejected").size());
            assertEquals("s4-off-invalid", response.at("/rejected/0/clientEventId").asText());
            assertEquals("PARCEL_STATE_CONFLICT", response.at("/rejected/0/code").asText());
            assertEquals(response, expect(200, chen.post(path, input, chen.csrf())));
            var reuse = expect(200, chen.post(path, Map.of("events",
                    List.of(offline("s4-off-pick-01", waybills.get(1), "PICKUP"))), chen.csrf()));
            assertEquals("IDEMPOTENCY_KEY_REUSED", reuse.at("/rejected/0/code").asText());
            assertEquals(List.of("COURIER_PICKED_UP", "COURIER_PICKED_UP", "DELIVERY_FAILED"),
                    jdbc.sql("""
                            SELECT e.event_type FROM parcel_event e
                            JOIN operation_receipt o ON o.id = e.operation_receipt_id
                            WHERE o.operation_key LIKE 's4-off-%' ORDER BY e.id
                            """).query(String.class).list());
            assertEquals(3, jdbc.sql("""
                    SELECT COUNT(*) FROM operation_receipt WHERE operation_key LIKE 's4-off-%'
                        AND client_occurred_at = '2026-12-05 08:30:15.123'
                    """).query(Integer.class).single());
        } finally {
            closeOpenTrips();
        }
    }

    @Test
    void offlineSignoffPreservesProxySignTypeAndExposesReceiptLookupForOwnerOnly() throws Exception {
        var waybills = List.of("000726049011", "000726049012");
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, batchParcels(waybills));
        var syncPath = "/staff/scan-events/batch-sync";
        var familyEvent = Map.of(
                "clientEventId", "b1-off-sign-family",
                "waybillNo", waybills.get(0),
                "action", "SIGNOFF",
                "occurredAt", "2026-12-05T09:10:00+08:00",
                "payload", Map.of("signType", "FAMILY"));
        var guardEvent = Map.of(
                "clientEventId", "b1-off-sign-guard",
                "waybillNo", waybills.get(1),
                "action", "SIGNOFF",
                "occurredAt", "2026-12-05T09:12:00+08:00",
                "payload", Map.of("signType", "GUARD"));
        var batch = Map.of("events", List.of(
                offline("b1-off-pick-1", waybills.get(0), "PICKUP"),
                offline("b1-off-pick-2", waybills.get(1), "PICKUP"),
                familyEvent,
                guardEvent));
        try (var chen = login(port, "tc-chen-acc"); var liu = login(port, "tc-liu-acc")) {
            var synced = expect(200, chen.post(syncPath, batch, chen.csrf()));
            assertEquals(4, synced.path("accepted").size());
            assertEquals(0, synced.path("rejected").size());

            // Exact replay is idempotent
            assertEquals(synced, expect(200, chen.post(syncPath, batch, chen.csrf())));

            // Mutating signType under the same clientEventId is rejected with IDEMPOTENCY_KEY_REUSED
            var tampered = Map.of("events", List.of(Map.of(
                    "clientEventId", "b1-off-sign-family",
                    "waybillNo", waybills.get(0),
                    "action", "SIGNOFF",
                    "occurredAt", "2026-12-05T09:10:00+08:00",
                    "payload", Map.of("signType", "SELF"))));
            var rejected = expect(200, chen.post(syncPath, tampered, chen.csrf()));
            assertEquals("IDEMPOTENCY_KEY_REUSED", rejected.at("/rejected/0/code").asText());

            // Verify persisted sign_type in MySQL delivery_result and parcel_event
            var signTypes = jdbc.sql("""
                    SELECT p.waybill_no, r.sign_type
                    FROM delivery_result r JOIN parcel p ON p.id = r.parcel_id
                    WHERE p.waybill_no IN (:waybills) ORDER BY p.waybill_no
                    """).param("waybills", waybills)
                    .query((rs, i) -> rs.getString(1) + ":" + rs.getString(2)).list();
            assertEquals(List.of("000726049011:FAMILY", "000726049012:GUARD"), signTypes);

            var eventSignTypes = jdbc.sql("""
                    SELECT p.waybill_no, JSON_UNQUOTE(JSON_EXTRACT(e.details, '$.signType'))
                    FROM parcel_event e JOIN parcel p ON p.id = e.parcel_id
                    WHERE p.waybill_no IN (:waybills) AND e.event_type = 'DELIVERED_TO_RECIPIENT'
                    ORDER BY p.waybill_no
                    """).param("waybills", waybills)
                    .query((rs, i) -> rs.getString(1) + ":" + rs.getString(2)).list();
            assertEquals(List.of("000726049011:FAMILY", "000726049012:GUARD"), eventSignTypes);

            // Receipt lookup returns committed signType for owner, 404 for unknown key or another courier
            var receipt = expect(200, chen.get("/staff/scan-events/receipts/b1-off-sign-family"));
            assertTrue(receipt.path("committed").asBoolean());
            assertEquals("FAMILY", receipt.path("signType").asText());
            assertEquals("000726049011", receipt.path("waybillNo").asText());
            expect(404, chen.get("/staff/scan-events/receipts/nonexistent-key-01"));
            expect(404, liu.get("/staff/scan-events/receipts/b1-off-sign-family"));
        } finally {
            closeOpenTrips();
        }
    }

    @Test
    void mixedBatchSignoffsSerializeConcurrentReplaysAndAllowFailureBatch() throws Exception {
        var waybills = java.util.stream.IntStream.rangeClosed(1, 10)
                .mapToObj(i -> "0007260491%02d".formatted(i)).toList();
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, batchParcels(waybills));
        var signoffs = "/staff/delivery-signoffs/batch";
        var failures = "/staff/delivery-failures/batch";
        try (var chen = login(port, "tc-chen-acc"); var otherSession = login(port, "tc-chen-acc");
             var liu = login(port, "tc-liu-acc"); var operator = login(port, "operator-xu");
             var pool = Executors.newFixedThreadPool(2)) {
            var ids = new java.util.ArrayList<String>();
            for (String waybill : waybills) {
                ids.add(expect(201, chen.post(PICKUPS, Map.of("waybillNo", waybill), chen.csrf(), "s4-batch-" + waybill))
                        .path("parcelId").asText());
            }
            var failureBatch = Map.of("items", List.of(
                    Map.of("clientEventId", "s4-fail-valid", "parcelId", ids.getLast(), "reasonCode", "ACCESS_BLOCKED"),
                    Map.of("clientEventId", "s4-fail-invalid", "parcelId", ids.getFirst(), "reasonCode", "DAMAGED")));
            expect(403, operator.post(failures, failureBatch, operator.csrf()));
            var denied = expect(200, liu.post(failures, failureBatch, liu.csrf()));
            assertEquals("RESOURCE_NOT_FOUND", denied.at("/failed/1/code").asText());
            var mixedFailure = expect(200, chen.post(failures, failureBatch, chen.csrf()));
            assertEquals("s4-fail-valid", mixedFailure.at("/succeeded/0").asText());
            assertEquals("INVALID_REQUEST", mixedFailure.at("/failed/0/code").asText());
            assertEquals(mixedFailure, expect(200, chen.post(failures, failureBatch, chen.csrf())));
            var items = ids.reversed().stream()
                    .map(id -> Map.of("clientEventId", "s4-sign-" + id, "parcelId", id, "signType", "GUARD")).toList();
            var leftCsrf = chen.csrf();
            var rightCsrf = otherSession.csrf();
            var start = new CountDownLatch(1);
            var left = pool.submit(() -> {
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return expect(200, chen.post(signoffs, Map.of("items", items), leftCsrf));
            });
            var right = pool.submit(() -> {
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return expect(200, otherSession.post(signoffs, Map.of("items", items.reversed()), rightCsrf));
            });
            start.countDown();
            var mixed = left.get(20, TimeUnit.SECONDS);
            assertEquals(mixed, right.get(20, TimeUnit.SECONDS));
            assertEquals(9, mixed.path("succeeded").size());
            assertEquals(1, mixed.path("failed").size());
            assertEquals("PARCEL_STATE_CONFLICT", mixed.at("/failed/0/code").asText());
            assertEquals(9, jdbc.sql("""
                    SELECT COUNT(*) FROM delivery_result r JOIN parcel p ON p.id = r.parcel_id
                    WHERE p.waybill_no IN (:waybills) AND r.sign_type = 'GUARD'
                    """).param("waybills", waybills).query(Integer.class).single());
            assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM delivery_attempt WHERE parcel_id = :id")
                    .param("id", ids.getLast()).query(Integer.class).single());
        } finally {
            closeOpenTrips();
        }
    }

    @Test
    void batchStorageErrorPreservesEarlierCommitAndRollsBackFailedItemForSameKeyRetry() throws Exception {
        var waybills = List.of("000726049201", "000726049202");
        releaseParcels("JIANGAN-DEMO", "dispatcher-zhou", "operator-xu", jianganShiftId, batchParcels(waybills));
        try (var chen = login(port, "tc-chen-acc")) {
            var items = new java.util.ArrayList<Map<String, String>>();
            for (String waybill : waybills) {
                String id = expect(201, chen.post(PICKUPS, Map.of("waybillNo", waybill), chen.csrf(), "s4-fault-pick-" + waybill))
                        .path("parcelId").asText();
                items.add(Map.of("clientEventId", "s4-fault-" + waybill, "parcelId", id));
            }
            var input = Map.of("items", items.reversed());
            var path = "/staff/delivery-signoffs/batch";
            jdbc.sql("""
                    ALTER TABLE operation_receipt ADD CONSTRAINT test_fail_s4
                    CHECK (operation_key <> 's4-fault-000726049202' OR result IS NULL)
                    """).update();
            try {
                expect(500, chen.post(path, input, chen.csrf()));
                assertEquals(List.of("DELIVERED", "OUT_FOR_DELIVERY"), jdbc.sql("""
                        SELECT stage FROM parcel WHERE waybill_no IN (:waybills) ORDER BY id
                        """).param("waybills", waybills).query(String.class).list());
                assertEquals(1, jdbc.sql("""
                        SELECT COUNT(*) FROM operation_receipt WHERE operation_key IN
                            ('s4-fault-000726049201', 's4-fault-000726049202')
                        """).query(Integer.class).single());
            } finally {
                jdbc.sql("ALTER TABLE operation_receipt DROP CHECK test_fail_s4").update();
            }
            var result = expect(200, chen.post(path, input, chen.csrf()));
            assertEquals(2, result.path("succeeded").size());
            assertEquals(0, result.path("failed").size());
            assertEquals(2, jdbc.sql("""
                    SELECT COUNT(*) FROM delivery_result r JOIN parcel p ON p.id = r.parcel_id
                    WHERE p.waybill_no IN (:waybills)
                    """).param("waybills", waybills).query(Integer.class).single());
        } finally {
            closeOpenTrips();
        }
    }

    private static List<Map<String, String>> batchParcels(List<String> waybills) {
        return waybills.stream().map(no -> Map.of("waybillNo", no, "street", "江岸关趟街", "community", "关趟东区小区")).toList();
    }

    private static Map<String, ?> offline(String key, String waybill, String action) {
        return Map.of("clientEventId", key, "waybillNo", waybill, "action", action,
                "occurredAt", "2026-12-05T08:30:15.123+08:00",
                "payload", "FAILURE".equals(action) ? Map.of("reasonCode", "ACCESS_BLOCKED") : Map.of());
    }


    private static String closurePath(String tripId) {
        return "/staff/delivery-trips/" + tripId + "/closures";
    }

    private static String loadReturnPath(String tripId) {
        return "/staff/delivery-trips/" + tripId + "/load-returns";
    }

    private Map<String, Object> readTripRow(long tripId) {
        return jdbc.sql("""
                SELECT id, origin_unit_id, worker_id, shift_id, status, opened_at, closed_at, version, active_worker_id
                FROM delivery_trip WHERE id = :id
                """).param("id", tripId).query().singleRow();
    }

    private JsonNode releaseParcels(String networkCode, String dispatcherName, String operatorName,
                                    String shiftId, List<Map<String, String>> parcels) throws Exception {
        int id = seq.getAndIncrement();
        try (var dispatcher = login(port, dispatcherName); var operator = login(port, operatorName)) {
            String batchId = expect(201, dispatcher.post(BATCHES, Map.of(
                    "targetNetworkCode", networkCode,
                    "sourceBatchNo", "TC-TEST-" + id,
                    "parcels", parcels), dispatcher.csrf())).path("id").asText();
            for (var parcel : parcels) {
                String waybill = parcel.get("waybillNo");
                expect(201, operator.post(BATCHES + "/" + batchId + "/receipts",
                        Map.of("waybillNo", waybill), operator.csrf(), "tc-in-" + id + "-" + waybill));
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
                    Map.of("expectedVersion", "0", "items", selections), dispatcher.csrf(), "tc-rel-" + id));
        }
    }

    private void closeOpenTrips() {
        jdbc.sql("UPDATE delivery_trip SET status = 'CLOSED', closed_at = :now WHERE status = 'OPEN'")
                .param("now", BeijingTime.now()).update();
        jdbc.sql("UPDATE parcel_authorization SET status = 'REVOKED' WHERE status = 'ACTIVE'").update();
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
        HoldClosureResponse holdClosureResponse() {
            return new HoldClosureResponse();
        }
    }

    static class HoldClosureResponse extends OncePerRequestFilter {
        static final String KEY = "courier-tc-timeout-original";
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
