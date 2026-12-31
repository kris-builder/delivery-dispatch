package org.example.delivery;

import java.util.Objects;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;

/** Explicit synthetic test fixtures, not a production task creation API. */
final class TaskFixtures {
    private TaskFixtures() {}
    static long synthetic(JdbcClient jdbc,Object parcel,String method,Object station,Object area,String address,Object time) {
        var key=new GeneratedKeyHolder();
        int inserted=jdbc.sql("""
                INSERT INTO parcel_event(parcel_id,event_type,actor_unit_id,occurred_at,details,
                    task_method,task_station_id,task_target_area_id,task_home_address,task_source,
                    task_confirmed_at,task_revision,task_network_id)
                SELECT p.id,'TASK_SNAPSHOT_SYNTHETIC',p.network_id,COALESCE(:time,NOW(6)),JSON_OBJECT(),
                    :method,:station,:area,:address,'SYNTHETIC',COALESCE(:time,NOW(6)),0,p.network_id
                FROM parcel p WHERE p.id=:parcel AND p.active_task_event_id IS NULL
                """).param("time",time).param("method",method).param("station",station)
                .param("area",area).param("address",address).param("parcel",parcel).update(key,"id");
        if(inserted!=1) throw new AssertionError("Synthetic task fixture conflicts with existing active task");
        long event=Objects.requireNonNull(key.getKey()).longValue();
        int projected=jdbc.sql("""
                UPDATE parcel p JOIN parcel_event e ON e.parcel_id=p.id AND e.id=:event
                SET p.active_task_event_id=e.id,p.task_revision=e.task_revision,p.task_method=e.task_method,
                    p.task_home_address=e.task_home_address,p.task_station_id=e.task_station_id,
                    p.task_target_area_id=e.task_target_area_id,p.task_source=e.task_source,
                    p.task_confirmed_at=e.task_confirmed_at
                WHERE p.id=:parcel AND p.active_task_event_id IS NULL
                """).param("event",event).param("parcel",parcel).update();
        if(projected!=1) throw new AssertionError("Synthetic task fixture projection mismatch");
        return event;
    }
    /** An explicitly historical superseded fixture with no active task, without mutating an event. */
    static void supersededHome(JdbcClient jdbc,String parcel,String area,String address,String confirmed,String superseded) {
        int inserted=jdbc.sql("""
                INSERT INTO parcel_event(parcel_id,event_type,occurred_at,details,
                    task_method,task_target_area_id,task_home_address,task_source,task_confirmed_at,
                    task_revision,task_superseded_at,legacy_source,legacy_pk,migration_recorded_at,task_network_id)
                SELECT p.id,'TASK_SNAPSHOT_MIGRATED',:confirmed,JSON_OBJECT(),
                    'HOME',:area,:address,'SYNTHETIC',:confirmed,0,:superseded,
                    'DELIVERY_AGREEMENT',1152921504606846976+p.id,NOW(6),p.network_id
                FROM parcel p WHERE p.id=:parcel AND p.active_task_event_id IS NULL
                """).param("confirmed",confirmed).param("superseded",superseded).param("area",area)
                .param("address",address).param("parcel",parcel).update();
        if(inserted!=1) throw new AssertionError("Historical superseded fixture was not created");
    }
}
