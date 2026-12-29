package org.example.delivery.tracking;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * M10：当前保管方业务联系方式，供收件人查件详情页直接展示。
 * 这是普通查件能力，不依赖 AI 客服会话、模型网关或内部 Facade。
 */
@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
class RecipientBusinessContacts {
    private final JdbcClient jdbc;
    private final RecipientContactProperties properties;

    RecipientBusinessContacts(JdbcClient jdbc, RecipientContactProperties properties) {
        this.jdbc = jdbc;
        this.properties = properties;
    }

    public BusinessContact contact(long parcelId) {
        Custody custody = custody(parcelId);
        String contactName = custody.unitName();
        String contactPhone = custody.unitPhone();
        if (custody.workerName() != null) {
            contactName += "（配送员 " + maskName(custody.workerName()) + "）";
        } else if (custody.pickupPointName() != null) {
            contactName = custody.pickupPointName();
            if (custody.pickupPointPhone() != null && !custody.pickupPointPhone().isBlank()) {
                contactPhone = custody.pickupPointPhone();
            }
        }
        if (contactPhone == null || contactPhone.isBlank()) {
            // 兜底仅使用明确配置的热线；未配置则保持空，前端据此不展示拨号链接。
            String hotline = properties.serviceHotline();
            contactPhone = hotline == null || hotline.isBlank() ? null : hotline;
        }
        return new BusinessContact(contactName, contactPhone);
    }

    private Custody custody(long parcelId) {
        return jdbc.sql("""
                SELECT unit.name AS unit_name, unit.business_phone AS unit_phone, w.display_name AS worker_name,
                       pt.name AS point_name, pt.business_phone AS point_phone
                FROM parcel p
                JOIN org_unit unit ON unit.id = COALESCE(p.holder_unit_id, p.network_id)
                LEFT JOIN worker_profile w ON w.id = p.holder_worker_id AND w.kind = 'NETWORK_COURIER'
                    AND p.stage = 'OUT_FOR_DELIVERY' AND p.holder_kind = 'WORKER' AND EXISTS (
                        SELECT 1 FROM trip_parcel tp JOIN delivery_trip t ON t.id = tp.trip_id
                        WHERE tp.active_parcel_id = p.id AND t.status = 'OPEN' AND t.worker_id = w.id
                          AND t.origin_unit_id = p.network_id
                    )
                LEFT JOIN pickup_point pt ON pt.network_id = p.network_id AND pt.id = COALESCE(p.holder_point_id, (
                    SELECT r.actual_point_id FROM delivery_result r
                    WHERE p.stage = 'DELIVERED' AND r.parcel_id = p.id AND NOT EXISTS (
                        SELECT 1 FROM delivery_result newer WHERE newer.supersedes_result_id = r.id
                    )
                    ORDER BY r.completed_at DESC, r.id DESC LIMIT 1
                ))
                WHERE p.id = :id
                """).param("id", parcelId).query((row, index) -> new Custody(row.getString("unit_name"),
                row.getString("unit_phone"), row.getString("worker_name"),
                row.getString("point_name"), row.getString("point_phone"))).single();
    }

    private static String maskName(String name) {
        return name.isBlank() ? "**" : name.substring(0, name.offsetByCodePoints(0, 1)) + "**";
    }

    private record Custody(String unitName, String unitPhone, String workerName,
                           String pickupPointName, String pickupPointPhone) {}

    record BusinessContact(String contactName, String businessPhone) {}
}