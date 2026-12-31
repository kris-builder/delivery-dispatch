package org.example.delivery.pickupstation;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import org.example.delivery.fulfillment.ParcelStateMachine;
import org.example.delivery.fulfillment.TransferCustody;
import org.example.delivery.fulfillment.TransferAuthority;
import org.example.delivery.fulfillment.TransferCustody.Approval;
import org.example.delivery.fulfillment.TransferCustody.Audit;
import org.example.delivery.fulfillment.TransferCustody.CheckedParcel;
import org.example.delivery.pickupstation.TransferHandovers.Difference;
import org.example.delivery.pickupstation.TransferHandovers.ItemView;
import org.example.delivery.pickupstation.TransferHandovers.Outcome;
import org.example.delivery.pickupstation.TransferHandovers.Phase;
import org.example.delivery.pickupstation.TransferHandovers.Prepared;
import org.example.delivery.pickupstation.TransferHandovers.Summary;
import org.example.delivery.pickupstation.TransferHandovers.View;
import org.example.delivery.station.TransferRoster;
import org.example.delivery.time.BeijingTime;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.example.delivery.fulfillment.ContractedStations;

import static org.example.delivery.pickupstation.TransferHandovers.conflict;

@Repository
class TransferHandoverRecords {
    private static final String BATCH = """
            SELECT id, network_id, target_unit_id, status, version
            FROM transfer_batch WHERE id=:id AND network_id=:network
            """;
    private static final String SUMMARY = """
            SELECT b.*, t.name AS target_name FROM transfer_batch b JOIN org_unit t ON t.id=b.target_unit_id
            """;
    private static final RowMapper<Batch> BATCH_ROW = (row, index) -> new Batch(row.getLong("id"),
            row.getLong("network_id"), row.getLong("target_unit_id"),
            row.getString("status"), row.getLong("version"));
    private static final RowMapper<Summary> SUMMARY_ROW = (row, index) -> new Summary(row.getString("id"),
            row.getString("batch_no"), row.getString("target_unit_id"), row.getString("target_name"),
            row.getString("status"), row.getString("version"),
            BeijingTime.fromDatabase(row.getObject("published_at", LocalDateTime.class)).toString());

    private final JdbcClient jdbc;
    private final TransferCustody custody;
    private final ContractedStations contractedStations;

    TransferHandoverRecords(JdbcClient jdbc, TransferCustody custody, ContractedStations contractedStations) {
        this.jdbc = jdbc;
        this.custody = custody;
        this.contractedStations = contractedStations;
    }

    Batch batch(long network, long id) {
        return jdbc.sql(BATCH).param("id", id).param("network", network)
                .query(BATCH_ROW).optional().orElseThrow(TransferRoster::notFound);
    }

    Batch lockBatch(Batch batch) {
        return jdbc.sql(BATCH + " FOR UPDATE").param("id", batch.id()).param("network", batch.network())
                .query(BATCH_ROW).optional().orElseThrow(TransferRoster::notFound);
    }

    List<Summary> forStaff(long network, long unit, boolean leader) {
        String scope = leader ? "b.target_unit_id" : "b.network_id";
        return jdbc.sql(SUMMARY + " WHERE b.network_id=:network AND " + scope + """
                =:unit AND b.status='PUBLISHED'
                ORDER BY b.id DESC
                """).param("network", network).param("unit", unit).query(SUMMARY_ROW).list();
    }

    Map<String, Item> expected(long batch) {
        return jdbc.sql("""
                SELECT i.id, i.parcel_id, p.waybill_no
                FROM transfer_item i JOIN parcel p ON p.id=i.parcel_id WHERE i.batch_id=:batch
                """).param("batch", batch).query((row, index) ->
                new Item(row.getLong("id"), row.getLong("parcel_id"), row.getString("waybill_no"))).list().stream()
                .collect(Collectors.toMap(Item::waybill, item -> item));
    }

    void lockParcel(Batch batch, Prepared entry, Phase phase) {
        lockParcel(batch, entry.item(), phase == Phase.LOAD
                ? ParcelStateMachine.Action.SEND_TO_STATION : ParcelStateMachine.Action.RECEIVE_AT_STATION);
    }

