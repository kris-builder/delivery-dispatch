package db.migration;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.zip.CRC32;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/**
 * Additive identity mapping only. Writers must be stopped: this is not a
 * deployable intermediate version and does not switch any identity consumer.
 * In MySQL DDL auto-commits; the two original identity tables stay intact.
 */
public class V48__Create_employee_identity_mapping extends BaseJavaMigration {
    private record Guard(String name, String query) {}

    private static final List<Guard> GUARDS = List.of(
            new Guard("invalid legacy account ID or credentials", """
                    SELECT EXISTS(SELECT 1 FROM employee_account
                      WHERE id <= 0 OR (worker_id IS NOT NULL AND worker_id <= 0)
                         OR BINARY status NOT IN ('ACTIVE','DISABLED')
                         OR session_version < 0)
                    """),
            new Guard("invalid legacy profile ID or kind", """
                    SELECT EXISTS(SELECT 1 FROM worker_profile
                      WHERE id <= 0 OR BINARY kind NOT IN
                         ('NETWORK_COURIER','PICKUP_STATION_COURIER','TRANSFER_DRIVER'))
                    """),
            new Guard("account role, unit, network or explicit profile binding mismatch", """
                    SELECT EXISTS(SELECT 1 FROM employee_account a
                      LEFT JOIN org_unit u ON u.id=a.unit_id
                      LEFT JOIN org_unit n ON n.id=COALESCE(u.parent_id,u.id)
                      LEFT JOIN worker_profile w ON w.id=a.worker_id
                      WHERE u.id IS NULL OR n.id IS NULL OR BINARY n.kind <> 'NETWORK'
                        OR n.parent_id IS NOT NULL
                        OR NOT (
                           (BINARY u.kind='NETWORK' AND u.parent_id IS NULL AND
                             ((BINARY a.role_code IN ('NETWORK_DISPATCHER','NETWORK_OPERATOR')
                               AND a.worker_id IS NULL) OR
                              (BINARY a.role_code IN ('NETWORK_COURIER','NETWORK_TRANSFER_DRIVER')
                               AND a.worker_id IS NOT NULL))) OR
                           (BINARY u.kind='PICKUP_STATION' AND u.parent_id IS NOT NULL AND
                             ((BINARY a.role_code IN ('PICKUP_STATION_LEADER','PICKUP_STATION_SORTER')
                               AND a.worker_id IS NULL) OR
                              (BINARY a.role_code='PICKUP_STATION_COURIER' AND a.worker_id IS NOT NULL)))
                        )
                        OR (a.worker_id IS NOT NULL AND
                            (w.id IS NULL OR a.unit_id<>w.unit_id OR
                             BINARY w.kind<>CASE WHEN BINARY a.role_code='NETWORK_TRANSFER_DRIVER'
                                                THEN 'TRANSFER_DRIVER' ELSE a.role_code END)))
                    """),
            new Guard("profile unit or network mismatch", """
                    SELECT EXISTS(SELECT 1 FROM worker_profile w
                      LEFT JOIN org_unit u ON u.id=w.unit_id
                      LEFT JOIN org_unit n ON n.id=COALESCE(u.parent_id,u.id)
                      WHERE u.id IS NULL OR n.id IS NULL OR BINARY n.kind<>'NETWORK'
                         OR n.parent_id IS NOT NULL OR NOT (
                           (BINARY u.kind='NETWORK' AND u.parent_id IS NULL AND
                             BINARY w.kind IN ('NETWORK_COURIER','TRANSFER_DRIVER'))
                           OR (BINARY u.kind='PICKUP_STATION' AND u.parent_id IS NOT NULL AND
                             BINARY w.kind='PICKUP_STATION_COURIER')))
                    """),
            new Guard("ambiguous legacy profile binding", """
                    SELECT EXISTS(SELECT worker_id FROM employee_account
                      WHERE worker_id IS NOT NULL GROUP BY worker_id HAVING COUNT(*)>1)
                    """)
    );

    private static final String HIGH_WATER = """
            SELECT GREATEST(COALESCE((SELECT MAX(id) FROM employee_account),0),
                            COALESCE((SELECT MAX(id) FROM worker_profile),0)),
                   (SELECT COUNT(*) FROM worker_profile w
                       WHERE NOT EXISTS(SELECT 1 FROM employee_account a WHERE a.worker_id=w.id))
            """;

