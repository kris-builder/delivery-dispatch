package org.example.delivery.fulfillment;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.example.delivery.eta.TripEta;
import org.example.delivery.fulfillment.CourierPickupQueries.LockedAuthorization;
import org.example.delivery.fulfillment.CourierPickupQueries.LockedParcel;
import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.messaging.OutboxEventService;
import org.example.delivery.operation.OperationReceipts;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Facade & pickup write coordinator for network courier operations; read queries live in {@link CourierPickupQueries}
 * and load-return / trip-closure flows live in {@link CourierTripLifecycle}.
 */
@Service
public class CourierPickups {
    public static final String COMMAND = "COURIER_PICKUP";
    public static final String LOAD_RETURN_COMMAND = "COURIER_LOAD_RETURN";
    public static final String TRIP_CLOSURE_COMMAND = "COURIER_TRIP_CLOSURE";

    static final String ELIGIBLE_PICKUPS = """
            FROM parcel_authorization a
            JOIN parcel p ON p.id = a.parcel_id
            JOIN delivery_area area ON area.id = p.address_area_id AND area.network_id = :unit AND area.active = TRUE
            JOIN worker_profile w ON w.id=a.authorized_worker_id AND w.unit_id=:unit AND w.active=TRUE
                                  AND w.kind='NETWORK_COURIER'
            JOIN inbound_receipt r ON r.active_parcel_id = p.id
            JOIN delivery_agreement ag ON ag.active_parcel_id = p.id AND ag.method = 'HOME'
            WHERE a.kind = 'HOME_PICKUP'
              AND a.status = 'ACTIVE'
              AND a.unit_id = :unit
              AND (a.earliest_pickup_date IS NULL OR a.earliest_pickup_date <= :today)
              AND EXISTS (
                  SELECT 1
                  FROM duty_shift ds
                  JOIN shift_member dm ON dm.shift_id = ds.id
                  WHERE ds.unit_id = :unit
                    AND ds.service_date = :today
                    AND dm.worker_id = a.authorized_worker_id
                    AND dm.duty_status = 'ON_DUTY'
              )
              AND NOT EXISTS (
                  SELECT 1
                  FROM duty_shift ds2
                  JOIN shift_member dm2 ON dm2.shift_id = ds2.id
                  WHERE ds2.unit_id = :unit
                    AND ds2.service_date = :today
                    AND dm2.worker_id = a.authorized_worker_id
                    AND dm2.duty_status = 'ON_LEAVE'
              )
              AND p.network_id = :unit
              AND p.stage = 'IN_STATION'
              AND p.holder_kind = 'NETWORK'
              AND p.holder_unit_id = :unit
              AND p.holder_worker_id IS NULL
              AND p.pending_area_reason IS NULL
              AND NOT EXISTS (SELECT 1 FROM inbound_quarantine q WHERE q.active_parcel_id = p.id)
              AND NOT EXISTS (SELECT 1 FROM trip_parcel tp WHERE tp.active_parcel_id = p.id)
              AND NOT EXISTS (
                  SELECT 1
                  FROM delivery_trip t
                  JOIN trip_parcel tp ON tp.trip_id = t.id
                  WHERE t.active_worker_id = a.authorized_worker_id
                    AND t.origin_unit_id = :unit
                    AND t.status = 'OPEN'
                    AND tp.parcel_id = p.id
                    AND tp.outcome = 'LOAD_RETURNED'
              )
            """;

    private final OutboxEventService outbox;
    private final JdbcClient jdbc;
    private final OperationReceipts operations;
    private final InboundReceipts events;
    private final ObjectMapper json;
    private final TripEta eta;
    private final ExternalIntercepts intercepts;
    private final CourierPickupQueries queries;
    private final CourierTripLifecycle lifecycle;

    CourierPickups(JdbcClient jdbc, OperationReceipts operations, InboundReceipts events, ObjectMapper json, TripEta eta,
                   OutboxEventService outbox, ExternalIntercepts intercepts, CourierPickupQueries queries,
                   CourierTripLifecycle lifecycle) {
        this.outbox = outbox;
        this.jdbc = jdbc;
        this.operations = operations;
        this.events = events;
        this.json = json;
        this.eta = eta;
        this.intercepts = intercepts;
        this.queries = queries;
        this.lifecycle = lifecycle;
    }

