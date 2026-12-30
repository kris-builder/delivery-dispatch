-- B6 清理：清退草案发布链、精确班次与趟次的运行时依赖后删表。
-- 先迁移引用再删表（V39 出勤转换、V40 负责人/领取标识回填已完成），此处仅收缩已无运行时依赖的结构。
-- parcel_authorization 仅保留驿站职责（STATION_TRANSFER 等）；上门 HOME_PICKUP 已于 V40 收敛为 USED，历史行可读。

-- 1) 保留表上去除指向待删表的外键，历史列只读保留（不再作为现行分配/趟次依据）。
ALTER TABLE parcel_authorization
    DROP FOREIGN KEY fk_authorization_shift,
    DROP FOREIGN KEY fk_authorization_release;
ALTER TABLE delivery_attempt
    DROP FOREIGN KEY fk_delivery_attempt_trip_parcel;
-- delivery_attempt.trip_parcel_id 保留为可空历史引用（新尝试一律 NULL，按 event_id 保全尝试事实）。
-- parcel_authorization.shift_id / release_id 保留为可空历史引用（驿站职责不使用）。

-- 2) 草案及发布链（子→父）。
DROP TABLE IF EXISTS plan_release_item;
DROP TABLE IF EXISTS plan_adjustment;
DROP TABLE IF EXISTS plan_item;
DROP TABLE IF EXISTS plan_release;
DROP TABLE IF EXISTS delivery_plan;

-- 3) 精确班次与趟次（子→父）。
DROP TABLE IF EXISTS shift_member;
DROP TABLE IF EXISTS trip_parcel;
DROP TABLE IF EXISTS delivery_trip;
DROP TABLE IF EXISTS duty_shift;