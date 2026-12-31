package org.example.delivery.fulfillment;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import org.example.delivery.fulfillment.ParcelStateMachine.Action;
import org.example.delivery.fulfillment.InboundAreaMatcher.Match;
import org.example.delivery.fulfillment.InboundAreaMatcher.PendingReason;
import org.example.delivery.governance.TraceContext;
import org.example.delivery.governance.BusinessMetrics;
import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.messaging.OutboxEventService;
import org.example.delivery.operation.OperationReceipts;
import org.example.delivery.redis.ReadCache;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
class InboundReceipts {
    static final String COMMAND = "INBOUND_RECEIPT";
    private static final String RECEIPTS = """
            SELECT r.id, r.batch_id, p.waybill_no, r.received_by_employee_id, r.received_at, r.voided_at,
                   p.address_area_id, p.address_area_name, p.pending_area_reason, p.stage, p.version
            FROM inbound_receipt r JOIN parcel p ON p.id = r.parcel_id
            """;
    private static final RowMapper<Receipt> RECEIPT_MAPPER = (row, index) -> {
        String areaId = row.getString("address_area_id");
        String reason = row.getString("pending_area_reason");
        String stage = row.getString("stage");
        String status = switch (stage) {
            case "QUARANTINED", "RETURNED_UPSTREAM", "DAMAGED_CLOSED" -> stage;
            default -> areaId == null ? "PENDING_AREA" : "RECEIVED";
        };
        return new Receipt(status, row.getString("id"), row.getString("batch_id"),
                row.getString("waybill_no"), BeijingTime.fromDatabase(row.getObject("received_at", LocalDateTime.class)),
                row.getString("received_by_employee_id"), areaId == null ? null : new ReceiptArea(areaId, row.getString("address_area_name")),
                reason == null ? null : PendingReason.valueOf(reason), row.getObject("voided_at") != null,
                row.getString("version"));
    };

    private final OperationReceipts operations;
    private final OutboxEventService outbox;
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final ReadCache cache;
    private final InboundBatches batches;
    private final ManifestHomeTasks homeTasks;
    private final Optional<InboundAreaMatcher> matcher;
    private final HomeAssignments homeAssignments;
    private final ContractedStations contractedStations;
    private final BusinessMetrics metrics;

