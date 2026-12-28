package org.example.delivery.fulfillment;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import org.example.delivery.fulfillment.CourierPickups.Area;
import org.example.delivery.fulfillment.CourierPickups.CurrentTripResponse;
import org.example.delivery.fulfillment.CourierPickups.DeferredItem;
import org.example.delivery.fulfillment.CourierPickups.PickupItem;
import org.example.delivery.fulfillment.CourierPickups.PickupItemPage;
import org.example.delivery.fulfillment.CourierPickups.TripDetail;
import org.example.delivery.fulfillment.CourierPickups.TripParcelItem;
import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.operation.OperationReceipts;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * Read-side queries, courier profile checks, and shared lock-order row mappers for courier pickup & trip operations.
 */
@Component
class CourierPickupQueries {
    private static final String PENDING_FILTER = CourierPickups.ELIGIBLE_PICKUPS + " AND a.authorized_worker_id = :worker ";

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    CourierPickupQueries(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    PickupItemPage pickupItems(EmployeePrincipal employee, int page, int pageSize) {
        long workerId = requireNetworkCourier(employee);
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw InboundBatches.invalid("分页参数无效，page 须大于等于 1 且 pageSize 须在 1 到 100 之间。");
        }
        LocalDate today = BeijingTime.today();
        long unitId = employee.unitId();
        long offset = (page - 1L) * pageSize;
        long total = jdbc.sql("SELECT COUNT(*) " + PENDING_FILTER)
                .param("unit", unitId).param("worker", workerId).param("today", today)
                .query(Long.class).single();
        List<PickupItem> items = offset >= total ? List.of() : jdbc.sql("""
                SELECT p.id AS parcel_id, p.waybill_no, a.version AS auth_version, a.release_id,
                       a.shift_id, (SELECT s.code FROM duty_shift s WHERE s.id = a.shift_id) AS shift_code,
                       area.id AS area_id, area.name AS area_name,
                       ag.method AS delivery_method, ag.home_address, a.valid_until
                """ + PENDING_FILTER + " ORDER BY area.name, p.waybill_no, p.id LIMIT :limit OFFSET :offset")
                .param("unit", unitId).param("worker", workerId).param("today", today)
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
        List<DeferredItem> deferredItems = jdbc.sql("""
                SELECT p.id AS parcel_id, p.waybill_no, area.id AS area_id, area.name AS area_name,
                       ag.home_address, a.earliest_pickup_date
                FROM parcel_authorization a
                JOIN parcel p ON p.id = a.parcel_id
                LEFT JOIN delivery_area area ON area.id = p.address_area_id AND area.network_id = :unit
                LEFT JOIN delivery_agreement ag ON ag.active_parcel_id = p.id
                WHERE a.kind = 'HOME_PICKUP'
                  AND a.status = 'ACTIVE'
                  AND a.unit_id = :unit
                  AND a.authorized_worker_id = :worker
                  AND a.earliest_pickup_date IS NOT NULL
                  AND a.earliest_pickup_date > :today
                  AND p.network_id = :unit
                  AND p.stage = 'IN_STATION'
                  AND p.holder_kind = 'NETWORK'
                  AND p.holder_unit_id = :unit
                ORDER BY a.earliest_pickup_date, p.waybill_no, p.id
                """).param("unit", unitId).param("worker", workerId).param("today", today)
                .query((row, index) -> {
                    String areaId = row.getString("area_id");
                    Area area = areaId == null ? null : new Area(areaId, row.getString("area_name"));
                    LocalDate earliest = row.getObject("earliest_pickup_date", LocalDate.class);
                    return new DeferredItem(
                            row.getString("parcel_id"),
                            row.getString("waybill_no"),
                            area,
                            row.getString("home_address"),
                            earliest == null ? null : earliest.toString());
                }).list();
        return new PickupItemPage(items, page, pageSize, total, deferredItems.size(), deferredItems);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    CurrentTripResponse currentTrip(EmployeePrincipal employee) {
        long workerId = requireNetworkCourier(employee);
        long unitId = employee.unitId();
        LocalDate today = BeijingTime.today();
        LocalDateTime todayStart = today.atStartOfDay();
        LocalDateTime tomorrowStart = today.plusDays(1).atStartOfDay();

        var items = jdbc.sql("""
                SELECT tp.id AS trip_parcel_id, tp.trip_id, p.id AS parcel_id, p.waybill_no,
                       p.address_area_id, p.address_area_name,
                       ag.method AS delivery_method, ag.home_address,
                       p.stage, e.occurred_at AS picked_up_at, tp.received_event_id,
                       p.recipient_phone,
                       (SELECT COUNT(*) FROM delivery_attempt da WHERE da.parcel_id = p.id
                        AND da.agreement_id = ag.id AND da.counts_as_attempt) AS attempt_count
                FROM trip_parcel tp
                JOIN delivery_trip owner ON owner.id = tp.trip_id
                JOIN parcel p ON p.id = tp.parcel_id
                JOIN parcel_event e ON e.id = tp.received_event_id
                LEFT JOIN delivery_agreement ag ON ag.active_parcel_id = p.id
                WHERE owner.worker_id = :worker AND owner.origin_unit_id = :unit
                  AND owner.status IN ('OPEN', 'ROLLED_OVER')
                  AND tp.closed_event_id IS NULL
                  AND p.network_id = :unit
                  AND p.holder_kind = 'WORKER'
                  AND p.holder_worker_id = :worker
                  AND p.stage IN ('OUT_FOR_DELIVERY', 'PENDING_STATION_RETURN')
                ORDER BY e.occurred_at, tp.id
                """).param("worker", workerId).param("unit", unitId)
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
                            row.getString("received_event_id"),
                            row.getInt("attempt_count"),
                            null, row.getString("trip_id"), null,
                            row.getString("recipient_phone"));
                }).list();

        var rawProcessed = jdbc.sql("""
                SELECT tp.id AS trip_parcel_id, tp.trip_id, p.id AS parcel_id, p.waybill_no,
                       p.address_area_id, p.address_area_name,
                       ag.method AS delivery_method, ag.home_address,
                       p.stage, e.occurred_at AS picked_up_at, tp.received_event_id, tp.outcome, dr.sign_type,
                       (SELECT COUNT(*) FROM delivery_attempt da WHERE da.parcel_id = p.id
                        AND da.agreement_id = ag.id AND da.counts_as_attempt) AS attempt_count
                FROM trip_parcel tp
                JOIN delivery_trip owner ON owner.id = tp.trip_id
                JOIN parcel p ON p.id = tp.parcel_id
                JOIN parcel_event e ON e.id = tp.received_event_id
                JOIN parcel_event closed ON closed.id = tp.closed_event_id
                LEFT JOIN delivery_agreement ag ON ag.active_parcel_id = p.id
                LEFT JOIN delivery_result dr ON dr.event_id = tp.closed_event_id AND dr.kind = 'DELIVERED_TO_RECIPIENT'
                WHERE owner.worker_id = :worker AND owner.origin_unit_id = :unit
                  AND tp.outcome IN ('DELIVERED_TO_RECIPIENT', 'STATION_RETURN_RECEIVED')
                  AND closed.occurred_at >= :todayStart AND closed.occurred_at < :tomorrowStart
                ORDER BY closed.occurred_at DESC, tp.id DESC
                """).param("worker", workerId).param("unit", unitId)
                .param("todayStart", todayStart).param("tomorrowStart", tomorrowStart)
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
                            row.getString("received_event_id"),
                            row.getInt("attempt_count"),
                            row.getString("outcome"), row.getString("trip_id"), row.getString("sign_type"),
                            null);
                }).list();

        var activeParcelIds = new HashSet<String>();
        for (var item : items) {
            activeParcelIds.add(item.parcelId());
        }
        var seenProcessed = new HashSet<String>();
        var processedItems = new ArrayList<TripParcelItem>();
        for (var item : rawProcessed) {
            if (!activeParcelIds.contains(item.parcelId()) && seenProcessed.add(item.parcelId())) {
                processedItems.add(item);
            }
        }

        var header = items.isEmpty() ? Optional.<TripHeader>empty() : jdbc.sql("""
                SELECT t.id, t.origin_unit_id, t.worker_id, t.shift_id, s.code AS shift_code,
                       t.status, t.opened_at, t.version
                FROM delivery_trip t
                JOIN duty_shift s ON s.id = t.shift_id
                WHERE t.worker_id = :worker AND t.origin_unit_id = :unit
                  AND t.status = 'OPEN'
                  AND EXISTS (SELECT 1 FROM trip_parcel tp WHERE tp.trip_id = t.id AND tp.closed_event_id IS NULL)
                ORDER BY t.id DESC LIMIT 1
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

        if (items.isEmpty() && processedItems.isEmpty()) {
            return new CurrentTripResponse(null);
        }
        var trip = header.orElse(null);
        return new CurrentTripResponse(new TripDetail(
                trip == null ? null : Long.toString(trip.id()),
                Long.toString(unitId),
                Long.toString(workerId),
                trip == null ? null : trip.shiftId(),
                trip == null ? null : trip.shiftCode(),
                trip == null ? null : trip.status(),
                trip == null ? null : trip.openedAt(),
                trip == null ? null : trip.version(),
                items.size(), items, List.copyOf(processedItems)));
    }

    @Transactional(readOnly = true)
    <T> T findCommittedOperation(EmployeePrincipal employee, String command, String key, Class<T> type,
                                 Function<T, String> originUnitId, Function<T, String> workerIdExtractor) {
        long workerId = requireNetworkCourier(employee);
        OperationReceipts.requireOperationKey(key);
        T stored = jdbc.sql("""
                SELECT result FROM operation_receipt
                WHERE actor_type = 'EMPLOYEE' AND actor_id = :actor AND command = :command
                  AND operation_key = :key AND result IS NOT NULL
                """).param("actor", employee.accountId()).param("command", command).param("key", key)
                .query(String.class).optional()
                .map(raw -> json.readValue(raw, type))
                .orElseThrow(() -> new ApiProblems.Failure(HttpStatus.NOT_FOUND, "OPERATION_NOT_FOUND",
                        "未查到这次操作的已提交结果。"));
        verifyOwnership(employee, workerId, originUnitId.apply(stored), workerIdExtractor.apply(stored));
        return stored;
    }

    static long requireNetworkCourierRole(EmployeePrincipal employee) {
        if (employee == null
                || !"NETWORK_COURIER".equals(employee.role())
                || employee.unitId() != employee.networkId()
                || employee.workerId() == null) {
            throw new SecurityException("Courier pickup operations require a network courier");
        }
        return employee.workerId();
    }

    long requireNetworkCourier(EmployeePrincipal employee) {
        long workerId = requireNetworkCourierRole(employee);
        boolean active = jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1
                    FROM org_unit u
                    JOIN worker_profile w ON w.unit_id = u.id
                    WHERE u.id = :unit AND u.kind = 'NETWORK' AND u.active = TRUE
                      AND w.id = :worker AND w.kind = 'NETWORK_COURIER' AND w.active = TRUE
                )
                """).param("unit", employee.unitId()).param("worker", workerId)
                .query(Boolean.class).single();
        if (!active) {
            throw new SecurityException("Active network courier profile is required");
        }
        return workerId;
    }

    Optional<LockedParcel> lockParcelForUpdate(long unitId, String waybillNo) {
        return jdbc.sql("""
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
                .optional();
    }

    Optional<LockedAuthorization> lockAuthorizationForUpdate(long parcelId) {
        return jdbc.sql("""
                SELECT kind, status, unit_id, authorized_worker_id, shift_id, release_id, auto_operation_id,
                       valid_until, earliest_pickup_date, version
                FROM parcel_authorization
                WHERE parcel_id = :parcel
                FOR UPDATE
                """).param("parcel", parcelId)
                .query((row, index) -> new LockedAuthorization(
                        row.getString("kind"),
                        row.getString("status"),
                        row.getLong("unit_id"),
                        row.getLong("authorized_worker_id"),
                        row.getLong("shift_id"),
                        new AuthorizationSource(row.getString("release_id"), row.getString("auto_operation_id")),
                        row.getObject("valid_until", LocalDateTime.class),
                        row.getObject("earliest_pickup_date", LocalDate.class),
                        row.getLong("version")))
                .optional();
    }

    void requireLockedActiveCourier(long workerId, long unitId) {
        boolean activeWorker = jdbc.sql("""
                SELECT w.id
                FROM worker_profile w
                JOIN org_unit u ON u.id = w.unit_id AND u.kind = 'NETWORK' AND u.active = TRUE
                WHERE w.id = :worker AND w.unit_id = :unit AND w.kind = 'NETWORK_COURIER' AND w.active = TRUE
                FOR UPDATE OF w
                """).param("worker", workerId).param("unit", unitId).query(Long.class).optional().isPresent();
        if (!activeWorker) {
            throw new SecurityException("Active network courier profile is required");
        }
    }

    Optional<Long> lockDailyOnDutyShiftForShare(long unitId, long workerId, LocalDate day) {
        boolean onLeave = jdbc.sql("""
                SELECT m.worker_id
                FROM shift_member m
                JOIN duty_shift s ON s.id = m.shift_id
                WHERE s.unit_id = :unit AND s.service_date = :day
                  AND m.worker_id = :worker AND m.duty_status = 'ON_LEAVE'
                LIMIT 1 FOR SHARE OF s, m
                """).param("unit", unitId).param("day", day).param("worker", workerId)
                .query(Long.class).optional().isPresent();
        if (onLeave) {
            return Optional.empty();
        }
        return jdbc.sql("""
                SELECT s.id
                FROM duty_shift s
                JOIN shift_member m ON m.shift_id = s.id
                WHERE s.unit_id = :unit AND s.service_date = :day
                  AND m.worker_id = :worker AND m.duty_status = 'ON_DUTY'
                ORDER BY s.starts_at, s.id LIMIT 1 FOR SHARE OF s, m
                """).param("unit", unitId).param("day", day).param("worker", workerId)
                .query(Long.class).optional();
    }

    int countActiveTripParcels(long tripId) {
        return jdbc.sql("SELECT COUNT(*) FROM trip_parcel WHERE trip_id = :trip AND closed_event_id IS NULL")
                .param("trip", tripId).query(Integer.class).single();
    }

    boolean closeIfSettled(long tripId, LocalDateTime now) {
        return jdbc.sql("""
                UPDATE delivery_trip SET status='CLOSED', closed_at=:now, version=version+1
                WHERE id=:trip AND status IN ('OPEN', 'ROLLED_OVER')
                  AND NOT EXISTS (SELECT 1 FROM trip_parcel WHERE trip_id=:trip AND closed_event_id IS NULL)
                """).param("trip", tripId).param("now", now).update() > 0;
    }

    static void verifyOwnership(EmployeePrincipal employee, long workerId, String originUnitId, String ownerWorkerId) {
        if (!Long.toString(employee.unitId()).equals(originUnitId)
                || !Long.toString(workerId).equals(ownerWorkerId)) {
            throw new SecurityException("Operation receipt does not belong to the current unit or worker");
        }
    }

    record LockedParcel(long id, String waybillNo, String stage, String holderKind,
                        Long holderUnitId, Long holderWorkerId, Long addressAreaId,
                        String addressAreaName, String pendingAreaReason, long version) {}

    record LockedAuthorization(String kind, String status, long unitId, long authorizedWorkerId,
                               long shiftId, AuthorizationSource source, LocalDateTime validUntil,
                               LocalDate earliestPickupDate, long version) {}

    record AuthorizationSource(String releaseId, String autoOperationId) {}

    private record TripHeader(long id, String originUnitId, String workerId, String shiftId, String shiftCode,
                              String status, OffsetDateTime openedAt, String version) {}
}
