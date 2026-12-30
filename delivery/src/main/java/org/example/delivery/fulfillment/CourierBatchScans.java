package org.example.delivery.fulfillment;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.Supplier;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.operation.OperationReceipts;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
class CourierBatchScans {
    private static final int LIMIT = 100;
    private final JdbcClient jdbc;
    private final CourierPickups pickups;
    private final CourierDelivery delivery;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;

    CourierBatchScans(JdbcClient jdbc, CourierPickups pickups, CourierDelivery delivery,
                      ObjectMapper json, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.pickups = pickups;
        this.delivery = delivery;
        this.json = json;
        transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    ReceiptLookup receipt(EmployeePrincipal employee, String key) {
        long workerId = pickups.requireNetworkCourier(employee);
        OperationReceipts.requireOperationKey(key);
        String raw = jdbc.sql("""
                SELECT result FROM operation_receipt
                WHERE actor_type = 'EMPLOYEE' AND actor_id = :actor AND command = 'COURIER_BATCH_SCAN'
                  AND operation_key = :key AND result IS NOT NULL
                """).param("actor", employee.accountId()).param("key", key)
                .query(String.class).optional()
                .orElseThrow(() -> new ApiProblems.Failure(HttpStatus.NOT_FOUND, "OPERATION_NOT_FOUND",
                        "未查到这次离线扫码的已提交结果。"));
        JsonNode root = json.readTree(raw);
        JsonNode payload = root.has("result") && root.get("result").isObject() ? root.get("result") : root;
        String originUnitId = textOrNull(payload.get("originUnitId"));
        String recordedWorkerId = textOrNull(payload.get("workerId"));
        if (!Long.toString(employee.unitId()).equals(originUnitId)
                || !Long.toString(workerId).equals(recordedWorkerId)) {
            throw new ApiProblems.Failure(HttpStatus.NOT_FOUND, "OPERATION_NOT_FOUND",
                    "未查到这次离线扫码的已提交结果。");
        }
        String eventType = textOrNull(payload.get("eventType"));
        if (eventType == null && payload.has("pickedUpAt")) {
            eventType = "COURIER_PICKED_UP";
        }
        return new ReceiptLookup(
                key,
                true,
                textOrNull(payload.get("waybillNo")),
                eventType,
                textOrNull(payload.get("signType")),
                textOrNull(payload.get("reasonCode")));
    }

    private static String textOrNull(JsonNode node) {
        return node == null || node.isNull() ? null : node.asText();
    }

    SyncResult sync(EmployeePrincipal employee, List<OfflineEvent> events) {
        pickups.requireNetworkCourierRole(employee);
        requireSize(events);
        var accepted = new LinkedHashSet<String>();
        var rejected = new ArrayList<Rejection>();
        for (var event : events) {
            String key = event == null ? null : event.clientEventId();
            var rejection = attempt(key, () -> applyOffline(employee, event));
            if (rejection == null) {
                accepted.add(key);
            } else {
                rejected.add(rejection);
            }
        }
        return new SyncResult(List.copyOf(accepted), rejected);
    }

    BatchResult deliver(EmployeePrincipal employee, List<DeliveryItem> items, boolean failure) {
        pickups.requireNetworkCourierRole(employee);
        requireSize(items);
        var ordered = new ArrayList<DeliveryItem>(items);
        ordered.sort(Comparator.comparingLong(CourierBatchScans::parcelId));
        var succeeded = new LinkedHashSet<String>();
        var failed = new ArrayList<Rejection>();
        for (var item : ordered) {
            String key = item == null ? null : item.clientEventId();
            var rejection = attempt(key, () -> {
                long id = parcelId(item);
                if (id <= 0) {
                    throw InboundBatches.invalid("包裹标识无效。");
                }
                String reason = failure ? InboundBatches.requiredText(item.reasonCode(), 32, "失败原因") : null;
                String signType = failure ? null : CourierDelivery.normalizeSignType(item.signType());
                var scan = new BatchScan(key, failure ? "FAILURE" : "SIGNOFF", Long.toString(id), null,
                        failure ? reason : "SELF".equals(signType) ? null : signType,
                        CourierLoadReturns.optionalPositiveId(item.receivedEventId(), "领件事件标识"));
                return failure ? delivery.fail(employee, id, item.reasonCode(), key, scan)
                        : delivery.deliver(employee, id, item.signType(), key, scan);
            });
            if (rejection == null) {
                succeeded.add(key);
            } else {
                failed.add(rejection);
            }
        }
        return new BatchResult(List.copyOf(succeeded), failed);
    }

    private Rejection attempt(String key, Supplier<?> action) {
        try {
            OperationReceipts.requireOperationKey(key);
            transaction.execute(status -> action.get());
            return null;
        } catch (ApiProblems.Failure failure) {
            return new Rejection(key, failure.code(), failure.getMessage());
        }
    }

    private Object applyOffline(EmployeePrincipal employee, OfflineEvent event) {
        String waybill = InboundBatches.requiredText(event.waybillNo(), 64, "运单号");
        LocalDateTime time = parseTime(event.occurredAt());
        String action = event.action();
        if (action == null || event.payload() != null && !event.payload().isObject() && !event.payload().isNull()) {
            throw InboundBatches.invalid("请选择扫码动作并检查扫码参数。");
        }
        var payload = event.payload();
        return switch (action) {
            case "PICKUP" -> {
                var scan = new BatchScan(event.clientEventId(), action, waybill, time, null, null);
                yield pickups.pickup(employee, event.waybillNo(), event.clientEventId(), scan);
            }
            case "SIGNOFF", "FAILURE" -> {
                boolean failure = "FAILURE".equals(action);
                JsonNode reasonNode = payload == null ? null : payload.get("reasonCode");
                String reason = failure ? InboundBatches.requiredText(reasonNode, 32, "失败原因") : null;
                long id = jdbc.sql("SELECT id FROM parcel WHERE network_id = :unit AND waybill_no = :waybill")
                        .param("unit", employee.unitId()).param("waybill", waybill)
                        .query(Long.class).optional().orElseThrow(() -> new ApiProblems.Failure(
                                HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "未查到可操作的包裹。"));
                JsonNode signTypeNode = payload == null ? null : payload.get("signType");
                String signType = failure ? null : CourierDelivery.normalizeSignType(signTypeNode);
                var scan = new BatchScan(event.clientEventId(), action, waybill, time,
                        failure ? reason : "SELF".equals(signType) ? null : signType,
                        CourierLoadReturns.optionalPositiveId(payload == null ? null : payload.get("receivedEventId"), "领件事件标识"));
                yield failure ? delivery.fail(employee, id, reasonNode, event.clientEventId(), scan)
                        : delivery.deliver(employee, id, signTypeNode, event.clientEventId(), scan);
            }
            default -> throw InboundBatches.invalid("请选择有效的扫码动作。");
        };
    }

    private static LocalDateTime parseTime(String time) {
        if (time != null && time.endsWith("+08:00")) {
            try {
                OffsetDateTime parsed = OffsetDateTime.parse(time);
                if (parsed.getYear() >= 1000 && parsed.getYear() <= 9999) {
                    return BeijingTime.forDatabase(parsed.toInstant());
                }
            } catch (DateTimeParseException ignored) {
                // Report the same validation error for a malformed time or offset.
            }
        }
        throw InboundBatches.invalid("扫码时间须使用带 +08:00 的 ISO 8601 格式。");
    }

    private static long parcelId(DeliveryItem item) {
        if (item == null || item.parcelId() == null || !item.parcelId().matches("[1-9][0-9]{0,18}")) {
            return 0;
        }
        try {
            return Long.parseLong(item.parcelId());
        } catch (NumberFormatException failure) {
            return 0;
        }
    }

    private static void requireSize(List<?> entries) {
        if (entries == null || entries.isEmpty() || entries.size() > LIMIT) {
            throw InboundBatches.invalid("每次请提交 1 至 100 条作业。");
        }
    }

    record OfflineEvent(String clientEventId, JsonNode waybillNo, String action, String occurredAt, JsonNode payload) {}
    record DeliveryItem(String clientEventId, String parcelId, JsonNode reasonCode, JsonNode signType, JsonNode receivedEventId) {}
    record Rejection(String clientEventId, String code, String message) {}
    record SyncResult(List<String> accepted, List<Rejection> rejected) {}
    record BatchResult(List<String> succeeded, List<Rejection> failed) {}
    record ReceiptLookup(String clientEventId, boolean committed, String waybillNo, String eventType,
                         String signType, String reasonCode) {}
}
