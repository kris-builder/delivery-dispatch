package db.migration;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.zip.CRC32;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Stop writers and verify a V52 backup. MySQL DDL auto-commits; restore
 * the backup on partial failure, never blindly repair and rerun. */
public class V53__Merge_transfer_authorization extends BaseJavaMigration {
    private static final String SNAPSHOT = "AUTHORIZATION_SNAPSHOT_MIGRATED";
    private static final String SCHEMA = """
        SELECT (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()
                 AND table_type='BASE TABLE' AND table_name IN
                   ('transfer_batch','transfer_item','parcel_authorization','parcel_event','delivery_action'))<>5
          OR (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                 AND table_name='parcel_authorization' AND column_name IN
                  ('parcel_id','kind','status','unit_id','authorized_employee_id','target_unit_id',
                   'transfer_item_id','valid_until','earliest_pickup_date','version'))<>10
          OR NOT EXISTS (SELECT 1 FROM information_schema.table_constraints
                 WHERE constraint_schema=DATABASE() AND table_name='parcel_event' AND constraint_name='ck_task_event_shape')
          OR EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND
                 ((table_name='parcel_event' AND column_name='transfer_item_id')
                  OR (table_name='transfer_item' AND column_name IN
                    ('network_id','target_station_id','authorization_event_id','authorization_status',
                     'authorization_version','valid_until','earliest_pickup_date','release_event_id',
                     'ready_action_id','pickup_action_id','ready_code','code_expires_at','active_parcel_id',
                     'active_code','legacy_auth_snapshot_id','action_row_kind','ready_action_kind','pickup_action_kind'))))
          OR EXISTS (SELECT 1 FROM information_schema.statistics WHERE table_schema=DATABASE() AND
                 ((table_name='transfer_batch' AND index_name IN ('uq_transfer_batch_network_id','uq_transfer_batch_network_target'))
                  OR (table_name='parcel_event' AND index_name='uq_event_transfer_item_identity')
                  OR (table_name='delivery_action' AND index_name='uq_action_parcel_station_type')
                  OR (table_name='transfer_item' AND index_name IN ('uq_transfer_item_network_id',
                    'uq_transfer_item_batch_id','uq_transfer_item_network_batch_id','uq_transfer_item_active_parcel',
                    'uq_transfer_item_active_code','ix_transfer_item_station_status','ix_transfer_item_parcel_status'))))
          OR EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
                 AND table_name='parcel_event' AND column_name='occurred_at' AND is_nullable='YES')
          OR EXISTS (SELECT 1 FROM information_schema.key_column_usage WHERE referenced_table_schema=DATABASE()
                 AND referenced_table_name='parcel_authorization')
          OR EXISTS (SELECT 1 FROM parcel_event WHERE event_type='AUTHORIZATION_SNAPSHOT_MIGRATED'
                 OR legacy_source='PARCEL_AUTHORIZATION')
        """;
    private static final List<String> GUARDS = List.of(
        """
        SELECT EXISTS (SELECT 1 FROM transfer_batch b
            LEFT JOIN org_unit n ON n.id=b.network_id LEFT JOIN org_unit s ON s.id=b.target_unit_id
            WHERE n.id IS NULL OR n.kind<>'NETWORK' OR s.id IS NULL OR s.kind<>'PICKUP_STATION'
              OR NOT (s.parent_id <=> b.network_id))
        """,
        """
        SELECT EXISTS (SELECT 1 FROM transfer_item i
            LEFT JOIN transfer_batch b ON b.id=i.batch_id LEFT JOIN parcel p ON p.id=i.parcel_id
            WHERE b.id IS NULL OR p.id IS NULL OR p.network_id<>b.network_id
              OR (i.sent_event_id IS NOT NULL AND i.received_event_id IS NOT NULL AND i.sent_event_id>=i.received_event_id)
              OR (i.sent_event_id IS NOT NULL AND i.returned_event_id IS NOT NULL AND i.sent_event_id>=i.returned_event_id)
              OR (i.received_event_id IS NOT NULL AND i.returned_event_id IS NOT NULL))
        """,
        """
        SELECT EXISTS (SELECT 1 FROM parcel_authorization a
            LEFT JOIN parcel p ON p.id=a.parcel_id LEFT JOIN employee w ON w.id=a.authorized_employee_id
            LEFT JOIN transfer_item i ON i.id=a.transfer_item_id LEFT JOIN transfer_batch b ON b.id=i.batch_id
            WHERE p.id IS NULL OR p.network_id<>a.unit_id OR a.version<0
              OR (a.authorized_employee_id IS NOT NULL AND
                    (w.id IS NULL OR w.network_id<>a.unit_id OR w.unit_id<>a.unit_id))
              OR NOT (
                   (a.kind='HOME_PICKUP' AND a.status IN ('USED','REVOKED') AND a.valid_until IS NOT NULL
                       AND a.target_unit_id IS NULL AND a.transfer_item_id IS NULL)
                OR (a.kind='STATION_TRANSFER' AND a.status IN ('ACTIVE','USED','REVOKED')
                       AND a.authorized_employee_id IS NULL AND i.id IS NOT NULL AND b.id IS NOT NULL
                       AND i.parcel_id=a.parcel_id AND b.network_id=a.unit_id
                       AND (b.target_unit_id <=> a.target_unit_id))))
        """,
        """
        SELECT EXISTS (SELECT 1 FROM (
            SELECT sent_event_id AS event_id FROM transfer_item WHERE sent_event_id IS NOT NULL
            UNION ALL SELECT received_event_id FROM transfer_item WHERE received_event_id IS NOT NULL
            UNION ALL SELECT returned_event_id FROM transfer_item WHERE returned_event_id IS NOT NULL
            ) a GROUP BY event_id HAVING COUNT(*)<>1)
        """,
        """
        SELECT EXISTS (SELECT 1 FROM delivery_action a
            LEFT JOIN parcel_event e ON e.id=a.event_id
            LEFT JOIN employee ea ON ea.id=e.actor_employee_id
            LEFT JOIN operation_receipt o ON o.id=e.operation_receipt_id
            LEFT JOIN parcel p ON p.id=a.parcel_id LEFT JOIN org_unit s ON s.id=a.actual_station_id
            WHERE a.row_kind='RESULT' AND a.action_kind IN ('STATION_PICKUP_READY','STATION_PICKED_UP')
              AND (e.id IS NULL OR p.id IS NULL OR e.parcel_id<>a.parcel_id
                OR ea.id IS NULL OR ea.network_id<>p.network_id OR ea.unit_id<>e.actor_unit_id
                OR o.id IS NULL OR o.actor_type<>'EMPLOYEE' OR NOT(o.actor_id <=> e.actor_employee_id)
                OR a.network_id<>p.network_id OR e.event_type<>a.action_kind OR s.id IS NULL OR s.kind<>'PICKUP_STATION'
                OR NOT (s.parent_id <=> p.network_id) OR NOT (e.actor_unit_id <=> s.id)))
        """,
        """
        SELECT EXISTS (SELECT 1 FROM delivery_action a
            LEFT JOIN transfer_item i ON i.parcel_id=a.parcel_id AND i.received_event_id=a.station_receipt_event_id
            LEFT JOIN transfer_batch b ON b.id=i.batch_id
            WHERE a.row_kind='RESULT' AND a.action_kind IN ('STATION_PICKUP_READY','STATION_PICKED_UP')
              AND a.station_receipt_event_id IS NOT NULL
              AND (i.id IS NULL OR b.id IS NULL OR NOT(b.target_unit_id <=> a.actual_station_id)
                OR a.event_id<=a.station_receipt_event_id))
        """
    );
    private static final String EVENT_BASE = """
        SELECT EXISTS (SELECT 1 FROM transfer_item i JOIN transfer_batch b ON b.id=i.batch_id
          LEFT JOIN parcel_event e ON e.id=i.%s
          LEFT JOIN operation_receipt o ON o.id=e.operation_receipt_id
          LEFT JOIN employee ea ON ea.id=e.actor_employee_id
          LEFT JOIN custody_handover h ON h.event_id=e.id
          LEFT JOIN employee fw ON fw.id=h.from_employee_id
          LEFT JOIN employee tw ON tw.id=h.to_employee_id
          WHERE i.%s IS NOT NULL AND
          (e.id IS NULL OR o.id IS NULL OR e.parcel_id<>i.parcel_id OR e.event_type<>'%s'
           OR ea.id IS NULL OR ea.network_id<>b.network_id OR ea.unit_id<>e.actor_unit_id
           OR o.actor_type<>'EMPLOYEE' OR NOT(o.actor_id <=> e.actor_employee_id)
           OR h.event_id IS NULL OR NOT(e.actor_unit_id <=> %s)
           OR (JSON_CONTAINS_PATH(e.details,'one','$.transferItemId')
                 AND NOT(BINARY JSON_UNQUOTE(JSON_EXTRACT(e.details,'$.transferItemId')) <=> BINARY CAST(i.id AS CHAR)))
           OR (JSON_CONTAINS_PATH(e.details,'one','$.batchId')
                 AND NOT(BINARY JSON_UNQUOTE(JSON_EXTRACT(e.details,'$.batchId')) <=> BINARY CAST(i.batch_id AS CHAR)))
           OR NOT COALESCE((%s),FALSE)))
        """;
    private static final String FROM_NETWORK = """
        (h.from_kind='NETWORK' AND h.from_unit_id <=> b.network_id
            AND h.from_employee_id IS NULL AND h.from_station_id IS NULL)
        """;
    private static final String TO_NETWORK = """
        (h.to_kind='NETWORK' AND h.to_unit_id <=> b.network_id
            AND h.to_employee_id IS NULL AND h.to_station_id IS NULL)
        """;
    private static final String FROM_DRIVER = """
        (h.from_kind='WORKER' AND h.from_unit_id IS NULL AND h.from_station_id IS NULL
           AND fw.id IS NOT NULL AND fw.network_id=b.network_id AND fw.unit_id=b.network_id
           AND fw.legacy_worker_kind='TRANSFER_DRIVER')
        """;
    private static final String TO_DRIVER = """
        (h.to_kind='WORKER' AND h.to_unit_id IS NULL AND h.to_station_id IS NULL
           AND tw.id IS NOT NULL AND tw.network_id=b.network_id AND tw.unit_id=b.network_id
           AND tw.legacy_worker_kind='TRANSFER_DRIVER')
        """;
    private static final String TO_STATION = """
        (h.to_kind='PICKUP_STATION' AND h.to_station_id <=> b.target_unit_id
            AND h.to_unit_id IS NULL AND h.to_employee_id IS NULL)
        """;
    private static final List<String> EVENT_GUARDS = List.of(
        EVENT_BASE.formatted("sent_event_id","sent_event_id","STATION_TRANSFER_SENT","b.network_id",
                FROM_NETWORK+" AND ("+TO_NETWORK+" OR "+TO_DRIVER+")"),
        EVENT_BASE.formatted("received_event_id","received_event_id","STATION_TRANSFER_RECEIVED","b.target_unit_id",
                "("+FROM_NETWORK+" OR "+FROM_DRIVER+") AND "+TO_STATION),
        EVENT_BASE.formatted("returned_event_id","returned_event_id","TRANSFER_RETURN_RECEIVED","b.network_id",
                "("+FROM_NETWORK+" OR "+FROM_DRIVER+") AND "+TO_NETWORK),
        """
        SELECT EXISTS (SELECT 1 FROM transfer_item i
            JOIN custody_handover s ON s.event_id=i.sent_event_id
            JOIN custody_handover h ON h.event_id=COALESCE(i.received_event_id,i.returned_event_id)
            WHERE s.to_kind='WORKER' AND h.from_kind='WORKER'
              AND NOT (s.to_employee_id <=> h.from_employee_id))
        """
    );
    private static final String AUTH_EVENTS = """
        SELECT i.id AS item_id,e.id AS event_id
        FROM transfer_item i JOIN transfer_batch b ON b.id=i.batch_id
        JOIN parcel_event e ON e.parcel_id=i.parcel_id AND e.event_type='STATION_TRANSFER_AUTHORIZED'
          AND BINARY JSON_UNQUOTE(JSON_EXTRACT(e.details,'$.transferItemId'))=BINARY CAST(i.id AS CHAR)
          AND BINARY JSON_UNQUOTE(JSON_EXTRACT(e.details,'$.batchId'))=BINARY CAST(i.batch_id AS CHAR)
          AND BINARY JSON_UNQUOTE(JSON_EXTRACT(e.details,'$.targetUnitId'))=BINARY CAST(b.target_unit_id AS CHAR)
        JOIN employee actor ON actor.id=e.actor_employee_id AND actor.network_id=b.network_id AND actor.unit_id=b.network_id
        JOIN operation_receipt o ON o.id=e.operation_receipt_id AND o.actor_type='EMPLOYEE' AND o.actor_id=e.actor_employee_id
        WHERE e.actor_unit_id=b.network_id
        """;
    private static final String ITEMS = """
        SELECT i.id AS item_id,i.batch_id,i.parcel_id,b.network_id,b.target_unit_id,
               i.sent_event_id,i.received_event_id,i.returned_event_id,
               a.status,a.version,a.valid_until,a.earliest_pickup_date,
               p.stage,p.holder_kind,p.holder_unit_id,p.holder_employee_id,p.holder_station_id,p.assigned_employee_id
        FROM transfer_item i JOIN transfer_batch b ON b.id=i.batch_id JOIN parcel p ON p.id=i.parcel_id
        LEFT JOIN parcel_authorization a ON a.transfer_item_id=i.id AND a.kind='STATION_TRANSFER'
        ORDER BY i.parcel_id,i.id
        """;
    private static final String ACTIONS = """
        SELECT a.id,a.parcel_id,a.event_id,a.action_kind,a.actual_station_id,a.station_receipt_event_id,
               a.pickup_code,a.code_expires_at,a.occurred_at,a.legacy_source,
               (SELECT MAX(ce.id) FROM parcel_event ce JOIN custody_handover ch ON ch.event_id=ce.id
                 WHERE ce.parcel_id=a.parcel_id AND ce.id<a.event_id) AS prior_custody,
               (h.event_id IS NOT NULL AND h.from_kind='PICKUP_STATION'
                AND (h.from_station_id <=> a.actual_station_id)
                AND h.from_unit_id IS NULL AND h.from_employee_id IS NULL AND h.to_kind='RECIPIENT'
                AND h.to_unit_id IS NULL AND h.to_employee_id IS NULL AND h.to_station_id IS NULL) AS pickup_custody
        FROM delivery_action a LEFT JOIN custody_handover h ON h.event_id=a.event_id
        WHERE a.row_kind='RESULT' AND a.action_kind IN ('STATION_PICKUP_READY','STATION_PICKED_UP')
        ORDER BY a.parcel_id,a.event_id
        """;
    private static final String REVOKES = """
        SELECT e.parcel_id,e.id,e.actor_unit_id
        FROM parcel_event e JOIN operation_receipt o ON o.id=e.operation_receipt_id
        WHERE e.event_type IN ('INTERCEPT_REFUND','REROUTE_REQUEST')
          AND JSON_TYPE(JSON_EXTRACT(e.details,'$.authorizationRevoked'))='BOOLEAN'
          AND JSON_UNQUOTE(JSON_EXTRACT(e.details,'$.authorizationRevoked'))='true'
          AND o.actor_type='WEBHOOK' AND o.actor_id=e.actor_unit_id
        ORDER BY e.parcel_id,e.id
        """;
    private record Item(long id,long batch,long parcel,long network,long station,Long sent,Long received,Long returned,
                        String currentStatus,Long version,LocalDateTime validUntil,LocalDate earliest,String stage,
                        String holderKind,Long holderUnit,Long holderEmployee,Long holderStation,Long assigned) {}
    private record Action(long id,long parcel,long event,String kind,long station,Long receipt,String code,
                          LocalDateTime expiry,LocalDateTime occurred,boolean custody,String legacySource,Long priorCustody) {}
    private record Revocation(long id,long network) {}
    private record Mapping(Item item,Long authorization,String status,Long release,Action ready,Action pickup) {}
    private record Plan(List<Mapping> mappings,Map<Long,Long> eventItems) {}

