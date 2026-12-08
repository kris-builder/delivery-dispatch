ALTER TABLE parcel
    ADD COLUMN recipient_name VARCHAR(64) NULL,
    ADD COLUMN preference_time_window VARCHAR(64) NULL,
    ADD COLUMN preference_leave_at_door BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN preference_contact_mode VARCHAR(32) COLLATE utf8mb4_0900_bin NULL,
    ADD CONSTRAINT ck_parcel_preference_contact_mode CHECK (
        preference_contact_mode IS NULL OR preference_contact_mode IN ('CALL_BEFORE', 'SMS_ONLY', 'DO_NOT_CALL')
    );

ALTER TABLE inbound_expected ADD COLUMN recipient_name VARCHAR(64) NULL;

ALTER TABLE delivery_result
    ADD COLUMN pickup_code VARCHAR(16) NULL,
    ADD COLUMN proof_url VARCHAR(255) NULL,
    ADD INDEX ix_delivery_result_pickup_code (actual_point_id, pickup_code);
