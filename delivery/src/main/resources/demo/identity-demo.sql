INSERT INTO org_unit (kind, code, name, timezone) VALUES
    ('NETWORK', 'JIANGAN-DEMO', '江岸网点（演示）', 'Asia/Shanghai'),
    ('NETWORK', 'OTHER-DEMO', '对照网点（演示）', 'Asia/Shanghai')
ON DUPLICATE KEY UPDATE code = org_unit.code;

INSERT INTO org_unit (kind, parent_id, code, name, timezone)
SELECT 'PICKUP_STATION', network.id, stations.code, stations.name, network.timezone
FROM org_unit network
CROSS JOIN (
    SELECT 'PICKUP-DEMO-A' AS code, '甲驿站（演示）' AS name
    UNION ALL SELECT 'PICKUP-DEMO-B', '乙驿站（演示）'
) stations
WHERE network.code = 'JIANGAN-DEMO'
ON DUPLICATE KEY UPDATE code = org_unit.code;

INSERT INTO delivery_area (network_id, code, name)
SELECT network.id, areas.code, areas.name FROM org_unit network
JOIN (
    SELECT 'JIANGAN-DEMO' AS network_code, 'EAST' AS code, '东片区' AS name
    UNION ALL SELECT 'JIANGAN-DEMO', 'WEST', '西片区'
    UNION ALL SELECT 'OTHER-DEMO', 'EAST', '对照网点东片区'
) areas ON areas.network_code = network.code
ORDER BY network.id, areas.code
ON DUPLICATE KEY UPDATE code = delivery_area.code;

INSERT INTO worker_profile (unit_id, worker_no, kind, display_name)
SELECT network.id, workers.worker_no, 'NETWORK_COURIER', workers.display_name FROM org_unit network
JOIN (
    SELECT 'JIANGAN-DEMO' AS network_code, 'courier-chen' AS worker_no, '陈立' AS display_name
    UNION ALL SELECT 'JIANGAN-DEMO', 'courier-liu', '刘洋'
    UNION ALL SELECT 'OTHER-DEMO', 'courier-wang', '王平'
) workers ON workers.network_code = network.code
ON DUPLICATE KEY UPDATE worker_no = worker_profile.worker_no;