    private static final String ITEM_COLUMNS = """
        ALTER TABLE transfer_item ADD COLUMN network_id BIGINT NULL,
            ADD COLUMN target_station_id BIGINT NULL, ADD COLUMN authorization_event_id BIGINT NULL,
            ADD COLUMN authorization_status VARCHAR(32) NULL, ADD COLUMN authorization_version BIGINT NULL,
            ADD COLUMN valid_until DATETIME(6) NULL, ADD COLUMN earliest_pickup_date DATE NULL,
            ADD COLUMN release_event_id BIGINT NULL, ADD COLUMN ready_action_id BIGINT NULL,
            ADD COLUMN pickup_action_id BIGINT NULL, ADD COLUMN ready_code VARCHAR(16) NULL,
            ADD COLUMN code_expires_at DATETIME(6) NULL, ADD COLUMN legacy_auth_snapshot_id BIGINT NULL
        """;
    private static final String SNAPSHOT_PAYLOAD = """
        JSON_OBJECT('parcelId',a.parcel_id,'kind',a.kind,'status',a.status,'unitId',a.unit_id,
            'authorizedEmployeeId',a.authorized_employee_id,'targetUnitId',a.target_unit_id,
            'transferItemId',a.transfer_item_id,'validUntil',CAST(a.valid_until AS CHAR),
            'earliestPickupDate',CAST(a.earliest_pickup_date AS CHAR),'version',a.version)
        """;
    private static final String SNAPSHOT_INSERT = """
        INSERT INTO parcel_event(parcel_id,event_type,actor_employee_id,actor_unit_id,
            operation_receipt_id,occurred_at,details,legacy_source,legacy_pk,migration_recorded_at,transfer_item_id)
        SELECT a.parcel_id,'AUTHORIZATION_SNAPSHOT_MIGRATED',NULL,NULL,NULL,NULL,
        """+SNAPSHOT_PAYLOAD+"""
           ,'PARCEL_AUTHORIZATION',a.parcel_id,CURRENT_TIMESTAMP(6),a.transfer_item_id
        FROM parcel_authorization a ORDER BY a.parcel_id
        """;
    private static final String SNAPSHOT_VERIFY = """
        SELECT EXISTS (SELECT 1 FROM parcel_authorization a
          LEFT JOIN parcel_event e ON e.legacy_source='PARCEL_AUTHORIZATION' AND e.legacy_pk=a.parcel_id
          WHERE e.id IS NULL OR e.parcel_id<>a.parcel_id OR e.event_type<>'AUTHORIZATION_SNAPSHOT_MIGRATED'
            OR NOT(e.transfer_item_id <=> a.transfer_item_id) OR e.actor_unit_id IS NOT NULL
            OR e.actor_employee_id IS NOT NULL OR e.operation_receipt_id IS NOT NULL OR e.occurred_at IS NOT NULL
            OR e.migration_recorded_at IS NULL OR NOT(e.details <=>
        """+SNAPSHOT_PAYLOAD+"""
           )) OR (SELECT COUNT(*) FROM parcel_authorization)<>
                  (SELECT COUNT(*) FROM parcel_event WHERE legacy_source='PARCEL_AUTHORIZATION')
        """;
    private static final String SNAPSHOT_BRANCH = """
        (event_type='AUTHORIZATION_SNAPSHOT_MIGRATED' AND occurred_at IS NULL AND actor_unit_id IS NULL
          AND actor_employee_id IS NULL AND operation_receipt_id IS NULL
          AND legacy_source IS NOT NULL AND legacy_source='PARCEL_AUTHORIZATION'
          AND legacy_pk IS NOT NULL AND legacy_pk=parcel_id AND migration_recorded_at IS NOT NULL
          AND task_method IS NULL AND task_home_address IS NULL AND task_station_id IS NULL
          AND task_target_area_id IS NULL AND task_source IS NULL AND task_confirmed_employee_id IS NULL
          AND task_confirmed_at IS NULL AND task_consent_reference IS NULL AND task_revision IS NULL
          AND task_superseded_at IS NULL AND task_network_id IS NULL
          AND cause_event_id IS NULL AND source_receipt_id IS NULL AND task_source_batch_id IS NULL)
        """;
    // This is the exact V51 ck_task_event_shape predicate as authored in V51. The metadata
    // representation may escape quotation marks; never put catalog SQL into a new ALTER.
    private static final String V51_EVENT_SHAPE = """
        (event_type NOT IN ('TASK_SNAPSHOT_MIGRATED','TASK_RECORDED','TASK_SNAPSHOT_SYNTHETIC')
        AND operation_receipt_id IS NOT NULL AND actor_unit_id IS NOT NULL AND
        task_method IS NULL AND task_home_address IS NULL AND task_station_id IS NULL AND task_target_area_id IS NULL
        AND task_source IS NULL AND task_confirmed_employee_id IS NULL AND task_confirmed_at IS NULL
        AND task_consent_reference IS NULL AND task_revision IS NULL
        AND task_network_id IS NULL AND task_superseded_at IS NULL AND legacy_source IS NULL AND legacy_pk IS NULL
        AND migration_recorded_at IS NULL AND cause_event_id IS NULL AND source_receipt_id IS NULL AND task_source_batch_id IS NULL)
        OR (event_type IN ('TASK_SNAPSHOT_MIGRATED','TASK_RECORDED','TASK_SNAPSHOT_SYNTHETIC') AND
        ((task_method='HOME' AND task_home_address IS NOT NULL AND CHAR_LENGTH(TRIM(task_home_address))>0 AND task_station_id IS NULL)
        OR (task_method='PICKUP' AND task_station_id IS NOT NULL AND task_home_address IS NULL))
        AND task_method IS NOT NULL AND task_revision IS NOT NULL AND task_source IS NOT NULL AND task_confirmed_at IS NOT NULL
        AND task_network_id IS NOT NULL AND occurred_at=task_confirmed_at AND (
        (event_type='TASK_SNAPSHOT_MIGRATED' AND operation_receipt_id IS NULL AND actor_unit_id IS NULL
        AND actor_employee_id IS NULL AND legacy_source='DELIVERY_AGREEMENT' AND legacy_pk IS NOT NULL
        AND legacy_source IS NOT NULL AND migration_recorded_at IS NOT NULL
        AND cause_event_id IS NULL AND source_receipt_id IS NULL AND task_source_batch_id IS NULL)
        OR (event_type='TASK_RECORDED' AND operation_receipt_id IS NOT NULL AND actor_unit_id IS NOT NULL AND actor_unit_id=task_network_id
        AND actor_employee_id IS NOT NULL AND (task_confirmed_employee_id <=> actor_employee_id)
        AND task_source='NETWORK_DEFAULT' AND task_method='HOME' AND task_consent_reference IS NULL
        AND legacy_source IS NULL AND legacy_pk IS NULL AND migration_recorded_at IS NULL
        AND task_superseded_at IS NULL AND cause_event_id IS NOT NULL AND source_receipt_id IS NOT NULL
        AND task_source_batch_id IS NOT NULL)
        OR (event_type='TASK_SNAPSHOT_SYNTHETIC' AND operation_receipt_id IS NULL AND actor_unit_id IS NOT NULL AND actor_unit_id=task_network_id
        AND (task_confirmed_employee_id <=> actor_employee_id) AND task_source='SYNTHETIC'
        AND task_consent_reference IS NULL AND legacy_source IS NULL AND legacy_pk IS NULL
        AND migration_recorded_at IS NULL AND cause_event_id IS NULL AND source_receipt_id IS NULL
        AND task_superseded_at IS NULL)
        ))
        """;
    private static final String EVENT_DDL_PREFIX = """
        ALTER TABLE parcel_event DROP CHECK ck_task_event_shape,
            MODIFY COLUMN occurred_at DATETIME(6) NULL,
            ADD COLUMN transfer_item_id BIGINT NULL,
            ADD CONSTRAINT fk_event_transfer_item FOREIGN KEY(parcel_id,transfer_item_id) REFERENCES transfer_item(parcel_id,id),
            ADD CONSTRAINT uq_event_transfer_item_identity UNIQUE(parcel_id,id,transfer_item_id),
            ADD CONSTRAINT ck_task_event_shape CHECK (
              (event_type<>'AUTHORIZATION_SNAPSHOT_MIGRATED' AND occurred_at IS NOT NULL AND (
        """;
    private static final String UPDATE_ITEM = """
        UPDATE transfer_item SET network_id=?,target_station_id=?,authorization_event_id=?,authorization_status=?,
             authorization_version=?,valid_until=?,earliest_pickup_date=?,release_event_id=?,ready_action_id=?,
             pickup_action_id=?,ready_code=?,code_expires_at=? WHERE id=?
        """;
    private static final String ITEM_SNAPSHOT = """
        UPDATE transfer_item i JOIN parcel_authorization a ON a.transfer_item_id=i.id AND a.kind='STATION_TRANSFER'
            JOIN parcel_event e ON e.legacy_source='PARCEL_AUTHORIZATION' AND e.legacy_pk=a.parcel_id
        SET i.legacy_auth_snapshot_id=e.id
        """;
    private static final String ITEM_VERIFY = """
        SELECT EXISTS(SELECT 1 FROM transfer_item i LEFT JOIN transfer_batch b ON b.id=i.batch_id
          WHERE b.id IS NULL OR NOT(i.network_id <=> b.network_id) OR NOT(i.target_station_id <=> b.target_unit_id)
             OR i.authorization_status IS NULL)
        OR EXISTS(SELECT 1 FROM parcel_authorization a
          LEFT JOIN transfer_item i ON i.id=a.transfer_item_id
          LEFT JOIN parcel_event e ON e.id=i.legacy_auth_snapshot_id
          WHERE a.kind='STATION_TRANSFER' AND (i.id IS NULL OR e.id IS NULL OR e.legacy_pk<>a.parcel_id
             OR NOT(i.authorization_version <=> a.version) OR NOT(i.valid_until <=> a.valid_until)
             OR NOT(i.earliest_pickup_date <=> a.earliest_pickup_date)
             OR NOT(i.authorization_status=a.status OR (a.status='USED' AND i.authorization_status='RELEASED'))))
        """;
    private static final List<String> FINISH = List.of(
        """
        ALTER TABLE transfer_batch
          ADD CONSTRAINT uq_transfer_batch_network_id UNIQUE(network_id,id),
          ADD CONSTRAINT uq_transfer_batch_network_target UNIQUE(network_id,id,target_unit_id),
          ADD CONSTRAINT fk_transfer_batch_network_station FOREIGN KEY(network_id,target_unit_id)
              REFERENCES org_unit(parent_id,id)
        """,
        "ALTER TABLE delivery_action ADD CONSTRAINT uq_action_parcel_station_type UNIQUE(parcel_id,id,actual_station_id,row_kind,action_kind)",
        """
        ALTER TABLE transfer_item MODIFY COLUMN network_id BIGINT NOT NULL,
            MODIFY COLUMN target_station_id BIGINT NOT NULL, MODIFY COLUMN authorization_status VARCHAR(32) NOT NULL,
            ADD COLUMN active_parcel_id BIGINT GENERATED ALWAYS AS
                (CASE WHEN authorization_status IN ('ACTIVE','USED') THEN parcel_id ELSE NULL END) STORED,
            ADD COLUMN active_code VARCHAR(16) GENERATED ALWAYS AS
                (CASE WHEN authorization_status='USED' AND received_event_id IS NOT NULL AND ready_action_id IS NOT NULL
                       AND returned_event_id IS NULL AND pickup_action_id IS NULL THEN ready_code ELSE NULL END) STORED,
            ADD COLUMN action_row_kind VARCHAR(8) NOT NULL DEFAULT 'RESULT',
            ADD COLUMN ready_action_kind VARCHAR(32) NOT NULL DEFAULT 'STATION_PICKUP_READY',
            ADD COLUMN pickup_action_kind VARCHAR(32) NOT NULL DEFAULT 'STATION_PICKED_UP',
            ADD CONSTRAINT uq_transfer_item_network_id UNIQUE(network_id,id),
            ADD CONSTRAINT uq_transfer_item_batch_id UNIQUE(batch_id,id),
            ADD CONSTRAINT uq_transfer_item_network_batch_id UNIQUE(network_id,batch_id,id),
            ADD CONSTRAINT uq_transfer_item_active_parcel UNIQUE(active_parcel_id),
            ADD CONSTRAINT uq_transfer_item_active_code UNIQUE(network_id,target_station_id,active_code),
            ADD KEY ix_transfer_item_station_status(target_station_id,authorization_status,id),
            ADD KEY ix_transfer_item_parcel_status(parcel_id,authorization_status,id),
            ADD CONSTRAINT fk_transfer_item_scope FOREIGN KEY(network_id,batch_id,target_station_id)
                REFERENCES transfer_batch(network_id,id,target_unit_id),
            ADD CONSTRAINT fk_transfer_item_network_parcel FOREIGN KEY(network_id,parcel_id) REFERENCES parcel(network_id,id),
            ADD CONSTRAINT fk_transfer_item_auth_event FOREIGN KEY(parcel_id,authorization_event_id,id) REFERENCES parcel_event(parcel_id,id,transfer_item_id),
            ADD CONSTRAINT fk_transfer_item_sent_parcel_event FOREIGN KEY(parcel_id,sent_event_id,id) REFERENCES parcel_event(parcel_id,id,transfer_item_id),
            ADD CONSTRAINT fk_transfer_item_received_parcel_event FOREIGN KEY(parcel_id,received_event_id,id) REFERENCES parcel_event(parcel_id,id,transfer_item_id),
            ADD CONSTRAINT fk_transfer_item_returned_parcel_event FOREIGN KEY(parcel_id,returned_event_id,id) REFERENCES parcel_event(parcel_id,id,transfer_item_id),
            ADD CONSTRAINT fk_transfer_item_release_event FOREIGN KEY(parcel_id,release_event_id,id) REFERENCES parcel_event(parcel_id,id,transfer_item_id),
            ADD CONSTRAINT fk_transfer_item_auth_snapshot FOREIGN KEY(parcel_id,legacy_auth_snapshot_id,id) REFERENCES parcel_event(parcel_id,id,transfer_item_id),
            ADD CONSTRAINT fk_transfer_item_ready_action FOREIGN KEY(parcel_id,ready_action_id,target_station_id,action_row_kind,ready_action_kind)
                REFERENCES delivery_action(parcel_id,id,actual_station_id,row_kind,action_kind),
            ADD CONSTRAINT fk_transfer_item_pickup_action FOREIGN KEY(parcel_id,pickup_action_id,target_station_id,action_row_kind,pickup_action_kind)
                REFERENCES delivery_action(parcel_id,id,actual_station_id,row_kind,action_kind),
            ADD CONSTRAINT ck_transfer_item_action_roles CHECK (action_row_kind='RESULT'
                AND ready_action_kind='STATION_PICKUP_READY' AND pickup_action_kind='STATION_PICKED_UP'),
            ADD CONSTRAINT ck_transfer_item_authorization CHECK (
              authorization_status IN ('ACTIVE','USED','REVOKED','RELEASED','LEGACY_UNMAPPED')
              AND (authorization_version IS NULL OR authorization_version>=0)
              AND (authorization_status='LEGACY_UNMAPPED' OR (
                 (received_event_id IS NULL OR sent_event_id IS NOT NULL)
                 AND (returned_event_id IS NULL OR (sent_event_id IS NOT NULL AND received_event_id IS NULL))
                 AND (ready_action_id IS NULL OR received_event_id IS NOT NULL)
                 AND (pickup_action_id IS NULL OR ready_action_id IS NOT NULL)
                 AND (ready_code IS NULL OR ready_action_id IS NOT NULL)
                 AND (code_expires_at IS NULL OR ready_code IS NOT NULL)
                 AND ((authorization_status='ACTIVE' AND authorization_version IS NOT NULL
                         AND sent_event_id IS NULL AND received_event_id IS NULL AND returned_event_id IS NULL
                         AND ready_action_id IS NULL AND pickup_action_id IS NULL AND release_event_id IS NULL)
                   OR (authorization_status='REVOKED' AND sent_event_id IS NULL AND received_event_id IS NULL
                         AND returned_event_id IS NULL AND ready_action_id IS NULL AND pickup_action_id IS NULL)
                   OR (authorization_status='USED' AND authorization_version IS NOT NULL AND sent_event_id IS NOT NULL
                         AND returned_event_id IS NULL AND pickup_action_id IS NULL AND release_event_id IS NULL)
                   OR (authorization_status='RELEASED' AND release_event_id IS NOT NULL
                         AND (returned_event_id IS NOT NULL OR pickup_action_id IS NOT NULL))))))
        """,
        "DROP TABLE parcel_authorization"
    );

