ALTER TABLE delivery_area
    ADD COLUMN fulfillment_mode VARCHAR(32) NOT NULL DEFAULT 'DIRECT',
    ADD COLUMN contracted_point_id BIGINT NULL,
    ADD CONSTRAINT fk_area_contracted_point FOREIGN KEY (contracted_point_id) REFERENCES pickup_point(id),
    ADD CONSTRAINT ck_area_fulfillment_mode CHECK (
        (fulfillment_mode = 'DIRECT' AND contracted_point_id IS NULL)
        OR (fulfillment_mode = 'PICKUP_STATION' AND contracted_point_id IS NOT NULL)
    );
