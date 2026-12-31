package db.migration;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.zip.CRC32;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/**
 * Contract the one-to-one station/pickup-point boundary. Stop writers and take a
 * verified backup first: MySQL DDL commits individually. A failed partial DDL
 * requires restoring the pre-upgrade backup, not blind Flyway repair.
 */
public class V47__Merge_station_pickup_point extends BaseJavaMigration {
    private record Ref(String table, String oldId, String newId, String source, String network) {}
    private static final List<Ref> REFS = List.of(
        new Ref("parcel", "holder_point_id", "holder_station_id", "parcel r", "r.network_id"),
        new Ref("delivery_result", "actual_point_id", "actual_station_id", "delivery_result r LEFT JOIN parcel p ON p.id=r.parcel_id", "p.network_id"),
        new Ref("delivery_area", "contracted_point_id", "contracted_station_id", "delivery_area r", "r.network_id"),
        new Ref("delivery_agreement", "pickup_point_id", "pickup_station_id", "delivery_agreement r LEFT JOIN parcel p ON p.id=r.parcel_id", "p.network_id"),
        new Ref("custody_handover", "from_point_id", "from_station_id", "custody_handover r LEFT JOIN parcel_event e ON e.id=r.event_id LEFT JOIN parcel p ON p.id=e.parcel_id", "p.network_id"),
        new Ref("custody_handover", "to_point_id", "to_station_id", "custody_handover r LEFT JOIN parcel_event e ON e.id=r.event_id LEFT JOIN parcel p ON p.id=e.parcel_id", "p.network_id")
    );
    private static final List<String> GUARDS = List.of(
        """
        SELECT EXISTS (SELECT 1 FROM pickup_point p
            LEFT JOIN org_unit s ON s.id=p.site_unit_id
            LEFT JOIN org_unit n ON n.id=p.network_id
            LEFT JOIN delivery_area a ON a.id=p.area_id
            WHERE s.id IS NULL OR n.id IS NULL OR a.id IS NULL
              OR NOT (s.parent_id <=> p.network_id) OR n.kind<>'NETWORK'
              OR s.kind<>'PICKUP_STATION' OR p.kind<>'PICKUP_STATION'
              OR a.network_id<>p.network_id)
        """,
        "SELECT EXISTS (SELECT site_unit_id FROM pickup_point GROUP BY site_unit_id HAVING COUNT(*)<>1)",
        """
        SELECT EXISTS (SELECT 1 FROM parcel WHERE
            (stage='AT_PICKUP_STATION' AND
                (NOT (holder_kind <=> 'PICKUP_STATION') OR holder_point_id IS NULL
                    OR holder_unit_id IS NOT NULL OR holder_worker_id IS NOT NULL))
            OR (stage<>'AT_PICKUP_STATION' AND (holder_kind <=> 'PICKUP_STATION' OR holder_point_id IS NOT NULL)))
        """,
        """
        SELECT EXISTS (SELECT 1 FROM parcel p JOIN pickup_point pt ON pt.id=p.holder_point_id
            WHERE p.stage='AT_PICKUP_STATION' AND NOT EXISTS (
                SELECT 1 FROM parcel_authorization a
                JOIN transfer_item i ON i.id=a.transfer_item_id AND i.parcel_id=p.id
                JOIN transfer_batch b ON b.id=i.batch_id AND b.network_id=p.network_id
                JOIN custody_handover h ON h.event_id=i.received_event_id
                JOIN parcel_event e ON e.id=h.event_id AND e.parcel_id=p.id
                WHERE a.parcel_id=p.id AND a.kind='STATION_TRANSFER' AND a.status='USED'
                  AND a.unit_id=p.network_id AND a.target_unit_id=pt.site_unit_id
                  AND b.target_unit_id=pt.site_unit_id AND h.to_kind='PICKUP_STATION'
                  AND h.to_point_id=pt.id))
        """,
        """
        SELECT EXISTS (SELECT 1 FROM custody_handover WHERE
           (from_point_id IS NOT NULL AND from_kind<>'PICKUP_STATION')
           OR (from_kind='PICKUP_STATION' AND from_point_id IS NULL)
           OR (to_point_id IS NOT NULL AND to_kind<>'PICKUP_STATION')
           OR (to_kind='PICKUP_STATION' AND to_point_id IS NULL))
        """
    );
    private static final String ORG = """
        ALTER TABLE org_unit
            ADD COLUMN station_area_id BIGINT NULL,
            ADD COLUMN station_pickup_name VARCHAR(128) NULL,
            ADD COLUMN station_address VARCHAR(512) NULL,
            ADD COLUMN station_contact_phone VARCHAR(32) NULL,
            ADD COLUMN station_pickup_active BOOLEAN NOT NULL DEFAULT FALSE,
            ADD COLUMN legacy_point_id BIGINT NULL,
            ADD CONSTRAINT uq_org_legacy_point UNIQUE (legacy_point_id),
            ADD CONSTRAINT uq_org_parent_id UNIQUE (parent_id,id),
            ADD CONSTRAINT fk_org_station_area FOREIGN KEY (parent_id,station_area_id)
                REFERENCES delivery_area(network_id,id),
            ADD CONSTRAINT ck_org_station_config CHECK (
                (station_area_id IS NULL AND station_pickup_name IS NULL AND station_address IS NULL
                    AND station_contact_phone IS NULL AND station_pickup_active=FALSE AND legacy_point_id IS NULL)
                OR (kind='PICKUP_STATION' AND parent_id IS NOT NULL AND station_area_id IS NOT NULL
                    AND station_pickup_name IS NOT NULL AND station_address IS NOT NULL))
        """;
    private static final String COPY = """
        UPDATE org_unit s JOIN pickup_point p ON p.site_unit_id=s.id
        SET s.station_area_id=p.area_id, s.station_pickup_name=p.name, s.station_address=p.address,
            s.station_contact_phone=p.business_phone, s.station_pickup_active=p.active, s.legacy_point_id=p.id
        """;
    private static final List<String> CONTRACT = List.of(
        """
        ALTER TABLE parcel DROP FOREIGN KEY fk_parcel_holder_point,
            DROP COLUMN holder_point_id,
            ADD CONSTRAINT fk_parcel_holder_station FOREIGN KEY(network_id,holder_station_id)
                REFERENCES org_unit(parent_id,id)
        """,
        """
        ALTER TABLE delivery_area DROP CHECK ck_area_fulfillment_mode,
            DROP FOREIGN KEY fk_area_contracted_point, DROP COLUMN contracted_point_id,
            ADD CONSTRAINT fk_area_contracted_station FOREIGN KEY(network_id,contracted_station_id)
                REFERENCES org_unit(parent_id,id),
            ADD CONSTRAINT ck_area_fulfillment_mode CHECK (
                (fulfillment_mode='DIRECT' AND contracted_station_id IS NULL)
                OR (fulfillment_mode='PICKUP_STATION' AND contracted_station_id IS NOT NULL))
        """,
        """
        ALTER TABLE delivery_agreement DROP CHECK chk_delivery_agreement_destination,
            DROP COLUMN pickup_point_id,
            ADD CONSTRAINT fk_agreement_station FOREIGN KEY(pickup_station_id) REFERENCES org_unit(id),
            ADD CONSTRAINT chk_delivery_agreement_destination CHECK (
                (method='HOME' AND home_address IS NOT NULL AND CHAR_LENGTH(TRIM(home_address))>0 AND pickup_station_id IS NULL)
                OR (method='PICKUP' AND pickup_station_id IS NOT NULL AND home_address IS NULL))
        """,
        """
        ALTER TABLE delivery_result DROP FOREIGN KEY fk_delivery_result_point,
            DROP INDEX ix_delivery_result_pickup_code, DROP COLUMN actual_point_id,
            ADD CONSTRAINT fk_delivery_result_station FOREIGN KEY(actual_station_id) REFERENCES org_unit(id),
            ADD INDEX ix_delivery_result_pickup_code(actual_station_id,pickup_code)
        """,
        """
        ALTER TABLE custody_handover DROP COLUMN from_point_id, DROP COLUMN to_point_id,
            ADD CONSTRAINT fk_handover_from_station FOREIGN KEY(from_station_id) REFERENCES org_unit(id),
            ADD CONSTRAINT fk_handover_to_station FOREIGN KEY(to_station_id) REFERENCES org_unit(id)
        """,
        "DROP TABLE pickup_point"
    );
    @Override public boolean canExecuteInTransaction() { return false; }
    @Override public Integer getChecksum() {
        var crc = new CRC32();
        crc.update((REFS.toString()+GUARDS+ORG+COPY+CONTRACT).getBytes(StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }
    @Override public void migrate(Context context) throws SQLException {
        try (var s = context.getConnection().createStatement()) {
            for (String guard : GUARDS) block(s, guard, "unsupported/ambiguous station or holder facts");
            for (Ref r : REFS) {
                block(s, "SELECT EXISTS (SELECT 1 FROM " + r.source +
                        " LEFT JOIN pickup_point pt ON pt.id=r." + r.oldId +
                        " WHERE r." + r.oldId + " IS NOT NULL AND (pt.id IS NULL OR " + r.network + " IS NULL OR NOT (pt.network_id <=> " + r.network + ")))",
                        r.table+"."+r.oldId+" has no same-network point mapping");
            }
            s.execute(ORG);
            s.executeUpdate(COPY);
            for (Ref r : REFS) {
                s.execute("ALTER TABLE "+r.table+" ADD COLUMN "+r.newId+" BIGINT NULL");
                s.executeUpdate("UPDATE "+r.table+" r JOIN pickup_point pt ON pt.id=r."+r.oldId+
                        " SET r."+r.newId+"=pt.site_unit_id");
                block(s, "SELECT EXISTS (SELECT 1 FROM "+r.table+" r LEFT JOIN pickup_point pt ON pt.id=r."+r.oldId+
                        " WHERE NOT (r."+r.newId+" <=> pt.site_unit_id))", "incomplete backfill "+r.table+"."+r.newId);
            }
            block(s, """
                SELECT EXISTS (SELECT 1 FROM pickup_point p LEFT JOIN org_unit s ON s.id=p.site_unit_id
                   WHERE NOT (s.legacy_point_id <=> p.id) OR NOT (s.station_area_id <=> p.area_id)
                     OR NOT (CAST(s.station_pickup_name AS BINARY) <=> CAST(p.name AS BINARY))
                     OR NOT (CAST(s.station_address AS BINARY) <=> CAST(p.address AS BINARY))
                     OR NOT (CAST(s.station_contact_phone AS BINARY) <=> CAST(p.business_phone AS BINARY))
                     OR NOT (s.station_pickup_active <=> p.active))
                """, "station backfill mismatch");
            for (String sql : CONTRACT) s.execute(sql);
        }
    }
    private static void block(Statement statement, String query, String reason) throws SQLException {
        try (var rs = statement.executeQuery(query)) {
            if (!rs.next() || rs.getBoolean(1) || rs.wasNull()) throw new SQLException("V47 blocked: "+reason+
                    "; keep pre-upgrade backup and review historical mappings; never guess or clear evidence.");
        }
    }
}
