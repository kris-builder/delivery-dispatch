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
        this.showcase = environment.matchesProfiles("demo-showcase");
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        if (!EmployeeAccounts.validPassword(temporaryPassword)) {
            throw new IllegalArgumentException("Set DELIVERY_DEMO_TEMPORARY_PASSWORD for the identity demo profile (1–72 UTF-8 bytes)");
        }
        new ResourceDatabasePopulator(new ClassPathResource("demo/identity-demo.sql")).execute(dataSource);
        seedProfile("JIANGAN-DEMO", "courier-chen", "\u9648\u7acb");
        seedProfile("JIANGAN-DEMO", "courier-liu", "\u5218\u6d0b");
        seedProfile("OTHER-DEMO", "courier-wang", "\u738b\u5e73");
        new ResourceDatabasePopulator(new ClassPathResource("demo/identity-demo-fixed-owner.sql")).execute(dataSource);
        seed("dispatcher-zhou", "JIANGAN-DEMO", "NETWORK_DISPATCHER", !showcase);
        seed("dispatcher-other", "OTHER-DEMO", "NETWORK_DISPATCHER", true);
        seed("operator-xu", "JIANGAN-DEMO", "NETWORK_OPERATOR", !showcase);
        seed("station-leader-a", "PICKUP-DEMO-A", "PICKUP_STATION_LEADER", true);
        seed("station-leader-b", "PICKUP-DEMO-B", "PICKUP_STATION_LEADER", true);
        if (showcase) {
            seedWorkerAccount("courier-chen", "NETWORK_COURIER");
        }
    }

    private void seedProfile(String unitCode, String number, String name) {
        var unit = jdbc.sql("SELECT id FROM org_unit WHERE code=:code AND kind='NETWORK' FOR UPDATE")
                .param("code", unitCode).query(Long.class).single();
        var existing = jdbc.sql("""
                SELECT legacy_worker_id FROM employee WHERE unit_id=:unit AND employee_no=:number
                  AND network_id=:unit AND role_code='NETWORK_COURIER' AND legacy_worker_kind='NETWORK_COURIER'
                  AND legacy_worker_id IS NOT NULL
                """).param("unit", unit).param("number", number).query(Long.class).optional();
        if (existing.isPresent()) return;

        // The migration reserves the entire historic worker namespace below AUTO_INCREMENT.
        // Only a newly inserted identity may claim its allocated canonical ID as a new v1 alias.
        jdbc.sql("""
                INSERT INTO employee(network_id,unit_id,role_code,employee_no,display_name,employment_active,login_status)
                VALUES (:unit,:unit,'NETWORK_COURIER',:number,:name,TRUE,'NO_LOGIN')
                """).param("unit", unit).param("number", number).param("name", name).update();
        long id = jdbc.sql("SELECT LAST_INSERT_ID()").query(Long.class).single();
        int changed = jdbc.sql("""
                UPDATE employee SET legacy_worker_id=id,legacy_worker_kind='NETWORK_COURIER'
                WHERE id=:id AND legacy_worker_id IS NULL AND legacy_worker_kind IS NULL
                """).param("id", id).update();
        if (changed != 1) throw new IllegalStateException("Could not bind new demo worker alias");
    }

    private void seedWorkerAccount(String loginName, String role) {
        // The demo profile has an explicit worker number binding. Never overwrite a migrated login.
        jdbc.sql("""
                UPDATE employee e JOIN org_unit u ON u.id=e.unit_id AND u.code='JIANGAN-DEMO'
                SET e.login_name=:loginName,e.password_hash=:hash,e.login_status='ACTIVE',
                    e.must_change_password=FALSE,e.session_version=0
                WHERE e.employee_no=:loginName AND e.role_code=:role AND e.legacy_worker_kind=:role
                  AND e.network_id=u.id AND e.legacy_worker_id IS NOT NULL AND e.login_status='NO_LOGIN'
                  AND e.legacy_account_id IS NULL
                """).param("loginName", loginName).param("hash", passwords.encode(temporaryPassword))
                .param("role", role).update();
    }

    private void seed(String loginName, String unitCode, String role, boolean mustChangePassword) {
        jdbc.sql("""
                INSERT INTO employee(network_id,unit_id,login_name,password_hash,role_code,login_status,
                                     must_change_password,session_version)
                SELECT COALESCE(parent_id,id),id,:loginName,:hash,:role,'ACTIVE',:mustChangePassword,0
                FROM org_unit WHERE code=:unitCode
                ON DUPLICATE KEY UPDATE login_name=employee.login_name
                """).param("loginName", loginName).param("hash", passwords.encode(temporaryPassword))
                .param("role", role).param("unitCode", unitCode).param("mustChangePassword", mustChangePassword).update();
    }
}