    public PickupItemPage pickupItems(EmployeePrincipal employee, int page, int pageSize) {
        return queries.pickupItems(employee, page, pageSize);
    }

    public CurrentTripResponse currentTrip(EmployeePrincipal employee) {
        return queries.currentTrip(employee);
    }

    public Operation operation(EmployeePrincipal employee, String key) {
        return queries.findCommittedOperation(employee, COMMAND, key, Operation.class,
                op -> op.result().originUnitId(), op -> op.result().workerId());
    }

    public LoadReturnOperation loadReturnOperation(EmployeePrincipal employee, String key) {
        return queries.findCommittedOperation(employee, LOAD_RETURN_COMMAND, key, LoadReturnOperation.class,
                op -> op.result().originUnitId(), op -> op.result().workerId());
    }

    public TripClosureOperation tripClosureOperation(EmployeePrincipal employee, String key) {
        return queries.findCommittedOperation(employee, TRIP_CLOSURE_COMMAND, key, TripClosureOperation.class,
                op -> op.result().originUnitId(), op -> op.result().workerId());
    }

    public LoadReturnOperation loadReturn(EmployeePrincipal employee, long tripId, JsonNode waybillNode, String key) {
        return lifecycle.loadReturn(employee, tripId, waybillNode, null, key);
    }

    public LoadReturnOperation loadReturn(EmployeePrincipal employee, long tripId, JsonNode waybillNode,
                                          JsonNode reasonNode, String key) {
        return lifecycle.loadReturn(employee, tripId, waybillNode, reasonNode, key);
    }

    public TripClosureOperation closeTrip(EmployeePrincipal employee, long tripId,
                                          JsonNode expectedVersionNode, String key) {
        return lifecycle.closeTrip(employee, tripId, expectedVersionNode, key);
    }

    public long requireNetworkCourier(EmployeePrincipal employee) {
        return queries.requireNetworkCourier(employee);
    }

    long requireNetworkCourierRole(EmployeePrincipal employee) {
        return CourierPickupQueries.requireNetworkCourierRole(employee);
    }

    void requireLockedActiveCourier(long workerId, long unitId) {
        queries.requireLockedActiveCourier(workerId, unitId);
    }

