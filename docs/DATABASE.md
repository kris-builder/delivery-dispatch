# 数据库设计

本页与现行 Flyway 迁移（`V1`–`V54`，**共 23 张现行业务及工程表（不含 Flyway 历史与可选归档）**）严格对齐。业务流程见[项目手册](PROJECT.md)，写入归属见[模块设计](MODULES.md)，事务与锁边界见[架构设计](ARCHITECTURE.md)。

## 快速定位目录

- 字段约定：L17–L27
- ER 图：L28–L55
- 表结构：L56–L105
- 网点、运力、账号：L58–L68
- 包裹、入站和作业计件：L69–L77
- 授权、交接与幂等：L78–L85
- 分拨、投递与凭证：L86–L94
- 异常、消息、通知与结算：L95–L105
- 落库与验收要点：L106–L183

## 字段约定

| 项目 | 约定 |
| --- | --- |
| 主键及版本 | `id` 为 `BIGINT` 自增主键，`*_id` 与被引用主键一致。`version` 为 `BIGINT NOT NULL DEFAULT 0`，业务更新时递增。 |
| 约束与编码 | InnoDB、`utf8mb4`；`waybill_no VARCHAR(64)` 使用 `utf8mb4_0900_bin` 保前导零与大小写精确匹配。默认 `NOT NULL`，`?` 表示可空，`UQ` 唯一键，`IX` 普通索引。 |
| 时间与金额 | 业务时间全链路为北京时间 `+08:00` 的 `DATETIME(6)`，业务日期为 `DATE`。金额 `DECIMAL(12,2)`、币种 `CHAR(3)`。 |
| 数据边界 | MySQL 持有全部履约、保管、交接、异步发件箱与只追加派费账务；Redis 承接热点只读缓存、取件码 Lua 防爆破与分布式锁。 |

> 已随前向迁移删除的历史表（15 张）：`V36` 删除 `eta_estimate`、`trip_stop_item`、`trip_stop`；`V41` 删除 `plan_release_item`、`plan_adjustment`、`plan_item`、`plan_release`、`delivery_plan`、`shift_member`、`trip_parcel`、`delivery_trip`、`duty_shift`；`V43` 仅在三张退役表全空时删除 `recipient_login_challenge`、`recipient_account`、`area_grid_rule`。

## ER 图

```mermaid
erDiagram
    ORG_UNIT o|--o{ ORG_UNIT : "下属驿站"
    ORG_UNIT ||--o{ EMPLOYEE : "员工归属"
    ORG_UNIT ||--o{ DELIVERY_AREA : "配送片区"
    DELIVERY_AREA ||--o{ AREA_RULE : "地址规则"
    EMPLOYEE o|--o{ DELIVERY_AREA : "常规负责"
    DELIVERY_AREA ||--o{ AREA_SUBSTITUTE : "当日替班"
    EMPLOYEE ||--o{ COURIER_LEAVE : "请假记录"
    ORG_UNIT ||--o{ INBOUND_BATCH : "入站批次"
    INBOUND_BATCH ||--o{ INBOUND_EXPECTED : "应到"
    INBOUND_BATCH ||--o{ INBOUND_RECEIPT : "实收"
    INBOUND_BATCH ||--o{ ISSUE_CASE : "入站隔离"
    PARCEL ||--o{ PARCEL_EVENT : "履约事件"
    PARCEL_EVENT ||--o| CUSTODY_HANDOVER : "实物交接"
    PARCEL ||--o{ DELIVERY_ACTION : "投递动作/确认可取/核销"
    PARCEL ||--o{ DELIVERY_PROOF : "签收凭证"
    TRANSFER_BATCH ||--o{ TRANSFER_ITEM : "分拨条目"
    TRANSFER_BATCH ||--o{ ISSUE_CASE : "验收差异"
    PARCEL o|--o{ ISSUE_CASE : "异常待办"
    ISSUE_CASE ||--o{ ISSUE_ACTION : "处置与复核"
    PARCEL ||--o{ OUTBOX_EVENT : "事务发件箱"
    PARCEL ||--o{ SETTLEMENT_LEDGER : "派费流水"
    PARCEL ||--o{ SETTLEMENT_RECONCILE_DIFF : "对账差异"
```

