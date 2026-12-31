package db.migration;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/**
 * Preserve both fact domains; never rewrite parcel_event or operation_receipt.
 * Writers must be stopped from the verified backup through the matching
 * application deployment. MySQL DDL auto-commits; restore on partial failure.
 */
public class V52__Merge_delivery_actions extends BaseJavaMigration {
    private static final String UNSAFE_SCHEMA = """
        SELECT (SELECT COUNT(*) FROM information_schema.tables
                  WHERE table_schema=DATABASE() AND table_type='BASE TABLE'
                    AND table_name IN ('delivery_attempt','delivery_result','delivery_proof'))<>3
            OR EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE()
                         AND table_name IN ('delivery_action','delivery_agreement'))
            OR (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                         AND table_name='delivery_attempt')<>11
            OR (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                         AND table_name='delivery_attempt' AND column_name IN
                         ('id','parcel_id','task_event_id','task_revision','attempt_key','attempt_no','attempted_at',
                          'result_code','reason_code','counts_as_attempt','event_id'))<>11
            OR (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                         AND table_name='delivery_result')<>14
            OR (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                         AND table_name='delivery_result' AND column_name IN
                         ('id','parcel_id','attempt_id','event_id','kind','destination_snapshot','completed_at',
                          'actual_station_id','point_name_snapshot','pickup_reference','supersedes_result_id',
                          'pickup_code','proof_url','sign_type'))<>14
            OR (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE()
                         AND table_name='delivery_attempt' AND constraint_name='fk_attempt_task_event'
                         AND referenced_table_name='parcel_event'
                         AND ((column_name='parcel_id' AND referenced_column_name='parcel_id') OR
                              (column_name='task_event_id' AND referenced_column_name='id') OR
                              (column_name='task_revision' AND referenced_column_name='task_revision')))<>3
            OR (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE()
                         AND table_name='delivery_result' AND referenced_table_name IN ('delivery_attempt','delivery_result')
                         AND ((column_name='attempt_id' AND referenced_table_name='delivery_attempt' AND referenced_column_name='id') OR
                              (column_name='supersedes_result_id' AND referenced_table_name='delivery_result' AND referenced_column_name='id')))<>2
            OR EXISTS (SELECT 1 FROM information_schema.key_column_usage WHERE referenced_table_schema=DATABASE()
                         AND referenced_table_name IN ('delivery_attempt','delivery_result')
                         AND NOT (table_schema=DATABASE() AND table_name='delivery_result'
                              AND ((column_name='attempt_id' AND referenced_table_name='delivery_attempt') OR
                                   (column_name='supersedes_result_id' AND referenced_table_name='delivery_result'))))
            OR (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE()
                         AND ((table_name='delivery_attempt' AND (
                               (constraint_name='fk_delivery_attempt_parcel' AND column_name='parcel_id' AND referenced_table_name='parcel' AND referenced_column_name='id') OR
                               (constraint_name='fk_delivery_attempt_event' AND column_name='event_id' AND referenced_table_name='parcel_event' AND referenced_column_name='id')))
                          OR (table_name='delivery_result' AND (
                               (constraint_name='fk_delivery_result_parcel' AND column_name='parcel_id' AND referenced_table_name='parcel' AND referenced_column_name='id') OR
                               (constraint_name='fk_delivery_result_event' AND column_name='event_id' AND referenced_table_name='parcel_event' AND referenced_column_name='id') OR
                               (constraint_name='fk_delivery_result_station' AND column_name='actual_station_id' AND referenced_table_name='org_unit' AND referenced_column_name='id')))))<>5
            OR (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE()
                         AND non_unique=0 AND ((table_name='delivery_attempt' AND (
                              (index_name='uq_delivery_attempt_event' AND column_name='event_id' AND seq_in_index=1) OR
                              (index_name='uq_delivery_attempt_key' AND (
                                   (column_name='parcel_id' AND seq_in_index=1) OR (column_name='attempt_key' AND seq_in_index=2)))))
                          OR (table_name='delivery_result' AND index_name='uq_delivery_result_event'
                               AND column_name='event_id' AND seq_in_index=1)
                          OR (table_name='parcel_event' AND (
                              (index_name='uq_parcel_event_parcel_id' AND (
                                   (column_name='parcel_id' AND seq_in_index=1) OR (column_name='id' AND seq_in_index=2))) OR
                              (index_name='uq_event_task_pointer' AND (
                                   (column_name='parcel_id' AND seq_in_index=1) OR (column_name='id' AND seq_in_index=2) OR
                                   (column_name='task_revision' AND seq_in_index=3)))))
                          OR (table_name='parcel' AND index_name='uq_parcel_network_id'
                               AND ((column_name='network_id' AND seq_in_index=1) OR (column_name='id' AND seq_in_index=2)))
                          OR (table_name='org_unit' AND index_name='uq_org_parent_id'
                               AND ((column_name='parent_id' AND seq_in_index=1) OR (column_name='id' AND seq_in_index=2)))))<>13
            OR EXISTS (SELECT 1 FROM information_schema.statistics WHERE table_schema=DATABASE()
                         AND table_name='delivery_proof' AND index_name='uq_delivery_proof_network_parcel_id')
        """;

