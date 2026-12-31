package org.example.delivery.fulfillment;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.time.BeijingTime;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class SortCredits {
    private final JdbcClient jdbc;

    SortCredits(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public Statement findMine(EmployeePrincipal employee, LocalDate date) {
        InboundReceipts.requireOperator(employee);
        LocalDate day = date == null ? BeijingTime.now().toLocalDate() : date;
        return jdbc.sql("""
                SELECT r.id AS receipt_id, p.waybill_no, r.credited_at, e.event_type, r.voided_at,
                       v.details->>'$.reason' AS void_reason
                FROM inbound_receipt r
                JOIN parcel p ON p.id = r.parcel_id
                JOIN parcel_event e ON e.id = r.credit_event_id
                LEFT JOIN parcel_event v ON v.id = r.credit_void_event_id AND v.id = r.void_event_id
                  AND v.event_type = 'INBOUND_VOIDED'
                WHERE r.network_id = :unit AND r.credited_employee_id = :employee
                  AND r.credited_at >= :start AND r.credited_at < :end
                  AND ((r.credit_void_event_id IS NULL AND r.voided_at IS NULL)
                       OR (v.id IS NOT NULL AND r.voided_at IS NOT NULL))
                ORDER BY r.credited_at DESC, r.id DESC
                """).param("unit", employee.unitId()).param("employee", employee.accountId())
                .param("start", day.atStartOfDay()).param("end", day.plusDays(1).atStartOfDay())
                .query(rows -> {
                    var items = new ArrayList<Credit>();
                    var voidedItems = new ArrayList<VoidedCredit>();
                    while (rows.next()) {
                        String receiptId = rows.getString("receipt_id");
                        String waybillNo = rows.getString("waybill_no");
                        LocalDateTime voidedAt = rows.getObject("voided_at", LocalDateTime.class);
                        if (voidedAt == null) {
                            items.add(new Credit(receiptId, waybillNo,
                                    BeijingTime.fromDatabase(rows.getObject("credited_at", LocalDateTime.class)),
                                    rows.getString("event_type")));
                        } else {
                            voidedItems.add(new VoidedCredit(receiptId, waybillNo, rows.getString("void_reason"),
                                    BeijingTime.fromDatabase(voidedAt)));
                        }
                    }
                    return new Statement(day, items.size(), items, voidedItems);
                });
    }

    record Credit(String receiptId, String waybillNo, OffsetDateTime creditedAt, String source) {}
    record VoidedCredit(String receiptId, String waybillNo, String reason, OffsetDateTime voidedAt) {}
    record Statement(LocalDate businessDate, int effectiveCount, List<Credit> items, List<VoidedCredit> voidedItems) {}
}