    @Override public boolean canExecuteInTransaction() { return false; }
    @Override public Integer getChecksum() {
        var crc=new CRC32();
        crc.update((SCHEMA+GUARDS+EVENT_GUARDS+AUTH_EVENTS+ITEMS+ACTIONS+REVOKES+ITEM_COLUMNS+
            SNAPSHOT_INSERT+SNAPSHOT_VERIFY+SNAPSHOT_BRANCH+V51_EVENT_SHAPE+EVENT_DDL_PREFIX+UPDATE_ITEM+ITEM_SNAPSHOT+ITEM_VERIFY+FINISH
            +"mapping-v1").getBytes(StandardCharsets.UTF_8));
        return (int)crc.getValue();
    }

    @Override public void migrate(Context context) throws SQLException {
        Connection c=context.getConnection();
        try(var s=c.createStatement()) {
            guard(s,SCHEMA,"not a clean V52 source (stop writers and restore the verified backup; do not blindly repair)");
            for(String q:GUARDS) guard(s,q,"orphan, foreign scope or incompatible legacy transfer source");
            for(String q:EVENT_GUARDS) guard(s,q,"unverified transfer custody history");
            requireOldEventShape(s);
            Plan plan=plan(s); // Resolve all physical history and current authority before any permanent DDL.
            s.executeUpdate(ITEM_COLUMNS);
            // Preserve the exact V51 shape and former NOT NULL time invariant for ordinary and task events.
            s.executeUpdate(EVENT_DDL_PREFIX+V51_EVENT_SHAPE+")) OR "+SNAPSHOT_BRANCH+")");
            s.executeUpdate(SNAPSHOT_INSERT);
            guard(s,SNAPSHOT_VERIFY,"legacy authorization snapshot mismatch");
            copy(c,plan);
            s.executeUpdate(ITEM_SNAPSHOT);
            guard(s,ITEM_VERIFY,"transfer authority copy differs from source");
            for(String q:FINISH) s.executeUpdate(q);
        }
    }

