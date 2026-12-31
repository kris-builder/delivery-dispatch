package db.migration;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/**
 * Removes unreferenced routing, geo and pre-V40 trip/shift columns.
 * On MySQL the DDL cannot be rolled back; stop writers during migration.
 * Every nonempty-column check is performed before the first permanent DDL.
 */
public class V44__Drop_retired_columns extends BaseJavaMigration {
    private static final List<String> RETIRED_COLUMNS = List.of(
            "parcel.grid_code",
            "pickup_point.longitude",
            "pickup_point.latitude",
            "pickup_point.fence_radius_meters",
            "delivery_attempt.trip_parcel_id",
            "parcel_authorization.shift_id",
            "parcel_authorization.release_id",
            "parcel_authorization.auto_operation_id"
    );

    private static final List<String> DDL = List.of(
            "ALTER TABLE parcel DROP COLUMN grid_code",
            """
            ALTER TABLE pickup_point
                DROP CHECK ck_pickup_point_longitude,
                DROP CHECK ck_pickup_point_latitude,
                DROP CHECK ck_pickup_point_fence_radius,
                DROP COLUMN longitude,
                DROP COLUMN latitude,
                DROP COLUMN fence_radius_meters
            """,
            "ALTER TABLE delivery_attempt DROP COLUMN trip_parcel_id",
            """
            ALTER TABLE parcel_authorization
                DROP CHECK ck_authorization_source,
                DROP FOREIGN KEY fk_authorization_auto_operation,
                DROP COLUMN shift_id,
                DROP COLUMN release_id,
                DROP COLUMN auto_operation_id,
                ADD CONSTRAINT ck_authorization_source CHECK (
                    (kind = 'HOME_PICKUP' AND status IN ('USED', 'REVOKED')
                        AND valid_until IS NOT NULL AND target_unit_id IS NULL AND transfer_item_id IS NULL)
                    OR (kind = 'STATION_TRANSFER' AND target_unit_id IS NOT NULL AND transfer_item_id IS NOT NULL)
                )
            """
    );

    @Override
    public boolean canExecuteInTransaction() {
        return false; // MySQL DDL auto-commits, including when called from JDBC.
    }

    @Override
    public Integer getChecksum() {
        var checksum = new CRC32();
        checksum.update(String.join("\n", RETIRED_COLUMNS).getBytes(StandardCharsets.UTF_8));
        checksum.update(String.join("\n", DDL).getBytes(StandardCharsets.UTF_8));
        return (int) checksum.getValue();
    }

    @Override
    public void migrate(Context context) throws SQLException {
        try (var statement = context.getConnection().createStatement()) {
            var nonempty = new ArrayList<String>();
            for (String candidate : RETIRED_COLUMNS) {
                String[] parts = candidate.split("\\.");
                // Both identifiers are static literals above; no request or stored values enter SQL.
                try (var result = statement.executeQuery(
                        "SELECT EXISTS(SELECT 1 FROM " + parts[0] + " WHERE " + parts[1] + " IS NOT NULL)")) {
                    if (result.next() && result.getBoolean(1)) {
                        nonempty.add(candidate);
                    }
                }
            }
            if (!nonempty.isEmpty()) {
                // Only column names are disclosed. Do not clear values to force an upgrade.
                throw new SQLException("V44 blocked: nonempty retired columns: " + String.join(", ", nonempty)
                        + ". No V44 DDL executed. Stop writers, retain the pre-upgrade backup, and review "
                        + "a lossless historical export/migration plan before retrying.");
            }
            for (String ddl : DDL) {
                statement.execute(ddl);
            }
        }
    }
}
