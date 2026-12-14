ALTER TABLE delivery_area
    ADD CONSTRAINT uq_delivery_area_network_id UNIQUE (network_id, id);

CREATE TABLE area_grid_rule (
    id BIGINT NOT NULL AUTO_INCREMENT,
    network_id BIGINT NOT NULL,
    brand_code VARCHAR(32) COLLATE utf8mb4_0900_bin NULL,
    brand_key VARCHAR(32) COLLATE utf8mb4_0900_bin GENERATED ALWAYS AS (COALESCE(brand_code, '')) STORED,
    grid_code VARCHAR(32) COLLATE utf8mb4_0900_bin NOT NULL,
    area_id BIGINT NOT NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    updated_by BIGINT NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uq_area_grid_rule_code UNIQUE (network_id, grid_code, brand_key),
    CONSTRAINT ck_area_grid_rule_brand CHECK (brand_code IS NULL OR brand_code <> ''),
    CONSTRAINT fk_area_grid_rule_area FOREIGN KEY (network_id, area_id) REFERENCES delivery_area (network_id, id),
    CONSTRAINT fk_area_grid_rule_employee FOREIGN KEY (updated_by) REFERENCES employee_account (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
