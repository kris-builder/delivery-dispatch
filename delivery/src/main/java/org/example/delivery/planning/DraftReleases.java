package org.example.delivery.planning;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.example.delivery.fulfillment.HomePickupAuthorizations;
import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.operation.OperationReceipts;
import org.example.delivery.station.StationQueries;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
class DraftReleases {
    private static final String COMMAND = "HOME_PICKUP_RELEASE";
    private final JdbcClient jdbc;
    private final DraftPlanStore drafts;
    private final HomePickupAuthorizations authorizations;
    private final StationQueries station;
    private final OperationReceipts operations;
    private final ObjectMapper json;

    DraftReleases(JdbcClient jdbc, DraftPlanStore drafts, HomePickupAuthorizations authorizations,
                  StationQueries station, OperationReceipts operations, ObjectMapper json) {
        this.jdbc = jdbc;
        this.drafts = drafts;
        this.authorizations = authorizations;
        this.station = station;
        this.operations = operations;
        this.json = json;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Release publish(EmployeePrincipal employee, long planId, Input input, String key) {
        DraftPlans.requireDispatcher(employee);
        OperationReceipts.requireOperationKey(key);
        long expectedVersion = DraftPlans.decimal(input.expectedVersion(), true, "草案版本");
        var selected = parseSelection(input.items());
        long unit = employee.unitId();
        drafts.requireOwnership(unit, planId);
        byte[] hash = OperationReceipts.hash(json.writeValueAsBytes(new Request(planId, expectedVersion, selected)));
        var operation = operations.reserveOperation(employee.accountId(), COMMAND, key, hash);
        if (operation.result() != null) {
            return json.readValue(operation.result(), Release.class);
        }
        var draft = drafts.lock(unit, planId);
        draft.requireVersion(expectedVersion);

        var items = new ArrayList<SelectedItem>();
        for (var entry : selected.entrySet()) {
            long parcel = entry.getKey();
            var item = lockItem(planId, parcel);
            if (item.workerId() == null || item.reason() != null || item.areaId() == null) {
                throw conflict(item.waybill(), "尚未安排配送员或已留站。");
            }
            if (item.agreementId() == null || item.agreementVersion() == null) {
                throw conflict(item.waybill(), "草案缺少配送约定快照，请重新生成草案。");
            }
            if (item.parcelVersion() != entry.getValue()) {
                throw conflict(item.waybill(), "选中的包裹版本与草案不一致。");
            }
            authorizations.requireAvailable(unit, draft.batchId(), parcel, item.waybill(),
                    new HomePickupAuthorizations.Snapshot(item.parcelVersion(), item.areaId(),
                            item.agreementId(), item.agreementVersion()));
            items.add(item);
        }

        var scope = new StationQueries.StaffContext(unit, employee.role());
        var workerIds = items.stream().map(SelectedItem::workerId).distinct().sorted().toList();
        var eligibility = station.lockPickupShift(scope, draft.shiftId(), workerIds);
        var workers = eligibility.workers().stream()
                .collect(Collectors.toMap(StationQueries.Worker::id, Function.identity()));
        var shift = eligibility.shift();
        LocalDateTime now = BeijingTime.now();
        if (shift == null || now.isBefore(shift.startsAt().toLocalDateTime())
                || !now.isBefore(shift.endsAt().toLocalDateTime())) {
            throw conflict(items.getFirst().waybill(), "所选班次当前无效。");
        }
        for (var item : items) {
            if (!workers.containsKey(item.workerId().toString())) {
                throw conflict(item.waybill(), "拟领件人当前不具备本网点该班次的在岗资格。");
            }
        }

        long version = draft.version() + 1;
        long releaseId = insertRelease(planId, version, employee.accountId(), now);
        var released = new ArrayList<ReleasedItem>();
        for (var item : items) {
            long event = authorizations.authorize(employee, item.parcelId(), item.workerId(), draft.shiftId(),
                    releaseId, operation.id(), now, shift.endsAt().toLocalDateTime());
            jdbc.sql("""
                    INSERT INTO plan_release_item (release_id, parcel_id, worker_id, authorized_event_id)
                    VALUES (:release, :parcel, :worker, :event)
                    """).param("release", releaseId).param("parcel", item.parcelId())
                    .param("worker", item.workerId()).param("event", event).update();
            String worker = item.workerId().toString();
            released.add(new ReleasedItem(Long.toString(item.parcelId()), item.waybill(),
                    worker, workers.get(worker).displayName()));
        }
        drafts.updateVersion(planId, version);
        var result = new Release(Long.toString(releaseId), Long.toString(planId), Long.toString(version),
                BeijingTime.fromDatabase(now), shift.endsAt(), released);
        operations.completeOperation(operation.id(), result, now);
        return result;
    }

    private SelectedItem lockItem(long planId, long parcel) {
        return jdbc.sql("""
                SELECT p.waybill_no, i.parcel_version, i.target_area_id, i.agreement_id, i.agreement_version,
                       i.proposed_worker_id, i.reason_code
                FROM plan_item i JOIN parcel p ON p.id = i.parcel_id
                WHERE i.plan_id = :plan AND i.parcel_id = :parcel
                FOR UPDATE OF i
                """).param("plan", planId).param("parcel", parcel).query((row, index) -> new SelectedItem(
                parcel, row.getString("waybill_no"), row.getLong("parcel_version"), row.getString("target_area_id"),
                row.getString("agreement_id"), row.getString("agreement_version"),
                row.getObject("proposed_worker_id", Long.class), row.getString("reason_code")))
                .optional().orElseThrow(() -> new ApiProblems.Failure(HttpStatus.CONFLICT, "DRAFT_PARCEL_CONFLICT",
                        "包裹 " + parcel + " 不在该草案中。"));
    }

    private long insertRelease(long plan, long version, long actor, LocalDateTime now) {
        int number = jdbc.sql("SELECT COALESCE(MAX(release_no), 0) + 1 FROM plan_release WHERE plan_id = :plan")
                .param("plan", plan).query(Integer.class).single();
        var key = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO plan_release (plan_id, release_no, plan_version, published_by, published_at)
                VALUES (:plan, :number, :version, :actor, :now)
                """).param("plan", plan).param("number", number).param("version", version)
                .param("actor", actor).param("now", now).update(key, "id");
        return key.getKey().longValue();
    }

    private static TreeMap<Long, Long> parseSelection(List<Selection> items) {
        if (items == null || items.isEmpty()) {
            throw DraftPlans.invalid("请选择需要发布的运单。");
        }
        var selected = new TreeMap<Long, Long>();
        for (var item : items) {
            if (item == null) {
                throw DraftPlans.invalid("请提供每票包裹标识及版本。");
            }
            long parcel = DraftPlans.decimal(item.parcelId(), false, "包裹标识");
            long version = DraftPlans.decimal(item.expectedParcelVersion(), true, "包裹版本");
            if (selected.putIfAbsent(parcel, version) != null) {
                throw DraftPlans.invalid("同一包裹只能选择一次。");
            }
        }
        return selected;
    }

    private static ApiProblems.Failure conflict(String waybill, String detail) {
        return new ApiProblems.Failure(HttpStatus.CONFLICT, "DRAFT_PARCEL_CONFLICT",
                "运单 " + waybill + " " + detail);
    }

    record Input(JsonNode expectedVersion, List<Selection> items) {}
    record Selection(JsonNode parcelId, JsonNode expectedParcelVersion) {}
    private record Request(long planId, long expectedVersion, TreeMap<Long, Long> items) {}
    private record SelectedItem(long parcelId, String waybill, long parcelVersion, String areaId,
                                String agreementId, String agreementVersion, Long workerId, String reason) {}
    record Release(String releaseId, String planId, String planVersion, OffsetDateTime publishedAt,
                   OffsetDateTime validUntil, List<ReleasedItem> items) {}
    record ReleasedItem(String parcelId, String waybillNo, String authorizedWorkerId, String authorizedWorkerName) {}
}
