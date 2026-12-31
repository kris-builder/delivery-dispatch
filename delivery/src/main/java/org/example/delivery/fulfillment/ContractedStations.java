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

    public Optional<Long> station(long parcel) {
        return jdbc.sql("""
                SELECT COALESCE(CASE WHEN p.task_method = 'PICKUP' THEN p.task_station_id END,
                                CASE WHEN a.fulfillment_mode = 'PICKUP_STATION' THEN a.contracted_station_id END)
                FROM parcel p
                LEFT JOIN delivery_area a ON a.id = p.address_area_id AND a.network_id = p.network_id AND a.active
                WHERE p.id = :parcel
                """).param("parcel", parcel).query((row, i) -> row.getObject(1, Long.class)).optional();
    }

    void route(EmployeePrincipal actor, long parcel, long operation, LocalDateTime now) {
        if (jdbc.sql("SELECT id FROM transfer_item WHERE active_parcel_id=:parcel FOR UPDATE")
                .param("parcel", parcel).query(Long.class).optional().isPresent()
                || TransferAuthority.historicalHomeVeto(jdbc,parcel) || TransferAuthority.unresolvedLegacy(jdbc,parcel)) return;
        // 保留已登记的上门约定：包干片区也不自动分拨入驿站。
        if (jdbc.sql("SELECT preference_home_only FROM parcel WHERE id=:parcel")
                .param("parcel", parcel).query(Boolean.class).optional().orElse(false)) return;
        var target = jdbc.sql("""
                SELECT s.id
                FROM parcel p JOIN delivery_area a ON a.id=p.address_area_id AND a.network_id=p.network_id
                JOIN org_unit s ON s.id=COALESCE(CASE WHEN p.task_method='PICKUP' THEN p.task_station_id END,
                    CASE WHEN a.fulfillment_mode='PICKUP_STATION' THEN a.contracted_station_id END)
                JOIN delivery_area site_area ON site_area.id=s.station_area_id AND site_area.network_id=p.network_id AND site_area.active
                WHERE p.id=:parcel AND a.active AND a.fulfillment_mode='PICKUP_STATION'
                  AND s.parent_id=p.network_id AND s.station_pickup_active
                  AND s.kind='PICKUP_STATION' AND s.active
                FOR SHARE OF a, site_area, s
                """).param("parcel", parcel)
                .query(Long.class).optional();
        if (target.isEmpty()) return;
        if (jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM issue_case WHERE active_quarantine_parcel_id=:parcel)
                    OR EXISTS(SELECT 1 FROM issue_case WHERE category<>'INBOUND' AND reported_parcel_id=:parcel AND status='OPEN'
                        AND kind IN ('INTERCEPT_REFUND','REROUTE_REQUEST'))
                """).param("parcel", parcel).query(Boolean.class).single()) return;
        var key = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO transfer_batch(network_id,target_unit_id,batch_no,status,published_by,published_at)
                VALUES (:unit,:station,:number,'PUBLISHED',:actor,:now)
                """).param("unit", actor.unitId()).param("station", target.get())
                .param("number", "AUTO-" + operation + "-" + parcel).param("actor", actor.accountId()).param("now", now)
                .update(key, "id");
        long batch = key.getKey().longValue();
        TransferAuthority.publish(jdbc,actor.unitId(),batch,target.get(),parcel,actor.accountId(),operation,now,null);
        cache.invalidateAfterCommit("parcel:" + parcel);
    }

}
