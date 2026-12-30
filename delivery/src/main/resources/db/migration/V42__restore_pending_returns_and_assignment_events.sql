-- 旧版失败件仍由原配送员持有。只恢复可证实的本次领取，不生成交接、签收或派费。
CREATE TEMPORARY TABLE legacy_pending_return AS
SELECT p.id AS parcel_id, p.network_id, e.id AS failure_id, e.occurred_at, e.actor_employee_id,
       JSON_UNQUOTE(JSON_EXTRACT(e.details,'$.reasonCode')) AS reason_code
FROM parcel p
JOIN parcel_event pickup ON pickup.id=p.pickup_event_id AND pickup.parcel_id=p.id
                       AND pickup.event_type='COURIER_PICKED_UP'
JOIN parcel_event e ON e.id=(SELECT MAX(f.id) FROM parcel_event f
    WHERE f.parcel_id=p.id AND f.event_type='DELIVERY_FAILED' AND f.id>p.pickup_event_id)
WHERE p.stage='PENDING_STATION_RETURN' AND p.holder_kind='WORKER'
  AND p.holder_worker_id=p.assigned_worker_id
  AND NOT EXISTS (SELECT 1 FROM parcel_exception x WHERE x.parcel_id=p.id
                  AND x.kind='DELIVERY_PROBLEM' AND x.status='OPEN');

-- 覆盖范围或原因无法确认时，先报告不一致的历史数据，不能默认为普通回库。
CREATE TEMPORARY TABLE pending_return_guard (unmatched BIGINT NOT NULL CHECK (unmatched=0));
INSERT INTO pending_return_guard
SELECT COUNT(*) FROM parcel p LEFT JOIN legacy_pending_return r ON r.parcel_id=p.id
WHERE p.stage='PENDING_STATION_RETURN' AND (r.failure_id IS NULL OR r.reason_code IS NULL
    OR r.reason_code NOT IN ('RECIPIENT_UNREACHABLE','ACCESS_BLOCKED','RECIPIENT_REFUSED',
                             'WRONG_PHONE','WRONG_ADDRESS','RECIPIENT_REQUESTED_STATION'));
DROP TEMPORARY TABLE pending_return_guard;

INSERT INTO parcel_exception(network_id,parcel_id,kind,discovered_phase,discovered_unit_id,
                             handling_unit_id,status,discovered_at)
SELECT network_id,parcel_id,'DELIVERY_PROBLEM','OUT_FOR_DELIVERY',network_id,network_id,'OPEN',occurred_at
FROM legacy_pending_return;

INSERT INTO exception_action(exception_id,event_id,action_type,actor_id,acted_at,reason,details)
SELECT x.id,r.failure_id,'REPORTED',r.actor_employee_id,r.occurred_at,r.reason_code,JSON_OBJECT('reasonCode',r.reason_code)
FROM legacy_pending_return r JOIN parcel_exception x ON x.parcel_id=r.parcel_id
    AND x.kind='DELIVERY_PROBLEM' AND x.status='OPEN';

UPDATE parcel p JOIN legacy_pending_return r ON r.parcel_id=p.id
SET p.stage='OUT_FOR_DELIVERY',p.version=p.version+1;
DROP TEMPORARY TABLE legacy_pending_return;

-- V40/V41 将操作回执 ID 写到了指派事件列。按本票同一操作的真实事件修复。
UPDATE parcel p JOIN parcel_event e ON e.parcel_id=p.id AND e.operation_receipt_id=p.assigned_event_id
    AND e.event_type IN ('HOME_ASSIGNED','HOME_REASSIGNED','HOME_PICKUP_REASSIGNED')
SET p.assigned_event_id=e.id;

UPDATE parcel SET assigned_worker_id=NULL, assigned_event_id=NULL
WHERE stage='EXPECTED' AND holder_kind IS NULL AND assigned_worker_id IS NOT NULL;
