package org.example.delivery;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.PropertySource;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

@TestConfiguration(proxyBeanMethods = false)
@PropertySource("classpath:isolated-cache.properties")
class TestcontainersConfiguration {
    private static final MySQLContainer SHARED_MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4.13"))
            .withCommand("--default-time-zone=+08:00", "--innodb-use-native-aio=OFF", "--max-connections=500");
    private static final AtomicInteger NEXT_DB = new AtomicInteger();

    // Do not expose MySQLContainer as a Spring bean: Spring Boot's Testcontainers lifecycle stops
    // container beans on context close regardless of destroyMethod = "".
    static MySQLContainer sharedMysql() {
        ensureStarted();
        return SHARED_MYSQL;
    }

    @Bean
    JdbcConnectionDetails mysqlConnectionDetails() {
        MySQLContainer mysql = sharedMysql();
        String dbName = "test_" + NEXT_DB.incrementAndGet();
        String rootUrl = "jdbc:mysql://%s:%d/?useSSL=false&allowPublicKeyRetrieval=true"
                .formatted(mysql.getHost(), mysql.getMappedPort(3306));
        try (var conn = DriverManager.getConnection(rootUrl, "root", mysql.getPassword());
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE DATABASE IF NOT EXISTS `" + dbName
                    + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
            stmt.execute("GRANT ALL PRIVILEGES ON `" + dbName + "`.* TO '" + mysql.getUsername() + "'@'%'");
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to create isolated test database " + dbName, ex);
        }
        String jdbcUrl = "jdbc:mysql://%s:%d/%s?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=%%2B08:00&forceConnectionTimeZoneToSession=true"
                .formatted(mysql.getHost(), mysql.getMappedPort(3306), dbName);
        return new JdbcConnectionDetails() {
            @Override
            public String getUsername() {
                return mysql.getUsername();
            }

            @Override
            public String getPassword() {
                return mysql.getPassword();
            }

            @Override
            public String getJdbcUrl() {
                return jdbcUrl;
            }
        };
    }

    private static synchronized void ensureStarted() {
        if (!SHARED_MYSQL.isRunning()) {
            SHARED_MYSQL.start();
        }
    }
}
