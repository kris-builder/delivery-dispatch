package org.example.delivery.identity;

import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;

/** V1 worker IDs use the legacy profile namespace, not employee.id. */
public final class EmployeeAliases {
    private EmployeeAliases() {}

    public static Optional<Long> employeeForWorker(JdbcClient jdbc, long network, long workerAlias) {
        return jdbc.sql("""
                SELECT id FROM employee
                WHERE network_id=:network AND legacy_worker_id=:alias AND legacy_worker_kind IS NOT NULL
                """).param("network", network).param("alias", workerAlias).query(Long.class).optional();
    }

    public static long workerAlias(JdbcClient jdbc, long network, long employeeId) {
        return jdbc.sql("""
                SELECT legacy_worker_id FROM employee
                WHERE network_id=:network AND id=:employee AND legacy_worker_id IS NOT NULL
                  AND legacy_worker_kind IS NOT NULL
                """).param("network", network).param("employee", employeeId).query(Long.class).optional()
                .orElseThrow(() -> new IllegalStateException("Missing scoped v1 worker alias"));
    }
}
