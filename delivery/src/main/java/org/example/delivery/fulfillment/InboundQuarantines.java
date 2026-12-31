package org.example.delivery.fulfillment;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;

import org.example.delivery.fulfillment.InboundReceipts.LockedParcel;
import org.example.delivery.fulfillment.ParcelStateMachine.Action;
import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.operation.OperationReceipts;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
class InboundQuarantines {
    private static final String COMMAND = "INBOUND_QUARANTINE";

    static final String REPORT_ROWS = """
            SELECT c.quarantine_id AS id, c.inbound_batch_id AS batch_id,
                   c.reported_waybill_no AS waybill_no, c.temp_no AS temporary_no, c.kind, c.status,
                   c.report_note AS note, c.evidence_ref, c.reporter_employee_id AS reported_by, c.reported_at
            FROM issue_case c WHERE c.category='INBOUND'
            """;
    static final RowMapper<Quarantine> MAPPER = (row, index) -> new Quarantine(row.getString("id"), row.getString("batch_id"),
            row.getString("waybill_no"), row.getString("temporary_no"), Kind.valueOf(row.getString("kind")),
            row.getString("status"), row.getString("note"), row.getString("evidence_ref"), row.getString("reported_by"),
            BeijingTime.fromDatabase(row.getObject("reported_at", LocalDateTime.class)));

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final InboundBatches batches;
    private final InboundReceipts receipts;
    private final OperationReceipts operations;

