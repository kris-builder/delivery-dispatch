CREATE TABLE pickup_point (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    network_id BIGINT NOT NULL,
    site_unit_id BIGINT,
    area_id BIGINT NOT NULL,
    kind VARCHAR(32) NOT NULL,
    name VARCHAR(128) NOT NULL,
    address VARCHAR(512) NOT NULL,
    business_phone VARCHAR(32),
    active BOOLEAN NOT NULL DEFAULT TRUE,
    CONSTRAINT fk_pickup_point_network FOREIGN KEY (network_id) REFERENCES org_unit (id),
    CONSTRAINT fk_pickup_point_site FOREIGN KEY (site_unit_id) REFERENCES org_unit (id),
    CONSTRAINT fk_pickup_point_area FOREIGN KEY (area_id) REFERENCES delivery_area (id),
    KEY ix_pickup_point_site (site_unit_id, network_id, kind, active, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

ALTER TABLE parcel
    ADD COLUMN holder_point_id BIGINT AFTER holder_worker_id,
    ADD CONSTRAINT fk_parcel_holder_point FOREIGN KEY (holder_point_id) REFERENCES pickup_point (id);

ALTER TABLE delivery_result
    ADD COLUMN actual_point_id BIGINT,
    ADD COLUMN point_name_snapshot VARCHAR(128),
    ADD COLUMN pickup_reference VARCHAR(128),
    ADD COLUMN supersedes_result_id BIGINT,
    ADD CONSTRAINT fk_delivery_result_point FOREIGN KEY (actual_point_id) REFERENCES pickup_point (id),
    ADD CONSTRAINT fk_delivery_result_supersedes FOREIGN KEY (supersedes_result_id) REFERENCES delivery_result (id);

CREATE TABLE transfer_batch (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    network_id BIGINT NOT NULL,
    target_unit_id BIGINT NOT NULL,
    driver_id BIGINT NOT NULL,
    batch_no VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    published_by BIGINT NOT NULL,
    published_at DATETIME(6) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_transfer_batch_number UNIQUE (network_id, batch_no),
    CONSTRAINT fk_transfer_batch_network FOREIGN KEY (network_id) REFERENCES org_unit (id),
    CONSTRAINT fk_transfer_batch_target FOREIGN KEY (target_unit_id) REFERENCES org_unit (id),
    CONSTRAINT fk_transfer_batch_driver FOREIGN KEY (driver_id) REFERENCES worker_profile (id),
    CONSTRAINT fk_transfer_batch_publisher FOREIGN KEY (published_by) REFERENCES employee_account (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE transfer_item (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    batch_id BIGINT NOT NULL,
    parcel_id BIGINT NOT NULL,
    sent_event_id BIGINT,
    received_event_id BIGINT,
    returned_event_id BIGINT,
    CONSTRAINT uq_transfer_item_parcel UNIQUE (batch_id, parcel_id),
    CONSTRAINT uq_transfer_item_identity UNIQUE (parcel_id, id),
    CONSTRAINT fk_transfer_item_batch FOREIGN KEY (batch_id) REFERENCES transfer_batch (id),
    CONSTRAINT fk_transfer_item_parcel FOREIGN KEY (parcel_id) REFERENCES parcel (id),
    CONSTRAINT fk_transfer_item_sent FOREIGN KEY (sent_event_id) REFERENCES parcel_event (id),
    CONSTRAINT fk_transfer_item_received FOREIGN KEY (received_event_id) REFERENCES parcel_event (id),
    CONSTRAINT fk_transfer_item_returned FOREIGN KEY (returned_event_id) REFERENCES parcel_event (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

ALTER TABLE parcel_authorization
    MODIFY COLUMN shift_id BIGINT NULL,
    MODIFY COLUMN release_id BIGINT NULL,
    MODIFY COLUMN valid_until DATETIME(6) NULL,
    ADD COLUMN target_unit_id BIGINT,
    ADD COLUMN transfer_item_id BIGINT,
    ADD CONSTRAINT fk_authorization_target FOREIGN KEY (target_unit_id) REFERENCES org_unit (id),
    ADD CONSTRAINT fk_authorization_transfer FOREIGN KEY (parcel_id, transfer_item_id)
        REFERENCES transfer_item (parcel_id, id),
    ADD CONSTRAINT ck_authorization_source CHECK (
        (kind = 'HOME_PICKUP' AND shift_id IS NOT NULL AND release_id IS NOT NULL AND valid_until IS NOT NULL
            AND target_unit_id IS NULL AND transfer_item_id IS NULL)
        OR (kind = 'STATION_TRANSFER' AND shift_id IS NULL AND release_id IS NULL
            AND target_unit_id IS NOT NULL AND transfer_item_id IS NOT NULL)
    );

CREATE TABLE parcel_exception (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    network_id BIGINT NOT NULL,
    parcel_id BIGINT,
    temp_no VARCHAR(64),
    inbound_batch_id BIGINT,
    transfer_batch_id BIGINT,
    kind VARCHAR(32) NOT NULL,
    discovered_phase VARCHAR(32) NOT NULL,
    discovered_unit_id BIGINT NOT NULL,
    last_handover_event_id BIGINT,
    responsible_unit_id BIGINT,
    responsible_worker_id BIGINT,
    handling_unit_id BIGINT NOT NULL,
    handler_id BIGINT,
    status VARCHAR(32) NOT NULL,
    discovered_at DATETIME(6) NOT NULL,
    due_at DATETIME(6),
    version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_parcel_exception_temp UNIQUE (network_id, temp_no),
    CONSTRAINT fk_parcel_exception_network FOREIGN KEY (network_id) REFERENCES org_unit (id),
    CONSTRAINT fk_parcel_exception_parcel FOREIGN KEY (parcel_id) REFERENCES parcel (id),
    CONSTRAINT fk_parcel_exception_inbound FOREIGN KEY (inbound_batch_id) REFERENCES inbound_batch (id),
    CONSTRAINT fk_parcel_exception_transfer FOREIGN KEY (transfer_batch_id) REFERENCES transfer_batch (id),
    CONSTRAINT fk_parcel_exception_discovered FOREIGN KEY (discovered_unit_id) REFERENCES org_unit (id),
    CONSTRAINT fk_parcel_exception_handover FOREIGN KEY (last_handover_event_id) REFERENCES custody_handover (event_id),
    CONSTRAINT fk_parcel_exception_responsible_unit FOREIGN KEY (responsible_unit_id) REFERENCES org_unit (id),
    CONSTRAINT fk_parcel_exception_responsible_worker FOREIGN KEY (responsible_worker_id) REFERENCES worker_profile (id),
    CONSTRAINT fk_parcel_exception_handling FOREIGN KEY (handling_unit_id) REFERENCES org_unit (id),
    CONSTRAINT fk_parcel_exception_handler FOREIGN KEY (handler_id) REFERENCES employee_account (id),
    KEY ix_parcel_exception_work (handling_unit_id, status, due_at, id),
    KEY ix_parcel_exception_due (status, due_at, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE transfer_check (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    batch_id BIGINT NOT NULL,
    item_id BIGINT,
    parcel_id BIGINT,
    observed_waybill_no VARCHAR(64) COLLATE utf8mb4_0900_bin,
    difference_type VARCHAR(32) NOT NULL,
    exception_id BIGINT NOT NULL,
    operation_receipt_id BIGINT NOT NULL,
    checked_by BIGINT NOT NULL,
    driver_confirmed_at DATETIME(6),
    checked_at DATETIME(6) NOT NULL,
    CONSTRAINT uq_transfer_check_exception UNIQUE (exception_id),
    CONSTRAINT uq_transfer_check_item UNIQUE (operation_receipt_id, item_id),
    CONSTRAINT fk_transfer_check_batch FOREIGN KEY (batch_id) REFERENCES transfer_batch (id),
    CONSTRAINT fk_transfer_check_item FOREIGN KEY (item_id) REFERENCES transfer_item (id),
    CONSTRAINT fk_transfer_check_parcel FOREIGN KEY (parcel_id) REFERENCES parcel (id),
    CONSTRAINT fk_transfer_check_exception FOREIGN KEY (exception_id) REFERENCES parcel_exception (id),
    CONSTRAINT fk_transfer_check_operation FOREIGN KEY (operation_receipt_id) REFERENCES operation_receipt (id),
    CONSTRAINT fk_transfer_check_actor FOREIGN KEY (checked_by) REFERENCES employee_account (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE exception_action (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    exception_id BIGINT NOT NULL,
    event_id BIGINT,
    action_type VARCHAR(32) NOT NULL,
    actor_id BIGINT,
    acted_at DATETIME(6) NOT NULL,
    reason VARCHAR(500) NOT NULL,
    details JSON NOT NULL,
    CONSTRAINT fk_exception_action_case FOREIGN KEY (exception_id) REFERENCES parcel_exception (id),
    CONSTRAINT fk_exception_action_event FOREIGN KEY (event_id) REFERENCES parcel_event (id),
    CONSTRAINT fk_exception_action_actor FOREIGN KEY (actor_id) REFERENCES employee_account (id),
    KEY ix_exception_action_timeline (exception_id, acted_at, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
