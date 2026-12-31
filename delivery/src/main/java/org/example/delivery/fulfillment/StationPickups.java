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
    private static final String INVENTORY = """
            FROM parcel p JOIN org_unit pt ON pt.id=p.holder_station_id AND pt.parent_id=p.network_id AND pt.kind='PICKUP_STATION'
            JOIN transfer_item i ON i.active_parcel_id=p.id AND i.network_id=p.network_id
                AND i.target_station_id=pt.id AND i.authorization_status='USED' AND i.received_event_id IS NOT NULL
            LEFT JOIN delivery_action r ON r.id=i.ready_action_id AND r.parcel_id=p.id
                AND r.network_id=p.network_id AND r.actual_station_id=pt.id
                AND r.row_kind='RESULT' AND r.action_kind='STATION_PICKUP_READY'
            WHERE p.network_id=:network AND pt.id=:station AND p.holder_kind='PICKUP_STATION'
              AND p.stage='AT_PICKUP_STATION'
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
                SELECT p.id, p.waybill_no, COALESCE(CAST(pt.legacy_point_id AS CHAR),CONCAT('station:',pt.id)) AS point_id, p.stage, i.ready_code AS pickup_code, r.occurred_at AS completed_at,i.code_expires_at,
                    CASE WHEN r.id IS NULL THEN 'RECEIVED' ELSE 'READY' END AS pickup_status
                """ + INVENTORY + filter + " ORDER BY p.id DESC LIMIT :limit OFFSET :offset")
                .param("network", actor.networkId()).param("station", station).param("waybill", waybill)
                .param("phone", phone).param("status", status).param("limit", pageSize).param("offset", (long) (page - 1) * pageSize)
                .query((row, index) -> new InventoryItem(row.getString("id"), row.getString("waybill_no"),
                        row.getString("point_id"), row.getString("stage"), row.getString("pickup_status"),
                        codes.isExpired(row.getObject("completed_at", LocalDateTime.class),row.getObject("code_expires_at", LocalDateTime.class)) ? null : row.getString("pickup_code"))).list();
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
        // Legacy optional shelf metadata stays accepted for old clients and idempotency hashes.
        String detail = text(note, 128);
        OperationReceipts.requireOperationKey(key);
        var operation = operations.reserveOperation(actor.accountId(), action.command, key,
                OperationReceipts.hash(json.writeValueAsBytes(new Request(station, requestedWaybill, detail, pickupCode))));
        if (operation.result() != null) {
            var prior = json.readValue(operation.result(), Result.class);
            roster.requirePublicPoint(actor.networkId(), station, prior.pickupPointId());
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
                SELECT id, holder_station_id, stage, holder_kind,active_task_event_id,task_revision FROM parcel
                WHERE network_id=:network AND waybill_no=:waybill FOR UPDATE
                """).param("network", actor.networkId()).param("waybill", waybill)
                .query((row, index) -> new Parcel(row.getLong("id"), row.getObject("holder_station_id", Long.class),
                        row.getString("stage"), row.getString("holder_kind"), row.getObject("active_task_event_id",Long.class),
                        row.getObject("task_revision",Long.class))).optional()
                .filter(p -> "PICKUP_STATION".equals(p.holder()) && p.station() != null)
                .orElseThrow(() -> {
                    if (requestedWaybill == null) {
                        attempts.recordFailure(actor.networkId(), station, actor.accountId());
                        return codeMismatch();
                    }
                    return TransferRoster.notFound();
                });
        var authorization = jdbc.sql("""
                SELECT authorization_status,network_id,target_station_id,id,ready_action_id
                FROM transfer_item WHERE active_parcel_id=:parcel FOR UPDATE
                """).param("parcel",parcel.id()).query((row,index)->new Authorization(row.getString("authorization_status"),
                row.getLong("network_id"),row.getLong("target_station_id"),row.getLong("id"),
                row.getObject("ready_action_id",Long.class))).optional();
        Long agreedStation = contractedStations.station(parcel.id()).orElse(null);
        if (action == Action.SHELVE) {
            codes.lockStation(actor.networkId(), station);
        }
        String publicPoint = roster.requireStation(actor.networkId(), station, parcel.station());
        if (!parcel.station().equals(agreedStation)) throw conflict();
        if (action == Action.PICKUP) {
            ParcelStateMachine.advance(parcel.stage(), ParcelStateMachine.Action.STATION_PICKUP);
        } else if (!"AT_PICKUP_STATION".equals(parcel.stage())) {
            throw conflict();
        }
        var auth = authorization.filter(a -> "USED".equals(a.status())
                && a.network() == actor.networkId() && a.station() == station).orElseThrow(StationPickups::conflict);
        var receipt = jdbc.sql("""
                SELECT i.received_event_id, pt.station_pickup_name AS name, pt.station_address AS address, h.condition_code
                FROM transfer_item i JOIN custody_handover h ON h.event_id=i.received_event_id
                JOIN org_unit pt ON pt.id=h.to_station_id AND pt.kind='PICKUP_STATION'
                WHERE i.parcel_id=:parcel AND i.id=:item AND h.to_kind='PICKUP_STATION' AND pt.id=:point
                """).param("parcel", parcel.id()).param("item", auth.item()).param("point", parcel.station())
                .query((row, index) -> new Receipt(row.getLong("received_event_id"), row.getString("name"),
                        row.getString("address"), row.getString("condition_code")))
                .optional().orElseThrow(StationPickups::conflict);
        var ready = jdbc.sql("""
                SELECT i.ready_code AS pickup_code,r.occurred_at AS completed_at,i.code_expires_at
                FROM transfer_item i JOIN delivery_action r ON r.id=i.ready_action_id
                WHERE i.id=:item AND r.parcel_id=:parcel AND r.network_id=:network
                  AND r.row_kind='RESULT' AND r.action_kind=:ready AND r.actual_station_id=:point
                  AND r.event_id>:received AND (r.station_receipt_event_id=:received OR
                      (r.legacy_source='DELIVERY_RESULT' AND r.station_receipt_event_id IS NULL))
                """).param("item",auth.item()).param("parcel",parcel.id()).param("network",actor.networkId())
                .param("ready",READY).param("point",parcel.station()).param("received",receipt.event())
                .query((row,index)->new Ready(row.getString("pickup_code"),
                    row.getObject("completed_at",LocalDateTime.class),row.getObject("code_expires_at",LocalDateTime.class))).optional();
        if (auth.readyAction()!=null && ready.isEmpty()) throw conflict();
        if (pickupCode != null && ready.filter(r -> pickupCode.equals(r.code()) && !codes.isExpired(r.completedAt(),r.expiresAt())).isEmpty()) {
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
        var details = json.createObjectNode().put("pickupPointId", publicPoint);
        String verification = action == Action.PICKUP ? (pickupCode == null ? "MANUAL_WAYBILL_PHONE" : "PICKUP_CODE") : null;
        if (verification != null) details.put("verificationMethod", verification);
        if (detail != null) details.put("shelf", detail);
        long fact = events.writeEvent(actor, parcel.id(), operation.id(), now, action.command, details);
        TransferAuthority.linkEvent(jdbc,auth.item(),parcel.id(),fact);
        var actionKey = new GeneratedKeyHolder();
        LocalDateTime expiry = issuedCode == null ? null : codes.expiryAt(now);
        jdbc.sql("""
                INSERT INTO delivery_action (network_id,parcel_id,event_id,row_kind,action_kind,task_event_id,task_revision,
                    station_receipt_event_id,actual_station_id,station_name_snapshot,destination_snapshot,
                    pickup_reference,pickup_code,occurred_at,code_expires_at,verification_method)
                VALUES (:network,:parcel,:event,'RESULT',:kind,:task,:revision,:receipt,:point,:name,:address,:shelf,:code,:now,:expiry,:verification)
                """).param("network", actor.networkId()).param("parcel", parcel.id()).param("event", fact).param("kind", action.command)
                .param("point", parcel.station()).param("name", receipt.name()).param("address", receipt.address())
                .param("task", parcel.taskEventId()).param("revision", parcel.taskRevision()).param("receipt", receipt.event())
                .param("shelf", detail).param("code", issuedCode).param("now", now)
                .param("expiry",expiry).param("verification",verification).update(actionKey,"id");
        long actionId=actionKey.getKey().longValue();
        if (action == Action.PICKUP) {
            custody.giveToRecipient(parcel.id(), parcel.station(), fact, receipt.condition(), now);
            TransferAuthority.requireOne(jdbc.sql("""
                    UPDATE transfer_item SET pickup_action_id=:action,release_event_id=:event,
                      authorization_status='RELEASED',authorization_version=authorization_version+1
                    WHERE id=:item AND authorization_status='USED' AND ready_action_id IS NOT NULL
                      AND pickup_action_id IS NULL AND returned_event_id IS NULL
                    """).param("action",actionId).param("event",fact).param("item",auth.item()).update());
        } else {
            TransferAuthority.requireOne(jdbc.sql("""
                    UPDATE transfer_item SET ready_action_id=:action,ready_code=:code,code_expires_at=:expiry
                    WHERE id=:item AND authorization_status='USED' AND received_event_id=:receipt
                      AND ready_action_id IS NULL AND pickup_action_id IS NULL AND returned_event_id IS NULL
                    """).param("action",actionId).param("code",issuedCode).param("expiry",expiry)
                    .param("receipt",receipt.event()).param("item",auth.item()).update());
        }
        var result = new Result(Long.toString(parcel.id()), waybill, publicPoint, action.command,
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
        SHELVE(READY), PICKUP(PICKED_UP);
        private final String command;
        Action(String command) { this.command = command; }
    }

    private record Request(long station, String waybill, String detail,
                           @JsonInclude(JsonInclude.Include.NON_NULL) String pickupCode) {}
    private record Ready(String code, LocalDateTime completedAt, LocalDateTime expiresAt) {}
    private record Parcel(long id, Long station, String stage, String holder, Long taskEventId, Long taskRevision) {}
    private record Authorization(String status,long network,long station,long item,Long readyAction) {}
    private record Receipt(long event, String name, String address, String condition) {}
    public record InventoryItem(String parcelId, String waybillNo, String pickupPointId, String stage,
                                String status, String pickupCode) {}
    public record Page(List<InventoryItem> items, int page, int pageSize, long total) {}
    public record Result(String parcelId, String waybillNo, String pickupPointId, String outcome, String factId,
                         String occurredAt, String pickupCode) {}
}
