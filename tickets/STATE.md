# 项目活记忆（STATE）

> 所有新开 Thread 启动时必须与 `AGENTS.md` 一并读取本页；严格控制在 100 行以内，只写当前态、硬约束与待决债。

## 当前进度

- **里程碑**：网点直派 MVP（Wave 1/2 验收 + 演示优化 PR #23）已合入 `main`，当前以双线并行推进 **阶段 3 · 基础动态 ETA（`eta-0001`，预占 `V18` 先合）** 与 **阶段 2 · 驿站轻量协作（`pickup-station-0001`，预占 `V19+` 后合）**。
- **活跃子票**：
  - `eta-0001`：`01-trip-stops-and-eta-engine.md`（`in-progress`，分支 `codex/eta-01-engine`）、`02-eta-api-tracking-and-ui.md`（`ready-for-agent`）、`03-eta-replay-and-metrics.md`（`ready-for-agent`）
  - `pickup-station-0001`：`01-station-transfer-schema-and-dispatch.md`（`in-progress`，分支 `codex/pickup-station-01-dispatch`）、`02-driver-pickup-and-station-receiving.md`（`ready-for-agent`）、`03-return-reconciliation-and-pickup.md`（`ready-for-agent`）、`04-transfer-and-station-ui-e2e.md`（`ready-for-agent`）
- **基线迁移版本**：`main` 已落地至 `V17_1__index_recipient_parcels.sql`；并行预分配 `V18` 给 `eta-0001/01`，`V19+` 给 `pickup-station-0001/*`，严禁跨线抢占。

## 已生效的长期决策与隐性约束

| 维度 | 强制约束（一票否决边界） |
| --- | --- |
| 派工与异构 | 派发开发/审查/返修/验收强制走 `t3 thread start` / `send`，以 `t3 thread list --json` 判活；开发用 Codex `gpt-6.2-sol` (`medium`)，审查用跨模型异构。 |
| 锁序防死锁 | 写事务用 `READ_COMMITTED`，严格按 `operation_receipt → delivery_plan/plan_item (parcel_id 升序) → parcel → parcel_authorization → receipt/area/agreement (FOR SHARE) → worker_profile → duty_shift/shift_member (FOR SHARE) → delivery_trip → trip_parcel (id 升序)` 加锁；`closeTrip` 绝不在持 `worker_profile` 锁后再锁 `parcel`。 |
| 幂等占位 | 可重试写入口须先在 `operation_receipt` 做 `ON DUPLICATE KEY UPDATE` + `FOR UPDATE` 占位并校验 SHA-256 `request_hash`；重放前先校验当前单位/领件人归属。 |
| 防枚举 404 | `RecipientTrackingController` 对不存在与越权访问返回完全同构 `404 RESOURCE_NOT_FOUND`（`requestId` 仅放响应头 `X-Request-Id`）；`RecipientParcels` 用 `REPEATABLE_READ`、`FORCE INDEX (ix_parcel_recipient_phone)`、`CAST(... AS BINARY)` 兼容 `+86` 与本地号；`recipient_login_challenge` 以手机号 SHA-256 为主键，登录端点受 `.anonymous()` 约束。 |
| 时间与运单 | 业务时间全链路锁定 `+08:00`（`BeijingTime.now()`、JDBC `connectionTimeZone=%2B08:00`、MySQL `--default-time-zone=+08:00`）；`waybill_no` 用 `utf8mb4_0900_bin` 保前导零与大小写精确匹配。 |
| 容器与环境 | Docker / Testcontainers `mysql:8.4.13` 必须带 `--innodb-use-native-aio=OFF`，防宿主 InnoDB AIO 资源耗尽。 |
| 文档与审查 | 常规避坑与约束优先写本页（保护静态文档缓存命中），仅跨阶段改表/公开接口/架构契约时改 `docs/`；改三大文档须跑 `node scripts/sync-doc-toc.mjs`（CI `--check` 拦截）；漏同步由 Reviewer 判 **Medium 阻塞**打回。 |

## 已知技术债与待决事项

- **待交付能力（后续里程碑）**：入站作废（`POST /staff/inbound-receipts/{receiptId}/voids`）、计划撤销（`POST /staff/delivery-plans/{planId}/revocations`）、`parcel.holder_point_id` / `delivery_result` 点位列、驿站分拨交接、基础 ETA、AI 客服与真实短信/实体扫码枪适配。
- **ROADMAP 待复跑项**：地址补分与发布并发、跨收件人越权与会话失效在合并前批次已测，Wave 2 未在单轮 E2E 中重复覆盖，后续整批回归按需补齐。
- **工程工具链**：T3 Wait 脚本（`scripts/t3-wait.js`）与 `archive-batch.ps1`（注意 `.archive/` 被 `.gitignore` 忽略需 `-f`）沿用现有用法，待有空闲批次再统一优化 `archive-batch.ps1` 的 `-f` 与已删分支兼容。
