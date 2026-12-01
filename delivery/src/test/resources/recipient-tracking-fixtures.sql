INSERT INTO parcel (network_id, waybill_no, recipient_phone, address, created_at, updated_at)
SELECT id, 'IDENTITY01-A', '+8610000000101', '合成敏感地址', '2026-12-01 00:00:00', '2026-12-01 00:00:00'
FROM org_unit WHERE code = 'JIANGAN-DEMO'
UNION ALL
SELECT id, 'IDENTITY01-B', '+8610000000102', NULL, '2026-12-01 00:00:00', '2026-12-01 00:00:00'
FROM org_unit WHERE code = 'JIANGAN-DEMO'
UNION ALL
SELECT id, 'IDENTITY01-EXPECTED', '+8610000000101', NULL, '2026-12-01 00:00:00', '2026-12-01 00:00:00'
FROM org_unit WHERE code = 'JIANGAN-DEMO'
UNION ALL
SELECT id, 'IDENTITY01-LOCAL', '10000000101', NULL, '2026-12-01 00:00:00', '2026-12-01 00:00:00'
FROM org_unit WHERE code = 'JIANGAN-DEMO';

INSERT INTO operation_receipt (actor_type, actor_id, command, operation_key, request_hash, result, committed_at)
SELECT 'EMPLOYEE', id, 'INBOUND_RECEIPT', 'identity01-fixture', UNHEX(SHA2('identity01-fixture', 256)), '{}',
       '2026-12-01 00:00:00'
FROM employee_account WHERE login_name = 'operator-xu';

INSERT INTO parcel_event (parcel_id, event_type, actor_employee_id, actor_unit_id, operation_receipt_id, occurred_at, details)
SELECT p.id, events.event_type, o.actor_id, p.network_id, o.id, events.occurred_at,
       JSON_OBJECT('employeeName', 'fixture internal name', 'address', p.address)
FROM parcel p
JOIN operation_receipt o ON o.operation_key = 'identity01-fixture'
JOIN (
    SELECT 'IDENTITY01-A' AS waybill_no, 'INBOUND_RECEIVED' AS event_type, '2026-11-30 23:59:59' AS occurred_at
    UNION ALL SELECT 'IDENTITY01-A', 'COURIER_PICKED_UP', '2026-12-01 00:00:00'
    UNION ALL SELECT 'IDENTITY01-A', 'DELIVERY_FAILED', '2026-12-01 00:01:00'
    UNION ALL SELECT 'IDENTITY01-A', 'STATION_RETURN_RECEIVED', '2026-12-01 00:02:00'
    UNION ALL SELECT 'IDENTITY01-A', 'INTERNAL_ONLY', '2026-12-01 02:00:00'
    UNION ALL SELECT 'IDENTITY01-B', 'INBOUND_RECEIVED', '2026-12-01 00:00:00'
    UNION ALL SELECT 'IDENTITY01-LOCAL', 'DELIVERED_TO_RECIPIENT', '2026-12-01 00:01:00'
) events ON events.waybill_no = p.waybill_no
ORDER BY events.occurred_at;