## 表结构

### 网点、运力、账号

| 表 · 写入模块 | 关键字段 | 核心约束与说明 |
| --- | --- | --- |
| `org_unit` · station | `id`, `kind`, `parent_id?`, `code`, `name`, `timezone`, `business_phone?`, `active`, `station_area_id?`, `station_pickup_name?`, `station_address?`, `station_contact_phone?`, `station_pickup_active`, `legacy_point_id?` | `UQ(code)`、`UQ(parent_id,id)`、`UQ(legacy_point_id)`；V47 一站一点，地点属性不覆盖组织名称/联系/启停，未注册地点不可交接；旧点 alias 保全。 |
| `delivery_area` · station | `id`, `network_id`, `code`, `name`, `active`, `fulfillment_mode`, `contracted_station_id?`, `fixed_employee_id?`, `fixed_owner_updated_at?` | `UQ(network_id, code)`、`UQ(network_id, id)`（V29）；V46 固定负责人字段同空同非空、同网点复合 FK，精确迁入原更新时间作为版本令牌。 |
| `area_rule` · station | `id`, `network_id`, `street`, `community`, `area_id`, `active`, `updated_by` | `UQ(network_id, street, community)`；街道+小区/楼栋精确匹配有效片区；只忽略空白，保留期、栋。 |
| `employee` · identity/station | `id`, `network_id`, `unit_id`, `role_code`, `employee_no?`, `display_name?`, `employment_active?`, `login_name?`, `password_hash?`, `login_status`, `must_change_password?`, `session_version?`, `legacy_account_id?`, `legacy_worker_id?`, `legacy_worker_kind?` | V48–V49：显式绑定统一主体，旧账号 ID 保持；旧账号/人员别名各唯一，登录状态和就业档案独立。未绑定人员 NO_LOGIN；历史退役岗位禁止新登录。所有内部结构化人员 FK 指向 employee.id。 |
| `courier_leave` · station | `id`, `unit_id`, `employee_id`, `start_date`, `end_date`, `reason?`, `status`, `created_by`, `created_at`, `version` | **V39**：请假 ACTIVE/CANCELLED；`start_date <= end_date`；当天不参与新件自动分配。 |
| `area_substitute` · station | `id`, `unit_id`, `area_id`, `service_date`, `employee_id`, `created_by`, `created_at` | **V39**：`UQ(area_id, service_date)`；当日生效负责人=替班人(在岗)→固定负责人(在岗)→待分配。 |

### 包裹、入站和作业计件

| 表 · 写入模块 | 关键字段 | 核心约束与说明 |
| --- | --- | --- |
| `parcel` · fulfillment | `id`, `network_id`, `waybill_no`, `brand_code?`, `recipient_name?`, `recipient_phone?`, `street?`, `community?`, `address?`, `address_area_id?`, `address_area_name?`, `pending_area_reason?`, `preference_home_only`, `stage`, `holder_kind?`, `holder_unit_id?`, `holder_employee_id?`, `holder_station_id?`, `assigned_employee_id?`, `assigned_event_id?`, `pickup_event_id?`, `active_task_event_id?`, `task_revision?`, `task_method?`, `task_home_address?`, `task_station_id?`, `task_target_area_id?`, `task_source?`, `task_confirmed_employee_id?`, `task_confirmed_at?`, `task_consent_reference?`, `version`, `created_at`, `updated_at` | `UQ(network_id, waybill_no)`；V37 删除时间窗/放门口/联系偏好三列，仅保留 `preference_home_only`；V40 新增直记负责人与本次指派/领取事件列（签收/回库清空 `pickup_event_id`）；`brand_code` 只标识来源，V44 安全移除旧三段码列；旧请求指纹仍可核验。V51 投递工作任务直接归入运单；当前任务指向同票、同版本的任务快照，首次真实实收及有效详细地址才生成 `NETWORK_DEFAULT`，非收件人同意。 |
| `inbound_batch` · fulfillment | `id`, `network_id`, `source_system`, `source_batch_no`, `source_fingerprint`, `imported_by`, `imported_at` | `UQ(network_id, source_system, source_batch_no)`。 |
| `inbound_expected` · fulfillment | `batch_id`, `network_id`, `parcel_id`, `recipient_name?`, `recipient_phone?`, `street?`, `community?`, `address?`, `imported_at` | `PK(batch_id, parcel_id)`；预报不代表实收。 |
| `inbound_receipt` · fulfillment | `id`, `batch_id`, `network_id`, `parcel_id`, `scan_event_id`, `received_by_employee_id`, `received_at`, `matched_area_id?`, `void_event_id?`, `voided_at?`, `active_parcel_id?`, `credited_employee_id?`, `credit_event_id?`, `credited_at?`, `credit_void_event_id?` | 生成列 `active_parcel_id` 唯一约束未作废实收；计件仅首次有效分拣写入，实收作废同步扣回。实收人与计件归属可不同。 |