    private static final List<String> GUARDS = List.of(
        """
        SELECT EXISTS(SELECT 1 FROM delivery_attempt a
            LEFT JOIN parcel p ON p.id=a.parcel_id
            LEFT JOIN parcel_event e ON e.id=a.event_id
            LEFT JOIN parcel_event t ON t.id=a.task_event_id
            WHERE a.id<=0 OR a.parcel_id<=0 OR p.id IS NULL OR e.id IS NULL OR e.parcel_id<>a.parcel_id
              OR t.id IS NULL OR t.parcel_id<>a.parcel_id OR t.task_revision IS NULL
              OR NOT(t.task_revision<=>a.task_revision))
        """,
        """
        SELECT EXISTS(SELECT 1 FROM delivery_result r
            LEFT JOIN parcel p ON p.id=r.parcel_id
            LEFT JOIN parcel_event e ON e.id=r.event_id
            LEFT JOIN delivery_attempt a ON a.id=r.attempt_id
            LEFT JOIN delivery_result s ON s.id=r.supersedes_result_id
            LEFT JOIN org_unit u ON u.id=r.actual_station_id
            WHERE r.id<=0 OR r.parcel_id<=0 OR p.id IS NULL OR e.id IS NULL OR e.parcel_id<>r.parcel_id
              OR (r.attempt_id IS NOT NULL AND (a.id IS NULL OR a.parcel_id<>r.parcel_id))
              OR (r.supersedes_result_id IS NOT NULL AND
                      (s.id IS NULL OR s.parcel_id<>r.parcel_id OR s.id=r.id))
              OR (r.actual_station_id IS NOT NULL AND
                  (u.id IS NULL OR u.kind<>'PICKUP_STATION' OR NOT(u.parent_id<=>p.network_id))))
        """,
        """
        SELECT EXISTS(SELECT 1 FROM (
            SELECT parcel_id,event_id FROM delivery_attempt
            UNION ALL SELECT parcel_id,event_id FROM delivery_result
        ) a JOIN parcel_event e ON e.id=a.event_id
        WHERE e.event_type IN ('DELIVERY_FAILED','DELIVERED_TO_RECIPIENT')
          AND JSON_EXTRACT(e.details,'$.receivedEventId') IS NOT NULL
          AND JSON_TYPE(JSON_EXTRACT(e.details,'$.receivedEventId'))<>'NULL'
          AND NOT EXISTS (
            SELECT 1 FROM parcel_event pe WHERE pe.parcel_id=a.parcel_id
                AND pe.id<e.id AND pe.event_type='COURIER_PICKED_UP'
                AND BINARY CAST(pe.id AS CHAR)=BINARY JSON_UNQUOTE(JSON_EXTRACT(e.details,'$.receivedEventId'))))
        """
    );

