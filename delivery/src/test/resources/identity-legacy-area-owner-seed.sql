INSERT INTO area_duty (area_id, worker_id, updated_at)
SELECT area.id, worker.id, '2026-11-24 08:00:00' FROM delivery_area area
JOIN org_unit network ON network.id = area.network_id
JOIN worker_profile worker ON worker.unit_id = network.id AND worker.worker_no = CASE
    WHEN network.code = 'OTHER-DEMO' THEN 'courier-wang'
    WHEN area.code = 'EAST' THEN 'courier-chen' ELSE 'courier-liu' END
WHERE (network.code = 'JIANGAN-DEMO' AND area.code IN ('EAST', 'WEST'))
   OR (network.code = 'OTHER-DEMO' AND area.code = 'EAST')
ON DUPLICATE KEY UPDATE area_id = area_duty.area_id;
