package org.example.delivery.fulfillment;

import java.time.OffsetDateTime;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.operation.OperationReceipts;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
class InboundReceiptVoids {
    private final JdbcClient jdbc;
    private final OperationReceipts operations;
    private final InboundReceipts events;
    private final ObjectMapper json;

    InboundReceiptVoids(JdbcClient jdbc, OperationReceipts operations, InboundReceipts events, ObjectMapper json) {
        this.jdbc = jdbc;
        this.operations = operations;
        this.events = events;
        this.json = json;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result voidReceipt(EmployeePrincipal employee, long id, Input input, String key) {
        InboundBatches.requireNetworkStaff(employee, true);
        OperationReceipts.requireOperationKey(key);
        String reason = InboundBatches.requiredText(input.reason(), 256, "作废原因");
        long expectedVersion = parseVersion(input.expectedVersion());
        long unit = employee.unitId();
        var target = jdbc.sql("""
                SELECT r.parcel_id, r.batch_id, r.scan_event_id
                FROM inbound_receipt r JOIN parcel p ON p.id = r.parcel_id
                WHERE r.id = :id AND p.network_id = :unit
                """).param("id", id).param("unit", unit)
                .query((row, index) -> new Target(row.getLong(1), row.getLong(2), row.getLong(3)))
                .optional().orElseThrow(InboundReceiptVoids::notFound);
        var operation = operations.reserveOperation(employee.accountId(), "INBOUND_RECEIPT_VOID", key,
                OperationReceipts.hash(json.writeValueAsBytes(new Request(id, expectedVersion, reason))));
        if (operation.result() != null) {
            return json.readValue(operation.result(), Result.class);
        }

        long parcel = target.parcelId();
        var locked = jdbc.sql("""
                SELECT stage, version, holder_kind = 'NETWORK' AND holder_unit_id = :unit
                       AND holder_employee_id IS NULL AND holder_station_id IS NULL AS in_network
                FROM parcel WHERE id = :parcel AND network_id = :unit FOR UPDATE
                """).param("parcel", parcel).param("unit", unit)
                .query((row, index) -> new LockedParcel(row.getString(1), row.getLong(2), row.getBoolean(3)))
                .optional().orElseThrow(InboundReceiptVoids::notFound);
        if (locked.version() != expectedVersion) {
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "VERSION_CONFLICT", "包裹已更新，请刷新后核对。");
        }
        String stage = ParcelStateMachine.advance(locked.stage(), ParcelStateMachine.Action.VOID_RECEIPT);
        String status = jdbc.sql("SELECT status FROM parcel_authorization WHERE parcel_id = :parcel FOR UPDATE")
                .param("parcel", parcel).query(String.class).optional().orElse("");
        if (!locked.inNetwork() || "ACTIVE".equals(status) || jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM parcel_event e JOIN custody_handover h ON h.event_id = e.id
                    WHERE e.parcel_id = :parcel AND e.id > :scan
                )
                """).param("parcel", parcel).param("scan", target.scanEventId()).query(Boolean.class).single()) {
            throw conflict();
        }

        var now = BeijingTime.now();
        var details = json.createObjectNode().put("receiptId", Long.toString(id))
                .put("batchId", Long.toString(target.batchId())).put("reason", reason);
        long event = events.writeEvent(employee, parcel, operation.id(), now, "INBOUND_VOIDED", details);
        if (jdbc.sql("""
                UPDATE inbound_receipt SET void_event_id = :event, voided_at = :now
                WHERE id = :id AND active_parcel_id = :parcel
                """).param("event", event).param("now", now).param("id", id).param("parcel", parcel).update() != 1) {
            throw conflict();
        }
        jdbc.sql("UPDATE sort_credit SET void_event_id = :event WHERE receipt_id = :id AND void_event_id IS NULL")
                .param("event", event).param("id", id).update();
        jdbc.sql("""
                UPDATE parcel SET stage = :stage, holder_kind = NULL, holder_unit_id = NULL,
                    assigned_employee_id = NULL, assigned_event_id = NULL,
                    address_area_id = NULL, address_area_name = NULL, pending_area_reason = NULL,
                    version = version + 1, updated_at = :now
                WHERE id = :parcel
                """).param("stage", stage).param("now", now).param("parcel", parcel).update();
        var result = new Result(Long.toString(id), Long.toString(parcel), Long.toString(locked.version() + 1),
                Long.toString(event), reason, BeijingTime.fromDatabase(now));
        operations.completeOperation(operation.id(), result, now);
        return result;
    }

    private static long parseVersion(JsonNode input) {
        if (input != null && input.isTextual() && input.asText().matches("0|[1-9][0-9]{0,18}")) {
            try {
                return Long.parseLong(input.asText());
            } catch (NumberFormatException ignored) {
                // Use the same error for malformed and out-of-range input.
            }
        }
        throw InboundBatches.invalid("请提交有效的包裹版本。");
    }

    private static ApiProblems.Failure notFound() {
        return new ApiProblems.Failure(HttpStatus.NOT_FOUND, "INBOUND_RECEIPT_NOT_FOUND", "本网点查不到该入站记录。");
    }

    private static ApiProblems.Failure conflict() {
        return new ApiProblems.Failure(HttpStatus.CONFLICT, "PARCEL_STATE_CONFLICT", "实收已作废或存在授权或实物交接，请重新核对。");
    }

    private record Target(long parcelId, long batchId, long scanEventId) {}
    private record LockedParcel(String stage, long version, boolean inNetwork) {}
    private record Request(long receiptId, long expectedVersion, String reason) {}
    record Input(JsonNode reason, JsonNode expectedVersion) {}
    record Result(String receiptId, String parcelId, String parcelVersion, String voidEventId,
                  String reason, OffsetDateTime voidedAt) {}
}
