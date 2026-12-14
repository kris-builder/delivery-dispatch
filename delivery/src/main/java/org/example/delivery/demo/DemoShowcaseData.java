package org.example.delivery.demo;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;

import org.example.delivery.fulfillment.StationPickupCodes;
import org.example.delivery.redis.ReadCache;
import org.example.delivery.time.BeijingTime;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 仅在 demo-showcase profile 生效的演示初始化：
 * - 为演示账号开通免首登改密，补充配送员小陈账号（courier-chen）
 * - 为当前北京时间日期补充全天班次（MORNING）及在岗配送员，确保投屏演示任意时段均可领件与发布
 */
@Profile("demo-showcase")
@Component
class DemoShowcaseData {
    private static final String DEMO_PARCELS = """
            JOIN org_unit u ON u.id = p.network_id AND u.code = 'JIANGAN-DEMO'
            WHERE CAST(p.recipient_phone AS BINARY) IN ('+8610000000101', '+8610000000102',
                                                       '10000000101', '10000000102')
            """;

    private final StationPickupCodes codes;
    private final JdbcClient jdbc;
    private final PasswordEncoder passwords;
    private final ReadCache cache;
    private final String demoPassword;

    DemoShowcaseData(JdbcClient jdbc, PasswordEncoder passwords, StationPickupCodes codes, ReadCache cache,
                     @Value("${delivery.demo.temporary-password:${DELIVERY_DEMO_TEMPORARY_PASSWORD:Demo1234!}}") String demoPassword) {
        this.jdbc = jdbc;
        this.codes = codes;
        this.passwords = passwords;
        this.cache = cache;
        this.demoPassword = demoPassword;
    }

    @EventListener(ApplicationReadyEvent.class)
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void prepareShowcase() {
        String encoded = passwords.encode(demoPassword);

        // 确保江岸演示账号免改密，方便登录页一键演示角色切换
        jdbc.sql("""
                UPDATE employee_account
                SET password_hash = :hash, must_change_password = FALSE, status = 'ACTIVE'
                WHERE login_name IN ('dispatcher-zhou', 'operator-xu')
                """).param("hash", encoded).update();

        // 新增或重置配送员-小陈（绑定江岸网点 worker courier-chen / 陈立）
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, worker_id, login_name, password_hash, role_code, status, must_change_password)
                SELECT u.id, w.id, 'courier-chen', :hash, 'NETWORK_COURIER', 'ACTIVE', FALSE
                FROM org_unit u
                JOIN worker_profile w ON w.unit_id = u.id AND w.worker_no = 'courier-chen'
                WHERE u.code = 'JIANGAN-DEMO'
                ON DUPLICATE KEY UPDATE
                    password_hash = VALUES(password_hash),
                    must_change_password = FALSE,
                    status = 'ACTIVE'
                """).param("hash", encoded).update();

        // 为当日（北京时间）补齐覆盖全天的演示班次与在岗配送员
        LocalDate today = BeijingTime.now().toLocalDate();
        LocalDateTime startsAt = LocalDateTime.of(today, LocalTime.of(0, 0, 0));
        LocalDateTime endsAt = LocalDateTime.of(today, LocalTime.of(23, 59, 59));

        jdbc.sql("""
                INSERT INTO duty_shift (unit_id, service_date, code, starts_at, ends_at)
                SELECT id, :serviceDate, 'MORNING', :startsAt, :endsAt
                FROM org_unit
                WHERE code = 'JIANGAN-DEMO'
                ON DUPLICATE KEY UPDATE starts_at = VALUES(starts_at), ends_at = VALUES(ends_at)
                """)
                .param("serviceDate", today)
                .param("startsAt", startsAt)
                .param("endsAt", endsAt)
                .update();

        jdbc.sql("""
                INSERT INTO shift_member (shift_id, worker_id, duty_status)
                SELECT s.id, w.id, 'ON_DUTY'
                FROM duty_shift s
                JOIN org_unit u ON u.id = s.unit_id AND u.code = 'JIANGAN-DEMO'
                JOIN worker_profile w ON w.unit_id = u.id AND w.worker_no IN ('courier-chen', 'courier-liu')
                WHERE s.service_date = :serviceDate AND s.code = 'MORNING'
                ON DUPLICATE KEY UPDATE duty_status = 'ON_DUTY'
                """)
                .param("serviceDate", today)
                .update();

        // 确保演示收件人（张先生、李女士）账号就绪
        jdbc.sql("""
                INSERT INTO recipient_account (normalized_phone)
                VALUES ('+8610000000101'), ('+8610000000102')
                ON DUPLICATE KEY UPDATE normalized_phone = recipient_account.normalized_phone
                """).update();
        seedGridRules();
        backfillParcels();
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
        jdbc.sql("""
                UPDATE delivery_result SET proof_url = '/demo-proof/signoff-sample'
                WHERE parcel_id IN (:parcels) AND kind = 'DELIVERED_TO_RECIPIENT'
                  AND NULLIF(TRIM(proof_url), '') IS NULL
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
