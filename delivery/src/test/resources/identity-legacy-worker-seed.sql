-- Synthetic pre-V49 worker profiles from the original identity demo seed.
-- Historical migration fixtures only; current demo writes employee exclusively.
INSERT INTO worker_profile (unit_id, worker_no, kind, display_name)
SELECT network.id, workers.worker_no, 'NETWORK_COURIER', workers.display_name FROM org_unit network
JOIN (
    SELECT 'JIANGAN-DEMO' AS network_code, 'courier-chen' AS worker_no, '陈立' AS display_name
    UNION ALL SELECT 'JIANGAN-DEMO', 'courier-liu', '刘洋'
    UNION ALL SELECT 'OTHER-DEMO', 'courier-wang', '王平'
) workers ON workers.network_code = network.code
ON DUPLICATE KEY UPDATE worker_no = worker_profile.worker_no;
