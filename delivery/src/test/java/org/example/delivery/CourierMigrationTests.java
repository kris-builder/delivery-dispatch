package org.example.delivery;

import java.time.LocalDateTime;
import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.jdbc.Sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = "spring.flyway.target=13.1")
class CourierMigrationTests {
    @Autowired DataSource dataSource;
    @Autowired JdbcClient jdbc;

    @Test
    @Sql({"/demo/identity-demo.sql", "/identity-legacy-worker-seed.sql", "/identity-legacy-account-seed.sql"})
    void upgradesThroughV19WithExistingParcelsResultsAndAuthorizations() {
        long unitId = jdbc.sql("SELECT id FROM org_unit WHERE code = 'JIANGAN-DEMO'").query(Long.class).single();
        long dispatcherId = jdbc.sql("SELECT id FROM employee_account WHERE login_name = 'dispatcher-zhou'")
                .query(Long.class).single();
        long operatorId = jdbc.sql("SELECT id FROM employee_account WHERE login_name = 'operator-xu'")
                .query(Long.class).single();
        long areaId = jdbc.sql("SELECT id FROM delivery_area WHERE network_id = :unit AND code = 'EAST'")
                .param("unit", unitId).query(Long.class).single();
        long workerId = jdbc.sql("SELECT id FROM worker_profile WHERE unit_id = :unit AND worker_no = 'courier-chen'")
                .param("unit", unitId).query(Long.class).single();
        // V13.1 历史库自建 MORNING 班次（demo 种子已随默认在岗移除 duty_shift 插入，本历史测试自seed）。
        jdbc.sql("""
                INSERT INTO duty_shift (unit_id, service_date, code, starts_at, ends_at)
                VALUES (:unit, '2026-11-25', 'MORNING', '2026-11-25 08:00:00', '2026-11-25 12:00:00')
                """).param("unit", unitId).update();
        long shiftId = jdbc.sql("SELECT id FROM duty_shift WHERE unit_id = :unit AND code = 'MORNING'")
                .param("unit", unitId).query(Long.class).single();
        LocalDateTime at = LocalDateTime.of(2026, 11, 25, 8, 10, 0);
        LocalDateTime validUntil = LocalDateTime.of(2026, 11, 25, 12, 0, 0);

        // Seed a realistic V13.1 published home-pickup authorization before upgrading to V15.
        jdbc.sql("""
                INSERT INTO inbound_batch (network_id, source_system, source_batch_no, source_fingerprint, imported_by, imported_at)
                VALUES (:unit, 'SYNTHETIC', 'V13_1-MIG-BATCH', UNHEX(SHA2('v13-1-mig', 256)), :actor, :at)
                """).param("unit", unitId).param("actor", dispatcherId).param("at", at).update();
        long batchId = jdbc.sql("SELECT id FROM inbound_batch WHERE source_batch_no = 'V13_1-MIG-BATCH'")
                .query(Long.class).single();

        jdbc.sql("""
                INSERT INTO parcel (network_id, waybill_no, street, community, address, address_area_id, address_area_name,
                                    stage, holder_kind, holder_unit_id, version, created_at, updated_at)
                VALUES (:unit, '0000150001', '江岸老街', '老小区', '江岸老街 1 号', :area, '东片区',
                        'IN_STATION', 'NETWORK', :unit, 1, :at, :at)
                """).param("unit", unitId).param("area", areaId).param("at", at).update();
        long parcelId = jdbc.sql("SELECT id FROM parcel WHERE waybill_no = '0000150001'").query(Long.class).single();

        jdbc.sql("""
                INSERT INTO operation_receipt (actor_type, actor_id, command, operation_key, request_hash, result, committed_at)
                VALUES ('EMPLOYEE', :op, 'INBOUND_RECEIPT', 'v13-1-in', UNHEX(SHA2('in', 256)), '{}', :at),
                       ('EMPLOYEE', :disp, 'HOME_PICKUP_RELEASE', 'v13-1-rel', UNHEX(SHA2('rel', 256)), '{}', :at)
                """).param("op", operatorId).param("disp", dispatcherId).param("at", at).update();
        long inboundOpId = jdbc.sql("SELECT id FROM operation_receipt WHERE operation_key = 'v13-1-in'")
                .query(Long.class).single();
        long releaseOpId = jdbc.sql("SELECT id FROM operation_receipt WHERE operation_key = 'v13-1-rel'")
                .query(Long.class).single();

        jdbc.sql("""
                INSERT INTO parcel_event (parcel_id, event_type, actor_employee_id, actor_unit_id, operation_receipt_id, occurred_at, details)
                VALUES (:parcel, 'INBOUND_RECEIVED', :op, :unit, :opId, :at, '{}')
                """).param("parcel", parcelId).param("op", operatorId).param("unit", unitId)
                .param("opId", inboundOpId).param("at", at).update();
        long inboundEventId = jdbc.sql("SELECT id FROM parcel_event WHERE parcel_id = :parcel AND event_type = 'INBOUND_RECEIVED'")
                .param("parcel", parcelId).query(Long.class).single();

        jdbc.sql("""
                INSERT INTO inbound_receipt (batch_id, parcel_id, scan_event_id, received_by, received_at, matched_area_id)
                VALUES (:batch, :parcel, :event, :op, :at, :area)
                """).param("batch", batchId).param("parcel", parcelId).param("event", inboundEventId)
                .param("op", operatorId).param("at", at).param("area", areaId).update();

        jdbc.sql("""
                INSERT INTO delivery_agreement (parcel_id, method, target_area_id, home_address, confirmation_source, confirmed_at)
                VALUES (:parcel, 'HOME', :area, '江岸老街 1 号', 'SYNTHETIC', :at)
                """).param("parcel", parcelId).param("area", areaId).param("at", at).update();
        long agreementId = jdbc.sql("SELECT id FROM delivery_agreement WHERE parcel_id = :parcel")
                .param("parcel", parcelId).query(Long.class).single();

        jdbc.sql("""
                INSERT INTO delivery_plan (network_id, shift_id, inbound_batch_id, created_by, created_at, evaluated_at, version)
                VALUES (:unit, :shift, :batch, :disp, :at, :at, 1)
                """).param("unit", unitId).param("shift", shiftId).param("batch", batchId)
                .param("disp", dispatcherId).param("at", at).update();
        long planId = jdbc.sql("SELECT id FROM delivery_plan WHERE inbound_batch_id = :batch")
                .param("batch", batchId).query(Long.class).single();

        jdbc.sql("""
                INSERT INTO plan_item (plan_id, parcel_id, target_area_id, target_area_name, proposed_worker_id,
                                       proposed_worker_name, parcel_version, agreement_id, agreement_version)
                VALUES (:plan, :parcel, :area, '东片区', :worker, '陈立', 1, :agreement, 0)
                """).param("plan", planId).param("parcel", parcelId).param("area", areaId)
                .param("worker", workerId).param("agreement", agreementId).update();

        jdbc.sql("""
                INSERT INTO plan_release (plan_id, release_no, plan_version, published_by, published_at)
                VALUES (:plan, 1, 1, :disp, :at)
                """).param("plan", planId).param("disp", dispatcherId).param("at", at).update();
        long releaseId = jdbc.sql("SELECT id FROM plan_release WHERE plan_id = :plan")
                .param("plan", planId).query(Long.class).single();

        jdbc.sql("""
                INSERT INTO parcel_event (parcel_id, event_type, actor_employee_id, actor_unit_id, operation_receipt_id, occurred_at, details)
                VALUES (:parcel, 'HOME_PICKUP_AUTHORIZED', :disp, :unit, :opId, :at, '{}')
                """).param("parcel", parcelId).param("disp", dispatcherId).param("unit", unitId)
                .param("opId", releaseOpId).param("at", at).update();
        long authEventId = jdbc.sql("SELECT id FROM parcel_event WHERE parcel_id = :parcel AND event_type = 'HOME_PICKUP_AUTHORIZED'")
                .param("parcel", parcelId).query(Long.class).single();

        jdbc.sql("""
                INSERT INTO plan_release_item (release_id, parcel_id, worker_id, authorized_event_id)
                VALUES (:release, :parcel, :worker, :event)
                """).param("release", releaseId).param("parcel", parcelId).param("worker", workerId)
                .param("event", authEventId).update();

        jdbc.sql("""
                INSERT INTO parcel_authorization (parcel_id, kind, status, unit_id, authorized_worker_id, shift_id, release_id, valid_until, version)
                VALUES (:parcel, 'HOME_PICKUP', 'ACTIVE', :unit, :worker, :shift, :release, :until, 0)
                """).param("parcel", parcelId).param("unit", unitId).param("worker", workerId)
                .param("shift", shiftId).param("release", releaseId).param("until", validUntil).update();

        Flyway.configure().dataSource(dataSource).target("15").load().migrate();
        jdbc.sql("""
                INSERT INTO delivery_trip (origin_unit_id, worker_id, shift_id, opened_at)
                VALUES (:unit, :worker, :shift, :at)
                """).param("unit", unitId).param("worker", workerId).param("shift", shiftId).param("at", at).update();
        Flyway.configure().dataSource(dataSource).target("17.1").load().migrate();
        jdbc.sql("""
                INSERT INTO parcel_event (parcel_id, event_type, actor_employee_id, actor_unit_id,
                                          operation_receipt_id, occurred_at, details)
                VALUES (:parcel, 'DELIVERED_TO_RECIPIENT', :actor, :unit, :operation, :at, '{}')
                """).param("parcel", parcelId).param("actor", operatorId).param("unit", unitId)
                .param("operation", releaseOpId).param("at", at).update();
        jdbc.sql("""
                INSERT INTO delivery_result (parcel_id, event_id, kind, destination_snapshot, completed_at)
                SELECT parcel_id, id, 'HOME', '旧上门地址快照', occurred_at FROM parcel_event
                WHERE parcel_id = :parcel AND event_type = 'DELIVERED_TO_RECIPIENT'
                """).param("parcel", parcelId).update();
        var flyway = Flyway.configure().dataSource(dataSource).target("19").load();
        flyway.migrate();
        flyway.validate();

        assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version = '14'")
                .query(Integer.class).single());
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version = '15' AND success = 1")
                .query(Integer.class).single());
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version = '16' AND success = 1")
                .query(Integer.class).single());
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version = '19' AND success = 1")
                .query(Integer.class).single());
        assertNull(jdbc.sql("SELECT holder_point_id FROM parcel WHERE id = :id")
                .param("id", parcelId).query().singleRow().get("holder_point_id"));
        assertNull(jdbc.sql("SELECT holder_worker_id FROM parcel WHERE waybill_no = '0000150001'")
                .query().singleRow().get("holder_worker_id"));

        // Verify the existing V13.1 release and active authorization survive the upgrade.
        var auth = jdbc.sql("""
                SELECT a.kind, a.status, a.unit_id, a.authorized_worker_id, a.shift_id, a.release_id,
                       a.valid_until, a.version, p.stage, p.holder_kind, p.holder_unit_id,
                       pri.authorized_event_id, a.target_unit_id, a.transfer_item_id
                FROM parcel_authorization a
                JOIN parcel p ON p.id = a.parcel_id
                JOIN plan_release_item pri ON pri.release_id = a.release_id AND pri.parcel_id = a.parcel_id
                WHERE a.parcel_id = :parcel
                """).param("parcel", parcelId).query().singleRow();
        assertEquals("HOME_PICKUP", auth.get("kind"));
        assertEquals("ACTIVE", auth.get("status"));
        assertEquals(unitId, auth.get("unit_id"));
        assertEquals(workerId, auth.get("authorized_worker_id"));
        assertEquals(shiftId, auth.get("shift_id"));
        assertEquals(releaseId, auth.get("release_id"));
        assertEquals(validUntil, auth.get("valid_until"));
        assertEquals(0L, auth.get("version"));
        assertEquals("IN_STATION", auth.get("stage"));
        assertEquals("NETWORK", auth.get("holder_kind"));
        assertEquals(unitId, auth.get("holder_unit_id"));
        assertEquals(authEventId, auth.get("authorized_event_id"));
        assertNull(auth.get("target_unit_id"));
        assertNull(auth.get("transfer_item_id"));

        assertEquals(workerId, jdbc.sql("SELECT active_worker_id FROM delivery_trip WHERE status = 'OPEN'")
                .query(Long.class).single());
        assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM trip_parcel").query(Integer.class).single());
        assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM custody_handover").query(Integer.class).single());
        assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM delivery_attempt").query(Integer.class).single());
        var result = jdbc.sql("""
                SELECT destination_snapshot, actual_point_id, point_name_snapshot, pickup_reference, supersedes_result_id
                FROM delivery_result WHERE parcel_id = :id
                """).param("id", parcelId).query().singleRow();
        assertEquals("旧上门地址快照", result.get("destination_snapshot"));
        assertNull(result.get("actual_point_id"));
        assertNull(result.get("point_name_snapshot"));
        assertNull(result.get("pickup_reference"));
        assertNull(result.get("supersedes_result_id"));
    }
}
