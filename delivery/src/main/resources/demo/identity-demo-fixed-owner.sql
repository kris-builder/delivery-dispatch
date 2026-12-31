UPDATE delivery_area area
JOIN org_unit network ON network.id = area.network_id
JOIN employee worker ON worker.unit_id = network.id AND worker.employee_no = CASE
    WHEN network.code = 'OTHER-DEMO' THEN 'courier-wang'
    WHEN area.code = 'EAST' THEN 'courier-chen' ELSE 'courier-liu' END
SET area.fixed_employee_id = worker.id, area.fixed_owner_updated_at = '2026-11-24 08:00:00'
WHERE area.fixed_employee_id IS NULL
  AND ((network.code = 'JIANGAN-DEMO' AND area.code IN ('EAST', 'WEST'))
       OR (network.code = 'OTHER-DEMO' AND area.code = 'EAST'));
