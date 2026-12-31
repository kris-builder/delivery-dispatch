package db.migration;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/**
 * Retires only empty monetary settlement tables. Stop every old application
 * writer, message consumer and reconcile job; verify a restorable V54 backup
 * before upgrading. The preflight is not a lock against uncoordinated writers.
 * MySQL DDL implicitly commits, so restore on partial failure instead of rerunning.
 */
public class V55__Retire_monetary_settlement extends BaseJavaMigration {
    private static final String TABLES = "'settlement_reconcile_diff','settlement_ledger'";
    private static final String INVALID_SOURCE_SHAPE = """
        SELECT (SELECT COUNT(*) FROM information_schema.tables
                  WHERE table_schema=DATABASE() AND table_name IN (%s)
                    AND table_type='BASE TABLE' AND engine='InnoDB') <> 2
            OR (SELECT COUNT(*) FROM information_schema.tables
                  WHERE table_schema=DATABASE() AND table_name IN ('issue_case','issue_action')
                    AND table_type='BASE TABLE' AND engine='InnoDB') <> 2
            OR (SELECT COUNT(*) FROM information_schema.columns
                  WHERE table_schema=DATABASE() AND table_name IN (%s)) <> 27
            OR (SELECT COUNT(*) FROM information_schema.columns
                  WHERE table_schema=DATABASE() AND
                    ((table_name='settlement_ledger' AND column_name IN (
                        'id','network_id','parcel_id','waybill_no','beneficiary_employee_id','biz_type',
                        'amount','currency','business_date','ref_ledger_id','source_event_id',
                        'operator_employee_id','remark','created_at'))
                     OR (table_name='settlement_reconcile_diff' AND column_name IN (
                        'id','network_id','parcel_id','waybill_no','beneficiary_employee_id','business_date',
                        'diff_type','expected_amount','actual_amount','status','compensated_ledger_id',
                        'detected_at','resolved_at')))) <> 27
        """.formatted(TABLES, TABLES);

    private static final String INVALID_DEPENDENCIES = """
        SELECT @@SESSION.foreign_key_checks <> 1
            OR (SELECT COUNT(*) FROM information_schema.key_column_usage
                WHERE referenced_table_schema=DATABASE() AND referenced_table_name IN (%s)) <> 2
            OR (SELECT COUNT(*) FROM information_schema.key_column_usage
                WHERE table_schema=DATABASE() AND referenced_table_schema=DATABASE()
                  AND referenced_table_name='settlement_ledger' AND referenced_column_name='id'
                  AND ((table_name='settlement_ledger' AND column_name='ref_ledger_id')
                    OR (table_name='settlement_reconcile_diff' AND column_name='compensated_ledger_id'))) <> 2
            OR EXISTS (SELECT 1 FROM information_schema.view_table_usage
                WHERE table_schema=DATABASE() AND table_name IN (%s))
            OR EXISTS (SELECT 1 FROM information_schema.triggers
                WHERE event_object_schema=DATABASE() AND event_object_table IN (%s))
        """.formatted(TABLES, TABLES, TABLES);

    private static final List<String> RETIRED = List.of("settlement_reconcile_diff", "settlement_ledger");
    private static final List<String> DDL = List.of(
            "DROP TABLE settlement_reconcile_diff",
            "DROP TABLE settlement_ledger");

    @Override
    public boolean canExecuteInTransaction() {
        return false;
    }

    @Override
    public Integer getChecksum() {
        var checksum = new CRC32();
        checksum.update((INVALID_SOURCE_SHAPE + INVALID_DEPENDENCIES + RETIRED + DDL
                + "require-empty-without-bypass-v1").getBytes(StandardCharsets.UTF_8));
        return (int) checksum.getValue();
    }

    @Override
    public void migrate(Context context) throws SQLException {
        try (var statement = context.getConnection().createStatement()) {
            if (isTrue(statement, INVALID_SOURCE_SHAPE)) {
                throw refused("not the expected V54 settlement schema (including a possible partial migration)");
            }
            if (isTrue(statement, INVALID_DEPENDENCIES)) {
                throw refused("unexpected settlement dependencies or disabled foreign key checks");
            }

            var nonempty = new ArrayList<String>();
            for (String table : RETIRED) {
                // These identifiers are static migration literals, not request or stored values.
                if (isTrue(statement, "SELECT EXISTS (SELECT 1 FROM " + table + ")")) {
                    nonempty.add(table);
                }
            }
            if (!nonempty.isEmpty()) {
                throw refused("nonempty monetary history in " + String.join(", ", nonempty)
                        + "; obtain an authorized, verified export outside the repository and review a controlled cutover");
            }

            // The reconciliation table has a foreign key to the ledger. Drop the child first.
            for (String ddl : DDL) {
                statement.execute(ddl);
            }
        }
    }

    private static boolean isTrue(Statement statement, String sql) throws SQLException {
        try (var result = statement.executeQuery(sql)) {
            if (!result.next()) {
                throw refused("could not verify the preflight");
            }
            return result.getBoolean(1);
        }
    }

    private static SQLException refused(String reason) {
        return new SQLException("V55 settlement retirement refused: " + reason
                + ". No V55 retirement DDL executed. Keep writers stopped and preserve the restorable V54 backup.");
    }
}
