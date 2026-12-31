package org.example.delivery.fulfillment;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.operation.OperationReceipts;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
class InboundBatches {
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    InboundBatches(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    ImportResult importManifest(EmployeePrincipal employee, Manifest manifest) {
        requireNetworkStaff(employee, true);
        String target = requiredText(manifest.targetNetworkCode(), 64, "目标网点");
        String sourceNo = requiredText(manifest.sourceBatchNo(), 64, "来源批次号");
        requireTargetNetwork(employee.unitId(), target);
        List<SourceParcel> parcels = validateParcels(manifest.parcels());
        byte[] fingerprint = OperationReceipts.hash(json.writeValueAsBytes(parcels));
        LocalDateTime now = BeijingTime.now();
        jdbc.sql("""
                INSERT INTO inbound_batch (network_id, source_system, source_batch_no, source_fingerprint, imported_by, imported_at)
                VALUES (:unit, 'SYNTHETIC', :source, :fingerprint, :employee, :now)
                ON DUPLICATE KEY UPDATE id = inbound_batch.id
                """).param("unit", employee.unitId()).param("source", sourceNo).param("fingerprint", fingerprint)
                .param("employee", employee.accountId()).param("now", now).update();
        var batch = jdbc.sql("""
                SELECT id, source_fingerprint FROM inbound_batch
                WHERE network_id = :unit AND source_system = 'SYNTHETIC' AND source_batch_no = :source
                FOR UPDATE
                """).param("unit", employee.unitId()).param("source", sourceNo)
                .query((row, index) -> new StoredManifest(row.getLong("id"), row.getBytes("source_fingerprint"))).single();
        boolean alreadyImported = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM inbound_expected WHERE batch_id = :batch)
                """).param("batch", batch.id()).query(Boolean.class).single();
        if (!Arrays.equals(fingerprint, batch.fingerprint())
                && (!alreadyImported || !matchesRetiredFingerprint(batch.fingerprint(), parcels, manifest.parcels()))) {
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "INBOUND_MANIFEST_CONFLICT",
                    "同一来源批次已有不同的应到清单，请核对上游明细。");
        }
        if (!alreadyImported) {
            for (SourceParcel parcel : parcels) {
                insertExpected(employee.unitId(), batch.id(), parcel, now);
            }
        }
        return new ImportResult(detail(employee, batch.id()), !alreadyImported);
    }

    @Transactional(readOnly = true)
    public List<BatchSummary> list(EmployeePrincipal employee) {
        requireNetworkStaff(employee, false);
        return jdbc.sql("""
                SELECT b.id, b.source_batch_no,
                       (SELECT COUNT(*) FROM inbound_expected e WHERE e.batch_id = b.id) AS expected_count,
                       (SELECT COUNT(*) FROM inbound_receipt r WHERE r.batch_id = b.id AND r.voided_at IS NULL) AS received_count
                FROM inbound_batch b WHERE b.network_id = :unit ORDER BY b.id DESC
                """).param("unit", employee.unitId())
                .query((row, index) -> new BatchSummary(row.getString("id"), row.getString("source_batch_no"),
                        row.getLong("expected_count"), row.getLong("received_count"))).list();
    }

    /** 扫码入库免选批次：按网点与运单号在数据库定位应到批次，避免前端逐批拉取应到清单。 */
    @Transactional(readOnly = true)
    public Optional<BatchSummary> locateExpected(EmployeePrincipal employee, String waybillNo) {
        requireNetworkStaff(employee, false);
        String waybill = requiredText(waybillNo, 64, "运单号");
        return jdbc.sql("""
                SELECT b.id, b.source_batch_no,
                       (SELECT COUNT(*) FROM inbound_expected e WHERE e.batch_id = b.id) AS expected_count,
                       (SELECT COUNT(*) FROM inbound_receipt r WHERE r.batch_id = b.id AND r.voided_at IS NULL) AS received_count
                FROM inbound_expected e
                JOIN parcel p ON p.id = e.parcel_id
                JOIN inbound_batch b ON b.id = e.batch_id
                WHERE p.network_id = :unit AND p.waybill_no = :waybill AND b.network_id = :unit
                ORDER BY b.id DESC LIMIT 1
                """).param("unit", employee.unitId()).param("waybill", waybill)
                .query((row, index) -> new BatchSummary(row.getString("id"), row.getString("source_batch_no"),
                        row.getLong("expected_count"), row.getLong("received_count"))).optional();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public BatchDetail detail(EmployeePrincipal employee, long batchId) {
        requireNetworkStaff(employee, false);
        String source = requireBatch(employee.unitId(), batchId);
        var lines = jdbc.sql("""
                SELECT p.waybill_no, e.street, e.community,
                    CASE WHEN r.id IS NULL THEN 'EXPECTED'
                         WHEN p.stage='IN_STATION' AND p.address_area_id IS NULL THEN 'PENDING_AREA'
                         WHEN eligible.parcel_id IS NOT NULL THEN 'READY'
                         WHEN p.stage='IN_STATION' AND assigned_area.fulfillment_mode='DIRECT'
                              AND task.id IS NULL THEN 'PENDING_DELIVERY_TASK'
                         ELSE p.stage END AS progress
                FROM inbound_expected e JOIN parcel p ON p.id = e.parcel_id
                LEFT JOIN inbound_receipt r ON r.active_parcel_id=p.id AND r.batch_id=e.batch_id
                LEFT JOIN delivery_area assigned_area ON assigned_area.id=p.address_area_id
                    AND assigned_area.network_id=p.network_id AND assigned_area.active
                LEFT JOIN delivery_agreement task ON task.active_parcel_id=p.id
                LEFT JOIN (SELECT p.id AS parcel_id
                """ + CourierPickups.ELIGIBLE_PICKUP_BASE + """
                ) eligible ON eligible.parcel_id=p.id
                WHERE e.batch_id = :batch AND p.network_id=:unit ORDER BY p.waybill_no
                """).param("businessDay", BeijingTime.today()).param("batch", batchId).param("unit", employee.unitId())
                .query((row, index) -> new ExpectedLine(row.getString("waybill_no"),
                row.getString("street"), row.getString("community"), row.getString("progress"))).list();
        var counts = jdbc.sql("""
                SELECT COUNT(*) AS received_count, COUNT(p.address_area_id) AS assigned_count,
                       COUNT(CASE WHEN p.stage = 'IN_STATION' AND p.address_area_id IS NULL
                                  AND p.pending_area_reason IS NOT NULL THEN 1 END) AS pending_count,
                       COUNT(sc.receipt_id) AS sort_credit_count
                FROM inbound_receipt r JOIN parcel p ON p.id = r.parcel_id
                LEFT JOIN sort_credit sc ON sc.receipt_id = r.id AND sc.void_event_id IS NULL
                WHERE r.batch_id = :batch AND r.voided_at IS NULL
                """).param("batch", batchId)
                .query((row, index) -> new ReceiptCounts(row.getLong("received_count"), row.getLong("assigned_count"),
                        row.getLong("pending_count"), row.getLong("sort_credit_count")))
                .single();
        var quarantines = jdbc.sql("""
                SELECT * FROM inbound_quarantine WHERE batch_id = :batch ORDER BY id DESC
                """).param("batch", batchId).query(InboundQuarantines.MAPPER).list();
        var reviews = jdbc.sql("""
                SELECT r.*, q.temporary_no FROM inbound_quarantine_review r
                JOIN inbound_quarantine q ON q.id = r.quarantine_id
                WHERE q.batch_id = :batch ORDER BY q.id DESC
                """).param("batch", batchId).query(InboundQuarantineReviews.MAPPER).list();
        return new BatchDetail(Long.toString(batchId), source, lines.size(), counts.received(), counts.assigned(),
                counts.pending(), counts.sortCredits(), lines, quarantines, reviews);
    }

    String requireBatch(long unit, long batchId) {
        return jdbc.sql("SELECT source_batch_no FROM inbound_batch WHERE id = :batch AND network_id = :unit")
                .param("batch", batchId).param("unit", unit).query(String.class).optional()
                .orElseThrow(() -> new ApiProblems.Failure(HttpStatus.NOT_FOUND, "INBOUND_BATCH_NOT_FOUND",
                        "本网点查不到该应到批次。"));
    }

    static void requireNetworkStaff(EmployeePrincipal employee, boolean dispatcherOnly) {
        boolean operatorAllowed = !dispatcherOnly && employee != null && "NETWORK_OPERATOR".equals(employee.role());
        if (employee == null || employee.unitId() != employee.networkId()
                || !("NETWORK_DISPATCHER".equals(employee.role()) || operatorAllowed)) {
            throw new SecurityException("Inbound batches require an authorized network employee");
        }
    }

    static String requiredText(JsonNode input, int maxLength, String label) {
        if (input == null || !input.isTextual()) {
            throw invalid(label + "须为非空字符串。");
        }
        return requiredText(input.asText(), maxLength, label);
    }

    static String requiredText(String value, int maxLength, String label) {
        if (value.isBlank() || value.length() > maxLength || !value.equals(value.strip())
                || value.codePoints().anyMatch(Character::isISOControl)) {
            throw invalid(label + "长度或格式无效。");
        }
        return value;
    }

    static ApiProblems.Failure invalid(String detail) {
        return new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
    }

    private void requireTargetNetwork(long unit, String networkCode) {
        boolean valid = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM org_unit WHERE id = :unit AND code = :code AND kind = 'NETWORK' AND active)
                """).param("unit", unit).param("code", networkCode).query(Boolean.class).single();
        if (!valid) {
            throw new SecurityException("The target network must match the employee unit");
        }
    }

    private void insertExpected(long unit, long batch, SourceParcel parcel, LocalDateTime now) {
        jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, recipient_phone, recipient_name, street, community, address, created_at, updated_at)
                VALUES (:unit, :waybill, :phone, :name, :street, :community, :address, :now, :now) AS incoming
                ON DUPLICATE KEY UPDATE recipient_name = COALESCE(NULLIF(parcel.recipient_name, ''), incoming.recipient_name)
                """).param("unit", unit).param("waybill", parcel.waybillNo()).param("phone", parcel.recipientPhone()).param("name", parcel.recipientName())
                .param("street", parcel.street()).param("community", parcel.community()).param("address", parcel.address())
                .param("now", now).update();
        String inferredBrand = WaybillBrand.infer(parcel.waybillNo());
        if (parcel.brandCode() != null || inferredBrand != null) {
            // The upsert holds the parcel row lock even when the waybill was imported earlier.
            var stored = jdbc.sql("SELECT brand_code FROM parcel WHERE network_id = :unit AND waybill_no = :waybill")
                    .param("unit", unit).param("waybill", parcel.waybillNo())
                    .query((row, index) -> Optional.ofNullable(row.getString("brand_code"))).single().orElse(null);
            String merged = WaybillBrand.merge(stored, parcel.brandCode());
            if (merged == null) merged = inferredBrand;
            if (!Objects.equals(stored, merged)) {
                jdbc.sql("""
                        UPDATE parcel SET brand_code = :brand
                        WHERE network_id = :unit AND waybill_no = :waybill
                        """).param("brand", merged).param("unit", unit).param("waybill", parcel.waybillNo()).update();
            }
        }
        jdbc.sql("""
                INSERT INTO inbound_expected (batch_id, parcel_id, recipient_phone, recipient_name, street, community, address, imported_at)
                SELECT :batch, id, :phone, :name, :street, :community, :address, :now FROM parcel
                WHERE network_id = :unit AND waybill_no = :waybill
                """).param("batch", batch).param("unit", unit).param("waybill", parcel.waybillNo())
                .param("phone", parcel.recipientPhone()).param("name", parcel.recipientName()).param("street", parcel.street()).param("community", parcel.community())
                .param("address", parcel.address()).param("now", now).update();
    }

    private List<SourceParcel> validateParcels(List<ManifestLine> lines) {
        if (lines == null || lines.isEmpty() || lines.stream().anyMatch(Objects::isNull)) {
            throw invalid("请填写应到运单明细。");
        }
        var seen = new HashSet<String>();
        return lines.stream().map(line -> {
            String waybill = requiredText(line.waybillNo(), 64, "运单号");
            if (!seen.add(waybill)) {
                throw invalid("同一清单含重复运单号，请核对上游明细。");
            }
            return new SourceParcel(waybill, optionalText(line.recipientPhone(), 20, "收件联系方式"),
                    optionalText(line.street(), 128, "街道"), optionalText(line.community(), 128, "小区/楼栋"),
                    optionalText(line.address(), 255, "地址"), WaybillBrand.explicit(line.brandCode()),
                    optionalText(line.recipientName(), 64, "收件人姓名"));
        }).sorted(Comparator.comparing(SourceParcel::waybillNo)).toList();
    }

    private boolean matchesRetiredFingerprint(byte[] stored, List<SourceParcel> parcels, List<ManifestLine> lines) {
        var legacyPayloads = new HashMap<String, JsonNode>();
        for (var line : lines) {
            if (RetiredRoutingFingerprint.hasPayload(line.brandPayload())) {
                // Use the same exact input validation as validateParcels; never trim or change waybill identity.
                legacyPayloads.put(requiredText(line.waybillNo(), 64, "运单号"), line.brandPayload());
            }
        }
        if (legacyPayloads.isEmpty()) return false;
        try {
            var historic = parcels.stream().map(parcel -> {
                String brand = parcel.brandCode() == null ? WaybillBrand.infer(parcel.waybillNo()) : parcel.brandCode();
                String grid = RetiredRoutingFingerprint.formerGridValue(legacyPayloads.get(parcel.waybillNo()), brand);
                return new HistoricSourceParcel(parcel.waybillNo(), parcel.recipientPhone(), parcel.street(),
                        parcel.community(), parcel.address(), parcel.brandCode(), grid, parcel.recipientName());
            }).toList();
            return Arrays.equals(stored, OperationReceipts.hash(json.writeValueAsBytes(historic)));
        } catch (ApiProblems.Failure invalidLegacyPayload) {
            return false;
        }
    }

    private static String optionalText(JsonNode input, int maxLength, String label) {
        if (input == null || input.isNull() || (input.isTextual() && input.asText().isBlank())) {
            return null;
        }
        return requiredText(input, maxLength, label);
    }

    record Manifest(JsonNode targetNetworkCode, JsonNode sourceBatchNo, List<ManifestLine> parcels) {}
    record ManifestLine(JsonNode waybillNo, JsonNode recipientPhone, JsonNode street, JsonNode community,
                        JsonNode address, JsonNode brandCode, JsonNode brandPayload, JsonNode recipientName) {}
    // Do not include inferred brand identity (nor retired routing fields) in new source fingerprints.
    private record SourceParcel(String waybillNo, String recipientPhone, String street, String community, String address,
                                @JsonInclude(JsonInclude.Include.NON_NULL) String brandCode,
                                @JsonInclude(JsonInclude.Include.NON_NULL) String recipientName) {}
    private record HistoricSourceParcel(String waybillNo, String recipientPhone, String street, String community,
                                        String address, @JsonInclude(JsonInclude.Include.NON_NULL) String brandCode,
                                        @JsonInclude(JsonInclude.Include.NON_NULL) String gridCode,
                                        @JsonInclude(JsonInclude.Include.NON_NULL) String recipientName) {}
    private record StoredManifest(long id, byte[] fingerprint) {}
    private record ReceiptCounts(long received, long assigned, long pending, long sortCredits) {}
    record ExpectedLine(String waybillNo, String street, String community, String progress) {}
    record BatchSummary(String id, String sourceBatchNo, long expectedCount, long receivedCount) {}
    record BatchDetail(String id, String sourceBatchNo, long expectedCount, long receivedCount,
                       long assignedCount, long pendingAreaCount, long sortCreditCount, List<ExpectedLine> expected,
                       List<InboundQuarantines.Quarantine> quarantines,
                       List<InboundQuarantineReviews.Review> quarantineReviews) {}
    record ImportResult(BatchDetail batch, boolean created) {}
}
