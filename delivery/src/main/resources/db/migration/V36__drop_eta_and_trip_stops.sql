-- 按业务决策移除预计送达（ETA）与在途位置能力：
-- 删除停靠顺序、停靠明细与估时快照三张表，并移除 delivery_trip 上不再使用的 route_version 列。
-- 历史迁移 V18/V23 保持不变；本迁移为前向删除，回滚需重建表结构（演示数据为合成数据，可重新初始化）。
DROP TABLE IF EXISTS eta_estimate;
DROP TABLE IF EXISTS trip_stop_item;
DROP TABLE IF EXISTS trip_stop;
ALTER TABLE delivery_trip DROP COLUMN route_version;