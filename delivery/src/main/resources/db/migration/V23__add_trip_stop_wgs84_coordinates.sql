ALTER TABLE trip_stop
    ADD COLUMN longitude DOUBLE NULL,
    ADD COLUMN latitude DOUBLE NULL,
    ADD CONSTRAINT ck_trip_stop_coordinates CHECK (
        (longitude IS NULL AND latitude IS NULL) OR
        (longitude IS NOT NULL AND latitude IS NOT NULL AND longitude BETWEEN -180 AND 180 AND latitude BETWEEN -90 AND 90)
    );
