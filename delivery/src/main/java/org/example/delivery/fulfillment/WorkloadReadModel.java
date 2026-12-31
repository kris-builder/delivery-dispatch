package org.example.delivery.fulfillment;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Staff workload is a read-only projection of committed operational facts. */
@Service
class WorkloadReadModel {
    private static final String COUNTS = """
            WITH employee_scope AS (
                SELECT id, role_code,
                       COALESCE(NULLIF(display_name, ''), employee_no, login_name, CAST(id AS CHAR)) AS employee_name
                FROM employee
                WHERE network_id = :network AND (:dispatcher OR id = :viewer)
            ), sort_counts AS (
                SELECT r.credited_employee_id AS employee_id, COUNT(*) AS item_count
                FROM inbound_receipt r
                JOIN employee_scope s ON s.id = r.credited_employee_id
                WHERE r.network_id = :network AND r.credit_event_id IS NOT NULL
                  AND r.credited_at >= :start AND r.credited_at < :end
                  AND r.credit_void_event_id IS NULL AND r.voided_at IS NULL
                GROUP BY r.credited_employee_id
            ), delivered_counts AS (
                SELECT h.from_employee_id AS employee_id, COUNT(DISTINCT d.parcel_id) AS item_count
                FROM delivery_action d
                JOIN parcel p ON p.id = d.parcel_id AND p.network_id = d.network_id AND p.stage = 'DELIVERED'
                JOIN custody_handover h ON h.event_id = d.event_id AND h.from_kind = 'WORKER'
                    AND h.to_kind = 'RECIPIENT'
                JOIN employee_scope s ON s.id = h.from_employee_id
                WHERE d.network_id = :network AND d.row_kind = 'RESULT' AND d.action_kind = 'DELIVERED_TO_RECIPIENT'
                  AND d.occurred_at >= :start AND d.occurred_at < :end
                  AND NOT EXISTS (
                      SELECT 1 FROM delivery_action replacement
                      WHERE replacement.parcel_id = d.parcel_id AND replacement.row_kind = 'RESULT'
                        AND replacement.supersedes_action_id = d.id
                  )
                  AND NOT EXISTS (
                      SELECT 1 FROM delivery_action newer
                      WHERE newer.parcel_id = d.parcel_id AND newer.row_kind = 'RESULT'
                        AND newer.action_kind IN ('DELIVERED_TO_RECIPIENT', 'STATION_PICKED_UP')
                        AND (newer.occurred_at > d.occurred_at
                             OR (newer.occurred_at = d.occurred_at AND newer.id > d.id))
                        AND NOT EXISTS (
                            SELECT 1 FROM delivery_action replacement
                            WHERE replacement.parcel_id = newer.parcel_id AND replacement.row_kind = 'RESULT'
                              AND replacement.supersedes_action_id = newer.id
                        )
                  )
                GROUP BY h.from_employee_id
            ), issue_counts AS (
                SELECT i.responsible_employee_id AS employee_id, COUNT(*) AS item_count
                FROM issue_case i
                JOIN employee_scope s ON s.id = i.responsible_employee_id
                WHERE i.network_id = :network AND i.status = 'OPEN'
                GROUP BY i.responsible_employee_id
            )
            SELECT s.id, s.employee_name, s.role_code,
                   COALESCE(sc.item_count, 0) AS sort_count,
                   COALESCE(dc.item_count, 0) AS delivered_count,
                   COALESCE(ic.item_count, 0) AS open_issue_count
            FROM employee_scope s
            LEFT JOIN sort_counts sc ON sc.employee_id = s.id
            LEFT JOIN delivered_counts dc ON dc.employee_id = s.id
            LEFT JOIN issue_counts ic ON ic.employee_id = s.id
            ORDER BY s.role_code, s.employee_name, s.id
            """;

    private final JdbcClient jdbc;

    WorkloadReadModel(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public Statement find(EmployeePrincipal employee, String requestedDate) {
        boolean dispatcher = employee != null && "NETWORK_DISPATCHER".equals(employee.role());
        if (employee == null || employee.unitId() != employee.networkId()
                || (!dispatcher && !"NETWORK_OPERATOR".equals(employee.role())
                    && !"NETWORK_COURIER".equals(employee.role()))) {
            throw new SecurityException("Only dispatchers and network operators or couriers may read workload");
        }
        LocalDate day = businessDate(requestedDate);
        // Current open issues are deliberately not filtered by the selected daily work interval.
        // Each parcel contributes only its latest unsuperseded terminal action, even across days.
        var items = jdbc.sql(COUNTS).param("network", employee.networkId())
                .param("dispatcher", dispatcher).param("viewer", employee.accountId())
                .param("start", day.atStartOfDay()).param("end", day.plusDays(1).atStartOfDay())
                .query((row, index) -> new Item(Long.toString(row.getLong("id")), row.getString("employee_name"),
                        row.getString("role_code"), row.getLong("sort_count"), row.getLong("delivered_count"),
                        row.getLong("open_issue_count"))).list();
        return new Statement(day, items);
    }

    private static LocalDate businessDate(String value) {
        if (value == null) {
            return BeijingTime.now().toLocalDate();
        }
        if (value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
            try {
                var parsed = LocalDate.parse(value);
                // The exclusive upper bound must fit in MySQL DATETIME too.
                if (parsed.getYear() >= 1000 && parsed.isBefore(LocalDate.of(9999, 12, 31))) {
                    return parsed;
                }
            } catch (DateTimeParseException ignored) {
                // Normalize invalid calendar dates to the API problem below.
            }
        }
        throw new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                "业务日必须是有效的 YYYY-MM-DD 日期。");
    }

    record Statement(LocalDate businessDate, List<Item> items) {}
    record Item(String employeeId, String employeeName, String role, long sortCount, long deliveredCount,
                long openIssueCount) {}
}