    void lockParcel(Batch batch, Item item, ParcelStateMachine.Action transition) {
        var parcel = jdbc.sql("""
                SELECT stage, holder_kind, holder_unit_id, holder_employee_id, holder_station_id
                FROM parcel WHERE id=:parcel AND network_id=:network FOR UPDATE
                """).param("parcel", item.parcel()).param("network", batch.network())
                .query((row, index) -> new Custody(row.getString("stage"), row.getString("holder_kind"),
                        row.getObject("holder_unit_id", Long.class), row.getObject("holder_employee_id", Long.class),
                        row.getObject("holder_station_id", Long.class)))
                .optional().orElseThrow(TransferRoster::notFound);
        ParcelStateMachine.advance(parcel.stage(), transition);
        // The network holds the parcel both before dispatch and while it is in transit to the station.
        boolean held = "NETWORK".equals(parcel.kind()) && Objects.equals(parcel.unit(), batch.network())
                && parcel.worker() == null;
        if (!held || parcel.station() != null) {
            throw conflict("运单 " + item.waybill() + " 的当前保管或状态不允许交接。");
        }
    }

    void lockAuthorization(Batch batch, Prepared entry, Phase phase) {
        lockAuthorization(batch, entry.item(), phase);
    }

    void lockAuthorization(Batch batch, Item item, Phase phase) {
        // The parcel is locked first; this exact item must own the unique live authorization.
        var authorization = jdbc.sql("""
                SELECT authorization_status, network_id, target_station_id, id
                FROM transfer_item WHERE id=:item AND active_parcel_id=:parcel FOR UPDATE
                """).param("item",item.id()).param("parcel", item.parcel()).query((row, index) -> new Authorization(
                row.getString("authorization_status"), row.getLong("network_id"),
                row.getLong("target_station_id"), row.getLong("id")))
                .optional().orElseThrow(() -> conflict("运单缺少有效分拨授权。"));
        if (!(phase == Phase.LOAD ? "ACTIVE" : "USED").equals(authorization.status())
                || authorization.unit() != batch.network()
                || authorization.target() != batch.target() || authorization.item() != item.id()) {
            throw conflict("运单 " + item.waybill() + " 的分拨授权已变化。");
        }
    }

    long agreedStation(long parcel) {
        return contractedStations.station(parcel)
                .orElseThrow(() -> conflict("当前投递约定未确认在目标驿站自取。"));
    }

    Approval approval(Batch batch, long parcel) {
        return jdbc.sql("""
                SELECT e.id, a.id AS action_id, JSON_UNQUOTE(JSON_EXTRACT(a.details, '$.evidenceRef')) AS evidence
                FROM parcel_exception e JOIN exception_action a ON a.exception_id=e.id
                  AND a.action_type='RECIPIENT_APPROVED_CONTINUE'
                WHERE e.network_id=:network AND e.parcel_id=:parcel AND e.kind='DAMAGED'
                  AND e.status='APPROVED_CONTINUE' AND a.actor_id IS NOT NULL
                  AND JSON_UNQUOTE(JSON_EXTRACT(a.details, '$.damageScope'))='OUTER_PACKAGING'
                  AND JSON_TYPE(JSON_EXTRACT(a.details, '$.evidenceRef'))='STRING'
                  AND TRIM(JSON_UNQUOTE(JSON_EXTRACT(a.details, '$.evidenceRef')))<>''
                ORDER BY a.acted_at DESC, a.id DESC LIMIT 1 FOR SHARE
                """).param("network", batch.network()).param("parcel", parcel)
                .query((row, index) -> new Approval(row.getLong("id"), row.getLong("action_id"), row.getString("evidence")))
                .optional()
                .orElse(null);
    }

