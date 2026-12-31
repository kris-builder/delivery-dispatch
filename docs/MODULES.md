# 模块设计

本页对齐当前 Java 源码包（`delivery/src/main/java/org/example/delivery/*`）与现行 `V1`–`V51` 数据模型。业务范围见[项目手册](PROJECT.md)，事务/锁与取舍见[架构设计](ARCHITECTURE.md)，表结构见[数据库设计](DATABASE.md)，接口契约见[工程规范](ENGINEERING.md)，阶段进度见[路线图](ROADMAP.md#当前阶段与开工入口)。

## 业务实体和归属

| 模块包 | 核心职责与写入表 |
| --- | --- |
| `station` | 网点、下属驿站、片区、精确街道+小区/楼栋规则（`area_rule`）、常规负责人（`delivery_area.fixed_employee_id`，V46）、请假与替班（`courier_leave`、`area_substitute`）、站点自取配置（并入 `org_unit`，V47）。 |
| `identity` | 统一员工、登录与岗位权限（`employee`，V48/V49）、会话与 CSRF 隔离。 |
| `fulfillment` | 入站批次/应到/实收/隔离/复核/分拣计件、包裹根表与显式 FSM、投递约定、交接事件（`parcel_event`、`custody_handover`）、异常与跟进（`parcel_exception`、`exception_action`）、电商拦截 Webhook、签收凭证（`delivery_proof`）、批量/离线同步、调度概览与逐票追溯。 |
| `courier` | 配送员本人待领、当前未处理/今日已处理工作台、扫码领件、本人扫码一次回库（普通/问题）、上门/代收签收、受阻登记与网点问题件核实处理。 |
| `pickupstation` | 网点直送驿站单交接（ADR-050，无转运司机）：分拨批次、实发、站长批签与差异（`transfer_batch`、`transfer_item`、`transfer_check`）、网点操作员收回拒收件、本站实物查询、确认可取（签发 6 位码）、领取核销；历史货架值及改上门诉求保留但不新开诉求。 |
| `messaging` | 事务发件箱（`outbox_event`）、消费去重与死信重放（`mq_consume_dedup`）、真实滞留异常工单、妥投派费事件消费（模拟通知已退役）；离线/演示默认进程内 `LocalRocketMqTransport`。 |
| `settlement` | 只追加派费流水账（`settlement_ledger`）、妥投自动默认费、历史扣减红冲、T+1 漏账对账与差异表（`settlement_reconcile_diff`）；当前由 Spring `@Scheduled` 默认关闭执行（目标 XXL-JOB）。 |
| `redis` / `governance` | Redis 缓存/取件码 Lua 防爆破/Redisson 锁；三类隔离线程池、纯 `sentinel-core` 限流熔断、`TraceIdFilter` MDC 透传与可观测面板。 |
| `operation` / `time` / `demo` / `web` | 幂等操作回执（`operation_receipt`）、北京时间工具 `BeijingTime`、演示初始化与隔离辅助、全局 `ApiProblems` 异常映射。 |

> 历史 `planning`（配送草案/发布清单）、`presence`、`eta`、`transfer-driver` 、AI 客服与独立收件人 `tracking` 模块均已移除；历史 Spec 见 `.archive/specs/`。

## 模块依赖

| 调用方 | 依赖方 | 说明 |
| --- | --- | --- |
| `identity` | `station` | 核对员工所属网点/驿站与人员档案。 |
| `fulfillment` | `station`、`operation`、`messaging`、`redis` | 精确地址匹配、幂等回执、同事务写 `outbox_event`、缓存代际失效。 |
| `courier` | `station`、`fulfillment`、`operation` | 核对在岗状态（请假/替班）、锁包裹写领件/签收/回库与问题件处理。 |
| `pickupstation` | `station`、`identity`、`fulfillment`、`operation` | 核对驿站归属、`STATION_TRANSFER` 授权、分拨单交接与站内自取。 |
| `settlement` | `messaging`、`redis`、`fulfillment` | 消费签收事件入账（外部 Redisson 锁保护）与 T+1 漏账对账。 |

## 履约状态与计划发布

> 章节锚点沿用历史名称以兼容旧引用。**现行系统已无配送计划草案与人工关趟（V41）**，上门派送由入站自动分配 + 调度逐票/批量改派 + 配送员扫码领件与一次回库构成。

### 上门派送核心流转

1. **入站与自动分配**：操作员扫码实收 → 街道+小区/楼栋精确匹配片区（品牌或段码不参与） → 命中当天生效负责人（替班人优先 → 固定负责人 → 待分配）→ 写入 `parcel.assigned_employee_id` 与 `assigned_event_id`。匹配失败保留实收待人工补分。
   - 普通预报只记录应到快照；首次有效实收以实际批次的详细地址记录 `NETWORK_DEFAULT` 默认派送任务，先于片区自动分配。不代表收件人同意，不改已有约定或必须上门标志；演示 `SYNTHETIC` 共用写入逻辑。缺详细地址或已有历史协议缺少有效任务时不自动派人，批次提示待核对。实收后地址与既有默认任务冲突时如实记实收，不得通过补分/改派绕过；按上游正确批次核对。包干驿站配置及实物保管限制不变。
2. **请假与改派**：在职默认在岗，仅登记请假（V39）。随后登记的请假不回写存量，调度在「请假未领」中逐票或批量改派未领件；已实领件须由本人先扫码交回网点再改派。
3. **扫码领件**：负责人扫码领取（核对在岗、归属、无拦截/隔离）→ 写入 `COURIER_PICKED_UP`、`custody_handover` 与 `pickup_event_id` → 保管转给配送员。
4. **签收 / 受阻 / 一次回库**：
   - **本人/代收签收**：核对 `pickup_event_id`，可附本地签收凭证，同事务写 `outbox_event` 驱动异步派费。
   - **暂时受阻**：登记 6 码之一原因后**实物仍由本人手持**、派费不变；恢复联系后直接签收（仅一笔派费）。
   - **普通回库**：本人扫码一次交回（免二次确认），清空 `pickup_event_id` 恢复在站可复领、不增分拣计件。
   - **问题回库**：本人扫码一次交回并登记开放 `DELIVERY_PROBLEM`，网点调度或操作员核实处理后方可重派。

### 入站及转运验收异常

- **入站异常**：缺单号用临时号隔离、外包装破损拍照留证并联系收件人（退回或带异常标记继续送并当面验收）、内件破损按现场证据交上游或报损结案（不做理赔流程）；由调度复核放行、退回上游或报损结案。
- **转运差异**：网点实发完好、驿站验收发现破损/错件/缺件时逐票登记 `transfer_check`。破损/错件由网点操作员本人扫码一次收回；缺件保持最后可信交接由网点待查，绝不伪造回交。

### 异常归属、遗失与找回

实物保管、责任归口与跟进单位在 `parcel_exception` 中分别记录。网点、驿站和配送员按职责视图查看；下落不明到期转核查，找到实物后按原运单扫码恢复并保留完整交接历史。

### 联系不上收件人的异常件

按该票有效上门投递约定去重累计实际有效投递尝试（重复上报、单独拨号、普通回库均不计次）。改投须有收件人同意依据，否则按返站与网点跟进处理。

## 下属驿站

`pickupstation` 管理网点直送驿站的分拨单交接（无转运司机，ADR-050）：网点操作员扫码实发（在途保管归 `NETWORK`），驿站站长现场批签正常件（转 `PICKUP_STATION`）并逐票登记差异；站长和本站分拣员可确认可取（签发同站唯一 6 位取件码），**仅站长**可核销自取（释放授权，支持码或人工核验）。不提供货架经营、库存货架展示或新改上门诉求；历史诉求与旧货架 metadata 原样保留，旧货架请求字段与幂等仍兼容。「必须上门」件（`preference_home_only=true`）严禁进入驿站分拨候选或发布。

## 员工运单追溯与取件事实

独立收件人账号、会话和自助查询退役（ADR-051），无匿名替代。本网点员工在授权范围内通过运单列表、保管/异常追溯、实际交付结果与签收凭证核验事实；驿站取件码与人工核验属于实物交付作业。保管状态 `RECIPIENT` 不代表登录角色。保留业务地址、联系方式及 `preference_home_only` 分拨限制，不恢复偏好编辑。
