package org.example.delivery.fulfillment;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;

import org.example.delivery.identity.EmployeePrincipal;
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

@Service
public class CourierPickups {
    public static final String COMMAND = "COURIER_PICKUP";

    private static final String PENDING_FILTER = """
            FROM parcel_authorization a
            JOIN parcel p ON p.id = a.parcel_id
            JOIN delivery_area area ON area.id = p.address_area_id AND area.network_id = :unit AND area.active = TRUE
            JOIN duty_shift s ON s.id = a.shift_id AND s.unit_id = :unit
            JOIN shift_member m ON m.shift_id = s.id AND m.worker_id = :worker AND m.duty_status = 'ON_DUTY'
            JOIN inbound_receipt r ON r.active_parcel_id = p.id
            JOIN delivery_agreement ag ON ag.active_parcel_id = p.id AND ag.method = 'HOME'
            WHERE a.kind = 'HOME_PICKUP'
              AND a.status = 'ACTIVE'
              AND a.unit_id = :unit
              AND a.authorized_worker_id = :worker
              AND a.valid_until > :now
              AND s.starts_at <= :now
              AND :now < s.ends_at
              AND p.network_id = :unit
              AND p.stage = 'IN_STATION'
              AND p.holder_kind = 'NETWORK'
              AND p.holder_unit_id = :unit
              AND p.holder_worker_id IS NULL
              AND p.pending_area_reason IS NULL
              AND NOT EXISTS (SELECT 1 FROM inbound_quarantine q WHERE q.active_parcel_id = p.id)
              AND NOT EXISTS (SELECT 1 FROM trip_parcel tp WHERE tp.active_parcel_id = p.id)
            """;

    private final JdbcClient jdbc;
    private final OperationReceipts operations;
    private final InboundReceipts events;
    private final ObjectMapper json;

