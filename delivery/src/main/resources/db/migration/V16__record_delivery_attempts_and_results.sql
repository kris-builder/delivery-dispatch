CREATE TABLE delivery_attempt (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    parcel_id BIGINT NOT NULL,
    agreement_id BIGINT NOT NULL,
    trip_parcel_id BIGINT NOT NULL,
    attempt_key VARCHAR(64) NOT NULL,
    attempt_no INT NOT NULL,
    attempted_at DATETIME(6) NOT NULL,
    result_code VARCHAR(32) NOT NULL,
    reason_code VARCHAR(32),
    counts_as_attempt BOOLEAN NOT NULL,
    event_id BIGINT NOT NULL,
    CONSTRAINT uq_delivery_attempt_key UNIQUE (parcel_id, attempt_key),
    CONSTRAINT uq_delivery_attempt_event UNIQUE (event_id),
    CONSTRAINT fk_delivery_attempt_parcel FOREIGN KEY (parcel_id) REFERENCES parcel (id),
    CONSTRAINT fk_delivery_attempt_agreement FOREIGN KEY (agreement_id) REFERENCES delivery_agreement (id),
    CONSTRAINT fk_delivery_attempt_trip_parcel FOREIGN KEY (trip_parcel_id) REFERENCES trip_parcel (id),
    CONSTRAINT fk_delivery_attempt_event FOREIGN KEY (event_id) REFERENCES parcel_event (id),
    KEY ix_delivery_attempt_count (parcel_id, agreement_id, counts_as_attempt)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE delivery_result (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    parcel_id BIGINT NOT NULL,
    attempt_id BIGINT,
    event_id BIGINT NOT NULL,
    kind VARCHAR(32) NOT NULL,
    destination_snapshot VARCHAR(512),
    completed_at DATETIME(6) NOT NULL,
    CONSTRAINT uq_delivery_result_event UNIQUE (event_id),
    CONSTRAINT fk_delivery_result_parcel FOREIGN KEY (parcel_id) REFERENCES parcel (id),
    CONSTRAINT fk_delivery_result_attempt FOREIGN KEY (attempt_id) REFERENCES delivery_attempt (id),
    CONSTRAINT fk_delivery_result_event FOREIGN KEY (event_id) REFERENCES parcel_event (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
