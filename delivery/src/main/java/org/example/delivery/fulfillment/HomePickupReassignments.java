package org.example.delivery.fulfillment;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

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

/**
 * Dispatcher single- and batch-parcel reassignment for uncollected home-pickup parcels.
 */
@Service
class HomePickupReassignments {
    static final String COMMAND = "HOME_PICKUP_REASSIGNMENT";
    private static final int MAX_ITEMS = 100;

    private final JdbcClient jdbc;
    private final OperationReceipts operations;
    private final InboundReceipts events;
    private final ExternalIntercepts intercepts;
    private final ObjectMapper json;

    HomePickupReassignments(JdbcClient jdbc, OperationReceipts operations, InboundReceipts events,
                            ExternalIntercepts intercepts, ObjectMapper json) {
        this.jdbc = jdbc;
        this.operations = operations;
        this.events = events;
        this.intercepts = intercepts;
        this.json = json;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result reassign(EmployeePrincipal employee, Input input, String key) {
        InboundBatches.requireNetworkStaff(employee, true);
        OperationReceipts.requireOperationKey(key);
        if (input == null) {
            throw InboundBatches.invalid("请提交改派请求参数。");
        }
        long targetWorkerId = requiredPositiveId(input.targetWorkerId(), "目标配送员");
        String reason = InboundBatches.requiredText(input.reason(), 500, "改派原因");
        var selected = parseSelection(input.items());

        long unitId = employee.unitId();
        byte[] hash = OperationReceipts.hash(json.writeValueAsBytes(
                new Fingerprint(unitId, targetWorkerId, reason, selected)));
        var operation = operations.reserveOperation(employee.accountId(), COMMAND, key, hash);
        if (operation.result() != null) {
            Result replayed = json.readValue(operation.result(), Result.class);
            if (!Long.toString(unitId).equals(replayed.unitId())) {
                throw new SecurityException("Operation receipt does not belong to the current network");
            }
            return replayed;
        }

        // Strict repository lock order:
        // operation_receipt -> parcel (ascending id) -> parcel_authorization -> parcel_exception -> worker_profile (FOR SHARE).
        var lockedParcels = new TreeMap<Long, LockedParcel>();
        var lockedAuths = new TreeMap<Long, LockedAuth>();
        for (long parcelId : selected.keySet()) {
            jdbc.sql("""
                    SELECT id, waybill_no, stage, holder_kind, holder_unit_id, holder_worker_id, version
                    FROM parcel
                    WHERE id = :parcel AND network_id = :unit
                    FOR UPDATE
                    """).param("parcel", parcelId).param("unit", unitId)
                    .query((row, idx) -> new LockedParcel(
                            row.getLong("id"),
                            row.getString("waybill_no"),
                            row.getString("stage"),
                            row.getString("holder_kind"),
                            row.getObject("holder_unit_id", Long.class),
                            row.getObject("holder_worker_id", Long.class),
                            row.getLong("version")))
                    .optional().ifPresent(p -> lockedParcels.put(parcelId, p));

            if (lockedParcels.containsKey(parcelId)) {
                jdbc.sql("""
                        SELECT kind, status, unit_id, authorized_worker_id, earliest_pickup_date, version
                        FROM parcel_authorization
                        WHERE parcel_id = :parcel
                        FOR UPDATE
                        """).param("parcel", parcelId)
                        .query((row, idx) -> new LockedAuth(
                                row.getString("kind"),
                                row.getString("status"),
                                row.getLong("unit_id"),
                                row.getLong("authorized_worker_id"),
                                row.getObject("earliest_pickup_date", LocalDate.class),
                                row.getLong("version")))
                        .optional().ifPresent(a -> lockedAuths.put(parcelId, a));
            }
        }

        String targetWorkerName = jdbc.sql("""
                SELECT display_name FROM worker_profile
                WHERE id = :worker AND unit_id = :unit AND kind = 'NETWORK_COURIER' AND active = TRUE
                FOR SHARE
                """).param("worker", targetWorkerId).param("unit", unitId)
                .query(String.class).optional()
                .orElseThrow(() -> new ApiProblems.Failure(HttpStatus.CONFLICT, "TARGET_WORKER_UNAVAILABLE",
                        "目标配送员不存在、已停用或不属于当前网点。"));

        LocalDateTime now = BeijingTime.now();
        var reassigned = new ArrayList<ReassignedItem>();
        var failed = new ArrayList<FailedItem>();

        for (var entry : selected.entrySet()) {
            long parcelId = entry.getKey();
            var expectation = entry.getValue();
            var parcel = lockedParcels.get(parcelId);
            if (parcel == null) {
                failed.add(new FailedItem(Long.toString(parcelId), null, "PARCEL_NOT_FOUND", "本网点查不到该运单。"));
                continue;
            }
            if (expectation.expectedParcelVersion() != null && parcel.version() != expectation.expectedParcelVersion()) {
                failed.add(new FailedItem(Long.toString(parcelId), parcel.waybillNo(), "VERSION_CONFLICT",
                        "运单版本已变化，请刷新后重试。"));
                continue;
            }
            var auth = lockedAuths.get(parcelId);
            if (auth != null && "STATION_TRANSFER".equals(auth.kind())) {
                failed.add(new FailedItem(Long.toString(parcelId), parcel.waybillNo(), "PARCEL_IN_STATION_TRANSFER",
                        "该运单已安排驿站分拨，不可改派上门配送员。"));
                continue;
            }
            boolean hasActiveTripParcel = jdbc.sql("""
                    SELECT EXISTS (SELECT 1 FROM trip_parcel WHERE active_parcel_id = :parcel)
                    """).param("parcel", parcelId).query(Boolean.class).single();
            if (hasActiveTripParcel
                    || "OUT_FOR_DELIVERY".equals(parcel.stage())
                    || "WORKER".equals(parcel.holderKind())
                    || (auth != null && "USED".equals(auth.status()))) {
                failed.add(new FailedItem(Long.toString(parcelId), parcel.waybillNo(), "PARCEL_ALREADY_PICKED_UP",
                        "该运单已被配送员实领，请先走交接或回库流程。"));
                continue;
            }
            if (!"IN_STATION".equals(parcel.stage())
                    || !"NETWORK".equals(parcel.holderKind())
                    || !Objects.equals(parcel.holderUnitId(), unitId)
                    || parcel.holderWorkerId() != null) {
                failed.add(new FailedItem(Long.toString(parcelId), parcel.waybillNo(), "PARCEL_STATE_CONFLICT",
                        "该运单当前状态或实际保管方不支持改派。"));
                continue;
            }
            boolean quarantined = jdbc.sql("""
                    SELECT EXISTS (SELECT 1 FROM inbound_quarantine WHERE active_parcel_id = :parcel)
                    """).param("parcel", parcelId).query(Boolean.class).single();
            if (quarantined) {
                failed.add(new FailedItem(Long.toString(parcelId), parcel.waybillNo(), "PARCEL_QUARANTINED",
                        "该运单处于异常隔离中，不可改派。"));
                continue;
            }
            if (intercepts.hasOpenIntercept(parcelId)) {
                failed.add(new FailedItem(Long.toString(parcelId), parcel.waybillNo(), "PARCEL_INTERCEPTED",
                        "该运单有未处理拦截，不可改派。"));
                continue;
            }
            if (auth == null || !"HOME_PICKUP".equals(auth.kind()) || !"ACTIVE".equals(auth.status())
                    || auth.unitId() != unitId) {
                failed.add(new FailedItem(Long.toString(parcelId), parcel.waybillNo(), "AUTHORIZATION_NOT_REASSIGNABLE",
                        "该运单暂无可改派的有效上门分配。"));
                continue;
            }
            if (expectation.expectedAuthorizationVersion() != null
                    && auth.version() != expectation.expectedAuthorizationVersion()) {
                failed.add(new FailedItem(Long.toString(parcelId), parcel.waybillNo(), "AUTHORIZATION_VERSION_CONFLICT",
                        "该运单的分配版本已变化，请刷新后重试。"));
                continue;
            }
            if (auth.authorizedWorkerId() == targetWorkerId) {
                failed.add(new FailedItem(Long.toString(parcelId), parcel.waybillNo(), "ALREADY_ASSIGNED_TO_TARGET",
                        "该运单已分配给目标配送员，无需重复改派。"));
                continue;
            }

            long nextAuthVersion = auth.version() + 1;
            long nextParcelVersion = parcel.version() + 1;
            jdbc.sql("""
                    UPDATE parcel_authorization
                    SET authorized_worker_id = :target, version = :nextVersion
                    WHERE parcel_id = :parcel AND kind = 'HOME_PICKUP' AND status = 'ACTIVE'
                    """).param("target", targetWorkerId).param("nextVersion", nextAuthVersion)
                    .param("parcel", parcelId).update();
            jdbc.sql("""
                    UPDATE parcel
                    SET version = :nextVersion, updated_at = :now
                    WHERE id = :parcel
                    """).param("nextVersion", nextParcelVersion).param("now", now).param("parcel", parcelId).update();

            var details = json.createObjectNode()
                    .put("previousWorkerId", Long.toString(auth.authorizedWorkerId()))
                    .put("newWorkerId", Long.toString(targetWorkerId))
                    .put("targetWorkerName", targetWorkerName)
                    .put("reason", reason)
                    .put("authorizationVersion", Long.toString(nextAuthVersion));
            if (auth.earliestPickupDate() != null) {
                details.put("earliestPickupDate", auth.earliestPickupDate().toString());
            }
            long eventId = events.writeEvent(employee, parcelId, operation.id(), now, "HOME_PICKUP_REASSIGNED", details);
            reassigned.add(new ReassignedItem(
                    Long.toString(parcelId),
                    parcel.waybillNo(),
                    Long.toString(auth.authorizedWorkerId()),
                    Long.toString(targetWorkerId),
                    targetWorkerName,
                    Long.toString(nextParcelVersion),
                    Long.toString(nextAuthVersion),
                    auth.earliestPickupDate() == null ? null : auth.earliestPickupDate().toString(),
                    Long.toString(eventId)));
        }

        var result = new Result(
                Long.toString(unitId),
                Long.toString(targetWorkerId),
                targetWorkerName,
                reason,
                Long.toString(employee.accountId()),
                BeijingTime.fromDatabase(now),
                reassigned.size(),
                failed.size(),
                reassigned,
                failed);
        operations.completeOperation(operation.id(), result, now);
        return result;
    }

    private static TreeMap<Long, SelectionExpectation> parseSelection(List<ItemInput> items) {
        if (items == null || items.isEmpty() || items.size() > MAX_ITEMS) {
            throw InboundBatches.invalid("每次请选择 1 至 100 票需要改派的运单。");
        }
        var selected = new TreeMap<Long, SelectionExpectation>();
        for (var item : items) {
            if (item == null) {
                throw InboundBatches.invalid("请提供有效的运单改派条目。");
            }
            long parcelId = requiredPositiveId(item.parcelId(), "包裹标识");
            Long expectedParcelVersion = optionalNonNegativeId(item.expectedParcelVersion(), "包裹版本");
            Long expectedAuthVersion = optionalNonNegativeId(item.expectedAuthorizationVersion(), "授权版本");
            if (selected.putIfAbsent(parcelId, new SelectionExpectation(expectedParcelVersion, expectedAuthVersion)) != null) {
                throw InboundBatches.invalid("同一运单不能重复提交。");
            }
        }
        return selected;
    }

    private static long requiredPositiveId(JsonNode node, String label) {
        Long value = optionalNonNegativeId(node, label);
        if (value == null || value <= 0) {
            throw InboundBatches.invalid("请提供有效的" + label + "。");
        }
        return value;
    }

    private static Long optionalNonNegativeId(JsonNode node, String label) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isTextual()) {
            String text = node.asText();
            if (text.matches("\\d{1,19}")) {
                try {
                    return Long.parseLong(text);
                } catch (NumberFormatException ignored) {
                    // fall through
                }
            }
            throw InboundBatches.invalid(label + "格式无效。");
        }
        if (node.isIntegralNumber() && node.canConvertToLong()) {
            long value = node.asLong();
            if (value >= 0) {
                return value;
            }
        }
        throw InboundBatches.invalid(label + "格式无效。");
    }

    record Input(JsonNode targetWorkerId, JsonNode reason, List<ItemInput> items) {}
    record ItemInput(JsonNode parcelId, JsonNode expectedParcelVersion, JsonNode expectedAuthorizationVersion) {}
    private record SelectionExpectation(Long expectedParcelVersion, Long expectedAuthorizationVersion) {}
    private record Fingerprint(long unitId, long targetWorkerId, String reason,
                               Map<Long, SelectionExpectation> items) {}
    private record LockedParcel(long id, String waybillNo, String stage, String holderKind,
                                Long holderUnitId, Long holderWorkerId, long version) {}
    private record LockedAuth(String kind, String status, long unitId, long authorizedWorkerId,
                              LocalDate earliestPickupDate, long version) {}
    record ReassignedItem(String parcelId, String waybillNo, String previousWorkerId, String newWorkerId,
                          String newWorkerName, String parcelVersion, String authorizationVersion,
                          String earliestPickupDate, String eventId) {}
    record FailedItem(String parcelId, String waybillNo, String code, String message) {}
    record Result(String unitId, String targetWorkerId, String targetWorkerName, String reason,
                  String reassignedBy, OffsetDateTime reassignedAt, int reassignedCount, int failedCount,
                  List<ReassignedItem> reassigned, List<FailedItem> failed) {}
}
