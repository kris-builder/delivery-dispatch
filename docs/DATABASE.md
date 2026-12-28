# 数据库设计

本页定义表结构、实体关系和并发约束。业务流程见[项目手册](PROJECT.md)，写入归属见[模块设计](MODULES.md)，实际 DDL 随对应 Spec 以 Flyway 迁移交付。

以运单 `000726050018` 为例。上游清单有该票时只能得知「应到」。扫码后才有「实收」。计划发布给陈立后，陈立获得领件授权，包裹仍在网点。陈立实际扫码领走后，保管才转给陈立。失败返站时，网点再次实际收回才恢复本站库存。数据库分别保存这些事实，并能按同一个运单号追溯。

## 快速定位目录

- 字段约定：L20–L29
- ER 图：L30–L102
- 表结构：L103–L192
- 网点、运力、账号：L111–L126
- 包裹、入站和作业计件：L127–L141
- 计划、现行授权、趟次与交接：L142–L158
- 分拨及实际投递：L159–L168
- 异常、证据、在途及通知：L169–L183
- Redis、RocketMQ 与规划演进（V20+）：L184–L192
- 落库与验收要点：L193–L207

## 字段约定

| 项目 | 约定 |
| --- | --- |
| 主键及版本 | `id` 为 `BIGINT` 自增主键，`*_id` 与被引用主键类型一致。`version` 为 `BIGINT NOT NULL DEFAULT 0`，业务更新时加一。表内另注明复合主键。 |
| 必填与引用 | 表中字段默认 `NOT NULL`，`?` 表示可空。`FK → 表名` 默认引用该表主键。`UQ` 是唯一键，`IX` 是普通索引。外键默认限制删除，已有业务引用时通过状态停用或作废。 |
| 编码及时间 | InnoDB、`utf8mb4`。`waybill_no VARCHAR(64)` 按字符串精确匹配，保留前导零。业务代码使用 `VARCHAR`，命名和允许值由对应 Spec 的迁移明确。`*_at`、`*_from`、`*_until` 为北京时间的 `DATETIME(6)`，业务日期以北京时间划分并存为 `DATE`。 |
| 金额、坐标及凭证 | 金额用 `DECIMAL(12,2)`，币种 `CHAR(3)`，计数用 `INT`。经纬度 `DECIMAL(10,7)` 并记录坐标系。照片只在库里保存受控对象引用及元数据。 |
| 数据边界 | MySQL 保存可追溯的业务状态、不可变账务流水与事务发件箱。Stage 5 起用 Redis 保存趟次最近有效点位、GEO 电子围栏与分布式锁。账号会话、地图路段及估时各有生命周期。 [MySQL CHECK 约束](https://dev.mysql.com/doc/refman/8.4/en/create-table-check-constraints.html) |

## ER 图

### 组织、账号与入站

```mermaid
erDiagram
    ORG_UNIT o|--o{ ORG_UNIT : "下属驿站"
    ORG_UNIT ||--o{ EMPLOYEE_ACCOUNT : "员工归属"
    ORG_UNIT ||--o{ WORKER_PROFILE : "运力归属"
    WORKER_PROFILE o|--o| EMPLOYEE_ACCOUNT : "档案绑定"
    ORG_UNIT ||--o{ DELIVERY_AREA : "配送片区"
    DELIVERY_AREA ||--o{ AREA_RULE : "地址规则"
    DELIVERY_AREA ||--o| AREA_DUTY : "常规负责"
    WORKER_PROFILE ||--o{ AREA_DUTY : "负责片区"
    ORG_UNIT ||--o{ PICKUP_POINT : "管理点位"
    ORG_UNIT ||--o{ DUTY_SHIFT : "班次"
    DUTY_SHIFT ||--o{ SHIFT_MEMBER : "在岗名册"
    WORKER_PROFILE ||--o{ SHIFT_MEMBER : "参加班次"
    ORG_UNIT ||--o{ INBOUND_BATCH : "收货批次"
    ORG_UNIT ||--o{ PARCEL : "登记运单"
    INBOUND_BATCH ||--o{ INBOUND_EXPECTED : "应到"
    PARCEL ||--o{ INBOUND_EXPECTED : "入站预报"
    INBOUND_BATCH ||--o{ INBOUND_RECEIPT : "实收"
    PARCEL ||--o{ INBOUND_RECEIPT : "实收历史"
    INBOUND_RECEIPT ||--o| SORT_CREDIT : "分拣计件"
```

### 授权、分拨与实际交接

```mermaid
erDiagram
    INBOUND_BATCH ||--o{ DELIVERY_PLAN : "计划来源"
    DELIVERY_PLAN ||--o{ PLAN_ITEM : "草案条目"
    DELIVERY_PLAN ||--o{ PLAN_ADJUSTMENT : "草案调整"
    DELIVERY_PLAN ||--o{ PLAN_RELEASE : "发布批次"
    PLAN_RELEASE ||--o{ PLAN_RELEASE_ITEM : "确认范围"
    PARCEL ||--o{ PLAN_ITEM : "候领包裹"
    PARCEL ||--o| PARCEL_AUTHORIZATION : "当前授权"
    PARCEL ||--o{ DELIVERY_AGREEMENT : "约定版本"
    PARCEL ||--o{ PARCEL_EVENT : "履约历史"
    PARCEL_EVENT ||--o| CUSTODY_HANDOVER : "实物交接"
    DELIVERY_TRIP ||--o{ TRIP_PARCEL : "实际领件"
    PARCEL ||--o{ TRIP_PARCEL : "按趟记录"
    PARCEL ||--o{ COURIER_TRANSFER : "配送员转交"
    TRANSFER_BATCH ||--o{ TRANSFER_ITEM : "应收条目"
    PARCEL ||--o{ TRANSFER_ITEM : "分拨包裹"
    TRANSFER_BATCH ||--o{ TRANSFER_CHECK : "验收差异"
    PARCEL ||--o{ DELIVERY_ATTEMPT : "实际投递尝试"
    PARCEL ||--o{ DELIVERY_RESULT : "实际投递或领取"
```

### 异常、在途与收件人查询

```mermaid
erDiagram
    PARCEL o|--o{ PARCEL_EXCEPTION : "异常可先无单号"
    PARCEL_EXCEPTION ||--o{ EXCEPTION_ACTION : "跟进与更正"
    PARCEL_EXCEPTION ||--o{ COMPENSATION_CLAIM : "赔付申请"
    PARCEL_EVENT o|--o{ EVIDENCE_FILE : "事件凭证"
    PARCEL_EXCEPTION o|--o{ EVIDENCE_FILE : "异常凭证"
    DELIVERY_TRIP ||--o{ TRIP_STOP : "停靠版本"
    TRIP_STOP ||--o{ TRIP_STOP_ITEM : "同站运单"
    PARCEL ||--o{ TRIP_STOP_ITEM : "停靠关联"
    TRIP_STOP_ITEM ||--o{ ETA_ESTIMATE : "动态估时"
    RECIPIENT_ACCOUNT ||--o{ RECIPIENT_FOLLOW : "关注"
    PARCEL ||--o{ RECIPIENT_FOLLOW : "目标运单"
    RECIPIENT_ACCOUNT ||--o{ RECIPIENT_NOTICE : "提醒"
    PARCEL ||--o{ RECIPIENT_NOTICE : "对应包裹"
    RECIPIENT_NOTICE ||--o{ NOTICE_DELIVERY : "模拟发送记录"
```

图中的主体关系区分业务对象。身份、事件、版本与其他关联字段以以下表结构为准。

## 表结构

简写 `代码` 为 `VARCHAR(32)`，`说明` 为 `VARCHAR(512)`，`名称` 为 `VARCHAR(128)`。表中 `版本` 使用前述 `version` 约定。每行列出该表的业务字段及关键约束。

通用外键命名如下。`network_id`、`*_unit_id`、`unit_id`、`station_id` 指向 `org_unit`。`*_worker_id`、`worker_id`、`driver_id`、`assignee_id` 指向 `worker_profile`。`*_area_id`、`area_id` 指向 `delivery_area`。`*_event_id`、`event_id` 指向 `parcel_event`。`*_by`、`employee_id`、`actor_employee_id`、`approved_by`、`handler_id`、`applicant_id` 指向 `employee_account`。`actor_id` 在异常跟进中指员工，在操作回执中按 `actor_type` 解读。证据中的 `object_key` 指向受控文件存储。

同网点、同驿站和角色一致性涉及多表，业务写入在事务内校验。可在单行判断的必填组合和时间区间使用 `CHECK`。历史引用使用相同实体标识，账号停用后仍可追溯。下表兼顾当前目标设计与已落地现状，**`V1–V17_1` 已落地结构和约束以 Flyway 脚本为准**（例如 `parcel_authorization` 在 MVP 阶段暂仅含直派非空字段、`delivery_result` 暂不含自取点与作废列、`inbound_batch` 实际含 `source_fingerprint` 等导入字段）。审计或历史角色数据的兼容及约束收紧须在独立任务查证后通过向前迁移处理。

### 网点、运力、账号

| 表 · 写入模块 | 字段 | 关系和约束 |
| --- | --- | --- |
| `org_unit` · station | `id`, `kind 代码`, `parent_id?`, `code 代码`, `name 名称`, `timezone VARCHAR(64)`, `business_phone? VARCHAR(32)`, `active BOOLEAN` | `parent_id` 自关联。派件网点无上级，下属驿站必须挂派件网点。`UQ(code)`。 |
| `delivery_area` · station | `id`, `network_id`, `code 代码`, `name 名称`, `active BOOLEAN` | `network_id → org_unit` 必须是网点。`UQ(network_id, code)`。驿站和外部点位用已有片区数据。 |
| `area_rule` · station | `id`, `network_id`, `street 名称`, `community 名称`, `area_id`, `active BOOLEAN`, `updated_by` | `area_id → delivery_area`，与网点一致。`UQ(network_id, street, community)`。更正修改现有规则，原包裹片区由履约更正。 |
| `worker_profile` · station | `id`, `unit_id`, `worker_no 代码`, `kind 代码`, `display_name 名称`, `business_phone? VARCHAR(32)`, `active BOOLEAN` | `unit_id → org_unit`。网点配送员和网点转运司机使用本网点档案。`UQ(unit_id, worker_no)`。 |
| `area_duty` · station | `area_id`, `worker_id`, `updated_by`, `updated_at` | `PK(area_id)`，`worker_id → worker_profile`，限定本网点配送员。一次性临时换人写计划。 |
| `duty_shift` · station | `id`, `unit_id`, `service_date DATE`, `code 代码`, `starts_at`, `ends_at` | `UQ(unit_id, service_date, code)`。`starts_at < ends_at`。 |
| `shift_member` · station | `shift_id`, `worker_id`, `duty_status 代码`, `reason? 说明`, `updated_by`, `version` | `PK(shift_id, worker_id)`，网点班次和网点配送员属于同一网点。在岗或请假在此查询。 |
| `pickup_point` · station | `id`, `network_id`, `site_unit_id?`, `area_id`, `kind 代码`, `name 名称`, `address 说明`, `business_phone? VARCHAR(32)`, `active BOOLEAN`, `longitude? DOUBLE`, `latitude? DOUBLE`, `fence_radius_meters? INT` | **V19/V24 已落地**：`site_unit_id → org_unit` 用于本组织自取点。`area_id → delivery_area` 且同网点。`IX(site_unit_id, network_id, kind, active, id)`。V24 增补经纬度范围与正围栏半径 `CHECK` 约束。 |
| `employee_account` · identity | `id`, `unit_id`, `worker_id?`, `login_name VARCHAR(64)`, `password_hash VARCHAR(100)`, `role_code 代码`, `status 代码`, `must_change_password BOOLEAN`, `session_version BIGINT` | `UQ(login_name)`、`UQ(worker_id)`。网点配送员和司机按岗位绑定同网点相应档案。站长绑定所属驿站。账号状态与历史操作分开。 |
| `recipient_account` · identity | `id`, `normalized_phone VARCHAR(20)`, `status 代码`, `verified_at?` | `UQ(normalized_phone)`。与员工账号、单位及岗位独立。 |
| `recipient_login_challenge` · identity | `phone_key CHAR(64)`, `recipient_id?`, `challenge_id CHAR(36)`, `code_hash VARCHAR(100)`, `issued_at`, `expires_at`, `attempts INT`, `consumed_at?` | **V17 已落地**：`PK(phone_key)`（SHA-256 手机号键，支持未注册手机号同态防枚举限流）、`UQ(challenge_id)`、`IX(expires_at)`。1 分钟重发冷却、5 分钟有效、最多 5 次错误尝试、一次消费。 |

### 包裹、入站和作业计件

| 表 · 写入模块 | 字段 | 关系和约束 |
| --- | --- | --- |
| `parcel` · fulfillment | `id`, `network_id`, `waybill_no`, `brand_code? VARCHAR(32)`, `grid_code? VARCHAR(32)`, `recipient_name? VARCHAR(64)`, `recipient_phone? VARCHAR(20)`, `street? 名称`, `community? 名称`, `address? 说明`, `address_area_id?`, `address_area_name? 名称`, `pending_area_reason? 代码`, `preference_home_only BOOLEAN`, `preference_time_window? VARCHAR(64)`, `preference_leave_at_door BOOLEAN`, `preference_contact_mode? VARCHAR(32)`, `stage 代码`, `holder_kind? 代码`, `holder_unit_id?`, `holder_worker_id?`, `holder_point_id?`, `version`, `created_at`, `updated_at` | `UQ(network_id, waybill_no)`（`utf8mb4_0900_bin`）。`IX(recipient_phone, id)`、`IX(holder_unit_id, stage, id)`、`IX(holder_worker_id, stage, id)`。保管字段按类型互斥，未实收可无实物持有人。`address_area_id` 是收件地址片区（`holder_point_id` 随 V19 落地，`brand_code`/`grid_code` 随 V20 落地，`preference_home_only` 随 V22 落地，`recipient_name` 与结构化偏好随 V28 落地并带 `ck_parcel_preference_contact_mode` 校验）。 |
| `inbound_batch` · fulfillment | `id`, `network_id`, `source_system 代码`, `source_batch_no VARCHAR(64)`, `source_fingerprint BINARY(32)`, `imported_by`, `imported_at`, `reconciled_at?`, `reconciled_by?`, `version` | `UQ(network_id, source_system, source_batch_no)`。V6 已落地导入指纹与导入人；`reconciled_*` 为后续对账阶段字段。 |
| `inbound_expected` · fulfillment | `batch_id`, `parcel_id`, `recipient_name? VARCHAR(64)`, `recipient_phone?`, `street?`, `community?`, `address?`, `source_line_no? VARCHAR(64)`, `imported_at` | `PK(batch_id, parcel_id)`。关联同网点包裹。导入应到仅建立预报；实收从入站记录统计（`recipient_name` 随 V28 落地）。 |
| `inbound_receipt` · fulfillment | `id`, `batch_id`, `parcel_id`, `scan_event_id`, `received_by`, `received_at`, `matched_area_id?`, `void_event_id?`, `voided_at?`, `active_parcel_id?` | `scan_event_id → parcel_event`。生成列 `active_parcel_id` 仅在未作废时为 `parcel_id`，`UQ(active_parcel_id)`。保留原片区、原扫码和作废证据。 |
| `inbound_quarantine` · fulfillment | `id`, `batch_id`, `parcel_id?`, `receipt_id?`, `waybill_no?`, `temporary_no?`, `kind VARCHAR(24)`, `status VARCHAR(24)`, `note VARCHAR(500)`, `evidence_ref?`, `reported_by`, `reported_at`, `operation_receipt_id`, `active_parcel_id?` | **V10 已落地**：异常/无单号入站隔离表。生成列 `active_parcel_id` 仅在 `UPSTREAM_REVIEW` 时取 `parcel_id`，`UQ(active_parcel_id)`、`UQ(temporary_no)`、`UQ(operation_receipt_id)`。 |
| `inbound_quarantine_review` · fulfillment | `quarantine_id`, `operation_receipt_id`, `status VARCHAR(24)`, `parcel_id?`, `receipt_id?`, `target_batch_id?`, `waybill_no?`, `evidence VARCHAR(500)`, `verified_at`, `reviewed_at`, `reviewed_by` | **V12 已落地**：`PK(quarantine_id)`、`UQ(operation_receipt_id)`。记录上游复核结论、补录运单与入站释放归属。 |
| `sort_credit` · fulfillment | `receipt_id`, `unit_id`, `employee_id`, `source_event_id`, `credited_at`, `void_event_id?` | `PK(receipt_id)`。网点有效实收命中片区计给扫码人，待分区在首次有效补分后计给补分人。`IX(unit_id, employee_id, credited_at)`。作废与计件撤销同事务。 |
| `delivery_agreement` · fulfillment | `id`, `parcel_id`, `version`, `method 代码`, `target_area_id?`, `pickup_point_id?`, `home_address? 说明`, `confirmation_source 代码`, `confirmed_by?`, `confirmed_at`, `consent_reference? 说明`, `superseded_at?`, `active_parcel_id?` | `UQ(parcel_id, version)`、`UQ(active_parcel_id)`。上门保留地址快照；到点自取引用确认的点位。目的地片区供直派分堆，不改原收件地址片区。 |

网点和驿站库存均按 `parcel` 的当前保管单位及有效履约状态查询，由交接事件追溯。站长备货追加事件，领取核销同事务记录实际交出及新保管状态。可安排清单还需校验有效投递约定、目标分区和拦截状态。

### 计划、现行授权、趟次与交接

| 表 · 写入模块 | 字段 | 关系和约束 |
| --- | --- | --- |
| `delivery_plan` · planning | `id`, `network_id`, `shift_id`, `inbound_batch_id`, `created_by`, `created_at`, `evaluated_at`, `status 代码`, `version` | 关联同一网点的入站批次、班次和操作人。`evaluated_at` 保存生成时的班次查询时点。`IX(network_id, shift_id, status)`。 |
| `plan_item` · planning | `plan_id`, `parcel_id`, `target_area_id?`, `target_area_name?`, `proposed_worker_id?`, `proposed_worker_name?`, `parcel_version BIGINT`, `reason_code? 代码`, `agreement_id?`, `agreement_version?` | `PK(plan_id, parcel_id)`。保存草案当时的片区、拟领件人名称、留站或未安排理由、包裹版本，以及 **V13_1 新增的** 约定快照 `agreement_id`/`agreement_version`。 |
| `plan_adjustment` · planning | `id`, `plan_id`, `parcel_id`, `plan_version BIGINT`, `old_worker_id?`, `new_worker_id?`, `reason 说明`, `changed_by`, `changed_at` | 调整和草案更新同事务。逐票保存临时改人或留站原因，便于对照发布版本。 |
| `plan_release` · planning | `id`, `plan_id`, `release_no INT`, `plan_version BIGINT`, `published_by`, `published_at` | `UQ(plan_id, release_no)`。每次明确确认的发布或直接改派在此建一批。 |
| `plan_release_item` · planning | `release_id`, `parcel_id`, `worker_id`, `authorized_event_id` | `PK(release_id, parcel_id)`。绑定提交成功的逐票授权事件，能查历史有效范围。 |
| `parcel_authorization` · fulfillment | `parcel_id`, `kind 代码`, `status 代码`, `unit_id`, `authorized_worker_id?`, `target_unit_id?`, `shift_id?`, `release_id?`, `transfer_item_id?`, `valid_until?`, `earliest_pickup_date? DATE`, `version` | `PK(parcel_id)`。网点直派和分拨共用现行授权槽位；**V19 已扩展** `target_unit_id`、`transfer_item_id` 与来源互斥约束 `ck_authorization_source`，按 `HOME_PICKUP` / `STATION_TRANSFER` 引用各自清单；**V35 新增** `earliest_pickup_date` 记录留仓次日派最早可领北京时间日期（`NULL` 表示立即可领）。`IX(unit_id, authorized_worker_id, status, parcel_id)`。 |
| `delivery_trip` · fulfillment | `id`, `origin_unit_id`, `worker_id`, `shift_id`, `status 代码`, `opened_at`, `closed_at?`, `route_version BIGINT`, `version`, `active_worker_id?` | 首次成功领件建趟。生成列仅开放趟次取 `worker_id`，`UQ(active_worker_id)`。空趟不因查看候领清单创建。 |
| `trip_parcel` · fulfillment | `id`, `trip_id`, `parcel_id`, `received_event_id`, `closed_event_id?`, `outcome? 代码`, `active_parcel_id?` | `UQ(received_event_id)`，生成列 `active_parcel_id` 对尚未结束的趟次明细取 `parcel_id` 并唯一。`IX(trip_id, outcome, parcel_id)`。回库关闭原明细但保留记录，下一次真正领件可新建明细。 |
| `courier_transfer` · fulfillment | `id`, `parcel_id`, `from_worker_id`, `to_worker_id`, `approved_by`, `reason 说明`, `status 代码`, `out_event_id?`, `in_event_id?`, `version` | 出、入分别关联交接事件。接手确认前仍由原配送员保管。同票未结束转交由包裹行加锁控制。 |
| `parcel_event` · fulfillment | `id`, `parcel_id`, `event_type 代码`, `actor_employee_id?`, `actor_unit_id?`, `operation_receipt_id?`, `device_ref? VARCHAR(64)`, `occurred_at`, `details JSON` | 只追加。`IX(parcel_id, occurred_at, id)`、`IX(operation_receipt_id)`。V21 允许电商回调事件的员工 ID 为空，身份由关联的 Webhook 回执核对。详情记录更正、改派的前后值和理由。业务查询条件保存在关系字段。 |
| `custody_handover` · fulfillment | `event_id`, `from_kind 代码`, `from_unit_id?`, `from_worker_id?`, `from_point_id?`, `to_kind 代码`, `to_unit_id?`, `to_worker_id?`, `to_point_id?`, `condition_code? 代码` | `PK(event_id)`，引用 `parcel_event`。保管的参与方保留原始关系，含网点、驿站、配送员、司机、外部点位、收件人及退回渠道。 |
| `operation_receipt` · 各业务写入模块 | `id`, `actor_type 代码`, `actor_id BIGINT`, `command 代码`, `operation_key VARCHAR(64)`, `request_hash BINARY(32)`, `result JSON`, `committed_at` | `UQ(actor_type, actor_id, command, operation_key)`。保存安全可重放的业务结果。同一标识不同输入拒绝。一次批处理可关联多票履约事件。`actor_type='WEBHOOK'` 的 `actor_id` 为接入配置绑定的网点 ID。 |

### 分拨及实际投递

| 表 · 写入模块 | 字段 | 关系和约束 |
| --- | --- | --- |
| `transfer_batch` · pickup-station | `id`, `network_id`, `target_unit_id`, `driver_id`, `batch_no VARCHAR(64)`, `status 代码`, `published_by`, `published_at`, `version` | **V19 已落地**：`UQ(network_id, batch_no)`。目标是该网点下的驿站，司机是本网点转运司机。 |
| `transfer_item` · pickup-station | `id`, `batch_id`, `parcel_id`, `sent_event_id?`, `received_event_id?`, `returned_event_id?` | **V19 已落地**：`UQ(batch_id, parcel_id)`、`UQ(parcel_id, id)`。引用实际出库、驿站实收与网点收回事件。司机接回事实按同票履约事件查证。不以拒收或现场缺件生成网点收回事件。 |
| `transfer_check` · pickup-station | `id`, `batch_id`, `item_id?`, `parcel_id?`, `observed_waybill_no? VARCHAR(64)`, `difference_type 代码`, `exception_id`, `operation_receipt_id`, `checked_by`, `driver_confirmed_at?`, `checked_at` | **V19 已落地**：`UQ(exception_id)`、`UQ(operation_receipt_id, item_id)`。无应收条目的错件仍可登记。缺件、破损和错件持有独立异常；同一提交的差异按操作标识去重。 |
| `delivery_attempt` · fulfillment | `id`, `parcel_id`, `agreement_id`, `trip_parcel_id`, `attempt_key VARCHAR(64)`, `attempt_no INT`, `attempted_at`, `result_code 代码`, `reason_code? 代码`, `counts_as_attempt BOOLEAN`, `event_id` | `UQ(parcel_id, attempt_key)`，重报沿用原标识。按同票网点投递约定核算有效次数，换人、换趟和返站重排沿用历史。保留实际采用的约定记录。 |
| `delivery_result` · fulfillment | `id`, `parcel_id`, `attempt_id?`, `event_id`, `kind 代码`, `actual_point_id?`, `point_name_snapshot? 名称`, `destination_snapshot? 说明`, `pickup_reference? VARCHAR(128)`, `pickup_code? VARCHAR(16)`, `proof_url? VARCHAR(255)`, `completed_at`, `supersedes_result_id?` | `UQ(event_id)`、`IX(actual_point_id, pickup_code)`。上门交付、点位接收、备好待取和领取分别留证，更正保留原结果（点位与更正字段随 V19 落地，`pickup_code` 与 `proof_url` 随 V28 落地）。 |

### 异常、证据、在途及通知

| 表 · 写入模块 | 字段 | 关系和约束 |
| --- | --- | --- |
| `parcel_exception` · fulfillment | `id`, `network_id`, `parcel_id?`, `temp_no? VARCHAR(64)`, `inbound_batch_id?`, `transfer_batch_id?`, `kind 代码`, `discovered_phase 代码`, `discovered_unit_id`, `last_handover_event_id?`, `responsible_unit_id?`, `responsible_worker_id?`, `handling_unit_id`, `handler_id?`, `status 代码`, `discovered_at`, `due_at?`, `version` | **V19 已落地**：`UQ(network_id, temp_no)`。无单号先用临时号，补绑原运单。按来源引用上游入站批次或驿站分拨批次。`IX(handling_unit_id, status, due_at, id)`、`IX(status, due_at, id)`。实际保管和责任归口按交接证据分别核对。 |
| `exception_action` · fulfillment | `id`, `exception_id`, `event_id?`, `action_type 代码`, `actor_id?`, `acted_at`, `reason 说明`, `details JSON` | **V19 已落地**：`IX(exception_id, acted_at, id)`。追加跟进、联系客户、补号、放行、超时、找回与结案记录。站长的改上门诉求由既有网点跟进记录承接，保留原自取约定和实际保管。 |
| `compensation_claim` · fulfillment | `id`, `exception_id`, `applicant_id`, `status 代码`, `basis 说明`, `submitted_at`, `active_exception_id?` | 生成列仅在申请有效时取 `exception_id`，`UQ(active_exception_id)`。核实遗失后才能申请，已进入赔付的实物找回走复核。 |
| `evidence_file` · fulfillment | `id`, `event_id?`, `exception_id?`, `object_key VARCHAR(255)`, `mime_type VARCHAR(100)`, `sha256 BINARY(32)`, `uploaded_by`, `uploaded_at` | 至少关联事件或异常。对象引用经权限校验访问，证据文件与操作日志分开。 |
| `trip_stop` · eta | `trip_id`, `route_version BIGINT`, `stop_no INT`, `display_name 名称`, `state 代码`, `confirmed_at`, `completed_at?`, `area_id?`, `multi_parcel BOOLEAN`, `segment_seconds? INT`, `longitude? DOUBLE`, `latitude? DOUBLE` | **V18 已落地**：`PK(trip_id, route_version, stop_no)`、`IX(completed_at, trip_id)`。保存已确认站序、完成时间与相邻站间有效耗时；基础估时使用站序、片区和历史耗时。 V23 增加 WGS84 坐标，两列须同时为空或同时在经纬度有效范围。 |
| `trip_stop_item` · eta | `trip_id`, `route_version BIGINT`, `stop_no INT`, `parcel_id` | **V18 已落地**：`PK(trip_id, route_version, parcel_id)`。复合 FK 指向 `trip_stop`。同站可包含多票运单。 |
| `eta_estimate` · eta | `id`, `trip_id`, `route_version BIGINT`, `parcel_id`, `calculated_at`, `remaining_stops INT`, `eta_from?`, `eta_until?`, `availability_status VARCHAR(16)`, `fallback_level VARCHAR(16)`, `basis_json JSON`, `superseded_at?`, `active_parcel_id?` | **V18 已落地**：生成列 `active_parcel_id` 仅在未失效时取 `parcel_id` 并建 `UQ(active_parcel_id)`；复合 FK `(trip_id, route_version, parcel_id) → trip_stop_item`、`IX(trip_id, superseded_at)`；回放快照与回放时点直接封存于 `basis_json`（对外读取剥离内部回放键）。 |
| `recipient_follow` · tracking | `recipient_id`, `parcel_id`, `created_at` | `PK(recipient_id, parcel_id)`。添加和每次查件重新校验已验证手机号与运单手机号一致。 |
| `recipient_notice` · tracking | `id`, `recipient_id`, `parcel_id`, `kind 代码`, `source_event_id`, `body 说明`, `created_at`, `read_at?` | `UQ(recipient_id, kind, source_event_id)`。以已提交履约事件为来源，优先可领取通知。 |
| `notice_delivery` · tracking | `id`, `notice_id`, `channel 代码`, `status 代码`, `attempted_at?`, `provider_reference? VARCHAR(128)` | `UQ(notice_id, channel)`。按原通知和渠道记录投递结果。外部渠道重试及未知结果处理随通知交付确定。 |

### Redis、RocketMQ 与规划演进（V20+）

- **Stage 5 · Redis 治理与在途定位（已落地）**：`delivery:trip:{tripId}:position` 保存趟次最新有效 GPS（TTL 按采集时刻计算剩余有效期，乱序/重复不延长 TTL）；同步落地 Redis GEO 驿站电子围栏与最近查询（支持 Haversine 回源降级）、片区/查件热点只读缓存（带随机抖动 TTL、空值防穿透及 `AFTER_COMMIT` 代际轮换）与 Redisson 分布式锁（`delivery.redis.distributed-lock.enabled`，事务外层保护计划发布并发互斥）。 [在途位置 Spec](specs/presence/0001-trip-location-and-remaining-route.md) · [估时 Spec](specs/eta/0001-in-transit-delivery-estimate.md)
- **基础 ETA**：使用计划、已确认站序、实际进度及历史耗时。在 `eta_estimate.basis_json` 中封存预测时刻、可见样本输入及提交后回放时点（不另建评估表），实际标签取 MySQL 履约交付时间。
- **Stage 4–7 增量迁移规划（`V20+`，随对应 Spec 落地）**：
  - Stage 4：`parcel` 增补 `brand_code`（共配品牌）、`grid_code`（三段码，**V20 已落地**）；`parcel_exception` / `exception_action` 扩展外部电商 Webhook 来源与 `idempotency_key` 关联，并补齐入站作废与计划撤销审计边界；
  - **Stage 6 · RocketMQ、通知与派费对账（V25–V26 已落地）**：V25 新增事务发件箱 `outbox_event`（与履约事件同事务提交，事务外经 `RocketMqTransport` 投递至本地兼容顺序/延时传输或 **RocketMQ**）、消费去重表 `mq_consume_dedup`（`UQ(biz_key)` + `PROCESSING`/`DONE`/`DLQ` 状态隔离，支持 3 次重试进 DLQ 与授权重放）及 `notify_record`（`UQ(source_event_key)`）；V26 新增不可变派费流水账 `settlement_ledger`（`DECIMAL(12,2)`、`CHECK` 方向约束、`UQ(waybill_no, biz_type, account_id)`，申诉通过插正数红冲流水，严禁改删）与 T+1 对账差异表 `settlement_reconcile_diff`（`UQ(network_id, business_date, waybill_no, diff_type)`）；
  - **Stage 7 · 工程治理追踪（V27 已落地）**：`parcel_event` 与 `outbox_event` 增补 `trace_id VARCHAR(64)` 与对应索引（`ix_parcel_event_trace_id`、`ix_outbox_event_trace_id`），贯穿 HTTP 请求、日志 MDC、`parcel_event` 及 Outbox/RocketMQ 异步消费链路。

## 落库与验收要点

| 场景 | 数据约束和验证结果 |
| --- | --- |
| 连续扫码、重复入站和计件 | 网点与运单唯一键定位包裹。用当前包裹记录及有效实收唯一键判断。实收、事件和已成功分区的计件同事务写入。重复扫码返回现有结果，待分区先登记实收，错录作废一并扣回计件。 |
| 批量发布与旧授权领件竞争 | 同短事务锁定本批明确选中的包裹，按主键顺序取得锁后重查包裹版本、实际保管及当前授权。有冲突整批拒绝。已领件继续按转交记录处理，到接手事件提交才切换实物保管。 [MySQL 锁定读](https://dev.mysql.com/doc/refman/8.4/en/innodb-locking-reads.html) |
| 首笔领件建趟、装车回库和异常返站 | 对同一配送员的建趟入口约束至多一趟开放。实际扫码同步更新保管、趟次明细、授权状态及事件。装车回库关闭对应实领记录，可凭之后有效授权重新领件。失败待返站仍归配送员，出发单位确认实际收回才变更保管。 |
| 分拨应收 20、实收 18、破损 1、缺件 1 | 应收来自条目，实发和实收取已提交交接事件。站长批签的 18 件与两票差异在同一事务追加。破损有实物可回交，缺件转网点核查。 |
| 驿站备货、领取与诉求 | 备货与核销锁定包裹，核对本站当前保管及有效自取约定。领取提交后才改变保管，重试按操作标识去重。登记诉求只追加网点跟进记录。 |
| 超期、找回与赔付 | 查找超期按截止索引读候选，逐笔锁后复核状态。找回沿用原包裹 ID 和新的交接事件，已走赔付时转人工复核。有效赔付申请唯一。 |
| 跨模块固定加锁顺序（防死锁） | 所有写事务使用 `READ_COMMITTED`（收件人只读查询用 `REPEATABLE_READ`）。统一遵循：`operation_receipt`（先 `ON DUPLICATE KEY` 占位再 `FOR UPDATE`）→ `delivery_plan`/`plan_item`（按 `parcel_id` 升序）→ `parcel` → `parcel_authorization` → `inbound_receipt`/`delivery_area`/`delivery_agreement`（`FOR SHARE`）→ `worker_profile` → `duty_shift`/`shift_member`（`FOR SHARE`）→ `delivery_trip` → `trip_parcel`（按 `id` 升序）。关趟只锁 `operation_receipt → worker_profile → delivery_trip → trip_parcel`，禁止在持 `worker_profile` 锁后再反锁 `parcel`。 |
| 上线迁移 | 每次迁移随 Spec 增量提交。用 MySQL 8.4 验空库、已有业务数据升级、真实并发、业务写入失败回滚及重放。参考官方约束行为做小样例，迁移执行结果以测试证据为准。 |

表名与字段命名采用本页约定。实际建表时先落组织、账号和包裹根表，再建各 Spec 的从表和外键。涉及回指的外键在两侧表建立后添加。已经执行的 Flyway 版本通过追加迁移演进。