    private static final String CREATE_ACTION = """
        CREATE TABLE delivery_action (
            id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
            network_id BIGINT NOT NULL,
            parcel_id BIGINT NOT NULL,
            event_id BIGINT NOT NULL,
            row_kind VARCHAR(8) NOT NULL,
            action_kind VARCHAR(32) NOT NULL,
            task_event_id BIGINT NULL,
            task_revision BIGINT NULL,
            pickup_event_id BIGINT NULL,
            station_receipt_event_id BIGINT NULL,
            attempt_key VARCHAR(64) NULL,
            attempt_no INT NULL,
            counts_as_attempt BOOLEAN NULL,
            reason_code VARCHAR(32) NULL,
            occurred_at DATETIME(6) NOT NULL,
            sign_type VARCHAR(32) NULL,
            actual_station_id BIGINT NULL,
            station_name_snapshot VARCHAR(128) NULL,
            destination_snapshot VARCHAR(512) NULL,
            pickup_reference VARCHAR(128) NULL,
            pickup_code VARCHAR(16) NULL,
            code_expires_at DATETIME(6) NULL,
            verification_method VARCHAR(32) NULL,
            proof_id BIGINT NULL,
            legacy_proof_ref VARCHAR(255) NULL,
            related_attempt_action_id BIGINT NULL,
            related_attempt_row_kind VARCHAR(8) NULL,
            supersedes_action_id BIGINT NULL,
            supersedes_row_kind VARCHAR(8) NULL,
            legacy_source VARCHAR(32) NULL,
            legacy_id BIGINT NULL,
            CONSTRAINT uq_action_event_row UNIQUE(event_id,row_kind),
            CONSTRAINT uq_action_attempt_key UNIQUE(parcel_id,attempt_key),
            CONSTRAINT uq_action_legacy UNIQUE(legacy_source,legacy_id),
            CONSTRAINT uq_action_parcel_id UNIQUE(parcel_id,id),
            CONSTRAINT uq_action_parcel_row UNIQUE(parcel_id,id,row_kind),
            CONSTRAINT fk_action_parcel FOREIGN KEY(network_id,parcel_id) REFERENCES parcel(network_id,id),
            CONSTRAINT fk_action_event FOREIGN KEY(parcel_id,event_id) REFERENCES parcel_event(parcel_id,id),
            CONSTRAINT fk_action_task FOREIGN KEY(parcel_id,task_event_id,task_revision)
                REFERENCES parcel_event(parcel_id,id,task_revision),
            CONSTRAINT fk_action_pickup FOREIGN KEY(parcel_id,pickup_event_id) REFERENCES parcel_event(parcel_id,id),
            CONSTRAINT fk_action_station_receipt FOREIGN KEY(parcel_id,station_receipt_event_id)
                REFERENCES parcel_event(parcel_id,id),
            CONSTRAINT fk_action_station FOREIGN KEY(network_id,actual_station_id) REFERENCES org_unit(parent_id,id),
            CONSTRAINT fk_action_proof FOREIGN KEY(network_id,parcel_id,proof_id)
                REFERENCES delivery_proof(network_id,parcel_id,id),
            CONSTRAINT fk_action_related_attempt FOREIGN KEY(parcel_id,related_attempt_action_id,related_attempt_row_kind)
                REFERENCES delivery_action(parcel_id,id,row_kind),
            CONSTRAINT fk_action_supersedes FOREIGN KEY(parcel_id,supersedes_action_id,supersedes_row_kind)
                REFERENCES delivery_action(parcel_id,id,row_kind),
            CONSTRAINT ck_action_related_type CHECK (
                (related_attempt_action_id IS NULL AND related_attempt_row_kind IS NULL)
                OR (related_attempt_action_id IS NOT NULL AND related_attempt_row_kind IS NOT NULL
                    AND related_attempt_row_kind='ATTEMPT')),
            CONSTRAINT ck_action_supersedes_type CHECK (
                (supersedes_action_id IS NULL AND supersedes_row_kind IS NULL)
                OR (supersedes_action_id IS NOT NULL AND supersedes_row_kind IS NOT NULL
                    AND supersedes_row_kind='RESULT')),
            CONSTRAINT ck_action_legacy CHECK (
                (legacy_source IS NULL AND legacy_id IS NULL)
                OR (legacy_id IS NOT NULL AND legacy_id>0 AND legacy_source IS NOT NULL AND
                    ((row_kind='ATTEMPT' AND legacy_source='DELIVERY_ATTEMPT') OR
                     (row_kind='RESULT' AND legacy_source='DELIVERY_RESULT')))),
            CONSTRAINT ck_action_task_pair CHECK ((task_event_id IS NULL)=(task_revision IS NULL)),
            CONSTRAINT ck_action_shape CHECK (
                (row_kind='ATTEMPT' AND task_event_id IS NOT NULL
                  AND attempt_key IS NOT NULL AND attempt_no IS NOT NULL AND counts_as_attempt IS NOT NULL
                  AND station_receipt_event_id IS NULL AND sign_type IS NULL AND actual_station_id IS NULL
                  AND station_name_snapshot IS NULL AND destination_snapshot IS NULL AND pickup_reference IS NULL
                  AND pickup_code IS NULL AND code_expires_at IS NULL AND verification_method IS NULL
                  AND proof_id IS NULL AND legacy_proof_ref IS NULL AND related_attempt_action_id IS NULL
                  AND supersedes_action_id IS NULL)
                OR (row_kind='RESULT' AND attempt_key IS NULL AND attempt_no IS NULL
                    AND counts_as_attempt IS NULL AND reason_code IS NULL)),
            CONSTRAINT ck_action_sign CHECK(sign_type IS NULL OR sign_type IN ('SELF','FAMILY','GUARD')),
            CONSTRAINT ck_action_expiry CHECK(code_expires_at IS NULL OR (pickup_code IS NOT NULL AND code_expires_at>occurred_at)),
            CONSTRAINT ck_action_verification CHECK(verification_method IS NULL OR
                verification_method IN ('MANUAL_WAYBILL_PHONE','PICKUP_CODE')),
            KEY ix_action_task_attempt(parcel_id,task_event_id,counts_as_attempt),
            KEY ix_action_parcel_time(parcel_id,row_kind,occurred_at,id),
            KEY ix_action_station_code(actual_station_id,action_kind,pickup_code)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
        """;

