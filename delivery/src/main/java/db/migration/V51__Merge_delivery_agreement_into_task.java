package db.migration;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.zip.CRC32;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Stop all writers and relay; verify a pre-V51 backup. Restore that backup after any partial DDL failure. */
public class V51__Merge_delivery_agreement_into_task extends BaseJavaMigration {
    private static final String TASK_TYPES="'TASK_SNAPSHOT_MIGRATED','TASK_RECORDED','TASK_SNAPSHOT_SYNTHETIC'";
    private static final List<String> GUARDS=List.of(
        """
        SELECT EXISTS(SELECT 1 FROM information_schema.columns
         WHERE table_schema=DATABASE() AND (
            (table_name IN('parcel','parcel_event') AND column_name IN
             ('task_method','task_revision','task_home_address','task_station_id','task_target_area_id',
              'task_source','task_confirmed_employee_id','task_confirmed_at','task_consent_reference',
              'active_task_event_id','task_superseded_at','legacy_source','legacy_pk','migration_recorded_at',
              'cause_event_id','source_receipt_id','task_source_batch_id','task_network_id'))
            OR (table_name='delivery_attempt' AND column_name IN('task_event_id','task_revision'))))
        """,
        """
        SELECT EXISTS(SELECT 1 FROM delivery_agreement a
          LEFT JOIN parcel p ON p.id=a.parcel_id
          LEFT JOIN delivery_area ar ON ar.id=a.target_area_id
          LEFT JOIN org_unit st ON st.id=a.pickup_station_id
          LEFT JOIN employee e ON e.id=a.confirmed_by
          WHERE a.id<=0 OR p.id IS NULL
             OR NOT ((BINARY a.method='HOME' AND a.home_address IS NOT NULL AND CHAR_LENGTH(TRIM(a.home_address))>0 AND a.pickup_station_id IS NULL)
                  OR (BINARY a.method='PICKUP' AND a.pickup_station_id IS NOT NULL AND a.home_address IS NULL))
             OR (a.target_area_id IS NOT NULL AND (ar.id IS NULL OR ar.network_id<>p.network_id))
             OR (a.pickup_station_id IS NOT NULL AND (st.id IS NULL OR st.kind<>'PICKUP_STATION'
                        OR NOT (st.parent_id<=>p.network_id)))
             OR (a.confirmed_by IS NOT NULL AND (e.id IS NULL OR e.network_id<>p.network_id)))
        """,
        """
        SELECT EXISTS(SELECT 1 FROM delivery_attempt t
          LEFT JOIN delivery_agreement a ON a.id=t.agreement_id
          LEFT JOIN parcel_event e ON e.id=t.event_id
          WHERE a.id IS NULL OR e.id IS NULL OR t.parcel_id<>a.parcel_id OR t.parcel_id<>e.parcel_id)
        """,
        """
        SELECT (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE()
                AND referenced_table_schema=DATABASE() AND referenced_table_name='delivery_agreement')<>1
             OR (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE()
                AND table_name='delivery_attempt' AND column_name='agreement_id'
                AND constraint_name='fk_delivery_attempt_agreement'
                AND referenced_table_name='delivery_agreement' AND referenced_column_name='id')<>1
        """,
        "SELECT EXISTS(SELECT 1 FROM parcel_event WHERE event_type IN("+TASK_TYPES+"))",
        "SELECT EXISTS(SELECT 1 FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='inbound_receipt' AND index_name='uq_inbound_receipt_parcel_id')"
    );
    private static final String TASK_COLUMNS="""
        ADD COLUMN task_method VARCHAR(32) NULL,
        ADD COLUMN task_home_address VARCHAR(512) NULL,
        ADD COLUMN task_station_id BIGINT NULL,
        ADD COLUMN task_target_area_id BIGINT NULL,
        ADD COLUMN task_source VARCHAR(32) NULL,
        ADD COLUMN task_confirmed_employee_id BIGINT NULL,
        ADD COLUMN task_confirmed_at DATETIME(6) NULL,
        ADD COLUMN task_consent_reference VARCHAR(512) NULL,
        ADD COLUMN task_revision BIGINT NULL
        """;
    private static final String DESTINATION="""
         ((task_method='HOME' AND task_home_address IS NOT NULL AND CHAR_LENGTH(TRIM(task_home_address))>0 AND task_station_id IS NULL)
          OR (task_method='PICKUP' AND task_station_id IS NOT NULL AND task_home_address IS NULL))
         AND task_method IS NOT NULL AND task_revision IS NOT NULL AND task_source IS NOT NULL AND task_confirmed_at IS NOT NULL
        """;
    private static final String EMPTY_TASK="""
        task_method IS NULL AND task_home_address IS NULL AND task_station_id IS NULL AND task_target_area_id IS NULL
        AND task_source IS NULL AND task_confirmed_employee_id IS NULL AND task_confirmed_at IS NULL
        AND task_consent_reference IS NULL AND task_revision IS NULL
        """;
    private static final String EVENT_DDL="""
        ALTER TABLE parcel_event
            MODIFY COLUMN operation_receipt_id BIGINT NULL,
            MODIFY COLUMN actor_unit_id BIGINT NULL,
        """+TASK_COLUMNS+"""
           ,ADD COLUMN task_network_id BIGINT NULL,
            ADD COLUMN task_superseded_at DATETIME(6) NULL,
            ADD COLUMN legacy_source VARCHAR(32) NULL,
            ADD COLUMN legacy_pk BIGINT NULL,
            ADD COLUMN migration_recorded_at DATETIME(6) NULL,
            ADD COLUMN cause_event_id BIGINT NULL,
            ADD COLUMN source_receipt_id BIGINT NULL,
            ADD COLUMN task_source_batch_id BIGINT NULL,
            ADD CONSTRAINT uq_event_task_revision UNIQUE(parcel_id,task_revision),
            ADD CONSTRAINT uq_event_task_pointer UNIQUE(parcel_id,id,task_revision),
            ADD CONSTRAINT uq_event_task_legacy UNIQUE(legacy_source,legacy_pk),
            ADD CONSTRAINT fk_task_event_network FOREIGN KEY(task_network_id,parcel_id) REFERENCES parcel(network_id,id),
            ADD CONSTRAINT fk_task_event_station FOREIGN KEY(task_network_id,task_station_id) REFERENCES org_unit(parent_id,id),
            ADD CONSTRAINT fk_task_event_area FOREIGN KEY(task_network_id,task_target_area_id) REFERENCES delivery_area(network_id,id),
            ADD CONSTRAINT fk_task_event_employee FOREIGN KEY(task_network_id,task_confirmed_employee_id) REFERENCES employee(network_id,id),
            ADD CONSTRAINT fk_task_event_cause FOREIGN KEY(parcel_id,cause_event_id) REFERENCES parcel_event(parcel_id,id),
            ADD CONSTRAINT fk_task_event_receipt FOREIGN KEY(parcel_id,source_receipt_id) REFERENCES inbound_receipt(parcel_id,id),
            ADD CONSTRAINT fk_task_event_batch FOREIGN KEY(task_network_id,task_source_batch_id,parcel_id) REFERENCES inbound_expected(network_id,batch_id,parcel_id)
        """;
    private static final String SNAPSHOT_CHECK="""
        ALTER TABLE parcel_event ADD CONSTRAINT ck_task_event_shape CHECK (
            (event_type NOT IN ('TASK_SNAPSHOT_MIGRATED','TASK_RECORDED','TASK_SNAPSHOT_SYNTHETIC')
             AND operation_receipt_id IS NOT NULL AND actor_unit_id IS NOT NULL AND
        """+EMPTY_TASK+"""
             AND task_network_id IS NULL AND task_superseded_at IS NULL AND legacy_source IS NULL AND legacy_pk IS NULL
             AND migration_recorded_at IS NULL AND cause_event_id IS NULL AND source_receipt_id IS NULL AND task_source_batch_id IS NULL)
            OR (event_type IN ('TASK_SNAPSHOT_MIGRATED','TASK_RECORDED','TASK_SNAPSHOT_SYNTHETIC') AND
        """+DESTINATION+"""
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
         )
        """;
    private static final String PARCEL_DDL="ALTER TABLE parcel "+TASK_COLUMNS+
        ",ADD COLUMN active_task_event_id BIGINT NULL";
    private static final String COPY_HISTORY="""
        INSERT INTO parcel_event(parcel_id,event_type,actor_employee_id,actor_unit_id,operation_receipt_id,
            occurred_at,details,task_method,task_home_address,task_station_id,task_target_area_id,task_source,
            task_confirmed_employee_id,task_confirmed_at,task_consent_reference,task_revision,task_superseded_at,
            legacy_source,legacy_pk,migration_recorded_at,task_network_id)
        SELECT a.parcel_id,'TASK_SNAPSHOT_MIGRATED',NULL,NULL,NULL,a.confirmed_at,
            JSON_OBJECT(),a.method,a.home_address,a.pickup_station_id,a.target_area_id,a.confirmation_source,
            a.confirmed_by,a.confirmed_at,a.consent_reference,a.version,a.superseded_at,
            'DELIVERY_AGREEMENT',a.id,CURRENT_TIMESTAMP(6),p.network_id
        FROM delivery_agreement a JOIN parcel p ON p.id=a.parcel_id ORDER BY a.id
        """;
    private static final String COPY_ACTIVE="""
        UPDATE parcel p JOIN delivery_agreement a ON a.parcel_id=p.id AND a.superseded_at IS NULL
         JOIN parcel_event e ON e.legacy_source='DELIVERY_AGREEMENT' AND e.legacy_pk=a.id
        SET p.task_method=a.method,p.task_home_address=a.home_address,p.task_station_id=a.pickup_station_id,
            p.task_target_area_id=a.target_area_id,p.task_source=a.confirmation_source,
            p.task_confirmed_employee_id=a.confirmed_by,p.task_confirmed_at=a.confirmed_at,
            p.task_consent_reference=a.consent_reference,p.task_revision=a.version,p.active_task_event_id=e.id
        """;
    private static final String COPY_ATTEMPT="""
        UPDATE delivery_attempt t JOIN parcel_event e
          ON e.legacy_source='DELIVERY_AGREEMENT' AND e.legacy_pk=t.agreement_id AND e.parcel_id=t.parcel_id
        SET t.task_event_id=e.id,t.task_revision=e.task_revision
        """;
    private static final String VERIFY_HISTORY="""
        SELECT EXISTS(SELECT 1 FROM delivery_agreement a JOIN parcel p ON p.id=a.parcel_id LEFT JOIN parcel_event e
          ON e.legacy_source='DELIVERY_AGREEMENT' AND e.legacy_pk=a.id
         WHERE e.id IS NULL OR NOT(e.parcel_id<=>a.parcel_id AND e.task_network_id<=>p.network_id AND BINARY e.task_method<=>BINARY a.method
           AND BINARY e.task_home_address<=>BINARY a.home_address AND e.task_station_id<=>a.pickup_station_id
           AND e.task_target_area_id<=>a.target_area_id AND BINARY e.task_source<=>BINARY a.confirmation_source
           AND e.task_confirmed_employee_id<=>a.confirmed_by AND e.task_confirmed_at<=>a.confirmed_at
           AND BINARY e.task_consent_reference<=>BINARY a.consent_reference
           AND e.task_revision<=>a.version AND e.task_superseded_at<=>a.superseded_at
           AND e.occurred_at<=>a.confirmed_at AND e.event_type='TASK_SNAPSHOT_MIGRATED'
           AND e.operation_receipt_id IS NULL AND e.actor_employee_id IS NULL AND e.actor_unit_id IS NULL
           AND e.migration_recorded_at IS NOT NULL))
           OR (SELECT COUNT(*) FROM delivery_agreement) <>
              (SELECT COUNT(*) FROM parcel_event WHERE legacy_source='DELIVERY_AGREEMENT')
        """;
    private static final String VERIFY_ACTIVE="""
        SELECT EXISTS(SELECT 1 FROM parcel p LEFT JOIN delivery_agreement a ON a.parcel_id=p.id AND a.superseded_at IS NULL
          LEFT JOIN parcel_event e ON e.legacy_source='DELIVERY_AGREEMENT' AND e.legacy_pk=a.id
          WHERE NOT(p.active_task_event_id<=>e.id AND BINARY p.task_method<=>BINARY a.method
            AND BINARY p.task_home_address<=>BINARY a.home_address AND p.task_station_id<=>a.pickup_station_id
            AND p.task_target_area_id<=>a.target_area_id AND BINARY p.task_source<=>BINARY a.confirmation_source
            AND p.task_confirmed_employee_id<=>a.confirmed_by AND p.task_confirmed_at<=>a.confirmed_at
            AND BINARY p.task_consent_reference<=>BINARY a.consent_reference AND p.task_revision<=>a.version))
        """;
    private static final String VERIFY_ATTEMPT="""
        SELECT EXISTS(SELECT 1 FROM delivery_attempt t LEFT JOIN parcel_event e ON e.id=t.task_event_id
         WHERE e.id IS NULL OR NOT(e.parcel_id<=>t.parcel_id AND e.legacy_source='DELIVERY_AGREEMENT'
         AND e.legacy_pk<=>t.agreement_id AND e.task_revision IS NOT NULL AND t.task_revision<=>e.task_revision))
        """;
    private static final String CONTRACT_PARCEL="""
        ALTER TABLE parcel
          ADD CONSTRAINT fk_parcel_task_station FOREIGN KEY(network_id,task_station_id) REFERENCES org_unit(parent_id,id),
          ADD CONSTRAINT fk_parcel_task_area FOREIGN KEY(network_id,task_target_area_id) REFERENCES delivery_area(network_id,id),
          ADD CONSTRAINT fk_parcel_task_employee FOREIGN KEY(network_id,task_confirmed_employee_id) REFERENCES employee(network_id,id),
          ADD CONSTRAINT fk_parcel_active_task FOREIGN KEY(id,active_task_event_id,task_revision)
             REFERENCES parcel_event(parcel_id,id,task_revision),
          ADD CONSTRAINT ck_parcel_task_shape CHECK (
            (active_task_event_id IS NULL AND
        """+EMPTY_TASK+"""
            ) OR (active_task_event_id IS NOT NULL AND
        """+DESTINATION+"))";
    private static final String CONTRACT_ATTEMPT="""
        ALTER TABLE delivery_attempt
          DROP FOREIGN KEY fk_delivery_attempt_agreement,
          DROP INDEX ix_delivery_attempt_count,
          DROP COLUMN agreement_id,
          MODIFY COLUMN task_event_id BIGINT NOT NULL,
          MODIFY COLUMN task_revision BIGINT NOT NULL,
          ADD KEY ix_delivery_attempt_count(parcel_id,task_event_id,counts_as_attempt),
          ADD CONSTRAINT fk_attempt_task_event FOREIGN KEY(parcel_id,task_event_id,task_revision) REFERENCES parcel_event(parcel_id,id,task_revision)
        """;
    private static final String HIGH_WATER="""
        SELECT GREATEST(COALESCE((SELECT MAX(id) FROM parcel_event),0),
                        COALESCE((SELECT MAX(id) FROM delivery_agreement),0),
                        COALESCE((SELECT AUTO_INCREMENT FROM information_schema.tables
                         WHERE table_schema=DATABASE() AND table_name='parcel_event'),1)-1),
               (SELECT COUNT(*) FROM delivery_agreement)
        """;

