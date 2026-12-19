ALTER TABLE delivery_trip DROP CHECK ck_delivery_trip_status,
    ADD CONSTRAINT ck_delivery_trip_status CHECK (status IN ('OPEN', 'ROLLED_OVER', 'CLOSED'));
