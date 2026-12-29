package org.example.delivery.station;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Map;

import org.example.delivery.station.StationQueries.StaffContext;
import org.example.delivery.time.BeijingTime;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class StationScheduling {
    private final JdbcClient jdbc;
    private final CourierAttendance attendance;

    public StationScheduling(JdbcClient jdbc, CourierAttendance attendance) {
        this.jdbc = jdbc;
        this.attendance = attendance;
    }

    public long schedule(StaffContext staff, long actorId, long workerId, String code, Instant startsAt, Instant endsAt) {
        StationAccess.requireNetworkStaff(jdbc, staff, true);
        if (startsAt == null || endsAt == null) {
            throw new IllegalArgumentException("Shift start and end are required");
        }
        LocalDateTime start = BeijingTime.forDatabase(startsAt);
        LocalDateTime end = BeijingTime.forDatabase(endsAt);
        if (!start.isBefore(end)) {
            throw new IllegalArgumentException("Shift start must be earlier than its end");
        }
        if (code == null || code.isBlank() || code.length() > 32) {
            throw new IllegalArgumentException("Shift code must contain 1 to 32 characters");
        }

        lockCourier(staff, workerId);
        boolean overlaps = jdbc.sql("""
                SELECT s.id FROM shift_member m
                JOIN duty_shift s ON s.id = m.shift_id
                WHERE m.worker_id = :workerId AND s.unit_id = :unitId
                  AND s.starts_at < :end AND :start < s.ends_at
                LIMIT 1 FOR UPDATE
                """).param("workerId", workerId).param("unitId", staff.unitId())
                .param("start", start).param("end", end).query(Long.class).optional().isPresent();
        if (overlaps) {
            throw new ScheduleConflictException("Courier already has an overlapping shift");
        }

        var day = start.toLocalDate();
        var parameters = Map.of("unitId", staff.unitId(), "day", day, "code", code, "start", start, "end", end);
        jdbc.sql("""
                INSERT INTO duty_shift (unit_id, service_date, code, starts_at, ends_at)
                VALUES (:unitId, :day, :code, :start, :end)
                ON DUPLICATE KEY UPDATE id = id
                """).params(parameters).update();
        long shiftId = jdbc.sql("""
                SELECT id FROM duty_shift
                WHERE unit_id = :unitId AND service_date = :day AND code = :code
                  AND starts_at = :start AND ends_at = :end
                """).params(parameters).query(Long.class).optional()
                .orElseThrow(() -> new ScheduleConflictException("Shift code already has different hours for that day"));

        jdbc.sql("""
                INSERT INTO shift_member (shift_id, worker_id, duty_status, updated_by)
                VALUES (:shiftId, :workerId, 'ON_DUTY', :actorId)
                """).param("shiftId", shiftId).param("workerId", workerId).param("actorId", actorId).update();
        return shiftId;
    }

    public long setDutyStatus(StaffContext staff, long actorId, long workerId, long shiftId,
                              DutyStatus status, long expectedVersion) {
        StationAccess.requireNetworkStaff(jdbc, staff, true);
        if (status == null || expectedVersion < 0) {
            throw new IllegalArgumentException("Duty status and a nonnegative version are required");
        }
        lockCourier(staff, workerId);
        long currentVersion = jdbc.sql("""
                SELECT m.version FROM shift_member m
                JOIN duty_shift s ON s.id = m.shift_id
                WHERE m.shift_id = :shiftId AND m.worker_id = :workerId AND s.unit_id = :unitId
                FOR UPDATE
                """).param("shiftId", shiftId).param("workerId", workerId).param("unitId", staff.unitId())
                .query(Long.class).optional()
                .orElseThrow(() -> new IllegalArgumentException("Courier is not a member of this network shift"));
        if (currentVersion != expectedVersion) {
            throw new ShiftVersionConflictException();
        }
        // 请假单一真相源为 courier_leave（不双写 shift_member.duty_status）。旧入口委托到出勤模型。
        var day = jdbc.sql("SELECT service_date FROM duty_shift WHERE id = :shiftId")
                .param("shiftId", shiftId).query(java.time.LocalDate.class).single();
        if (status == DutyStatus.ON_LEAVE) {
            boolean already = jdbc.sql("""
                    SELECT EXISTS(SELECT 1 FROM courier_leave
                        WHERE worker_id = :workerId AND status = 'ACTIVE'
                          AND start_date <= :day AND end_date >= :day)
                    """).param("workerId", workerId).param("day", day).query(Boolean.class).single();
            if (!already) {
                attendance.registerLeave(staff, actorId, workerId, day, day, "班次入口登记请假");
            }
        } else {
            jdbc.sql("""
                    UPDATE courier_leave SET status = 'CANCELLED', version = version + 1
                    WHERE worker_id = :workerId AND status = 'ACTIVE'
                      AND start_date <= :day AND end_date >= :day
                    """).param("workerId", workerId).param("day", day).update();
        }
        jdbc.sql("""
                UPDATE shift_member SET updated_by = :actorId, version = version + 1
                WHERE shift_id = :shiftId AND worker_id = :workerId
                """).param("actorId", actorId).param("shiftId", shiftId).param("workerId", workerId).update();
        return currentVersion + 1;
    }

    private void lockCourier(StaffContext staff, long workerId) {
        // Serialize changes even when the courier has no shift members to lock yet.
        jdbc.sql("""
                SELECT id FROM worker_profile
                WHERE id = :workerId AND unit_id = :unitId AND kind = 'NETWORK_COURIER' AND active = TRUE
                FOR UPDATE
                """).param("workerId", workerId).param("unitId", staff.unitId())
                .query(Long.class).optional()
                .orElseThrow(() -> new SecurityException("An active courier from this network is required"));
    }

    public enum DutyStatus { ON_DUTY, ON_LEAVE }

    public static class ShiftVersionConflictException extends IllegalStateException {}

    public static class ScheduleConflictException extends IllegalStateException {
        public ScheduleConflictException(String message) {
            super(message);
        }
    }
}