### 授权、交接与幂等

| 表 · 写入模块 | 关键字段 | 核心约束与说明 |
| --- | --- | --- |
| `parcel_event` · fulfillment | `id`, `parcel_id`, `event_type`, `actor_employee_id?`, `actor_unit_id?`, `operation_receipt_id?`, `trace_id?`, `occurred_at`, `details JSON`, 任务快照 `task_network_id?`, `task_revision?`, `task_*?`, `legacy_source?`, `legacy_pk?`, `migration_recorded_at?`, `cause_event_id?`, `source_receipt_id?`, `task_source_batch_id?` | 只追加；V51 普通事件仍必须有真实操作回执与操作单位，历史任务快照保留原字段、版本及时间；快照不冒充业务动作，网点复合外键保护任务归属。 |
| `custody_handover` · fulfillment | `event_id`, `from_kind`, `from_unit_id?`, `from_employee_id?`, `from_station_id?`, `to_kind`, `to_unit_id?`, `to_employee_id?`, `to_station_id?`, `condition_code?` | `PK(event_id)`；记录实物保管转移双方。 |
| `operation_receipt` · 各写入模块 | `id`, `actor_type`, `actor_id`, `command`, `operation_key`, `request_hash`, `result JSON`, `committed_at` | `UQ(actor_type, actor_id, command, operation_key)`；幂等占位与重放。 |

### 分拨、投递与凭证

| 表 · 写入模块 | 关键字段 | 核心约束与说明 |
| --- | --- | --- |
| `transfer_batch` · pickupstation | `id`, `network_id`, `target_unit_id`, `batch_no`, `status`, `published_by`, `published_at`, `version` | `UQ(network_id, batch_no)`；V38 删除 `driver_id`，网点直送驿站。 |
| `transfer_item` · pickupstation | `id`, `batch_id`, `network_id`, `parcel_id`, `target_station_id`, `sent_event_id?`, `received_event_id?`, `returned_event_id?`, `authorization_event_id?`, `authorization_status`, `authorization_version?`, `valid_until?`, `earliest_pickup_date?`, `release_event_id?`, `ready_action_id?`, `pickup_action_id?`, `ready_code?`, `code_expires_at?`, `legacy_auth_snapshot_id?`, `active_parcel_id?`, `active_code?` | V53 交接明细即有效驿站授权；同票唯一活动授权、同站唯一活动码（过期未领取仍占用），READY/PICKUP 指向同票同站的真实对应类型动作。历史证据不足时仅只读保留；不因过期、缺件或异常结案伪造释放。 |
| `delivery_action` · fulfillment | `id`, `network_id`, `parcel_id`, `event_id`, `row_kind`, `action_kind`, `task_event_id?`, `task_revision?`, `pickup_event_id?`, `station_receipt_event_id?`, `attempt_key?`, `attempt_no?`, `counts_as_attempt?`, `reason_code?`, `occurred_at`, `sign_type?`, `actual_station_id?`, `station_name_snapshot?`, `destination_snapshot?`, `pickup_reference?`, `pickup_code?`, `code_expires_at?`, `verification_method?`, `proof_id?`, `legacy_proof_ref?`, `related_attempt_action_id?`, `supersedes_action_id?`, `legacy_source?`, `legacy_id?` | V52 统一尝试/结果，由 `row_kind` 区分；同票同网点和类型外键约束真实关联；两种旧 ID 分别保留来源与别名。当前 READY 必须匹配同票实收证据；历史到期规则兼容，不补造凭证、核销或收费。 |
| `delivery_proof` · fulfillment | `id`, `network_id`, `parcel_id`, `object_key`, `content_type`, `size_bytes`, `sha256_hex`, `uploaded_by`, `uploaded_at`, `expires_at`, `revoked_at?`, `purged_at?` | **V34**：`UK(parcel_id, object_key)`；本地私有卷签收凭证元数据，支持作废与过期清理。 |