    InboundReceipts(JdbcClient jdbc, ObjectMapper json, InboundBatches batches, ManifestHomeTasks homeTasks,
                    Optional<InboundAreaMatcher> matcher, OperationReceipts operations,
                    ReadCache cache, OutboxEventService outbox,
                    @Lazy HomeAssignments homeAssignments,
                    ContractedStations contractedStations, BusinessMetrics metrics) {
        this.outbox = outbox;
        this.cache = cache;
        this.jdbc = jdbc;
        this.operations = operations;
        this.json = json;
        this.batches = batches;
        this.homeTasks = homeTasks;
        this.matcher = matcher;
        this.homeAssignments = homeAssignments;
        this.contractedStations = contractedStations;
        this.metrics = metrics;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Operation scan(EmployeePrincipal employee, long batchId, JsonNode waybillNo, JsonNode brandCode,
                          JsonNode legacyPayload, boolean quarantineIfUnlisted, String key,
                          UnlistedRegistration registerUnlisted) {
        requireOperator(employee);
        OperationReceipts.requireOperationKey(key);
        batches.requireBatch(employee.unitId(), batchId);
        String waybill = InboundBatches.requiredText(waybillNo, 64, "运单号");
        // Keep existing strict scan hashes. Confirmation is a different request with its own idempotency key.
        byte[] hash = OperationReceipts.hash(quarantineIfUnlisted
                ? json.writeValueAsBytes(new ConfirmedScan(batchId, waybill, brandCode, legacyPayload))
                : (batchId + "\n" + waybill).getBytes(StandardCharsets.UTF_8));
        boolean hasLegacyPayload = RetiredRoutingFingerprint.hasPayload(legacyPayload);
        boolean deferredHash = !quarantineIfUnlisted && (WaybillBrand.isSupplied(brandCode) || hasLegacyPayload);
        var operation = deferredHash
                ? operations.reserveOperationForDeferredHash(employee.accountId(), COMMAND, key)
                : operations.reserveOperation(employee.accountId(), COMMAND, key, hash);
        if (!deferredHash && operation.result() != null) {
            return json.readValue(operation.result(), Operation.class);
        }
        try {
            var parcel = lockParcel(employee.unitId(), waybill).orElse(null);
            if (parcel == null && !quarantineIfUnlisted) {
                throw unlisted();
            }
            String inputBrand = WaybillBrand.explicit(brandCode);
            if (deferredHash) {
                byte[] currentHash = inputBrand == null ? hash : strictBrandHash(batchId, waybill, inputBrand, null);
                if (operation.result() != null && hasLegacyPayload && !Arrays.equals(currentHash, operation.hash())
                        && matchesRetiredScan(operation.hash(), batchId, waybill, parcel, inputBrand, legacyPayload)) {
                    return json.readValue(operation.result(), Operation.class);
                }
                operations.bindOrVerifyHash(operation, currentHash);
                if (operation.result() != null) {
                    return json.readValue(operation.result(), Operation.class);
                }
            }
            var active = parcel == null ? Optional.<Receipt>empty() : activeReceipt(parcel.id());
            LocalDateTime now = BeijingTime.now();
            Operation response;
            if (active.isPresent()) {
                WaybillBrand.merge(parcel.brandCode(), inputBrand);
                response = new Operation(200, active.get().asDuplicate());
                metrics.recordInboundDuplicate(employee.unitId());
            } else if (quarantineIfUnlisted && (parcel == null || !isExpected(parcel.id()))) {
                var quarantine = registerUnlisted.register(employee, batchId, waybill, parcel, inputBrand, operation.id(), now);
                response = new Operation(200, new Receipt("QUARANTINED", null, Long.toString(batchId), waybill,
                        null, null, null, null, false, null, quarantine));
                metrics.recordInboundSuccess(employee.unitId());
            } else {
                if ("QUARANTINED".equals(parcel.stage())) {
                    throw new ApiProblems.Failure(HttpStatus.CONFLICT, "WAYBILL_QUARANTINED", "此件已暂存，等待上游核对。");
                }
                response = new Operation(201, createReceipt(employee, batchId, parcel, waybill, operation.id(), now,
                        Action.RECEIVE, employee.accountId(), inputBrand));
                metrics.recordInboundSuccess(employee.unitId());
            }
            operations.completeOperation(operation.id(), response, now);
            return response;
        } catch (RuntimeException ex) {
            metrics.recordInboundError(employee.unitId());
            throw ex;
        }
    }

    private boolean matchesRetiredScan(byte[] storedHash, long batch, String waybill, LockedParcel parcel,
                                       String inputBrand, JsonNode legacyPayload) {
        String previousBrand = inputBrand != null ? inputBrand
                : parcel.brandCode() != null ? parcel.brandCode() : WaybillBrand.infer(waybill);
        if (previousBrand == null) return false;
        try {
            String oldGrid = RetiredRoutingFingerprint.formerGridValue(legacyPayload, previousBrand);
            return Arrays.equals(storedHash, strictBrandHash(batch, waybill, previousBrand, oldGrid));
        } catch (ApiProblems.Failure invalidLegacyPayload) {
            return false;
        }
    }

    private byte[] strictBrandHash(long batch, String waybill, String brand, String legacyGridForReplay) {
        return OperationReceipts.hash(json.writeValueAsBytes(
                new BrandedScan(batch, new ScanIdentity(waybill, brand, legacyGridForReplay))));
    }

    @Transactional(readOnly = true)
    public Receipt receipt(EmployeePrincipal employee, long id) {
        InboundBatches.requireNetworkStaff(employee, false);
        return jdbc.sql(RECEIPTS + " WHERE r.id = :id AND p.network_id = :network")
                .param("id", id).param("network", employee.unitId()).query(RECEIPT_MAPPER).optional()
                .orElseThrow(() -> new ApiProblems.Failure(HttpStatus.NOT_FOUND, "INBOUND_RECEIPT_NOT_FOUND",
                        "本网点查不到该入站记录。"));
    }

    @Transactional(readOnly = true)
    public Operation operation(EmployeePrincipal employee, String key) {
        InboundBatches.requireNetworkStaff(employee, false);
        OperationReceipts.requireOperationKey(key);
        var operation = jdbc.sql("""
                SELECT result FROM operation_receipt
                WHERE actor_type = 'EMPLOYEE' AND actor_id = :actor AND command = :command AND operation_key = :key
                """).param("actor", employee.accountId()).param("command", COMMAND).param("key", key).query(String.class)
                .optional().map(result -> json.readValue(result, Operation.class))
                .orElseThrow(() -> new ApiProblems.Failure(HttpStatus.NOT_FOUND, "OPERATION_NOT_FOUND",
                        "未查到这次操作的已提交结果。"));
        batches.requireBatch(employee.unitId(), Long.parseLong(operation.result().batchId()));
        return operation;
    }

    Optional<LockedParcel> lockParcel(long unit, String waybill) {
        return jdbc.sql("SELECT id, stage, brand_code, version FROM parcel WHERE network_id = :network AND waybill_no = :waybill FOR UPDATE")
                .param("network", unit).param("waybill", waybill)
                .query((row, index) -> new LockedParcel(row.getLong("id"), row.getString("stage"),
                        row.getString("brand_code"), row.getLong("version"))).optional();
    }

    void authorizeRegularCourier(EmployeePrincipal employee, long batch, long parcel, long operation, LocalDateTime now) {
        contractedStations.route(employee, parcel, operation, now);
        homeAssignments.assignOnInbound(employee, batch, parcel, operation, now);
    }

    void lockAuthorization(long parcel) {
        jdbc.sql("SELECT parcel_id FROM transfer_item WHERE active_parcel_id = :parcel FOR UPDATE")
                .param("parcel", parcel).query(Long.class).optional();
    }

    Optional<Receipt> activeReceipt(long parcel) {
        return jdbc.sql(RECEIPTS + " WHERE r.active_parcel_id = :parcel")
                .param("parcel", parcel).query(RECEIPT_MAPPER).optional();
    }

    Receipt createReceipt(EmployeePrincipal employee, long batch, LockedParcel parcel, String waybill, long operation,
                          LocalDateTime now, Action action, long creditedEmployee) {
        return createReceipt(employee, batch, parcel, waybill, operation, now, action, creditedEmployee, null);
    }

    private Receipt createReceipt(EmployeePrincipal employee, long batch, LockedParcel locked, String waybill,
                                  long operation, LocalDateTime now, Action action, long creditedEmployee, String inputBrand) {
        long parcel = locked.id();
        if (action != Action.QUARANTINE) lockAuthorization(parcel);
        ExpectedAddress expected = jdbc.sql("""
                SELECT recipient_phone, recipient_name, street, community, address FROM inbound_expected
                WHERE batch_id = :batch AND parcel_id = :parcel
                """).param("batch", batch).param("parcel", parcel).query((row, index) -> new ExpectedAddress(
                        row.getString("recipient_phone"), row.getString("recipient_name"), row.getString("street"), row.getString("community"),
                        row.getString("address"))).optional().orElseThrow(() -> wrongBatch(parcel));
        String nextStage = ParcelStateMachine.advance(locked.stage(), action);
        String brand = WaybillBrand.merge(locked.brandCode(), inputBrand);
        boolean damaged = action == Action.QUARANTINE;
        Match match = null;
        if (!damaged) {
            match = homeTasks.conflictsWithNetworkDefault(parcel, expected.address())
                    ? new Match(null, PendingReason.DELIVERY_ADDRESS_CONFLICT)
                    : matchArea(employee.unitId(), expected);
        }
        Long areaId = match == null || match.area() == null ? null : match.area().id();
        String name = areaId == null ? null : match.area().name();
        PendingReason pending = match == null ? null : match.pendingReason();
        jdbc.sql("""
                UPDATE parcel SET stage = :stage, holder_kind = 'NETWORK', holder_unit_id = :unit,
                    brand_code = :brand,
                    recipient_phone = :phone, recipient_name = COALESCE(:recipientName, recipient_name),
                    street = :street, community = :community, address = :address,
                    address_area_id = :area, address_area_name = :areaName, pending_area_reason = :pending,
                    version = version + 1, updated_at = :now
                WHERE id = :parcel
                """).param("stage", nextStage).param("brand", brand)
                .param("unit", employee.unitId()).param("phone", expected.phone()).param("recipientName", expected.name())
                .param("street", expected.street())
                .param("community", expected.community()).param("address", expected.address()).param("area", areaId)
                .param("areaName", name).param("pending", pending == null ? null : pending.name())
                .param("now", now).param("parcel", parcel).update();
        long event = insertEvent(employee, batch, parcel, operation, now, areaId, pending, damaged);
        var receiptKey = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO inbound_receipt (network_id, batch_id, parcel_id, scan_event_id, received_by_employee_id, received_at, matched_area_id)
                VALUES (:network, :batch, :parcel, :event, :employee, :now, :area)
                """).param("network", employee.unitId()).param("batch", batch).param("parcel", parcel).param("event", event)
                .param("employee", employee.accountId()).param("now", now).param("area", areaId)
                .update(receiptKey, "id");
        long receipt = Objects.requireNonNull(receiptKey.getKey()).longValue();
        if (!damaged && expected.address() != null && pending != PendingReason.DELIVERY_ADDRESS_CONFLICT) {
            // Use the accepted batch's address snapshot, not an earlier pre-alert for the same waybill.
            homeTasks.recordNetworkDefault(employee, batch, parcel, operation, event, receipt, now);
        }
        if (areaId != null) {
            insertSortCredit(employee.unitId(), creditedEmployee, receipt, event, now);
            if (action == Action.RECEIVE) authorizeRegularCourier(employee, batch, parcel, operation, now);
        }
        if (!damaged) {
            outbox.append(employee.unitId(), parcel, waybill, event, "PARCEL_INBOUND_RECEIVED", 0);
            outbox.append(employee.unitId(), parcel, waybill, event, "RETENTION_CHECK_6H", 21600);
        }
        String status = damaged ? "QUARANTINED" : areaId == null ? "PENDING_AREA" : "RECEIVED";
        return new Receipt(status, Long.toString(receipt), Long.toString(batch),
                waybill, BeijingTime.fromDatabase(now), Long.toString(employee.accountId()),
                areaId == null ? null : new ReceiptArea(areaId.toString(), name), pending, false,
                Long.toString(locked.version() + 1));
    }

    private long insertEvent(EmployeePrincipal employee, long batch, long parcel, long operation, LocalDateTime now,
                             Long area, PendingReason pending, boolean damaged) {
        var details = json.createObjectNode();
        details.put("batchId", Long.toString(batch));
        if (area != null) {
            details.put("areaId", area.toString());
        } else if (pending != null) {
            details.put("pendingAreaReason", pending.name());
        }
        return writeEvent(employee, parcel, operation, now, damaged ? "INBOUND_QUARANTINED" : "INBOUND_RECEIVED", details);
    }

    long writeEvent(EmployeePrincipal employee, long parcel, long operation, LocalDateTime now,
                    String type, JsonNode details) {
        return writeEvent(employee.accountId(), employee.unitId(), parcel, operation, now, type, details);
    }

    long writeEvent(Long employeeId, long unit, long parcel, long operation, LocalDateTime now,
                    String type, JsonNode details) {
        var key = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO parcel_event (parcel_id, event_type, actor_employee_id, actor_unit_id, operation_receipt_id,
                    occurred_at, details, trace_id)
                VALUES (:parcel, :type, :actor, :unit, :operation, :now, :details, :traceId)
                """).param("parcel", parcel).param("type", type).param("actor", employeeId).param("unit", unit)
                .param("operation", operation).param("now", now).param("traceId", TraceContext.current())
                .param("details", json.writeValueAsString(details))
                .update(key, "id");
        cache.invalidateAfterCommit("parcel:" + parcel);
        return Objects.requireNonNull(key.getKey()).longValue();
    }

