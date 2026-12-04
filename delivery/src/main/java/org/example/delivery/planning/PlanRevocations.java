package org.example.delivery.planning;

import java.time.OffsetDateTime;

import org.example.delivery.fulfillment.HomePickupAuthorizations;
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
class PlanRevocations {
    private final JdbcClient jdbc;
    private final DraftPlanStore drafts;
    private final HomePickupAuthorizations authorizations;
    private final OperationReceipts operations;
    private final ObjectMapper json;

    PlanRevocations(JdbcClient jdbc, DraftPlanStore drafts, HomePickupAuthorizations authorizations,
                    OperationReceipts operations, ObjectMapper json) {
        this.jdbc = jdbc;
        this.drafts = drafts;
        this.authorizations = authorizations;
        this.operations = operations;
        this.json = json;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result revoke(EmployeePrincipal employee, long planId, Input input, String key) {
        DraftPlans.requireDispatcher(employee);
        OperationReceipts.requireOperationKey(key);
        long version = DraftPlans.decimal(input.expectedVersion(), true, "计划版本");
        long unit = employee.unitId();
        drafts.requireOwnership(unit, planId);
        var operation = operations.reserveOperation(employee.accountId(), "DELIVERY_PLAN_REVOCATION", key,
                OperationReceipts.hash(json.writeValueAsBytes(new Request(planId, version))));
        if (operation.result() != null) {
            return json.readValue(operation.result(), Result.class);
        }

        drafts.lock(unit, planId).requireVersion(version);
        var parcels = jdbc.sql("""
                SELECT DISTINCT i.parcel_id FROM plan_release_item i
                JOIN plan_release r ON r.id = i.release_id
                WHERE r.plan_id = :plan ORDER BY i.parcel_id
                """).param("plan", planId).query(Long.class).list();
        if (parcels.isEmpty()) {
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "DRAFT_VERSION_CONFLICT", "计划尚未发布。");
        }
        // Both pickup and revocation serialize on the parcel before inspecting its authorization or trip.
        for (long parcel : parcels) {
            jdbc.sql("SELECT id FROM parcel WHERE id = :parcel FOR UPDATE")
                    .param("parcel", parcel).query(Long.class).single();
        }
        var now = BeijingTime.now();
        int revoked = 0;
        for (long parcel : parcels) {
            if (authorizations.revokeForPlan(employee, planId, parcel, operation.id(), now)) {
                revoked++;
            }
        }
        jdbc.sql("UPDATE delivery_plan SET status = 'REVOKED', version = :version WHERE id = :plan")
                .param("version", version + 1).param("plan", planId).update();
        var result = new Result(Long.toString(planId), Long.toString(version + 1), "REVOKED", revoked,
                BeijingTime.fromDatabase(now));
        operations.completeOperation(operation.id(), result, now);
        return result;
    }

    private record Request(long planId, long expectedVersion) {}
    record Input(JsonNode expectedVersion) {}
    record Result(String planId, String planVersion, String status, int revokedCount, OffsetDateTime revokedAt) {}
}
