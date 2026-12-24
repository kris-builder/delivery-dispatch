package org.example.delivery.tracking;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.example.delivery.time.BeijingTime;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
class AiSupportFacadeService {
    private final RecipientParcels parcels;
    private final JdbcClient jdbc;
    private final ParcelScopeTokenService tokens;
    private final AiSupportProperties properties;

    AiSupportFacadeService(RecipientParcels parcels, JdbcClient jdbc, ParcelScopeTokenService tokens,
                           AiSupportProperties properties) {
        this.parcels = parcels;
        this.jdbc = jdbc;
        this.tokens = tokens;
        this.properties = properties;
    }

    public Optional<Snapshot> read(String phone, long parcelId) {
        return parcels.detail(phone, parcelId).map(detail -> snapshot(detail, parcelId));
    }

    public Optional<Snapshot> read(ParcelScopeTokenService.Scope scope, long parcelId) {
        return jdbc.sql("SELECT recipient_phone FROM parcel WHERE id = :id")
                .param("id", parcelId).query(String.class).optional()
                .map(phone -> phone.startsWith("+86") ? phone : "+86" + phone)
                .filter(phone -> tokens.matchesOwner(scope, phone))
                .flatMap(phone -> read(phone, parcelId));
    }

    private Snapshot snapshot(RecipientParcels.Detail detail, long parcelId) {
        Custody custody = custody(parcelId);
        AiTimelineView timeline = timeline(parcelId);
        List<String> openExceptions = jdbc.sql("""
                SELECT DISTINCT CASE WHEN kind = 'HOME_DELIVERY_REQUESTED' THEN 'REROUTE_REQUEST' ELSE kind END AS public_kind
                FROM parcel_exception WHERE parcel_id = :id AND status = 'OPEN' ORDER BY public_kind
                """).param("id", parcelId).query(String.class).list();
        AiEtaView eta = eta(detail, custody.pickupPointName());
        AiPickupView pickup = pickup(detail, custody, openExceptions);
        TimelineEvent latest = timeline.events().isEmpty() ? null : timeline.events().getLast();
        String status = status(custody.stage(), pickup.status(), latest);
        if (pickup.rerouteRequested()) {
            status += "。改上门诉求由网点跟进，仍按原自取约定和保管状态处理";
        }
        String stateSummary = status + "。";
        String summary = "运单 " + detail.waybillNo() + "，当前：" + stateSummary;
        var latestHandover = timeline.events().reversed().stream()
                .filter(event -> !List.of("REROUTE_REQUEST", "DELIVERY_FAILED", "STATION_PICKUP_READY")
                        .contains(event.eventType())).findFirst();
        if (latestHandover.isPresent()) {
            var handover = latestHandover.orElseThrow();
            summary += " 最近可核验记录：" + handover.occurredAt() + " " + handover.label() + "。";
        }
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
            contactPhone = properties.serviceHotline();
        }
        var manual = new ManualSupportInfo(contactName, contactPhone, summary);
        var facts = new AiParcelFacts(detail.parcelId(), detail.waybillNo(), custody.stage(), custody.holderKind(),
                custody.holderUnitId(), custody.holderWorkerId(), custody.holderPointId(), detail.agreedMethod(),
                pickup.status(), openExceptions, latest, eta.eta(), eta.actualDelivery(),
                new BusinessContact(contactName, contactPhone), stateSummary, latestHandover.orElse(null),
                failureReason(parcelId, custody.stage()), approvedDamage(parcelId));
        return new Snapshot(facts, timeline, eta, pickup, manual);
    }

    private String failureReason(long parcelId, String stage) {
        if (!List.of("PENDING_STATION_RETURN", "STATION_RETURNED", "RETURNED_UPSTREAM").contains(stage)) {
            return null;
        }
        return jdbc.sql("""
                SELECT CASE WHEN a.reason_code IN ('RECIPIENT_UNREACHABLE', 'ACCESS_BLOCKED')
                    THEN a.reason_code ELSE '' END
                FROM parcel_event e
                LEFT JOIN delivery_attempt a ON a.event_id = e.id AND a.parcel_id = e.parcel_id
                    AND a.result_code = 'FAILED'
                WHERE e.parcel_id = :id AND e.event_type IN (
                    'DELIVERY_FAILED', 'COURIER_PICKED_UP', 'COURIER_LOAD_RETURNED', 'STATION_TRANSFER_SENT'
                )
                ORDER BY e.occurred_at DESC, e.id DESC LIMIT 1
                """).param("id", parcelId).query(String.class).optional()
                .filter(reason -> !reason.isEmpty()).orElse(null);
    }

    private String approvedDamage(long parcelId) {
        boolean approved = jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM parcel_exception e JOIN exception_action a ON a.exception_id = e.id
                    WHERE e.parcel_id = :id AND e.kind = 'DAMAGED' AND e.status = 'APPROVED_CONTINUE'
                      AND a.action_type = 'RECIPIENT_APPROVED_CONTINUE' AND a.actor_id IS NOT NULL
                      AND JSON_UNQUOTE(JSON_EXTRACT(a.details, '$.damageScope')) = 'OUTER_PACKAGING'
                      AND JSON_TYPE(JSON_EXTRACT(a.details, '$.evidenceRef')) = 'STRING'
                      AND TRIM(JSON_UNQUOTE(JSON_EXTRACT(a.details, '$.evidenceRef'))) <> ''
                )
                """).param("id", parcelId).query(Boolean.class).single();
        return approved ? "APPROVED_CONTINUE" : null;
    }

    private Custody custody(long parcelId) {
        return jdbc.sql("""
                SELECT p.stage, p.holder_kind, p.holder_unit_id, p.holder_worker_id, p.holder_point_id,
                       unit.name AS unit_name, unit.business_phone AS unit_phone, w.display_name AS worker_name,
                       pt.name AS point_name, pt.business_phone AS point_phone,
                       EXISTS (
                           SELECT 1 FROM delivery_result ready
                           WHERE ready.parcel_id = p.id AND ready.kind = 'STATION_PICKUP_READY'
                             AND ready.actual_point_id = p.holder_point_id
                             AND ready.event_id > COALESCE((
                                 SELECT MAX(arrival.id) FROM parcel_event arrival
                                 WHERE arrival.parcel_id = p.id AND arrival.event_type = 'STATION_TRANSFER_RECEIVED'
                             ), 0)
                       ) AS pickup_ready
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
                """).param("id", parcelId).query((row, index) -> new Custody(row.getString("stage"),
                row.getString("holder_kind"), row.getString("holder_unit_id"), row.getString("holder_worker_id"),
                row.getString("holder_point_id"), row.getString("unit_name"), row.getString("unit_phone"),
                row.getString("worker_name"), row.getString("point_name"), row.getString("point_phone"),
                row.getBoolean("pickup_ready"))).single();
    }

    private AiTimelineView timeline(long parcelId) {
        return new AiTimelineView(jdbc.sql("""
                SELECT e.id, e.event_type, e.occurred_at
                FROM parcel_event e
                WHERE e.parcel_id = :id AND e.event_type IN (
                    'INBOUND_RECEIVED', 'COURIER_PICKED_UP', 'COURIER_LOAD_RETURNED', 'DELIVERED_TO_RECIPIENT',
                    'DELIVERY_FAILED', 'STATION_RETURN_RECEIVED', 'TRANSFER_RETURN_RECEIVED',
                    'STATION_TRANSFER_SENT', 'STATION_TRANSFER_RECEIVED', 'STATION_PICKUP_READY',
                    'STATION_PICKED_UP', 'INBOUND_RETURNED_UPSTREAM', 'HOME_DELIVERY_REQUESTED', 'REROUTE_REQUEST'
                ) AND NOT EXISTS (
                    SELECT 1 FROM inbound_receipt r WHERE r.scan_event_id = e.id AND r.voided_at IS NOT NULL
                )
                ORDER BY e.occurred_at, e.id
                """).param("id", parcelId).query((row, index) -> {
            String event = switch (row.getString("event_type")) {
                case "STATION_TRANSFER_RECEIVED" -> "STATION_ARRIVED";
                case "INBOUND_RETURNED_UPSTREAM" -> "RETURNED";
                case "TRANSFER_RETURN_RECEIVED" -> "STATION_RETURN_RECEIVED";
                case "HOME_DELIVERY_REQUESTED" -> "REROUTE_REQUEST";
                default -> row.getString("event_type");
            };
            return new TimelineEvent(row.getString("id"), event, label(event),
                    BeijingTime.fromDatabase(row.getObject("occurred_at", LocalDateTime.class)));
        }).list());
    }

    private static AiEtaView eta(RecipientParcels.Detail detail, String pickupPointName) {
        var value = detail.eta();
        var estimated = value != null && "AVAILABLE".equals(value.availabilityStatus()) && value.etaFrom() != null
                && value.etaUntil() != null && value.etaUntil().isAfter(BeijingTime.fromDatabase(BeijingTime.now()))
                ? new EstimatedWindow(value.etaFrom(), value.etaUntil(), value.calculatedAt(), "AVAILABLE") : null;
        var actual = detail.actualDelivery();
        return new AiEtaView(estimated, actual == null ? null
                : new ActualDelivery(actual.deliveredAt(), actual.kind(), pickupPointName, actual.signType()));
    }

    private static AiPickupView pickup(RecipientParcels.Detail detail, Custody custody, List<String> openExceptions) {
        String status = null;
        if ("PICKUP_STATION".equals(custody.holderKind())) {
            status = custody.pickupReady() ? "STATION_PICKUP_READY" : "STATION_ARRIVED";
        } else if (detail.actualDelivery() != null && "STATION_PICKED_UP".equals(detail.actualDelivery().kind())) {
            status = "STATION_PICKED_UP";
        }
        return new AiPickupView(status, detail.agreedMethod(), custody.pickupPointName(),
                custody.pickupPointPhone(), openExceptions.contains("REROUTE_REQUEST"));
    }

    private static String status(String stage, String pickup, TimelineEvent latest) {
        if (pickup != null) {
            return label(pickup);
        }
        return switch (stage) {
            case "EXPECTED" -> "待网点入站";
            case "IN_STATION" -> "在网点保管";
            case "QUARANTINED" -> "网点异常件待核实";
            case "DAMAGED_CLOSED" -> "破损处置已结案";
            case "OUT_FOR_DELIVERY" -> "配送中";
            case "PENDING_STATION_RETURN" -> label("DELIVERY_FAILED");
            case "STATION_RETURNED" -> label("STATION_RETURN_RECEIVED");
            case "RETURNED_UPSTREAM" -> label("RETURNED");
            case "IN_TRANSFER" -> "正在向驿站转运";
            case "DELIVERED" -> "已送达";
            default -> latest == null ? "暂无可核验的履约记录" : latest.label();
        };
    }

    private static String label(String event) {
        return switch (event) {
            case "INBOUND_RECEIVED" -> "网点已入站";
            case "COURIER_PICKED_UP" -> "配送员已领件";
            case "COURIER_LOAD_RETURNED" -> "配送员已回库";
            case "DELIVERED_TO_RECIPIENT" -> "已送达";
            case "DELIVERY_FAILED" -> "未妥投，待网点实收返件";
            case "STATION_RETURN_RECEIVED" -> "网点已实际收回";
            case "STATION_TRANSFER_SENT" -> "已发往驿站";
            case "STATION_ARRIVED" -> "驿站已接收，待备货";
            case "STATION_PICKUP_READY" -> "驿站已备好待取";
            case "STATION_PICKED_UP" -> "驿站包裹已领取";
            case "RETURNED" -> "已退回上游";
            case "REROUTE_REQUEST" -> "已登记改上门诉求";
            default -> "履约状态已更新";
        };
    }

    private static String maskName(String name) {
        return name.isBlank() ? "**" : name.substring(0, name.offsetByCodePoints(0, 1)) + "**";
    }

    private record Custody(String stage, String holderKind, String holderUnitId, String holderWorkerId,
                           String holderPointId, String unitName, String unitPhone, String workerName,
                           String pickupPointName, String pickupPointPhone, boolean pickupReady) {}
    record Snapshot(AiParcelFacts facts, AiTimelineView timeline, AiEtaView eta, AiPickupView pickup,
                    ManualSupportInfo manualSupport) {}
    record AiParcelFacts(String parcelId, String waybillNo, String stage, String holderKind, String holderUnitId,
                         String holderWorkerId, String holderPointId, String agreedMethod, String pickupStatus,
                         List<String> openExceptions, TimelineEvent latestEvent, EstimatedWindow eta,
                         ActualDelivery actualDelivery, BusinessContact businessContact, String statusSummary,
                         TimelineEvent latestHandover, String failureReason, String damageResolution) {}
    record AiTimelineView(List<TimelineEvent> events) {}
    record TimelineEvent(String eventId, String eventType, String label, OffsetDateTime occurredAt) {}
    record AiEtaView(EstimatedWindow eta, ActualDelivery actualDelivery) {}
    record EstimatedWindow(OffsetDateTime etaFrom, OffsetDateTime etaUntil, OffsetDateTime calculatedAt,
                           String availabilityStatus) {}
    record ActualDelivery(OffsetDateTime deliveredAt, String kind, String pickupPointName,
                          @JsonInclude(JsonInclude.Include.NON_NULL) String signType) {}
    record AiPickupView(String status, String agreedMethod, String pickupPointName, String businessPhone,
                        boolean rerouteRequested) {}
    record BusinessContact(String contactName, String businessPhone) {}
    record ManualSupportInfo(String contactName, String contactPhone, String verificationSummary) {}
}