    private static void requireOldEventShape(Statement s) throws SQLException {
        try(var rs=s.executeQuery("""
            SELECT cc.check_clause FROM information_schema.check_constraints cc
            JOIN information_schema.table_constraints tc ON tc.constraint_schema=cc.constraint_schema
              AND tc.constraint_name=cc.constraint_name
            WHERE tc.constraint_schema=DATABASE() AND tc.table_name='parcel_event'
              AND tc.constraint_name='ck_task_event_shape'
            """)) {
            if(!rs.next()) throw fail("V51 event shape missing");
            String clause=rs.getString(1);
            if(clause==null || !clause.contains("TASK_SNAPSHOT_MIGRATED") || clause.contains(SNAPSHOT) || rs.next())
                throw fail("unexpected or partially changed V51 event shape");
        }
    }

    private static Plan plan(Statement s) throws SQLException {
        var authEvents=new HashMap<Long,Long>();
        try(var rs=s.executeQuery(AUTH_EVENTS)) {
            while(rs.next()) if(authEvents.putIfAbsent(rs.getLong(1),rs.getLong(2))!=null)
                throw fail("more than one authorization event for one item");
        }
        var items=new TreeMap<Long,List<Item>>();
        try(var rs=s.executeQuery(ITEMS)) {
            while(rs.next()) {
                var item=new Item(rs.getLong("item_id"),rs.getLong("batch_id"),rs.getLong("parcel_id"),
                    rs.getLong("network_id"),rs.getLong("target_unit_id"),id(rs,"sent_event_id"),id(rs,"received_event_id"),
                    id(rs,"returned_event_id"),rs.getString("status"),id(rs,"version"),
                    rs.getObject("valid_until",LocalDateTime.class),rs.getObject("earliest_pickup_date",LocalDate.class),
                    rs.getString("stage"),rs.getString("holder_kind"),id(rs,"holder_unit_id"),
                    id(rs,"holder_employee_id"),id(rs,"holder_station_id"),id(rs,"assigned_employee_id"));
                items.computeIfAbsent(item.parcel(),k->new ArrayList<>()).add(item);
            }
        }
        var actions=new HashMap<Long,List<Action>>();
        try(var rs=s.executeQuery(ACTIONS)) {
            while(rs.next()) {
                var a=new Action(rs.getLong("id"),rs.getLong("parcel_id"),rs.getLong("event_id"),rs.getString("action_kind"),
                    rs.getLong("actual_station_id"),id(rs,"station_receipt_event_id"),rs.getString("pickup_code"),
                    rs.getObject("code_expires_at",LocalDateTime.class),rs.getObject("occurred_at",LocalDateTime.class),
                    rs.getBoolean("pickup_custody"),rs.getString("legacy_source"),id(rs,"prior_custody"));
                actions.computeIfAbsent(a.parcel(),k->new ArrayList<>()).add(a);
            }
        }
        var revokes=new HashMap<Long,List<Revocation>>();
        try(var rs=s.executeQuery(REVOKES)) {
            while(rs.next()) revokes.computeIfAbsent(rs.getLong(1),k->new ArrayList<>())
                .add(new Revocation(rs.getLong(2),rs.getLong(3)));
        }
        Set<Long> sourceParcels=new HashSet<>();
        try(var rs=s.executeQuery("SELECT parcel_id FROM parcel_authorization")) {
            while(rs.next()) sourceParcels.add(rs.getLong(1));
        }
        var mapped=new ArrayList<Mapping>();
        var eventItems=new TreeMap<Long,Long>();
        Set<Long> active=new HashSet<>();
        Set<String> activeCodes=new HashSet<>();
        for(var entries:items.values()) for(var i:entries) {
            Long authorization=authEvents.get(i.id());
            Long nextAfterReceipt=i.received()==null?null:boundary(entries,i,authEvents,i.received());
            Action ready=null,pickup=null;
            if(i.received()!=null) for(var a:actions.getOrDefault(i.parcel(),List.of())) {
                boolean explicit=Objects.equals(a.receipt(),i.received());
                if(!explicit && a.receipt()!=null) continue;
                boolean inCycle=a.event()>i.received() && (nextAfterReceipt==null || a.event()<nextAfterReceipt);
                if(explicit && (!inCycle || a.station()!=i.station() || !Objects.equals(a.priorCustody(),i.received()))) throw fail("action points outside its receipt cycle");
                if(!inCycle || a.station()!=i.station()) continue;
                // A V52 legacy result without a typed receipt is not automatically from the latest item.
                // Independently require that the last actual custody event was this exact receipt.
                if(!explicit && (!"DELIVERY_RESULT".equals(a.legacySource()) || !Objects.equals(a.priorCustody(),i.received()))) {
                    if("USED".equals(i.currentStatus())) throw fail("current READY/pickup cannot be bound to its receipt");
                    continue;
                }
                if("STATION_PICKUP_READY".equals(a.kind())) {
                    if(ready!=null) throw fail("multiple READY actions in the same receipt cycle");
                    ready=a;
                } else {
                    if(pickup!=null || !a.custody()) throw fail("ambiguous or unverified pickup custody");
                    pickup=a;
                }
            }
            if(pickup!=null && (ready==null || pickup.event()<=ready.event())) throw fail("pickup without this cycle READY");
            if(authorization!=null && i.sent()!=null && authorization>=i.sent()) throw fail("authorization after physical send");
            Long revoke=null;
            if(authorization!=null && i.sent()==null) {
                Long next=boundary(entries,i,authEvents,authorization);
                for(var r:revokes.getOrDefault(i.parcel(),List.of())) {
                    if(r.network()!=i.network() || r.id()<=authorization || (next!=null && r.id()>=next)) continue;
                    if(revoke!=null) throw fail("multiple revocations for one transfer authority");
                    revoke=r.id();
                }
            }
            String status="LEGACY_UNMAPPED";
            Long release=null;
            boolean provedReturn=i.sent()!=null && i.returned()!=null && i.received()==null;
            boolean provedPickup=i.sent()!=null && i.received()!=null && pickup!=null;
            if(i.currentStatus()!=null) {
                switch(i.currentStatus()) {
                    case "ACTIVE" -> {
                        if(authorization==null || i.sent()!=null || i.received()!=null || i.returned()!=null
                                || ready!=null || pickup!=null || revoke!=null || !networkHeld(i)
                                || !"IN_STATION".equals(i.stage()) || i.assigned()!=null)
                            throw fail("active station authorization has no verified unshipped network parcel");
                        status="ACTIVE";
                    }
                    case "REVOKED" -> {
                        if(i.sent()!=null || i.received()!=null || i.returned()!=null)
                            throw fail("revoked authorization already physically sent");
                        status="REVOKED"; release=revoke;
                    }
                    case "USED" -> {
                        if(authorization==null || i.sent()==null) throw fail("used station authorization lacks send/authorization");
                        if(provedReturn) { status="RELEASED"; release=i.returned(); }
                        else if(provedPickup) {
                            if(!"DELIVERED".equals(i.stage()) || !"RECIPIENT".equals(i.holderKind()))
                                throw fail("picked up authority disagrees with current custody");
                            status="RELEASED"; release=pickup.event();
                        } else {
                            boolean held=i.received()==null ? networkHeld(i) && "IN_TRANSFER".equals(i.stage())
                                    : stationHeld(i) && "AT_PICKUP_STATION".equals(i.stage());
                            if(!held) throw fail("used station authorization disagrees with current physical custody");
                            status="USED";
                        }
                    }
                    default -> throw fail("unsupported current authorization status");
                }
            } else if(provedReturn) { status="RELEASED"; release=i.returned(); }
            else if(provedPickup) { status="RELEASED"; release=pickup.event(); }
            else if(revoke!=null) { status="REVOKED"; release=revoke; }
            if("ACTIVE".equals(status)||"USED".equals(status)) {
                if(!active.add(i.parcel())) throw fail("multiple live station authorizations");
                if(ready!=null && ready.code()!=null && !ready.code().isBlank()) {
                    if(!ready.code().matches("[0-9]{6}")) throw fail("invalid active station pickup code");
                    if(!activeCodes.add(i.network()+":"+i.station()+":"+ready.code()))
                        throw fail("duplicate active station pickup code, including expired codes");
                }
            }
            if(ready!=null && ready.expiry()!=null && (ready.code()==null || ready.code().isBlank()
                    || ready.occurred()==null || !ready.expiry().isAfter(ready.occurred())))
                throw fail("pickup expiry lacks its original code/issue time");
            link(eventItems,authorization,i.id()); link(eventItems,i.sent(),i.id());
            link(eventItems,i.received(),i.id()); link(eventItems,i.returned(),i.id());
            link(eventItems,revoke,i.id());
            if(ready!=null) link(eventItems,ready.event(),i.id());
            if(pickup!=null) link(eventItems,pickup.event(),i.id());
            mapped.add(new Mapping(i,authorization,status,release,ready,pickup));
        }
        try(var rs=s.executeQuery("SELECT id FROM parcel WHERE stage IN ('IN_TRANSFER','AT_PICKUP_STATION')")) {
            while(rs.next()) if(!active.contains(rs.getLong(1)))
                throw fail("physical station/transit parcel lacks exact current authorization");
        }
        for(var m:mapped) {
            if("LEGACY_UNMAPPED".equals(m.status()) && "IN_STATION".equals(m.item().stage())
                && !active.contains(m.item().parcel()) && !sourceParcels.contains(m.item().parcel()))
                throw fail("unverified previous transfer on currently dispatchable parcel");
        }
        return new Plan(mapped,eventItems);
    }

