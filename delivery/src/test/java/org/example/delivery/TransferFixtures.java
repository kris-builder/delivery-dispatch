package org.example.delivery;

import java.time.LocalDateTime;
import java.util.UUID;
import org.example.delivery.fulfillment.TransferAuthority;
import org.example.delivery.time.BeijingTime;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;

/** Synthetic station custody fixture. Every current item has real auth, send and receive evidence. */
final class TransferFixtures {
    private TransferFixtures() {}

    static long received(JdbcClient jdbc,long parcel,long network,long station,String batchNo) {
        LocalDateTime now=BeijingTime.now();
        long dispatcher=employee(jdbc,network,"NETWORK_DISPATCHER",network);
        long operator=employee(jdbc,network,"NETWORK_OPERATOR",network);
        long leader=employee(jdbc,network,"PICKUP_STATION_LEADER",station);
        long batch=insert(jdbc.sql("""
                INSERT INTO transfer_batch(network_id,target_unit_id,batch_no,status,published_by,published_at)
                VALUES(:n,:st,:no,'RECEIVED',:actor,:now)
                """).param("n",network).param("st",station).param("no",batchNo+"-"+UUID.randomUUID().toString().substring(0,8))
                .param("actor",dispatcher).param("now",now));
        long item=TransferAuthority.publish(jdbc,network,batch,station,parcel,dispatcher,operation(jdbc,dispatcher),now,null);
        long sent=event(jdbc,parcel,item,operator,network,"STATION_TRANSFER_SENT");
        jdbc.sql("""
                INSERT INTO custody_handover(event_id,from_kind,from_unit_id,to_kind,to_unit_id)
                VALUES(:e,'NETWORK',:n,'NETWORK',:n)
                """).param("e",sent).param("n",network).update();
        TransferAuthority.requireOne(jdbc.sql("""
                UPDATE transfer_item SET sent_event_id=:event,authorization_status='USED',
                  authorization_version=authorization_version+1 WHERE id=:item
                """).param("event",sent).param("item",item).update());
        long received=event(jdbc,parcel,item,leader,station,"STATION_TRANSFER_RECEIVED");
        jdbc.sql("""
                INSERT INTO custody_handover(event_id,from_kind,from_unit_id,to_kind,to_station_id,condition_code)
                VALUES(:e,'NETWORK',:n,'PICKUP_STATION',:st,'NORMAL')
                """).param("e",received).param("n",network).param("st",station).update();
        TransferAuthority.requireOne(jdbc.sql("UPDATE transfer_item SET received_event_id=:e WHERE id=:item")
                .param("e",received).param("item",item).update());
        return item;
    }

    static long legacyReady(JdbcClient jdbc,long parcel,long item,long network,long station) {
        long leader=employee(jdbc,network,"PICKUP_STATION_LEADER",station);
        long event=event(jdbc,parcel,item,leader,station,"STATION_PICKUP_READY");
        long action=insert(jdbc.sql("""
                INSERT INTO delivery_action(network_id,parcel_id,event_id,row_kind,action_kind,actual_station_id,
                    occurred_at,legacy_source,legacy_id)
                VALUES(:n,:p,:e,'RESULT','STATION_PICKUP_READY',:st,:now,'DELIVERY_RESULT',:e)
                """).param("n",network).param("p",parcel).param("e",event).param("st",station).param("now",BeijingTime.now()));
        TransferAuthority.requireOne(jdbc.sql("UPDATE transfer_item SET ready_action_id=:action WHERE id=:item")
                .param("action",action).param("item",item).update());
        return action;
    }

    static void historicPickup(JdbcClient jdbc,long parcel,long item,long network,long station) {
        long leader=employee(jdbc,network,"PICKUP_STATION_LEADER",station);
        long event=event(jdbc,parcel,item,leader,station,"STATION_PICKED_UP");
        long action=insert(jdbc.sql("""
                INSERT INTO delivery_action(network_id,parcel_id,event_id,row_kind,action_kind,actual_station_id,
                    occurred_at,legacy_source,legacy_id)
                VALUES(:n,:p,:e,'RESULT','STATION_PICKED_UP',:st,:now,'DELIVERY_RESULT',:e)
                """).param("n",network).param("p",parcel).param("e",event).param("st",station).param("now",BeijingTime.now()));
        jdbc.sql("""
                INSERT INTO custody_handover(event_id,from_kind,from_station_id,to_kind)
                VALUES(:e,'PICKUP_STATION',:st,'RECIPIENT')
                """).param("e",event).param("st",station).update();
        TransferAuthority.requireOne(jdbc.sql("""
                UPDATE transfer_item SET authorization_status='RELEASED',release_event_id=:e,pickup_action_id=:a,
                    authorization_version=authorization_version+1 WHERE id=:item
                """).param("e",event).param("a",action).param("item",item).update());
    }

    private static long employee(JdbcClient jdbc,long network,String role,long unit) {
        return jdbc.sql("""
                SELECT id FROM employee WHERE network_id=:network AND unit_id=:unit AND role_code=:role
                  AND login_status='ACTIVE' ORDER BY id LIMIT 1
                """).param("network",network).param("unit",unit).param("role",role).query(Long.class).single();
    }
    private static long operation(JdbcClient jdbc,long actor) {
        String key=UUID.randomUUID().toString();
        return insert(jdbc.sql("""
                INSERT INTO operation_receipt(actor_type,actor_id,command,operation_key,request_hash)
                VALUES('EMPLOYEE',:actor,'TRANSFER-FIXTURE',:key,UNHEX(SHA2(:key,256)))
                """).param("actor",actor).param("key",key));
    }
    private static long event(JdbcClient jdbc,long parcel,long item,long actor,long unit,String type) {
        return insert(jdbc.sql("""
                INSERT INTO parcel_event(parcel_id,event_type,actor_employee_id,actor_unit_id,operation_receipt_id,
                    occurred_at,details,transfer_item_id)
                VALUES(:p,:type,:actor,:unit,:operation,:now,JSON_OBJECT('transferItemId',:alias),:item)
                """).param("p",parcel).param("type",type).param("actor",actor).param("unit",unit)
                .param("operation",operation(jdbc,actor)).param("now",BeijingTime.now())
                .param("alias",Long.toString(item)).param("item",item));
    }
    private static long insert(JdbcClient.StatementSpec sql) {
        var key=new GeneratedKeyHolder(); sql.update(key,"id"); return key.getKey().longValue();
    }
}