### 异常、消息、通知与结算

| 表 · 写入模块 | 关键字段 | 核心约束与说明 |
| --- | --- | --- |
| `issue_case` · fulfillment/pickupstation | `id`, `network_id`, `category`, `kind`, `status`, `version`, `reported_parcel_id?`, `temp_no?`, `reported_waybill_no?`, `observed_waybill_no?`, `inbound_batch_id?`, `initial_receipt_id?`, `transfer_batch_id?`, `transfer_item_id?`, `discovered_phase`, `discovered_unit_id`, `discovered_at`, `reporter_employee_id?`, `reported_at?`, `report_operation_id?`, `report_note?`, `evidence_ref?`, `linked_parcel_id?`, `last_handover_event_id?`, `responsible_unit_id?`, `responsible_employee_id?`, `handling_unit_id`, `handler_employee_id?`, `due_at?`, `quarantine_id?`, `difference_id?`, `legacy_*?` | V54 统一工单，类别区分入站/转运/配送/其他；原始报告与实物核实分离，旧隔离号与差异号分别唯一，不用数字猜测映射。 |
| `issue_action` · fulfillment/pickupstation | `id`, `network_id`, `issue_id`, `action_type`, `event_id?`, `actor_employee_id?`, `acted_at`, `operation_receipt_id?`, `reason?`, `details?`, `result_status?`, `decision?`, `review_evidence?`, `verified_at?`, `resolved_parcel_id?`, `resolved_waybill_no?`, `resolved_receipt_id?`, `target_batch_id?`, `resolved_transfer_batch_id?`, `resolved_transfer_item_id?`, `legacy_*?` | 只追加真实核实、处置、拦截与回收动作；复核一次且原回执可重放。实际错件 B 与原应到 A 分开，缺件无虚假回交。历史改上门动作保持只读。 |
| `outbox_event` · messaging | `id`, `network_id`, `parcel_id?`, `waybill_no`, `event_type`, `topic`, `sharding_key`, `delay_seconds`, `deliver_after`, `payload_json`, `status`, `retry_count`, `last_error?`, `trace_id?`, `created_at`, `sent_at?` | **V25/V27**：与履约同事务写入，`PENDING/SENT/FAILED`；含 `ix_outbox_poll` 与 `ix_outbox_waybill`。 |
| `mq_consume_dedup` · messaging | `id`, `biz_key`, `consumer_group`, `topic`, `waybill_no`, `consume_status`, `attempt_count`, `last_error?`, `payload_json`, `created_at`, `updated_at`, `completed_at?` | **V25**：`UQ(biz_key)`；`PROCESSING/DONE/DLQ` 状态隔离，支持 3 次重试进死信与重放。 |
| `settlement_ledger` · settlement | `id`, `network_id`, `parcel_id`, `waybill_no`, `beneficiary_employee_id`, `biz_type`, `amount`, `currency`, `business_date`, `ref_ledger_id?`, `source_event_id?`, `operator_employee_id?`, `remark?`, `created_at` | **V26**：严格只追加（禁改删）。`UQ(waybill_no, biz_type, beneficiary_employee_id)`；`CHECK` 约束 `PENALTY_DEDUCTION < 0`，其余 `> 0`。新妥投按配置费入账，旧扣减仅保留/红冲，不开放新扣减。 |
| `settlement_reconcile_diff` · settlement | `id`, `network_id`, `parcel_id`, `waybill_no`, `beneficiary_employee_id`, `business_date`, `diff_type`, `expected_amount`, `actual_amount`, `status`, `compensated_ledger_id?`, `detected_at`, `resolved_at?` | **V26**：`UQ(network_id, business_date, waybill_no, diff_type)`；T+1 漏账对账与补差追溯；`AMOUNT_MISMATCH` 为历史表预留类型，当前不宣称金额差异校验。 |

