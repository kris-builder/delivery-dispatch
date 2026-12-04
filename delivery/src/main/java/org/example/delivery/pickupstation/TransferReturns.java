package org.example.delivery.pickupstation;

import java.time.LocalDateTime;
import java.util.Objects;

import org.example.delivery.fulfillment.ParcelStateMachine;
import org.example.delivery.fulfillment.TransferCustody;
import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.operation.OperationReceipts;
import org.example.delivery.station.TransferRoster;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.example.delivery.pickupstation.TransferHandovers.conflict;

@Service
class TransferReturns {
    private static final String CARRY = "TRANSFER_RETURN_CARRIED";
    private static final String RECEIVE = "TRANSFER_RETURN_RECEIVED";

    private final TransferHandoverRecords records;
    private final TransferRoster roster;
    private final TransferCustody custody;
    private final OperationReceipts operations;
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    TransferReturns(TransferHandoverRecords records, TransferRoster roster, TransferCustody custody,
                    OperationReceipts operations, JdbcClient jdbc, ObjectMapper json) {
        this.records = records;
        this.roster = roster;
        this.custody = custody;
        this.operations = operations;
        this.jdbc = jdbc;
        this.json = json;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TransferHandovers.View record(EmployeePrincipal actor, long batchId, Input input, String key,
                                          boolean driver) {
        if (!(driver ? "NETWORK_TRANSFER_DRIVER" : "NETWORK_OPERATOR").equals(actor.role())) {
            throw new ApiProblems.Failure(HttpStatus.FORBIDDEN, "FORBIDDEN", "当前岗位无权确认该回交。");
        }
        var batch = records.batch(actor.networkId(), batchId);
        requireScope(actor, batch, driver);
        long version = TransferRoster.number(input.expectedVersion(), true);
        long differenceId = TransferRoster.number(input.differenceId(), false);
        String waybill = TransferHandovers.waybill(input.waybillNo());
        String evidence = TransferHandovers.text(input.evidence(), 500);
        if (waybill == null || evidence == null) throw TransferHandovers.invalid();
        String command = driver ? CARRY : RECEIVE;
        var request = new Request(batchId, version, differenceId, waybill, evidence);
        OperationReceipts.requireOperationKey(key);
        var operation = operations.reserveOperation(actor.accountId(), command, key,
                OperationReceipts.hash(json.writeValueAsBytes(request)));
        if (operation.result() != null) {
            if (driver) roster.requireDriver(batch.network(), batch.driver());
            requireScope(actor, records.lockBatch(batch), driver);
            return json.readValue(operation.result(), TransferHandovers.View.class);
        }

        var difference = difference(batchId, differenceId);
        boolean damaged = "DAMAGED".equals(difference.type());
        if (!damaged && !"WRONG".equals(difference.type())) {
            throw conflict("缺件须由网点查找，不能确认实物回交。");
        }
        // A wrong scan identifies the observed item, never the expected item reported absent.
        var item = records.expected(batchId).get(waybill);
        if (damaged ? item == null || !Objects.equals(item.id(), difference.item())
                : !waybill.equals(difference.observed())) {
            throw conflict("扫码运单与现场差异不一致。");
        }
        if (item != null) {
            records.lockParcel(batch, item, ParcelStateMachine.Action.RECEIVE_TRANSFER_RETURN);
            records.lockAuthorization(batch, item, TransferHandovers.Phase.ARRIVAL);
        }
        jdbc.sql("SELECT id FROM parcel_exception WHERE id=:exception FOR UPDATE")
                .param("exception", difference.exception()).query(Long.class).single();
        if (driver) {
            roster.requireDriver(batch.network(), batch.driver());
        } else {
            // A former driver may still hand back cargo already in their custody.
            jdbc.sql("SELECT id FROM worker_profile WHERE id=:driver FOR SHARE")
                    .param("driver", batch.driver()).query(Long.class).single();
        }
        var current = records.lockBatch(batch);
        requireScope(actor, current, driver);
        if (!batch.equals(current) || current.version() != version || !"PUBLISHED".equals(current.status())) {
            throw conflict("批次已变化，请重新读取并核对。");
        }
        if (item != null && !damaged) {
            requireReturnableObservedItem(item.id());
        }
        boolean carried = hasAction(difference.exception(), CARRY);
        if (driver == carried || hasAction(difference.exception(), RECEIVE)) {
            throw conflict(driver ? "司机已登记带回凭证。" : "请先确认司机带回，或核对网点是否已收回。");
        }

        LocalDateTime now = BeijingTime.now();
        var details = json.createObjectNode().put("waybillNo", waybill)
                .put("operationReceiptId", Long.toString(operation.id()));
        Long event = null;
        if (item != null) {
            if (driver) {
                event = custody.recordCarry(actor, item.parcel(), operation.id(), now, details);
            } else {
                event = custody.returnToNetwork(actor, batch.driver(), item.parcel(), operation.id(), now, details,
                        difference.type());
                jdbc.sql("UPDATE transfer_item SET returned_event_id=:event WHERE id=:item")
                        .param("event", event).param("item", item.id()).update();
            }
        }
        jdbc.sql("""
                INSERT INTO exception_action (exception_id,event_id,action_type,actor_id,acted_at,reason,details)
                VALUES (:exception,:event,:command,:actor,:now,:evidence,:details)
                """).param("exception", difference.exception()).param("event", event).param("command", command)
                .param("actor", actor.accountId()).param("now", now).param("evidence", evidence)
                .param("details", json.writeValueAsString(details)).update();
        if (!driver && damaged) {
            jdbc.sql("""
                    UPDATE parcel_exception SET last_handover_event_id=:event, version=version+1
                    WHERE id=:exception
                    """).param("event", event).param("exception", difference.exception()).update();
        }
        var result = records.view(records.advance(batch));
        operations.completeOperation(operation.id(), result, now);
        return result;
    }

    private Difference difference(long batch, long id) {
        return jdbc.sql("""
                SELECT item_id, observed_waybill_no, difference_type, exception_id
                FROM transfer_check WHERE batch_id=:batch AND id=:id
                """).param("batch", batch).param("id", id).query((row, index) -> new Difference(
                row.getObject("item_id", Long.class), row.getString("observed_waybill_no"),
                row.getString("difference_type"), row.getLong("exception_id"))).optional()
                .orElseThrow(TransferRoster::notFound);
    }

    private void requireReturnableObservedItem(long item) {
        boolean eligible = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM transfer_item i WHERE i.id=:item AND i.sent_event_id IS NOT NULL
                    AND i.received_event_id IS NULL AND i.returned_event_id IS NULL
                    AND NOT EXISTS (SELECT 1 FROM transfer_check c WHERE c.item_id=i.id))
                """).param("item", item).query(Boolean.class).single();
        if (!eligible) throw conflict("现场错件已有其他交接结果，请由网点核查。");
    }

    private boolean hasAction(long exception, String command) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM exception_action WHERE exception_id=:exception AND action_type=:command)
                """).param("exception", exception).param("command", command).query(Boolean.class).single();
    }

    private static void requireScope(EmployeePrincipal actor, TransferHandoverRecords.Batch batch, boolean driver) {
        if (actor.unitId() != batch.network() || (driver && !Objects.equals(actor.workerId(), batch.driver()))) {
            throw TransferRoster.notFound();
        }
    }

    record Input(String expectedVersion, String differenceId, JsonNode waybillNo, String evidence) {}
    private record Request(long batch, long version, long difference, String waybill, String evidence) {}
    private record Difference(Long item, String observed, String type, long exception) {}
}
