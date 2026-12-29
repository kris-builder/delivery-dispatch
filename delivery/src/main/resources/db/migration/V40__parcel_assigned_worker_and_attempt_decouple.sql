-- 分配与去趟次（B2/B3）：包裹直接记现任负责人，本次领取/指派复用事件 ID，不再依赖趟次表。
-- 先增列与回填、收缩非空约束；trip_parcel/delivery_trip 等运行时清退后于 B6 删表。

ALTER TABLE parcel
    ADD COLUMN assigned_worker_id BIGINT NULL,
    ADD COLUMN assigned_event_id BIGINT NULL,
    ADD COLUMN pickup_event_id BIGINT NULL,
    ADD CONSTRAINT fk_parcel_assigned_worker FOREIGN KEY (assigned_worker_id) REFERENCES worker_profile (id),
    ADD KEY ix_parcel_assigned (network_id, assigned_worker_id, stage);
-- 手持人索引 ix_parcel_holder_worker(holder_worker_id, stage, id) 已由 V15 建立，复用不重建。

-- 历史回填：旧上门领件授权 ACTIVE 的负责人 → 现任负责人（去日期锁，保留负责人）。
UPDATE parcel p
JOIN parcel_authorization a ON a.parcel_id = p.id AND a.kind = 'HOME_PICKUP' AND a.status = 'ACTIVE'
SET p.assigned_worker_id = a.authorized_worker_id
WHERE p.assigned_worker_id IS NULL AND a.authorized_worker_id IS NOT NULL;

-- 历史回填：旧已实领手持件保留实际手持人为现任负责人。
UPDATE parcel
SET assigned_worker_id = holder_worker_id
WHERE holder_kind = 'WORKER' AND holder_worker_id IS NOT NULL AND assigned_worker_id IS NULL;

-- 历史回填：未关闭的旧领件明细的领件事件 → 本次领取标识（复用事件 ID，不造新表）。
UPDATE parcel p
JOIN trip_parcel tp ON tp.active_parcel_id = p.id AND tp.closed_event_id IS NULL
SET p.pickup_event_id = tp.received_event_id
WHERE p.holder_kind = 'WORKER';

-- 派送尝试不再强依赖趟次明细；历史尝试按 event_id 保全，新尝试直接关联领取/派送事件。
ALTER TABLE delivery_attempt MODIFY trip_parcel_id BIGINT NULL;

-- 上门分配单一真相源切换到 parcel.assigned_worker_id：历史 ACTIVE 上门授权收敛为 USED（已消费），
-- 保留行与历史事件可读，不再作为现行分配依据。驿站 STATION_TRANSFER 授权不受影响。
UPDATE parcel_authorization SET status = 'USED', version = version + 1
WHERE kind = 'HOME_PICKUP' AND status = 'ACTIVE';