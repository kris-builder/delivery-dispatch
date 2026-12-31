package org.example.delivery;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class EmployeeFixtures {
    private EmployeeFixtures() {}

    static long profile(JdbcClient jdbc, long unit, String employeeNo, String kind, String displayName, boolean active) {
        var key = new GeneratedKeyHolder();
        String role = "TRANSFER_DRIVER".equals(kind) ? "NETWORK_TRANSFER_DRIVER" : kind;
        assertEquals(1, jdbc.sql("""
                INSERT INTO employee (network_id, unit_id, employee_no, role_code, display_name, employment_active, login_status)
                SELECT COALESCE(parent_id, id), id, :no, :role, :display, :active, 'NO_LOGIN'
                FROM org_unit WHERE id = :unit
                """).param("no", employeeNo).param("role", role).param("display", displayName)
                .param("active", active).param("unit", unit).update(key, "id"));
        long id = key.getKey().longValue();
        assertEquals(1, jdbc.sql("""
                UPDATE employee SET legacy_worker_id = id, legacy_worker_kind = :kind WHERE id = :id
                """).param("kind", kind).param("id", id).update());
        return id;
    }

    static long createCourier(JdbcClient jdbc, long unit, String employeeNo, String loginName, String hash) {
        long id = profile(jdbc, unit, employeeNo, "NETWORK_COURIER", employeeNo, true);
        bind(jdbc, id, loginName, hash, "ACTIVE");
        return id;
    }

    static String operatorHash(JdbcClient jdbc) {
        return jdbc.sql("SELECT password_hash FROM employee WHERE login_name = 'operator-xu'")
                .query(String.class).single();
    }

    static void bindDemoCourier(JdbcClient jdbc, String employeeNo, String loginName) {
        bindDemoCourier(jdbc, employeeNo, loginName, operatorHash(jdbc));
    }

    static void bindDemoCourier(JdbcClient jdbc, String employeeNo, String loginName, String hash) {
        long id = jdbc.sql("""
                SELECT e.id FROM employee e JOIN org_unit u ON u.id = e.unit_id
                WHERE u.code = 'JIANGAN-DEMO' AND e.employee_no = :no
                  AND e.legacy_worker_kind = 'NETWORK_COURIER'
                """).param("no", employeeNo).query(Long.class).single();
        bind(jdbc, id, loginName, hash, "ACTIVE");
    }

    static void bindByAlias(JdbcClient jdbc, long network, long alias, String loginName, String status) {
        long id = jdbc.sql("SELECT id FROM employee WHERE network_id = :network AND legacy_worker_id = :alias")
                .param("network", network).param("alias", alias).query(Long.class).single();
        bind(jdbc, id, loginName, operatorHash(jdbc), status);
    }

    static void bind(JdbcClient jdbc, long id, String loginName, String hash, String status) {
        assertEquals(1, jdbc.sql("""
                UPDATE employee SET login_name = :login, password_hash = :hash,
                    login_status = :status, must_change_password = FALSE, session_version = 0
                WHERE id = :id AND legacy_worker_id IS NOT NULL AND login_status = 'NO_LOGIN'
                """).param("login", loginName).param("hash", hash).param("status", status).param("id", id).update());
    }
}
