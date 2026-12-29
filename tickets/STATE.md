# 项目活记忆（STATE）

> 所有新开 Thread 启动时必须与 `AGENTS.md` 一并读取本页；严格控制在 100 行以内，只写当前态、硬约束与待决债。

## 当前进度

- **里程碑**：MVP–Stage 8（V27）及 **V28 业界对齐升级**（`ui-v2` 合并 PR #34–#35 + 全量运单分页检索/收件人资料与脱敏/时间线操作人与凭证/驿站 6 位取件码签发核销/结构化偏好/演示 2h 会话 + 前端真实接线 PR #36）已全部合入并归档。
- **活跃子票**　面试改造 A–F 和 V30–V33 已合入，现场批次见 [fulfillment/07](active/fulfillment/07-live-batch.md)。演示预报与历史返站分项目和卷运行。在岗授权依据实际班次。扫码枪、真实承运商签名、外部 RocketMQ 与 XXL-JOB 管理端仍需外部验证。
- **基线迁移版本**：`V37__drop_dead_recipient_preferences.sql`。V36/V37 为前向删表/删列，Git 可回退但 DB 迁移不能随 Git 回退；`V35ToV37UpgradeTests` 已验证 V35 存量升级到 V37 后包裹/负责人/交接/签收凭证/派费保全。
- **精简任务批次（Task 01–05）**：Task 01–04（PR #53）完成按日在岗运力、留仓次日派保留负责人与 `earliest_pickup_date`、调度逐票/批量改派及重复校验/CSRF 精简；Task 05（`refactor/remove-manual-trip-closure`）取消人工关趟（移除 `/closures` 与 `COURIER_TRIP_CLOSURE`）、允许普通回库 `LOAD_RETURN` 当天复领、回库按 `tripParcelId`/`receivedEventId` 校验防旧请求误退新领件、`currentTrip` 独立于路线返回全部未处理件与今日已处理、`OPEN`/`ROLLED_OVER` 在最后一票实物交接后自动收尾、工作台围绕未处理包裹并支持派送中多选「已交回，明日再派」。
- **体验精简批次（`refactor/ux-simplify-eta-removal`，B1–B5）**：B1（`e9c19ec`）删除 ETA 与在途位置全链路（V36 drop `eta_estimate`/`trip_stop_item`/`trip_stop` 与 `delivery_trip.route_version`；员工实际交付查询 `GET /staff/parcels/{id}/delivery-outcome`、`POST /staff/delivery-outcomes:batch`）。B2 配送员工作台贴现实：失败原因扩至 6 码（增 `RECIPIENT_REFUSED`/`WRONG_PHONE`/`WRONG_ADDRESS`/`RECIPIENT_REQUESTED_STATION`，口头要求自取复用 fail→返站→备货自取链路，不新建途中改投流程）；当前趟次仅本人实持件附 `recipientPhone` 一键拨号；签收一键化（代收/凭证收进折叠）；查证术语改白话（确认结果/重试，隐藏操作标识）+网络抖动自动重试一次；回库复扫措辞、删候领授权版本展示。B3 操作员/驿站：入库扫码命中其他批次应到件时前端自动定位批次并以原键重试（免手工选批次，不动后端契约）；驿站库存增 `phone` 手机尾号模糊筛选与 `homeRequested` 改上门诉求回显，扫码作业改三页签（上架备货/核销自取/改上门诉求）替代下拉。B4 调度收敛：草案页默认当前北京时间、增本网点最近草案列表（`GET /staff/delivery-plans?limit=` 只读按网点隔离）一键重开（保留按编号兜底）、逐票表格隐藏包裹版本列；人工补分保留上次目标片区（补分记忆）。S5 监控独立路由、S7 今日在岗开关、S8 片区规则降级经核查现状已具备，未重复改造；S10 司机兼岗演示账号收敛涉及共享夹具与大量测试，留待用户单独确认。B5 收件人与文档收尾：偏好仅保留「必须送货上门」（`homeOnly`，拦截驿站分拨），时间窗/放门口/联系偏好三项无作业侧消费的死数据整体移除（V37 drop 三列与 `ck_parcel_preference_contact_mode`，V28 迁移测试 pin `target=28` 隔离）；详情页当前保管方业务联系随详情返回（`businessContact`，独立查件服务 `RecipientBusinessContacts`）；删时间轴 UTC+08:00 注释与 node-raw 原始标签。全量文档收尾：tracking/0001 清 ETA 残留并补 S12/M10、DATABASE parcel 行去三列、ENGINEERING 补联系端点、PROJECT 在途/估时借鉴标注移除、ui-v2-backend-gaps §5 扩展偏好建议作废。M5 自动授权留单独票后做；S10 司机兼岗演示账号收敛待用户确认。
- **体验精简返修与 AI 移除（B6 + AI 移除 1–5）**：B6-1 统一必须上门（去包干例外、终态守卫）；B6-2 回库无明细标识且同趟多领件拒绝；B6-3 入库批次自动定位改后端单查 `GET /staff/inbound-batches/locate`；B6-4 业务联系合并进收件人详情 `businessContact`；B6-5 批量留仓/网络重试卸载停止与授权撤销反馈；B6-8 `V35ToV37UpgradeTests` 升级保全。AI 移除：查件脱离 AI（`RecipientBusinessContacts`/`RecipientContactProperties`）→ 删 Java 客服链路/前端聊天/`ai-agent-service`/部署 CI → 收件人偏好主动修改表单退役（`PUT /recipient/preferences` 退役、homeOnly 只读、保留驿站分拨拦截规则）。B6-7 驿站/返站 E2E 已修复并实跑 PASS，最终验收 A–E 完成（隔离冒烟四服务无 AI、Java 定向 14 类 91/91、前端 72/72+构建、两条真实浏览器 E2E、V35→V37 升级保全），证据见 [tracking/05](active/tracking/05-ux-simplify-b6-ai-removal.md)；待用户审查后合入，全量 verify 合入后协调者跑。
- **工程打磨批次（PR #45–#50）**：已完成多实例 Redis Lua 取件码防爆破与核心并发验证（PR #45）、Outbox 故障恢复演练与 6 维业务一致性巡检（PR #46）、真实签收凭证上传/归属校验/下载/作废与清理（PR #47）、Prometheus 业务指标与监控演练面板（PR #48）、6 场景可复现真实 MySQL/Redis 性能与并发对照实验报告（PR #49，见 `docs/PERFORMANCE_EXPERIMENTS.md`），以及前端演示体验与大类重构。
- **精简与现场演示改造（`refactor/delivery-refinement`，Batch 1–5）**：完成在岗当前北京时间查询与 fixtures 构建解耦、离线代收签收与回执查证、批次状态分清与本实例 Outbox 演练措辞统一、配送员单一工作台（合并批量/折叠离线并删除 `BatchOpsPanel.vue`）、调度/查件/收件人界面收敛与共享 `StaffParcelDetail.vue`、业务与技术演练分离（人工对账移入结算、日常 UI 移除物理删凭证、定时对账兼容 `delivery.settlement.reconcile-schedule.*`/`delivery.xxl-job.*` 并如实标注 Spring `@Scheduled`、片区分页 2 vs 200 行 3 轮复测保留缓存）、README/截图/三场景 A/B/C E2E 更新。

