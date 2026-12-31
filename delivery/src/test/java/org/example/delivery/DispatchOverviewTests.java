package org.example.delivery;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.example.delivery.time.BeijingTime;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;

import static org.example.delivery.AuthHttpClient.expect;
import static org.example.delivery.InboundBatchTests.activate;
import static org.example.delivery.InboundBatchTests.login;
import static org.example.delivery.InboundBatchTests.manifest;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("identity-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "delivery.demo.temporary-password=Demo-Temporary-001")
class DispatchOverviewTests {
    private static final String OVERVIEW = "/staff/dashboard/overview";
    private static final String PARCELS = "/staff/parcels";
    private static final String BATCHES = "/staff/inbound-batches";

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;

    @Test
    void overviewAndDrilldownsReadTheSameNetworkFactsAcrossPagesAndDays() throws Exception {
        jdbc.sql("""
                INSERT INTO employee (network_id, unit_id, login_name, password_hash, role_code,
                                      login_status, must_change_password, session_version)
                SELECT other.network_id, other.unit_id, 'c-other-operator', own.password_hash, 'NETWORK_OPERATOR', 'ACTIVE', TRUE, 0
                FROM employee own JOIN employee other ON other.login_name='dispatcher-other'
                WHERE own.login_name='operator-xu'
                """).update();
        for (String account : List.of("dispatcher-zhou", "operator-xu", "dispatcher-other", "station-leader-a",
                "c-other-operator")) {
            activate(port, account);
        }
        LocalDate today = BeijingTime.now().toLocalDate();
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu");
             var other = login(port, "dispatcher-other"); var station = login(port, "station-leader-a");
             var otherOperator = login(port, "c-other-operator"); var anonymous = new AuthHttpClient(port)) {
            var empty = expect(200, dispatcher.get(OVERVIEW));
            assertTrue(empty.path("workQueue").isEmpty());
            empty.path("current").forEach(card ->
                    assertFalse("PENDING_STATION_RETURN".equals(card.at("/filter/displayState").asText())));
            assertTrue(expect(200, operator.get(OVERVIEW)).path("workers").isEmpty());
            for (String section : List.of("current", "today")) {
                assertFalse(empty.path(section).isEmpty());
                empty.path(section).forEach(card -> assertEquals(0, card.path("count").asInt()));
            }
            expect(401, anonymous.get(OVERVIEW));
            expect(403, station.get(OVERVIEW));

            for (int batch = 0; batch < 2; batch++) {
                var input = new ArrayList<Map<String, String>>();
                for (int i = 0; i < 20; i++) input.add(Map.of("waybillNo", "C-" + batch + "-" + i));
                String id = expect(201, dispatcher.post(BATCHES, manifest("C-OVERVIEW-" + batch, input),
                        dispatcher.csrf())).path("id").asText();
                for (var item : input) {
                    expect(201, operator.post(BATCHES + "/" + id + "/receipts", item, operator.csrf(),
                            item.get("waybillNo")));
                }
                if (batch == 1) {
                    String filter = PARCELS + "?status=PENDING_AREA&batchId=" + id;
                    var scoped = expect(200, dispatcher.get(filter));
                    assertEquals(20, scoped.path("total").asInt());
                    for (var row : scoped.path("items")) assertTrue(row.path("waybillNo").asText().startsWith("C-1-"));
                    assertEquals(0, expect(200, other.get(filter)).path("total").asInt());
                }
            }
            String foreign = expect(201, other.post(BATCHES, Map.of("targetNetworkCode", "OTHER-DEMO",
                    "sourceBatchNo", "C-FOREIGN", "parcels", List.of(Map.of("waybillNo", "C-0-0"))),
                    other.csrf())).path("id").asText();
            expect(201, otherOperator.post(BATCHES + "/" + foreign + "/receipts", Map.of("waybillNo", "C-0-0"),
                    otherOperator.csrf(), "c-outside"));

            assertEquals(40, expect(200, dispatcher.get(PARCELS + "?displayState=IN_STATION")).path("total").asInt());
            var ids = new HashSet<String>();
            for (int page = 1; page <= 3; page++) {
                var result = expect(200, dispatcher.get(PARCELS + "?displayState=IN_STATION&pageSize=17&page=" + page));
                assertEquals(40, result.path("total").asInt());
                result.path("items").forEach(item -> assertTrue(ids.add(item.path("parcelId").asText())));
            }
            assertEquals(40, ids.size());
            setReceiptTime("C-0-0", today.atStartOfDay().minusNanos(1000));
            setReceiptTime("C-0-1", today.atStartOfDay());
            setReceiptTime("C-0-2", today.plusDays(1).atStartOfDay());
            var voided = expect(200, dispatcher.get(PARCELS + "?waybillNo=C-0-3"));
            String receipt = jdbc.sql("SELECT id FROM inbound_receipt WHERE active_parcel_id=:id")
                    .param("id", voided.path("parcelId").asText()).query(String.class).single();
            String version = expect(200, dispatcher.get("/staff/inbound-receipts/" + receipt))
                    .path("parcelVersion").asText();
            expect(200, dispatcher.post("/staff/inbound-receipts/" + receipt + "/voids",
                    Map.of("reason", "错录", "expectedVersion", version), dispatcher.csrf(), "c-void"));

            String pending = parcelId(dispatcher, "C-0-4");
            String returned = parcelId(dispatcher, "C-0-5");
            String todayHome = parcelId(dispatcher, "C-0-6");
            String yesterdayHome = parcelId(dispatcher, "C-0-7");
            String newerPending = parcelId(dispatcher, "C-0-8");
            String futureHome = parcelId(dispatcher, "C-0-9");
            String unknown = parcelId(dispatcher, "C-0-10");
            jdbc.sql("""
                    UPDATE parcel p JOIN employee w ON w.unit_id=p.network_id AND w.employee_no='courier-chen'
                    SET p.stage='PENDING_STATION_RETURN', p.holder_kind='WORKER', p.holder_unit_id=NULL,
                        p.holder_employee_id=w.id
                    WHERE p.id IN (:ids)
                    """).param("ids", List.of(pending, newerPending)).update();
            jdbc.sql("UPDATE parcel SET stage='PENDING_STATION_RETURN' WHERE id=:id").param("id", unknown).update();
            setReceiptTime("C-0-4", today.minusDays(1).atTime(18, 0));
            jdbc.sql("UPDATE parcel_event SET occurred_at=:when WHERE parcel_id=:id AND event_type='INBOUND_RECEIVED'")
                    .param("when", today.minusDays(1).atTime(18, 0)).param("id", pending).update();
            event(pending, "DELIVERY_FAILED", "operator-xu", today.minusDays(1).atTime(22, 0), "old-return");
            event(newerPending, "DELIVERY_FAILED", "operator-xu", BeijingTime.now(), "new-return");
            event(pending, "FOREIGN_EVENT", "c-other-operator", today.atStartOfDay(), "foreign-event");
            event(pending, "INTERCEPT_REFUND", "operator-xu", today.atStartOfDay(), "internal-event");
            jdbc.sql("UPDATE parcel SET stage='STATION_RETURNED' WHERE id=:id").param("id", returned).update();
            event(returned, "STATION_RETURN_RECEIVED", "operator-xu", today.atStartOfDay(), "received-return");
            jdbc.sql("""
                    UPDATE parcel SET stage='DELIVERED', holder_kind='RECIPIENT', holder_unit_id=NULL
                    WHERE id IN (:ids)
                    """).param("ids", List.of(todayHome, yesterdayHome, futureHome)).update();
            signoff(todayHome, today.atStartOfDay(), "home-at-midnight");
            signoff(todayHome, today.atStartOfDay().plusSeconds(1), "duplicate-home-fact");
            signoff(yesterdayHome, today.atStartOfDay().minusNanos(1000), "home-yesterday");
            signoff(futureHome, today.plusDays(1).atStartOfDay(), "home-next-day");

            // V42 current problems: a held blocked parcel, a physically returned parcel, a resolved one,
            // and a duplicate-open anomaly (one queue row per parcel). The foreign issue must stay isolated.
            String blocked = parcelId(dispatcher, "C-0-11");
            String problemReturned = parcelId(dispatcher, "C-0-12");
            String resolved = parcelId(dispatcher, "C-0-13");
            jdbc.sql("""
                    UPDATE parcel p JOIN employee w ON w.unit_id=p.network_id AND w.employee_no='courier-chen'
                    SET p.stage='OUT_FOR_DELIVERY', p.holder_kind='WORKER', p.holder_unit_id=NULL,
                        p.holder_employee_id=w.id, p.assigned_employee_id=w.id WHERE p.id=:id
                    """).param("id", blocked).update();
            jdbc.sql("UPDATE parcel_event SET occurred_at=:when WHERE parcel_id=:id")
                    .param("when", today.minusDays(1).atTime(20, 0)).param("id", blocked).update();
            event(blocked, "COURIER_PICKED_UP", "operator-xu", today.minusDays(1).atTime(20, 30), "current-pickup");
            event(blocked, "DELIVERY_FAILED", "operator-xu", today.minusDays(1).atTime(21, 0), "current-block");
            event(problemReturned, "COURIER_LOAD_RETURNED", "operator-xu", BeijingTime.now(), "current-return");
            addProblem(blocked, "OPEN", today.minusDays(1).atTime(21, 0));
            addProblem(blocked, "OPEN", today.minusDays(1).atTime(21, 1));
            addProblem(problemReturned, "OPEN", BeijingTime.now());
            addProblem(resolved, "RESOLVED", BeijingTime.now());
            String quarantined = parcelId(dispatcher, "C-0-14");
            jdbc.sql("UPDATE parcel SET stage='QUARANTINED' WHERE id=:id").param("id", quarantined).update();
            event(quarantined, "INBOUND_QUARANTINED", "operator-xu", BeijingTime.now().plusSeconds(1), "queue-quarantine");
            addProblem(parcelId(other, "C-0-0"), "OPEN", BeijingTime.now());

            var overview = expect(200, dispatcher.get(OVERVIEW));
            assertEquals(today.toString(), overview.path("businessDate").asText());
            assertTrue(overview.path("asOf").asText().endsWith("+08:00"));
            for (String section : List.of("current", "today")) {
                for (var card : overview.path(section)) {
                    StringBuilder query = new StringBuilder("?pageSize=1");
                    card.path("filter").properties().forEach(entry -> {
                        if (!entry.getValue().isNull()) query.append('&').append(entry.getKey()).append('=')
                                .append(entry.getValue().asText());
                    });
                    var result = expect(200, dispatcher.get(PARCELS + query));
                    assertEquals(card.path("count").asLong(), result.path("total").asLong(), query.toString());
                }
            }
            assertEquals(36, overview.at("/today/0/count").asInt());
            assertEquals(1, overview.at("/today/1/count").asInt());
            assertEquals(3, overview.path("workQueue").size());
            assertEquals("C-0-11", overview.at("/workQueue/0/waybillNo").asText());
            assertEquals("DELIVERY_PROBLEM", overview.at("/workQueue/0/queueKind").asText());
            assertEquals("OUT_FOR_DELIVERY", overview.at("/workQueue/0/displayState").asText());
            assertEquals("WORKER", overview.at("/workQueue/0/holder/kind").asText());
            assertFalse(overview.at("/workQueue/0/holder/name").asText().isBlank());
            assertEquals("DELIVERY_FAILED", overview.at("/workQueue/0/lastEventType").asText());
            assertEquals("C-0-12", overview.at("/workQueue/1/waybillNo").asText());
            assertEquals("DELIVERY_PROBLEM", overview.at("/workQueue/1/queueKind").asText());
            assertEquals("IN_STATION", overview.at("/workQueue/1/displayState").asText());
            assertEquals("NETWORK", overview.at("/workQueue/1/holder/kind").asText());
            assertEquals("COURIER_LOAD_RETURNED", overview.at("/workQueue/1/lastEventType").asText());
            assertEquals("C-0-14", overview.at("/workQueue/2/waybillNo").asText());
            assertEquals("QUARANTINE", overview.at("/workQueue/2/queueKind").asText());
            var foreignOverview = expect(200, other.get(OVERVIEW));
            assertEquals(1, foreignOverview.path("workQueue").size());
            assertEquals("C-0-0", foreignOverview.at("/workQueue/0/waybillNo").asText());
            var history = exact(dispatcher, "C-0-4");
            assertEquals("PENDING_STATION_RETURN", history.path("displayState").asText());
            assertEquals(2, history.path("events").size());
            assertEquals("INBOUND_RECEIVED", history.at("/events/0/type").asText());
            assertEquals("DELIVERY_FAILED", history.at("/events/1/type").asText());
            assertEquals("NETWORK", exact(dispatcher, "C-0-5").at("/holder/kind").asText());
            assertEquals(1, expect(200, dispatcher.get(PARCELS + "?q=C-0-5&status=IN_STATION")).path("total").asInt());
            assertEquals(0, expect(200, dispatcher.get(PARCELS + "?q=C-0-5&displayState=IN_STATION")).path("total").asInt());
            assertEquals(1, expect(200, dispatcher.get(PARCELS + "?displayState=STATION_RETURNED")).path("total").asInt());
            assertEquals(unknown, expect(200, dispatcher.get(PARCELS + "?displayState=UNKNOWN"))
                    .at("/items/0/parcelId").asText());
            assertEquals(1, expect(200, other.get(OVERVIEW)).at("/today/0/count").asInt());
            expect(404, other.get(PARCELS + "?waybillNo=C-0-4"));
            expect(400, dispatcher.get(PARCELS + "?displayState=FAKE"));
            expect(400, dispatcher.get(PARCELS + "?activity=RECEIVED"));
            expect(400, dispatcher.get(PARCELS + "?activity=RECEIVED&businessDate=2026-02-30"));
            explainQueries(today);
        }
    }

    private void explainQueries(LocalDate date) throws ClassNotFoundException {
        var type = Class.forName("org.example.delivery.fulfillment.WaybillLookup");
        var unit = jdbc.sql("SELECT id FROM org_unit WHERE code='JIANGAN-DEMO'").query(Long.class).single();
        for (String field : List.of("OVERVIEW_COUNTS", "OVERVIEW_QUEUE")) {
            String sql = (String) ReflectionTestUtils.getField(type, field);
            assertNotNull(sql);
            var query = jdbc.sql("EXPLAIN ANALYZE " + sql).param("unit", unit);
            if ("OVERVIEW_COUNTS".equals(field)) {
                query.param("start", date.atStartOfDay()).param("end", date.plusDays(1).atStartOfDay());
            }
            String plan = query.query(String.class).single();
            assertTrue(plan.contains("actual time"));
            System.out.println(field + System.lineSeparator() + plan);
        }
    }

    private static JsonNode exact(AuthHttpClient dispatcher, String waybill) throws Exception {
        return expect(200, dispatcher.get(PARCELS + "?waybillNo=" + waybill));
    }

    private static String parcelId(AuthHttpClient dispatcher, String waybill) throws Exception {
        return exact(dispatcher, waybill).path("parcelId").asText();
    }

    private void signoff(String parcel, LocalDateTime when, String key) {
        String kind = "DELIVERED_TO_RECIPIENT";
        long event = event(parcel, kind, "operator-xu", when, key);
        jdbc.sql("""
                INSERT INTO delivery_action (network_id, parcel_id, event_id, row_kind, action_kind, occurred_at)
                SELECT network_id, id, :event, 'RESULT', :kind, :when FROM parcel WHERE id=:parcel
                """).param("parcel", parcel).param("event", event).param("kind", kind).param("when", when).update();
    }

    private long event(String parcel, String type, String actor, LocalDateTime when, String key) {
        var operation = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO operation_receipt (actor_type, actor_id, command, operation_key, request_hash, committed_at)
                SELECT 'EMPLOYEE', id, 'OVERVIEW-TEST', :key, UNHEX(SHA2(:key, 256)), :when
                FROM employee WHERE login_name=:actor
                """).param("key", key).param("actor", actor).param("when", when).update(operation, "id");
        var event = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO parcel_event (parcel_id, event_type, actor_employee_id, actor_unit_id,
                                          operation_receipt_id, occurred_at, details)
                SELECT :parcel, :type, id, unit_id, :operation, :when, JSON_OBJECT()
                FROM employee WHERE login_name=:actor
                """).param("parcel", parcel).param("type", type).param("actor", actor).param("when", when)
                .param("operation", operation.getKey().longValue()).update(event, "id");
        return event.getKey().longValue();
    }

    private void addProblem(String parcel, String status, LocalDateTime when) {
        jdbc.sql("""
                INSERT INTO issue_case (network_id,category,reported_parcel_id,linked_parcel_id,kind, discovered_phase, discovered_unit_id,
                                              handling_unit_id, status, discovered_at)
                SELECT network_id,'DELIVERY',id,id,'DELIVERY_PROBLEM', 'HOME_DELIVERY', network_id, network_id, :status, :when
                FROM parcel WHERE id=:parcel
                """).param("parcel", parcel).param("status", status).param("when", when).update();
    }

    private void setReceiptTime(String waybill, LocalDateTime when) {
        jdbc.sql("""
                UPDATE inbound_receipt r JOIN parcel p ON p.id=r.parcel_id
                JOIN org_unit u ON u.id=p.network_id
                SET r.received_at=:when WHERE p.waybill_no=:waybill AND u.code='JIANGAN-DEMO'
                """).param("when", when).param("waybill", waybill).update();
    }
}
