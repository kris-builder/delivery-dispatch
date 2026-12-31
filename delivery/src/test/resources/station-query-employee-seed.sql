INSERT INTO org_unit (id, kind, parent_id, code, name, timezone, active) VALUES
    (102, 'NETWORK', NULL, 'OTHER-DEMO', '其他网点', 'Asia/Shanghai', TRUE),
    (103, 'PICKUP_STATION', 101, 'PICKUP-DEMO', '江岸驿站', 'Asia/Shanghai', TRUE),
    (104, 'NETWORK', NULL, 'INACTIVE-DEMO', '已停用网点', 'Asia/Shanghai', FALSE);

INSERT INTO delivery_area (id, network_id, code, name, active) VALUES
    (201, 101, 'EAST', '东片区', TRUE),
    (202, 101, 'WEST', '西片区', TRUE),
    (203, 101, 'OLD', '旧片区', FALSE),
    (204, 102, 'EAST', '外网点东片区', TRUE),
    (205, 102, 'NEW', '外网点新片区', TRUE);

-- Test public aliases (301 etc.) differ from the unified IDs used by physical FKs.
INSERT INTO employee (id, network_id, unit_id, role_code, employee_no, display_name, employment_active,
                      login_name, password_hash, login_status, must_change_password, session_version,
                      legacy_account_id, legacy_worker_id, legacy_worker_kind) VALUES
    (501,101,101,'NETWORK_DISPATCHER',NULL,NULL,NULL,'fixture-dispatcher','unused','ACTIVE',FALSE,0,501,NULL,NULL),
    (511,101,101,'NETWORK_COURIER','courier-chen','陈立',TRUE,'fixture-chen','unused','ACTIVE',FALSE,0,511,301,'NETWORK_COURIER'),
    (512,101,101,'NETWORK_COURIER','courier-liu','刘洋',TRUE,'fixture-liu','unused','ACTIVE',FALSE,0,512,302,'NETWORK_COURIER'),
    (517,101,101,'NETWORK_COURIER','courier-sun','孙兰',TRUE,'fixture-sun','unused','ACTIVE',FALSE,0,517,307,'NETWORK_COURIER'),
    (603,102,102,'NETWORK_COURIER','courier-wang','王平',TRUE,NULL,NULL,'NO_LOGIN',NULL,NULL,NULL,303,'NETWORK_COURIER'),
    (605,101,101,'NETWORK_COURIER','courier-zheng','郑宁',FALSE,NULL,NULL,'NO_LOGIN',NULL,NULL,NULL,305,'NETWORK_COURIER'),
    (606,101,101,'NETWORK_TRANSFER_DRIVER','driver-qian','钱明',TRUE,NULL,NULL,'NO_LOGIN',NULL,NULL,NULL,306,'TRANSFER_DRIVER');

UPDATE delivery_area SET fixed_employee_id = CASE id WHEN 201 THEN 511 WHEN 202 THEN 512 WHEN 204 THEN 603 END,
    fixed_owner_updated_at = '2026-11-24 08:00:00'
WHERE id IN (201,202,204);