    void closeIfSettled(long tripId, LocalDateTime now) {
        queries.closeIfSettled(tripId, now);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Operation pickup(EmployeePrincipal employee, JsonNode waybillNode, JsonNode expectedAuthVersionNode,
                            String key) {
        return pickup(employee, waybillNode, expectedAuthVersionNode, key, null);
    }

    Operation pickup(EmployeePrincipal employee, JsonNode waybillNode, JsonNode expectedAuthVersionNode,
                     String key, BatchScan scan) {
        long workerId = CourierPickupQueries.requireNetworkCourierRole(employee);
        OperationReceipts.requireOperationKey(key);
        String waybillNo = InboundBatches.requiredText(waybillNode, 64, "运单号");
        Long expectedAuthVersion = optionalNonNegativeDecimal(expectedAuthVersionNode, "授权版本");

        byte[] hash = OperationReceipts.hash(json.writeValueAsBytes(
                new PickupFingerprint(waybillNo, expectedAuthVersion)));
        var operation = scan == null ? operations.reserveOperation(employee.accountId(), COMMAND, key, hash)
                : scan.reserve(operations, json, employee.accountId());
        if (operation.result() != null) {
            queries.requireNetworkCourier(employee);
            Operation replayed = json.readValue(operation.result(), Operation.class);
            CourierPickupQueries.verifyOwnership(employee, workerId,
                    replayed.result().originUnitId(), replayed.result().workerId());
            return replayed;
        }

        long unitId = employee.unitId();
        // Lock parcel first (same order as HomePickupAuthorizations.requireAvailable).
        var parcel = queries.lockParcelForUpdate(unitId, waybillNo)
                .orElseThrow(CourierPickups::notAuthorized);

        // Lock parcel_authorization second (same order as HomePickupAuthorizations.requireAvailable).
        var auth = queries.lockAuthorizationForUpdate(parcel.id())
                .orElseThrow(CourierPickups::notAuthorized);

        // Check authorization kind and ownership before revealing any version/state details.
        if (!"HOME_PICKUP".equals(auth.kind()) || auth.unitId() != unitId || auth.authorizedWorkerId() != workerId) {
            throw notAuthorized();
        }

        // Different-key re-scan of a parcel already picked up by this courier in their current open trip.
        if ("USED".equals(auth.status())
                && "OUT_FOR_DELIVERY".equals(parcel.stage())
                && "WORKER".equals(parcel.holderKind())
                && Objects.equals(parcel.holderWorkerId(), workerId)) {
            return recordDuplicatePickup(employee, workerId, parcel, auth, operation.id());
        }

        if (!"ACTIVE".equals(auth.status())) {
            throw notAuthorized();
        }

        if (expectedAuthVersion != null && auth.version() != expectedAuthVersion) {
            queries.requireNetworkCourier(employee);
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "AUTHORIZATION_VERSION_CONFLICT",
                    "该运单的领件授权已更新，请刷新候领清单后再扫。");
        }

        // Verify in-station custody and lock receipt, area, agreement (matching HomeStagingCandidates order).
        String nextStage = ParcelStateMachine.advance(parcel.stage(), ParcelStateMachine.Action.PICK_UP);
        if (!"NETWORK".equals(parcel.holderKind())
                || !Objects.equals(parcel.holderUnitId(), unitId)
                || parcel.holderWorkerId() != null
                || parcel.pendingAreaReason() != null
                || parcel.addressAreaId() == null) {
            throw stateConflict();
        }

        var staging = jdbc.sql("""
                SELECT area.id AS area_id, area.name AS area_name, ag.method AS delivery_method, ag.home_address
                FROM inbound_receipt r
                JOIN delivery_area area ON area.id = :areaId AND area.network_id = :unit AND area.active = TRUE
                JOIN delivery_agreement ag ON ag.active_parcel_id = r.parcel_id AND ag.method = 'HOME'
                WHERE r.active_parcel_id = :parcel
                  AND NOT EXISTS (SELECT 1 FROM inbound_quarantine q WHERE q.active_parcel_id = r.parcel_id)
                  AND NOT EXISTS (SELECT 1 FROM trip_parcel tp WHERE tp.active_parcel_id = r.parcel_id)
                FOR SHARE OF r, area, ag
                """).param("areaId", parcel.addressAreaId()).param("unit", unitId).param("parcel", parcel.id())
                .query((row, index) -> new StagingInfo(
                        new Area(row.getString("area_id"), row.getString("area_name")),
                        row.getString("delivery_method"),
                        row.getString("home_address")))
                .optional().orElseThrow(CourierPickups::stateConflict);

        if (intercepts.hasOpenIntercept(parcel.id())) {
            throw notAuthorized();
        }

        // Lock worker (FOR UPDATE to serialize first-trip opening for this courier, matching StationScheduling),
        // then duty_shift and shift_member (FOR SHARE, matching StationQueries.lockPickupShift).
        queries.requireLockedActiveCourier(workerId, unitId);
        LocalDateTime preTripNow = BeijingTime.now();
        LocalDate preTripDay = preTripNow.toLocalDate();
        if (auth.earliestPickupDate() != null && preTripDay.isBefore(auth.earliestPickupDate())) {
            throw deferredUntilNextDay(auth.earliestPickupDate());
        }
        long activeShiftId = queries.lockDailyOnDutyShiftForShare(unitId, workerId, preTripDay)
                .orElseThrow(CourierPickups::expiredAuthorization);

        // Open or lock the single OPEN trip for this courier (last potentially blocking lock).
        TripAssignment trip = openOrLockTrip(unitId, workerId, activeShiftId, preTripNow);

        // Re-read actual Beijing time after acquiring all blocking eligibility/trip locks and before
        // writing any handover facts. If Beijing business day changed while waiting for a lock,
        // reject so yesterday's attendance never opens today's trip.
        LocalDateTime now = BeijingTime.now();
        if (!now.toLocalDate().equals(preTripDay)) {
            throw expiredAuthorization();
        }
        if (auth.earliestPickupDate() != null && now.toLocalDate().isBefore(auth.earliestPickupDate())) {
            throw deferredUntilNextDay(auth.earliestPickupDate());
        }
        if (!trip.created() && wasLoadReturnedInTrip(trip.tripId(), parcel.id())) {
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "TRIP_LOAD_RETURNED_PARCEL_CONFLICT",
                    "该运单已在本趟装车回库，请留给后续趟次再领件。");
        }
        if (trip.created()) {
            jdbc.sql("UPDATE delivery_trip SET opened_at = :now WHERE id = :id")
                    .param("now", now).param("id", trip.tripId()).update();
        }

