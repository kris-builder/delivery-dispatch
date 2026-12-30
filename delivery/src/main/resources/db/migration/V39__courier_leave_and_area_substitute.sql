-- 片区与出勤精简（B1）：在职默认在岗，只登记请假与当日临时替班。
-- 新增请假（按人 + 日期段，可取消）与片区当日替班（一天一片区一个生效代班人）。
-- 旧班次请假按业务日转换为请假记录；duty_shift/shift_member 运行时依赖在 B2/B3 移除后于 B6 删表。

CREATE TABLE courier_leave (
    id BIGINT NOT NULL AUTO_INCREMENT,
    unit_id BIGINT NOT NULL,
    worker_id BIGINT NOT NULL,
    start_date DATE NOT NULL,
    end_date DATE NOT NULL,
    reason VARCHAR(200) NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    created_by BIGINT NULL,
    created_at DATETIME(6) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    CONSTRAINT fk_courier_leave_unit FOREIGN KEY (unit_id) REFERENCES org_unit (id),
    CONSTRAINT fk_courier_leave_worker FOREIGN KEY (worker_id) REFERENCES worker_profile (id),
    CONSTRAINT fk_courier_leave_actor FOREIGN KEY (created_by) REFERENCES employee_account (id),
    CONSTRAINT ck_courier_leave_status CHECK (status IN ('ACTIVE', 'CANCELLED')),
    CONSTRAINT ck_courier_leave_range CHECK (start_date <= end_date),
    KEY ix_courier_leave_worker_range (worker_id, status, start_date, end_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE area_substitute (
    id BIGINT NOT NULL AUTO_INCREMENT,
    unit_id BIGINT NOT NULL,
    area_id BIGINT NOT NULL,
    service_date DATE NOT NULL,
    worker_id BIGINT NOT NULL,
    created_by BIGINT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uq_area_substitute_day UNIQUE (area_id, service_date),
    CONSTRAINT fk_area_substitute_unit FOREIGN KEY (unit_id) REFERENCES org_unit (id),
    CONSTRAINT fk_area_substitute_area FOREIGN KEY (area_id) REFERENCES delivery_area (id),
    CONSTRAINT fk_area_substitute_worker FOREIGN KEY (worker_id) REFERENCES worker_profile (id),
    CONSTRAINT fk_area_substitute_actor FOREIGN KEY (created_by) REFERENCES employee_account (id),
    KEY ix_area_substitute_unit_day (unit_id, service_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 历史请假转换：旧 ON_LEAVE 班次成员按业务日转为单日请假（同人同日去重），保全 updated_by 可追溯信息。
-- 正式切换后请假只写 courier_leave（旧班次请假入口随 B1 运行时一并退役，不存在双写）。
INSERT INTO courier_leave (unit_id, worker_id, start_date, end_date, reason, status, created_by, created_at)
SELECT s.unit_id, m.worker_id, s.service_date, s.service_date,
       '历史班次请假转换', 'ACTIVE', MAX(m.updated_by), NOW(6)
FROM shift_member m
JOIN duty_shift s ON s.id = m.shift_id
WHERE m.duty_status = 'ON_LEAVE'
GROUP BY s.unit_id, m.worker_id, s.service_date;