-- Synthetic committed records used only to exercise the read-side HTTP contract.
INSERT INTO delivery_area (network_id, code, name)
SELECT id, 'AI-CONTRACT', '合成客服片区' FROM org_unit WHERE code = 'JIANGAN-DEMO';

INSERT INTO pickup_point (network_id, area_id, kind, name, address, business_phone)
SELECT network_id, id, 'PICKUP_STATION', '合成客服驿站', '合成敏感地址', '027-80001234'
FROM delivery_area WHERE code = 'AI-CONTRACT';

INSERT INTO parcel (network_id, waybill_no, recipient_phone, address, stage, holder_kind, holder_unit_id,
                    holder_point_id, created_at, updated_at)
SELECT pt.network_id, sample.waybill, '+8610000000101', '合成敏感地址', sample.stage, sample.holder,
       CASE WHEN sample.holder = 'NETWORK' THEN pt.network_id END,
       CASE WHEN sample.holder = 'PICKUP_STATION' THEN pt.id END,
       '2024-12-01 08:00:00', '2024-12-01 08:00:00'
FROM pickup_point pt CROSS JOIN (
    SELECT 'AI-HOME' AS waybill, 'DELIVERED' AS stage, 'RECIPIENT' AS holder
    UNION ALL SELECT 'AI-LOCKER', 'DELIVERED', 'RECIPIENT'
    UNION ALL SELECT 'AI-ARRIVED', 'AT_PICKUP_STATION', 'PICKUP_STATION'
    UNION ALL SELECT 'AI-READY', 'AT_PICKUP_STATION', 'PICKUP_STATION'
    UNION ALL SELECT 'AI-COLLECTED', 'DELIVERED', 'RECIPIENT'
    UNION ALL SELECT 'AI-PENDING', 'PENDING_STATION_RETURN', 'WORKER'
    UNION ALL SELECT 'AI-RETURNED', 'STATION_RETURNED', 'NETWORK'
    UNION ALL SELECT 'AI-ETA', 'OUT_FOR_DELIVERY', 'WORKER'
    UNION ALL SELECT 'AI-EMPTY', 'IN_STATION', 'NETWORK'
    UNION ALL SELECT 'AI-DAMAGE-OPEN', 'AT_PICKUP_STATION', 'PICKUP_STATION'
) sample WHERE pt.name = '合成客服驿站';

INSERT INTO delivery_agreement (parcel_id, method, pickup_point_id, home_address, confirmation_source, confirmed_at)
SELECT p.id, IF(p.waybill_no IN ('AI-ARRIVED','AI-READY','AI-COLLECTED'), 'PICKUP', 'HOME'),
       IF(p.waybill_no IN ('AI-ARRIVED','AI-READY','AI-COLLECTED'), pt.id, NULL),
       IF(p.waybill_no IN ('AI-ARRIVED','AI-READY','AI-COLLECTED'), NULL, p.address),
       'TEST', '2024-12-01 08:00:00'
FROM parcel p JOIN pickup_point pt ON pt.network_id = p.network_id AND pt.name = '合成客服驿站'
WHERE p.waybill_no IN ('AI-HOME','AI-LOCKER','AI-ARRIVED','AI-READY','AI-COLLECTED','AI-PENDING','AI-EMPTY');

