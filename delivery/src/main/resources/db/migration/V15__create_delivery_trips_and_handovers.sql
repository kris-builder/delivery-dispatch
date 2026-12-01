ALTER TABLE parcel
    ADD COLUMN holder_worker_id BIGINT NULL AFTER holder_unit_id,
    ADD CONSTRAINT fk_parcel_holder_worker FOREIGN KEY (holder_worker_id) REFERENCES worker_profile (id),
    ADD KEY ix_parcel_holder_worker (holder_worker_id, stage, id);

CREATE TABLE delivery_trip (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    origin_unit_id BIGINT NOT NULL,
    worker_id BIGINT NOT NULL,
    shift_id BIGINT NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'OPEN',
    opened_at DATETIME(6) NOT NULL,
    closed_at DATETIME(6),
    route_version BIGINT NOT NULL DEFAULT 0,
    version BIGINT NOT NULL DEFAULT 0,
    active_worker_id BIGINT GENERATED ALWAYS AS (CASE WHEN status = 'OPEN' THEN worker_id ELSE NULL END) STORED,
    CONSTRAINT uq_delivery_trip_active_worker UNIQUE (active_worker_id),
    CONSTRAINT fk_delivery_trip_origin_unit FOREIGN KEY (origin_unit_id) REFERENCES org_unit (id),
    CONSTRAINT fk_delivery_trip_worker FOREIGN KEY (worker_id) REFERENCES worker_profile (id),
    CONSTRAINT fk_delivery_trip_shift FOREIGN KEY (shift_id) REFERENCES duty_shift (id),
    CONSTRAINT ck_delivery_trip_status CHECK (status IN ('OPEN', 'CLOSED')),
    KEY ix_delivery_trip_unit_worker (origin_unit_id, worker_id, status, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE trip_parcel (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    trip_id BIGINT NOT NULL,
    parcel_id BIGINT NOT NULL,
    received_event_id BIGINT NOT NULL,
    closed_event_id BIGINT,
    outcome VARCHAR(32),
    active_parcel_id BIGINT GENERATED ALWAYS AS (CASE WHEN closed_event_id IS NULL THEN parcel_id ELSE NULL END) STORED,
    CONSTRAINT uq_trip_parcel_received_event UNIQUE (received_event_id),
    CONSTRAINT uq_trip_parcel_active_parcel UNIQUE (active_parcel_id),
    CONSTRAINT fk_trip_parcel_trip FOREIGN KEY (trip_id) REFERENCES delivery_trip (id),
    CONSTRAINT fk_trip_parcel_parcel FOREIGN KEY (parcel_id) REFERENCES parcel (id),
    CONSTRAINT fk_trip_parcel_received_event FOREIGN KEY (received_event_id) REFERENCES parcel_event (id),
    CONSTRAINT fk_trip_parcel_closed_event FOREIGN KEY (closed_event_id) REFERENCES parcel_event (id),
    KEY ix_trip_parcel_trip_outcome (trip_id, outcome, parcel_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE custody_handover (
    event_id BIGINT NOT NULL PRIMARY KEY,
    from_kind VARCHAR(32) NOT NULL,
    from_unit_id BIGINT,
    from_worker_id BIGINT,
    from_point_id BIGINT,
    to_kind VARCHAR(32) NOT NULL,
    to_unit_id BIGINT,
    to_worker_id BIGINT,
    to_point_id BIGINT,
    condition_code VARCHAR(32),
    CONSTRAINT fk_custody_handover_event FOREIGN KEY (event_id) REFERENCES parcel_event (id),
    CONSTRAINT fk_custody_handover_from_unit FOREIGN KEY (from_unit_id) REFERENCES org_unit (id),
    CONSTRAINT fk_custody_handover_from_worker FOREIGN KEY (from_worker_id) REFERENCES worker_profile (id),
    CONSTRAINT fk_custody_handover_to_unit FOREIGN KEY (to_unit_id) REFERENCES org_unit (id),
    CONSTRAINT fk_custody_handover_to_worker FOREIGN KEY (to_worker_id) REFERENCES worker_profile (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
