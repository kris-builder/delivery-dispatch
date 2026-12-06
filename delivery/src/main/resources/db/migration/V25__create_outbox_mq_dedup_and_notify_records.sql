CREATE TABLE outbox_event (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    network_id BIGINT NOT NULL,
    parcel_id BIGINT,
    waybill_no VARCHAR(64) COLLATE utf8mb4_0900_bin NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    topic VARCHAR(64) NOT NULL,
    sharding_key VARCHAR(64) COLLATE utf8mb4_0900_bin NOT NULL,
    delay_seconds INT NOT NULL DEFAULT 0,
    deliver_after DATETIME(6) NOT NULL,
    payload_json JSON NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'SENT', 'FAILED')),
    retry_count INT NOT NULL DEFAULT 0,
    last_error VARCHAR(512),
    created_at DATETIME(6) NOT NULL,
    sent_at DATETIME(6),
    FOREIGN KEY (network_id) REFERENCES org_unit(id),
    FOREIGN KEY (parcel_id) REFERENCES parcel(id),
    KEY ix_outbox_poll (status, deliver_after, id),
    KEY ix_outbox_waybill (waybill_no, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE mq_consume_dedup (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    biz_key VARCHAR(160) NOT NULL,
    consumer_group VARCHAR(64) NOT NULL,
    topic VARCHAR(64) NOT NULL,
    waybill_no VARCHAR(64) COLLATE utf8mb4_0900_bin NOT NULL,
    consume_status VARCHAR(16) NOT NULL CHECK (consume_status IN ('PROCESSING', 'DONE', 'DLQ')),
    attempt_count INT NOT NULL DEFAULT 1,
    last_error VARCHAR(512),
    payload_json JSON NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    completed_at DATETIME(6),
    UNIQUE KEY uq_mq_dedup_biz_key (biz_key),
    KEY ix_mq_dedup_dlq (consume_status, updated_at, id),
    KEY ix_mq_dedup_waybill (waybill_no, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE notify_record (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    network_id BIGINT NOT NULL,
    parcel_id BIGINT NOT NULL,
    waybill_no VARCHAR(64) COLLATE utf8mb4_0900_bin NOT NULL,
    channel VARCHAR(32) NOT NULL CHECK (channel IN ('MOCK_SMS', 'MOCK_PUSH')),
    template_code VARCHAR(64) NOT NULL,
    recipient_target VARCHAR(64) NOT NULL,
    content VARCHAR(512) NOT NULL,
    source_event_key VARCHAR(160) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'SENT',
    created_at DATETIME(6) NOT NULL,
    FOREIGN KEY (network_id) REFERENCES org_unit(id),
    FOREIGN KEY (parcel_id) REFERENCES parcel(id),
    UNIQUE KEY uq_notify_source_event (source_event_key),
    KEY ix_notify_parcel (parcel_id, created_at, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
