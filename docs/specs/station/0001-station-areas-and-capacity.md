# 0001 片区责任与出勤管理

Status: delivered（V39 请假与当日替班模型已替代旧班次表，基线 V42）

## 范围与现行规则

- 网点与运力持有网点（`org_unit`）、下属驿站、配送片区（`delivery_area`）、地址规则（`area_rule`）、三段码规则（`area_grid_rule`，V29）、常规负责人（`area_duty`）、请假（`courier_leave`，V39）、当日替班（`area_substitute`，V39）与自取点（`pickup_point`）。
- **出勤规则（V39–V41 替代旧 `duty_shift`/`shift_member`）**：在职配送员默认在岗，仅登记请假（`ACTIVE`/`CANCELLED`，`start_date <= end_date`）。片区当天生效负责人 = **当日在岗替班人 → 在岗固定负责人 → 待分配**。
- 随后登记的请假**不回写存量**已分配未领件，由调度在「请假未领」中处理；请假后停止新领件，已有手持件仍可交回或完成投递。
- 旧精确班次接口（`/staff/shifts*`）与表已随 V41 删除；历史说明见 Git 与 `.archive/`。

## 现行接口

服务端从员工会话取得岗位、所属网点与操作人，写请求校验 CSRF；时间带 `+08:00`，日期 `YYYY-MM-DD`。

| 接口 | 说明 |
| --- | --- |
| `GET /api/v1/staff/areas`、`GET /api/v1/staff/workers` | 查询本网点有效片区、常规负责人及人员。 |
| `GET /api/v1/staff/shift-couriers` | 查询本网点可用于替班/改派的启用配送员。 |
| `GET/POST /api/v1/staff/courier-leaves`、`POST /api/v1/staff/courier-leaves/{leaveId}/cancel` | 查询、登记与撤销配送员请假。 |
| `GET/POST /api/v1/staff/area-substitutes` | 查询与设置某片区某业务日的替班人（`UQ(area_id, service_date)`，仅影响生效后新分配件）。 |
| `GET/POST /api/v1/staff/area-rules`、`GET/PATCH /api/v1/staff/area-rules/{id}` | 维护「街道 + 小区 → 片区」精确匹配规则（冲突返回 `409 AREA_RULE_CONFLICT`）。 |
| `GET/POST /api/v1/staff/area-grid-rules`、`GET/PATCH /api/v1/staff/area-grid-rules/{id}` | 维护三段码（可选品牌）匹配规则。 |
| `GET /api/v1/staff/pickup-points/nearest`、`GET /api/v1/staff/pickup-points/{pickupPointId}/fence-check` | Redis GEO 最近驿站与电子围栏校验（故障回源 Haversine）。 |

## 权限与验收要点

- 仅本网点调度可维护规则、请假、替班与下属驿站；外网点调度、本网点操作员与驿站员工越权请求均被拒绝。
- 请假不改变 `area_duty` 常规归属，仅影响当日在岗资格与新入库自动分配。
- 二期管理写入口（新增配送员、变更常规责任、维护片区与驿站）见 `tickets/backlog/station-0001/`。
