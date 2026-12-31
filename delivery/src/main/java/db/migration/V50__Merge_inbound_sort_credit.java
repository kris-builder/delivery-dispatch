package db.migration;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.zip.CRC32;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/**
 * Consolidate a receipt and its at-most-one sorting credit without rewriting
 * parcel events or operation results. Stop writers and verify the backup first:
 * MySQL DDL auto-commits. Restore the backup on partial DDL failure.
 */
public class V50__Merge_inbound_sort_credit extends BaseJavaMigration {
    private static final String UNSAFE_SCHEMA = """
        SELECT (SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_type='BASE TABLE'
                  AND table_name IN ('inbound_expected','inbound_receipt','sort_credit'))<>3
            OR (SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema=DATABASE() AND table_name='sort_credit'
                  AND column_name IN ('receipt_id','unit_id','employee_id','source_event_id','credited_at','void_event_id'))<>6
            OR (SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema=DATABASE() AND table_name='inbound_receipt'
                  AND column_name IN ('id','batch_id','parcel_id','scan_event_id','received_by','received_at',
                                      'matched_area_id','void_event_id','voided_at','active_parcel_id'))<>10
            OR NOT EXISTS (SELECT 1 FROM information_schema.key_column_usage
                WHERE table_schema=DATABASE() AND table_name='inbound_receipt'
                  AND constraint_name='fk_v49_inbound_receipt_received_by'
                  AND column_name='received_by' AND referenced_table_name='employee'
                  AND referenced_column_name='id')
            OR EXISTS (SELECT 1 FROM information_schema.columns
                WHERE table_schema=DATABASE() AND
                  ((table_name='inbound_expected' AND column_name='network_id')
                    OR (table_name='inbound_receipt' AND column_name IN
                        ('network_id','received_by_employee_id','credited_employee_id',
                         'credit_event_id','credited_at','credit_void_event_id'))))
            OR EXISTS (SELECT 1 FROM information_schema.statistics
                WHERE table_schema=DATABASE() AND
                  ((table_name='inbound_batch' AND index_name='uq_inbound_batch_network_id')
                   OR (table_name='parcel' AND index_name='uq_parcel_network_id')
                   OR (table_name='parcel_event' AND index_name='uq_parcel_event_parcel_id')
                   OR (table_name='inbound_expected' AND index_name IN
                         ('uq_inbound_expected_network_batch_parcel','ix_inbound_expected_network_parcel'))
                   OR (table_name='inbound_receipt' AND index_name IN
                         ('uq_inbound_receipt_network_id','ix_inbound_receipt_network_batch',
                          'ix_inbound_receipt_network_credit'))))
            OR EXISTS (SELECT 1 FROM information_schema.table_constraints
                WHERE constraint_schema=DATABASE() AND table_name IN ('inbound_expected','inbound_receipt')
                  AND constraint_name IN ('fk_expected_network_batch','fk_expected_network_parcel',
                      'fk_receipt_expected','fk_receipt_received_employee','fk_receipt_credit_employee',
                      'fk_receipt_matched_area','fk_receipt_scan_parcel_event','fk_receipt_void_parcel_event',
                      'fk_receipt_credit_parcel_event','fk_receipt_credit_void_parcel_event',
                      'ck_receipt_void_pair','ck_receipt_credit_pair'))
        """;
    private static final List<String> GUARDS = List.of(
        """
        SELECT EXISTS (SELECT 1 FROM inbound_expected x
            LEFT JOIN inbound_batch b ON b.id=x.batch_id
            LEFT JOIN parcel p ON p.id=x.parcel_id
            LEFT JOIN org_unit n ON n.id=b.network_id
            WHERE b.id IS NULL OR p.id IS NULL OR n.id IS NULL OR n.kind<>'NETWORK'
              OR b.network_id<>p.network_id)
        """,
        """
        SELECT EXISTS (SELECT 1 FROM inbound_receipt r
            LEFT JOIN inbound_batch b ON b.id=r.batch_id
            LEFT JOIN parcel p ON p.id=r.parcel_id
            LEFT JOIN inbound_expected x ON x.batch_id=r.batch_id AND x.parcel_id=r.parcel_id
            LEFT JOIN org_unit n ON n.id=b.network_id
            LEFT JOIN employee s ON s.id=r.received_by
            LEFT JOIN parcel_event e ON e.id=r.scan_event_id
            LEFT JOIN operation_receipt eo ON eo.id=e.operation_receipt_id
            LEFT JOIN delivery_area a ON a.id=r.matched_area_id
            LEFT JOIN parcel_event v ON v.id=r.void_event_id
            LEFT JOIN operation_receipt vo ON vo.id=v.operation_receipt_id
            WHERE b.id IS NULL OR p.id IS NULL OR x.batch_id IS NULL
              OR n.id IS NULL OR n.kind<>'NETWORK' OR b.network_id<>p.network_id
              OR s.id IS NULL OR s.network_id<>b.network_id OR s.unit_id<>b.network_id
              OR e.id IS NULL OR eo.id IS NULL OR e.parcel_id<>r.parcel_id OR e.actor_unit_id<>b.network_id
              OR NOT (e.actor_employee_id <=> r.received_by)
              OR e.event_type NOT IN ('INBOUND_RECEIVED','INBOUND_QUARANTINED')
              OR (r.matched_area_id IS NOT NULL AND (a.id IS NULL OR a.network_id<>b.network_id))
              OR ((r.void_event_id IS NULL) <> (r.voided_at IS NULL))
              OR (r.void_event_id IS NOT NULL AND
                  (v.id IS NULL OR vo.id IS NULL OR v.parcel_id<>r.parcel_id OR v.actor_unit_id<>b.network_id
                   OR v.event_type<>'INBOUND_VOIDED' OR v.id<=r.scan_event_id)))
        """,
        """
        SELECT EXISTS (SELECT 1 FROM sort_credit c
            LEFT JOIN inbound_receipt r ON r.id=c.receipt_id
            LEFT JOIN inbound_batch b ON b.id=r.batch_id
            LEFT JOIN employee a ON a.id=c.employee_id
            LEFT JOIN parcel_event e ON e.id=c.source_event_id
            LEFT JOIN operation_receipt eo ON eo.id=e.operation_receipt_id
            WHERE r.id IS NULL OR b.id IS NULL OR c.unit_id<>b.network_id
              OR a.id IS NULL OR a.network_id<>b.network_id OR a.unit_id<>b.network_id
              OR e.id IS NULL OR eo.id IS NULL OR e.parcel_id<>r.parcel_id OR e.actor_unit_id<>b.network_id
              OR NOT (c.void_event_id <=> r.void_event_id)
              OR (r.void_event_id IS NOT NULL AND e.id>=r.void_event_id)
              OR NOT (
                (e.event_type='MANUAL_AREA_ASSIGNED' AND e.id>r.scan_event_id
                 AND (e.actor_employee_id <=> c.employee_id))
                OR (e.event_type='INBOUND_RECEIVED' AND e.id=r.scan_event_id
                  AND ((e.actor_employee_id <=> c.employee_id) OR EXISTS (
                    SELECT 1 FROM inbound_quarantine_review q
                    JOIN inbound_quarantine o ON o.id=q.quarantine_id
                    JOIN inbound_batch qb ON qb.id=o.batch_id AND qb.network_id=b.network_id
                    WHERE q.status='RELEASED' AND o.status='RELEASED'
                      AND o.kind IN ('UNLISTED','MISSING_LABEL')
                      AND (o.parcel_id IS NULL OR o.parcel_id=r.parcel_id)
                      AND q.receipt_id=r.id AND q.parcel_id=r.parcel_id
                      AND q.target_batch_id=r.batch_id AND q.operation_receipt_id=e.operation_receipt_id
                      AND q.reviewed_by=r.received_by AND o.reported_by=c.employee_id
                  )))
              ))
        """
    );
    private static final List<String> EXPAND = List.of(
        "ALTER TABLE inbound_batch ADD CONSTRAINT uq_inbound_batch_network_id UNIQUE(network_id,id)",
        "ALTER TABLE parcel ADD CONSTRAINT uq_parcel_network_id UNIQUE(network_id,id)",
        "ALTER TABLE parcel_event ADD CONSTRAINT uq_parcel_event_parcel_id UNIQUE(parcel_id,id)",
        "ALTER TABLE inbound_expected ADD COLUMN network_id BIGINT NULL",
        """
        ALTER TABLE inbound_receipt ADD COLUMN network_id BIGINT NULL,
            ADD COLUMN credited_employee_id BIGINT NULL,
            ADD COLUMN credit_event_id BIGINT NULL,
            ADD COLUMN credited_at DATETIME(6) NULL,
            ADD COLUMN credit_void_event_id BIGINT NULL
        """,
        "UPDATE inbound_expected x JOIN inbound_batch b ON b.id=x.batch_id SET x.network_id=b.network_id",
        """
        UPDATE inbound_receipt r JOIN inbound_batch b ON b.id=r.batch_id
            LEFT JOIN sort_credit c ON c.receipt_id=r.id
        SET r.network_id=b.network_id, r.credited_employee_id=c.employee_id,
            r.credit_event_id=c.source_event_id, r.credited_at=c.credited_at,
            r.credit_void_event_id=c.void_event_id
        """
    );
    private static final List<String> VERIFY = List.of(
        """
        SELECT EXISTS (SELECT 1 FROM inbound_expected x
            LEFT JOIN inbound_batch b ON b.id=x.batch_id
            WHERE b.id IS NULL OR NOT (x.network_id <=> b.network_id))
        """,
        """
        SELECT EXISTS (SELECT 1 FROM inbound_receipt r
            LEFT JOIN inbound_batch b ON b.id=r.batch_id
            LEFT JOIN sort_credit c ON c.receipt_id=r.id
            WHERE b.id IS NULL OR NOT (r.network_id <=> b.network_id)
              OR NOT (r.credited_employee_id <=> c.employee_id)
              OR NOT (r.credit_event_id <=> c.source_event_id)
              OR NOT (r.credited_at <=> c.credited_at)
              OR NOT (r.credit_void_event_id <=> c.void_event_id))
        """,
        """
        SELECT EXISTS (SELECT 1 FROM sort_credit c LEFT JOIN inbound_receipt r ON r.id=c.receipt_id
            WHERE r.id IS NULL OR NOT (r.credited_employee_id <=> c.employee_id))
        """
    );
    private static final List<String> CONTRACT = List.of(
        """
        ALTER TABLE inbound_expected MODIFY COLUMN network_id BIGINT NOT NULL,
            ADD CONSTRAINT uq_inbound_expected_network_batch_parcel UNIQUE(network_id,batch_id,parcel_id),
            ADD KEY ix_inbound_expected_network_parcel (network_id,parcel_id,batch_id),
            ADD CONSTRAINT fk_expected_network_batch FOREIGN KEY(network_id,batch_id) REFERENCES inbound_batch(network_id,id),
            ADD CONSTRAINT fk_expected_network_parcel FOREIGN KEY(network_id,parcel_id) REFERENCES parcel(network_id,id)
        """,
        "ALTER TABLE inbound_receipt DROP FOREIGN KEY fk_v49_inbound_receipt_received_by",
        "ALTER TABLE inbound_receipt RENAME COLUMN received_by TO received_by_employee_id",
        """
        ALTER TABLE inbound_receipt MODIFY COLUMN network_id BIGINT NOT NULL,
            ADD CONSTRAINT uq_inbound_receipt_network_id UNIQUE(network_id,id),
            ADD KEY ix_inbound_receipt_network_batch (network_id,batch_id,voided_at,id),
            ADD KEY ix_inbound_receipt_network_credit (network_id,credited_employee_id,credited_at,id),
            ADD CONSTRAINT fk_receipt_expected FOREIGN KEY(network_id,batch_id,parcel_id)
                REFERENCES inbound_expected(network_id,batch_id,parcel_id),
            ADD CONSTRAINT fk_receipt_received_employee FOREIGN KEY(network_id,received_by_employee_id)
                REFERENCES employee(network_id,id),
            ADD CONSTRAINT fk_receipt_credit_employee FOREIGN KEY(network_id,credited_employee_id)
                REFERENCES employee(network_id,id),
            ADD CONSTRAINT fk_receipt_matched_area FOREIGN KEY(network_id,matched_area_id)
                REFERENCES delivery_area(network_id,id),
            ADD CONSTRAINT fk_receipt_scan_parcel_event FOREIGN KEY(parcel_id,scan_event_id)
                REFERENCES parcel_event(parcel_id,id),
            ADD CONSTRAINT fk_receipt_void_parcel_event FOREIGN KEY(parcel_id,void_event_id)
                REFERENCES parcel_event(parcel_id,id),
            ADD CONSTRAINT fk_receipt_credit_parcel_event FOREIGN KEY(parcel_id,credit_event_id)
                REFERENCES parcel_event(parcel_id,id),
            ADD CONSTRAINT fk_receipt_credit_void_parcel_event FOREIGN KEY(parcel_id,credit_void_event_id)
                REFERENCES parcel_event(parcel_id,id),
            ADD CONSTRAINT ck_receipt_void_pair CHECK (
                (void_event_id IS NULL AND voided_at IS NULL)
                OR (void_event_id IS NOT NULL AND voided_at IS NOT NULL)),
            ADD CONSTRAINT ck_receipt_credit_pair CHECK (
                (credited_employee_id IS NULL AND credit_event_id IS NULL
                    AND credited_at IS NULL AND credit_void_event_id IS NULL)
                OR (credited_employee_id IS NOT NULL AND credit_event_id IS NOT NULL AND credited_at IS NOT NULL
                    AND ((void_event_id IS NULL AND credit_void_event_id IS NULL)
                        OR (void_event_id IS NOT NULL AND credit_void_event_id IS NOT NULL
                            AND credit_void_event_id=void_event_id))))
        """,
        "DROP TABLE sort_credit"
    );

