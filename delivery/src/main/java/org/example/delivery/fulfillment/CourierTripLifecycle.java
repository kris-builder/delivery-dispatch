package org.example.delivery.fulfillment;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonInclude;

import org.example.delivery.eta.TripEta;
import org.example.delivery.fulfillment.CourierPickupQueries.AuthorizationSource;
import org.example.delivery.fulfillment.CourierPickupQueries.LockedAuthorization;
import org.example.delivery.fulfillment.CourierPickupQueries.LockedParcel;
import org.example.delivery.fulfillment.CourierPickups.Area;
import org.example.delivery.fulfillment.CourierPickups.LoadReturnOperation;
import org.example.delivery.fulfillment.CourierPickups.LoadReturnResult;
import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.operation.OperationReceipts;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Courier load-return state transitions under the repository's strict READ_COMMITTED lock order.
 */
@Component
class CourierTripLifecycle {
    static final String OUTCOME_LOAD_RETURNED = "LOAD_RETURNED";
    static final String REASON_LOAD_RETURN = "LOAD_RETURN";
    static final String REASON_DEFER_NEXT_DAY = "DEFER_NEXT_DAY";
    private static final Set<String> LOAD_RETURN_REASONS = Set.of(REASON_LOAD_RETURN, REASON_DEFER_NEXT_DAY);
    private static final String EVENT_LOAD_RETURNED = "COURIER_LOAD_RETURNED";

    private final JdbcClient jdbc;
    private final OperationReceipts operations;
    private final InboundReceipts events;
    private final ObjectMapper json;
    private final TripEta eta;
    private final ExternalIntercepts intercepts;
    private final CourierPickupQueries queries;

