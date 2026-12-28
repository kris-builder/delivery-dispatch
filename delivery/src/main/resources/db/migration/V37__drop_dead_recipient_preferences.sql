-- 体验精简 S12：收件人偏好仅保留「必须送货上门」（preference_home_only，有真实业务——拦截驿站分拨）。
-- 配送时间窗、允许放门口、联系偏好三项仅回显给收件人、无任何作业侧消费，属死数据，整体移除。
-- 历史迁移 V28 保持不变；本迁移为前向删除，回滚需重建列（演示数据为合成数据，可重新初始化）。
ALTER TABLE parcel DROP CHECK ck_parcel_preference_contact_mode;
ALTER TABLE parcel
    DROP COLUMN preference_time_window,
    DROP COLUMN preference_leave_at_door,
    DROP COLUMN preference_contact_mode;