    // Match only explicit, same-parcel receipt IDs, never the current parcel pickup pointer.
    private static final String PICKUP_JOIN = """
        LEFT JOIN parcel_event pe ON pe.parcel_id=e.parcel_id AND pe.id<e.id
          AND pe.event_type='COURIER_PICKED_UP'
          AND e.event_type IN ('DELIVERY_FAILED','DELIVERED_TO_RECIPIENT')
          AND BINARY CAST(pe.id AS CHAR)=BINARY JSON_UNQUOTE(JSON_EXTRACT(e.details,'$.receivedEventId'))
        """;
    private static final String COPY_ATTEMPT = """
        INSERT INTO delivery_action(id,network_id,parcel_id,event_id,row_kind,action_kind,task_event_id,task_revision,pickup_event_id,
            attempt_key,attempt_no,counts_as_attempt,reason_code,occurred_at,legacy_source,legacy_id)
        SELECT a.id,p.network_id,a.parcel_id,a.event_id,'ATTEMPT',a.result_code,a.task_event_id,a.task_revision,pe.id,
            a.attempt_key,a.attempt_no,a.counts_as_attempt,a.reason_code,a.attempted_at,'DELIVERY_ATTEMPT',a.id
        FROM delivery_attempt a JOIN parcel p ON p.id=a.parcel_id JOIN parcel_event e ON e.id=a.event_id
        """ + PICKUP_JOIN + " ORDER BY a.id";

