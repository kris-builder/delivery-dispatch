ALTER TABLE pickup_point
    ADD COLUMN longitude DOUBLE NULL,
    ADD COLUMN latitude DOUBLE NULL,
    ADD COLUMN fence_radius_meters INT NULL,
    ADD CONSTRAINT ck_pickup_point_longitude CHECK (longitude BETWEEN -180 AND 180),
    ADD CONSTRAINT ck_pickup_point_latitude CHECK (latitude BETWEEN -90 AND 90),
    ADD CONSTRAINT ck_pickup_point_fence_radius CHECK (fence_radius_meters > 0);
