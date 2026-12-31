# 0001 片区责任与出勤管理

Status: delivered（V39 请假与当日替班模型已替代旧班次表，基线 V42）

## 范围与现行规则

- 网点与运力持有网点（`org_unit`）、下属驿站、配送片区（`delivery_area`）、精确街道+小区/楼栋地址规则（`area_rule`）、常规负责人（`delivery_area.fixed_employee_id`，V46）、请假（`courier_leave`，V39）、当日替班（`area_substitute`，V39）与站点自取配置（并入 `org_unit`，V47）。
- **出勤规则（V39–V41 替代旧 `duty_shift`/`shift_member`）**：在职配送员默认在岗，仅登记请假（`ACTIVE`/`CANCELLED`，`start_date <= end_date`）。片区当天生效负责人 = **当日在岗替班人 → 在岗固定负责人 → 待分配**。
- 网点调度可修改一个启用片区的固定负责人（或为未配置的启用片区设置负责人）；只影响提交成功之后的新自动分配，不重写已分配未领和已实领/派送中的运单、所属、事件或既有替班。不能通过此入口新增/停用人员或片区。固定负责人允许当天请假，生效负责人仍按上述当日在岗优先级判定。
- 随后登记的请假**不回写存量**已分配未领件，由调度在「请假未领」中处理；请假后停止新领件，已有手持件仍可交回或完成投递。
- 旧精确班次接口（`/staff/shifts*`）与表已随 V41 删除；历史说明见 Git 与 `.archive/`；V29 三段码规则入口退役（ADR-051），不参与现行分配；V43 仅清理空退役规则表，历史记录非空时阻止升级（ADR-052）；GEO 最近驿站/电子围栏入口退役，V24 坐标与迁移历史不改。

## 现行接口

服务端从员工会话取得岗位、所属网点与操作人，写请求校验 CSRF；时间带 `+08:00`，日期 `YYYY-MM-DD`。

| 接口 | 说明 |
| --- | --- |
| `GET /api/v1/staff/areas`、`GET /api/v1/staff/workers` | 查询本网点有效片区、常规负责人及人员。 |
| `GET /api/v1/staff/shift-couriers` | 查询本网点启用且有关联 ACTIVE 配送员账号的配送员（含当天请假人员）。 |
| `GET /api/v1/staff/areas/{areaId}/fixed-owner` | 调度读取最新固定负责人（`{areaId, workerId, version}`；未配置时 workerId/version 为 null，ID 字符串，version 为更新时间版本令牌）。 |
| `POST /api/v1/staff/areas/{areaId}/fixed-owner` | 调度携带 CSRF、Idempotency-Key、`{workerId, expectedVersion}`；目标必须是本网点启用配送员且有 ACTIVE 配送员账号，片区启用。版本过期 409 FIXED_OWNER_VERSION_CONFLICT，同键异参 409 IDEMPOTENCY_KEY_REUSED；同键重试返回原结果。仅更新 delivery_area 中的 fixed_employee_id/fixed_owner_updated_at 并在事务提交后轮换片区缓存。 |
| `GET/POST /api/v1/staff/courier-leaves`、`POST /api/v1/staff/courier-leaves/{leaveId}/cancel` | 查询、登记与撤销配送员请假。 |
| `GET/POST /api/v1/staff/area-substitutes` | 查询与设置某片区某业务日的替班人（`UQ(area_id, service_date)`，仅影响生效后新分配件）。 |
| `GET/POST /api/v1/staff/area-rules`、`GET/PATCH /api/v1/staff/area-rules/{id}` | 维护「街道 + 小区/楼栋 → 片区」精确匹配规则（仅忽略空白，保留期、栋，不按品牌或单独街道推断）（冲突返回 `409 AREA_RULE_CONFLICT`）。 |

## 权限与验收要点

- 仅本网点调度可维护规则、固定负责人、请假、替班与下属驿站；外网点调度、本网点操作员与驿站员工越权请求均被拒绝。
- 请假不改变片区固定负责人常规归属，仅影响当日在岗资格与新入库自动分配。固定负责人变更按 operation_receipt → delivery_area 排他锁 → 目标 employee 共享核验锁，入库自动分配持同片区共享锁，替班设置也先持片区共享锁再锁配送员，保证提交前后的归属决策一致并避免锁序反转；不持有或修改运单行。
- 二期管理写入口（新增配送员、维护片区与驿站）见 `tickets/backlog/station-0001/`。

- V47 按旧真实 point.site_unit_id 映射入本站组织字段，保留旧数字自取点别名和实际快照。新的 v1 point 标识 `station:<id>` 与旧数字完全区分；内部关联与权限只以真实 station_id 及所属网点为准。站点实收、READY、核销是不同事实，不能根据标识推断物理保管。\n

- V49 固定负责人和其他运行时人员引用以 employee.id 为内部身份；v1 `workerId` 仍为独立旧别名，按本网点显式映射，历史同键操作重放和 JSON 保持原样。\n