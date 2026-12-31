package org.example.delivery.fulfillment;

import java.time.LocalDateTime;
import java.util.Objects;
import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.governance.TraceContext;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;

/** A network default is a work instruction from an accepted manifest, never recipient consent. */
@Service
class ManifestHomeTasks {
    private static final String NETWORK_DEFAULT = "NETWORK_DEFAULT";
    private static final String INSERT_TASK = """
            INSERT INTO parcel_event(parcel_id,event_type,actor_employee_id,actor_unit_id,operation_receipt_id,
                occurred_at,details,trace_id,task_method,task_home_address,task_source,task_confirmed_employee_id,
                task_confirmed_at,task_revision,cause_event_id,source_receipt_id,task_source_batch_id,task_network_id)
            SELECT p.id,:type,:actor,:unit,:operation,:now,JSON_OBJECT(),:trace,'HOME',e.address,:source,:actor,
                :now,0,:scan,:receipt,:batch,p.network_id
            FROM inbound_expected e JOIN parcel p ON p.id=e.parcel_id
            WHERE e.batch_id=:batch AND p.network_id=:unit AND p.id=:parcel
              AND e.address IS NOT NULL AND CHAR_LENGTH(TRIM(e.address))>0
              AND p.active_task_event_id IS NULL
              AND NOT EXISTS (SELECT 1 FROM parcel_event old WHERE old.parcel_id=p.id AND old.task_revision IS NOT NULL)
            """;
    private static final String COPY_TASK = """
            UPDATE parcel p JOIN parcel_event e ON e.parcel_id=p.id AND e.id=:event
            SET p.active_task_event_id=e.id,p.task_revision=e.task_revision,p.task_method=e.task_method,
                p.task_home_address=e.task_home_address,p.task_source=e.task_source,
                p.task_confirmed_employee_id=e.task_confirmed_employee_id,p.task_confirmed_at=e.task_confirmed_at,
                p.task_station_id=e.task_station_id,p.task_target_area_id=e.task_target_area_id,
                p.task_consent_reference=e.task_consent_reference
            WHERE p.id=:parcel AND p.active_task_event_id IS NULL
            """;
    private final JdbcClient jdbc;

    ManifestHomeTasks(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Called only by the receipt transaction, with the parcel row locked and the real scan/receipt written. */
    void recordNetworkDefault(EmployeePrincipal actor, long batch, long parcel, long operation,
                              long scanEvent, long receipt, LocalDateTime now) {
        boolean sourceMatches=jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM inbound_receipt r JOIN parcel_event e ON e.id=r.scan_event_id
                    WHERE r.id=:receipt AND r.parcel_id=:parcel AND r.batch_id=:batch AND r.network_id=:unit
                      AND r.received_by_employee_id=:actor AND e.parcel_id=r.parcel_id AND e.id=:scan
                      AND e.operation_receipt_id=:operation AND e.actor_employee_id=:actor AND e.event_type='INBOUND_RECEIVED')
                """).param("receipt",receipt).param("parcel",parcel).param("batch",batch).param("unit",actor.unitId())
                .param("actor",actor.accountId()).param("scan",scanEvent).param("operation",operation)
                .query(Boolean.class).single();
        if(!sourceMatches) throw new IllegalStateException("Task source is not the actual inbound scan/receipt");
        insert(actor,batch,parcel,now,NETWORK_DEFAULT,"TASK_RECORDED",operation,scanEvent,receipt);
    }

    /** Demo import has a real actor and batch, but no receipt or operation receipt. */
    int recordSyntheticDefaults(EmployeePrincipal actor, long batch, LocalDateTime now) {
        var parcels=jdbc.sql("""
                SELECT p.id FROM inbound_expected e JOIN parcel p ON p.id=e.parcel_id
                WHERE e.batch_id=:batch AND p.network_id=:unit AND p.stage='EXPECTED'
                  AND NOT EXISTS (SELECT 1 FROM inbound_expected old WHERE old.parcel_id=p.id AND old.batch_id<>e.batch_id)
                ORDER BY p.id FOR UPDATE OF p
                """).param("batch",batch).param("unit",actor.unitId()).query(Long.class).list();
        int inserted=0;
        for(long parcel:parcels) inserted+=insert(actor,batch,parcel,now,"SYNTHETIC","TASK_SNAPSHOT_SYNTHETIC",null,null,null);
        return inserted;
    }

    private int insert(EmployeePrincipal actor,long batch,long parcel,LocalDateTime now,
                       String source,String type,Long operation,Long scan,Long receipt) {
        var key=new GeneratedKeyHolder();
        int inserted=jdbc.sql(INSERT_TASK).param("type",type).param("source",source).param("actor",actor.accountId())
                .param("unit",actor.unitId()).param("operation",operation).param("scan",scan).param("receipt",receipt)
                .param("now",now).param("trace",TraceContext.current()).param("batch",batch).param("parcel",parcel)
                .update(key,"id");
        if(inserted==0) return 0;
        long event=Objects.requireNonNull(key.getKey()).longValue();
        if(inserted!=1 || jdbc.sql(COPY_TASK).param("event",event).param("parcel",parcel).update()!=1)
            throw new IllegalStateException("Task snapshot and active projection diverged");
        return 1;
    }

    boolean conflictsWithNetworkDefault(long parcel, String address) {
        return jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM parcel p
                    WHERE p.id=:parcel AND p.active_task_event_id IS NOT NULL AND p.task_source=:source
                      AND NOT (CAST(p.task_home_address AS BINARY) <=> CAST(:address AS BINARY))
                )
                """).param("parcel", parcel).param("source", NETWORK_DEFAULT)
                .param("address", address).query(Boolean.class).single();
    }

    static ApiProblems.Failure addressConflict() {
        return new ApiProblems.Failure(HttpStatus.CONFLICT, "DELIVERY_ADDRESS_CONFLICT",
                "本次预报地址与已记录派送地址不一致，请核对上游清单与正确收件地址。");
    }
}
