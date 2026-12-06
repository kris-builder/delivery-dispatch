package org.example.delivery.messaging;

import java.sql.ResultSet;
import java.sql.SQLException;

public record OutboxMessage(long id, long networkId, long parcelId, String waybillNo,
                            String type, String topic, String shardingKey, String payload, String traceId) {
    public OutboxMessage(long id, long networkId, long parcelId, String waybillNo,
                         String type, String topic, String shardingKey, String payload) {
        this(id, networkId, parcelId, waybillNo, type, topic, shardingKey, payload, null);
    }

    static OutboxMessage read(ResultSet row, int index) throws SQLException {
        return new OutboxMessage(row.getLong("id"), row.getLong("network_id"), row.getLong("parcel_id"),
                row.getString("waybill_no"), row.getString("event_type"), row.getString("topic"),
                row.getString("sharding_key"), row.getString("payload_json"), row.getString("trace_id"));
    }

    String key() {
        return "outbox:" + id;
    }
}
