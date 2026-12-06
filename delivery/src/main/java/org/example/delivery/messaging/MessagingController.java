package org.example.delivery.messaging;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/staff")
public class MessagingController {
    private final JdbcClient jdbc;
    private final MqDedupStore dedup;

    MessagingController(JdbcClient jdbc, MqDedupStore dedup) {
        this.jdbc = jdbc;
        this.dedup = dedup;
    }

    @GetMapping("/retention-alerts")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page<Alert> alerts(@AuthenticationPrincipal EmployeePrincipal employee,
                              @RequestParam(required = false) String level,
                              @RequestParam(required = false) String status,
                              @RequestParam(defaultValue = "1") int page,
                              @RequestParam(defaultValue = "20") int pageSize) {
        requireNetwork(employee, false);
        String kind = level == null ? null : switch (level) {
            case "6H" -> RetentionAlertConsumer.UNASSIGNED;
            case "24H" -> RetentionAlertConsumer.UNDELIVERED;
            default -> throw invalid();
        };
        if (status != null && !List.of("OPEN", "CLOSED").contains(status)) {
            throw invalid();
        }
        String from = """
                FROM parcel_exception e JOIN parcel p ON p.id = e.parcel_id AND p.network_id = e.network_id
                WHERE e.network_id = :network AND e.handling_unit_id = :network
                  AND e.kind IN ('RETENTION_6H_UNASSIGNED', 'RETENTION_24H_UNDELIVERED')
                  AND (:filter IS NULL OR e.kind = :filter) AND (:status IS NULL OR e.status = :status)
                """;
        return queryPage("e.id, e.parcel_id, p.waybill_no, e.kind, e.status, e.discovered_at",
                from, "e.discovered_at DESC, e.id DESC", page, pageSize,
                statement -> statement.param("network", employee.unitId()).param("filter", kind).param("status", status),
                (row, index) -> new Alert(row.getString(1), row.getString(2), row.getString(3), row.getString(4),
                        row.getString(5), BeijingTime.fromDatabase(row.getObject(6, LocalDateTime.class))));
    }

    @GetMapping("/mq/dlq")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page<DeadLetter> deadLetters(@AuthenticationPrincipal EmployeePrincipal employee,
                                        @RequestParam(defaultValue = "1") int page,
                                        @RequestParam(defaultValue = "20") int pageSize) {
        requireNetwork(employee, true);
        return queryPage("d.id, d.waybill_no, o.event_type, d.attempt_count, d.last_error, d.updated_at", """
                FROM mq_consume_dedup d JOIN outbox_event o ON d.biz_key = CONCAT('outbox:', o.id)
                WHERE o.network_id = :network AND d.consume_status = 'DLQ'
                """, "d.updated_at DESC, d.id DESC", page, pageSize,
                statement -> statement.param("network", employee.unitId()),
                (row, index) -> new DeadLetter(row.getString(1), row.getString(2), row.getString(3), row.getInt(4),
                        row.getString(5), BeijingTime.fromDatabase(row.getObject(6, LocalDateTime.class))));
    }

    @PostMapping("/mq/dlq/{dedupId}/replay")
    public Replay replay(@AuthenticationPrincipal EmployeePrincipal employee, @PathVariable long dedupId) {
        requireNetwork(employee, true);
        dedup.replay(employee.unitId(), dedupId);
        return new Replay(Long.toString(dedupId), "DONE");
    }

    @GetMapping("/notifications")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page<Notification> notifications(@AuthenticationPrincipal EmployeePrincipal employee,
                                            @RequestParam(required = false) String waybillNo,
                                            @RequestParam(required = false) Long parcelId,
                                            @RequestParam(defaultValue = "1") int page,
                                            @RequestParam(defaultValue = "20") int pageSize) {
        if (employee.unitId() != employee.networkId()) {
            throw forbidden();
        }
        if (waybillNo != null && (waybillNo.isBlank() || waybillNo.length() > 64)
                || parcelId != null && parcelId <= 0) {
            throw invalid();
        }
        return queryPage("id, parcel_id, waybill_no, channel, template_code, recipient_target, content, status, created_at",
                """
                FROM notify_record WHERE network_id = :network
                  AND (:waybill IS NULL OR waybill_no = :waybill) AND (:parcel IS NULL OR parcel_id = :parcel)
                """, "created_at DESC, id DESC", page, pageSize,
                statement -> statement.param("network", employee.unitId()).param("waybill", waybillNo).param("parcel", parcelId),
                (row, index) -> new Notification(row.getString(1), row.getString(2), row.getString(3), row.getString(4),
                        row.getString(5), row.getString(6), row.getString(7), row.getString(8),
                        BeijingTime.fromDatabase(row.getObject(9, LocalDateTime.class))));
    }

    private <T> Page<T> queryPage(String columns, String from, String order, int page, int size,
                                  java.util.function.UnaryOperator<JdbcClient.StatementSpec> bind, RowMapper<T> map) {
        if (page < 1 || size < 1 || size > 100) {
            throw invalid();
        }
        long total = bind.apply(jdbc.sql("SELECT COUNT(*) " + from)).query(Long.class).single();
        var items = bind.apply(jdbc.sql("SELECT " + columns + " " + from + " ORDER BY " + order
                        + " LIMIT :limit OFFSET :offset"))
                .param("limit", size).param("offset", (long) (page - 1) * size).query(map).list();
        return new Page<>(items, page, size, total);
    }

    private static void requireNetwork(EmployeePrincipal employee, boolean dispatcherOnly) {
        if (employee.unitId() != employee.networkId()
                || (!"NETWORK_DISPATCHER".equals(employee.role())
                && (dispatcherOnly || !"NETWORK_OPERATOR".equals(employee.role())))) {
            throw forbidden();
        }
    }

    private static ApiProblems.Failure forbidden() {
        return new ApiProblems.Failure(HttpStatus.FORBIDDEN, "FORBIDDEN", "当前岗位无权执行此操作。");
    }

    private static ApiProblems.Failure invalid() {
        return new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "筛选条件或分页参数无效。");
    }

    public record Page<T>(List<T> items, int page, int pageSize, long total) {}
    public record Alert(String id, String parcelId, String waybillNo, String kind, String status,
                        OffsetDateTime discoveredAt) {}
    public record DeadLetter(String id, String waybillNo, String eventType, int attemptCount, String lastError,
                             OffsetDateTime updatedAt) {}
    public record Replay(String id, String status) {}
    public record Notification(String id, String parcelId, String waybillNo, String channel, String templateCode,
                               String recipientTarget, String content, String status, OffsetDateTime createdAt) {}
}