    // An old result lacks an agreement FK: an explicitly linked attempt is the only source
    // of task evidence we copy. No task is inferred from current parcel state or a clock window.
    // A station receipt is copied only when the immediately preceding custody handover
    // identifies the actual station, and a terminal pickup also has a matching exit handover.
    private static final String RESULT_JOINS = """
        FROM delivery_result r JOIN parcel p ON p.id=r.parcel_id
        JOIN parcel_event e ON e.id=r.event_id
        LEFT JOIN delivery_attempt a ON a.id=r.attempt_id
        """ + PICKUP_JOIN + """
        LEFT JOIN delivery_proof pf ON pf.parcel_id=r.parcel_id AND pf.network_id=p.network_id
          AND BINARY pf.object_key=BINARY r.proof_url
        LEFT JOIN parcel_event se ON se.id=(
            SELECT MAX(he.id) FROM parcel_event he JOIN custody_handover h ON h.event_id=he.id
            WHERE he.parcel_id=r.parcel_id AND he.id<r.event_id)
        LEFT JOIN custody_handover sh ON sh.event_id=se.id
        LEFT JOIN custody_handover eh ON eh.event_id=r.event_id
        """;
    private static final String STATION_RECEIPT = """
        CASE WHEN e.event_type=r.kind AND r.kind IN ('STATION_PICKUP_READY','STATION_PICKED_UP')
                AND r.actual_station_id IS NOT NULL
                AND se.event_type='STATION_TRANSFER_RECEIVED'
                AND sh.to_kind='PICKUP_STATION' AND sh.to_station_id=r.actual_station_id
                AND (r.kind='STATION_PICKUP_READY' OR (eh.from_kind='PICKUP_STATION'
                      AND eh.from_station_id=r.actual_station_id AND eh.to_kind='RECIPIENT'))
             THEN se.id END
        """;
    private static final String VERIFICATION = """
        CASE WHEN r.kind='STATION_PICKED_UP' AND e.event_type=r.kind AND
             JSON_TYPE(JSON_EXTRACT(e.details,'$.verificationMethod'))='STRING' AND
             BINARY JSON_UNQUOTE(JSON_EXTRACT(e.details,'$.verificationMethod')) IN
                 ('MANUAL_WAYBILL_PHONE','PICKUP_CODE')
             THEN JSON_UNQUOTE(JSON_EXTRACT(e.details,'$.verificationMethod')) END
        """;
    private static final String COPY_RESULT = """
        INSERT INTO delivery_action(id,network_id,parcel_id,event_id,row_kind,action_kind,task_event_id,task_revision,pickup_event_id,
            station_receipt_event_id,occurred_at,sign_type,actual_station_id,station_name_snapshot,
            destination_snapshot,pickup_reference,pickup_code,verification_method,proof_id,legacy_proof_ref,
            legacy_source,legacy_id)
        SELECT CAST(?+ROW_NUMBER() OVER(ORDER BY r.id) AS SIGNED),p.network_id,r.parcel_id,r.event_id,'RESULT',
            r.kind,a.task_event_id,a.task_revision,pe.id,
        """ + STATION_RECEIPT + """
            ,r.completed_at,r.sign_type,r.actual_station_id,r.point_name_snapshot,r.destination_snapshot,
             r.pickup_reference,r.pickup_code,
        """ + VERIFICATION + """
            ,pf.id,r.proof_url,'DELIVERY_RESULT',r.id
        """ + RESULT_JOINS + " ORDER BY r.id";
    private static final String LINK_RESULTS = """
        UPDATE delivery_action d JOIN delivery_result r ON d.legacy_source='DELIVERY_RESULT' AND d.legacy_id=r.id
        LEFT JOIN delivery_action a ON a.legacy_source='DELIVERY_ATTEMPT' AND a.legacy_id=r.attempt_id
        LEFT JOIN delivery_action s ON s.legacy_source='DELIVERY_RESULT' AND s.legacy_id=r.supersedes_result_id
        SET d.related_attempt_action_id=a.id,d.related_attempt_row_kind=a.row_kind,
            d.supersedes_action_id=s.id,d.supersedes_row_kind=s.row_kind
        """;
    private static final String VERIFY_ATTEMPTS = """
        SELECT EXISTS(SELECT 1 FROM delivery_attempt a JOIN parcel p ON p.id=a.parcel_id JOIN parcel_event e ON e.id=a.event_id
        """ + PICKUP_JOIN + """
        LEFT JOIN delivery_action d ON d.legacy_source='DELIVERY_ATTEMPT' AND d.legacy_id=a.id
        WHERE d.id IS NULL OR NOT(d.id=a.id AND d.network_id=p.network_id AND d.parcel_id=a.parcel_id AND d.event_id=a.event_id
            AND d.row_kind='ATTEMPT' AND BINARY d.action_kind=BINARY a.result_code
            AND d.task_event_id<=>a.task_event_id AND d.task_revision<=>a.task_revision AND d.pickup_event_id<=>pe.id
            AND BINARY d.attempt_key=BINARY a.attempt_key AND d.attempt_no=a.attempt_no
            AND d.counts_as_attempt=a.counts_as_attempt AND BINARY d.reason_code<=>BINARY a.reason_code
            AND d.occurred_at=a.attempted_at))
        """;
    private static final String VERIFY_RESULTS = """
        SELECT EXISTS(SELECT 1
        """ + RESULT_JOINS + """
        LEFT JOIN delivery_action d ON d.legacy_source='DELIVERY_RESULT' AND d.legacy_id=r.id
        LEFT JOIN delivery_action ra ON ra.id=d.related_attempt_action_id
        LEFT JOIN delivery_action rs ON rs.id=d.supersedes_action_id
        WHERE d.id IS NULL OR NOT(d.network_id=p.network_id AND d.parcel_id=r.parcel_id AND d.event_id=r.event_id
            AND d.row_kind='RESULT' AND BINARY d.action_kind=BINARY r.kind
            AND d.task_event_id<=>a.task_event_id AND d.task_revision<=>a.task_revision AND d.pickup_event_id<=>pe.id
            AND d.station_receipt_event_id<=>
        """ + STATION_RECEIPT + """
            AND d.occurred_at=r.completed_at AND BINARY d.sign_type<=>BINARY r.sign_type
            AND d.actual_station_id<=>r.actual_station_id
            AND BINARY d.station_name_snapshot<=>BINARY r.point_name_snapshot
            AND BINARY d.destination_snapshot<=>BINARY r.destination_snapshot
            AND BINARY d.pickup_reference<=>BINARY r.pickup_reference
            AND BINARY d.pickup_code<=>BINARY r.pickup_code AND d.code_expires_at IS NULL
            AND BINARY d.verification_method<=>BINARY (
        """ + VERIFICATION + """
            ) AND d.proof_id<=>pf.id AND BINARY d.legacy_proof_ref<=>BINARY r.proof_url
            AND ra.legacy_id<=>r.attempt_id AND rs.legacy_id<=>r.supersedes_result_id
            AND d.related_attempt_row_kind<=>ra.row_kind AND d.supersedes_row_kind<=>rs.row_kind
            AND (r.attempt_id IS NULL OR ra.legacy_source='DELIVERY_ATTEMPT')
            AND (r.supersedes_result_id IS NULL OR rs.legacy_source='DELIVERY_RESULT')))
        """;
    private static final String COUNTS = """
        SELECT (SELECT COUNT(*) FROM delivery_attempt)<>(SELECT COUNT(*) FROM delivery_action WHERE row_kind='ATTEMPT')
            OR (SELECT COUNT(*) FROM delivery_result)<>(SELECT COUNT(*) FROM delivery_action WHERE row_kind='RESULT')
        """;

