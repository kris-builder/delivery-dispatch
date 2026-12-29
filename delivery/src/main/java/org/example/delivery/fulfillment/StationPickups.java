package org.example.delivery.fulfillment;

import java.time.LocalDateTime;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.operation.OperationReceipts;
import org.example.delivery.station.TransferRoster;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class StationPickups {
    private static final String READY = "STATION_PICKUP_READY";
    private static final String PICKED_UP = "STATION_PICKED_UP";
    private static final String HOME_REQUEST = "HOME_DELIVERY_REQUESTED";
    private static final String INVENTORY = """
            FROM parcel p JOIN pickup_point pt ON pt.id=p.holder_point_id AND pt.network_id=p.network_id
            LEFT JOIN parcel_authorization a ON a.parcel_id=p.id AND a.kind='STATION_TRANSFER'
            LEFT JOIN transfer_item i ON i.id=a.transfer_item_id
            LEFT JOIN delivery_result r ON r.id=(
                SELECT d.id FROM delivery_result d
                WHERE d.parcel_id=p.id AND d.kind='STATION_PICKUP_READY' AND d.actual_point_id=pt.id
                  AND d.event_id > i.received_event_id ORDER BY d.id DESC LIMIT 1
            )
            WHERE p.network_id=:network AND pt.site_unit_id=:station AND p.holder_kind='PICKUP_STATION'
            """;

    private final JdbcClient jdbc;
    private final TransferRoster roster;
    private final OperationReceipts operations;
    private final InboundReceipts events;
    private final TransferCustody custody;
    private final ObjectMapper json;
    private final StationPickupCodes codes;
    private final ContractedStations contractedStations;
    private final PickupCodeAttempts attempts;

    StationPickups(JdbcClient jdbc, TransferRoster roster, OperationReceipts operations, InboundReceipts events,
                   TransferCustody custody, ObjectMapper json, StationPickupCodes codes,
                   ContractedStations contractedStations, PickupCodeAttempts attempts) {
        this.jdbc = jdbc;
        this.roster = roster;
        this.operations = operations;
        this.events = events;
        this.custody = custody;
        this.json = json;
        this.codes = codes;
        this.contractedStations = contractedStations;
        this.attempts = attempts;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page inventory(EmployeePrincipal actor, long station, String waybill, String phone, String status, int page, int pageSize) {
        requireStation(actor, station, true);
        waybill = text(waybill, 64);
        phone = text(phone, 11);
        if (phone != null && !phone.matches("[0-9]{1,11}")) throw invalid();
        if (page < 1 || pageSize < 1 || pageSize > 100 ||
                status != null && !List.of("RECEIVED", "READY").contains(status)) throw invalid();
        String filter = """
                AND (:waybill IS NULL OR p.waybill_no=:waybill)
                AND (:phone IS NULL OR p.recipient_phone LIKE CONCAT('%', :phone))
                AND (:status IS NULL OR :status=CASE WHEN r.id IS NULL THEN 'RECEIVED' ELSE 'READY' END)
                """;
        long total = jdbc.sql("SELECT COUNT(*) " + INVENTORY + filter)
                .param("network", actor.networkId()).param("station", station).param("waybill", waybill)
                .param("phone", phone).param("status", status).query(Long.class).single();
        var items = jdbc.sql("""
                SELECT p.id, p.waybill_no, pt.id AS point_id, p.stage, r.pickup_reference, r.pickup_code, r.completed_at,
                    CASE WHEN r.id IS NULL THEN 'RECEIVED' ELSE 'READY' END AS pickup_status,
                    EXISTS(SELECT 1 FROM parcel_exception e WHERE e.parcel_id=p.id
                        AND e.kind='HOME_DELIVERY_REQUESTED' AND e.status='OPEN') AS home_requested
                """ + INVENTORY + filter + " ORDER BY p.id DESC LIMIT :limit OFFSET :offset")
                .param("network", actor.networkId()).param("station", station).param("waybill", waybill)
                .param("phone", phone).param("status", status).param("limit", pageSize).param("offset", (long) (page - 1) * pageSize)
                .query((row, index) -> new InventoryItem(row.getString("id"), row.getString("waybill_no"),
                        row.getString("point_id"), row.getString("stage"), row.getString("pickup_status"),
                        row.getString("pickup_reference"),
                        codes.isExpired(row.getObject("completed_at", LocalDateTime.class)) ? null : row.getString("pickup_code"),
                        row.getBoolean("home_requested"))).list();
        return new Page(items, page, pageSize, total);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result record(EmployeePrincipal actor, long station, JsonNode scannedWaybill, String note,
                         String key, Action action) {
        return record(actor, station, scannedWaybill, note, key, action, null, false);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result record(EmployeePrincipal actor, long station, JsonNode scannedWaybill, String note,
                         String key, Action action, String pickupCode, boolean manualVerified) {
        requireStation(actor, station, action == Action.SHELVE);
        boolean hasWaybill = scannedWaybill != null && !scannedWaybill.isNull();
        if ((hasWaybill && !scannedWaybill.isTextual()) || (!hasWaybill && pickupCode == null)) throw invalid();
        String requestedWaybill = hasWaybill ? text(scannedWaybill.asText(), 64) : null;
        if (pickupCode != null && !pickupCode.matches("[0-9]{6}")) {
            attempts.requireNotLocked(actor.networkId(), station, actor.accountId());
            attempts.recordFailure(actor.networkId(), station, actor.accountId());
            throw codeMismatch();
        }
        String detail = text(note, action == Action.SHELVE ? 128 : 500);
        if (action == Action.REQUEST_HOME && detail == null) throw invalid();
        OperationReceipts.requireOperationKey(key);
        var operation = operations.reserveOperation(actor.accountId(), action.command, key,
                OperationReceipts.hash(json.writeValueAsBytes(new Request(station, requestedWaybill, detail, pickupCode))));
        if (operation.result() != null) {
            var prior = json.readValue(operation.result(), Result.class);
            roster.requireStationPoint(actor.networkId(), station, Long.parseLong(prior.pickupPointId()));
            return prior;
        }
        if (action == Action.PICKUP && pickupCode != null) {
            var reservation = attempts.reserve(actor.networkId(), station, actor.accountId());
            try {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        attempts.finish(reservation, status == STATUS_COMMITTED);
                    }
                });
            } catch (RuntimeException failure) {
                attempts.finish(reservation, false);
                throw failure;
            }
        }
        String waybill = requestedWaybill == null
                ? codes.waybillForCode(actor.networkId(), station, pickupCode).orElseThrow(() -> {
                    attempts.recordFailure(actor.networkId(), station, actor.accountId());
                    return codeMismatch();
                })
                : requestedWaybill;
        var parcel = jdbc.sql("""
                SELECT id, holder_point_id, stage, holder_kind FROM parcel
                WHERE network_id=:network AND waybill_no=:waybill FOR UPDATE
                """).param("network", actor.networkId()).param("waybill", waybill)
                .query((row, index) -> new Parcel(row.getLong("id"), row.getObject("holder_point_id", Long.class),
                        row.getString("stage"), row.getString("holder_kind"))).optional()
                .filter(p -> "PICKUP_STATION".equals(p.holder()) && p.point() != null)
                .orElseThrow(() -> {
                    if (requestedWaybill == null) {
                        attempts.recordFailure(actor.networkId(), station, actor.accountId());
                        return codeMismatch();
                    }
                    return TransferRoster.notFound();
                });
        var authorization = jdbc.sql("""
                SELECT status, kind, unit_id, target_unit_id, transfer_item_id
                FROM parcel_authorization WHERE parcel_id=:parcel FOR UPDATE
                """).param("parcel", parcel.id()).query((row, index) -> new Authorization(row.getString("status"),
                row.getString("kind"), row.getLong("unit_id"), row.getLong("target_unit_id"),
                row.getLong("transfer_item_id"))).optional();
        Long agreedPoint = contractedStations.point(parcel.id()).orElse(null);
        if (action == Action.SHELVE) {
            codes.lockStation(actor.networkId(), station);
        }
        roster.requireStationPoint(actor.networkId(), station, parcel.point());
        if (!parcel.point().equals(agreedPoint)) throw conflict();
        if (action == Action.PICKUP) {
            ParcelStateMachine.advance(parcel.stage(), ParcelStateMachine.Action.STATION_PICKUP);
        } else if (!"AT_PICKUP_STATION".equals(parcel.stage())) {
            throw conflict();
        }
        var auth = authorization.filter(a -> "USED".equals(a.status()) && "STATION_TRANSFER".equals(a.kind())
                && a.network() == actor.networkId() && a.station() == station).orElseThrow(StationPickups::conflict);
        var receipt = jdbc.sql("""
                SELECT i.received_event_id, pt.name, pt.address, h.condition_code
                FROM transfer_item i JOIN custody_handover h ON h.event_id=i.received_event_id
                JOIN pickup_point pt ON pt.id=h.to_point_id
                WHERE i.parcel_id=:parcel AND i.id=:item AND h.to_kind='PICKUP_STATION' AND pt.id=:point
                """).param("parcel", parcel.id()).param("item", auth.item()).param("point", parcel.point())
                .query((row, index) -> new Receipt(row.getLong("received_event_id"), row.getString("name"),
                        row.getString("address"), row.getString("condition_code")))
                .optional().orElseThrow(StationPickups::conflict);
        var ready = jdbc.sql("""
                SELECT pickup_code, completed_at FROM delivery_result WHERE parcel_id=:parcel AND kind=:ready AND actual_point_id=:point
                    AND event_id > :received ORDER BY id DESC LIMIT 1
                """).param("parcel", parcel.id()).param("ready", READY).param("point", parcel.point())
                .param("received", receipt.event())
                .query((row, index) -> new Ready(row.getString("pickup_code"),
                        row.getObject("completed_at", LocalDateTime.class))).optional();
        if (pickupCode != null && ready.filter(r -> pickupCode.equals(r.code()) && !codes.isExpired(r.completedAt())).isEmpty()) {
            attempts.recordFailure(actor.networkId(), station, actor.accountId());
            throw codeMismatch();
        }
        if ((action == Action.SHELVE) == ready.isPresent()) throw conflict();

        if (action == Action.PICKUP && pickupCode == null && !manualVerified) {
            throw new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "MANUAL_VERIFICATION_REQUIRED",
                    "请核对运单和收件人手机号后确认人工核验，或使用取件码。");
        }

        String issuedCode = action == Action.SHELVE ? codes.availableCode(actor.networkId(), station) : null;
        var now = BeijingTime.now();
        var details = json.createObjectNode().put("pickupPointId", parcel.point().toString());
        if (action == Action.PICKUP) {
            details.put("verificationMethod", pickupCode == null ? "MANUAL_WAYBILL_PHONE" : "PICKUP_CODE");
        }
        long fact;
        if (action == Action.REQUEST_HOME) {
            var existing = jdbc.sql("""
                    SELECT id FROM parcel_exception WHERE network_id=:network AND parcel_id=:parcel
                        AND kind='HOME_DELIVERY_REQUESTED' AND status='OPEN' ORDER BY id DESC LIMIT 1 FOR UPDATE
                    """).param("network", actor.networkId()).param("parcel", parcel.id()).query(Long.class).optional();
            long exception = existing.orElseGet(() -> {
                var inserted = new GeneratedKeyHolder();
                jdbc.sql("""
                        INSERT INTO parcel_exception (network_id,parcel_id,kind,discovered_phase,discovered_unit_id,
                            last_handover_event_id,responsible_unit_id,handling_unit_id,status,discovered_at)
                        VALUES (:network,:parcel,:kind,'STATION_PICKUP',:station,:handover,:station,:network,'OPEN',:now)
                        """).param("network", actor.networkId()).param("parcel", parcel.id()).param("kind", HOME_REQUEST)
                        .param("station", station).param("handover", receipt.event()).param("now", now).update(inserted, "id");
                return inserted.getKey().longValue();
            });
            details.put("operationReceiptId", Long.toString(operation.id()));
            var inserted = new GeneratedKeyHolder();
            jdbc.sql("""
                    INSERT INTO exception_action (exception_id,action_type,actor_id,acted_at,reason,details)
                    VALUES (:exception,:action,:actor,:now,:reason,:details)
                    """).param("exception", exception).param("action", HOME_REQUEST).param("actor", actor.accountId())
                    .param("now", now).param("reason", detail).param("details", json.writeValueAsString(details))
                    .update(inserted, "id");
            fact = inserted.getKey().longValue();
        } else {
            if (detail != null) details.put("shelf", detail);
            fact = events.writeEvent(actor, parcel.id(), operation.id(), now, action.command, details);
            jdbc.sql("""
                    INSERT INTO delivery_result (parcel_id,event_id,kind,actual_point_id,point_name_snapshot,
                        destination_snapshot,pickup_reference,pickup_code,completed_at)
                    VALUES (:parcel,:event,:kind,:point,:name,:address,:shelf,:code,:now)
                    """).param("parcel", parcel.id()).param("event", fact).param("kind", action.command)
                    .param("point", parcel.point()).param("name", receipt.name()).param("address", receipt.address())
                    .param("shelf", detail).param("code", issuedCode).param("now", now).update();
            if (action == Action.PICKUP) {
                custody.giveToRecipient(parcel.id(), parcel.point(), fact, receipt.condition(), now);
                jdbc.sql("DELETE FROM parcel_authorization WHERE parcel_id=:parcel").param("parcel", parcel.id()).update();
            }
        }
        var result = new Result(Long.toString(parcel.id()), waybill, parcel.point().toString(), action.command,
                Long.toString(fact), BeijingTime.fromDatabase(now).toString(), issuedCode);
        operations.completeOperation(operation.id(), result, now);
        return result;
    }

    private static void requireStation(EmployeePrincipal actor, long station, boolean sorterAllowed) {
        if (!"PICKUP_STATION_LEADER".equals(actor.role())
                && !(sorterAllowed && "PICKUP_STATION_SORTER".equals(actor.role()))) {
            throw new ApiProblems.Failure(HttpStatus.FORBIDDEN, "FORBIDDEN", "当前岗位无权执行该驿站操作。");
        }
        if (actor.unitId() != station) throw TransferRoster.notFound();
    }

    private static String text(String value, int max) {
        if (value == null) return null;
        String clean = value.strip();
        if (clean.isEmpty() || clean.length() > max) throw invalid();
        return clean;
    }

    private static ApiProblems.Failure invalid() {
        return new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请检查扫码内容或查询参数。");
    }

    private static ApiProblems.Failure codeMismatch() {
        return new ApiProblems.Failure(HttpStatus.CONFLICT, "PICKUP_CODE_MISMATCH", "取件码与当前待取包裹不匹配。");
    }

    private static ApiProblems.Failure conflict() {
        return new ApiProblems.Failure(HttpStatus.CONFLICT, "PARCEL_STATE_CONFLICT", "运单当前状态或自取约定不允许该操作。");
    }

    public enum Action {
        SHELVE(READY), PICKUP(PICKED_UP), REQUEST_HOME(HOME_REQUEST);
        private final String command;
        Action(String command) { this.command = command; }
    }

    private record Request(long station, String waybill, String detail,
                           @JsonInclude(JsonInclude.Include.NON_NULL) String pickupCode) {}
    private record Ready(String code, LocalDateTime completedAt) {}
    private record Parcel(long id, Long point, String stage, String holder) {}
    private record Authorization(String status, String kind, long network, long station, long item) {}
    private record Receipt(long event, String name, String address, String condition) {}
    public record InventoryItem(String parcelId, String waybillNo, String pickupPointId, String stage,
                                String status, String shelf, String pickupCode, boolean homeRequested) {}
    public record Page(List<InventoryItem> items, int page, int pageSize, long total) {}
    public record Result(String parcelId, String waybillNo, String pickupPointId, String outcome, String factId,
                         String occurredAt, String pickupCode) {}
}