    @Override public boolean canExecuteInTransaction(){return false;}
    @Override public Integer getChecksum(){
        var crc=new CRC32();
        crc.update((GUARDS+EVENT_DDL+SNAPSHOT_CHECK+PARCEL_DDL+COPY_HISTORY+COPY_ACTIVE+COPY_ATTEMPT+
            VERIFY_HISTORY+VERIFY_ACTIVE+VERIFY_ATTEMPT+CONTRACT_PARCEL+CONTRACT_ATTEMPT+HIGH_WATER)
            .getBytes(StandardCharsets.UTF_8));
        return (int)crc.getValue();
    }
    @Override public void migrate(Context context)throws SQLException{
        try(var s=context.getConnection().createStatement()){
            for(int i=0;i<GUARDS.size();i++) block(s,GUARDS.get(i),"source or partial schema guard "+(i+1));
            long next;
            try(var row=s.executeQuery(HIGH_WATER)){
                if(!row.next()) throw error("missing ID high-water mark");
                long high=row.getLong(1);
                try{
                    next=Math.addExact(high,1);
                    Math.addExact(next,row.getLong(2));
                }catch(ArithmeticException ex){throw error("ID domain exhausted");}
            }
            s.execute("ALTER TABLE inbound_receipt ADD CONSTRAINT uq_inbound_receipt_parcel_id UNIQUE(parcel_id,id)");
            s.execute(EVENT_DDL);
            s.execute(SNAPSHOT_CHECK);
            s.execute(PARCEL_DDL);
            s.execute("ALTER TABLE delivery_attempt ADD COLUMN task_event_id BIGINT NULL, ADD COLUMN task_revision BIGINT NULL");
            // Allocate new snapshot IDs beyond both old ID domains, keeping API legacy IDs stable.
            s.execute("ALTER TABLE parcel_event AUTO_INCREMENT="+next);
            s.executeUpdate(COPY_HISTORY);
            s.executeUpdate(COPY_ACTIVE);
            s.executeUpdate(COPY_ATTEMPT);
            block(s,VERIFY_HISTORY,"legacy task facts not preserved");
            block(s,VERIFY_ACTIVE,"active projection mismatch");
            block(s,VERIFY_ATTEMPT,"historical attempt task mismatch");
            s.execute(CONTRACT_PARCEL);
            s.execute(CONTRACT_ATTEMPT);
            s.execute("DROP TABLE delivery_agreement");
        }
    }
    private static void block(Statement s,String query,String reason)throws SQLException{
        try(var row=s.executeQuery(query)){
            if(!row.next()||row.getBoolean(1)||row.wasNull()) throw error(reason);
        }
    }
    private static SQLException error(String reason){
        return new SQLException("V51 blocked: "+reason+"; stop writers/relay, preserve the pre-V51 backup and restore after partial DDL. Never invent delivery facts.");
    }
}