    private static Long boundary(List<Item> items,Item self,Map<Long,Long> events,long after) {
        Long next=null;
        for(var i:items) if(i.id()!=self.id()) {
            for(Long candidate:new Long[]{events.get(i.id()),i.sent(),i.received()}) {
                if(candidate!=null && candidate>after && (next==null || candidate<next)) next=candidate;
            }
        }
        return next;
    }
    private static boolean networkHeld(Item i) {
        return "NETWORK".equals(i.holderKind()) && Objects.equals(i.holderUnit(),i.network())
            && i.holderEmployee()==null && i.holderStation()==null;
    }
    private static boolean stationHeld(Item i) {
        return "PICKUP_STATION".equals(i.holderKind()) && Objects.equals(i.holderStation(),i.station())
            && i.holderEmployee()==null && i.holderUnit()==null;
    }
    private static void link(Map<Long,Long> links,Long event,long item) throws SQLException {
        if(event==null) return;
        Long previous=links.putIfAbsent(event,item);
        if(previous!=null && previous!=item) throw fail("event belongs to more than one transfer item");
    }
    private static String code(Mapping m) {
        String value=m.ready()==null?null:m.ready().code();
        return value==null||value.isBlank()?null:value;
    }
    private static void copy(Connection c,Plan plan) throws SQLException {
        try(var st=c.prepareStatement(UPDATE_ITEM)) {
            for(var m:plan.mappings()) {
                var i=m.item();
                st.setLong(1,i.network()); st.setLong(2,i.station()); nullable(st,3,m.authorization(),Types.BIGINT);
                st.setString(4,m.status()); nullable(st,5,i.version(),Types.BIGINT);
                nullable(st,6,i.validUntil(),Types.TIMESTAMP); nullable(st,7,i.earliest(),Types.DATE);
                nullable(st,8,m.release(),Types.BIGINT); nullable(st,9,m.ready()==null?null:m.ready().id(),Types.BIGINT);
                nullable(st,10,m.pickup()==null?null:m.pickup().id(),Types.BIGINT);
                nullable(st,11,code(m),Types.VARCHAR);
                nullable(st,12,m.ready()==null?null:m.ready().expiry(),Types.TIMESTAMP);
                st.setLong(13,i.id());
                if(st.executeUpdate()!=1) throw fail("item disappeared during transfer copy");
            }
        }
        try(var st=c.prepareStatement("UPDATE parcel_event SET transfer_item_id=? WHERE id=? AND transfer_item_id IS NULL")) {
            for(var entry:plan.eventItems().entrySet()) {
                st.setLong(1,entry.getValue()); st.setLong(2,entry.getKey());
                if(st.executeUpdate()!=1) throw fail("event disappeared during transfer copy");
            }
        }
        verifyCopy(c,plan);
    }
    private static void verifyCopy(Connection c,Plan plan) throws SQLException {
        Map<Long,Mapping> pending=new HashMap<>();
        for(var m:plan.mappings()) pending.put(m.item().id(),m);
        try(var s=c.createStatement(); var rs=s.executeQuery("SELECT * FROM transfer_item")) {
            while(rs.next()) {
                var m=pending.remove(rs.getLong("id"));
                if(m==null) throw fail("unexpected transfer item during copy");
                var i=m.item();
                if(rs.getLong("network_id")!=i.network() || rs.getLong("target_station_id")!=i.station()
                    || rs.getLong("batch_id")!=i.batch() || rs.getLong("parcel_id")!=i.parcel()
                    || !Objects.equals(id(rs,"sent_event_id"),i.sent()) || !Objects.equals(id(rs,"received_event_id"),i.received())
                    || !Objects.equals(id(rs,"returned_event_id"),i.returned())
                    || !Objects.equals(id(rs,"authorization_event_id"),m.authorization())
                    || !Objects.equals(rs.getString("authorization_status"),m.status())
                    || !Objects.equals(id(rs,"authorization_version"),i.version())
                    || !Objects.equals(rs.getObject("valid_until",LocalDateTime.class),i.validUntil())
                    || !Objects.equals(rs.getObject("earliest_pickup_date",LocalDate.class),i.earliest())
                    || !Objects.equals(id(rs,"release_event_id"),m.release())
                    || !Objects.equals(id(rs,"ready_action_id"),m.ready()==null?null:m.ready().id())
                    || !Objects.equals(id(rs,"pickup_action_id"),m.pickup()==null?null:m.pickup().id())
                    || !Objects.equals(rs.getString("ready_code"),code(m))
                    || !Objects.equals(rs.getObject("code_expires_at",LocalDateTime.class),m.ready()==null?null:m.ready().expiry()))
                    throw fail("transfer item copy differs from planned exact values");
            }
        }
        if(!pending.isEmpty()) throw fail("missing transfer item after copy");
        try(var s=c.createStatement(); var rs=s.executeQuery("""
            SELECT id,transfer_item_id FROM parcel_event
            WHERE transfer_item_id IS NOT NULL AND event_type<>'AUTHORIZATION_SNAPSHOT_MIGRATED'
            """)) {
            Map<Long,Long> events=new HashMap<>();
            while(rs.next()) events.put(rs.getLong(1),rs.getLong(2));
            if(!events.equals(plan.eventItems())) throw fail("typed transfer event pointers differ from source plan");
        }
    }
    private static Long id(ResultSet rs,String column) throws SQLException { return rs.getObject(column,Long.class); }
    private static void nullable(java.sql.PreparedStatement st,int index,Object value,int type) throws SQLException {
        if(value==null) st.setNull(index,type); else st.setObject(index,value,type);
    }
    private static SQLException fail(String reason) { return new SQLException("V53 blocked: "+reason); }
    private static void guard(Statement s,String query,String reason) throws SQLException {
        try(var rs=s.executeQuery(query)) { if(!rs.next() || rs.getBoolean(1) || rs.wasNull()) throw fail(reason); }
    }
}
