ALTER TABLE parcel
    ADD COLUMN preference_home_only BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE operation_receipt
    ADD COLUMN client_occurred_at DATETIME(6) NULL;
