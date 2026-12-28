package org.example.delivery.pickupstation;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.TreeMap;

import org.example.delivery.fulfillment.ExternalIntercepts;
import org.example.delivery.fulfillment.ContractedStations;
import org.example.delivery.governance.TraceContext;
import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.operation.OperationReceipts;
import org.example.delivery.redis.ReadCache;
import org.example.delivery.station.TransferRoster;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
class TransferBatches {
    private static final String COMMAND = "STATION_TRANSFER_PUBLISH";
    private final JdbcClient jdbc;
    private final TransferRoster roster;
    private final OperationReceipts operations;
    private final ObjectMapper json;
    private final ExternalIntercepts intercepts;
    private final ReadCache cache;
    private final ContractedStations contractedStations;

    TransferBatches(JdbcClient jdbc, TransferRoster roster, OperationReceipts operations, ObjectMapper json,
                    ExternalIntercepts intercepts, ReadCache cache, ContractedStations contractedStations) {
        this.cache = cache;
        this.jdbc = jdbc;
        this.roster = roster;
        this.operations = operations;
        this.json = json;
        this.intercepts = intercepts;
        this.contractedStations = contractedStations;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Batch publish(EmployeePrincipal employee, Input input, String key) {
        roster.requireDispatcher(employee);
        OperationReceipts.requireOperationKey(key);
        var request = parse(input);
        long unit = employee.unitId();
        var operation = operations.reserveOperation(employee.accountId(), COMMAND, key,
                OperationReceipts.hash(json.writeValueAsBytes(request)));
        if (operation.result() != null) {
            var result = json.readValue(operation.result(), Batch.class);
            header(unit, Long.parseLong(result.id()));
            return result;
        }

        var parcels = new LinkedHashMap<Long, String>();
        request.items().forEach((id, version) -> parcels.put(id, lockParcel(unit, id, version)));
        for (long parcel : parcels.keySet()) {
            if (jdbc.sql("SELECT status FROM parcel_authorization WHERE parcel_id = :id FOR UPDATE")
                    .param("id", parcel).query(String.class).optional().filter(status -> !"REVOKED".equals(status)).isPresent()) {
                throw conflict(parcels.get(parcel), "已有履约授权，请先核对原安排。");
            }
        }

        for (var entry : parcels.entrySet()) {
            long parcel = entry.getKey();
            String waybill = entry.getValue();
            // Quarantine review can lock the quarantine row before the parcel. The locked parcel
            // already serializes changes that affect its physical eligibility.
            if (jdbc.sql("SELECT id FROM inbound_quarantine WHERE active_parcel_id = :id")
                    .param("id", parcel).query(Long.class).optional().isPresent()) {
                throw conflict(waybill, "仍在隔离待核。");
            }
            if (intercepts.hasOpenIntercept(parcel)) {
                throw conflict(waybill, "有外部拦截待处理。");
            }
            long point = contractedStations.point(parcel)
                    .orElseThrow(() -> conflict(waybill, "当前约定未确认在驿站自取。"));
            roster.requireStationPoint(unit, request.targetUnitId(), point);
        }
        roster.requireDriver(unit, request.driverId());

        LocalDateTime now = BeijingTime.now();
        long batch = insertBatch(employee, request, operation.id(), now);
        for (long parcel : parcels.keySet()) {
            authorize(employee, request, batch, parcel, operation.id(), now);
        }
        var result = load(unit, batch);
        operations.completeOperation(operation.id(), result, now);
        return result;
    }

    @Transactional(readOnly = true)
    public Batch detail(EmployeePrincipal employee, long id) {
        roster.requireDispatcher(employee);
        return load(employee.unitId(), id);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Candidate candidate(EmployeePrincipal employee, long station, String waybillNo) {
        roster.requireDispatcher(employee);
        long unit = employee.unitId();
        String waybill = TransferHandovers.text(waybillNo, 64);
        if (jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM parcel p JOIN org_unit s ON s.id = :station AND s.parent_id = :unit
                    WHERE p.network_id = :unit AND p.waybill_no = :waybill AND p.preference_home_only
                      AND NOT EXISTS (SELECT 1 FROM delivery_area a WHERE a.id=p.address_area_id
                          AND a.fulfillment_mode='PICKUP_STATION')
                      AND s.kind = 'PICKUP_STATION' AND s.active
                )
                """).param("unit", unit).param("station", station).param("waybill", waybill)
                .query(Boolean.class).single()) {
            throw homeOnly();
        }
        return jdbc.sql("""
                SELECT p.id, p.waybill_no, p.version FROM parcel p
                LEFT JOIN delivery_agreement a ON a.active_parcel_id=p.id
                LEFT JOIN delivery_area assigned ON assigned.id=p.address_area_id
                JOIN pickup_point pt ON pt.id=COALESCE(CASE WHEN a.method='PICKUP' THEN a.pickup_point_id END,
                    CASE WHEN assigned.fulfillment_mode='PICKUP_STATION' THEN assigned.contracted_point_id END)
                    AND pt.site_unit_id=:station
                JOIN org_unit s ON s.id=pt.site_unit_id AND s.parent_id=:unit AND s.kind='PICKUP_STATION' AND s.active
                JOIN delivery_area da ON da.id=pt.area_id AND da.network_id=:unit AND da.active
                WHERE p.network_id=:unit AND p.waybill_no=:waybill AND p.stage='IN_STATION'
                  AND p.holder_kind='NETWORK' AND p.holder_unit_id=:unit
                  AND p.holder_worker_id IS NULL AND p.holder_point_id IS NULL
                  AND pt.network_id=:unit AND pt.kind='PICKUP_STATION' AND pt.active
                  AND NOT EXISTS (SELECT 1 FROM parcel_authorization pa WHERE pa.parcel_id=p.id AND pa.status <> 'REVOKED')
                  AND NOT EXISTS (SELECT 1 FROM inbound_quarantine q WHERE q.active_parcel_id=p.id)
                """).param("unit", employee.unitId()).param("station", station)
                .param("waybill", waybill)
                .query((row, index) -> new Candidate(row.getString("id"), row.getString("waybill_no"),
                        row.getString("version"))).optional().orElseThrow(TransferRoster::notFound);
    }

    record Candidate(String parcelId, String waybillNo, String expectedParcelVersion) {}

    private String lockParcel(long unit, long parcel, long version) {
        var current = jdbc.sql("""
                SELECT waybill_no, version, stage, holder_kind, holder_unit_id, holder_worker_id, holder_point_id,
                       preference_home_only AND NOT EXISTS (SELECT 1 FROM delivery_area a
                           WHERE a.id=parcel.address_area_id AND a.fulfillment_mode='PICKUP_STATION') AS preference_home_only
                FROM parcel WHERE id = :id AND network_id = :unit FOR UPDATE
                """).param("id", parcel).param("unit", unit).query((row, index) -> new Parcel(
                row.getString("waybill_no"), row.getLong("version"), row.getString("stage"),
                row.getString("holder_kind"), row.getObject("holder_unit_id", Long.class),
                row.getObject("holder_worker_id", Long.class), row.getObject("holder_point_id", Long.class), row.getBoolean("preference_home_only")))
                .optional().orElseThrow(TransferRoster::notFound);
        if (current.homeOnly()) {
            throw homeOnly();
        }
        if (current.version() != version || !"IN_STATION".equals(current.stage())
                || !"NETWORK".equals(current.holderKind()) || !Long.valueOf(unit).equals(current.holderUnitId())
                || current.holderWorkerId() != null || current.holderPointId() != null) {
            throw conflict(current.waybill(), "当前版本或网点保管状态已变化。");
        }
        return current.waybill();
    }

    private static ApiProblems.Failure homeOnly() {
        return new ApiProblems.Failure(HttpStatus.CONFLICT, "PREFERENCE_HOME_ONLY", "收件人要求上门配送，不能分入驿站。");
    }

    private long insertBatch(EmployeePrincipal employee, Request request, long operation, LocalDateTime now) {
        var key = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO transfer_batch (network_id, target_unit_id, driver_id, batch_no, status,
                                            published_by, published_at)
                VALUES (:unit, :target, :driver, :number, 'PUBLISHED', :actor, :now)
                """).param("unit", employee.unitId()).param("target", request.targetUnitId())
                .param("driver", request.driverId()).param("number", "TR-" + operation)
                .param("actor", employee.accountId()).param("now", now).update(key, "id");
        return key.getKey().longValue();
    }

    private void authorize(EmployeePrincipal employee, Request request, long batch, long parcel,
                           long operation, LocalDateTime now) {
        var key = new GeneratedKeyHolder();
        jdbc.sql("INSERT INTO transfer_item (batch_id, parcel_id) VALUES (:batch, :parcel)")
                .param("batch", batch).param("parcel", parcel).update(key, "id");
        long item = key.getKey().longValue();
        jdbc.sql("""
                INSERT INTO parcel_authorization
                    (parcel_id, kind, status, unit_id, authorized_worker_id, target_unit_id, transfer_item_id)
                VALUES (:parcel, 'STATION_TRANSFER', 'ACTIVE', :unit, :driver, :target, :item)
                ON DUPLICATE KEY UPDATE kind = 'STATION_TRANSFER', status = 'ACTIVE', unit_id = :unit,
                    authorized_worker_id = :driver, target_unit_id = :target, transfer_item_id = :item,
                    shift_id = NULL, release_id = NULL, auto_operation_id = NULL, valid_until = NULL,
                    earliest_pickup_date = NULL, version = parcel_authorization.version + 1
                """).param("parcel", parcel).param("unit", employee.unitId()).param("driver", request.driverId())
                .param("target", request.targetUnitId()).param("item", item).update();
        var details = json.createObjectNode().put("batchId", Long.toString(batch))
                .put("transferItemId", Long.toString(item))
                .put("driverId", Long.toString(request.driverId()))
                .put("targetUnitId", Long.toString(request.targetUnitId()));
        jdbc.sql("""
                INSERT INTO parcel_event
                    (parcel_id, event_type, actor_employee_id, actor_unit_id, operation_receipt_id, occurred_at, details, trace_id)
                VALUES (:parcel, 'STATION_TRANSFER_AUTHORIZED', :actor, :unit, :operation, :now, :details, :traceId)
                """).param("parcel", parcel).param("actor", employee.accountId()).param("unit", employee.unitId())
                .param("operation", operation).param("now", now).param("traceId", TraceContext.current())
                .param("details", details.toString()).update();
        cache.invalidateAfterCommit("parcel:" + parcel);
    }

    private Batch load(long unit, long id) {
        var batch = header(unit, id);
        var items = jdbc.sql("""
                SELECT i.id, p.id AS parcel_id, p.waybill_no FROM transfer_item i JOIN parcel p ON p.id = i.parcel_id
                WHERE i.batch_id = :batch ORDER BY i.parcel_id
                """).param("batch", id).query((row, index) -> new Item(row.getString("id"),
                row.getString("parcel_id"), row.getString("waybill_no"))).list();
        return new Batch(batch.id(), batch.batchNo(), batch.targetUnitId(), batch.driverId(), batch.status(),
                batch.version(), batch.publishedBy(), batch.publishedAt(), items);
    }

    private Header header(long unit, long id) {
        return jdbc.sql("""
                SELECT id, batch_no, target_unit_id, driver_id, status, version, published_by, published_at
                FROM transfer_batch WHERE id = :id AND network_id = :unit
                """).param("unit", unit).param("id", id).query((row, index) -> new Header(row.getString("id"),
                row.getString("batch_no"), row.getString("target_unit_id"), row.getString("driver_id"),
                row.getString("status"), row.getString("version"), row.getString("published_by"),
                BeijingTime.fromDatabase(row.getObject("published_at", LocalDateTime.class)).toString()))
                .optional().orElseThrow(TransferRoster::notFound);
    }

    private static Request parse(Input input) {
        if (input.items() == null || input.items().isEmpty()) {
            throw invalidSelection();
        }
        var items = new TreeMap<Long, Long>();
        for (var item : input.items()) {
            if (item == null || items.putIfAbsent(TransferRoster.number(item.parcelId(), false),
                    TransferRoster.number(item.expectedParcelVersion(), true)) != null) {
                throw invalidSelection();
            }
        }
        return new Request(TransferRoster.number(input.targetUnitId(), false),
                TransferRoster.number(input.driverId(), false), items);
    }

    private static ApiProblems.Failure invalidSelection() {
        return new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请选择包裹，同一包裹只能出现一次。");
    }

    private static ApiProblems.Failure conflict(String waybill, String detail) {
        return new ApiProblems.Failure(HttpStatus.CONFLICT, "TRANSFER_PARCEL_CONFLICT", "运单 " + waybill + " " + detail);
    }

    record Input(String targetUnitId, String driverId, List<Selection> items) {}
    record Selection(String parcelId, String expectedParcelVersion) {}
    private record Request(long targetUnitId, long driverId, TreeMap<Long, Long> items) {}
    private record Parcel(String waybill, long version, String stage, String holderKind, Long holderUnitId,
                          Long holderWorkerId, Long holderPointId, boolean homeOnly) {}
    private record Header(String id, String batchNo, String targetUnitId, String driverId, String status,
                          String version, String publishedBy, String publishedAt) {}
    record Batch(String id, String batchNo, String targetUnitId, String driverId, String status,
                 String version, String publishedBy, String publishedAt, List<Item> items) {}
    record Item(String id, String parcelId, String waybillNo) {}
}