    void insertSortCredit(EmployeePrincipal employee, long receipt, long event, LocalDateTime now) {
        insertSortCredit(employee.unitId(), employee.accountId(), receipt, event, now);
    }

    private void insertSortCredit(long unit, long employee, long receipt, long event, LocalDateTime now) {
        // The caller holds the parcel lock in the same transaction as the source event.
        int updated = jdbc.sql("""
                UPDATE inbound_receipt
                SET credited_employee_id=:employee, credit_event_id=:event, credited_at=:now
                WHERE id=:receipt AND network_id=:unit AND voided_at IS NULL
                  AND credited_employee_id IS NULL AND credit_event_id IS NULL
                  AND credited_at IS NULL AND credit_void_event_id IS NULL
                """).param("receipt", receipt).param("unit", unit).param("employee", employee)
                .param("event", event).param("now", now).update();
        if (updated != 1) {
            throw new IllegalStateException("Receipt sorting credit already exists or is not active");
        }
    }

    private Match matchArea(long network, ExpectedAddress address) {
        return matcher.orElseThrow(() -> new ApiProblems.Failure(HttpStatus.SERVICE_UNAVAILABLE,
                        "DEPENDENCY_UNAVAILABLE", "片区匹配服务尚未就绪，请稍后用原操作重试。"))
                .match(network, address.street(), address.community());
    }

