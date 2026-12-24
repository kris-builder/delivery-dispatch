package org.example.delivery.identity;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Profile("identity-demo & !prod")
@Component
class DemoEmployeeData implements ApplicationRunner {
    private final DataSource dataSource;
    private final JdbcClient jdbc;
    private final PasswordEncoder passwords;
    private final String temporaryPassword;
    private final boolean showcase;

    DemoEmployeeData(DataSource dataSource, JdbcClient jdbc, PasswordEncoder passwords, Environment environment,
                     @Value("${delivery.demo.temporary-password:${DELIVERY_DEMO_TEMPORARY_PASSWORD:}}") String temporaryPassword) {
        this.dataSource = dataSource;
        this.jdbc = jdbc;
        this.passwords = passwords;
        this.temporaryPassword = temporaryPassword;
        this.showcase = environment.matchesProfiles("demo-showcase & recipient-demo");
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        if (!EmployeeAccounts.validPassword(temporaryPassword)) {
            throw new IllegalArgumentException("Set DELIVERY_DEMO_TEMPORARY_PASSWORD for the identity demo profile (1–72 UTF-8 bytes)");
        }
        new ResourceDatabasePopulator(new ClassPathResource("demo/identity-demo.sql")).execute(dataSource);
        seed("dispatcher-zhou", "JIANGAN-DEMO", "NETWORK_DISPATCHER", !showcase);
        seed("dispatcher-other", "OTHER-DEMO", "NETWORK_DISPATCHER", true);
        seed("operator-xu", "JIANGAN-DEMO", "NETWORK_OPERATOR", !showcase);
        seed("station-leader-a", "PICKUP-DEMO-A", "PICKUP_STATION_LEADER", true);
        seed("station-leader-b", "PICKUP-DEMO-B", "PICKUP_STATION_LEADER", true);
        if (showcase) {
            seedWorkerAccount("courier-chen", "NETWORK_COURIER");
            jdbc.sql("""
                    INSERT INTO worker_profile (unit_id, worker_no, kind, display_name)
                    SELECT id, 'demo-transfer-driver', 'TRANSFER_DRIVER', '演示转运司机'
                    FROM org_unit WHERE code = 'JIANGAN-DEMO'
                    ON DUPLICATE KEY UPDATE worker_no = worker_profile.worker_no
                    """).update();
            seedWorkerAccount("demo-transfer-driver", "NETWORK_TRANSFER_DRIVER");
        }
    }

    private void seedWorkerAccount(String loginName, String role) {
        jdbc.sql("""
                INSERT INTO employee_account
                    (unit_id, worker_id, login_name, password_hash, role_code, status, must_change_password)
                SELECT u.id, w.id, :loginName, :hash, :role, 'ACTIVE', FALSE
                FROM org_unit u
                JOIN worker_profile w ON w.unit_id = u.id AND w.worker_no = :loginName
                WHERE u.code = 'JIANGAN-DEMO'
                ON DUPLICATE KEY UPDATE login_name = employee_account.login_name
                """).param("loginName", loginName).param("hash", passwords.encode(temporaryPassword))
                .param("role", role).update();
    }

    private void seed(String loginName, String unitCode, String role, boolean mustChangePassword) {
        jdbc.sql("""
                INSERT INTO employee_account (unit_id, login_name, password_hash, role_code, must_change_password)
                SELECT id, :loginName, :hash, :role, :mustChangePassword FROM org_unit WHERE code = :unitCode
                ON DUPLICATE KEY UPDATE login_name = employee_account.login_name
                """).param("loginName", loginName).param("hash", passwords.encode(temporaryPassword))
                .param("role", role).param("unitCode", unitCode).param("mustChangePassword", mustChangePassword).update();
    }
}
