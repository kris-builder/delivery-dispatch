package org.example.delivery.fulfillment;

import java.time.LocalDateTime;
import java.util.Optional;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.redis.ReadCache;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;

@Service
public class ContractedStations {
    private final JdbcClient jdbc;
    private final ReadCache cache;

    ContractedStations(JdbcClient jdbc, ReadCache cache) {
        this.jdbc = jdbc;
        this.cache = cache;
    }

    public Optional<Long> point(long parcel) {
        return jdbc.sql("""
                SELECT COALESCE(CASE WHEN ag.method = 'PICKUP' THEN ag.pickup_point_id END,
                                CASE WHEN a.fulfillment_mode = 'PICKUP_STATION' THEN a.contracted_point_id END)
                FROM parcel p
                LEFT JOIN delivery_agreement ag ON ag.active_parcel_id = p.id
                LEFT JOIN delivery_area a ON a.id = p.address_area_id AND a.network_id = p.network_id AND a.active
                WHERE p.id = :parcel
                """).param("parcel", parcel).query((row, i) -> row.getObject(1, Long.class)).optional();
    }

    void route(EmployeePrincipal actor, long parcel, long operation, LocalDateTime now) {
        if (jdbc.sql("SELECT status FROM parcel_authorization WHERE parcel_id=:parcel FOR UPDATE")
                .param("parcel", parcel).query(String.class).optional().filter(s -> !"REVOKED".equals(s)).isPresent()) return;
        // 收件人要求上门时，包干片区也不自动分拨入驿站；已进入驿站履约的件改走改上门诉求。
        if (jdbc.sql("SELECT preference_home_only FROM parcel WHERE id=:parcel")
                .param("parcel", parcel).query(Boolean.class).optional().orElse(false)) return;
        var target = jdbc.sql("""
                SELECT pt.site_unit_id, pt.id
                FROM parcel p JOIN delivery_area a ON a.id=p.address_area_id AND a.network_id=p.network_id
                LEFT JOIN delivery_agreement ag ON ag.active_parcel_id=p.id
                JOIN pickup_point pt ON pt.id=COALESCE(CASE WHEN ag.method='PICKUP' THEN ag.pickup_point_id END,
                    CASE WHEN a.fulfillment_mode='PICKUP_STATION' THEN a.contracted_point_id END)
                JOIN org_unit s ON s.id=pt.site_unit_id AND s.parent_id=p.network_id
                WHERE p.id=:parcel AND a.active AND a.fulfillment_mode='PICKUP_STATION'
                  AND pt.network_id=p.network_id AND pt.active AND pt.kind='PICKUP_STATION'
                  AND s.kind='PICKUP_STATION' AND s.active
                FOR SHARE OF a, pt, s
                """).param("parcel", parcel)
                .query((row, i) -> new Target(row.getLong(1), row.getLong(2))).optional();
        if (target.isEmpty()) return;
        if (jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM inbound_quarantine WHERE active_parcel_id=:parcel)
                    OR EXISTS(SELECT 1 FROM parcel_exception WHERE parcel_id=:parcel AND status='OPEN'
                        AND kind IN ('INTERCEPT_REFUND','REROUTE_REQUEST'))
                """).param("parcel", parcel).query(Boolean.class).single()) return;
        var driver = jdbc.sql("""
                SELECT id FROM worker_profile WHERE unit_id=:unit AND kind='TRANSFER_DRIVER' AND active
                ORDER BY id LIMIT 1 FOR SHARE
                """).param("unit", actor.unitId()).query(Long.class).optional();
        if (driver.isEmpty()) return;
        var key = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO transfer_batch(network_id,target_unit_id,driver_id,batch_no,status,published_by,published_at)
                VALUES (:unit,:station,:driver,:number,'PUBLISHED',:actor,:now)
                """).param("unit", actor.unitId()).param("station", target.get().station()).param("driver", driver.get())
                .param("number", "AUTO-" + operation + "-" + parcel).param("actor", actor.accountId()).param("now", now)
                .update(key, "id");
        long batch = key.getKey().longValue();
        var itemKey = new GeneratedKeyHolder();
        jdbc.sql("INSERT INTO transfer_item(batch_id,parcel_id) VALUES (:batch,:parcel)")
                .param("batch", batch).param("parcel", parcel).update(itemKey, "id");
        long item = itemKey.getKey().longValue();
        jdbc.sql("""
                INSERT INTO parcel_authorization(parcel_id,kind,status,unit_id,authorized_worker_id,target_unit_id,transfer_item_id)
                VALUES (:parcel,'STATION_TRANSFER','ACTIVE',:unit,:driver,:station,:item)
                ON DUPLICATE KEY UPDATE kind='STATION_TRANSFER',status='ACTIVE',unit_id=:unit,
                    authorized_worker_id=:driver,target_unit_id=:station,transfer_item_id=:item,
                    shift_id=NULL,release_id=NULL,auto_operation_id=NULL,valid_until=NULL,earliest_pickup_date=NULL,version=version+1
                """).param("parcel", parcel).param("unit", actor.unitId()).param("driver", driver.get())
                .param("station", target.get().station()).param("item", item).update();
        jdbc.sql("""
                INSERT INTO parcel_event(parcel_id,event_type,actor_employee_id,actor_unit_id,operation_receipt_id,occurred_at,details)
                VALUES (:parcel,'STATION_TRANSFER_AUTHORIZED',:actor,:unit,:operation,:now,
                        JSON_OBJECT('batchId',:batch,'transferItemId',:item,'driverId',:driver,'targetUnitId',:station))
                """).param("parcel", parcel).param("actor", actor.accountId()).param("unit", actor.unitId())
                .param("operation", operation).param("now", now).param("batch", Long.toString(batch))
                .param("item", Long.toString(item)).param("driver", Long.toString(driver.get()))
                .param("station", Long.toString(target.get().station())).update();
        cache.invalidateAfterCommit("parcel:" + parcel);
    }

    private record Target(long station, long point) {}
}
