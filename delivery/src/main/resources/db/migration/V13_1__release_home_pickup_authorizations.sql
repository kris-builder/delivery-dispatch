ALTER TABLE plan_item
    ADD COLUMN agreement_id BIGINT,
    ADD COLUMN agreement_version BIGINT;

CREATE TABLE plan_release (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    plan_id BIGINT NOT NULL,
    release_no INT NOT NULL,
    plan_version BIGINT NOT NULL,
    published_by BIGINT NOT NULL,
    published_at DATETIME(6) NOT NULL,
    UNIQUE KEY uq_plan_release_no (plan_id, release_no),
    CONSTRAINT fk_release_plan FOREIGN KEY (plan_id) REFERENCES delivery_plan (id),
    CONSTRAINT fk_release_publisher FOREIGN KEY (published_by) REFERENCES employee_account (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE plan_release_item (
    release_id BIGINT NOT NULL,
    parcel_id BIGINT NOT NULL,
    worker_id BIGINT NOT NULL,
    authorized_event_id BIGINT NOT NULL,
    PRIMARY KEY (release_id, parcel_id),
    UNIQUE KEY uq_release_item_event (authorized_event_id),
    CONSTRAINT fk_release_item_release FOREIGN KEY (release_id) REFERENCES plan_release (id),
    CONSTRAINT fk_release_item_parcel FOREIGN KEY (parcel_id) REFERENCES parcel (id),
    CONSTRAINT fk_release_item_worker FOREIGN KEY (worker_id) REFERENCES worker_profile (id),
    CONSTRAINT fk_release_item_event FOREIGN KEY (authorized_event_id) REFERENCES parcel_event (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE parcel_authorization (
    parcel_id BIGINT NOT NULL PRIMARY KEY,
    kind VARCHAR(32) NOT NULL,
    status VARCHAR(32) NOT NULL,
    unit_id BIGINT NOT NULL,
    authorized_worker_id BIGINT NOT NULL,
    shift_id BIGINT NOT NULL,
    release_id BIGINT NOT NULL,
    valid_until DATETIME(6) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    KEY ix_authorization_worker (unit_id, authorized_worker_id, status, parcel_id),
    CONSTRAINT fk_authorization_parcel FOREIGN KEY (parcel_id) REFERENCES parcel (id),
    CONSTRAINT fk_authorization_unit FOREIGN KEY (unit_id) REFERENCES org_unit (id),
    CONSTRAINT fk_authorization_worker FOREIGN KEY (authorized_worker_id) REFERENCES worker_profile (id),
    CONSTRAINT fk_authorization_shift FOREIGN KEY (shift_id) REFERENCES duty_shift (id),
    CONSTRAINT fk_authorization_release FOREIGN KEY (release_id) REFERENCES plan_release (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