    CourierTripLifecycle(JdbcClient jdbc, OperationReceipts operations, InboundReceipts events, ObjectMapper json,
                         TripEta eta, ExternalIntercepts intercepts, CourierPickupQueries queries) {
        this.jdbc = jdbc;
        this.operations = operations;
        this.events = events;
        this.json = json;
        this.eta = eta;
        this.intercepts = intercepts;
        this.queries = queries;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    LoadReturnOperation loadReturn(EmployeePrincipal employee, long tripId, JsonNode waybillNode,
                                   JsonNode reasonNode, JsonNode tripParcelIdNode,
                                   JsonNode receivedEventIdNode, String key) {
        long workerId = queries.requireNetworkCourier(employee);
        if (tripId <= 0) {
            throw InboundBatches.invalid("趟次标识无效。");
        }
        OperationReceipts.requireOperationKey(key);
        String waybillNo = InboundBatches.requiredText(waybillNode, 64, "运单号");
        String reasonCode = normalizeLoadReturnReason(reasonNode);
        Long expectedTripParcelId = optionalPositiveId(tripParcelIdNode, "领件明细标识");
        Long expectedReceivedEventId = optionalPositiveId(receivedEventIdNode, "领件事件标识");

        byte[] hash = OperationReceipts.hash(json.writeValueAsBytes(new LoadReturnFingerprint(
                tripId, waybillNo, REASON_DEFER_NEXT_DAY.equals(reasonCode) ? reasonCode : null,
                expectedTripParcelId, expectedReceivedEventId)));
        var operation = operations.reserveOperation(employee.accountId(), CourierPickups.LOAD_RETURN_COMMAND, key, hash);
        if (operation.result() != null) {
            LoadReturnOperation replayed = json.readValue(operation.result(), LoadReturnOperation.class);
            CourierPickupQueries.verifyOwnership(employee, workerId,
                    replayed.result().originUnitId(), replayed.result().workerId());
            return replayed;
        }

        long unitId = employee.unitId();
        // Keep the exact same lock order as pickup(): parcel -> parcel_authorization -> worker_profile
        // -> duty_shift -> shift_member -> delivery_trip -> trip_parcel.
        var parcel = queries.lockParcelForUpdate(unitId, waybillNo)
                .orElseThrow(CourierTripLifecycle::loadReturnNotAuthorized);
        var authOpt = queries.lockAuthorizationForUpdate(parcel.id());
        queries.requireLockedActiveCourier(workerId, unitId);

        LocalDate preLockDay = BeijingTime.today();
        boolean onDutyToday = authOpt.isPresent()
                && authOpt.get().unitId() == unitId
                && queries.lockDailyOnDutyShiftForShare(unitId, workerId, preLockDay).isPresent();

        var trip = jdbc.sql("""
                SELECT id, origin_unit_id, worker_id, shift_id, status
                FROM delivery_trip
                WHERE id = :tripId
                FOR UPDATE
                """).param("tripId", tripId)
                .query((row, index) -> new LockedTripStatus(
                        row.getLong("id"),
                        row.getLong("origin_unit_id"),
                        row.getLong("worker_id"),
                        row.getLong("shift_id"),
                        row.getString("status")))
                .optional()
                .filter(t -> t.originUnitId() == unitId && t.workerId() == workerId)
                .orElseThrow(CourierTripLifecycle::loadReturnNotAuthorized);

        // Verify parcel handover ownership in this trip BEFORE reporting trip status so unrelated
        // in-station waybills and unknown waybills fail with the same 403 LOAD_RETURN_NOT_AUTHORIZED.
        var tripParcels = jdbc.sql("""
                SELECT id, received_event_id, closed_event_id, outcome
                FROM trip_parcel
                WHERE trip_id = :tripId AND parcel_id = :parcel
                ORDER BY id DESC
                FOR UPDATE
                """).param("tripId", trip.id()).param("parcel", parcel.id())
                .query((row, index) -> new LockedTripParcel(
                        row.getLong("id"),
                        row.getLong("received_event_id"),
                        row.getObject("closed_event_id", Long.class),
                        row.getString("outcome")))
                .list();

        if (tripParcels.isEmpty()) {
            throw loadReturnNotAuthorized();
        }

        if (!"OPEN".equals(trip.status()) && !"ROLLED_OVER".equals(trip.status())) {
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "TRIP_NOT_OPEN",
                    "该趟次已关闭，无法办理装车回库。");
        }

        LockedTripParcel target;
        if (expectedTripParcelId != null || expectedReceivedEventId != null) {
            target = tripParcels.stream()
                    .filter(tp -> (expectedTripParcelId == null || tp.id() == expectedTripParcelId)
                            && (expectedReceivedEventId == null || tp.receivedEventId() == expectedReceivedEventId))
                    .findFirst()
                    .orElseThrow(CourierTripLifecycle::loadReturnStateConflict);
        } else {
            target = tripParcels.getFirst();
        }
        if (target.closedEventId() != null) {
            boolean hasActiveTripParcel = jdbc.sql("""
                    SELECT EXISTS (SELECT 1 FROM trip_parcel WHERE active_parcel_id = :parcel)
                    """).param("parcel", parcel.id()).query(Boolean.class).single();
            boolean hasNewerTripParcel = jdbc.sql("""
                    SELECT EXISTS (SELECT 1 FROM trip_parcel WHERE parcel_id = :parcel AND id > :targetId)
                    """).param("parcel", parcel.id()).param("targetId", target.id()).query(Boolean.class).single();
            if (OUTCOME_LOAD_RETURNED.equals(target.outcome())
                    && !hasActiveTripParcel
                    && !hasNewerTripParcel
                    && "IN_STATION".equals(parcel.stage())
                    && "NETWORK".equals(parcel.holderKind())
                    && Objects.equals(parcel.holderUnitId(), unitId)
                    && parcel.holderWorkerId() == null) {
                return recordDuplicateLoadReturn(unitId, workerId, trip, parcel, authOpt.orElse(null),
                        target, operation.id());
            }
            throw loadReturnStateConflict();
        }

        String nextStage = ParcelStateMachine.advance(parcel.stage(), ParcelStateMachine.Action.RETURN_LOAD);
        if (target.outcome() != null
                || !"WORKER".equals(parcel.holderKind())
                || parcel.holderUnitId() != null
                || !Objects.equals(parcel.holderWorkerId(), workerId)) {
            throw loadReturnStateConflict();
        }

        boolean quarantined = jdbc.sql("SELECT EXISTS (SELECT 1 FROM inbound_quarantine WHERE active_parcel_id = :parcel)")
                .param("parcel", parcel.id()).query(Boolean.class).single();
        if (quarantined) {
            throw loadReturnStateConflict();
        }

        boolean hasDeliveryOrReturnEvent = jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM parcel_event
                    WHERE parcel_id = :parcel AND id > :receivedEventId
                      AND (event_type LIKE 'DELIVERY_%'
                           OR event_type LIKE 'DELIVERED%'
                           OR event_type LIKE '%RETURN%'
                           OR event_type LIKE '%EXCEPTION%')
                )
                """).param("parcel", parcel.id()).param("receivedEventId", target.receivedEventId())
                .query(Boolean.class).single();
        if (hasDeliveryOrReturnEvent) {
            throw loadReturnStateConflict();
        }

        var receivedSource = readAuthorizationSource(target.receivedEventId());
        // Re-read Beijing time after all locks so midnight crossings during lock waits cannot resurrect authorization.
        LocalDateTime now = BeijingTime.now();
        boolean deferNextDay = REASON_DEFER_NEXT_DAY.equals(reasonCode);
        boolean restoreAuth = !deferNextDay
                && authOpt.isPresent()
                && !intercepts.hasOpenIntercept(parcel.id())
                && canRestoreAuthorization(authOpt.get(), unitId, workerId,
                        receivedSource, onDutyToday && now.toLocalDate().equals(preLockDay));

        long nextParcelVersion = parcel.version() + 1;
        jdbc.sql("""
                UPDATE parcel
                SET stage = :stage, holder_kind = 'NETWORK', holder_unit_id = :unit,
                    holder_worker_id = NULL, version = :nextVersion, updated_at = :now
                WHERE id = :parcel
                """).param("stage", nextStage).param("unit", unitId).param("nextVersion", nextParcelVersion)
                .param("now", now).param("parcel", parcel.id()).update();

        String finalAuthStatus = authOpt.map(LockedAuthorization::status).orElse(null);
        String finalAuthVersion = authOpt.map(a -> Long.toString(a.version())).orElse(null);
        String earliestPickupDateText = null;
        if (deferNextDay) {
            boolean hasIntercept = intercepts.hasOpenIntercept(parcel.id());
            if (!hasIntercept
                    && authOpt.isPresent()
                    && "HOME_PICKUP".equals(authOpt.get().kind())
                    && "USED".equals(authOpt.get().status())
                    && authOpt.get().unitId() == unitId
                    && authOpt.get().authorizedWorkerId() == workerId
                    && authOpt.get().source().equals(receivedSource)) {
                LocalDate earliestDate = now.toLocalDate().plusDays(1);
                long nextAuthVersion = authOpt.get().version() + 1;
                jdbc.sql("""
                        UPDATE parcel_authorization
                        SET status = 'ACTIVE', earliest_pickup_date = :earliestDate, version = :nextVersion
                        WHERE parcel_id = :parcel AND status = 'USED'
                        """).param("earliestDate", earliestDate).param("nextVersion", nextAuthVersion)
                        .param("parcel", parcel.id()).update();
                finalAuthStatus = "ACTIVE";
                finalAuthVersion = Long.toString(nextAuthVersion);
                earliestPickupDateText = earliestDate.toString();
            } else if (hasIntercept) {
                int revoked = jdbc.sql("""
                        UPDATE parcel_authorization
                        SET status = 'REVOKED', earliest_pickup_date = NULL, version = version + 1
                        WHERE parcel_id = :parcel AND status = 'USED'
                        """).param("parcel", parcel.id()).update();
                if (revoked == 1 && authOpt.isPresent()) {
                    finalAuthStatus = "REVOKED";
                    finalAuthVersion = Long.toString(authOpt.get().version() + 1);
                }
            }
        } else if (restoreAuth) {
            long nextAuthVersion = authOpt.get().version() + 1;
            jdbc.sql("""
                    UPDATE parcel_authorization
                    SET status = 'ACTIVE', earliest_pickup_date = NULL, version = :nextVersion
                    WHERE parcel_id = :parcel
                    """).param("nextVersion", nextAuthVersion).param("parcel", parcel.id()).update();
            finalAuthStatus = "ACTIVE";
            finalAuthVersion = Long.toString(nextAuthVersion);
        }

        var details = json.createObjectNode()
                .put("tripId", Long.toString(trip.id()))
                .put("tripParcelId", Long.toString(target.id()))
                .put("receivedEventId", Long.toString(target.receivedEventId()))
                .put("shiftId", Long.toString(trip.shiftId()))
                .put("workerId", Long.toString(workerId))
                .put("reasonCode", reasonCode)
                .put("authorizationRestored", restoreAuth);
        if (finalAuthStatus != null) {
            details.put("authorizationStatus", finalAuthStatus);
            details.put("authorizationVersion", finalAuthVersion);
        }
        if (earliestPickupDateText != null) {
            details.put("earliestPickupDate", earliestPickupDateText);
        }
        long closedEventId = events.writeEvent(employee, parcel.id(), operation.id(), now,
                EVENT_LOAD_RETURNED, details);

        jdbc.sql("""
                INSERT INTO custody_handover (event_id, from_kind, from_worker_id, to_kind, to_unit_id)
                VALUES (:event, 'WORKER', :worker, 'NETWORK', :unit)
                """).param("event", closedEventId).param("worker", workerId).param("unit", unitId).update();

        int updated = jdbc.sql("""
                UPDATE trip_parcel
                SET closed_event_id = :closedEvent, outcome = :outcome
                WHERE id = :tripParcelId AND closed_event_id IS NULL
                """).param("closedEvent", closedEventId).param("outcome", OUTCOME_LOAD_RETURNED)
                .param("tripParcelId", target.id()).update();
        if (updated != 1) {
            throw loadReturnStateConflict();
        }

        eta.parcelChanged(trip.id(), parcel.id(), now);
        int pickedUpCount = queries.countActiveTripParcels(trip.id());
        if (queries.closeIfSettled(trip.id(), now)) {
            eta.invalidate(trip.id(), now);
        }
        Area area = parcel.addressAreaId() == null ? null
                : new Area(parcel.addressAreaId().toString(), parcel.addressAreaName());
        var result = new LoadReturnResult(
                OUTCOME_LOAD_RETURNED,
                Long.toString(trip.id()),
                Long.toString(unitId),
                Long.toString(workerId),
                Long.toString(trip.shiftId()),
                Long.toString(target.id()),
                Long.toString(parcel.id()),
                parcel.waybillNo(),
                area,
                "IN_STATION",
                "NETWORK",
                Long.toString(unitId),
                Long.toString(nextParcelVersion),
                finalAuthStatus,
                finalAuthVersion,
                restoreAuth,
                BeijingTime.fromDatabase(now),
                Long.toString(employee.accountId()),
                Long.toString(target.receivedEventId()),
                Long.toString(closedEventId),
                pickedUpCount,
                reasonCode,
                earliestPickupDateText);
        LoadReturnOperation response = new LoadReturnOperation(200, result);
        operations.completeOperation(operation.id(), response, now);
        return response;
    }

    private LoadReturnOperation recordDuplicateLoadReturn(long unitId, long workerId, LockedTripStatus trip,
                                                          LockedParcel parcel, LockedAuthorization auth,
                                                          LockedTripParcel latest, long operationId) {
        var closedEvent = jdbc.sql("""
                SELECT occurred_at, actor_employee_id,
                       JSON_UNQUOTE(JSON_EXTRACT(details, '$.reasonCode')) AS reason_code,
                       JSON_UNQUOTE(JSON_EXTRACT(details, '$.earliestPickupDate')) AS earliest_pickup_date
                FROM parcel_event
                WHERE id = :eventId
                """).param("eventId", latest.closedEventId())
                .query((row, index) -> new EventStamp(
                        BeijingTime.fromDatabase(row.getObject("occurred_at", LocalDateTime.class)),
                        row.getString("actor_employee_id"),
                        row.getString("reason_code"),
                        row.getString("earliest_pickup_date")))
                .single();
        int pickedUpCount = queries.countActiveTripParcels(trip.id());
        Area area = parcel.addressAreaId() == null ? null
                : new Area(parcel.addressAreaId().toString(), parcel.addressAreaName());
        var result = new LoadReturnResult(
                "ALREADY_LOAD_RETURNED",
                Long.toString(trip.id()),
                Long.toString(unitId),
                Long.toString(workerId),
                Long.toString(trip.shiftId()),
                Long.toString(latest.id()),
                Long.toString(parcel.id()),
                parcel.waybillNo(),
                area,
                parcel.stage(),
                parcel.holderKind(),
                parcel.holderUnitId() == null ? null : parcel.holderUnitId().toString(),
                Long.toString(parcel.version()),
                auth == null ? null : auth.status(),
                auth == null ? null : Long.toString(auth.version()),
                false,
                closedEvent.occurredAt(),
                closedEvent.actorEmployeeId(),
                Long.toString(latest.receivedEventId()),
                Long.toString(latest.closedEventId()),
                pickedUpCount,
                closedEvent.reasonCode() == null || closedEvent.reasonCode().isBlank()
                        ? REASON_LOAD_RETURN : closedEvent.reasonCode(),
                closedEvent.earliestPickupDate() == null || "null".equals(closedEvent.earliestPickupDate())
                        ? null : closedEvent.earliestPickupDate());
        LoadReturnOperation response = new LoadReturnOperation(200, result);
        operations.completeOperation(operationId, response, BeijingTime.now());
        return response;
    }

    private AuthorizationSource readAuthorizationSource(long eventId) {
        return jdbc.sql("""
                SELECT JSON_UNQUOTE(JSON_EXTRACT(details, '$.releaseId')),
                       JSON_UNQUOTE(JSON_EXTRACT(details, '$.autoOperationId'))
                FROM parcel_event WHERE id = :id
                """).param("id", eventId).query((row, i) -> new AuthorizationSource(row.getString(1), row.getString(2)))
                .optional().orElse(null);
    }

    private static boolean canRestoreAuthorization(LockedAuthorization auth, long unitId, long workerId,
                                                   AuthorizationSource receivedSource, boolean onDutyToday) {
        return "HOME_PICKUP".equals(auth.kind())
                && "USED".equals(auth.status())
                && auth.unitId() == unitId
                && auth.authorizedWorkerId() == workerId
                && auth.source().equals(receivedSource)
                && onDutyToday;
    }

    private static Long optionalPositiveId(JsonNode node, String label) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isTextual()) {
            String text = node.asText();
            if (!text.matches("[1-9][0-9]{0,18}")) {
                throw InboundBatches.invalid(label + "格式无效。");
            }
            try {
                return Long.parseLong(text);
            } catch (NumberFormatException ignored) {
                throw InboundBatches.invalid(label + "超出范围。");
            }
        }
        if (node.isIntegralNumber() && node.canConvertToLong()) {
            long value = node.asLong();
            if (value > 0) {
                return value;
            }
        }
        throw InboundBatches.invalid(label + "须为正整数或十进制字符串。");
    }

    private static String normalizeLoadReturnReason(JsonNode reasonNode) {
        if (reasonNode == null || reasonNode.isNull()) {
            return REASON_LOAD_RETURN;
        }
        String reason = InboundBatches.requiredText(reasonNode, 32, "回库原因");
        if (!LOAD_RETURN_REASONS.contains(reason)) {
            throw InboundBatches.invalid("请选择有效的回库原因。");
        }
        return reason;
    }

    private static ApiProblems.Failure loadReturnNotAuthorized() {
        return new ApiProblems.Failure(HttpStatus.FORBIDDEN, "LOAD_RETURN_NOT_AUTHORIZED",
                "当前无权对该运单办理装车回库。");
    }

    private static ApiProblems.Failure loadReturnStateConflict() {
        return new ApiProblems.Failure(HttpStatus.CONFLICT, "PARCEL_STATE_CONFLICT",
                "该运单当前状态不满足装车回库条件，请核对当前派件与网点台账。");
    }

    private record LoadReturnFingerprint(long tripId, String waybillNo,
                                         @JsonInclude(JsonInclude.Include.NON_NULL) String reasonCode,
                                         @JsonInclude(JsonInclude.Include.NON_NULL) Long tripParcelId,
                                         @JsonInclude(JsonInclude.Include.NON_NULL) Long receivedEventId) {}
    private record LockedTripStatus(long id, long originUnitId, long workerId, long shiftId, String status) {}
    private record LockedTripParcel(long id, long receivedEventId, Long closedEventId, String outcome) {}
    private record EventStamp(OffsetDateTime occurredAt, String actorEmployeeId, String reasonCode,
                              String earliestPickupDate) {}
}
