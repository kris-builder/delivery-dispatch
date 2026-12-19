ALTER TABLE delivery_result
    ADD COLUMN sign_type VARCHAR(32) NOT NULL DEFAULT 'SELF',
    ADD CONSTRAINT ck_delivery_result_sign_type CHECK (sign_type IN ('SELF', 'FAMILY', 'GUARD'));
