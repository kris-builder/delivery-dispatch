package org.example.delivery;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.example.delivery.time.BeijingTime;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;

import static org.example.delivery.AuthHttpClient.expect;
import static org.example.delivery.InboundBatchTests.BATCHES;
import static org.example.delivery.InboundBatchTests.activate;
import static org.example.delivery.InboundBatchTests.login;
import static org.example.delivery.InboundBatchTests.manifest;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("identity-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "delivery.demo.temporary-password=Demo-Temporary-001",
        "delivery.rocketmq.enabled=false",
        "delivery.redis.distributed-lock.enabled=false",
        "delivery.sentinel.workload-query.qps=1000"
})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WorkloadHttpTests {
    private static final String WORKLOAD = "/staff/workload";
    private static final String COURIER = "workload-courier";
    private static final String SORTER = "workload-operator";
    private static final String FOREIGN_OPERATOR = "workload-foreign-operator";
    private static final String STREET = "Workload Test Road";
    private static final String COMMUNITY = "Workload Test Estate";

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    private long localNetwork;
    private long foreignNetwork;
    private long localStation;
    private long courierId;
    private long scannerId;
    private long sorterId;
    private long dispatcherId;
    private long stationLeaderId;
    private long foreignOperatorId;
    private String eastArea;

    @BeforeAll
    void setup() throws Exception {
        for (String account : List.of("dispatcher-zhou", "dispatcher-other", "operator-xu", "station-leader-a")) {
            activate(port, account);
        }
        localNetwork = unit("JIANGAN-DEMO");
        foreignNetwork = unit("OTHER-DEMO");
        localStation = unit("PICKUP-DEMO-A");
        scannerId = employee("operator-xu");
        dispatcherId = employee("dispatcher-zhou");
        stationLeaderId = employee("station-leader-a");
        sorterId = addOperator(localNetwork, SORTER);
        foreignOperatorId = addOperator(foreignNetwork, FOREIGN_OPERATOR);
        EmployeeFixtures.bindDemoCourier(jdbc, "courier-chen", COURIER);
        courierId = employee(COURIER);
        eastArea = jdbc.sql("SELECT id FROM delivery_area WHERE network_id=:network AND code='EAST'")
                .param("network", localNetwork).query(String.class).single();
        try (var dispatcher = login(port, "dispatcher-zhou")) {
            expect(201, dispatcher.post("/staff/area-rules",
                    Map.of("street", STREET, "community", COMMUNITY, "areaId", eastArea), dispatcher.csrf()));
        }
    }

    @Test
    void exposesOnlyTheSessionNetworkOrTheIndividualAndValidatesTheBusinessDate() throws Exception {
        try (var dispatcher = login(port, "dispatcher-zhou"); var foreign = login(port, "dispatcher-other");
             var operator = login(port, SORTER); var courier = login(port, COURIER);
             var station = login(port, "station-leader-a"); var anonymous = new AuthHttpClient(port)) {
            expect(401, anonymous.get(WORKLOAD));
            assertEquals("FORBIDDEN", expect(403, station.get(WORKLOAD)).path("code").asText());
            var before = BeijingTime.now().toLocalDate();
            var main = expect(200, dispatcher.get(WORKLOAD));
            var after = BeijingTime.now().toLocalDate();
            assertTrue(List.of(before.toString(), after.toString()).contains(main.path("businessDate").asText()));
            assertEquals("NETWORK_DISPATCHER", row(main, dispatcherId).path("role").asText());
            assertFalse(row(main, courierId).path("employeeName").asText().isBlank());
            assertTrue(row(main, courierId).path("employeeId").isTextual());
            assertFalse(hasRow(main, foreignOperatorId));
            var outside = expect(200, foreign.get(WORKLOAD));
            assertTrue(hasRow(outside, foreignOperatorId));
            assertFalse(hasRow(outside, sorterId));
            assertSelf(expect(200, operator.get(WORKLOAD + "?employeeId=" + courierId)), sorterId, "NETWORK_OPERATOR");
            assertSelf(expect(200, courier.get(WORKLOAD + "?employeeId=" + sorterId)), courierId, "NETWORK_COURIER");
            for (String invalid : List.of("2026-02-30", "2026-2-01", "0999-01-01", "9999-12-31", "")) {
                assertEquals("INVALID_REQUEST", expect(400, dispatcher.get(WORKLOAD + "?businessDate=" + invalid))
                        .path("code").asText());
            }
        }
    }

    @Test
    void creditsManualSorterNotScannerAndRemovesVoidedCreditWithNoReplayDuplication() throws Exception {
        String waybill = "WORKLOAD-SORT-1";
        try (var dispatcher = login(port, "dispatcher-zhou"); var scanner = login(port, "operator-xu");
             var sorter = login(port, SORTER)) {
            String batch = expect(201, dispatcher.post(BATCHES,
                    manifest("WORKLOAD-SORT", List.of(Map.of("waybillNo", waybill))),
                    dispatcher.csrf())).path("id").asText();
            String scans = BATCHES + "/" + batch + "/receipts";
            var input = Map.of("waybillNo", waybill);
            var receipt = expect(201, scanner.post(scans, input, scanner.csrf(), "workload-scan"));
            assertEquals("PENDING_AREA", receipt.path("status").asText());
            assertEquals(receipt, expect(201, scanner.post(scans, input, scanner.csrf(), "workload-scan")));
            long parcel = parcel(waybill, localNetwork);
            String assign = "/staff/parcels/" + parcel + "/area-assignments";
            var assignment = Map.of("areaId", eastArea);
            var result = expect(200, sorter.post(assign, assignment, sorter.csrf(), "workload-assign"));
            assertEquals(result, expect(200, sorter.post(assign, assignment, sorter.csrf(), "workload-assign")));
            String receiptId = receipt.path("receiptId").asText();
            var day = jdbc.sql("SELECT DATE(credited_at) FROM inbound_receipt WHERE id=:id")
                    .param("id", receiptId).query(LocalDate.class).single();
            var visible = expect(200, dispatcher.get(path(day)));
            assertEquals(1, row(visible, sorterId).path("sortCount").asInt());
            assertEquals(1, row(expect(200, sorter.get(path(day))), sorterId).path("sortCount").asInt());
            assertEquals(0, row(expect(200, sorter.get(path(day.minusDays(1)))), sorterId).path("sortCount").asInt());
            assertEquals(sorterId, jdbc.sql("SELECT credited_employee_id FROM inbound_receipt WHERE id=:id")
                    .param("id", receiptId).query(Long.class).single());
            assertTrue(scannerId != sorterId);

            String detail = "/staff/inbound-receipts/" + receiptId;
            String version = expect(200, dispatcher.get(detail)).path("parcelVersion").asText();
            var voidInput = Map.of("reason", "Incorrect scan", "expectedVersion", version);
            var voided = expect(200, dispatcher.post(detail + "/voids", voidInput, dispatcher.csrf(), "workload-void"));
            assertEquals(voided, expect(200, dispatcher.post(detail + "/voids", voidInput, dispatcher.csrf(), "workload-void")));
            assertEquals(0, row(expect(200, dispatcher.get(path(day))), sorterId).path("sortCount").asInt());
        }
    }

    @Test
    void countsOneRealCourierCompletionAfterReplayedSignoff() throws Exception {
        String waybill = "WORKLOAD-HOME-1";
        try (var dispatcher = login(port, "dispatcher-zhou"); var scanner = login(port, "operator-xu");
             var courier = login(port, COURIER)) {
            String batch = expect(201, dispatcher.post(BATCHES, manifest("WORKLOAD-HOME", List.of(Map.of(
                    "waybillNo", waybill, "street", STREET, "community", COMMUNITY, "address", "Workload Test Road 12"))),
                    dispatcher.csrf())).path("id").asText();
            expect(201, scanner.post(BATCHES + "/" + batch + "/receipts", Map.of("waybillNo", waybill),
                    scanner.csrf(), "workload-home-receipt"));
            long parcel = parcel(waybill, localNetwork);
            var pickup = expect(201, courier.post("/staff/me/pickups", Map.of("waybillNo", waybill), courier.csrf(),
                    "workload-home-pickup"));
            String path = "/staff/parcels/" + parcel + "/delivery-results";
            var input = Map.of("receivedEventId", pickup.path("receivedEventId").asText(), "signType", "SELF");
            var signed = expect(200, courier.post(path, input, courier.csrf(), "workload-home-signoff"));
            assertEquals(signed, expect(200, courier.post(path, input, courier.csrf(), "workload-home-signoff")));
            var day = jdbc.sql("""
                    SELECT DATE(occurred_at) FROM delivery_action WHERE parcel_id=:parcel AND action_kind='DELIVERED_TO_RECIPIENT'
                    """).param("parcel", parcel).query(LocalDate.class).single();
            assertEquals(1, row(expect(200, dispatcher.get(path(day))), courierId).path("deliveredCount").asInt());
            assertEquals(1, row(expect(200, courier.get(path(day))), courierId).path("deliveredCount").asInt());
        }
    }

    @Test
    void usesCurrentTypedCustodyAndKeepsIssueCountsIndependentOfTheDailyFilter() throws Exception {
        var day = LocalDate.of(2026, 11, 12);
        var start = day.atStartOfDay();
        long owned = deliveredParcel(localNetwork, "WORKLOAD-TYPED-1");
        workerDelivery(owned, localNetwork, courierId, start.minusNanos(1000), null, "typed-previous-day");
        workerDelivery(owned, localNetwork, courierId, start, null, "typed-midnight");
        workerDelivery(owned, localNetwork, courierId, start.plusSeconds(1), null, "typed-duplicate");

        long corrected = deliveredParcel(localNetwork, "WORKLOAD-TYPED-2");
        long original = workerDelivery(corrected, localNetwork, courierId, start.plusHours(1), null, "corrected-home");
        stationPickup(corrected, start.plusHours(2), original, "corrected-station");
        long stationOnly = deliveredParcel(localNetwork, "WORKLOAD-TYPED-3");
        stationPickup(stationOnly, start, null, "station-only");

        long edges = deliveredParcel(localNetwork, "WORKLOAD-TYPED-4");
        workerDelivery(edges, localNetwork, courierId, day.plusDays(1).atStartOfDay(), null, "typed-next-midnight");
        long unproven = deliveredParcel(localNetwork, "WORKLOAD-TYPED-5");
        event(unproven, "DELIVERED_TO_RECIPIENT", scannerId, start, "event-without-typed-handover");

        long foreignCourier = EmployeeFixtures.profile(jdbc, foreignNetwork, "workload-foreign-courier",
                "NETWORK_COURIER", "Foreign courier", true);
        long outside = deliveredParcel(foreignNetwork, "WORKLOAD-TYPED-1");
        workerDelivery(outside, foreignNetwork, foreignCourier, start, null, "outside-delivery");
        issue(localNetwork, owned, courierId, "OPEN", start.minusDays(2));
        issue(localNetwork, corrected, courierId, "RESOLVED", start);
        issue(localNetwork, stationOnly, null, "OPEN", start);
        issue(foreignNetwork, outside, foreignCourier, "OPEN", start);
        try (var dispatcher = login(port, "dispatcher-zhou"); var foreign = login(port, "dispatcher-other");
             var courier = login(port, COURIER)) {
            var current = expect(200, dispatcher.get(path(day)));
            assertEquals(day.toString(), current.path("businessDate").asText());
            assertCount(current, courierId, 1, 1);
            assertCount(current, scannerId, 0, 0);
            assertCount(current, stationLeaderId, 0, 0);
            assertFalse(hasRow(current, foreignCourier));
            assertCount(expect(200, dispatcher.get(path(day.minusDays(1)))), courierId, 0, 1);
            assertCount(expect(200, dispatcher.get(path(day.plusDays(1)))), courierId, 1, 1);
            assertCount(expect(200, courier.get(path(day))), courierId, 1, 1);
            var other = expect(200, foreign.get(path(day)));
            assertFalse(hasRow(other, courierId));
            assertCount(other, foreignCourier, 1, 1);
        }
    }

    private static String path(LocalDate day) {
        return WORKLOAD + "?businessDate=" + day;
    }

    private static void assertSelf(JsonNode statement, long employee, String role) {
        assertEquals(1, statement.path("items").size());
        assertEquals(role, row(statement, employee).path("role").asText());
    }

    private static void assertCount(JsonNode statement, long employee, int delivered, int openIssues) {
        var item = row(statement, employee);
        assertEquals(delivered, item.path("deliveredCount").asInt());
        assertEquals(openIssues, item.path("openIssueCount").asInt());
    }

    private static boolean hasRow(JsonNode statement, long employee) {
        return statement.path("items").findValues("employeeId").stream()
                .anyMatch(id -> Long.toString(employee).equals(id.asText()));
    }

    private static JsonNode row(JsonNode statement, long employee) {
        for (var item : statement.path("items")) {
            if (Long.toString(employee).equals(item.path("employeeId").asText())) return item;
        }
        throw new AssertionError("No scoped item for employee " + employee);
    }

    private long unit(String code) {
        return jdbc.sql("SELECT id FROM org_unit WHERE code=:code").param("code", code).query(Long.class).single();
    }

    private long employee(String name) {
        return jdbc.sql("SELECT id FROM employee WHERE login_name=:name").param("name", name).query(Long.class).single();
    }

    private long addOperator(long network, String name) {
        return insert(jdbc.sql("""
                INSERT INTO employee (network_id,unit_id,role_code,display_name,login_name,password_hash,
                                      login_status,must_change_password,session_version)
                VALUES (:network,:network,'NETWORK_OPERATOR',:name,:name,:hash,'ACTIVE',FALSE,0)
                """).param("network", network).param("name", name).param("hash", EmployeeFixtures.operatorHash(jdbc)));
    }

    private long parcel(String waybill, long network) {
        return jdbc.sql("SELECT id FROM parcel WHERE waybill_no=:waybill AND network_id=:network")
                .param("waybill", waybill).param("network", network).query(Long.class).single();
    }

    private long deliveredParcel(long network, String waybill) {
        return insert(jdbc.sql("""
                INSERT INTO parcel (network_id,waybill_no,stage,holder_kind,created_at,updated_at)
                VALUES (:network,:waybill,'DELIVERED','RECIPIENT',NOW(6),NOW(6))
                """).param("network", network).param("waybill", waybill));
    }

    private long event(long parcel, String type, long actor, LocalDateTime when, String key) {
        long operation = insert(jdbc.sql("""
                INSERT INTO operation_receipt (actor_type,actor_id,command,operation_key,request_hash,committed_at)
                VALUES ('EMPLOYEE',:actor,'WORKLOAD-TEST',:key,UNHEX(SHA2(:key,256)),:when)
                """).param("actor", actor).param("key", key).param("when", when));
        return insert(jdbc.sql("""
                INSERT INTO parcel_event (parcel_id,event_type,actor_employee_id,actor_unit_id,
                                          operation_receipt_id,occurred_at,details)
                SELECT :parcel,:type,id,unit_id,:operation,:when,JSON_OBJECT() FROM employee WHERE id=:actor
                """).param("parcel", parcel).param("type", type).param("actor", actor)
                .param("operation", operation).param("when", when));
    }

    private long workerDelivery(long parcel, long network, long owner, LocalDateTime when, Long replaces, String key) {
        // The local event recorder is deliberately not the physical custodian.
        long actor = network == localNetwork ? scannerId : foreignOperatorId;
        long event = event(parcel, "DELIVERED_TO_RECIPIENT", actor, when, key);
        jdbc.sql("""
                INSERT INTO custody_handover (event_id,from_kind,from_employee_id,to_kind)
                VALUES (:event,'WORKER',:owner,'RECIPIENT')
                """).param("event", event).param("owner", owner).update();
        return action(parcel, network, event, "DELIVERED_TO_RECIPIENT", when, null, replaces);
    }

    private void stationPickup(long parcel, LocalDateTime when, Long replaces, String key) {
        long event = event(parcel, "STATION_PICKED_UP", stationLeaderId, when, key);
        jdbc.sql("""
                INSERT INTO custody_handover (event_id,from_kind,from_station_id,to_kind)
                VALUES (:event,'PICKUP_STATION',:station,'RECIPIENT')
                """).param("event", event).param("station", localStation).update();
        action(parcel, localNetwork, event, "STATION_PICKED_UP", when, localStation, replaces);
    }

    private long action(long parcel, long network, long event, String kind, LocalDateTime when, Long station, Long replaces) {
        return insert(jdbc.sql("""
                INSERT INTO delivery_action (network_id,parcel_id,event_id,row_kind,action_kind,occurred_at,
                                             actual_station_id,supersedes_action_id,supersedes_row_kind)
                VALUES (:network,:parcel,:event,'RESULT',:kind,:when,:station,:replaces,
                        CASE WHEN :replaces IS NULL THEN NULL ELSE 'RESULT' END)
                """).param("network", network).param("parcel", parcel).param("event", event).param("kind", kind)
                .param("when", when).param("station", station).param("replaces", replaces));
    }

    private void issue(long network, long parcel, Long owner, String state, LocalDateTime when) {
        jdbc.sql("""
                INSERT INTO issue_case (network_id,category,kind,reported_parcel_id,linked_parcel_id,discovered_phase,
                    discovered_unit_id,handling_unit_id,responsible_unit_id,responsible_employee_id,status,discovered_at)
                VALUES (:network,'DELIVERY','DELIVERY_PROBLEM',:parcel,:parcel,'HOME_DELIVERY',:network,:network,
                        :network,:owner,:state,:when)
                """).param("network", network).param("parcel", parcel).param("owner", owner)
                .param("state", state).param("when", when).update();
    }

    private static long insert(JdbcClient.StatementSpec statement) {
        var key = new GeneratedKeyHolder();
        assertEquals(1, statement.update(key, "id"));
        return key.getKey().longValue();
    }
}