## 已生效的长期决策与隐性约束

| 维度 | 强制约束（一票否决边界） |
| --- | --- |
| 派工与异构 | 派发开发/审查/返修/验收强制走 `t3 thread start` / `send`（Windows 须用 stdin `-` 防换行截断），以 `t3 thread list --json` 判活；开发用 Codex `gpt-6.2-sol`（默认 `medium`，清晰单模块可 `low`），审查用 `antigravity/gemini-4-helium`（`thought_level=medium`）。 |
| 锁序防死锁 | 写事务用 `READ_COMMITTED`，严格按 `operation_receipt → delivery_plan/plan_item (parcel_id 升序) → parcel → parcel_authorization → receipt/area/agreement/pickup_point (FOR SHARE) → parcel_exception (FOR UPDATE) → worker_profile → duty_shift/shift_member (FOR SHARE) → transfer_batch (FOR UPDATE) → delivery_trip → trip_parcel (id 升序)`（锁 `parcel` 后只读 `inbound_quarantine`）；`closeTrip` 绝不在持 `worker_profile` 锁后再锁 `parcel`；Redisson 分布式锁必须在 `@Transactional` 外层获取与释放。ETA/停靠表已随 V36 删除，锁序不再包含 `trip_stop/trip_stop_item/eta_estimate`。 |
| Redis 缓存 | 热点只读缓存（片区/查件）读前先核归属与权限（保同构 404），采用随机抖动 TTL 与短 TTL 空值哨兵；写入口须在 `@Transactional` 内注册 `AFTER_COMMIT` 轮换代际命名空间（或键含版本号），Redis 故障静默回源 MySQL。 |
| 驿站保管 | 驿站实收保管为 `holder_kind='PICKUP_STATION'`、`holder_point_id=pickup_point.id`（`holder_unit_id`/`holder_worker_id` 为 `NULL`，归属经 `pickup_point.site_unit_id` 判定，库存直读 `parcel` 无独立台账）；V28 备货 `SHELVE` 在站级行锁保护下签发同站唯一 6 位 `pickup_code`（核销时校验，仅传 `pickupCode` 需唯一命中否则 `409 PICKUP_CODE_MISMATCH`）；`MISSING` 保持最后可信交接绝不生成回交事件，错件按实际扫码匹配或留双凭证，核销释放 `parcel_authorization`；改上门诉求只写 `parcel_exception`/`exception_action`，保持原自取约定/保管/授权不变；已批准外包装破损件以 `APPROVED_CONTINUE` + `RECIPIENT_APPROVED_CONTINUE` 驱动并写 `IN_PERSON_INSPECTION`。 |
| 幂等占位 | 可重试写入口须先在 `operation_receipt` 做 `ON DUPLICATE KEY UPDATE` + `FOR UPDATE` 占位并校验 SHA-256 `request_hash`；重放前先校验当前单位/领件人归属。MQ 消费去重（`mq_consume_dedup`）同理使用 `INSERT ... ON DUPLICATE KEY UPDATE id = id` + `FOR UPDATE` + `PROPAGATION_NESTED` 保护业务投影回滚，严禁用 `INSERT IGNORE` 后直接 `FOR UPDATE`（防锁升级死锁）。 |
| 派费与对账 | `settlement_ledger` 严格只追加不改删（禁止任何 `UPDATE`/`DELETE`），申诉通过插正数 `APPEAL_REVERSAL` 引用 `ref_ledger_id`；`DistributedLockService` 分布式锁（`settlement:waybill:{waybill}`）必须在 `@Transactional` 外层获取与释放。 |
| 治理与限流 | `TraceIdFilter` 维护 `X-Trace-Id` 与 MDC `traceId`（`finally` 必清理，严禁改动 `X-Request-Id` 与收件人 404 同构体）；三类隔离有界线程池（`batchInboundExecutor` `CallerRunsPolicy`、`externalWebhookExecutor` / `crossLanguageExecutor` `AbortPolicy`）须配置 `spring.task.execution.mode=force` 以保留 `applicationTaskExecutor`；纯 `sentinel-core` 仅将非 `ApiProblems.Failure`/`SecurityException`/4xx 的 5xx 系统异常计入熔断。 |
| 电商拦截 | 签名回调只受理绑定且启用的网点。开放拦截待办阻止新领件或分拨授权；已实领件可正常回库，回库不恢复授权。内部回调审计事件不单独触发收件人查件可见性。 |
| 防枚举 404 | `RecipientTrackingController` 对不存在与越权访问返回完全同构 `404 RESOURCE_NOT_FOUND`（`requestId` 仅放响应头 `X-Request-Id`）；`RecipientParcels` 用 `REPEATABLE_READ`、`FORCE INDEX (ix_parcel_recipient_phone)`、`CAST(... AS BINARY)` 兼容 `+86` 与本地号；`recipient_login_challenge` 以手机号 SHA-256 为主键，登录端点受 `.anonymous()` 约束。 |
| 时间与运单 | 业务时间全链路锁定 `+08:00`（`BeijingTime.now()`、JDBC `connectionTimeZone=%2B08:00`、MySQL `--default-time-zone=+08:00`）；`waybill_no` 用 `utf8mb4_0900_bin` 保前导零与大小写精确匹配。 |
| 容器与环境 | Docker / Testcontainers `mysql:8.4.13` 必须带 `--innodb-use-native-aio=OFF`；`TestcontainersConfiguration` 使用 JVM 单例容器 + 每上下文独立库（`test_N`），避免全量 `verify` 启停 26 个容器；所有有限命令必设超时。 |
| 迁移与单测 | Flyway 升级测试断言目标 `version = '<target>' AND success = 1`，严禁硬编码 `ORDER BY installed_rank DESC LIMIT 1` 为最新版本号（防并行迁移合入语义冲突）；`delivery/pom.xml` 仅配 `maven-surefire-plugin`，新集成测试须以 `*Tests.java` 命名（禁 `*IT.java`，否则 `verify` 与 CI 跳过）。 |
| 文档与审查 | 常规避坑优先写本页；开发仅跑定向测试+构建，**Reviewer 只读禁止跑 Maven/Testcontainers**，仅协调者合入 `main` 后跑 1 次全量；知识晋升仅收外部契约/跨模块隐性坑/里程碑，纯文档缺失给 `PASS WITH MERGE CHECKLIST`；每阶段收官协调者**自动流程复盘**；改三大文档须跑 `node scripts/sync-doc-toc.mjs`。 |

