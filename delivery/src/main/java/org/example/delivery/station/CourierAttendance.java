package org.example.delivery.station;

import java.time.Instant;
import java.time.LocalDate;

import org.example.delivery.station.StationQueries.StaffContext;
import org.example.delivery.time.BeijingTime;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 片区与出勤（B1）：在职配送员默认在岗，只登记请假（按日期段，可取消）与片区当日临时替班。
 * 请假单一真相源为 courier_leave；旧班次请假入口委托到此，不存在双写。
 */
@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class CourierAttendance {
    private final JdbcClient jdbc;

    public CourierAttendance(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** 登记请假（单日或多日）。请假当天不参与新件自动分配。 */
    public long registerLeave(StaffContext staff, long actorId, long workerId,
                              LocalDate startDate, LocalDate endDate, String reason) {
        StationAccess.requireNetworkStaff(jdbc, staff, true);
        if (startDate == null || endDate == null || startDate.isAfter(endDate)) {
            throw new IllegalArgumentException("A valid leave date range is required");
        }
        if (reason != null && reason.length() > 200) {
            throw new IllegalArgumentException("Leave reason must be at most 200 characters");
        }
        long employeeId = lockCourier(staff, workerId);
        jdbc.sql("""
                INSERT INTO courier_leave (unit_id, employee_id, start_date, end_date, reason, status, created_by, created_at)
                VALUES (:unitId, :workerId, :start, :end, :reason, 'ACTIVE', :actor, NOW(6))
                """).param("unitId", staff.unitId()).param("workerId", employeeId)
                .param("start", startDate).param("end", endDate).param("reason", reason)
                .param("actor", actorId).update();
        return jdbc.sql("SELECT LAST_INSERT_ID()").query(Long.class).single();
    }

    /** 取消请假（乐观版本）。 */
    public long cancelLeave(StaffContext staff, long actorId, long leaveId, long expectedVersion) {
        StationAccess.requireNetworkStaff(jdbc, staff, true);
        if (expectedVersion < 0) {
            throw new IllegalArgumentException("A nonnegative version is required");
        }
        var current = jdbc.sql("""
                SELECT version FROM courier_leave
                WHERE id = :id AND unit_id = :unitId AND status = 'ACTIVE'
                FOR UPDATE
                """).param("id", leaveId).param("unitId", staff.unitId())
                .query(Long.class).optional()
                .orElseThrow(() -> new IllegalArgumentException("Active leave not found in this network"));
        if (current != expectedVersion) {
            throw new LeaveVersionConflictException();
        }
        jdbc.sql("""
                UPDATE courier_leave SET status = 'CANCELLED', version = version + 1
                WHERE id = :id
                """).param("id", leaveId).update();
        return current + 1;
    }

    /** 设置片区当日临时替班（一天一片区一个生效代班人，覆盖式）。只影响生效后新分配的件。 */
    public void setSubstitute(StaffContext staff, long actorId, long areaId, LocalDate serviceDate, long workerId) {
        StationAccess.requireNetworkStaff(jdbc, staff, true);
        if (serviceDate == null) {
            throw new IllegalArgumentException("A service date is required");
        }
        requireArea(staff, areaId);
        long employeeId = lockCourier(staff, workerId);
        if (!isEmployeeOnDuty(employeeId, serviceDate)) {
            throw new IllegalArgumentException("该配送员当天请假或账号不可用，请选择在岗配送员。");
        }
        jdbc.sql("""
                INSERT INTO area_substitute (unit_id, area_id, service_date, employee_id, created_by, created_at)
                VALUES (:unitId, :areaId, :day, :workerId, :actor, NOW(6))
                ON DUPLICATE KEY UPDATE employee_id = :workerId, created_by = :actor, created_at = NOW(6)
                """).param("unitId", staff.unitId()).param("areaId", areaId).param("day", serviceDate)
                .param("workerId", employeeId).param("actor", actorId).update();
    }

    /** 清除片区当日替班。 */
    public void clearSubstitute(StaffContext staff, long areaId, LocalDate serviceDate) {
        StationAccess.requireNetworkStaff(jdbc, staff, true);
        if (serviceDate == null) {
            throw new IllegalArgumentException("A service date is required");
        }
        requireArea(staff, areaId);
        jdbc.sql("DELETE FROM area_substitute WHERE area_id = :areaId AND service_date = :day")
                .param("areaId", areaId).param("day", serviceDate).update();
    }

    /**
     * 片区某业务日的生效负责人：当天替班人（在岗）优先，否则片区固定负责人（在岗），否则 null（待分配）。
     * 在岗 = 本网点有效配送员 + 关联账号 ACTIVE + 当日未请假。
     */
    public Long effectiveWorkerEmployeeId(long areaId, LocalDate day) {
        Long substitute = jdbc.sql("""
                SELECT s.employee_id FROM area_substitute s
                WHERE s.area_id = :areaId AND s.service_date = :day
                """).param("areaId", areaId).param("day", day)
                .query(Long.class).optional().orElse(null);
        if (substitute != null && isEmployeeOnDuty(substitute, day)) {
            return substitute;
        }
        Long fixed = jdbc.sql("SELECT fixed_employee_id FROM delivery_area WHERE id = :areaId AND fixed_employee_id IS NOT NULL")
                .param("areaId", areaId).query(Long.class).optional().orElse(null);
        if (fixed != null && isEmployeeOnDuty(fixed, day)) {
            return fixed;
        }
        return null;
    }

    /** 在岗判定：本网点有效配送员 + 关联账号 ACTIVE + 当日未请假。 */
    public boolean isEmployeeOnDuty(long workerId, LocalDate day) {
        return jdbc.sql("""
                SELECT EXISTS(
                    SELECT 1 FROM employee w
                    WHERE w.id = :workerId AND w.role_code='NETWORK_COURIER' AND w.legacy_worker_kind='NETWORK_COURIER'
                      AND w.employment_active=TRUE AND w.login_status='ACTIVE' AND w.network_id=w.unit_id
                      AND NOT EXISTS(
                          SELECT 1 FROM courier_leave l
                          WHERE l.employee_id = w.id AND l.status = 'ACTIVE'
                            AND l.start_date <= :day AND l.end_date >= :day
                      )
                )
                """).param("workerId", workerId).param("day", day)
                .query(Boolean.class).single();
    }

    private long lockCourier(StaffContext staff, long workerId) {
        return jdbc.sql("""
                SELECT id FROM employee
                WHERE legacy_worker_id=:workerId AND unit_id=:unitId AND network_id=:unitId
                  AND role_code='NETWORK_COURIER' AND legacy_worker_kind='NETWORK_COURIER' AND employment_active=TRUE
                FOR UPDATE
                """).param("workerId", workerId).param("unitId", staff.unitId())
                .query(Long.class).optional()
                .orElseThrow(() -> new SecurityException("An active courier from this network is required"));
    }

    private void requireArea(StaffContext staff, long areaId) {
        // Fixed-owner updates lock the area before a worker. Keep the same order here;
        // inserting a substitute also needs a shared area FK lock.
        jdbc.sql("SELECT id FROM delivery_area WHERE id = :areaId AND network_id = :unitId FOR SHARE")
                .param("areaId", areaId).param("unitId", staff.unitId())
                .query(Long.class).optional()
                .orElseThrow(() -> new SecurityException("An area from this network is required"));
    }

    public static class LeaveVersionConflictException extends IllegalStateException {}
}