    CourierPickups(JdbcClient jdbc, OperationReceipts operations, InboundReceipts events, ObjectMapper json) {
        this.jdbc = jdbc;
        this.operations = operations;
        this.events = events;
        this.json = json;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PickupItemPage pickupItems(EmployeePrincipal employee, int page, int pageSize) {
        long workerId = requireNetworkCourier(employee);
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw InboundBatches.invalid("分页参数无效，page 须大于等于 1 且 pageSize 须在 1 到 100 之间。");
        }
        LocalDateTime now = BeijingTime.now();
        long unitId = employee.unitId();
        long offset = (page - 1L) * pageSize;
        long total = jdbc.sql("SELECT COUNT(*) " + PENDING_FILTER)
                .param("unit", unitId).param("worker", workerId).param("now", now)
                .query(Long.class).single();
        List<PickupItem> items = offset >= total ? List.of() : jdbc.sql("""
                SELECT p.id AS parcel_id, p.waybill_no, a.version AS auth_version, a.release_id,
                       a.shift_id, s.code AS shift_code,
                       area.id AS area_id, area.name AS area_name,
                       ag.method AS delivery_method, ag.home_address, a.valid_until
                """ + PENDING_FILTER + " ORDER BY area.name, p.waybill_no, p.id LIMIT :limit OFFSET :offset")
                .param("unit", unitId).param("worker", workerId).param("now", now)
                .param("limit", pageSize).param("offset", offset)
                .query((row, index) -> new PickupItem(
                        row.getString("parcel_id"),
                        row.getString("waybill_no"),
                        row.getString("auth_version"),
                        row.getString("release_id"),
                        row.getString("shift_id"),
                        row.getString("shift_code"),
                        new Area(row.getString("area_id"), row.getString("area_name")),
                        row.getString("delivery_method"),
                        row.getString("home_address"),
                        BeijingTime.fromDatabase(row.getObject("valid_until", LocalDateTime.class))))
                .list();
        return new PickupItemPage(items, page, pageSize, total);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public CurrentTripResponse currentTrip(EmployeePrincipal employee) {
        long workerId = requireNetworkCourier(employee);
        long unitId = employee.unitId();
        var header = jdbc.sql("""
                SELECT t.id, t.origin_unit_id, t.worker_id, t.shift_id, s.code AS shift_code,
                       t.status, t.opened_at, t.version
                FROM delivery_trip t
                JOIN duty_shift s ON s.id = t.shift_id
                WHERE t.active_worker_id = :worker AND t.origin_unit_id = :unit AND t.status = 'OPEN'
                """).param("worker", workerId).param("unit", unitId)
                .query((row, index) -> new TripHeader(
                        row.getLong("id"),
                        row.getString("origin_unit_id"),
                        row.getString("worker_id"),
                        row.getString("shift_id"),
                        row.getString("shift_code"),
                        row.getString("status"),
                        BeijingTime.fromDatabase(row.getObject("opened_at", LocalDateTime.class)),
                        row.getString("version")))
                .optional();
        if (header.isEmpty()) {
            return new CurrentTripResponse(null);
        }
        var trip = header.get();
        var items = jdbc.sql("""
                SELECT tp.id AS trip_parcel_id, p.id AS parcel_id, p.waybill_no,
                       p.address_area_id, p.address_area_name,
                       ag.method AS delivery_method, ag.home_address,
                       p.stage, e.occurred_at AS picked_up_at, tp.received_event_id
                FROM trip_parcel tp
                JOIN parcel p ON p.id = tp.parcel_id
                JOIN parcel_event e ON e.id = tp.received_event_id
                LEFT JOIN delivery_agreement ag ON ag.active_parcel_id = p.id
                WHERE tp.trip_id = :tripId AND tp.closed_event_id IS NULL
                ORDER BY e.occurred_at, tp.id
                """).param("tripId", trip.id())
                .query((row, index) -> {
                    String areaId = row.getString("address_area_id");
                    Area area = areaId == null ? null : new Area(areaId, row.getString("address_area_name"));
                    return new TripParcelItem(
                            row.getString("trip_parcel_id"),
                            row.getString("parcel_id"),
                            row.getString("waybill_no"),
                            area,
                            row.getString("delivery_method"),
                            row.getString("home_address"),
                            row.getString("stage"),
                            BeijingTime.fromDatabase(row.getObject("picked_up_at", LocalDateTime.class)),
                            row.getString("received_event_id"));
                }).list();
        return new CurrentTripResponse(new TripDetail(
                Long.toString(trip.id()), trip.originUnitId(), trip.workerId(),
                trip.shiftId(), trip.shiftCode(), trip.status(), trip.openedAt(),
                trip.version(), items.size(), items));
    }

    @Transactional(readOnly = true)
    public Operation operation(EmployeePrincipal employee, String key) {
        long workerId = requireNetworkCourier(employee);
        OperationReceipts.requireOperationKey(key);
        var stored = jdbc.sql("""
                SELECT result FROM operation_receipt
                WHERE actor_type = 'EMPLOYEE' AND actor_id = :actor AND command = :command
                  AND operation_key = :key AND result IS NOT NULL
                """).param("actor", employee.accountId()).param("command", COMMAND).param("key", key)
                .query(String.class).optional()
                .map(raw -> json.readValue(raw, Operation.class))
                .orElseThrow(() -> new ApiProblems.Failure(HttpStatus.NOT_FOUND, "OPERATION_NOT_FOUND",
                        "未查到这次操作的已提交结果。"));
        verifyOwnership(employee, workerId, stored.result());
        return stored;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Operation pickup(EmployeePrincipal employee, JsonNode waybillNode, JsonNode expectedAuthVersionNode,
                            String key) {
        long workerId = requireNetworkCourier(employee);
        OperationReceipts.requireOperationKey(key);
        String waybillNo = InboundBatches.requiredText(waybillNode, 64, "运单号");
        Long expectedAuthVersion = optionalNonNegativeDecimal(expectedAuthVersionNode, "授权版本");

        byte[] hash = OperationReceipts.hash(json.writeValueAsBytes(
                new PickupFingerprint(waybillNo, expectedAuthVersion)));
        var operation = operations.reserveOperation(employee.accountId(), COMMAND, key, hash);
        if (operation.result() != null) {
            Operation replayed = json.readValue(operation.result(), Operation.class);
            verifyOwnership(employee, workerId, replayed.result());
            return replayed;
        }

        long unitId = employee.unitId();
        // Lock parcel first (same order as HomePickupAuthorizations.requireAvailable).
        var parcel = jdbc.sql("""
                SELECT id, waybill_no, stage, holder_kind, holder_unit_id, holder_worker_id,
                       address_area_id, address_area_name, pending_area_reason, version
                FROM parcel
                WHERE network_id = :unit AND waybill_no = :waybill
                FOR UPDATE
                """).param("unit", unitId).param("waybill", waybillNo)
                .query((row, index) -> new LockedParcel(
                        row.getLong("id"),
                        row.getString("waybill_no"),
                        row.getString("stage"),
                        row.getString("holder_kind"),
                        row.getObject("holder_unit_id", Long.class),
                        row.getObject("holder_worker_id", Long.class),
                        row.getObject("address_area_id", Long.class),
                        row.getString("address_area_name"),
                        row.getString("pending_area_reason"),
                        row.getLong("version")))
                .optional().orElseThrow(CourierPickups::notAuthorized);

        // Lock parcel_authorization second (same order as HomePickupAuthorizations.requireAvailable).
        var auth = jdbc.sql("""
                SELECT kind, status, unit_id, authorized_worker_id, shift_id, release_id, valid_until, version
                FROM parcel_authorization
                WHERE parcel_id = :parcel
                FOR UPDATE
                """).param("parcel", parcel.id())
                .query((row, index) -> new LockedAuthorization(
                        row.getString("kind"),
                        row.getString("status"),
                        row.getLong("unit_id"),
                        row.getLong("authorized_worker_id"),
                        row.getLong("shift_id"),
                        row.getLong("release_id"),
                        row.getObject("valid_until", LocalDateTime.class),
                        row.getLong("version")))
                .optional().orElseThrow(CourierPickups::notAuthorized);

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
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "AUTHORIZATION_VERSION_CONFLICT",
                    "该运单的领件授权已更新，请刷新候领清单后再扫。");
        }

        // Verify in-station custody and lock receipt, area, agreement (matching HomeStagingCandidates order).
        if (!"IN_STATION".equals(parcel.stage())
                || !"NETWORK".equals(parcel.holderKind())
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

        // Lock worker (FOR UPDATE to serialize first-trip opening for this courier, matching StationScheduling),
        // then duty_shift and shift_member (FOR SHARE, matching StationQueries.lockPickupShift).
        boolean activeWorker = jdbc.sql("""
                SELECT id FROM worker_profile
                WHERE id = :worker AND unit_id = :unit AND kind = 'NETWORK_COURIER' AND active = TRUE
                FOR UPDATE
                """).param("worker", workerId).param("unit", unitId).query(Long.class).optional().isPresent();
        if (!activeWorker) {
            throw new SecurityException("Active network courier profile is required");
        }
        var shift = jdbc.sql("""
                SELECT starts_at, ends_at FROM duty_shift
                WHERE id = :shift AND unit_id = :unit
                FOR SHARE
                """).param("shift", auth.shiftId()).param("unit", unitId)
                .query((row, index) -> new ShiftWindow(
                        row.getObject("starts_at", LocalDateTime.class),
                        row.getObject("ends_at", LocalDateTime.class)))
                .optional().orElseThrow(CourierPickups::expiredAuthorization);
        boolean onDuty = jdbc.sql("""
                SELECT worker_id FROM shift_member
                WHERE shift_id = :shift AND worker_id = :worker AND duty_status = 'ON_DUTY'
                FOR SHARE
                """).param("shift", auth.shiftId()).param("worker", workerId).query(Long.class).optional().isPresent();
        if (!onDuty) {
            throw expiredAuthorization();
        }
        LocalDateTime preTripNow = BeijingTime.now();
        requireWithinWindow(preTripNow, shift, auth.validUntil());

        // Open or lock the single OPEN trip for this courier (last potentially blocking lock).
        TripAssignment trip = openOrLockTrip(unitId, workerId, auth.shiftId(), preTripNow);

        // Re-read actual Beijing time after acquiring all blocking eligibility/trip locks and before
        // writing any handover facts. If expired while waiting for a lock, throwing rolls back the
        // entire transaction including any newly inserted delivery_trip (leaving zero empty trips).
        LocalDateTime now = BeijingTime.now();
        requireWithinWindow(now, shift, auth.validUntil());
        if (trip.created()) {
            jdbc.sql("UPDATE delivery_trip SET opened_at = :now WHERE id = :id")
                    .param("now", now).param("id", trip.tripId()).update();
        }

        // Update parcel custody, consume authorization, write event, handover, and trip_parcel atomically.
        jdbc.sql("""
                UPDATE parcel
                SET stage = 'OUT_FOR_DELIVERY', holder_kind = 'WORKER', holder_unit_id = NULL,
                    holder_worker_id = :worker, version = version + 1, updated_at = :now
                WHERE id = :parcel
                """).param("worker", workerId).param("now", now).param("parcel", parcel.id()).update();

        long nextAuthVersion = auth.version() + 1;
        jdbc.sql("""
                UPDATE parcel_authorization
                SET status = 'USED', version = :nextVersion
                WHERE parcel_id = :parcel
                """).param("nextVersion", nextAuthVersion).param("parcel", parcel.id()).update();

        var details = json.createObjectNode()
                .put("tripId", Long.toString(trip.tripId()))
                .put("shiftId", Long.toString(auth.shiftId()))
                .put("releaseId", Long.toString(auth.releaseId()))
                .put("authorizationVersion", Long.toString(auth.version()))
                .put("workerId", Long.toString(workerId));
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

        int pickedUpCount = countActiveTripParcels(trip.tripId());
        var result = new PickupResult(
                "PICKED_UP",
                trip.created(),
                Long.toString(trip.tripId()),
                Long.toString(unitId),
                Long.toString(workerId),
                Long.toString(auth.shiftId()),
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

        int pickedUpCount = countActiveTripParcels(existing.tripId());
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
            requireTripMatches(trip, unitId, shiftId);
            return new TripAssignment(trip.id(), false);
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

    private java.util.Optional<LockedTrip> lockActiveTrip(long workerId) {
        return jdbc.sql("""
                SELECT id, origin_unit_id, shift_id FROM delivery_trip
                WHERE active_worker_id = :worker
                FOR UPDATE
                """).param("worker", workerId)
                .query((row, index) -> new LockedTrip(
                        row.getLong("id"), row.getLong("origin_unit_id"), row.getLong("shift_id")))
                .optional();
    }

    private static void requireTripMatches(LockedTrip trip, long unitId, long shiftId) {
        if (trip.originUnitId() != unitId || trip.shiftId() != shiftId) {
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "TRIP_SHIFT_CONFLICT",
                    "当前存在未关闭的其他班次趟次，无法混入本班次包裹。");
        }
    }

    private int countActiveTripParcels(long tripId) {
        return jdbc.sql("SELECT COUNT(*) FROM trip_parcel WHERE trip_id = :trip AND closed_event_id IS NULL")
                .param("trip", tripId).query(Integer.class).single();
    }

    private long requireNetworkCourier(EmployeePrincipal employee) {
        if (employee == null
                || !"NETWORK_COURIER".equals(employee.role())
                || employee.unitId() != employee.networkId()
                || employee.workerId() == null) {
            throw new SecurityException("Courier pickup operations require a network courier");
        }
        boolean active = jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1
                    FROM org_unit u
                    JOIN worker_profile w ON w.unit_id = u.id
                    WHERE u.id = :unit AND u.kind = 'NETWORK' AND u.active = TRUE
                      AND w.id = :worker AND w.kind = 'NETWORK_COURIER' AND w.active = TRUE
                )
                """).param("unit", employee.unitId()).param("worker", employee.workerId())
                .query(Boolean.class).single();
        if (!active) {
            throw new SecurityException("Active network courier profile is required");
        }
        return employee.workerId();
    }

    private static void verifyOwnership(EmployeePrincipal employee, long workerId, PickupResult result) {
        if (!Long.toString(employee.unitId()).equals(result.originUnitId())
                || !Long.toString(workerId).equals(result.workerId())) {
            throw new SecurityException("Operation receipt does not belong to the current unit or worker");
        }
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

    private static void requireWithinWindow(LocalDateTime now, ShiftWindow shift, LocalDateTime validUntil) {
        if (now.isBefore(shift.startsAt()) || !now.isBefore(shift.endsAt()) || !now.isBefore(validUntil)) {
            throw expiredAuthorization();
        }
    }

    private static ApiProblems.Failure expiredAuthorization() {
        return new ApiProblems.Failure(HttpStatus.CONFLICT, "PICKUP_AUTHORIZATION_EXPIRED",
                "当前班次或领件授权已失效，无法领件。");
    }

    private static ApiProblems.Failure stateConflict() {
        return new ApiProblems.Failure(HttpStatus.CONFLICT, "PARCEL_STATE_CONFLICT",
                "该运单当前状态不满足领件条件，请核对网点台账。");
    }

    private record PickupFingerprint(String waybillNo, Long expectedAuthorizationVersion) {}
    private record LockedParcel(long id, String waybillNo, String stage, String holderKind,
                                Long holderUnitId, Long holderWorkerId, Long addressAreaId,
                                String addressAreaName, String pendingAreaReason, long version) {}
    private record LockedAuthorization(String kind, String status, long unitId, long authorizedWorkerId,
                                       long shiftId, long releaseId, LocalDateTime validUntil, long version) {}
    private record StagingInfo(Area area, String deliveryMethod, String homeAddress) {}
    private record ShiftWindow(LocalDateTime startsAt, LocalDateTime endsAt) {}
    private record LockedTrip(long id, long originUnitId, long shiftId) {}
    private record TripAssignment(long tripId, boolean created) {}
    private record TripHeader(long id, String originUnitId, String workerId, String shiftId, String shiftCode,
                              String status, OffsetDateTime openedAt, String version) {}
    private record ExistingTripParcel(long tripParcelId, long tripId, String originUnitId, String workerId,
                                      String shiftId, String receivedEventId, OffsetDateTime pickedUpAt,
                                      String pickedUpBy, String deliveryMethod, String homeAddress) {}

    public record Area(String id, String name) {}
    public record PickupItem(String parcelId, String waybillNo, String authorizationVersion, String releaseId,
                             String shiftId, String shiftCode, Area area, String deliveryMethod,
                             String homeAddress, OffsetDateTime validUntil) {}
    public record PickupItemPage(List<PickupItem> items, int page, int pageSize, long total) {}
    public record TripParcelItem(String tripParcelId, String parcelId, String waybillNo, Area area,
                                 String deliveryMethod, String homeAddress, String stage,
                                 OffsetDateTime pickedUpAt, String receivedEventId) {}
    public record TripDetail(String tripId, String originUnitId, String workerId, String shiftId,
                             String shiftCode, String status, OffsetDateTime openedAt, String version,
                             int pickedUpCount, List<TripParcelItem> items) {}
    public record CurrentTripResponse(TripDetail trip) {}
    public record PickupResult(String status, boolean tripCreated, String tripId, String originUnitId,
                               String workerId, String shiftId, String tripParcelId, String parcelId,
                               String waybillNo, Area area, String deliveryMethod, String homeAddress,
                               OffsetDateTime pickedUpAt, String pickedUpBy, String receivedEventId,
                               String authorizationVersion, int pickedUpCount) {}
    public record Operation(int status, PickupResult result) {}
}