    // NULL employment_active denotes an account without an old employment profile.
    // Historical profile kind and login status remain independent facts. A legacy
    // role is not an authorization to sign in, regardless of its old status.
    private static final String DDL = """
            CREATE TABLE employee (
                id BIGINT NOT NULL AUTO_INCREMENT,
                network_id BIGINT NOT NULL,
                unit_id BIGINT NOT NULL,
                role_code VARCHAR(32) NOT NULL,
                employee_no VARCHAR(64) NULL,
                display_name VARCHAR(128) NULL,
                employment_active BOOLEAN NULL,
                login_name VARCHAR(64) NULL,
                password_hash VARCHAR(100) NULL,
                login_status VARCHAR(16) NOT NULL,
                must_change_password BOOLEAN NULL,
                session_version BIGINT NULL,
                legacy_account_id BIGINT NULL,
                legacy_worker_id BIGINT NULL,
                legacy_worker_kind VARCHAR(32) NULL,
                PRIMARY KEY (id),
                CONSTRAINT uq_employee_network_id UNIQUE (network_id,id),
                CONSTRAINT uq_employee_number UNIQUE (unit_id,employee_no),
                CONSTRAINT uq_employee_login UNIQUE (login_name),
                CONSTRAINT uq_employee_legacy_account UNIQUE (legacy_account_id),
                CONSTRAINT uq_employee_legacy_worker UNIQUE (legacy_worker_id),
                CONSTRAINT fk_employee_network FOREIGN KEY (network_id) REFERENCES org_unit (id),
                CONSTRAINT fk_employee_unit FOREIGN KEY (unit_id) REFERENCES org_unit (id),
                CONSTRAINT ck_employee_role CHECK (role_code IN
                    ('NETWORK_DISPATCHER','NETWORK_OPERATOR','NETWORK_COURIER',
                     'PICKUP_STATION_LEADER','PICKUP_STATION_SORTER',
                     'NETWORK_TRANSFER_DRIVER','PICKUP_STATION_COURIER')),
                CONSTRAINT ck_employee_login CHECK (
                    (login_status='NO_LOGIN' AND login_name IS NULL AND password_hash IS NULL
                     AND must_change_password IS NULL AND session_version IS NULL)
                    OR (login_status IN ('ACTIVE','DISABLED') AND login_name IS NOT NULL
                     AND password_hash IS NOT NULL AND must_change_password IS NOT NULL
                     AND session_version IS NOT NULL AND session_version>=0)),
                CONSTRAINT ck_employee_old_account CHECK
                    (legacy_account_id IS NULL OR login_status<>'NO_LOGIN'),
                CONSTRAINT ck_employee_old_profile CHECK (
                    (legacy_worker_id IS NULL AND legacy_worker_kind IS NULL)
                    OR (legacy_worker_id IS NOT NULL AND legacy_worker_kind IS NOT NULL
                        AND employment_active IS NOT NULL AND employee_no IS NOT NULL
                        AND display_name IS NOT NULL AND
                        ((legacy_worker_kind='TRANSFER_DRIVER' AND role_code='NETWORK_TRANSFER_DRIVER')
                         OR (legacy_worker_kind IN ('NETWORK_COURIER','PICKUP_STATION_COURIER')
                             AND role_code=legacy_worker_kind)))),
                KEY ix_employee_network_role_active (network_id,role_code,employment_active,id),
                KEY ix_employee_unit_login (unit_id,login_status)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """;

    private static final String INSERT_ACCOUNTS = """
            INSERT INTO employee (id,network_id,unit_id,role_code,employee_no,display_name,employment_active,
                login_name,password_hash,login_status,must_change_password,session_version,
                legacy_account_id,legacy_worker_id,legacy_worker_kind)
            SELECT a.id,COALESCE(u.parent_id,u.id),a.unit_id,a.role_code,w.worker_no,w.display_name,w.active,
                a.login_name,a.password_hash,a.status,a.must_change_password,a.session_version,
                a.id,w.id,w.kind
            FROM employee_account a JOIN org_unit u ON u.id=a.unit_id
            LEFT JOIN worker_profile w ON w.id=a.worker_id
            ORDER BY a.id
            """;

    private static final String INSERT_PROFILE_ONLY = """
            INSERT INTO employee (id,network_id,unit_id,role_code,employee_no,display_name,employment_active,
                login_name,password_hash,login_status,must_change_password,session_version,
                legacy_account_id,legacy_worker_id,legacy_worker_kind)
            SELECT CAST(? + ROW_NUMBER() OVER (ORDER BY w.id) AS SIGNED),
                COALESCE(u.parent_id,u.id),w.unit_id,
                CASE WHEN BINARY w.kind='TRANSFER_DRIVER' THEN 'NETWORK_TRANSFER_DRIVER' ELSE w.kind END,
                w.worker_no,w.display_name,w.active,NULL,NULL,'NO_LOGIN',NULL,NULL,NULL,w.id,w.kind
            FROM worker_profile w JOIN org_unit u ON u.id=w.unit_id
            WHERE NOT EXISTS(SELECT 1 FROM employee_account a WHERE a.worker_id=w.id)
            """;

