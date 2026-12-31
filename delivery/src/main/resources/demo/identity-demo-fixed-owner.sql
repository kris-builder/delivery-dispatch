UPDATE delivery_area area
JOIN org_unit network ON network.id = area.network_id
JOIN worker_profile worker ON worker.unit_id = network.id AND worker.worker_no = CASE
    WHEN network.code = 'OTHER-DEMO' THEN 'courier-wang'
    WHEN area.code = 'EAST' THEN 'courier-chen' ELSE 'courier-liu' END
SET area.fixed_worker_id = worker.id, area.fixed_owner_updated_at = '2026-11-24 08:00:00'
WHERE area.fixed_worker_id IS NULL
  AND ((network.code = 'JIANGAN-DEMO' AND area.code IN ('EAST', 'WEST'))
       OR (network.code = 'OTHER-DEMO' AND area.code = 'EAST'));