    @Override public boolean canExecuteInTransaction() { return false; }

    @Override public Integer getChecksum() {
        var crc = new CRC32();
        crc.update((UNSAFE_SCHEMA+GUARDS+EXPAND+VERIFY+CONTRACT).getBytes(StandardCharsets.UTF_8));
        return (int)crc.getValue();
    }

    @Override public void migrate(Context context) throws SQLException {
        try (var s=context.getConnection().createStatement()) {
            requireClean(s, List.of(UNSAFE_SCHEMA),
                    "not a clean V49 schema; no V50 DDL executed in this run. "
                    + "Stop writers and review or restore the verified V49 backup before retrying; do not blindly repair");
            requireClean(s, GUARDS, "unverified inbound receipt or sorting credit history");
            for (var sql:EXPAND) s.executeUpdate(sql);
            requireClean(s, VERIFY, "sorting credit copy does not match source");
            for (var sql:CONTRACT) s.executeUpdate(sql);
        }
    }

    private static void requireClean(Statement s, List<String> queries, String reason) throws SQLException {
        for (int i=0; i<queries.size(); i++) {
            try (var rs=s.executeQuery(queries.get(i))) {
                if (!rs.next() || rs.getBoolean(1) || rs.wasNull()) {
                    throw new SQLException("V50 guard "+(i+1)+": "+reason);
                }
            }
        }
    }
}