## 落库与验收要点

| 场景 | 约束与验证 |
| --- | --- |
| 固定加锁顺序（防死锁） | 写事务统一用 `READ_COMMITTED`（员工逐票追溯等一致性只读查询用 `REPEATABLE_READ`）。严格按：`operation_receipt`（`ON DUPLICATE KEY` + `FOR UPDATE`）→ `parcel` → `transfer_item`（同票当前驿站授权）→ `inbound_receipt` / `delivery_area` / `org_unit`（实际驿站）（`FOR SHARE`）→ `issue_case`（`FOR UPDATE`，按网点和类别范围）→ `employee` → `transfer_batch`（`FOR UPDATE`）。禁持 `employee` 锁后再反锁 `parcel`。 |
| 领取、签收与回库 | 领取校验 `assigned_employee_id` 与在岗状态，写入 `pickup_event_id`；签收、受阻、回库均校验当前保管与 `pickup_event_id`（防重领前延迟请求误操作）。普通回库清空 `pickup_event_id` 即可复领；问题回库记开放 `DELIVERY_PROBLEM` 异常待处理。 |
| 幂等与 MQ 去重 | `operation_receipt` 校验 `request_hash`；`mq_consume_dedup` 用 `INSERT ... ON DUPLICATE KEY UPDATE id = id` + `FOR UPDATE` + `PROPAGATION_NESTED`，禁 `INSERT IGNORE` 后直接 `FOR UPDATE`。 |
| 不可变派费 | `settlement_ledger` 严禁 `UPDATE`/`DELETE`；申诉通过插正数 `APPEAL_REVERSAL`；Redisson 分布式锁 `settlement:waybill:{waybill}` 须在 `@Transactional` 外层获取与释放。 |
| 迁移验收 | 任何新迁移以 MySQL 8.4 验空库与历史升级（断言目标 `version = '<target>' AND success = 1`）。V42 已修复旧版 `PENDING_STATION_RETURN` 与 `assigned_event_id` 回执误写问题。 |

### V43 升级保护

- 在已有库升级前，停止旧版应用及其他可能写入退役表的进程，备份并验证可在隔离环境恢复。只查存在性，不读取账户、手机号或验证码衍生值：

```sql
SELECT EXISTS (SELECT 1 FROM recipient_login_challenge) AS has_login_challenges,
       EXISTS (SELECT 1 FROM recipient_account) AS has_recipient_accounts,
       EXISTS (SELECT 1 FROM area_grid_rule) AS has_grid_rules;
```

- 三项皆为 0 才运行 V43。迁移自身重复检查；任一非空会在持久 DDL 前失败，保留三张表及所有历史数据。非空库停留在 V42，先单独评审数据保留/归档方案，不为通过迁移删数据、不绕过保护。
- MySQL 上失败运行可能留下失败的 Flyway 记录。恢复时先确认三张表和业务事实未被改动，明确解决方案后才按既有 Flyway 流程处理失败记录；不要手工标记 V43 成功。成功执行后，Git 回退不会恢复已清理的空表；回退旧应用需使用匹配的 V42 备份。
- V43 不改 `parcel.grid_code`、驿站历史坐标/围栏、历史趟次及授权引用，不修改旧迁移、运单事件、幂等回执、人员和账本。

### V44/V45 升级保护

- V44 使用 `delivery/src/main/java/db/migration/V44__Drop_retired_columns.java`。先检查全部 8 个退役列：`parcel.grid_code`、`pickup_point.longitude`、`latitude`、`fence_radius_meters`、`delivery_attempt.trip_parcel_id`、`parcel_authorization.shift_id`、`release_id`、`auto_operation_id`。任一历史值非空则在 V44 第一条持久 DDL 前停止；只报告列名，不读取或输出业务值。不直接清空历史值绕过保护。
- V43/V44 升级先停写、建立可验证的完整备份；历史非空需要另行批准无损归档/迁移方案。MySQL DDL 非事务性，失败时不要盲目 repair 或手工标成功，先核对数据库状态与备份。
- V45 不再创建模拟短信或推送；非空 `notify_record` 原子改名为 `archive_v45_mock_notifications` 完整保留，空归档删除。该归档不属于现行业务模型，现行代码不读写；不得自动清除非空归档。真实滞留工单、事务发件箱、去重、死信重放和派费仍保留。新空库仅有 33 张现行表（另有 Flyway 自己的历史表）。