    InboundQuarantines(JdbcClient jdbc, ObjectMapper json, InboundBatches batches, InboundReceipts receipts,
                       OperationReceipts operations) {
        this.jdbc = jdbc;
        this.json = json;
        this.batches = batches;
        this.receipts = receipts;
        this.operations = operations;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Quarantine register(EmployeePrincipal employee, long batch, Input input, String key) {
        InboundReceipts.requireOperator(employee);
        OperationReceipts.requireOperationKey(key);
        batches.requireBatch(employee.unitId(), batch);
        var report = validate(input);
        byte[] hash = OperationReceipts.hash(json.writeValueAsBytes(new Request(batch, report)));
        var operation = operations.reserveOperation(employee.accountId(), COMMAND, key, hash);
        if (operation.result() != null) {
            return json.readValue(operation.result(), Quarantine.class);
        }
        var now = BeijingTime.now();
        Quarantine result = report.kind() == Kind.MISSING_LABEL
                ? insert(employee, batch, report, null, null, "IN-" + operation.id(), operation.id(), now)
                : registerKnown(employee, batch, report, null, null, operation.id(), now);
        operations.completeOperation(operation.id(), result, now);
        return result;
    }

    Quarantine registerFromScan(EmployeePrincipal employee, long batch, String waybill, LockedParcel parcel,
                                String inputBrand, long operation, LocalDateTime now) {
        return registerKnown(employee, batch, new Report(Kind.UNLISTED, waybill, "", null), parcel, inputBrand, operation, now);
    }

    private Quarantine registerKnown(EmployeePrincipal employee, long batch, Report report, LockedParcel locked,
                                    String inputBrand, long operation, LocalDateTime now) {
        long unit = employee.unitId();
        if (locked == null && report.kind() == Kind.UNLISTED) {
            // Use the same network/waybill row as import and receipt so the three writers serialize.
            jdbc.sql("""
                    INSERT INTO parcel (network_id, waybill_no, brand_code, created_at, updated_at)
                    VALUES (:unit, :waybill, :brand, :now, :now)
                    ON DUPLICATE KEY UPDATE id = parcel.id
                    """).param("unit", unit).param("waybill", report.waybill())
                    .param("brand", inputBrand != null ? inputBrand : WaybillBrand.infer(report.waybill())).param("now", now).update();
        }
        var parcel = locked != null ? locked : receipts.lockParcel(unit, report.waybill()).orElseThrow(() ->
                new ApiProblems.Failure(HttpStatus.CONFLICT, "WAYBILL_NOT_EXPECTED", "请先核对该运单的应到批次。"));
        String brand = WaybillBrand.merge(parcel.brandCode(), inputBrand);
        var existing = jdbc.sql(REPORT_ROWS + " AND c.network_id=:unit AND c.active_quarantine_parcel_id=:parcel")
                .param("unit", unit).param("parcel", parcel.id()).query(MAPPER).optional();
        if (existing.isPresent()) {
            if (existing.get().kind() != report.kind()) {
                throw new ApiProblems.Failure(HttpStatus.CONFLICT, "WAYBILL_QUARANTINED", "此件已隔离待核。");
            }
            return existing.get();
        }
        var existingReceipt = receipts.activeReceipt(parcel.id());
        if (existingReceipt.isPresent()) {
            String status = existingReceipt.get().status();
            String detail = "RETURNED_UPSTREAM".equals(status) || "DAMAGED_CLOSED".equals(status)
                    ? "此件的隔离记录已结案，请查看原处置结果。"
                    : "此件已有实收，请核对现场记录。";
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "WAYBILL_ALREADY_RECEIVED", detail);
        }

        if (report.kind() == Kind.DAMAGED) {
            var receipt = receipts.createReceipt(employee, batch, parcel, report.waybill(), operation, now,
                    Action.QUARANTINE, employee.accountId());
            return insert(employee, batch, report, parcel.id(), Long.parseLong(receipt.receiptId()), null, operation, now);
        }

        boolean expectedInSelected = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM inbound_expected WHERE batch_id = :batch AND parcel_id = :parcel)
                """).param("batch", batch).param("parcel", parcel.id()).query(Boolean.class).single();
        if (expectedInSelected) {
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "WAYBILL_ALREADY_EXPECTED", "此件在所选批次清单中，请按到货情况办理实收。");
        }
        if (receipts.isExpected(parcel.id())) {
            throw InboundReceipts.batchMismatch();
        }
        String nextStage = ParcelStateMachine.advance(parcel.stage(), Action.QUARANTINE);
        jdbc.sql("""
                UPDATE parcel SET stage = :stage, holder_kind = 'NETWORK', holder_unit_id = :unit,
                                  brand_code = :brand,
                                  version = version + 1, updated_at = :now
                WHERE id = :parcel
                """).param("stage", nextStage).param("unit", unit).param("brand", brand)
                .param("now", now).param("parcel", parcel.id()).update();
        return insert(employee, batch, report, parcel.id(), null, null, operation, now);
    }

    private Quarantine insert(EmployeePrincipal employee, long batch, Report report, Long parcel, Long receipt,
                              String temporaryNo, long operation, LocalDateTime now) {
        long network = employee.unitId();
        var inserted = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO issue_case (network_id, category, kind, status, reported_parcel_id, temp_no, reported_waybill_no,
                    inbound_batch_id, initial_receipt_id, discovered_phase, discovered_unit_id, discovered_at,
                    reporter_employee_id, reported_at, report_operation_id, report_note, evidence_ref,
                    linked_parcel_id, handling_unit_id)
                VALUES (:network,'INBOUND',:kind,'UPSTREAM_REVIEW',:parcel,:temporary,:waybill,:batch,:receipt,
                    'INBOUND',:network,:now,:employee,:now,:operation,:note,:evidence,:parcel,:network)
                """).param("network", network).param("batch", batch).param("parcel", parcel).param("receipt", receipt)
                .param("waybill", report.waybill()).param("temporary", temporaryNo).param("kind", report.kind().name())
                .param("note", report.note()).param("evidence", report.evidenceRef())
                .param("employee", employee.accountId()).param("now", now).param("operation", operation).update(inserted, "id");
        long issueId = inserted.getKey().longValue();
        // V54 reserves the new ID range above both old wire namespaces. Persist the alias in this transaction.
        int updated = jdbc.sql("""
                UPDATE issue_case SET quarantine_id=:issue WHERE id=:issue AND network_id=:network AND category='INBOUND'
                """).param("issue", issueId).param("network", network).update();
        if (updated != 1) throw new IllegalStateException("Failed to persist the inbound report alias");
        return jdbc.sql(REPORT_ROWS + " AND c.network_id=:network AND c.quarantine_id=:alias")
                .param("network", network).param("alias", issueId).query(MAPPER).single();
    }

    private static Report validate(Input input) {
        if (input.kind() == null) throw InboundBatches.invalid("请选择隔离类型。");
        String waybill = null;
        if (input.kind() == Kind.MISSING_LABEL) {
            if (input.waybillNo() != null && !input.waybillNo().isNull()) {
                throw InboundBatches.invalid("无法辨认面单时，请用临时编号登记。");
            }
        } else {
            waybill = InboundBatches.requiredText(input.waybillNo(), 64, "运单号");
        }
        if (input.kind() == Kind.UNLISTED && !Boolean.TRUE.equals(input.physicalConfirmed())) {
            throw InboundBatches.invalid("请确认清单外实物确实在场。");
        }
        String note = input.note();
        if (note == null || note.isBlank()) {
            if (input.kind() != Kind.UNLISTED) throw InboundBatches.invalid("请填写现场说明。");
            note = "";
        } else {
            note = InboundBatches.requiredText(note, 500, "现场说明");
        }
        String evidence = input.evidenceRef() == null || input.evidenceRef().isBlank() ? null
                : InboundBatches.requiredText(input.evidenceRef(), 255, "凭证编号");
        return new Report(input.kind(), waybill, note, evidence);
    }

    enum Kind { DAMAGED, MISSING_LABEL, UNLISTED }
    record Input(Kind kind, JsonNode waybillNo, String note, String evidenceRef, Boolean physicalConfirmed) {}
    private record Report(Kind kind, String waybill, String note, String evidenceRef) {}
    private record Request(long batch, Report report) {}
    record Quarantine(String id, String batchId, String waybillNo, String temporaryNo, Kind kind, String status,
                      String note, String evidenceRef, String reportedBy, OffsetDateTime reportedAt) {}
}