INSERT INTO parcel_event (parcel_id, event_type, actor_employee_id, actor_unit_id, operation_receipt_id, occurred_at, details)
SELECT p.id, e.event_type, o.actor_id, p.network_id, o.id, e.occurred_at, JSON_OBJECT('address', p.address)
FROM parcel p JOIN operation_receipt o ON o.operation_key = 'identity01-fixture'
JOIN (
    SELECT 'AI-HOME' AS waybill, 'DELIVERED_TO_RECIPIENT' AS event_type, '2024-12-01 11:28:00' AS occurred_at
    UNION ALL SELECT 'AI-LOCKER', 'DELIVERED_TO_RECIPIENT', '2024-12-01 11:28:00'
    UNION ALL SELECT 'AI-ARRIVED', 'STATION_TRANSFER_RECEIVED', '2024-12-01 11:00:00'
    UNION ALL SELECT 'AI-READY', 'STATION_TRANSFER_RECEIVED', '2024-12-01 11:00:00'
    UNION ALL SELECT 'AI-READY', 'STATION_PICKUP_READY', '2024-12-01 11:10:00'
    UNION ALL SELECT 'AI-READY', 'HOME_DELIVERY_REQUESTED', '2024-12-01 11:15:00'
    UNION ALL SELECT 'AI-COLLECTED', 'STATION_PICKED_UP', '2024-12-01 11:30:00'
    UNION ALL SELECT 'AI-PENDING', 'COURIER_PICKED_UP', '2024-12-01 09:00:00'
    UNION ALL SELECT 'AI-PENDING', 'DELIVERY_FAILED', '2024-12-01 11:00:00'
    UNION ALL SELECT 'AI-RETURNED', 'DELIVERY_FAILED', '2024-12-01 11:00:00'
    UNION ALL SELECT 'AI-RETURNED', 'STATION_RETURN_RECEIVED', '2024-12-01 11:30:00'
    UNION ALL SELECT 'AI-ETA', 'COURIER_PICKED_UP', '2024-12-01 09:00:00'
    UNION ALL SELECT 'AI-EMPTY', 'INTERNAL_ONLY', '2024-12-01 08:00:00'
    UNION ALL SELECT 'AI-DAMAGE-OPEN', 'STATION_TRANSFER_RECEIVED', '2024-12-01 11:00:00'
) e ON p.waybill_no = e.waybill ORDER BY e.occurred_at, e.waybill;

INSERT INTO delivery_result (parcel_id, event_id, kind, actual_point_id, destination_snapshot,
                             pickup_reference, pickup_code, proof_url, completed_at)
SELECT p.id, e.id, IF(p.waybill_no = 'AI-LOCKER', 'LOCKER', e.event_type),
       IF(e.event_type LIKE 'STATION_PICK%', pt.id, NULL), p.address,
       'pickup-fixture-8975', '029417', 'https://objects.example.test/private-proof', e.occurred_at
FROM parcel p JOIN parcel_event e ON e.parcel_id = p.id
JOIN pickup_point pt ON pt.network_id = p.network_id AND pt.name = '合成客服驿站'
WHERE p.waybill_no IN ('AI-HOME','AI-LOCKER','AI-READY','AI-COLLECTED')
  AND e.event_type IN ('DELIVERED_TO_RECIPIENT','STATION_PICKUP_READY','STATION_PICKED_UP');

INSERT INTO parcel_exception (network_id, parcel_id, kind, discovered_phase, discovered_unit_id,
                              handling_unit_id, status, discovered_at)
SELECT network_id, id, 'DAMAGED', 'INBOUND', network_id, network_id, 'APPROVED_CONTINUE', '2024-12-01 08:30:00'
FROM parcel WHERE waybill_no = 'AI-READY'
UNION ALL
SELECT network_id, id, 'DAMAGED', 'INBOUND', network_id, network_id, 'OPEN', '2024-12-01 08:30:00'
FROM parcel WHERE waybill_no = 'AI-DAMAGE-OPEN'
UNION ALL
SELECT network_id, id, 'HOME_DELIVERY_REQUESTED', 'STATION_PICKUP', network_id, network_id, 'OPEN', '2024-12-01 11:15:00'
FROM parcel WHERE waybill_no = 'AI-READY';

INSERT INTO exception_action (exception_id, action_type, actor_id, acted_at, reason, details)
SELECT e.id, 'RECIPIENT_APPROVED_CONTINUE', o.actor_id, '2024-12-01 08:45:00', '合成备注',
       JSON_OBJECT('damageScope', 'OUTER_PACKAGING', 'evidenceRef', 'https://objects.example.test/private-proof')
