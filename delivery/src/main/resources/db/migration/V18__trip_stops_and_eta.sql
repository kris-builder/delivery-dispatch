CREATE TABLE trip_stop (
    trip_id BIGINT NOT NULL,
    route_version BIGINT NOT NULL,
    stop_no INT NOT NULL,
    display_name VARCHAR(128) NOT NULL,
    state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    confirmed_at DATETIME(6) NOT NULL,
    completed_at DATETIME(6),
    area_id BIGINT,
    multi_parcel BOOLEAN NOT NULL,
    segment_seconds INT,
    PRIMARY KEY (trip_id, route_version, stop_no),
    CONSTRAINT fk_trip_stop_trip FOREIGN KEY (trip_id) REFERENCES delivery_trip (id),
    CONSTRAINT ck_trip_stop_position CHECK (route_version > 0 AND stop_no > 0),
    CONSTRAINT ck_trip_stop_state CHECK (
        (state IN ('PENDING', 'SKIPPED') AND completed_at IS NULL AND segment_seconds IS NULL)
        OR (state = 'COMPLETED' AND completed_at IS NOT NULL AND (segment_seconds IS NULL OR segment_seconds > 0))
    ),
    KEY ix_trip_stop_history (completed_at, trip_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE trip_stop_item (
    trip_id BIGINT NOT NULL,
    route_version BIGINT NOT NULL,
    stop_no INT NOT NULL,
    parcel_id BIGINT NOT NULL,
    PRIMARY KEY (trip_id, route_version, parcel_id),
    CONSTRAINT fk_trip_stop_item_stop FOREIGN KEY (trip_id, route_version, stop_no)
        REFERENCES trip_stop (trip_id, route_version, stop_no),
    CONSTRAINT fk_trip_stop_item_parcel FOREIGN KEY (parcel_id) REFERENCES parcel (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE eta_estimate (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    trip_id BIGINT NOT NULL,
    route_version BIGINT NOT NULL,
    parcel_id BIGINT NOT NULL,
    calculated_at DATETIME(6) NOT NULL,
    remaining_stops INT NOT NULL,
    eta_from DATETIME(6),
    eta_until DATETIME(6),
    availability_status VARCHAR(16) NOT NULL,
    fallback_level VARCHAR(16) NOT NULL,
    basis_json JSON NOT NULL,
    superseded_at DATETIME(6),
    active_parcel_id BIGINT GENERATED ALWAYS AS (
        CASE WHEN superseded_at IS NULL THEN parcel_id ELSE NULL END
    ) STORED,
    CONSTRAINT uq_eta_estimate_active_parcel UNIQUE (active_parcel_id),
    CONSTRAINT fk_eta_estimate_stop_item FOREIGN KEY (trip_id, route_version, parcel_id)
        REFERENCES trip_stop_item (trip_id, route_version, parcel_id),
    CONSTRAINT ck_eta_remaining_stops CHECK (remaining_stops >= 0),
    CONSTRAINT ck_eta_estimate_availability CHECK (
        (availability_status = 'AVAILABLE' AND fallback_level IN ('NARROW', 'WIDE')
            AND eta_from IS NOT NULL AND eta_until IS NOT NULL AND eta_until >= eta_from)
        OR (availability_status = 'UNAVAILABLE' AND fallback_level = 'UNAVAILABLE'
            AND eta_from IS NULL AND eta_until IS NULL)
    ),
    KEY ix_eta_estimate_trip_current (trip_id, superseded_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
