package org.example.delivery;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.example.delivery.time.BeijingTime;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;

import static org.example.delivery.AuthHttpClient.expect;
import static org.example.delivery.InboundBatchTests.activate;
import static org.example.delivery.InboundBatchTests.login;
import static org.example.delivery.InboundBatchTests.manifest;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("identity-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"delivery.demo.temporary-password=Demo-Temporary-001"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DraftPlanHttpTests {
    private static final String BATCHES = "/staff/inbound-batches";
    private static final String PLANS = "/staff/delivery-plans";
    private static final String AT = "2026-11-25T08:00:00+08:00";

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    private String batchId;
    private String shiftId;
    private String foreignShiftId;

    @BeforeAll
    void receiveDemoParcels() throws Exception {
        for (String name : List.of("dispatcher-zhou", "dispatcher-other", "operator-xu", "station-leader-a")) {
            activate(port, name);
        }
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu");
             var foreign = login(port, "dispatcher-other")) {
            String east = expect(200, dispatcher.get("/staff/areas")).path("items").get(0).path("id").asText();
            expect(201, dispatcher.post("/staff/area-rules",
                    Map.of("street", "演示东路", "community", "草案样例小区", "areaId", east), dispatcher.csrf()));
            batchId = expect(201, dispatcher.post(BATCHES, manifest("PLANNING-REAL-2026-11-25-AM", List.of(
                    Map.of("waybillNo", "000726030001", "street", "演示东路", "community", "草案样例小区"),
                    Map.of("waybillNo", "000726030002"),
                    Map.of("waybillNo", "000726030003", "street", "演示东路", "community", "草案样例小区"))), dispatcher.csrf())).path("id").asText();
            for (String waybill : List.of("000726030001", "000726030002", "000726030003")) {
                expect(201, operator.post(BATCHES + "/" + batchId + "/receipts",
                        Map.of("waybillNo", waybill), operator.csrf(), "planning-demo-" + waybill));
            }
            confirmHome(jdbc, "000726030001");
            confirmHome(jdbc, "000726030002");
            var shifts = "/staff/shifts?at=2026-11-25T08:00:00%2B08:00";
            shiftId = expect(200, dispatcher.get(shifts)).path("items").get(0).path("shiftId").asText();
            foreignShiftId = expect(200, foreign.get(shifts)).path("items").get(0).path("shiftId").asText();
        }
    }

    @Test
    void releasesOnlyTheSelectedAssignedParcelWithoutChangingCustody() throws Exception {
        try (var dispatcher = login(port, "dispatcher-zhou")) {
            var plan = releaseDraft(dispatcher, releaseBatch(dispatcher, "0000000550", true));
            String path = planPath(plan);
            var assigned = plan.path("groups").get(0).path("items");
            var first = assigned.get(0);
            var remaining = assigned.get(1);
            plan = expect(200, dispatcher.patch(path, Map.of("action", "HOLD", "expectedVersion", "0",
                    "parcelIds", List.of(assigned.get(2).path("parcelId").asText()), "reason", "留待下一次安排"),
                    dispatcher.csrf()));
            var input = releaseInput("1", first);
            var before = jdbc.sql("SELECT * FROM parcel ORDER BY id").query().listOfRows();
            var counts = releaseCounts();
            var result = expect(200, dispatcher.post(path + "/releases", input, dispatcher.csrf(), "selected-release"));
            assertEquals(List.of("00000005501"), result.findValues("waybillNo").stream().map(JsonNode::asText).toList());
            assertEquals("2", result.path("planVersion").asText());
            assertEquals("2", expect(200, dispatcher.get(path)).path("version").asText());
            assertEquals(before, jdbc.sql("SELECT * FROM parcel ORDER BY id").query().listOfRows());
            assertEquals(result, expect(200, dispatcher.post(path + "/releases", input, dispatcher.csrf(), "selected-release")));
            assertEquals("IDEMPOTENCY_KEY_REUSED", expect(409, dispatcher.post(path + "/releases",
                    releaseInput("1", remaining), dispatcher.csrf(), "selected-release")).path("code").asText());
            assertEquals("DRAFT_VERSION_CONFLICT", expect(409, dispatcher.post(path + "/releases", input,
                    dispatcher.csrf(), "stale-release")).path("code").asText());
            var row = jdbc.sql("""
                    SELECT a.authorized_worker_id, a.valid_until, s.ends_at, d.published_at,
                           e.occurred_at, o.committed_at, e.event_type, e.actor_employee_id, d.published_by
                    FROM parcel_authorization a JOIN duty_shift s ON s.id = a.shift_id
                    JOIN plan_release d ON d.id = a.release_id
                    JOIN plan_release_item i ON i.release_id = d.id AND i.parcel_id = a.parcel_id AND i.worker_id = a.authorized_worker_id
                    JOIN parcel_event e ON e.id = i.authorized_event_id AND e.parcel_id = a.parcel_id
                    JOIN operation_receipt o ON o.id = e.operation_receipt_id
                    WHERE d.id = :release AND o.operation_key = 'selected-release'
                    """).param("release", result.path("releaseId").asText()).query((r, i) -> List.of(
                    r.getString("authorized_worker_id"), r.getObject("valid_until", LocalDateTime.class),
                    r.getObject("ends_at", LocalDateTime.class), r.getObject("published_at", LocalDateTime.class),
                    r.getObject("occurred_at", LocalDateTime.class), r.getObject("committed_at", LocalDateTime.class),
                    r.getString("event_type"), r.getString("actor_employee_id"), r.getString("published_by"))).single();
            String published = result.path("publishedAt").asText();
            assertTrue(published.endsWith("+08:00"));
            var at = OffsetDateTime.parse(published).toLocalDateTime();
            var until = OffsetDateTime.parse(result.path("validUntil").asText()).toLocalDateTime();
            assertEquals(List.of(first.path("proposedWorkerId").asText(), until, until, at, at, at,
                    "HOME_PICKUP_AUTHORIZED", plan.path("createdBy").asText(), plan.path("createdBy").asText()), row);
            assertReleaseDelta(counts, 1, 1);
            expect(200, dispatcher.patch(path, Map.of("action", "HOLD", "expectedVersion", "2",
                    "parcelIds", List.of(remaining.path("parcelId").asText()), "reason", "剩余件仍可安排"), dispatcher.csrf()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"agreement", "custody", "parcel-version", "worker", "shift", "area",
            "receipt", "hold", "pending", "missing-snapshot"})
    void rejectsWholeSelectionWhenAPickupConditionChanges(String change) throws Exception {
        String prefix = "00000006" + List.of("agreement", "custody", "parcel-version", "worker", "shift", "area",
                "receipt", "hold", "pending", "missing-snapshot").indexOf(change) + "0";
        try (var dispatcher = login(port, "dispatcher-zhou")) {
            var plan = releaseDraft(dispatcher, releaseBatch(dispatcher, prefix, true));
            String path = planPath(plan);
            var assigned = plan.path("groups").get(0).path("items");
            var first = assigned.get(0);
            var second = "pending".equals(change) ? plan.path("groups").get(1).path("items").get(0) : assigned.get(1);
            String parcel = second.path("parcelId").asText();
            String shift = plan.path("shiftId").asText();
            String worker = second.path("proposedWorkerId").asText();
            var origDate = jdbc.sql("SELECT service_date FROM duty_shift WHERE id = :id").param("id", shift)
                    .query(java.time.LocalDate.class).single();
            var origStart = jdbc.sql("SELECT starts_at FROM duty_shift WHERE id = :id").param("id", shift)
                    .query(LocalDateTime.class).single();
            var end = jdbc.sql("SELECT ends_at FROM duty_shift WHERE id = :id").param("id", shift)
                    .query(LocalDateTime.class).single();
            String version = "0";
            switch (change) {
                case "agreement" -> jdbc.sql("UPDATE delivery_agreement SET version = version + 1 WHERE parcel_id = :id")
                        .param("id", parcel).update();
                case "custody" -> jdbc.sql("UPDATE parcel SET holder_kind = NULL WHERE id = :id").param("id", parcel).update();
                case "parcel-version" -> jdbc.sql("UPDATE parcel SET version = version + 1 WHERE id = :id").param("id", parcel).update();
                case "worker" -> jdbc.sql("""
                        UPDATE shift_member SET duty_status = 'ON_LEAVE' WHERE shift_id = :shift AND worker_id = :worker
                        """).param("shift", shift).param("worker", worker).update();
                case "shift" -> jdbc.sql("""
                        UPDATE duty_shift SET service_date = :day, starts_at = :start, ends_at = :end WHERE id = :id
                        """).param("id", shift).param("day", origDate.minusDays(1))
                        .param("start", origStart.minusDays(1)).param("end", end.minusDays(1)).update();
                case "area" -> jdbc.sql("UPDATE parcel SET address_area_id = NULL WHERE id = :id").param("id", parcel).update();
                case "receipt" -> jdbc.sql("UPDATE inbound_receipt SET voided_at = :now WHERE parcel_id = :id")
                        .param("id", parcel).param("now", BeijingTime.now()).update();
                case "hold" -> {
                    expect(200, dispatcher.patch(path, Map.of("action", "HOLD", "expectedVersion", "0",
                            "parcelIds", List.of(parcel), "reason", "现场留站"), dispatcher.csrf()));
                    version = "1";
                }
                case "missing-snapshot" -> jdbc.sql("UPDATE plan_item SET agreement_version = NULL WHERE plan_id = :plan AND parcel_id = :id")
                        .param("plan", plan.path("id").asText()).param("id", parcel).update();
                case "pending" -> { }
                default -> throw new AssertionError(change);
            }
            try {
                var before = releaseCounts();
                // Both east parcels have the same proposed worker, so a duty/shift conflict identifies the first.
                String waybill = List.of("worker", "shift").contains(change)
                        ? first.path("waybillNo").asText() : second.path("waybillNo").asText();
                var conflict = expect(409, dispatcher.post(path + "/releases", releaseInput(version, first, second),
                        dispatcher.csrf(), "changes-" + change));
                assertTrue(conflict.path("detail").asText().contains(waybill), conflict.toString());
                assertReleaseDelta(before, 0, 0);
                assertEquals(version, expect(200, dispatcher.get(path)).path("version").asText());
            } finally {
                if ("worker".equals(change)) {
                    jdbc.sql("UPDATE shift_member SET duty_status = 'ON_DUTY' WHERE shift_id = :shift AND worker_id = :worker")
                            .param("shift", shift).param("worker", worker).update();
                } else if ("shift".equals(change)) {
                    jdbc.sql("""
                            UPDATE duty_shift SET service_date = :day, starts_at = :start, ends_at = :end WHERE id = :id
                            """).param("id", shift).param("day", origDate)
                            .param("start", origStart).param("end", end).update();
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"same-version", "same-key", "overlapping-drafts"})
    void concurrentReleasesCommitPreciselyOneBatch(String scenario) throws Exception {
        String prefix = switch (scenario) {
            case "same-version" -> "0000000800";
            case "same-key" -> "0000000801";
            default -> "0000000802";
        };
        try (var a = login(port, "dispatcher-zhou"); var b = login(port, "dispatcher-zhou");
             var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            String batch = releaseBatch(a, prefix, false);
            var plan = releaseDraft(a, batch);
            var other = "overlapping-drafts".equals(scenario) ? releaseDraft(b, batch) : plan;
            var items = plan.path("groups").get(0).path("items");
            var csrfA = a.csrf();
            var csrfB = b.csrf();
            String key = scenario + "-a";
            var before = releaseCounts();
            var competingKey = "same-key".equals(scenario) ? key : scenario + "-b";
            var launch = new CountDownLatch(1);
            var left = threads.submit(() -> {
                launch.await();
                return a.post(planPath(plan) + "/releases", releaseInput("0", items.get(0), items.get(1)), csrfA, key);
            });
            var right = threads.submit(() -> {
                launch.await();
                return b.post(planPath(other) + "/releases", releaseInput("0", items.get(1), items.get(0)), csrfB, competingKey);
            });
            launch.countDown();
            var one = left.get(20, TimeUnit.SECONDS);
            var two = right.get(20, TimeUnit.SECONDS);
            if ("same-key".equals(scenario)) {
                assertEquals(expect(200, one), expect(200, two));
            } else {
                var winner = one.statusCode() == 200 ? one : two;
                var loser = winner == one ? two : one;
                expect(200, winner);
                var conflict = expect(409, loser);
                assertEquals("same-version".equals(scenario) ? "DRAFT_VERSION_CONFLICT" : "HOME_PICKUP_UNAVAILABLE",
                        conflict.path("code").asText());
            }
            assertReleaseDelta(before, 1, 2);
        }
    }

    @Test
    void rollsBackWhenWritingTheSecondAuthorizationEventFails() throws Exception {
        try (var dispatcher = login(port, "dispatcher-zhou")) {
            var plan = releaseDraft(dispatcher, releaseBatch(dispatcher, "0000000840", false));
            var items = plan.path("groups").get(0).path("items");
            var before = releaseCounts();
            var input = releaseInput("0", items.get(0), items.get(1));
            long second = items.get(1).path("parcelId").asLong();
            jdbc.sql("""
                    ALTER TABLE parcel_event ADD CONSTRAINT fail_second_release_event
                    CHECK (event_type <> 'HOME_PICKUP_AUTHORIZED' OR parcel_id <> %d)
                    """.formatted(second)).update();
            try {
                expect(500, dispatcher.post(planPath(plan) + "/releases", input, dispatcher.csrf(), "rollback-release"));
                assertReleaseDelta(before, 0, 0);
                assertEquals("0", expect(200, dispatcher.get(planPath(plan))).path("version").asText());
            } finally {
                jdbc.sql("ALTER TABLE parcel_event DROP CHECK fail_second_release_event").update();
            }
            expect(200, dispatcher.post(planPath(plan) + "/releases", input, dispatcher.csrf(), "rollback-release"));
            assertReleaseDelta(before, 1, 2);
        }
    }

    @Test
    void rejectsMalformedSelectionsAndChecksCurrentAccessBeforeReplay() throws Exception {
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, login_name, password_hash, role_code, worker_id, must_change_password)
                SELECT a.unit_id, 'release-courier', a.password_hash, 'NETWORK_COURIER', w.id, FALSE
                FROM employee_account a JOIN worker_profile w ON w.unit_id = a.unit_id AND w.worker_no = 'courier-chen'
                WHERE a.login_name = 'operator-xu'
                """).update();
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu");
             var courier = login(port, "release-courier"); var foreign = login(port, "dispatcher-other")) {
            var plan = releaseDraft(dispatcher, releaseBatch(dispatcher, "0000000870", false));
            var first = plan.path("groups").get(0).path("items").get(0);
            var input = releaseInput("0", first);
            String path = planPath(plan) + "/releases";
            String key = "release-current-access";
            var before = releaseCounts();
            expect(400, dispatcher.post(path, input, dispatcher.csrf()));
            expect(400, dispatcher.post(path, releaseInput("0"), dispatcher.csrf(), key));
            expect(400, dispatcher.post(path, releaseInput("0", first, first), dispatcher.csrf(), key));
            expect(400, dispatcher.post(path, Map.of("expectedVersion", "0", "items",
                    List.of(Map.of("parcelId", 99, "expectedParcelVersion", "0"))), dispatcher.csrf(), key));
            expect(403, dispatcher.post(path, input, null, key));
            expect(404, foreign.post(path, input, foreign.csrf(), key));
            expect(403, operator.post(path, input, operator.csrf(), key));
            expect(403, courier.post(path, input, courier.csrf(), key));
            assertReleaseDelta(before, 0, 0);
            expect(200, dispatcher.post(path, input, dispatcher.csrf(), key));
            var csrf = dispatcher.csrf();
            String account = plan.path("createdBy").asText();
            String unit = jdbc.sql("SELECT CAST(unit_id AS CHAR) FROM employee_account WHERE id = :id")
                    .param("id", account).query(String.class).single();
            jdbc.sql("""
                    UPDATE employee_account SET unit_id = (SELECT id FROM org_unit WHERE code = 'OTHER-DEMO')
                    WHERE id = :id
                    """).param("id", account).update();
            try {
                assertEquals("SESSION_EXPIRED", expect(401, dispatcher.post(path, input, csrf, key)).path("code").asText());
                try (var moved = login(port, "dispatcher-zhou")) {
                    expect(404, moved.post(path, input, moved.csrf(), key));
                }
            } finally {
                jdbc.sql("UPDATE employee_account SET unit_id = :unit WHERE id = :id").param("unit", unit).param("id", account).update();
            }
            assertReleaseDelta(before, 1, 1);
        }
    }

    private Map<String, ?> releaseInput(String version, JsonNode... items) {
        return Map.of("expectedVersion", version, "items", List.of(items).stream().map(item -> Map.of(
                "parcelId", item.path("parcelId").asText(), "expectedParcelVersion", item.path("parcelVersion").asText())).toList());
    }

    private String planPath(JsonNode plan) {
        return PLANS + "/" + plan.path("id").asText();
    }

    private List<Long> releaseCounts() {
        return jdbc.sql("""
                SELECT (SELECT COUNT(*) FROM plan_release), (SELECT COUNT(*) FROM plan_release_item),
                       (SELECT COUNT(*) FROM parcel_authorization),
                       (SELECT COUNT(*) FROM parcel_event WHERE event_type = 'HOME_PICKUP_AUTHORIZED'),
                       (SELECT COUNT(*) FROM operation_receipt WHERE command = 'HOME_PICKUP_RELEASE')
                """).query((row, index) -> List.of(row.getLong(1), row.getLong(2), row.getLong(3),
                row.getLong(4), row.getLong(5))).single();
    }

    private void assertReleaseDelta(List<Long> before, long batches, long items) {
        assertEquals(List.of(before.get(0) + batches, before.get(1) + items, before.get(2) + items,
                before.get(3) + items, before.get(4) + batches), releaseCounts());
    }

    @Test
    void listsRecentDraftsScopedToOwnNetwork() throws Exception {
        try (var dispatcher = login(port, "dispatcher-zhou"); var foreign = login(port, "dispatcher-other")) {
            var plan = releaseDraft(dispatcher, releaseBatch(dispatcher, "0000000990", true));
            String planId = plan.path("id").asText();
            var recent = expect(200, dispatcher.get(PLANS + "?limit=10"));
            assertTrue(recent.isArray());
            var found = recent.valueStream().filter(node -> planId.equals(node.path("id").asText()))
                    .findFirst().orElseThrow();
            assertEquals(plan.path("batchNumber").asText(), found.path("batchNumber").asText());
            assertTrue(found.path("total").asInt() >= 1);
            assertEquals(found.path("total").asInt(), found.path("assigned").asInt() + found.path("pending").asInt());
            var foreignRecent = expect(200, foreign.get(PLANS + "?limit=50"));
            assertTrue(foreignRecent.valueStream().noneMatch(node -> planId.equals(node.path("id").asText())));
            expect(400, dispatcher.get(PLANS + "?limit=0"));
        }
    }

    private String releaseBatch(AuthHttpClient dispatcher, String prefix, boolean includePendingAndHold) throws Exception {
        var parcels = new ArrayList<Map<String, String>>();
        for (int i = 1; i <= (includePendingAndHold ? 3 : 2); i++) {
            parcels.add(Map.of("waybillNo", prefix + i, "street", "演示东路", "community", "草案样例小区"));
        }
        if (includePendingAndHold) parcels.add(Map.of("waybillNo", prefix + 4));
        String id = expect(201, dispatcher.post(BATCHES, manifest("RELEASE-" + prefix, parcels),
                dispatcher.csrf())).path("id").asText();
        try (var operator = login(port, "operator-xu")) {
            for (var parcel : parcels) {
                String waybill = parcel.get("waybillNo");
                expect(201, operator.post(BATCHES + "/" + id + "/receipts", Map.of("waybillNo", waybill),
                        operator.csrf(), "release-receipt-" + waybill));
                confirmHome(jdbc, waybill);
            }
        }
        return id;
    }

    private String ensureReleaseShift() {
        var now = BeijingTime.now();
        return jdbc.sql("""
                SELECT CAST(id AS CHAR) FROM duty_shift WHERE code = 'RELEASE'
                """).query(String.class).optional().orElseGet(() -> {
            jdbc.sql("""
                    INSERT INTO duty_shift (unit_id, service_date, code, starts_at, ends_at)
                    SELECT unit_id, :day, 'RELEASE', :start, :end FROM duty_shift WHERE id = :id
                    """).param("day", now.toLocalDate()).param("start", now.minusMinutes(5))
                    .param("end", now.plusHours(1)).param("id", shiftId).update();
            String created = jdbc.sql("SELECT CAST(id AS CHAR) FROM duty_shift WHERE code = 'RELEASE'")
                    .query(String.class).single();
            jdbc.sql("""
                    INSERT INTO shift_member (shift_id, worker_id, duty_status)
                    SELECT :created, worker_id, duty_status FROM shift_member WHERE shift_id = :original
                    """).param("created", created).param("original", shiftId).update();
            return created;
        });
    }

    private JsonNode releaseDraft(AuthHttpClient dispatcher, String batch) throws Exception {
        String shift = ensureReleaseShift();
        var now = BeijingTime.now();
        return expect(201, dispatcher.post(PLANS, Map.of("batchId", batch, "shiftId", shift,
                "at", BeijingTime.fromDatabase(now).toString()), dispatcher.csrf()));
    }

    @Test
    void savesPlanAndReloadsOriginalGroupsOwnershipAndBeijingTimes() throws Exception {
        try (var dispatcher = login(port, "dispatcher-zhou"); var foreign = login(port, "dispatcher-other");
             var operator = login(port, "operator-xu")) {
            var before = fulfillment();
            var response = dispatcher.post(PLANS, input(), dispatcher.csrf());
            var plan = expect(201, response);
            String path = PLANS + "/" + plan.path("id").asText();
            assertEquals("/api/v1" + path, response.headers().firstValue("Location").orElseThrow());
            assertEquals(plan, expect(200, dispatcher.get(path)));
            expect(404, foreign.get(path));
            expect(403, operator.get(path));

            assertEquals("PLANNING-REAL-2026-11-25-AM", plan.path("batchNumber").asText());
            assertEquals("0", plan.path("version").asText());
            assertEquals("DRAFT", plan.path("status").asText());
            assertTrue(plan.path("createdAt").asText().endsWith("+08:00"));
            assertEquals(OffsetDateTime.parse(AT), OffsetDateTime.parse(plan.path("evaluatedAt").asText()));
            assertEquals(LocalDateTime.parse("2026-11-25T08:00:00"), jdbc.sql(
                    "SELECT evaluated_at FROM delivery_plan WHERE id = :id")
                    .param("id", plan.path("id").asText()).query(LocalDateTime.class).single());
            assertEquals(2, plan.path("total").asInt());
            assertEquals(1, plan.path("assigned").asInt());
            assertEquals(1, plan.path("pending").asInt());

            var groups = plan.path("groups");
            assertEquals("东片区", groups.get(0).path("areaName").asText());
            var first = groups.get(0).path("items").get(0);
            assertEquals("000726030001", first.path("waybillNo").asText());
            assertEquals("陈立", first.path("proposedWorkerName").asText());
            var pending = groups.get(1).path("items").get(0);
            assertEquals("000726030002", pending.path("waybillNo").asText());
            assertTrue(pending.path("proposedWorkerId").isNull());
            assertEquals("AREA_UNCONFIRMED", pending.path("pendingReason").asText());
            assertEquals(2, jdbc.sql("SELECT COUNT(*) FROM plan_item WHERE plan_id = :id")
                    .param("id", plan.path("id").asText()).query(Integer.class).single());
            assertEquals(first.path("parcelVersion").asText(), jdbc.sql("""
                    SELECT CAST(i.parcel_version AS CHAR) FROM plan_item i JOIN parcel p ON p.id = i.parcel_id
                    WHERE i.plan_id = :id AND p.waybill_no = '000726030001'
                    """).param("id", plan.path("id").asText()).query(String.class).single());
            assertEquals(plan.path("createdBy").asText(), jdbc.sql("""
                    SELECT CAST(e.id AS CHAR) FROM delivery_plan d JOIN employee_account e ON e.id = d.created_by
                    WHERE d.id = :id AND e.login_name = 'dispatcher-zhou'
                    """).param("id", plan.path("id").asText()).query(String.class).single());
            assertEquals(before, fulfillment());
        }
    }

    @Test
    void savesAndReopensValidLocalShiftWithNoMembers() throws Exception {
        jdbc.sql("""
                INSERT INTO duty_shift (unit_id, service_date, code, starts_at, ends_at)
                SELECT unit_id, service_date, 'EMPTY', starts_at, ends_at FROM duty_shift WHERE id = :id
                """).param("id", shiftId).update();
        String emptyShiftId = jdbc.sql("""
                SELECT id FROM duty_shift WHERE code = 'EMPTY'
                """).query(String.class).single();
        try (var dispatcher = login(port, "dispatcher-zhou")) {
            var before = fulfillment();
            var input = Map.of("batchId", batchId, "shiftId", emptyShiftId, "at", AT);
            var plan = expect(201, dispatcher.post(PLANS, input, dispatcher.csrf()));
            var id = plan.path("id").asText();
            assertEquals(plan, expect(200, dispatcher.get(PLANS + "/" + id)));
            assertEquals(emptyShiftId, plan.path("shiftId").asText());
            assertEquals("0", plan.path("version").asText());
            assertEquals(2, plan.path("total").asInt());
            assertEquals(0, plan.path("assigned").asInt());
            assertEquals(2, plan.path("pending").asInt());
            var item = plan.path("groups").get(0).path("items").get(0);
            assertEquals("000726030001", item.path("waybillNo").asText());
            assertTrue(item.path("proposedWorkerId").isNull());
            assertEquals("REGULAR_WORKER_UNAVAILABLE", item.path("pendingReason").asText());
            assertEquals(2, jdbc.sql("SELECT COUNT(*) FROM plan_item WHERE plan_id = :id AND proposed_worker_id IS NULL")
                    .param("id", id).query(Integer.class).single());
            assertEquals(0, jdbc.sql("SELECT version FROM delivery_plan WHERE id = :id")
                    .param("id", id).query(Integer.class).single());
            assertEquals(before, fulfillment());

            var choices = expect(200, dispatcher.get(PLANS + "/eligible-shifts?at=2026-11-25T08:00:00%2B08:00"))
                    .path("items").findValues("shiftId").stream().map(value -> value.asText()).toList();
            assertEquals(List.of(shiftId, emptyShiftId), choices);
        }
    }

    @Test
    void rejectsWrongRoleCsrfForeignResourcesAndShiftEndWithoutSaving() throws Exception {
        try (var dispatcher = login(port, "dispatcher-zhou"); var foreign = login(port, "dispatcher-other");
             var operator = login(port, "operator-xu"); var station = login(port, "station-leader-a")) {
            int plansBefore = planCount();
            var before = fulfillment();
            expect(403, dispatcher.post(PLANS, input(), null));
            expect(403, operator.post(PLANS, input(), operator.csrf()));
            expect(403, station.post(PLANS, input(), station.csrf()));
            var wrongBatch = expect(404, foreign.post(PLANS, input(), foreign.csrf()));
            assertEquals("INBOUND_BATCH_NOT_FOUND", wrongBatch.path("code").asText());
            var wrongSite = expect(404, dispatcher.post(PLANS, Map.of("batchId", batchId, "shiftId", foreignShiftId, "at", AT),
                    dispatcher.csrf()));
            assertEquals("PLANNING_SHIFT_NOT_FOUND", wrongSite.path("code").asText());
            expect(404, dispatcher.post(PLANS, Map.of("batchId", batchId, "shiftId", shiftId,
                    "at", "2026-11-26T08:00:00+08:00"), dispatcher.csrf()));
            assertEquals(plansBefore, planCount());
            assertEquals(before, fulfillment());
        }
    }

    @Test
    void rollsBackPlanAndPreviouslyInsertedItemWhenAnotherItemFails() throws Exception {
        int plansBefore = planCount();
        int itemsBefore = jdbc.sql("SELECT COUNT(*) FROM plan_item").query(Integer.class).single();
        var before = fulfillment();
        long lastPlan = jdbc.sql("SELECT COALESCE(MAX(id), 0) FROM delivery_plan").query(Long.class).single();
        jdbc.sql("""
                ALTER TABLE plan_item ADD CONSTRAINT fail_second_draft_item
                    CHECK (plan_id <= %d OR reason_code <> 'AREA_UNCONFIRMED')
                """.formatted(lastPlan)).update();
        try (var dispatcher = login(port, "dispatcher-zhou")) {
            expect(500, dispatcher.post(PLANS, input(), dispatcher.csrf()));
            assertEquals(plansBefore, planCount());
            assertEquals(itemsBefore, jdbc.sql("SELECT COUNT(*) FROM plan_item").query(Integer.class).single());
            assertEquals(before, fulfillment());
        } finally {
            jdbc.sql("ALTER TABLE plan_item DROP CHECK fail_second_draft_item").update();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsAParcelOrAgreementThatChangesBetweenPrepareAndSave(boolean agreementChanged) throws Exception {
        int plansBefore = planCount();
        var before = fulfillment();
        String sourceChange = agreementChanged
                ? """
                        UPDATE delivery_agreement a JOIN parcel p ON p.id = a.parcel_id
                        SET a.superseded_at = '2026-11-25 08:01:00'
                        WHERE p.waybill_no = '000726030001' AND a.superseded_at IS NULL
                        """
                : "UPDATE parcel SET version = version + 1 WHERE waybill_no = '000726030001'";
        // Change the selected source after the draft header insert, before the write reads the prepared items.
        String database = jdbc.sql("SELECT DATABASE()").query(String.class).single();
        var mysql = TestcontainersConfiguration.sharedMysql();
        var trigger = mysql.execInContainer("env", "MYSQL_PWD=" + mysql.getPassword(), "mysql", "-uroot",
                "--database=" + database, "-e",
                "CREATE TRIGGER change_prepared_item AFTER INSERT ON delivery_plan FOR EACH ROW " + sourceChange);
        assertEquals(0, trigger.getExitCode(), trigger.getStderr());
        try (var dispatcher = login(port, "dispatcher-zhou")) {
            var conflict = expect(409, dispatcher.post(PLANS, input(), dispatcher.csrf()));
            assertEquals("DRAFT_PARCEL_CHANGED", conflict.path("code").asText());
            assertEquals(plansBefore, planCount());
            assertEquals(before, fulfillment());
            assertEquals(1, jdbc.sql("""
                    SELECT COUNT(*) FROM delivery_agreement a JOIN parcel p ON p.id = a.active_parcel_id
                    WHERE p.waybill_no = '000726030001'
                    """).query(Integer.class).single());
        } finally {
            jdbc.sql("DROP TRIGGER change_prepared_item").update();
        }
    }

    @Test
    void plansANewBatchAfterItsConfirmedHomeParcelIsReceived() throws Exception {
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu")) {
            String waybill = "000007002065";
            ensureReleaseShift();
            String batchNo = "PLANNING-SECOND-MANIFEST";
            String batch = expect(201, dispatcher.post(BATCHES, manifest(batchNo, List.of(
                    Map.of("waybillNo", waybill, "street", "演示东路", "community", "草案样例小区"))),
                    dispatcher.csrf())).path("id").asText();
            confirmHome(jdbc, waybill);
            var input = Map.of("batchId", batch, "shiftId", shiftId, "at", AT);
            int before = planCount();
            assertEquals("NO_DRAFT_ITEMS",
                    expect(409, dispatcher.post(PLANS, input, dispatcher.csrf())).path("code").asText());
            assertEquals(before, planCount());

            expect(201, operator.post(BATCHES + "/" + batch + "/receipts", Map.of("waybillNo", waybill),
                    operator.csrf(), "planning-second-manifest"));
            // V30: a pre-confirmed HOME parcel received into an area with an on-duty regular courier is auto-authorized.
            assertEquals("NO_DRAFT_ITEMS",
                    expect(409, dispatcher.post(PLANS, input, dispatcher.csrf())).path("code").asText());
            assertEquals(1, jdbc.sql("""
                    SELECT COUNT(*) FROM parcel p JOIN parcel_authorization a ON a.parcel_id = p.id
                    WHERE p.waybill_no = :waybill AND a.kind = 'HOME_PICKUP'
                      AND a.status = 'ACTIVE' AND a.auto_operation_id IS NOT NULL
                    """).param("waybill", waybill).query(Integer.class).single());

            // A parcel received before HOME confirmation enters the draft once confirmed.
            String manualWaybill = "000007002066";
            String manualBatchNo = "PLANNING-SECOND-MANUAL";
            String manualBatch = expect(201, dispatcher.post(BATCHES, manifest(manualBatchNo, List.of(
                    Map.of("waybillNo", manualWaybill, "street", "演示东路", "community", "草案样例小区"))),
                    dispatcher.csrf())).path("id").asText();
            expect(201, operator.post(BATCHES + "/" + manualBatch + "/receipts", Map.of("waybillNo", manualWaybill),
                    operator.csrf(), "planning-second-manual"));
            confirmHome(jdbc, manualWaybill);
            var plan = expect(201, dispatcher.post(PLANS, Map.of("batchId", manualBatch, "shiftId", shiftId, "at", AT),
                    dispatcher.csrf()));
            assertEquals(manualBatchNo, plan.path("batchNumber").asText());
            assertEquals(List.of(manualWaybill), plan.findValues("waybillNo").stream().map(value -> value.asText()).toList());
            assertEquals(1, plan.path("assigned").asInt());
        }
    }

    static void confirmHome(JdbcClient jdbc, String waybill) {
        jdbc.sql("""
                INSERT INTO delivery_agreement
                    (parcel_id, method, home_address, confirmation_source, confirmed_at)
                SELECT id, 'HOME', '合成上门地址', 'SYNTHETIC', '2026-11-25 08:00:00'
                FROM parcel WHERE waybill_no = :waybill
                """).param("waybill", waybill).update();
    }

    private Map<String, String> input() {
        return Map.of("batchId", batchId, "shiftId", shiftId, "at", AT);
    }

    private int planCount() {
        return jdbc.sql("SELECT COUNT(*) FROM delivery_plan").query(Integer.class).single();
    }

    private List<Map<String, Object>> fulfillment() {
        return jdbc.sql("""
                SELECT p.waybill_no, p.stage, p.holder_kind, p.holder_unit_id, p.version,
                       (SELECT COUNT(*) FROM inbound_receipt r WHERE r.parcel_id = p.id) AS receipts,
                       (SELECT COUNT(*) FROM parcel_event e WHERE e.parcel_id = p.id) AS events
                FROM parcel p WHERE p.waybill_no LIKE '00072603%' ORDER BY p.waybill_no
                """).query().listOfRows();
    }
}