FROM parcel_exception e JOIN parcel p ON p.id = e.parcel_id
JOIN operation_receipt o ON o.operation_key = 'identity01-fixture'
WHERE p.waybill_no = 'AI-READY' AND e.kind = 'DAMAGED';

INSERT INTO duty_shift (unit_id, service_date, code, starts_at, ends_at)
SELECT id, '2024-12-01', 'AI-CONTRACT', '2024-12-01 08:00:00', '2024-12-01 18:00:00'
FROM org_unit WHERE code = 'JIANGAN-DEMO';

INSERT INTO delivery_trip (origin_unit_id, worker_id, shift_id, opened_at, route_version)
SELECT s.unit_id, MIN(w.id), s.id, '2024-12-01 09:00:00', 1
FROM duty_shift s JOIN worker_profile w ON w.unit_id = s.unit_id AND w.kind = 'NETWORK_COURIER'
WHERE s.code = 'AI-CONTRACT' GROUP BY s.id, s.unit_id;

UPDATE parcel p JOIN duty_shift s ON s.unit_id = p.network_id AND s.code = 'AI-CONTRACT'
JOIN delivery_trip t ON t.shift_id = s.id
SET p.holder_worker_id = t.worker_id WHERE p.waybill_no IN ('AI-ETA','AI-PENDING');

INSERT INTO trip_parcel (trip_id, parcel_id, received_event_id)
SELECT t.id, p.id, e.id FROM parcel p JOIN parcel_event e ON e.parcel_id = p.id
JOIN delivery_trip t ON t.worker_id = p.holder_worker_id
JOIN duty_shift s ON s.id = t.shift_id AND s.code = 'AI-CONTRACT'
WHERE p.waybill_no IN ('AI-ETA','AI-PENDING') AND e.event_type = 'COURIER_PICKED_UP';

INSERT INTO delivery_attempt (parcel_id, agreement_id, trip_parcel_id, attempt_key, attempt_no,
                              attempted_at, result_code, reason_code, counts_as_attempt, event_id)
SELECT p.id, a.id, tp.id, 'ai-failed', 1, e.occurred_at, 'FAILED', 'RECIPIENT_UNREACHABLE', TRUE, e.id
FROM parcel p JOIN delivery_agreement a ON a.parcel_id = p.id
JOIN trip_parcel tp ON tp.parcel_id = p.id JOIN parcel_event e ON e.parcel_id = p.id
WHERE p.waybill_no = 'AI-PENDING' AND e.event_type = 'DELIVERY_FAILED';

INSERT INTO trip_stop (trip_id, route_version, stop_no, display_name, confirmed_at, multi_parcel)
SELECT t.id, t.route_version, 1, '合成停靠点', '2024-12-01 09:00:00', FALSE
FROM delivery_trip t JOIN duty_shift s ON s.id = t.shift_id AND s.code = 'AI-CONTRACT';

INSERT INTO trip_stop_item (trip_id, route_version, stop_no, parcel_id)
SELECT s.trip_id, s.route_version, s.stop_no, tp.parcel_id
FROM trip_stop s JOIN trip_parcel tp ON tp.trip_id = s.trip_id JOIN parcel p ON p.id = tp.parcel_id
WHERE p.waybill_no = 'AI-ETA';

INSERT INTO eta_estimate (trip_id, route_version, parcel_id, calculated_at, remaining_stops,
                          eta_from, eta_until, availability_status, fallback_level, basis_json)
SELECT s.trip_id, s.route_version, s.parcel_id, '2024-12-01 09:00:00', 1,
       '2024-12-01 11:00:00', '2024-12-01 12:00:00', 'AVAILABLE', 'WIDE', JSON_OBJECT()
FROM trip_stop_item s JOIN parcel p ON p.id = s.parcel_id WHERE p.waybill_no = 'AI-ETA';