### V46 片区固定负责人合表

- 停写并验证 V45 备份；`V46__Merge_area_fixed_owner` 在 DDL 前阻止孤儿/跨网点/错误角色的历史记录及部分执行结构。合法历史未绑定、停用配送员仍保留，不改旧事实；自动分配仍校验当前有效员工。
- 完整复制旧 `area_duty.worker_id` 和 `updated_at` (DATETIME(6)) 至 `delivery_area.fixed_worker_id` / `fixed_owner_updated_at`，双向逐行校验、同网点复合外键与同空约束后才移除旧表。失败需停写按已验证备份恢复，不盲目修 Flyway 记录。
- 片区固定负责人维护的 API、权限、条件版本、幂等、锁顺序及历史运单不变；演示重复启动不得覆写已配置负责人。V46 空库现行模型 32 张表及历史迁移守卫已通过真实隔离 MySQL 8.4 测试。

### V47 驿站与自取点合表

- V47 迁移前审核一站一点、同网点、真实点位类型、六处强/弱引用及实际保管状态；孤点、多点、跨网点、缺失来源或非法在站保管一律阻断，不按数字或名称猜测。先逐值映射并校验，再替换约束和索引、退出 `pickup_point`，旧记录的地址、快照、点 ID、回执、事件与原业务时间保持。
- 当前内部引用为运单/约定/结果/交接/包干的 station_id。旧 v1 `pickupPointId`/`pointId` 数字别名只按实际站点解析，新地点使用不与旧数字相撞的 `station:<id>` 字符串；旧请求及结果 JSON 不改、站点范围鉴权不弱化。码以实际收到后的当前本站唯一为准，不把实收/READY 当妥投。
- V47 成功后活动模型为 31 张；MySQL DDL 不能整体回滚，须停写、完整备份、失败时恢复及核验。真实隔离 MySQL 8.4 迁移与关键 HTTP 已通过；未迁移用户数据库；后续 V54 合并前全量 CI 已通过。

### V48/V49 员工身份合并

- V48 仅增量建立 employee 与明确旧 alias 映射，不能单独部署；V49 停写+预检，旧账号 ID 原值作为统一主体 ID，仅按显式绑定关联旧 worker，未关联档案按高水位分配新主体。所有身份值、原哈希、登录/就业状态、角色、历史ID、27外部引用及金额逐字段核验后才退旧两表；WEBHOOK actor 独立网点命名空间不改。
- 结构化外键统一 employee.id；v1 API/session/事件和历史幂等回执中的 workerId 等仍为明确 legacy_worker_id 别名，外部别名只按本网点显式解析，禁止数字 fallback。旧 JSON 与 request hash 不重写，历史实际责任与费用受益人不会因 ID 碰撞而改归属。
- V49 新空库 30 张活动表已通过真实 MySQL 8.4 迁移测试；停写+可验证完整备份才可规划现有库切换，严禁手工清空历史或盲目修迁移记录。用户本机业务数据库未迁移。

### V50 实收与分拣计件合并

- 停写并验证 V49 备份；迁移先检查来源表、外键和部分执行结构，再核对批次/运单/网点、实收与作废事件、计件来源、员工及归属；保留归属人与扫码人不同的合法记录，不推测或补造历史。
- 完整复制计件归属、来源事件、时间及扣回指针后再退出旧 `sort_credit`，增加同网点约束；现行首次计件、错录作废及重放与原权责一致。MySQL DDL 非事务性，若出错需停止写入并恢复已验证备份，不盲目继续迁移。
- 隔离 MySQL 8.4 新库为 29 张活动表；V50 迁移测试 13/13 及入站/配送相关集成测试 42/42 通过。该切片当时仅局部验收；后续 PR #62 已合入 main 并通过全量远程 CI。真实业务数据库未迁移。

