package org.example.delivery;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class WebhookEventMigrationTests {
    @Test
    void upgradesV20AndPreservesEmployeeEventAttribution() {
        var details = new TestcontainersConfiguration().mysqlConnectionDetails();
        var db = new DriverManagerDataSource(details.getJdbcUrl(), details.getUsername(), details.getPassword());
        var jdbc = JdbcClient.create(db);
        Flyway.configure().dataSource(db).target("20").load().migrate();
        jdbc.sql("""
                INSERT INTO org_unit (id,code,name,kind,timezone)
                VALUES (100,'WEBHOOK-TEST','Webhook test','NETWORK','Asia/Shanghai')
                """).update();
        jdbc.sql("""
                INSERT INTO employee_account (id,unit_id,login_name,password_hash,role_code)
                VALUES (101,100,'migration-operator','unused','NETWORK_OPERATOR')
                """).update();
        jdbc.sql("""
                INSERT INTO parcel (id,network_id,waybill_no,created_at,updated_at)
                VALUES (102,100,'000V21',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                """).update();
        jdbc.sql("""
                INSERT INTO operation_receipt (id,actor_type,actor_id,command,operation_key,request_hash)
                VALUES (103,'EMPLOYEE',101,'INBOUND_RECEIPT','existing',UNHEX(SHA2('fixture',256)))
                """).update();
        jdbc.sql("""
                INSERT INTO parcel_event (id,parcel_id,event_type,actor_employee_id,actor_unit_id,
                    operation_receipt_id,occurred_at,details)
                VALUES (104,102,'INBOUND_RECEIVED',101,100,103,CURRENT_TIMESTAMP(6),JSON_OBJECT())
                """).update();

        Flyway.configure().dataSource(db).target("48").load().migrate();
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version='21' AND success=1")
                .query(Integer.class).single());
        assertEquals(101L, jdbc.sql("SELECT actor_employee_id FROM parcel_event WHERE id=104")
                .query(Long.class).single());
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM information_schema.key_column_usage
                WHERE table_schema=DATABASE() AND table_name='parcel_event'
                  AND column_name='actor_employee_id' AND referenced_table_name='employee_account'
                """).query(Integer.class).single());
    }
}