        // Update parcel custody, consume authorization, write event, handover, and trip_parcel atomically.
        jdbc.sql("""
                UPDATE parcel
                SET stage = :stage, holder_kind = 'WORKER', holder_unit_id = NULL,
                    holder_worker_id = :worker, version = version + 1, updated_at = :now
                WHERE id = :parcel
                """).param("stage", nextStage).param("worker", workerId).param("now", now).param("parcel", parcel.id()).update();

        long nextAuthVersion = auth.version() + 1;
        jdbc.sql("""
                UPDATE parcel_authorization
                SET status = 'USED', earliest_pickup_date = NULL, version = :nextVersion
                WHERE parcel_id = :parcel
                """).param("nextVersion", nextAuthVersion).param("parcel", parcel.id()).update();

        var details = json.createObjectNode()
                .put("tripId", Long.toString(trip.tripId()))
                .put("shiftId", Long.toString(activeShiftId))
                .put("authorizationVersion", Long.toString(auth.version()))
                .put("workerId", Long.toString(workerId));
        if (auth.source().releaseId() != null) details.put("releaseId", auth.source().releaseId());
        else details.put("autoOperationId", auth.source().autoOperationId());
        long eventId = events.writeEvent(employee, parcel.id(), operation.id(), now, "COURIER_PICKED_UP", details);

        jdbc.sql("""
                INSERT INTO custody_handover (event_id, from_kind, from_unit_id, to_kind, to_worker_id)
                VALUES (:event, 'NETWORK', :unit, 'WORKER', :worker)
                """).param("event", eventId).param("unit", unitId).param("worker", workerId).update();

