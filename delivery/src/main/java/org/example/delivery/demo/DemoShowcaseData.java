package org.example.delivery.demo;

import org.example.delivery.fulfillment.StationPickupCodes;
import org.example.delivery.redis.ReadCache;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 演示环境的合成包裹与规则初始化（默认在岗，不再预生成班次）。
 */
@Profile("demo-showcase & identity-demo & !prod")
@Component
class DemoShowcaseData {
    private static final String DEMO_PARCELS = """
            JOIN org_unit u ON u.id = p.network_id AND u.code = 'JIANGAN-DEMO'
            WHERE CAST(p.recipient_phone AS BINARY) IN ('+8610000000101', '+8610000000102',
                                                       '10000000101', '10000000102')
            """;

    private final StationPickupCodes codes;
    private final JdbcClient jdbc;
    private final ReadCache cache;

    DemoShowcaseData(JdbcClient jdbc, StationPickupCodes codes, ReadCache cache) {
        this.jdbc = jdbc;
        this.codes = codes;
        this.cache = cache;
    }

    @EventListener(ApplicationReadyEvent.class)
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void prepareShowcase() {
        jdbc.sql("""
                INSERT INTO area_rule(network_id,street,community,area_id,updated_by)
                SELECT a.network_id,'演示东路','江岸示范小区',a.id,e.id FROM delivery_area a
                JOIN org_unit u ON u.id=a.network_id AND u.code='JIANGAN-DEMO'
                JOIN employee e ON e.unit_id=u.id AND e.login_name='dispatcher-zhou'
                WHERE a.code='EAST' AND a.active
                ON DUPLICATE KEY UPDATE id=area_rule.id
                """).update();
        jdbc.sql("SELECT id FROM org_unit WHERE code = 'JIANGAN-DEMO' AND kind = 'NETWORK' AND active = TRUE")
                .query(Long.class).optional().ifPresent(network -> cache.invalidateAfterCommit("areas:" + network));
        seedContractedArea();
        backfillParcels();
    }

    private void seedContractedArea() {
        jdbc.sql("""
                UPDATE org_unit s JOIN org_unit u ON s.parent_id=u.id AND u.code='JIANGAN-DEMO'
                JOIN delivery_area a ON a.network_id=u.id AND a.code='WEST'
                SET s.station_area_id=a.id, s.station_pickup_name='\u6f14\u793a\u5408\u4f5c\u9a7f\u7ad9',
                    s.station_address='\u6f14\u793a\u897f\u533a', s.station_pickup_active=TRUE
                WHERE s.code='PICKUP-DEMO-A' AND s.active AND s.kind='PICKUP_STATION'
                    AND s.station_area_id IS NULL
                """).update();
        jdbc.sql("""
                UPDATE delivery_area a JOIN org_unit u ON u.id=a.network_id AND u.code='JIANGAN-DEMO'
                JOIN org_unit s ON s.parent_id=u.id AND s.code='PICKUP-DEMO-A' AND s.active
                    AND s.kind='PICKUP_STATION' AND s.station_pickup_active AND s.station_area_id=a.id
                SET a.fulfillment_mode='PICKUP_STATION', a.contracted_station_id=s.id
                WHERE a.code='WEST'
                """).update();
    }

    private void backfillParcels() {
        var parcels = jdbc.sql("SELECT p.id FROM parcel p " + DEMO_PARCELS +
                " ORDER BY p.id FOR UPDATE OF p").query(Long.class).list();
        if (parcels.isEmpty()) {
            return;
        }
        jdbc.sql("""
                UPDATE parcel SET recipient_name = CASE WHEN RIGHT(recipient_phone, 4) = '0101'
                                                        THEN '张先生' ELSE '李女士' END
                WHERE id IN (:parcels) AND NULLIF(TRIM(recipient_name), '') IS NULL
                """).param("parcels", parcels).update();

        var ready = jdbc.sql("""
                SELECT r.id,i.id AS item_id,i.network_id,i.target_station_id
                FROM transfer_item i JOIN delivery_action r ON r.id=i.ready_action_id
                WHERE i.parcel_id IN (:parcels) AND i.authorization_status='USED' AND i.active_parcel_id IS NOT NULL
                  AND r.parcel_id=i.parcel_id AND r.network_id=i.network_id AND r.actual_station_id=i.target_station_id
                  AND r.row_kind='RESULT' AND r.action_kind='STATION_PICKUP_READY'
                  AND i.ready_code IS NULL AND NULLIF(TRIM(r.pickup_code),'') IS NULL
                ORDER BY i.target_station_id,r.id
                """).param("parcels",parcels).query((row,index)->new Ready(row.getLong("id"),row.getLong("item_id"),
                    row.getLong("network_id"),row.getLong("target_station_id"))).list();
        for (var record : ready) {
            codes.lockStation(record.network(),record.station());
            String code=codes.availableCode(record.network(),record.station());
            int action=jdbc.sql("""
                    UPDATE delivery_action SET pickup_code=:code WHERE id=:id AND NULLIF(TRIM(pickup_code),'') IS NULL
                    """).param("code",code).param("id",record.id()).update();
            int item=jdbc.sql("""
                    UPDATE transfer_item SET ready_code=:code WHERE id=:id AND authorization_status='USED'
                       AND ready_action_id=:action AND ready_code IS NULL
                    """).param("code",code).param("id",record.item()).param("action",record.id()).update();
            if(action!=1 || item!=1) throw new IllegalStateException("Demo pickup code backfill lost its active item");
        }
    }

    private record Ready(long id,long item,long network,long station) {}
}