    boolean isExpected(long parcel) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM inbound_expected WHERE parcel_id = :parcel)")
                .param("parcel", parcel).query(Boolean.class).single();
    }

    private ApiProblems.Failure wrongBatch(long parcel) {
        return isExpected(parcel) ? batchMismatch() : unlisted();
    }

    static ApiProblems.Failure batchMismatch() {
        return new ApiProblems.Failure(HttpStatus.CONFLICT, "INBOUND_BATCH_MISMATCH",
                "此运单在本网点另一批次的应到清单，切换到对应批次后再扫。");
    }

    private static ApiProblems.Failure unlisted() {
        return new ApiProblems.Failure(HttpStatus.CONFLICT, "WAYBILL_NOT_EXPECTED",
                "此运单不在本网点应到清单，请核对上游明细。");
    }

    static void requireOperator(EmployeePrincipal employee) {
        InboundBatches.requireNetworkStaff(employee, false);
        if (!"NETWORK_OPERATOR".equals(employee.role())) {
            throw new SecurityException("This inbound operation requires a network operator");
        }
    }

    private record ExpectedAddress(String phone, String name, String street, String community, String address) {}
    private record BrandedScan(long batchId, ScanIdentity waybill) {}
    // Preserve the persisted fingerprint shape of older brand-only scans.
    private record ScanIdentity(String waybillNo, String brandCode,
                                @JsonInclude(JsonInclude.Include.ALWAYS) String gridCode) {}
    // The opaque legacy field remains only in confirmed-scan fingerprints for replay compatibility.
    private record ConfirmedScan(long batchId, String waybillNo, JsonNode brandCode,
                                 @JsonProperty("brandPayload") JsonNode legacyPayload) {}
    interface UnlistedRegistration {
        InboundQuarantines.Quarantine register(EmployeePrincipal employee, long batch, String waybill,
                                               LockedParcel parcel, String inputBrand, long operation, LocalDateTime now);
    }
    record LockedParcel(long id, String stage, String brandCode, long version) {}
    record Operation(int status, Receipt result) {}
    record ReceiptArea(String id, String name) {}
    record Receipt(String status, String receiptId, String batchId, String waybillNo, OffsetDateTime receivedAt,
                   String receivedBy, ReceiptArea area, PendingReason pendingAreaReason, boolean voided,
                   @JsonInclude(JsonInclude.Include.NON_NULL) String parcelVersion,
                   @JsonInclude(JsonInclude.Include.NON_NULL) InboundQuarantines.Quarantine quarantine) {
        Receipt(String status, String receiptId, String batchId, String waybillNo, OffsetDateTime receivedAt,
                String receivedBy, ReceiptArea area, PendingReason pendingAreaReason, boolean voided, String parcelVersion) {
            this(status, receiptId, batchId, waybillNo, receivedAt, receivedBy, area, pendingAreaReason,
                    voided, parcelVersion, null);
        }

        Receipt asDuplicate() {
            if (!"RECEIVED".equals(status) && !"PENDING_AREA".equals(status)) return this;
            return new Receipt("ALREADY_RECEIVED", receiptId, batchId, waybillNo, receivedAt,
                    receivedBy, area, pendingAreaReason, voided, parcelVersion);
        }
    }
}
