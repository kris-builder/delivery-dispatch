UPDATE delivery_area SET fixed_worker_id = CASE id
    WHEN 201 THEN 301 WHEN 202 THEN 302 WHEN 204 THEN 303 END,
    fixed_owner_updated_at = '2026-11-24 08:00:00'
WHERE id IN (201,202,204);