        var tripParcelKey = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO trip_parcel (trip_id, parcel_id, received_event_id)
                VALUES (:trip, :parcel, :event)
                """).param("trip", trip.tripId()).param("parcel", parcel.id()).param("event", eventId)
                .update(tripParcelKey, "id");
        long tripParcelId = Objects.requireNonNull(tripParcelKey.getKey()).longValue();
        eta.pickupChanged(trip.tripId(), now);

        outbox.append(unitId, parcel.id(), parcel.waybillNo(), eventId, "PARCEL_PICKED_UP", 0);
        outbox.append(unitId, parcel.id(), parcel.waybillNo(), eventId, "RETENTION_CHECK_24H", 86400);

        int pickedUpCount = queries.countActiveTripParcels(trip.tripId());
        var result = new PickupResult(
                "PICKED_UP",
                trip.created(),
                Long.toString(trip.tripId()),
                Long.toString(unitId),
                Long.toString(workerId),
                Long.toString(activeShiftId),
                Long.toString(tripParcelId),
                Long.toString(parcel.id()),
                parcel.waybillNo(),
                staging.area(),
                staging.deliveryMethod(),
                staging.homeAddress(),
                BeijingTime.fromDatabase(now),
                Long.toString(employee.accountId()),
                Long.toString(eventId),
                Long.toString(nextAuthVersion),
                pickedUpCount);
        Operation response = new Operation(201, result);
        operations.completeOperation(operation.id(), response, now);
        return response;
    }

    private Operation recordDuplicatePickup(EmployeePrincipal employee, long workerId, LockedParcel parcel,
                                            LockedAuthorization auth, long operationId) {
        queries.requireLockedActiveCourier(workerId, employee.unitId());
        var existing = jdbc.sql("""
                SELECT tp.id AS trip_parcel_id, t.id AS trip_id, t.origin_unit_id, t.worker_id, t.shift_id,
                       tp.received_event_id, e.occurred_at, e.actor_employee_id,
                       ag.method AS delivery_method, ag.home_address
                FROM trip_parcel tp
                JOIN delivery_trip t ON t.id = tp.trip_id
                JOIN parcel_event e ON e.id = tp.received_event_id
                LEFT JOIN delivery_agreement ag ON ag.active_parcel_id = :parcel
                WHERE tp.active_parcel_id = :parcel
                  AND t.origin_unit_id = :unit
                  AND t.worker_id = :worker
                  AND t.status = 'OPEN'
                """).param("parcel", parcel.id()).param("unit", employee.unitId()).param("worker", workerId)
                .query((row, index) -> new ExistingTripParcel(
                        row.getLong("trip_parcel_id"),
                        row.getLong("trip_id"),
                        row.getString("origin_unit_id"),
                        row.getString("worker_id"),
                        row.getString("shift_id"),
                        row.getString("received_event_id"),
                        BeijingTime.fromDatabase(row.getObject("occurred_at", LocalDateTime.class)),
                        row.getString("actor_employee_id"),
                        row.getString("delivery_method"),
                        row.getString("home_address")))
                .optional().orElseThrow(CourierPickups::stateConflict);

        int pickedUpCount = queries.countActiveTripParcels(existing.tripId());
        Area area = parcel.addressAreaId() == null ? null
                : new Area(parcel.addressAreaId().toString(), parcel.addressAreaName());
        var result = new PickupResult(
                "ALREADY_PICKED_UP",
                false,
                Long.toString(existing.tripId()),
                existing.originUnitId(),
                existing.workerId(),
                existing.shiftId(),
                Long.toString(existing.tripParcelId()),
                Long.toString(parcel.id()),
                parcel.waybillNo(),
                area,
                existing.deliveryMethod(),
                existing.homeAddress(),
                existing.pickedUpAt(),
                existing.pickedUpBy(),
                existing.receivedEventId(),
                Long.toString(auth.version()),
                pickedUpCount);
        Operation response = new Operation(200, result);
        operations.completeOperation(operationId, response, BeijingTime.now());
        return response;
    }

    private TripAssignment openOrLockTrip(long unitId, long workerId, long shiftId, LocalDateTime now) {
        // Caller holds worker_profile FOR UPDATE, serializing open-trip lookup and first-trip creation per worker.
        var existing = lockActiveTrip(workerId);
        if (existing.isPresent()) {
            var trip = existing.get();
            if (trip.originUnitId() != unitId) {
                throw new ApiProblems.Failure(HttpStatus.CONFLICT, "TRIP_SHIFT_CONFLICT", "趟次所属网点不一致。");
            }
            if (trip.shiftId() == shiftId) return new TripAssignment(trip.id(), false);
            jdbc.sql("""
                    UPDATE delivery_trip SET
                        status=CASE WHEN EXISTS (SELECT 1 FROM trip_parcel WHERE trip_id=:trip AND closed_event_id IS NULL)
                            THEN 'ROLLED_OVER' ELSE 'CLOSED' END,
                        closed_at=CASE WHEN EXISTS (SELECT 1 FROM trip_parcel WHERE trip_id=:trip AND closed_event_id IS NULL)
                            THEN NULL ELSE :now END, version=version+1
                    WHERE id=:trip AND status='OPEN'
                    """).param("trip", trip.id()).param("now", now).update();
            eta.invalidate(trip.id(), now);
        }
        var tripKey = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO delivery_trip (origin_unit_id, worker_id, shift_id, status, opened_at)
                VALUES (:unit, :worker, :shift, 'OPEN', :now)
                """).param("unit", unitId).param("worker", workerId).param("shift", shiftId).param("now", now)
                .update(tripKey, "id");
        long tripId = Objects.requireNonNull(tripKey.getKey()).longValue();
        return new TripAssignment(tripId, true);
    }

    private Optional<LockedTrip> lockActiveTrip(long workerId) {
        return jdbc.sql("""
                SELECT id, origin_unit_id, shift_id FROM delivery_trip
                WHERE active_worker_id = :worker
                FOR UPDATE
                """).param("worker", workerId)
                .query((row, index) -> new LockedTrip(
                        row.getLong("id"), row.getLong("origin_unit_id"), row.getLong("shift_id")))
                .optional();
    }

    private boolean wasLoadReturnedInTrip(long tripId, long parcelId) {
        return jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1
                    FROM trip_parcel
                    WHERE trip_id = :tripId
                      AND parcel_id = :parcel
                      AND outcome = :outcome
                )
                """).param("tripId", tripId).param("parcel", parcelId)
                .param("outcome", CourierTripLifecycle.OUTCOME_LOAD_RETURNED)
                .query(Boolean.class).single();
    }

    private static Long optionalNonNegativeDecimal(JsonNode node, String label) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual()) {
            throw InboundBatches.invalid(label + "须为十进制字符串。");
        }
        String text = node.asText();
        if (!text.matches("\\d{1,19}")) {
            throw InboundBatches.invalid(label + "格式无效。");
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException failure) {
            throw InboundBatches.invalid(label + "超出范围。");
        }
    }

    private static ApiProblems.Failure notAuthorized() {
        return new ApiProblems.Failure(HttpStatus.FORBIDDEN, "PICKUP_NOT_AUTHORIZED",
                "当前无该运单的有效直派领件授权。");
    }

    private static ApiProblems.Failure expiredAuthorization() {
        return new ApiProblems.Failure(HttpStatus.CONFLICT, "PICKUP_AUTHORIZATION_EXPIRED",
                "当前班次或领件授权已失效，无法领件。");
    }

    private static ApiProblems.Failure deferredUntilNextDay(LocalDate earliestDate) {
        return new ApiProblems.Failure(HttpStatus.CONFLICT, "PICKUP_DEFERRED_UNTIL_NEXT_DAY",
                "该运单已留仓待次日派送，最早可领日期为 " + earliestDate + "。");
    }

    private static ApiProblems.Failure stateConflict() {
        return new ApiProblems.Failure(HttpStatus.CONFLICT, "PARCEL_STATE_CONFLICT",
                "该运单当前状态不满足领件条件，请核对网点台账。");
    }

    private record PickupFingerprint(String waybillNo, Long expectedAuthorizationVersion) {}
    private record StagingInfo(Area area, String deliveryMethod, String homeAddress) {}
    private record LockedTrip(long id, long originUnitId, long shiftId) {}
    private record TripAssignment(long tripId, boolean created) {}
    private record ExistingTripParcel(long tripParcelId, long tripId, String originUnitId, String workerId,
                                      String shiftId, String receivedEventId, OffsetDateTime pickedUpAt,
                                      String pickedUpBy, String deliveryMethod, String homeAddress) {}

    public record Area(String id, String name) {}
    public record PickupItem(String parcelId, String waybillNo, String authorizationVersion, String releaseId,
                             String shiftId, String shiftCode, Area area, String deliveryMethod,
                             String homeAddress, OffsetDateTime validUntil) {}
    public record DeferredItem(String parcelId, String waybillNo, Area area, String homeAddress,
                               String earliestPickupDate) {}
    public record PickupItemPage(List<PickupItem> items, int page, int pageSize, long total,
                                 long deferredTotal, List<DeferredItem> deferredItems) {}
    public record TripParcelItem(String tripParcelId, String parcelId, String waybillNo, Area area,
                                 String deliveryMethod, String homeAddress, String stage,
                                 OffsetDateTime pickedUpAt, String receivedEventId, int attemptCount, String outcome,
                                 String tripId, String signType) {}
    public record TripDetail(String tripId, String originUnitId, String workerId, String shiftId,
                             String shiftCode, String status, OffsetDateTime openedAt, String version,
                             int pickedUpCount, List<TripParcelItem> items, List<TripParcelItem> processedItems) {}
    public record CurrentTripResponse(TripDetail trip) {}
    public record PickupResult(String status, boolean tripCreated, String tripId, String originUnitId,
                               String workerId, String shiftId, String tripParcelId, String parcelId,
                               String waybillNo, Area area, String deliveryMethod, String homeAddress,
                               OffsetDateTime pickedUpAt, String pickedUpBy, String receivedEventId,
                               String authorizationVersion, int pickedUpCount) {}
    public record Operation(int status, PickupResult result) {}
    public record LoadReturnResult(String status, String tripId, String originUnitId, String workerId,
                                   String shiftId, String tripParcelId, String parcelId, String waybillNo,
                                   Area area, String parcelStage, String holderKind, String holderUnitId,
                                   String parcelVersion, String authorizationStatus, String authorizationVersion,
                                   boolean authorizationRestored, OffsetDateTime returnedAt, String returnedBy,
                                   String receivedEventId, String closedEventId, int pickedUpCount,
                                   String reasonCode, String earliestPickupDate) {}
    public record LoadReturnOperation(int status, LoadReturnResult result) {}
    public record TripClosureResult(String status, String tripId, String originUnitId, String workerId,
                                    String shiftId, String shiftCode, OffsetDateTime openedAt,
                                    OffsetDateTime closedAt, String closedBy, String version,
                                    int settledParcelCount, int loadReturnedCount) {}
    public record TripClosureOperation(int status, TripClosureResult result) {}
}
