-- 历史精确班次种子：仅供 StationQueryTests 在 V2 历史库验证 V4 审计迁移与 V39 请假转换、V41 删表。
-- 最新库已无 duty_shift/shift_member，常规测试不加载本文件。
INSERT INTO duty_shift (id, unit_id, service_date, code, starts_at, ends_at) VALUES
    (401, 101, '2026-11-25', 'MORNING', '2026-11-25 00:00:00', '2026-11-25 04:00:00'),
    (402, 102, '2026-11-25', 'MORNING', '2026-11-25 00:00:00', '2026-11-25 04:00:00'),
    (404, 101, '2026-11-25', 'OVERLAP', '2026-11-25 00:00:00', '2026-11-25 02:00:00');

INSERT INTO shift_member (shift_id, worker_id, duty_status) VALUES
    (401, 301, 'ON_DUTY'), (401, 302, 'ON_DUTY'),
    (401, 305, 'ON_DUTY'), (401, 306, 'ON_DUTY'),
    (402, 303, 'ON_DUTY'), (402, 307, 'ON_DUTY'),
    (404, 302, 'ON_DUTY');