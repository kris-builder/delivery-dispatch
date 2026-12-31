package org.example.delivery;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class V38ToV42UpgradeTests {
    @Test
    void pendingReturnRetainsPickupAndReasonAcrossTripRemoval() {
        var details = new TestcontainersConfiguration().mysqlConnectionDetails();
        var db = new DriverManagerDataSource(details.getJdbcUrl(), details.getUsername(), details.getPassword());
        var jdbc = JdbcClient.create(db);
        Flyway.configure().dataSource(db).target("38").load().migrate();
        jdbc.sql("INSERT INTO org_unit(id,code,name,kind,timezone) VALUES(1,'UP','UP','NETWORK','Asia/Shanghai')").update();
        jdbc.sql("INSERT INTO worker_profile(id,unit_id,worker_no,kind,display_name) VALUES(1,1,'C','NETWORK_COURIER','Chen')").update();
        jdbc.sql("""
                INSERT INTO employee_account(id,unit_id,worker_id,login_name,password_hash,role_code)
                VALUES(1,1,1,'chen','fixture','NETWORK_COURIER')
                """).update();
        jdbc.sql("""
                INSERT INTO parcel(id,network_id,waybill_no,stage,holder_kind,holder_worker_id,created_at,updated_at)
                VALUES(1,1,'P1','PENDING_STATION_RETURN','WORKER',1,NOW(),NOW())
                """).update();
        jdbc.sql("""
                INSERT INTO operation_receipt(id,actor_type,actor_id,command,operation_key,request_hash)
                VALUES(1,'EMPLOYEE',1,'COURIER_PICKUP','test',UNHEX(REPEAT('00',32)))
                """).update();
        jdbc.sql("""
                INSERT INTO parcel_event(id,parcel_id,event_type,actor_employee_id,actor_unit_id,operation_receipt_id,occurred_at,details)
                VALUES(11,1,'COURIER_PICKED_UP',1,1,1,NOW(),JSON_OBJECT('workerId','1')),
                      (12,1,'DELIVERY_FAILED',1,1,1,NOW(),JSON_OBJECT('reasonCode','RECIPIENT_REFUSED'))
                """).update();
        jdbc.sql("""
                INSERT INTO duty_shift(id,unit_id,service_date,code,starts_at,ends_at)
                VALUES(1,1,CURRENT_DATE,'AM',NOW(),DATE_ADD(NOW(),INTERVAL 1 HOUR))
                """).update();
        jdbc.sql("INSERT INTO delivery_trip(id,origin_unit_id,worker_id,shift_id,opened_at) VALUES(1,1,1,1,NOW())").update();
        jdbc.sql("INSERT INTO trip_parcel(trip_id,parcel_id,received_event_id) VALUES(1,1,11)").update();
        Flyway.configure().dataSource(db).target("48").load().migrate();
        assertEquals(1, jdbc.sql("""
                SELECT COUNT(*) FROM parcel p JOIN parcel_exception x ON x.parcel_id=p.id
                JOIN exception_action a ON a.exception_id=x.id
                WHERE p.stage='OUT_FOR_DELIVERY' AND p.holder_worker_id=1 AND p.assigned_worker_id=1
                  AND p.pickup_event_id=11 AND x.status='OPEN' AND a.event_id=12 AND a.reason='RECIPIENT_REFUSED'
                """).query(Integer.class).single());
        assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM delivery_result").query(Integer.class).single());
        assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM settlement_ledger").query(Integer.class).single());
    }
}
