package org.example.delivery.demo;

import java.time.LocalDate;

import org.example.delivery.fulfillment.StationPickupCodes;
import org.example.delivery.redis.ReadCache;
import org.example.delivery.time.BeijingTime;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 演示环境的班次与合成包裹初始化。
 */
@Profile("demo-showcase & identity-demo & recipient-demo & !prod")
@Component
@EnableScheduling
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
        prepareShift(BeijingTime.now().toLocalDate());
        jdbc.sql("""
                INSERT INTO area_rule(network_id,street,community,area_id,updated_by)
                SELECT a.network_id,'演示东路','江岸示范小区',a.id,e.id FROM delivery_area a
                JOIN org_unit u ON u.id=a.network_id AND u.code='JIANGAN-DEMO'
                JOIN employee_account e ON e.unit_id=u.id AND e.login_name='dispatcher-zhou'
                WHERE a.code='EAST' AND a.active
                ON DUPLICATE KEY UPDATE id=area_rule.id
                """).update();
        seedGridRules();
        seedContractedArea();
        backfillParcels();
    }

    @Scheduled(cron = "0 0 0 * * *", zone = "Asia/Shanghai")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void prepareTodayShift() {
        prepareShift(BeijingTime.now().toLocalDate());
    }

    void prepareShift(LocalDate day) {
        jdbc.sql("""
                INSERT INTO duty_shift (unit_id, service_date, code, starts_at, ends_at)
                SELECT id, :serviceDate, 'SHOWCASE', :startsAt, :endsAt
                FROM org_unit
                WHERE code = 'JIANGAN-DEMO'
                ON DUPLICATE KEY UPDATE code = duty_shift.code
                """)
                .param("serviceDate", day)
                .param("startsAt", day.atStartOfDay())
                .param("endsAt", day.plusDays(1).atStartOfDay())
                .update();

        jdbc.sql("""
                INSERT INTO shift_member (shift_id, worker_id, duty_status)
                SELECT s.id, w.id, 'ON_DUTY'
                FROM duty_shift s
                JOIN org_unit u ON u.id = s.unit_id AND u.code = 'JIANGAN-DEMO'
                JOIN worker_profile w ON w.unit_id = u.id AND w.worker_no IN ('courier-chen', 'courier-liu')
                WHERE s.service_date = :serviceDate AND s.code = 'SHOWCASE'
                ON DUPLICATE KEY UPDATE duty_status = shift_member.duty_status
                """)
                .param("serviceDate", day)
                .update();
    }

    private void seedContractedArea() {
        jdbc.sql("""
                INSERT INTO pickup_point(network_id, site_unit_id, area_id, kind, name, address)
                SELECT a.network_id, s.id, a.id, 'PICKUP_STATION', '演示合作驿站', '演示西区'
                FROM delivery_area a JOIN org_unit u ON u.id=a.network_id AND u.code='JIANGAN-DEMO'
                JOIN org_unit s ON s.parent_id=u.id AND s.code='PICKUP-DEMO-A' AND s.active
                WHERE a.code='WEST' AND NOT EXISTS (
                    SELECT 1 FROM pickup_point p WHERE p.network_id=u.id AND p.site_unit_id=s.id
                        AND p.area_id=a.id AND p.active)
                """).update();
        jdbc.sql("""
                UPDATE delivery_area a JOIN org_unit u ON u.id=a.network_id AND u.code='JIANGAN-DEMO'
                SET a.fulfillment_mode='PICKUP_STATION',
                    a.contracted_point_id=(SELECT MIN(p.id) FROM pickup_point p
                        JOIN org_unit s ON s.id=p.site_unit_id AND s.code='PICKUP-DEMO-A' AND s.active
                        WHERE p.network_id=a.network_id AND p.area_id=a.id AND p.active AND p.kind='PICKUP_STATION')
                WHERE a.code='WEST' AND EXISTS (SELECT 1 FROM pickup_point p
                    JOIN org_unit s ON s.id=p.site_unit_id AND s.code='PICKUP-DEMO-A' AND s.active
                    WHERE p.network_id=a.network_id AND p.area_id=a.id AND p.active AND p.kind='PICKUP_STATION')
                """).update();
    }

    private void seedGridRules() {
        jdbc.sql("SELECT id FROM org_unit WHERE code = 'JIANGAN-DEMO' AND kind = 'NETWORK' AND active = TRUE")
                .query(Long.class).optional().ifPresent(network -> {
                    jdbc.sql("""
                            INSERT INTO area_grid_rule (network_id, brand_code, grid_code, area_id, updated_by)
                            SELECT a.network_id, sample.brand, sample.grid, a.id, e.id
                            FROM delivery_area a
                            JOIN employee_account e ON e.unit_id = a.network_id AND e.login_name = 'dispatcher-zhou'
                            JOIN (
                                SELECT 'SF' AS brand, '03' AS grid, 'EAST' AS area_code
                                UNION ALL SELECT 'ZTO', '05', 'WEST'
                            ) sample ON a.code = sample.area_code
                            WHERE a.network_id = :network AND a.active = TRUE
                            ON DUPLICATE KEY UPDATE id = area_grid_rule.id
                            """).param("network", network).update();
                    cache.invalidateAfterCommit("areas:" + network);
                });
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
                SELECT r.id, pt.network_id, pt.site_unit_id
                FROM delivery_result r JOIN pickup_point pt ON pt.id = r.actual_point_id
                WHERE r.parcel_id IN (:parcels) AND r.kind = 'STATION_PICKUP_READY'
                  AND pt.site_unit_id IS NOT NULL AND NULLIF(TRIM(r.pickup_code), '') IS NULL
                ORDER BY pt.site_unit_id, r.id
                """).param("parcels", parcels).query((row, index) -> new Ready(row.getLong("id"),
                        row.getLong("network_id"), row.getLong("site_unit_id"))).list();
        for (var record : ready) {
            codes.lockStation(record.network(), record.station());
            jdbc.sql("UPDATE delivery_result SET pickup_code = :code WHERE id = :id")
                    .param("code", codes.availableCode(record.network(), record.station()))
                    .param("id", record.id()).update();
        }
    }

    private record Ready(long id, long network, long station) {}
}
