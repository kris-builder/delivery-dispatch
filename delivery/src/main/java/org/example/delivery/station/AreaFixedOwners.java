package org.example.delivery.station;

import java.time.LocalDateTime;
import java.util.Objects;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.operation.OperationReceipts;
import org.example.delivery.redis.ReadCache;
import org.example.delivery.station.StationQueries.StaffContext;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/** 修改固定片区负责人只影响未来新分配；不改变片区、人员、替班或任何运单。 */
@Service
public class AreaFixedOwners {
    static final String COMMAND = "AREA_FIXED_OWNER_CHANGE";

    private final JdbcClient jdbc;
    private final OperationReceipts operations;
    private final ReadCache cache;
    private final ObjectMapper json;

    AreaFixedOwners(JdbcClient jdbc, OperationReceipts operations, ReadCache cache, ObjectMapper json) {
        this.jdbc = jdbc;
        this.operations = operations;
        this.cache = cache;
        this.json = json;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Result get(EmployeePrincipal employee, long areaId) {
        requireDispatcher(employee);
        requireArea(employee.unitId(), areaId, false);
        return result(areaId, current(employee.unitId(), areaId));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result change(EmployeePrincipal employee, long areaId, long workerId, String expectedVersion, String key) {
        requireDispatcher(employee);
        requireArea(employee.unitId(), areaId, false);
        OperationReceipts.requireOperationKey(key);
        var request = new Request(Long.toString(areaId), Long.toString(workerId), expectedVersion);
        var operation = operations.reserveOperation(employee.accountId(), COMMAND, key,
                OperationReceipts.hash(json.writeValueAsBytes(request)));

        // Existing inbound assignment holds FOR SHARE OF area before deciding on the effective worker.
        // Take the exclusive area lock before touching the worker or fixed-owner fields; no parcel row is touched here.
        requireArea(employee.unitId(), areaId, true);
        if (operation.result() != null) {
            return json.readValue(operation.result(), Result.class);
        }
        var old = current(employee.unitId(), areaId);
        if (!Objects.equals(expectedVersion, version(old))) {
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "FIXED_OWNER_VERSION_CONFLICT",
                    "固定负责人已被修改，请核对最新负责人后再提交。");
        }

        // Use the same curation as attendance, but a fixed owner may legitimately be on leave today.
        jdbc.sql("""
                SELECT id FROM worker_profile
                WHERE id=:worker AND unit_id=:network AND kind='NETWORK_COURIER' AND active=TRUE
                FOR SHARE
                """).param("worker", workerId).param("network", employee.unitId()).query(Long.class).optional()
                .orElseThrow(AreaFixedOwners::invalidWorker);
        jdbc.sql("""
                SELECT id FROM employee_account
                WHERE worker_id=:worker AND unit_id=:network AND role_code='NETWORK_COURIER' AND status='ACTIVE'
                ORDER BY id LIMIT 1 FOR SHARE
                """).param("worker", workerId).param("network", employee.unitId()).query(Long.class).optional()
                .orElseThrow(AreaFixedOwners::invalidWorker);

        var now = BeijingTime.now();
        if (old == null || old.workerId() != workerId) {
            // fixed_owner_updated_at is also our opaque comparison token; ensure it advances even with a fixed clock.
            LocalDateTime updatedAt = old != null && !now.isAfter(old.updatedAt())
                    ? old.updatedAt().plusNanos(1_000) : now;
            int updated = jdbc.sql("""
                    UPDATE delivery_area SET fixed_worker_id=:worker, fixed_owner_updated_at=:now
                    WHERE id=:area AND network_id=:network AND active=TRUE
                    """).param("area", areaId).param("network", employee.unitId())
                    .param("worker", workerId).param("now", updatedAt).update();
            if (updated != 1) throw new IllegalStateException("Locked delivery area changed unexpectedly");
            cache.invalidateAfterCommit("areas:" + employee.unitId());
            old = new Duty(workerId, updatedAt);
        }
        var changed = result(areaId, old);
        operations.completeOperation(operation.id(), changed, now);
        return changed;
    }

    private void requireDispatcher(EmployeePrincipal employee) {
        if (employee == null || employee.networkId() != employee.unitId()) throw new SecurityException();
        StationAccess.requireNetworkStaff(jdbc, new StaffContext(employee.unitId(), employee.role()), true);
    }

    private void requireArea(long network, long area, boolean lock) {
        jdbc.sql("""
                SELECT id FROM delivery_area WHERE id=:area AND network_id=:network AND active=TRUE
                """ + (lock ? " FOR UPDATE" : "")).param("area", area).param("network", network)
                .query(Long.class).optional()
                .orElseThrow(() -> new ApiProblems.Failure(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "未找到本网点启用片区。"));
    }

    private Duty current(long network, long area) {
        return jdbc.sql("""
                SELECT fixed_worker_id,fixed_owner_updated_at FROM delivery_area
                WHERE id=:area AND network_id=:network AND fixed_worker_id IS NOT NULL
                """).param("area", area).param("network", network)
                .query((row, i) -> new Duty(row.getLong("fixed_worker_id"),
                        row.getObject("fixed_owner_updated_at", LocalDateTime.class))).optional().orElse(null);
    }

    private static String version(Duty duty) {
        return duty == null ? null : BeijingTime.fromDatabase(duty.updatedAt()).toString();
    }

    private static Result result(long area, Duty duty) {
        return new Result(Long.toString(area), duty == null ? null : Long.toString(duty.workerId()), version(duty));
    }

    private static ApiProblems.Failure invalidWorker() {
        return new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_COURIER", "请选择本网点有有效账号的在职配送员。");
    }

    private record Request(String areaId, String workerId, String expectedVersion) {}
    private record Duty(long workerId, LocalDateTime updatedAt) {}
    public record Result(String areaId, String workerId, String version) {}
}
