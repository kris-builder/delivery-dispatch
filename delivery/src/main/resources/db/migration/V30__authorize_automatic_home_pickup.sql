ALTER TABLE parcel_authorization
    DROP CHECK ck_authorization_source,
    ADD COLUMN auto_operation_id BIGINT NULL,
    ADD CONSTRAINT fk_authorization_auto_operation
        FOREIGN KEY (auto_operation_id) REFERENCES operation_receipt (id),
    ADD CONSTRAINT ck_authorization_source CHECK (
        (kind = 'HOME_PICKUP' AND shift_id IS NOT NULL AND valid_until IS NOT NULL
            AND (release_id IS NULL) <> (auto_operation_id IS NULL)
            AND target_unit_id IS NULL AND transfer_item_id IS NULL)
        OR (kind = 'STATION_TRANSFER' AND shift_id IS NULL AND release_id IS NULL
            AND auto_operation_id IS NULL AND target_unit_id IS NOT NULL AND transfer_item_id IS NOT NULL)
    );