    void requireItemReady(Batch batch, Prepared entry, Phase phase) {
        var item = jdbc.sql("""
                SELECT i.sent_event_id, i.received_event_id, i.returned_event_id,
                       JSON_UNQUOTE(JSON_EXTRACT(e.details, '$.approvalActionId')) AS approval_action_id
                FROM transfer_item i LEFT JOIN parcel_event e ON e.id=i.sent_event_id WHERE i.id=:item
                """).param("item", entry.item().id()).query((row, index) -> new Progress(
                row.getObject("sent_event_id", Long.class), row.getObject("received_event_id", Long.class),
                row.getObject("returned_event_id", Long.class), row.getString("approval_action_id"))).single();
        long parcel = entry.item().parcel();
        if (phase == Phase.LOAD) {
            // Quarantine review may lock its row before locking the parcel.
            boolean quarantined = jdbc.sql("SELECT id FROM inbound_quarantine WHERE active_parcel_id=:parcel")
                    .param("parcel", parcel).query(Long.class).optional().isPresent();
            if (quarantined || item.sent() != null) {
                throw conflict("运单 " + entry.item().waybill() + " 仍在隔离待核或已实发。");
            }
            return;
        }
        if (item.sent() == null || item.received() != null || item.returned() != null || jdbc.sql("""
                SELECT id FROM transfer_check WHERE batch_id=:batch
                    AND (item_id=:item OR observed_waybill_no=:waybill) LIMIT 1
                """).param("batch", batch.id()).param("item", entry.item().id()).param("waybill", entry.item().waybill())
                .query(Long.class).optional().isPresent()) {
            throw conflict("运单 " + entry.item().waybill() + " 未实发或已有核对结果。");
        }
        var line = entry.line();
        if (line.outcome() == Outcome.RECEIVE && (item.approval() != null || entry.approval() != null)) {
            throw conflict("已登记破损的运单需按既有凭证逐票核对。");
        }
        if (line.outcome() == Outcome.RECEIVE_APPROVED && (entry.approval() == null
                || !Objects.equals(line.approvalId(), entry.approval().id())
                || !Objects.equals(item.approval(), Long.toString(entry.approval().actionId())))) {
            throw conflict("找不到该件在装车时记录且当前有效的继续配送批准。");
        }
    }

    void requireNewWrong(Batch batch, String waybill) {
        if (jdbc.sql("""
                SELECT id FROM transfer_check
                WHERE batch_id=:batch AND observed_waybill_no=:waybill LIMIT 1
                """).param("batch", batch.id()).param("waybill", waybill)
                .query(Long.class).optional().isPresent()) {
            throw conflict("该现场错件已登记。");
        }
    }

    void send(Action action, Prepared entry) {
        long event = custody.send(audit(action), checked(entry));
        TransferAuthority.requireOne(jdbc.sql("""
                UPDATE transfer_item SET sent_event_id=:event,authorization_status='USED',
                    authorization_version=authorization_version+1
                WHERE id=:item AND authorization_status='ACTIVE' AND sent_event_id IS NULL
                """).param("event",event).param("item",entry.item().id()).update());
    }

    void receive(Action action, Prepared entry) {
        long event = custody.receive(audit(action), checked(entry), entry.station());
        TransferAuthority.requireOne(jdbc.sql("""
                UPDATE transfer_item SET received_event_id=:event WHERE id=:item
                  AND authorization_status='USED' AND received_event_id IS NULL AND returned_event_id IS NULL
                """).param("event",event).param("item",entry.item().id()).update());
    }

    void difference(Action action, Prepared entry) {
        var batch = action.batch();
        Long item = entry.item() == null ? null : entry.item().id();
        Long parcel = entry.item() == null ? null : entry.item().parcel();
        Long handover = item == null ? null : jdbc.sql("SELECT sent_event_id FROM transfer_item WHERE id=:item")
                .param("item", item).query(Long.class).single();
        String type = entry.line().outcome().name();
        long exception = custody.reject(audit(action), parcel, handover, type,
                entry.line().observedWaybillNo(), entry.line().evidence());
        jdbc.sql("""
                INSERT INTO transfer_check (batch_id,item_id,parcel_id,observed_waybill_no,difference_type,exception_id,
                    operation_receipt_id,checked_by,checked_at)
                VALUES (:batch,:item,:parcel,:waybill,:type,:exception,:operation,:actor,:now)
                """).param("batch", batch.id()).param("item", item).param("parcel", parcel)
                .param("waybill", entry.line().observedWaybillNo()).param("type", type).param("exception", exception)
                .param("operation", action.operation()).param("actor", action.actor())
                .param("now", action.now()).update();
    }

    private static Audit audit(Action action) {
        var batch = action.batch();
        return new Audit(batch.id(), batch.network(), action.actor(), action.unit(), action.operation(), action.now());
    }

    private static CheckedParcel checked(Prepared entry) {
        return new CheckedParcel(entry.item().parcel(), entry.item().id(), entry.line().evidence(), entry.approval());
    }

