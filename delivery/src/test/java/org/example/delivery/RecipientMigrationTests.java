package org.example.delivery;

import java.util.List;
import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.jdbc.Sql;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("identity-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.target=15", "delivery.demo.temporary-password=Demo-Temporary-001"
})
class RecipientMigrationTests {
    @Autowired DataSource dataSource;
    @Autowired JdbcClient jdbc;

    @Test
    @Sql("/recipient-tracking-fixtures.sql")
    void upgradesExistingFulfillmentDataAndValidatesRecipientMigrations() {
        var flyway = Flyway.configure().dataSource(dataSource).target("22").load();
        flyway.migrate();
        flyway.validate();

        assertEquals(List.of("15", "16", "17", "17.1"), jdbc.sql("""
                SELECT version FROM flyway_schema_history
                WHERE version IN ('15', '16', '17', '17.1') AND success = 1 ORDER BY installed_rank
                """).query(String.class).list());
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version = '22' AND success = 1")
                .query(Integer.class).single());
        assertEquals(4, jdbc.sql("""
                SELECT COUNT(*) FROM parcel WHERE waybill_no LIKE 'IDENTITY01-%' AND NOT preference_home_only
                """).query(Integer.class).single());
        assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM operation_receipt WHERE client_occurred_at IS NOT NULL")
                .query(Integer.class).single());
        assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM recipient_account").query(Integer.class).single());
        assertEquals(4, jdbc.sql("SELECT COUNT(*) FROM parcel WHERE waybill_no LIKE 'IDENTITY01-%'")
                .query(Integer.class).single());
        assertEquals(7, jdbc.sql("""
                SELECT COUNT(*) FROM parcel_event e JOIN parcel p ON p.id = e.parcel_id
                WHERE p.waybill_no LIKE 'IDENTITY01-%'
                """).query(Integer.class).single());
    }
}