## 已知技术债与待决事项

- **架构演进边界（ADR-047）**：保留 `JdbcClient + Flyway` 与现有锁序增量演进（禁用 MyBatis-Plus 推翻重写）；MQ 统一采用 **RocketMQ** + `outbox_event` + `mq_consume_dedup`（离线与演示环境默认 `LocalRocketMqTransport` 替身），定时对账目标架构采用 **XXL-JOB**（当前实现由 Spring `@Scheduled` 进程内执行，默认关闭，支持 `delivery.settlement.reconcile-schedule.*` 并兼容 `delivery.xxl-job.*`）。
- **待交付能力（Stage 7–8）**：Stage 7 与 Stage 8 均已交付验收；AI 客服已整体移除（Java 客服链路/前端聊天/ai-agent-service/部署 CI），收件人查件 H5 保留查件/取件码/业务联系/签收凭证。
- **ROADMAP 待复跑项**：地址补分与发布并发、跨收件人越权与会话失效在合并前批次已测，Wave 2 未在单轮 E2E 中重复覆盖，后续整批回归按需补齐。
- **工程工具链**：`archive-batch.ps1` 已修复 `.archive/` 强制暂存与已删分支/锁占用兼容；`scripts/t3-wait.js` 沿用现有用法。待接续 Stage 6 时清理剩余历史旧工作树。