### V51 投递任务与历史快照合并

- 停写并验证 V50 备份，先核查旧协议、投递尝试、所属网点和版本、真实事件及部分执行结构；一条旧记录对应一条明确历史来源的不可变快照，保留原协议 ID、确认来源及时间、失效时间，不修改旧事件 JSON、回执或派费。
- 运单只保留当前有效任务字段和同票版本指针；首次真实实收产生的网点默认任务有原扫码、实收和操作回执证据，合成示例及历史迁移快照单独标识，不冒充收件人同意、物理交接或签收。原投递尝试仍指向原任务版本。
- 隔离 MySQL 8.4 新库为 28 张活动表，V51 专项迁移 7/7、关键 HTTP 等 60/60 通过。正式库未迁移；MySQL DDL 中断后须依已验证备份恢复，不盲目 repair。

### V52 投递尝试与结果合并

- 停写并备份 V51，先核查旧尝试、结果、同票事件、任务版次、替代链和凭证；尝试旧 ID 保留，结果使用高水位后的 canonical ID，并以 `legacy_source` 和 `legacy_id` 精确记录历史别名。原操作回执、事件 JSON 和实际派费不重写。
- `row_kind` 区分尝试与结果，相关尝试/替代结果必须同票且类型正确；复合外键保护网点、站点、凭证和实际任务版本。取件码旧记录仅在能验证实收归属的情况下建立事件关系，不猜测缺失的旧发码期限或凭证；新记录明确绑定实际时间和证据。
- 隔离 MySQL 8.4 新库为 27 张活动表。V52 专项迁移 10/10、投递/凭证/取件/派费/追溯 HTTP 等 21/21 通过；正式库未迁移。MySQL 非事务 DDL 中断后须按已验证备份恢复，不盲目继续。

### V53 交接授权合并

- 停写并验证 V52 备份；旧授权按原运单及真实交接明细关联，旧 HOME 授权和已覆盖的历史授权只保留明确来源的快照，不伪造发生时间、操作人或物权。对旧转运司机实际历史交接保真。
- 交接明细作为唯一有效授权：发件、实收、回交、READY 与 PICKUP 按本次事实和原类型更新。仅真实回交或核销释放；缺件、到期和异常结案不释放，未证实物权恢复的历史不授新权。旧取件码的时间不补造，过期未核销仍占用；同站的 READY/PICKUP 类型外键不可互换。
- 隔离 MySQL 8.4 新库为 26 张活动表，V53 迁移 9/9、关键 HTTP 与并发 46/46 通过。停写与可恢复备份必要；非事务 DDL 失败需恢复而不是盲目 repair。正式库未迁移。

### V54 异常工单合并与最终验收

- 停写并验证 V53 备份。入站隔离/复核、配送问题/处置、转运差异的五张旧表按明确来源与唯一关联归为 `issue_case` 与 `issue_action`。不同源编号空间分别保留，只有真实同一差异关联才能合并；原请求哈希、已发事件、原回执和业务微秒时间保持。
- 原始应到 A 的报告、观察到的错件 B、复核事实及真实 B 的回收事件分别记录。缺件不产生虚假实物交接，未决工单不因批次关闭或回收擅自结案；历史缺证不生成新许可。校验后才退役原表。
- V54 新空库真实 MySQL 8.4 验证恰为 23 张活动表（20 张业务，3 张可靠性），不含 Flyway 历史与可选旧通知归档。最终隔离数据库迁移与 HTTP 81/81、非容器后端 44/44、前端 66/66、TypeScript/Vite 构建与文档检查通过。独立审查与一致性审计正确区分网点在途保管、缺有效交接授权、当前任务及取件码投影。PR #62 已合入 main（`cceeddc`），完整远程 CI [#134](https://github.com/kris-builder/delivery-dispatch/actions/runs/52941979089) 后端 285/285、前端 66/66、Linux Compose smoke 通过。既有用户数据库未迁移；完整真实浏览器闭环未验证。