    Batch advance(Batch batch) {
        jdbc.sql("""
                UPDATE transfer_batch SET version=version+1,
                    status=CASE
                        WHEN EXISTS (SELECT 1 FROM transfer_item i WHERE i.batch_id=:batch AND
                            (i.sent_event_id IS NULL OR (i.received_event_id IS NULL AND i.returned_event_id IS NULL AND
                                NOT EXISTS (SELECT 1 FROM transfer_check c WHERE c.item_id=i.id)))) THEN status
                        WHEN NOT EXISTS (SELECT 1 FROM transfer_check c WHERE c.batch_id=:batch) THEN 'RECEIVED'
                        WHEN EXISTS (SELECT 1 FROM transfer_check c WHERE c.batch_id=:batch
                            AND c.difference_type IN ('DAMAGED','WRONG') AND NOT EXISTS (
                                SELECT 1 FROM exception_action a WHERE a.exception_id=c.exception_id
                                  AND a.action_type='TRANSFER_RETURN_RECEIVED')) THEN status
                        ELSE 'CLOSED' END
                WHERE id=:batch
                """).param("batch", batch.id()).update();
        return batch(batch.network(), batch.id());
    }

    View view(Batch batch) {
        var summary = jdbc.sql(SUMMARY + " WHERE b.id=:batch").param("batch", batch.id()).query(SUMMARY_ROW).single();
        var items = jdbc.sql("""
                SELECT i.id,p.waybill_no,i.sent_event_id,i.received_event_id,i.returned_event_id,
                       JSON_UNQUOTE(JSON_EXTRACT(e.details,'$.approvalId')) AS approval_id,
                       JSON_UNQUOTE(JSON_EXTRACT(e.details,'$.priorEvidence')) AS prior_evidence,
                       CASE WHEN i.returned_event_id IS NOT NULL THEN 'RETURNED'
                            WHEN i.received_event_id IS NOT NULL THEN 'RECEIVED'
                            WHEN EXISTS (SELECT 1 FROM transfer_check c WHERE c.batch_id=i.batch_id AND c.item_id=i.id)
                                 THEN 'REJECTED'
                            WHEN i.sent_event_id IS NOT NULL THEN 'SENT' ELSE 'PENDING_SEND' END AS progress
                FROM transfer_item i JOIN parcel p ON p.id=i.parcel_id
                LEFT JOIN parcel_event e ON e.id=i.sent_event_id WHERE i.batch_id=:batch ORDER BY i.parcel_id
                """).param("batch", batch.id()).query((row, index) -> new ItemView(row.getString("id"),
                row.getString("waybill_no"), row.getString("progress"), row.getString("sent_event_id"),
                row.getString("received_event_id"), row.getString("returned_event_id"), row.getString("approval_id") != null,
                row.getString("approval_id"), row.getString("prior_evidence"))).list();
        List<Difference> differences = jdbc.sql("""
                SELECT c.*,p.waybill_no,
                    CASE WHEN c.difference_type='MISSING' THEN 'MISSING'
                         WHEN EXISTS (SELECT 1 FROM exception_action a WHERE a.exception_id=c.exception_id
                             AND a.action_type='TRANSFER_RETURN_RECEIVED') THEN 'RETURNED'
                         ELSE 'PENDING_RETURN' END AS return_status,
                    (SELECT a.reason FROM exception_action a WHERE a.exception_id=c.exception_id
                    AND a.action_type='STATION_ARRIVAL_REJECTED' ORDER BY a.acted_at, a.id LIMIT 1) AS evidence
                FROM transfer_check c LEFT JOIN parcel p ON p.id=c.parcel_id
                WHERE c.batch_id=:batch ORDER BY c.id
                """).param("batch", batch.id()).query((row, index) -> new Difference(row.getString("id"),
                row.getString("item_id"), row.getString("waybill_no"), row.getString("observed_waybill_no"),
                row.getString("difference_type"), row.getString("exception_id"), row.getString("evidence"),
                row.getString("checked_by"),
                BeijingTime.fromDatabase(row.getObject("checked_at", LocalDateTime.class)).toString(),
                row.getString("return_status"))).list();
        return new View(summary, items, differences);
    }

    record Batch(long id, long network, long target, String status, long version) {}
    record Item(long id, long parcel, String waybill) {}
    record Action(Batch batch, long actor, long unit, long operation, LocalDateTime now) {}
    private record Custody(String stage, String kind, Long unit, Long worker, Long station) {}
    private record Authorization(String status, long unit, long target, long item) {}
    private record Progress(Long sent, Long received, Long returned, String approval) {}
}