    // O(number of non-null links), independent of MySQL recursive-CTE limits.
    private static void validateChains(Statement s) throws SQLException {
        Map<Long,Long> next = new HashMap<>();
        try (var rows=s.executeQuery("SELECT id,supersedes_result_id FROM delivery_result WHERE supersedes_result_id IS NOT NULL")) {
            while(rows.next()) next.put(rows.getLong(1),rows.getLong(2));
        }
        var finished=new HashSet<Long>();
        for(long start:next.keySet()) {
            var path=new HashSet<Long>();
            Long current=start;
            while(current!=null && !finished.contains(current)) {
                if(!path.add(current)) throw blocked("cycle in legacy result supersession");
                current=next.get(current);
            }
            finished.addAll(path);
        }
    }

    private static SQLException blocked(String detail) {
        return new SQLException("V52 preflight blocked: "+detail+". No V52 DDL executed.");
    }
    private static boolean failed(Statement s,String query) throws SQLException {
        try(var rows=s.executeQuery(query)) { return !rows.next() || rows.getBoolean(1) || rows.wasNull(); }
    }

    @Override public Integer getChecksum() {
        var crc=new CRC32();
        for(var sql:List.of(UNSAFE_SCHEMA,CREATE_ACTION,COPY_ATTEMPT,COPY_RESULT,LINK_RESULTS,
                VERIFY_ATTEMPTS,VERIFY_RESULTS,COUNTS,String.join("\n",GUARDS))) {
            crc.update(sql.getBytes(StandardCharsets.UTF_8));
        }
        return (int)crc.getValue();
    }
    @Override public boolean canExecuteInTransaction() { return false; }
    @Override public void migrate(Context context) throws Exception {
        try(var s=context.getConnection().createStatement()) {
            if(failed(s,UNSAFE_SCHEMA)) throw blocked("unexpected/partially migrated source schema");
            for(var guard:GUARDS) if(failed(s,guard)) throw blocked("legacy action relation is invalid");
            validateChains(s);
            BigInteger high;
            BigInteger count;
            try(var rows=s.executeQuery("""
                SELECT GREATEST(COALESCE((SELECT MAX(id) FROM delivery_attempt),0),
                                COALESCE((SELECT MAX(id) FROM delivery_result),0),
                                COALESCE((SELECT MAX(AUTO_INCREMENT)-1 FROM information_schema.tables
                                    WHERE table_schema=DATABASE() AND table_name IN ('delivery_attempt','delivery_result')),0)),
                       (SELECT COUNT(*) FROM delivery_result)
                """)) {
                rows.next(); high=rows.getBigDecimal(1).toBigIntegerExact(); count=rows.getBigDecimal(2).toBigIntegerExact();
            }
            BigInteger last=high.add(count);
            if(high.signum()<0 || last.compareTo(BigInteger.valueOf(Long.MAX_VALUE))>=0) throw blocked("action ID allocation overflows");
            long next=last.longValueExact()+1;
            s.execute("ALTER TABLE delivery_proof ADD CONSTRAINT uq_delivery_proof_network_parcel_id UNIQUE(network_id,parcel_id,id)");
            s.execute(CREATE_ACTION);
            s.executeUpdate(COPY_ATTEMPT);
            try(var insert=context.getConnection().prepareStatement(COPY_RESULT)) {
                insert.setLong(1,high.longValueExact());
                insert.executeUpdate();
            }
            s.executeUpdate(LINK_RESULTS);
            s.execute("ALTER TABLE delivery_action AUTO_INCREMENT="+next);
            if(failed(s,COUNTS) || failed(s,VERIFY_ATTEMPTS) || failed(s,VERIFY_RESULTS)) {
                throw new SQLException("V52 copy verification failed; restore pre-migration backup before retry");
            }
            s.execute("DROP TABLE delivery_result");
            s.execute("DROP TABLE delivery_attempt");
        }
    }
}
