package org.example.delivery.fulfillment;

import java.time.LocalDateTime;
import java.util.HexFormat;

import org.example.delivery.operation.OperationReceipts;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class ExternalIntercepts {
    private static final String COMMAND = "ECOMMERCE_INTERCEPT";
    private final JdbcClient jdbc;
    private final OperationReceipts operations;
    private final InboundReceipts events;
    private final ObjectMapper json;
    private final ApplicationEventPublisher publisher;
    private final String networkCode;

    ExternalIntercepts(JdbcClient jdbc, OperationReceipts operations, InboundReceipts events, ObjectMapper json,
                       ApplicationEventPublisher publisher,
                       @Value("${delivery.ecommerce-webhook.network-code:}") String networkCode) {
        this.jdbc = jdbc;
        this.operations = operations;
        this.events = events;
        this.json = json;
        this.publisher = publisher;
        this.networkCode = networkCode;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result register(Command input, String key) {
        long network = jdbc.sql("SELECT id FROM org_unit WHERE code=:code AND kind='NETWORK' AND active=TRUE")
                .param("code", networkCode).query(Long.class).optional().orElseThrow(() ->
                        new ApiProblems.Failure(HttpStatus.FORBIDDEN, "FORBIDDEN", "回调未绑定履约网点。"));
        byte[] hash = OperationReceipts.hash(json.writeValueAsBytes(input));
        var operation = operations.reserveOperation(OperationReceipts.ActorType.WEBHOOK, network, COMMAND, key, hash);

        var parcel = jdbc.sql("""
                SELECT id, stage, holder_kind, holder_unit_id, holder_employee_id FROM parcel
                WHERE network_id=:network AND waybill_no=:waybill FOR UPDATE
                """).param("network", network).param("waybill", input.waybillNo())
                .query((row, index) -> new Parcel(row.getLong("id"), row.getString("stage"),
                        row.getString("holder_kind"), row.getObject("holder_unit_id", Long.class),
                        row.getObject("holder_employee_id", Long.class)))
                .optional().orElseThrow(() ->
                        new ApiProblems.Failure(HttpStatus.NOT_FOUND, "WAYBILL_NOT_FOUND", "查不到该网点的运单。"));
        if (operation.result() != null) {
            return json.readValue(operation.result(), Result.class);
        }

        ParcelStateMachine.requireInterceptable(parcel.stage());
        Long revokedItem = uncollectedAuthorization(network, parcel);
        boolean revoked = revokedItem != null;
        var now = BeijingTime.now();
        var exception = jdbc.sql("""
                SELECT id FROM issue_case
                WHERE category='INTERCEPT' AND reported_parcel_id=:parcel AND kind=:kind AND status='OPEN'
                ORDER BY id DESC LIMIT 1 FOR UPDATE
                """).param("parcel", parcel.id()).param("kind", input.kind().name()).query(Long.class).optional();
        long exceptionId = exception.orElseGet(() -> insertException(network, parcel, input.kind(), now));

        String fingerprint = HexFormat.of().formatHex(hash);
        var previous = jdbc.sql("""
                SELECT event_id FROM issue_action
                WHERE issue_id=:exception AND action_type='WEBHOOK_RECEIVED'
                  AND JSON_UNQUOTE(JSON_EXTRACT(details, '$.requestHash'))=:fingerprint
                ORDER BY id LIMIT 1
                """).param("exception", exceptionId).param("fingerprint", fingerprint).query(Long.class).optional();
        if (revoked && previous.isPresent()) {
            // A previous open intercept must have prevented a new publication. Do not bind an unrelated event.
            throw new IllegalStateException("Active transfer authority appeared during an open intercept");
        }
        long eventId = previous.orElseGet(() ->
                recordRequest(network, parcel, input, operation.id(), exceptionId, fingerprint, revoked, now));
        if (revokedItem != null) {
            TransferAuthority.linkEvent(jdbc,revokedItem,parcel.id(),eventId);
            TransferAuthority.requireOne(jdbc.sql("""
                    UPDATE transfer_item SET authorization_status='REVOKED',earliest_pickup_date=NULL,
                      authorization_version=authorization_version+1,release_event_id=:event
                    WHERE id=:item AND authorization_status='ACTIVE' AND sent_event_id IS NULL
                    """).param("event",eventId).param("item",revokedItem).update());
        }
        var result = new Result(Long.toString(exceptionId), Long.toString(eventId), input.kind(), "OPEN");
        operations.completeOperation(operation.id(), result, now);
        if (previous.isEmpty() && "WORKER".equals(parcel.holderKind()) && parcel.holderWorkerId() != null) {
            publisher.publishEvent(new CourierInterceptNotifications.Changed(network, parcel.holderWorkerId(), exceptionId));
        }
        return result;
    }

    // Call under the parcel lock when deciding whether to issue or restore an outbound authorization.
    public boolean hasOpenIntercept(long parcel) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM issue_case WHERE category='INTERCEPT' AND reported_parcel_id=:parcel AND status='OPEN'
                    AND kind IN ('INTERCEPT_REFUND','REROUTE_REQUEST'))
                """).param("parcel", parcel).query(Boolean.class).single();
    }

    private long insertException(long network, Parcel parcel, Kind kind, LocalDateTime now) {
        var inserted = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO issue_case (network_id,category,reported_parcel_id,linked_parcel_id,kind,discovered_phase,discovered_unit_id,
                    handling_unit_id,status,discovered_at)
                VALUES (:network,'INTERCEPT',:parcel,:parcel,:kind,:stage,:network,:network,'OPEN',:now)
                """).param("network", network).param("parcel", parcel.id()).param("kind", kind.name())
                .param("stage", parcel.stage()).param("now", now).update(inserted, "id");
        return inserted.getKey().longValue();
    }

    private Long uncollectedAuthorization(long network, Parcel parcel) {
        if (!"NETWORK".equals(parcel.holderKind()) || !Long.valueOf(network).equals(parcel.holderUnitId())) return null;
        return jdbc.sql("""
                SELECT id FROM transfer_item WHERE active_parcel_id=:parcel AND network_id=:network
                  AND authorization_status='ACTIVE' AND sent_event_id IS NULL FOR UPDATE
                """).param("parcel",parcel.id()).param("network",network).query(Long.class).optional().orElse(null);
    }

    private long recordRequest(long network, Parcel parcel, Command input, long operationId, long exceptionId,
                               String fingerprint, boolean revoked, LocalDateTime now) {
        long eventId = events.writeEvent(null, network, parcel.id(), operationId, now, input.kind().name(),
                json.createObjectNode().put("exceptionId", Long.toString(exceptionId)).put("authorizationRevoked", revoked));
        var details = json.createObjectNode().put("requestHash", fingerprint);
        if (input.newAddress() != null) {
            details.put("newAddress", input.newAddress());
        }
        jdbc.sql("""
                INSERT INTO issue_action (network_id,issue_id,event_id,action_type,acted_at,reason,details,operation_receipt_id,resolved_parcel_id)
                VALUES (:network,:exception,:event,'WEBHOOK_RECEIVED',:now,'外部电商提交履约拦截待办。',:details,:operation,:parcel)
                """).param("network",network).param("parcel",parcel.id()).param("operation",operationId).param("exception", exceptionId).param("event", eventId).param("now", now)
                .param("details", json.writeValueAsString(details)).update();
        return eventId;
    }

    enum Kind { INTERCEPT_REFUND, REROUTE_REQUEST }

    record Input(JsonNode waybillNo, JsonNode kind, JsonNode newAddress, JsonNode idempotencyKey) {
        String bodyKey() {
            return idempotencyKey == null ? null : InboundBatches.requiredText(idempotencyKey, 64, "操作标识");
        }

        Command command() {
            String waybill = InboundBatches.requiredText(waybillNo, 64, "运单号");
            Kind requestKind = switch (InboundBatches.requiredText(kind, 32, "拦截类型")) {
                case "INTERCEPT_REFUND" -> Kind.INTERCEPT_REFUND;
                case "REROUTE_REQUEST" -> Kind.REROUTE_REQUEST;
                default -> throw InboundBatches.invalid("请提供有效的拦截类型。");
            };
            if (requestKind == Kind.INTERCEPT_REFUND && newAddress != null && !newAddress.isNull()) {
                throw InboundBatches.invalid("退款拦截无需新地址。");
            }
            String address = requestKind == Kind.REROUTE_REQUEST
                    ? InboundBatches.requiredText(newAddress, 255, "新地址") : null;
            return new Command(waybill, requestKind, address);
        }
    }

    record Command(String waybillNo, Kind kind, String newAddress) {}
    record Result(String exceptionId, String eventId, Kind kind, String status) {}
    private record Parcel(long id, String stage, String holderKind, Long holderUnitId, Long holderWorkerId) {}
}
