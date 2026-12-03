package org.example.delivery.pickupstation;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

import org.example.delivery.fulfillment.TransferCustody.Approval;
import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.operation.OperationReceipts;
import org.example.delivery.station.TransferRoster;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
class TransferHandovers {
    private final TransferHandoverRecords records;
    private final TransferRoster roster;
    private final OperationReceipts operations;
    private final ObjectMapper json;

    TransferHandovers(TransferHandoverRecords records, TransferRoster roster, OperationReceipts operations,
                      ObjectMapper json) {
        this.records = records;
        this.roster = roster;
        this.operations = operations;
        this.json = json;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Workbench workbench(EmployeePrincipal employee) {
        requireDriver(employee);
        return new Workbench(records.assigned(employee.networkId(), employee.workerId()));
    }

    @Transactional(readOnly = true)
    public Workbench staffWorkbench(EmployeePrincipal employee) {
        boolean leader = "PICKUP_STATION_LEADER".equals(employee.role());
        if (!leader && !"NETWORK_OPERATOR".equals(employee.role())
                && !"NETWORK_DISPATCHER".equals(employee.role())) {
            throw forbidden();
        }
        return new Workbench(records.forStaff(employee.networkId(), employee.unitId(), leader));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public View detail(EmployeePrincipal employee, long id, boolean driver) {
        if (driver) {
            requireDriver(employee);
        } else if (!"PICKUP_STATION_LEADER".equals(employee.role())
                && !"NETWORK_OPERATOR".equals(employee.role()) && !"NETWORK_DISPATCHER".equals(employee.role())) {
            throw forbidden();
        }
        var scope = driver ? Scope.DRIVER : "PICKUP_STATION_LEADER".equals(employee.role()) ? Scope.LEADER : Scope.NETWORK;
        var batch = scopedBatch(employee, id, scope);
        if (driver) {
            records.requireActiveDriver(batch);
        }
        return records.view(batch);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Confirmation confirm(EmployeePrincipal employee, long id, Input input, String key, Phase phase) {
        requireDriver(employee);
        OperationReceipts.requireOperationKey(key);
        var batch = scopedBatch(employee, id, Scope.DRIVER);
        var request = parse(id, input, phase);
        if (input.confirmationId() != null) throw invalid();
        var operation = operations.reserveOperation(employee.accountId(), phase.confirmCommand, key, driverHash(batch, request));
        if (operation.result() != null) {
            roster.requireDriver(batch.network(), batch.driver());
            checkScope(employee, records.lockBatch(batch), Scope.DRIVER);
            return json.readValue(operation.result(), Confirmation.class);
        }
        prepare(batch, request, phase);
        var now = BeijingTime.now();
        var result = new Confirmation(Long.toString(operation.id()), BeijingTime.fromDatabase(now).toString());
        operations.completeOperation(operation.id(), result, now);
        return result;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public View commit(EmployeePrincipal employee, long id, Input input, String key, Phase phase) {
        Scope scope = phase == Phase.LOAD ? Scope.NETWORK : Scope.LEADER;
        String requiredRole = phase == Phase.LOAD ? "NETWORK_OPERATOR" : "PICKUP_STATION_LEADER";
        if (!requiredRole.equals(employee.role())) throw forbidden();
        OperationReceipts.requireOperationKey(key);
        var batch = scopedBatch(employee, id, scope);
        var request = parse(id, input, phase);
        long confirmation = TransferRoster.number(input.confirmationId(), false);
        var operation = operations.reserveOperation(employee.accountId(), phase.commitCommand, key,
                hash(new CommitRequest(request, confirmation)));
        if (operation.result() != null) {
            var current = records.lockBatch(batch);
            checkScope(employee, current, scope);
            records.driverProof(current, confirmation, phase.confirmCommand, driverHash(current, request));
            return json.readValue(operation.result(), View.class);
        }

        var prepared = prepare(batch, request, phase);
        var proof = records.driverProof(batch, confirmation, phase.confirmCommand, driverHash(batch, request));
        var now = BeijingTime.now();
        var action = new TransferHandoverRecords.Action(batch, employee.accountId(), employee.unitId(),
                operation.id(), confirmation, proof, now);
        for (var entry : prepared) {
            switch (entry.line().outcome()) {
                case SEND -> records.send(action, entry);
                case RECEIVE, RECEIVE_APPROVED -> records.receive(action, entry);
                case WRONG, DAMAGED, MISSING -> records.difference(action, entry);
            }
        }
        var result = records.view(records.advance(batch));
        operations.completeOperation(operation.id(), result, now);
        return result;
    }

    private List<Prepared> prepare(TransferHandoverRecords.Batch batch, Request request, Phase phase) {
        if (batch.version() != request.version() || !"PUBLISHED".equals(batch.status())) {
            throw conflict("批次已变化，请重新读取并核对。");
        }
        var expected = records.expected(batch.id());
        var selected = new ArrayList<Prepared>();
        for (var line : request.items()) {
            var item = expected.get(line.waybillNo());
            if (item == null && line.waybillNo() != null) {
                throw conflict("运单不在本批次清单，请核对分拨授权。");
            }
            if (line.waybillNo() == null && expected.containsKey(line.observedWaybillNo())) {
                throw conflict("扫描运单属于本批次，请按应收条目核对。");
            }
            selected.add(new Prepared(line, item, null, null));
        }

        var parcelOrder = selected.stream().filter(item -> item.item() != null)
                .sorted(Comparator.comparingLong(item -> item.item().parcel())).toList();
        for (var entry : parcelOrder) {
            records.lockParcel(batch, entry, phase);
        }
        for (var entry : parcelOrder) {
            records.lockAuthorization(batch, entry, phase);
        }
        var resolved = new HashMap<Long, Prepared>();
        for (var entry : parcelOrder) {
            long parcel = entry.item().parcel();
            Long point = null;
            if (phase == Phase.LOAD || entry.line().outcome().receives()) {
                point = records.agreedPoint(parcel);
                roster.requireStationPoint(batch.network(), batch.target(), point);
            }
            var approval = records.approval(batch, parcel);
            resolved.put(parcel, new Prepared(entry.line(), entry.item(), point, approval));
        }
        roster.requireDriver(batch.network(), batch.driver());
        // Take the batch lock after parcel, authorization and roster locks. This also serializes
        // differences that have no corresponding parcel to lock.
        if (!batch.equals(records.lockBatch(batch))) {
            throw conflict("批次或当前司机已变化，请重新核对。");
        }
        for (var entry : selected) {
            if (entry.line().outcome() == Outcome.WRONG) {
                records.requireNewWrong(batch, entry.line().observedWaybillNo());
            }
            if (entry.item() != null) {
                records.requireItemReady(batch, resolved.get(entry.item().parcel()), phase);
            }
        }
        return selected.stream().map(entry -> entry.item() == null ? entry : resolved.get(entry.item().parcel())).toList();
    }

    private TransferHandoverRecords.Batch scopedBatch(EmployeePrincipal employee, long id, Scope scope) {
        var batch = records.batch(employee.networkId(), id);
        checkScope(employee, batch, scope);
        return batch;
    }

    private static void checkScope(EmployeePrincipal employee, TransferHandoverRecords.Batch batch, Scope scope) {
        boolean allowed = switch (scope) {
            case DRIVER -> employee.unitId() == batch.network() && Objects.equals(employee.workerId(), batch.driver());
            case LEADER -> employee.unitId() == batch.target();
            case NETWORK -> employee.unitId() == batch.network();
        };
        if (!allowed) throw TransferRoster.notFound();
    }

    private static void requireDriver(EmployeePrincipal employee) {
        if (!"NETWORK_TRANSFER_DRIVER".equals(employee.role()) || employee.workerId() == null) {
            throw forbidden();
        }
    }

    private byte[] driverHash(TransferHandoverRecords.Batch batch, Request request) {
        return hash(new DriverRequest(batch.driver(), request));
    }

    private byte[] hash(Object value) {
        return OperationReceipts.hash(json.writeValueAsBytes(value));
    }

    private static Request parse(long id, Input input, Phase phase) {
        if (input.items() == null || input.items().isEmpty()) throw invalid();
        var waybills = new HashSet<String>();
        var observed = new HashSet<String>();
        var lines = new ArrayList<Line>();
        for (var selection : input.items()) {
            if (selection == null || selection.outcome() == null) throw invalid();
            var outcome = selection.outcome();
            if ((phase == Phase.LOAD) != (outcome == Outcome.SEND)) throw invalid();
            String waybill = waybill(selection.waybillNo());
            String actual = waybill(selection.observedWaybillNo());
            String evidence = text(selection.evidence(), 500);
            Long approval = selection.approvalId() == null ? null : TransferRoster.number(selection.approvalId(), false);
            if (waybill != null && !waybills.add(waybill)) throw invalid();
            if (outcome == Outcome.WRONG) {
                if (actual == null || actual.equals(waybill) || !observed.add(actual)) throw invalid();
            } else if (waybill == null || actual != null) {
                throw invalid();
            }
            if ((outcome == Outcome.RECEIVE_APPROVED) != (approval != null)
                    || (approval != null && input.items().size() != 1)
                    || (outcome != Outcome.RECEIVE && outcome != Outcome.SEND && evidence == null)) {
                throw invalid();
            }
            lines.add(new Line(outcome, waybill, actual, evidence, approval));
        }
        if (lines.stream().anyMatch(line -> line.outcome().receives() && observed.contains(line.waybillNo()))) {
            throw invalid();
        }
        lines.sort(Comparator.comparing(Line::waybillNo, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(Line::observedWaybillNo, Comparator.nullsLast(Comparator.naturalOrder())));
        return new Request(id, TransferRoster.number(input.expectedVersion(), true), lines);
    }

    static String waybill(JsonNode value) {
        if (value == null || value.isNull()) return null;
        if (!value.isTextual()) throw invalid();
        return text(value.asText(), 64);
    }

    static String text(String value, int max) {
        if (value == null) return null;
        String normalized = value.strip();
        if (normalized.isEmpty() || normalized.length() > max) throw invalid();
        return normalized;
    }

    private static ApiProblems.Failure forbidden() {
        return new ApiProblems.Failure(HttpStatus.FORBIDDEN, "FORBIDDEN", "当前岗位无权执行该交接操作。");
    }

    static ApiProblems.Failure invalid() {
        return new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请核对清单、现场凭证和批次版本。");
    }

    static ApiProblems.Failure conflict(String detail) {
        return new ApiProblems.Failure(HttpStatus.CONFLICT, "TRANSFER_HANDOVER_CONFLICT", detail);
    }

    private enum Scope { DRIVER, LEADER, NETWORK }
    enum Phase {
        LOAD("STATION_TRANSFER_DRIVER_LOAD", "STATION_TRANSFER_SEND"),
        ARRIVAL("STATION_TRANSFER_DRIVER_ARRIVAL", "STATION_TRANSFER_RECEIVE");

        final String confirmCommand;
        final String commitCommand;

        Phase(String confirmCommand, String commitCommand) {
            this.confirmCommand = confirmCommand;
            this.commitCommand = commitCommand;
        }
    }

    enum Outcome {
        SEND, RECEIVE, RECEIVE_APPROVED, DAMAGED, MISSING, WRONG;

        boolean receives() {
            return this == RECEIVE || this == RECEIVE_APPROVED;
        }
    }

    record Input(String expectedVersion, List<Selection> items, String confirmationId) {}
    record Selection(Outcome outcome, JsonNode waybillNo, JsonNode observedWaybillNo, String evidence, String approvalId) {}
    record Line(Outcome outcome, String waybillNo, String observedWaybillNo, String evidence, Long approvalId) {}
    private record Request(long batch, long version, List<Line> items) {}
    private record DriverRequest(long worker, Request request) {}
    private record CommitRequest(Request request, long confirmation) {}
    record Prepared(Line line, TransferHandoverRecords.Item item, Long point, Approval approval) {}
    record Confirmation(String confirmationId, String confirmedAt) {}
    record Workbench(List<Summary> items) {}
    record Summary(String id, String batchNo, String targetUnitId, String targetName, String driverId,
                   String status, String version, String publishedAt) {}
    record View(Summary batch, List<ItemView> items, List<Difference> differences) {}
    record ItemView(String id, String waybillNo, String status, String sentEventId, String receivedEventId,
                    String returnedEventId, boolean inPersonInspection, String approvalId, String priorEvidence) {}
    record Difference(String id, String itemId, String waybillNo, String observedWaybillNo, String type,
                      String exceptionId, String evidence, String checkedBy, String driverConfirmedAt, String checkedAt,
                      String returnStatus) {}
}
