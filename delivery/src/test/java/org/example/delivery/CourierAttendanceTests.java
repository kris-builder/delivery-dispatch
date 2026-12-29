package org.example.delivery;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import org.example.delivery.station.CourierAttendance;
import org.example.delivery.station.StationQueries;
import org.example.delivery.station.StationQueries.StaffContext;
import org.example.delivery.station.StationQueries.Worker;
import org.example.delivery.station.StationScheduling;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.transaction.annotation.Transactional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 新出勤模型验收（B1）：在职默认在岗（本网点有效配送员 + 账号 ACTIVE + 当日未请假），
 * 请假按日期段可取消，片区当日替班生效负责人解析。旧四项精确班次测试不再适用。
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Transactional
@Sql(statements = """
        INSERT INTO org_unit (id, kind, code, name, timezone)
        VALUES (101, 'NETWORK', 'JIANGAN-DEMO', '江岸网点', 'Asia/Shanghai');
        """, executionPhase = Sql.ExecutionPhase.BEFORE_TEST_CLASS)
@Sql(scripts = "/station-query-seed.sql", executionPhase = Sql.ExecutionPhase.BEFORE_TEST_CLASS)
@Sql(statements = """
        INSERT INTO employee_account (id, unit_id, worker_id, login_name, password_hash, role_code) VALUES
          (501, 101, NULL, 'fixture-dispatcher', 'unused', 'NETWORK_DISPATCHER'),
          (511, 101, 301, 'fixture-chen', 'unused', 'NETWORK_COURIER'),
          (512, 101, 302, 'fixture-liu', 'unused', 'NETWORK_COURIER'),
          (517, 101, 307, 'fixture-sun', 'unused', 'NETWORK_COURIER');
        """, executionPhase = Sql.ExecutionPhase.BEFORE_TEST_CLASS)
class CourierAttendanceTests {
    private static final long ACTOR = 501;
    private static final StaffContext DISPATCHER = new StaffContext(101, "NETWORK_DISPATCHER");
    private static final StaffContext OPERATOR = new StaffContext(101, "NETWORK_OPERATOR");
    private static final long CHEN = 301;
    private static final long LIU = 302;
    private static final long SUN = 307;
    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);
    private static final Instant AT = Instant.parse("2026-12-01T02:00:00Z");

    @Autowired
    private CourierAttendance attendance;
    @Autowired
    private StationQueries queries;
    @Autowired
    private StationScheduling scheduling;
    @Autowired
    private JdbcClient jdbc;

    @Test
    void activeCouriersAreOnDutyByDefaultWithoutAnyShift() {
        assertEquals(List.of("陈立", "刘洋", "孙兰"), onDuty(AT));
    }

    @Test
    void leaveBlocksTheDayAndCancelRestores() {
        long leave = attendance.registerLeave(DISPATCHER, ACTOR, CHEN, DAY, DAY, "事假");
        assertEquals(List.of("刘洋", "孙兰"), onDuty(AT));
        attendance.cancelLeave(DISPATCHER, ACTOR, leave, 0);
        assertEquals(List.of("陈立", "刘洋", "孙兰"), onDuty(AT));
    }

    @Test
    void multiDayLeaveCoversTheWholeRangeOnly() {
        attendance.registerLeave(DISPATCHER, ACTOR, LIU, DAY, DAY.plusDays(2), "出差");
        assertEquals(List.of("陈立", "孙兰"), onDuty(AT));
        assertEquals(List.of("陈立", "孙兰"), onDuty(AT.plusSeconds(2 * 86400)));
        assertEquals(List.of("陈立", "刘洋", "孙兰"), onDuty(AT.plusSeconds(3 * 86400)));
    }

    @Test
    void disabledAccountIsNotOnDuty() {
        jdbc.sql("UPDATE employee_account SET status = 'DISABLED' WHERE id = 517").update();
        try {
            assertEquals(List.of("陈立", "刘洋"), onDuty(AT));
        } finally {
            jdbc.sql("UPDATE employee_account SET status = 'ACTIVE' WHERE id = 517").update();
        }
    }

    @Test
    void effectiveWorkerPrefersSubstituteThenFixedThenPending() {
        assertEquals(CHEN, attendance.effectiveWorkerId(201, DAY));
        attendance.setSubstitute(DISPATCHER, ACTOR, 201, DAY, LIU);
        assertEquals(LIU, attendance.effectiveWorkerId(201, DAY));
        // 替班人请假 → 回退固定负责人。
        long subLeave = attendance.registerLeave(DISPATCHER, ACTOR, LIU, DAY, DAY, "替班人请假");
        assertEquals(CHEN, attendance.effectiveWorkerId(201, DAY));
        // 固定负责人也请假 → 待分配。
        long fixedLeave = attendance.registerLeave(DISPATCHER, ACTOR, CHEN, DAY, DAY, "固定请假");
        assertNull(attendance.effectiveWorkerId(201, DAY));
        attendance.cancelLeave(DISPATCHER, ACTOR, fixedLeave, 0);
        attendance.cancelLeave(DISPATCHER, ACTOR, subLeave, 0);
        attendance.clearSubstitute(DISPATCHER, 201, DAY);
        assertEquals(CHEN, attendance.effectiveWorkerId(201, DAY));
    }

    @Test
    void cancelWithStaleVersionConflicts() {
        long leave = attendance.registerLeave(DISPATCHER, ACTOR, SUN, DAY, DAY, null);
        assertThrows(CourierAttendance.LeaveVersionConflictException.class,
                () -> attendance.cancelLeave(DISPATCHER, ACTOR, leave, 9));
        attendance.cancelLeave(DISPATCHER, ACTOR, leave, 0);
    }

    @Test
    void foreignAreaAndCourierAreRejected() {
        assertThrows(SecurityException.class, () -> attendance.setSubstitute(DISPATCHER, ACTOR, 204, DAY, CHEN));
        assertThrows(SecurityException.class, () -> attendance.registerLeave(DISPATCHER, ACTOR, 303, DAY, DAY, null));
        assertThrows(SecurityException.class, () -> attendance.registerLeave(OPERATOR, ACTOR, CHEN, DAY, DAY, null));
    }

    @Test
    void legacyShiftLeaveEntryWritesSingleCourierLeaveSource() {
        Instant start = Instant.parse("2026-12-02T00:00:00Z");
        long shift = scheduling.schedule(DISPATCHER, ACTOR, CHEN, "DAY", start, start.plusSeconds(3600));
        scheduling.setDutyStatus(DISPATCHER, ACTOR, CHEN, shift, StationScheduling.DutyStatus.ON_LEAVE, 0);
        // 请假落到 courier_leave 单一真相源；shift_member.duty_status 不再被改写。
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM courier_leave WHERE worker_id = 301 AND status = 'ACTIVE'
                  AND start_date = '2026-12-02' AND end_date = '2026-12-02'
                """).query(Integer.class).single());
        assertEquals("ON_DUTY", jdbc.sql("SELECT duty_status FROM shift_member WHERE shift_id = :s AND worker_id = 301")
                .param("s", shift).query(String.class).single());
        assertTrue(onDuty(Instant.parse("2026-12-02T02:00:00Z")).stream().noneMatch("陈立"::equals));
    }

    private List<String> onDuty(Instant at) {
        return queries.onDutyWorkers(DISPATCHER, at, 1, 20).items().stream().map(Worker::displayName).toList();
    }
}