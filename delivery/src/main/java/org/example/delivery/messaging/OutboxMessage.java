package org.example.delivery.messaging;

import java.sql.ResultSet;
import java.sql.SQLException;

public record OutboxMessage(long id, long networkId, long parcelId, String waybillNo,
                            String type, String topic, String shardingKey, String payload) {
    static OutboxMessage read(ResultSet row, int index) throws SQLException {
        return new OutboxMessage(row.getLong("id"), row.getLong("network_id"), row.getLong("parcel_id"),
                row.getString("waybill_no"), row.getString("event_type"), row.getString("topic"),
                row.getString("sharding_key"), row.getString("payload_json"));
    }

    String key() {
        return "outbox:" + id;
    }
}
