package org.example.delivery;

import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import javax.sql.DataSource;

import org.example.delivery.fulfillment.CourierPickups;
import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.station.StationQueries;
import org.example.delivery.station.StationQueries.StaffContext;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = "spring.flyway.target=1")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StationQueryTests {

    private static final StaffContext OPERATOR = new StaffContext(101, "NETWORK_OPERATOR");
    private static final StaffContext DISPATCHER = new StaffContext(101, "NETWORK_DISPATCHER");

    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private DataSource dataSource;
    @Autowired
    private StationQueries station;
    @Autowired
    private CourierPickups pickups;

    private final JsonMapper json = JsonMapper.builder().build();
    private JsonNode example;
    private Instant start;
    private long legacyChenAccount;

    @BeforeAll
    void upgradeDatabaseWithAnExistingNetwork() {
        example = json.readTree(Path.of("..", "fixtures", "station-01-query.json").toFile());
        start = Instant.parse(example.path("at").stringValue());
        jdbc.sql("""
                INSERT INTO org_unit (id, kind, code, name, timezone)
                VALUES (101, 'NETWORK', 'JIANGAN-DEMO', '江岸网点（演示）', 'Asia/Shanghai')
                """).update();

        Flyway.configure().dataSource(dataSource).target("2").load().migrate();
        new ResourceDatabasePopulator(new ClassPathResource("station-query-seed.sql"),
                new ClassPathResource("station-query-v2-fixed-owner.sql")).execute(dataSource);
        new ResourceDatabasePopulator(new ClassPathResource("station-query-shift-seed.sql")).execute(dataSource);
        Flyway.configure().dataSource(dataSource).target("3").load().migrate();
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, worker_id, login_name, password_hash, role_code, status, must_change_password)
                VALUES (101, 301, 'courier-chen', 'unused-migration-fixture', 'NETWORK_COURIER', 'ACTIVE', FALSE),
                       (101, 302, 'courier-liu', 'unused-migration-fixture', 'NETWORK_COURIER', 'ACTIVE', FALSE),
                       (101, 307, 'courier-sun', 'unused-migration-fixture', 'NETWORK_COURIER', 'ACTIVE', FALSE)
                """).update();
        jdbc.sql("""
                INSERT INTO employee_account (id, unit_id, login_name, password_hash, role_code)
                VALUES (501, 102, 'legacy-dispatcher', 'unused-migration-fixture', 'NETWORK_DISPATCHER')
                """).update();
        jdbc.sql("UPDATE shift_member SET duty_status = 'ON_LEAVE' WHERE shift_id = 402 AND worker_id = 303").update();
        Flyway.configure().dataSource(dataSource).target("4").load().migrate();
        jdbc.sql("""
                INSERT INTO employee_account (id, unit_id, login_name, password_hash, role_code)
                VALUES (502, 101, 'shift-dispatcher', 'unused-migration-fixture', 'NETWORK_DISPATCHER')
                """).update();
        jdbc.sql("UPDATE shift_member SET version = 2, updated_by = 502 WHERE shift_id = 401 AND worker_id = 301").update();
        Flyway.configure().dataSource(dataSource).target("48").load().migrate();
        legacyChenAccount = jdbc.sql("SELECT id FROM employee_account WHERE worker_id = 301")
                .query(Long.class).single();
        // Persist the old actor namespace, exact request bytes and legacy result before V49 switches the FKs.
        jdbc.sql("""
                INSERT INTO operation_receipt (actor_type, actor_id, command, operation_key, request_hash, result, committed_at)
                VALUES ('EMPLOYEE', :actor, 'COURIER_PICKUP', 'pre-v49-pickup',
                    UNHEX(SHA2(:fingerprint, 256)), CAST(:result AS JSON), '2026-11-25 08:00:00')
                """).param("actor", legacyChenAccount)
                .param("fingerprint", "{\"waybillNo\":\"OLDPICKUP01\"}")
                .param("result", """
                        {"status":201,"result":{"status":"PICKED_UP","originUnitId":"101","workerId":"301",
                        "parcelId":"6401","waybillNo":"OLDPICKUP01","area":{"id":"201","name":"东片区"},
                        "deliveryMethod":"HOME","homeAddress":"旧地址","pickedUpAt":"2026-11-25T08:00:00+08:00",
                        "pickedUpBy":"陈立","receivedEventId":"6402","pickedUpCount":2}}
                        """).update();
        Flyway.configure().dataSource(dataSource).load().migrate();
    }

    @Test
    void replaysCommittedV48PickupWithoutReinterpretingTheWorkerAlias() {
        assertNotEquals(301L, legacyChenAccount);
        assertEquals(legacyChenAccount, jdbc.sql("SELECT id FROM employee WHERE legacy_worker_id = 301")
                .query(Long.class).single());
        var courier = new EmployeePrincipal(legacyChenAccount, "NETWORK_COURIER", 101, "江岸网点",
                "Asia/Shanghai", 101, 301L, false, 0);
        var replay = pickups.pickup(courier, json.readTree("\"OLDPICKUP01\""), "pre-v49-pickup");
        assertEquals(201, replay.status());
        assertEquals("301", replay.result().workerId());
        assertEquals("6402", replay.result().receivedEventId());
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM operation_receipt WHERE operation_key = 'pre-v49-pickup'")
                .query(Integer.class).single());
    }

    @Test
    void upgradesV4AndConvertsLegacyLeavePreservingArea() {
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM flyway_schema_history WHERE version = '5' AND success = 1
                """).query(Integer.class).single());
        assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM area_rule").query(Integer.class).single());
        assertEquals("EAST", jdbc.sql("SELECT code FROM delivery_area WHERE id = 201").query(String.class).single());
        // V39 将旧 ON_LEAVE 班次成员（王平 303 / 其他网点 102）按业务日转为请假记录。
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM courier_leave WHERE unit_id = 102 AND employee_id = (SELECT id FROM employee WHERE legacy_worker_id = 303)
                  AND start_date = '2026-11-25' AND end_date = '2026-11-25' AND status = 'ACTIVE'
                """).query(Integer.class).single());
        // V41 删表后精确班次结构不再存在。
        assertEquals(0, jdbc.sql("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema = DATABASE() AND table_name = 'shift_member'
                """).query(Integer.class).single());
    }

    @Test
    void convertsLegacyLeaveWithoutInventingAnOperator() {
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM flyway_schema_history WHERE version = '4' AND success = 1
                """).query(Integer.class).single(), "Expected V4 to migrate the existing shift members");
        // 转换保全可追溯信息：原 updated_by 为空时不臆造操作人。
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM courier_leave WHERE employee_id = (SELECT id FROM employee WHERE legacy_worker_id = 303) AND status = 'ACTIVE'
                  AND reason = '历史班次请假转换' AND created_by IS NULL
                """).query(Integer.class).single());
        assertEquals("legacy-dispatcher", jdbc.sql("SELECT login_name FROM employee WHERE id = 501 AND legacy_account_id = 501")
                .query(String.class).single());
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM delivery_area WHERE id = 201 AND fixed_employee_id = (SELECT id FROM employee WHERE legacy_worker_id = 301)
                  AND fixed_owner_updated_at = '2026-11-24 08:00:00'
                """).query(Integer.class).single());
        assertEquals(0, jdbc.sql("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema = DATABASE() AND table_name = 'duty_shift'
                """).query(Integer.class).single());
    }

    @Test
    void upgradesV1AndPreservesTheExistingNetwork() {
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM flyway_schema_history WHERE version = '2' AND success = 1
                """).query(Integer.class).single(), "Expected the station query migration");
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM flyway_schema_history WHERE version = '3' AND success = 1
                """).query(Integer.class).single(), "Expected the identity migration");
        assertEquals("JIANGAN-DEMO", jdbc.sql("SELECT code FROM org_unit WHERE id = 101")
                .query(String.class).single());
        assertEquals("courier-chen", jdbc.sql("SELECT employee_no FROM employee WHERE legacy_worker_id = 301")
                .query(String.class).single());
    }

    @Test
    void listsOnlyActiveAreasForTheEmployeesNetwork() {
        assertEquals(example.path("areas"), responseJson(station.areas(OPERATOR, 1, 20)));

        var otherStation = station.areas(new StaffContext(102, "NETWORK_OPERATOR"), 1, 20);
        assertEquals(List.of("204", "205"), otherStation.items().stream().map(StationQueries.Area::id).toList());
        assertNull(otherStation.items().get(1).regularWorker());
    }

    @Test
    void listsOnlyActiveNetworkCouriersForTheDispatchersNetwork() {
        assertEquals(example.path("workers").path("onDuty"),
                responseJson(station.onDutyWorkers(DISPATCHER, start, 1, 20)));
    }

    @Test
    void takingLeaveChangesAvailabilityAndPreservesRegularResponsibility() {
        assertEquals(example.path("workers").path("onDuty"),
                responseJson(station.onDutyWorkers(DISPATCHER, start, 1, 20)));
        assertEquals(1, changeChenDutyStatus("ON_LEAVE"));
        try {
            assertEquals(example.path("areas"), responseJson(station.areas(OPERATOR, 1, 20)));
            assertEquals(example.path("workers").path("onLeave"),
                    responseJson(station.onDutyWorkers(DISPATCHER, start, 1, 20)));
            assertEquals(301L, jdbc.sql("SELECT e.legacy_worker_id FROM delivery_area a JOIN employee e ON e.id = a.fixed_employee_id WHERE a.id = 201")
                    .query(Long.class).single());
        } finally {
            changeChenDutyStatus("ON_DUTY");
        }
    }

    @Test
    void defaultOnDutySpansWholeBusinessDayWithoutShiftHours() {
        var zone = ZoneId.of(example.path("timeZone").stringValue());
        assertEquals(8, start.atZone(zone).getHour());
        var prevDayEnd = start.atZone(zone).minusDays(1).withHour(23).withMinute(59).withSecond(59).toInstant();
        var earlySameDay = start.atZone(zone).withHour(7).withMinute(50).toInstant();
        var lateSameDay = start.atZone(zone).withHour(18).withMinute(5).toInstant();
        var nextDayStart = start.atZone(zone).plusDays(1).withHour(0).withMinute(0).toInstant();

        // 默认在岗按业务日判定，无精确班次小时边界；未请假时整日（含相邻日）均可用。
        assertEquals(3, station.onDutyWorkers(DISPATCHER, prevDayEnd, 1, 20).total());
        assertEquals(3, station.onDutyWorkers(DISPATCHER, earlySameDay, 1, 20).total());
        assertEquals(3, station.onDutyWorkers(DISPATCHER, start, 1, 20).total());
        assertEquals(3, station.onDutyWorkers(DISPATCHER, lateSameDay, 1, 20).total());
        assertEquals(3, station.onDutyWorkers(DISPATCHER, nextDayStart, 1, 20).total());
    }

    @Test
    void rejectsAnOperatorReadingStaffingAndANonNetworkUnitReadingAreas() {
        assertThrows(SecurityException.class, () -> station.onDutyWorkers(OPERATOR, start, 1, 20));
        assertThrows(SecurityException.class,
                () -> station.areas(new StaffContext(103, "NETWORK_DISPATCHER"), 1, 20));
        assertThrows(SecurityException.class,
                () -> station.areas(new StaffContext(104, "NETWORK_OPERATOR"), 1, 20));
    }

    @Test
    void pagesOnlyTheFilteredResultsInStableOrder() {
        var areas = station.areas(DISPATCHER, 2, 1);
        assertEquals(2, areas.page());
        assertEquals(1, areas.pageSize());
        assertEquals(2, areas.total());
        assertEquals("202", areas.items().getFirst().id());

        var workers = station.onDutyWorkers(DISPATCHER, start, 2, 1);
        assertEquals(3, workers.total());
        assertEquals("302", workers.items().getFirst().id());
        var empty = station.onDutyWorkers(DISPATCHER, start, 4, 1);
        assertEquals(3, empty.total());
        assertEquals(List.of(), empty.items());
        assertThrows(IllegalArgumentException.class, () -> station.areas(DISPATCHER, 0, 20));
        assertThrows(IllegalArgumentException.class, () -> station.onDutyWorkers(DISPATCHER, start, 1, 101));
    }

    private int changeChenDutyStatus(String status) {
        if ("ON_LEAVE".equals(status)) {
            return jdbc.sql("""
                    INSERT INTO courier_leave (unit_id, employee_id, start_date, end_date, status, created_at)
                    SELECT 101, id, '2026-11-25', '2026-11-25', 'ACTIVE', NOW(6) FROM employee WHERE legacy_worker_id = 301
                    """).update();
        }
        return jdbc.sql("DELETE FROM courier_leave WHERE employee_id = (SELECT id FROM employee WHERE legacy_worker_id = 301)").update();
    }

    private JsonNode responseJson(Object response) {
        return json.readTree(json.writeValueAsBytes(response));
    }
}
