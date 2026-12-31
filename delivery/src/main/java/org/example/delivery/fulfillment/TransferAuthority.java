package org.example.delivery.fulfillment;

import java.time.LocalDateTime;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;

/** The caller holds the parcel lock throughout publication or custody change. */
public final class TransferAuthority {
    private TransferAuthority() {}

    public static long publish(JdbcClient jdbc,long network,long batch,long station,long parcel,
                               long actor,long operation,LocalDateTime now,String traceId) {
        if (unresolvedLegacy(jdbc,parcel)) {
            throw new IllegalStateException("Unverified historical transfer must be reconciled before publication");
        }
        // The old per-parcel counter continued through revoke/republication. Historical items without
        // a verified version are not invented; a surviving HOME snapshot can supply the original counter.
        long version=jdbc.sql("""
                SELECT authorization_version FROM transfer_item WHERE parcel_id=:parcel
                  AND authorization_version IS NOT NULL ORDER BY id DESC LIMIT 1
                """).param("parcel",parcel).query(Long.class).optional()
                .orElseGet(()->jdbc.sql("""
                    SELECT CAST(JSON_UNQUOTE(JSON_EXTRACT(details,'$.version')) AS SIGNED)
                    FROM parcel_event WHERE legacy_source='PARCEL_AUTHORIZATION' AND legacy_pk=:parcel
                      AND JSON_UNQUOTE(JSON_EXTRACT(details,'$.kind'))='HOME_PICKUP'
                    """).param("parcel",parcel).query(Long.class).optional().orElse(-1L))+1;
        var itemKey=new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO transfer_item(network_id,batch_id,parcel_id,target_station_id,
                    authorization_status,authorization_version)
                VALUES (:network,:batch,:parcel,:station,'ACTIVE',:version)
                """).param("network",network).param("batch",batch).param("parcel",parcel)
                .param("station",station).param("version",version).update(itemKey,"id");
        long item=itemKey.getKey().longValue();
        var eventKey=new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO parcel_event(parcel_id,event_type,actor_employee_id,actor_unit_id,
                    operation_receipt_id,occurred_at,details,trace_id,transfer_item_id)
                VALUES (:parcel,'STATION_TRANSFER_AUTHORIZED',:actor,:network,:operation,:now,
                    JSON_OBJECT('batchId',:batch,'transferItemId',:itemAlias,'targetUnitId',:station),
                    :trace,:item)
                """).param("parcel",parcel).param("actor",actor).param("network",network).param("operation",operation)
                .param("now",now).param("batch",Long.toString(batch)).param("itemAlias",Long.toString(item))
                .param("station",Long.toString(station)).param("trace",traceId).param("item",item).update(eventKey,"id");
        requireOne(jdbc.sql("""
                UPDATE transfer_item SET authorization_event_id=:event WHERE id=:item
                  AND authorization_status='ACTIVE' AND authorization_event_id IS NULL
                """).param("event",eventKey.getKey().longValue()).param("item",item).update());
        return item;
    }

    // Only an actual later accepted inbound receipt, or a later proven transfer release, can
    // clear an uncertain historical item. With no comparable original event there is no safe
    // chronology; keep the gate closed rather than treating a current stage as proof.
    public static String unresolvedLegacyCondition(String parcelExpression) {
        if (!":parcel".equals(parcelExpression) && !"p.id".equals(parcelExpression)) {
            throw new IllegalArgumentException("Unsupported trusted parcel expression");
        }
        String boundary="""
                GREATEST(COALESCE(old.authorization_event_id,0),COALESCE(old.sent_event_id,0),
                         COALESCE(old.received_event_id,0),COALESCE(old.returned_event_id,0))
                """;
        return """
                EXISTS (SELECT 1 FROM transfer_item old
                  WHERE old.parcel_id=%s AND old.authorization_status='LEGACY_UNMAPPED'
                    AND (%s=0 OR (
                      NOT EXISTS(SELECT 1 FROM inbound_receipt r WHERE r.active_parcel_id=old.parcel_id
                                   AND r.scan_event_id>%s)
                      AND NOT EXISTS(SELECT 1 FROM transfer_item resolved
                        WHERE resolved.parcel_id=old.parcel_id AND resolved.authorization_status='RELEASED'
                          AND resolved.sent_event_id>%s AND resolved.release_event_id>resolved.sent_event_id))))
                """.formatted(parcelExpression,boundary,boundary,boundary);
    }

    public static boolean unresolvedLegacy(JdbcClient jdbc,long parcel) {
        return jdbc.sql("SELECT "+unresolvedLegacyCondition(":parcel"))
                .param("parcel",parcel).query(Boolean.class).single();
    }

    // V52 HOME_USED suppressed automatic routing, not manual station publishing or home pickup authorization.
    public static boolean historicalHomeVeto(JdbcClient jdbc,long parcel) {
        return jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM parcel_event e
                  WHERE e.legacy_source='PARCEL_AUTHORIZATION' AND e.legacy_pk=:parcel
                    AND JSON_UNQUOTE(JSON_EXTRACT(e.details,'$.kind'))='HOME_PICKUP'
                    AND JSON_UNQUOTE(JSON_EXTRACT(e.details,'$.status'))='USED'
                    AND NOT EXISTS (SELECT 1 FROM transfer_item i WHERE i.parcel_id=:parcel
                                    AND i.authorization_version IS NOT NULL))
                """).param("parcel",parcel).query(Boolean.class).single();
    }

    public static void linkEvent(JdbcClient jdbc,long item,long parcel,long event) {
        requireOne(jdbc.sql("""
                UPDATE parcel_event SET transfer_item_id=:item WHERE id=:event AND parcel_id=:parcel
                  AND transfer_item_id IS NULL
                """).param("item",item).param("event",event).param("parcel",parcel).update());
    }

    public static void requireOne(int updated) {
        if(updated!=1) throw new IllegalStateException("Transfer authority changed while parcel was locked");
    }
}