    private static final List<Guard> VERIFY = List.of(
            new Guard("account count", """
                    SELECT (SELECT COUNT(*) FROM employee_account) <>
                        (SELECT COUNT(*) FROM employee WHERE legacy_account_id IS NOT NULL)
                    """),
            new Guard("profile count", """
                    SELECT (SELECT COUNT(*) FROM worker_profile) <>
                        (SELECT COUNT(*) FROM employee WHERE legacy_worker_id IS NOT NULL)
                    """),
            new Guard("unmapped employee row", """
                    SELECT EXISTS(SELECT 1 FROM employee
                      WHERE legacy_account_id IS NULL AND legacy_worker_id IS NULL)
                    """),
            new Guard("account field or binding preservation", """
                    SELECT EXISTS(SELECT 1 FROM employee_account a JOIN org_unit u ON u.id=a.unit_id
                      LEFT JOIN employee e ON e.legacy_account_id=a.id
                      WHERE e.id IS NULL OR NOT (
                        e.id=a.id AND e.unit_id=a.unit_id AND e.network_id=COALESCE(u.parent_id,u.id)
                        AND BINARY e.role_code=BINARY a.role_code AND e.legacy_worker_id<=>a.worker_id
                        AND BINARY e.login_name<=>BINARY a.login_name
                        AND BINARY e.password_hash<=>BINARY a.password_hash
                        AND BINARY e.login_status=BINARY a.status
                        AND e.must_change_password<=>a.must_change_password
                        AND e.session_version<=>a.session_version AND (a.worker_id IS NOT NULL OR
                            (e.employee_no IS NULL AND e.display_name IS NULL AND e.employment_active IS NULL))))
                    """),
            new Guard("profile field preservation", """
                    SELECT EXISTS(SELECT 1 FROM worker_profile w JOIN org_unit u ON u.id=w.unit_id
                      LEFT JOIN employee_account a ON a.worker_id=w.id
                      LEFT JOIN employee e ON e.legacy_worker_id=w.id
                      WHERE e.id IS NULL OR NOT (
                        e.unit_id=w.unit_id AND e.network_id=COALESCE(u.parent_id,u.id)
                        AND BINARY e.employee_no<=>BINARY w.worker_no
                        AND BINARY e.display_name<=>BINARY w.display_name
                        AND e.employment_active<=>w.active
                        AND BINARY e.legacy_worker_kind<=>BINARY w.kind
                        AND e.legacy_account_id<=>a.id
                        AND (a.id IS NOT NULL OR e.login_status='NO_LOGIN')))
                    """)
    );

    @Override
    public boolean canExecuteInTransaction() {
        return false;
    }

    @Override
    public Integer getChecksum() {
        var crc = new CRC32();
        for (Guard guard : GUARDS) update(crc, guard.name() + guard.query());
        update(crc, HIGH_WATER);
        update(crc, DDL);
        update(crc, INSERT_ACCOUNTS);
        update(crc, INSERT_PROFILE_ONLY);
        for (Guard guard : VERIFY) update(crc, guard.name() + guard.query());
        return (int) crc.getValue();
    }

    private static void update(CRC32 crc, String text) {
        crc.update(text.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public void migrate(Context context) throws SQLException {
        try (var statement = context.getConnection().createStatement()) {
            verify(statement, GUARDS, "V48 blocked before DDL: ");
            long high;
            long next;
            try (var row = statement.executeQuery(HIGH_WATER)) {
                if (!row.next()) throw new SQLException("V48 cannot establish identity high-water mark");
                high = row.getLong(1);
                long unlinked = row.getLong(2);
                try {
                    next = Math.addExact(Math.addExact(high, unlinked), 1);
                } catch (ArithmeticException ex) {
                    throw new SQLException("V48 blocked before DDL: legacy identity space exhausted");
                }
            }

            statement.execute(DDL);
            statement.executeUpdate(INSERT_ACCOUNTS);
            try (var insert = context.getConnection().prepareStatement(INSERT_PROFILE_ONLY)) {
                // DECIMAL avoids intermediate BIGINT overflow in the ROW_NUMBER expression.
                insert.setBigDecimal(1, BigDecimal.valueOf(high));
                insert.executeUpdate();
            }
            verify(statement, VERIFY, "V48 mapping verification failed; both source tables retained: ");
            // Also reserve the entire old worker ID domain, even when every profile is already linked.
            // The source is a validated signed long, never a user-controlled SQL value.
            statement.execute("ALTER TABLE employee AUTO_INCREMENT=" + next);
        }
    }

    private static void verify(Statement statement, List<Guard> guards, String message) throws SQLException {
        for (Guard guard : guards) {
            try (var row = statement.executeQuery(guard.query())) {
                if (!row.next() || row.getBoolean(1)) {
                    // Do not expose identity values or credentials in Flyway errors.
                    throw new SQLException(message + guard.name());
                }
            }
        }
    }
}
