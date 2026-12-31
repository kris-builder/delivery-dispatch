package db.migration;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.zip.CRC32;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/**
 * Moves the fixed owner and its exact comparison timestamp onto the area.
 * Stop all application writers and retain a verified V45 backup before running.
 * MySQL DDL auto-commits. A failed partial migration requires restoring that
 * backup before retrying, not blindly repairing the Flyway history.
 */
public class V46__Merge_area_fixed_owner extends BaseJavaMigration {
    private static final String UNSAFE_SCHEMA = """
            SELECT NOT EXISTS (
                SELECT 1 FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_name='area_duty' AND table_type='BASE TABLE'
            ) OR EXISTS (
                SELECT 1 FROM information_schema.columns
                WHERE table_schema=DATABASE() AND table_name='delivery_area'
                  AND column_name IN ('fixed_worker_id','fixed_owner_updated_at')
            ) OR EXISTS (
                SELECT 1 FROM information_schema.statistics
                WHERE table_schema=DATABASE() AND table_name='worker_profile'
                  AND index_name='uq_worker_profile_unit_id'
            )
            """;
    private static final String BAD_OWNER = """
            SELECT EXISTS (
                SELECT 1 FROM area_duty d
                LEFT JOIN delivery_area a ON a.id=d.area_id
                LEFT JOIN worker_profile w ON w.id=d.worker_id
                WHERE a.id IS NULL OR w.id IS NULL OR w.unit_id<>a.network_id
                   OR w.kind<>'NETWORK_COURIER' OR d.updated_at IS NULL
            ) OR EXISTS (
                SELECT 1 FROM area_duty GROUP BY area_id HAVING COUNT(*)>1
            )
            """;
    private static final String WORKER_KEY = """
            ALTER TABLE worker_profile ADD CONSTRAINT uq_worker_profile_unit_id UNIQUE (unit_id,id)
            """;
    private static final String OWNER_COLUMNS = """
            ALTER TABLE delivery_area
                ADD COLUMN fixed_worker_id BIGINT NULL,
                ADD COLUMN fixed_owner_updated_at DATETIME(6) NULL,
                ADD KEY ix_area_fixed_worker (network_id,fixed_worker_id),
                ADD CONSTRAINT fk_area_fixed_worker FOREIGN KEY (network_id,fixed_worker_id)
                    REFERENCES worker_profile (unit_id,id),
                ADD CONSTRAINT ck_area_fixed_owner_pair CHECK (
                    (fixed_worker_id IS NULL) = (fixed_owner_updated_at IS NULL)
                )
            """;
    private static final String COPY = """
            UPDATE delivery_area a JOIN area_duty d ON d.area_id=a.id
            SET a.fixed_worker_id=d.worker_id, a.fixed_owner_updated_at=d.updated_at
            """;
    private static final String DIFFERENCE = """
            SELECT EXISTS (
                SELECT 1 FROM area_duty d LEFT JOIN delivery_area a ON a.id=d.area_id
                WHERE a.id IS NULL OR NOT (a.fixed_worker_id <=> d.worker_id)
                   OR NOT (a.fixed_owner_updated_at <=> d.updated_at)
            ) OR EXISTS (
                SELECT 1 FROM delivery_area a LEFT JOIN area_duty d ON d.area_id=a.id
                WHERE d.area_id IS NULL
                  AND (a.fixed_worker_id IS NOT NULL OR a.fixed_owner_updated_at IS NOT NULL)
            )
            """;
    private static final String DROP_SOURCE = "DROP TABLE area_duty";

    @Override
    public boolean canExecuteInTransaction() {
        return false;
    }

    @Override
    public Integer getChecksum() {
        var checksum = new CRC32();
        checksum.update(String.join("\n", UNSAFE_SCHEMA, BAD_OWNER, WORKER_KEY, OWNER_COLUMNS, COPY, DIFFERENCE,
                DROP_SOURCE).getBytes(StandardCharsets.UTF_8));
        return (int) checksum.getValue();
    }

    @Override
    public void migrate(Context context) throws SQLException {
        try (var statement = context.getConnection().createStatement()) {
            if (matches(statement, UNSAFE_SCHEMA)) {
                throw new SQLException("V46 blocked: not a clean V45 fixed-owner schema. No V46 DDL executed in this "
                        + "run. Stop writers and review or restore the verified V45 backup before retrying.");
            }
            if (matches(statement, BAD_OWNER)) {
                // Inactive or unlinked same-network couriers are valid historical configurations.
                throw new SQLException("V46 blocked: orphaned, cross-network, non-courier or duplicate legacy owner. "
                        + "No V46 DDL executed. Preserve the source rows for review.");
            }
            statement.execute(WORKER_KEY);
            statement.execute(OWNER_COLUMNS);
            statement.executeUpdate(COPY);
            if (matches(statement, DIFFERENCE)) {
                throw new SQLException("V46 copy verification failed; area_duty was not dropped. Stop writers and "
                        + "restore the verified V45 backup before retrying.");
            }
            statement.execute(DROP_SOURCE);
        }
    }

    private static boolean matches(Statement statement, String query) throws SQLException {
        try (var row = statement.executeQuery(query)) {
            if (!row.next()) throw new SQLException("V46 guard did not return a row");
            boolean result = row.getBoolean(1);
            if (row.wasNull()) throw new SQLException("V46 guard returned NULL");
            return result;
        }
    }
}
